package com.example.diagnostics

import android.os.SystemClock
import com.example.data.preferences.UserSettings
import com.example.navigation.ActiveNavigationState
import com.example.navigation.SpeechLifecycleState
import com.example.navigation.SpeechTraceRecord
import com.example.navigation.SpeechTraceSink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Opt-in, privacy-safe, bounded in-memory guidance trace store.
 *
 * Design guarantees:
 * - Off by default (`enabled == false`); disabled checks take a single [AtomicBoolean] read.
 * - Uses one monotonic clock source (injectable for deterministic JVM tests).
 * - Stores NO raw latitude/longitude, NO destination names/addresses, and performs NO uploads.
 * - Never logs per-frame events; callers invoke [record] only on state transitions.
 * - Marks host-controlled Android Auto template presentation and physical audio/pixels as unmeasured.
 */
object GuidanceTraceStore {
    const val MAX_EVENTS = 512

    private val lock = Any()
    private val enabledFlag = AtomicBoolean(false)
    private val seqCounter = AtomicLong(0L)
    private val sessionCounter = AtomicLong(0L)
    private val ring = ArrayDeque<GuidanceTraceRecord>(MAX_EVENTS)

    @Volatile
    private var monotonicClockNanos: () -> Long = ::defaultMonotonicClockNanos

    @Volatile
    private var currentSessionId: String = "s0_idle"

    private var totalRecordedCount: Long = 0L
    private var droppedEventCount: Long = 0L

    private val _snapshot = MutableStateFlow(GuidanceTraceSnapshot())
    val snapshot: StateFlow<GuidanceTraceSnapshot> = _snapshot.asStateFlow()

    val isEnabled: Boolean get() = enabledFlag.get()

    internal fun setMonotonicClockForTesting(clockNanos: (() -> Long)?) {
        monotonicClockNanos = clockNanos ?: ::defaultMonotonicClockNanos
    }

    fun setEnabled(enabled: Boolean, sessionLabel: String = "drive") {
        val wasEnabled = enabledFlag.getAndSet(enabled)
        synchronized(lock) {
            if (enabled && !wasEnabled) {
                currentSessionId = nextSessionId(sessionLabel)
            }
            publishSnapshotLocked()
        }
    }

    fun startNewSession(label: String = "drive"): String = synchronized(lock) {
        currentSessionId = nextSessionId(label)
        publishSnapshotLocked()
        currentSessionId
    }

    fun clear() = synchronized(lock) {
        ring.clear()
        totalRecordedCount = 0L
        droppedEventCount = 0L
        publishSnapshotLocked()
    }

    fun resetForTesting() {
        enabledFlag.set(false)
        monotonicClockNanos = ::defaultMonotonicClockNanos
        seqCounter.set(0L)
        sessionCounter.set(0L)
        synchronized(lock) {
            currentSessionId = "s0_idle"
            ring.clear()
            totalRecordedCount = 0L
            droppedEventCount = 0L
            publishSnapshotLocked()
        }
    }

    fun record(
        surface: GuidanceSurface,
        eventType: GuidanceTraceEventType,
        observation: GuidanceTraceObservation,
        maneuverIndex: Int = -1,
        alongRouteDistanceM: Double? = null,
        speedMps: Float? = null,
        gpsAgeMs: Long? = null,
        settingsSummary: String = "",
        dataAvailability: String = "",
        detail: String = ""
    ) {
        if (!enabledFlag.get()) return
        val nowNanos = runCatching { monotonicClockNanos() }.getOrDefault(System.nanoTime())
        val seq = seqCounter.incrementAndGet()
        val safeDetail = sanitizeDetail(detail)
        val safeDist = alongRouteDistanceM?.takeIf { it.isFinite() && it >= 0.0 }
        val safeSpeed = speedMps?.takeIf { it.isFinite() && it >= 0f }
        val safeGpsAge = gpsAgeMs?.takeIf { it >= 0L }

        synchronized(lock) {
            if (!enabledFlag.get()) return
            if (ring.size >= MAX_EVENTS) {
                ring.removeFirst()
                droppedEventCount++
            }
            totalRecordedCount++
            ring.addLast(
                GuidanceTraceRecord(
                    seq = seq,
                    elapsedNanos = nowNanos,
                    sessionId = currentSessionId,
                    maneuverIndex = maneuverIndex,
                    surface = surface,
                    eventType = eventType,
                    observation = observation,
                    alongRouteDistanceM = safeDist,
                    speedMps = safeSpeed,
                    gpsAgeMs = safeGpsAge,
                    settingsSummary = settingsSummary,
                    dataAvailability = dataAvailability,
                    detail = safeDetail
                )
            )
            publishSnapshotLocked()
        }
    }

    fun snapshotNow(): GuidanceTraceSnapshot = synchronized(lock) {
        GuidanceTraceSnapshot(
            enabled = enabledFlag.get(),
            sessionId = currentSessionId,
            totalRecorded = totalRecordedCount,
            droppedCount = droppedEventCount,
            records = ring.toList()
        )
    }

    /**
     * Zero-allocation-when-disabled adapter bridging [com.example.navigation.VoiceGuidanceManager]
     * speech lifecycle callbacks into the guidance trace without leaking utterance text or destinations.
     */
    fun speechTraceSink(): SpeechTraceSink = SpeechTraceSink { entry: SpeechTraceRecord ->
        if (!enabledFlag.get()) return@SpeechTraceSink
        val (eventType, obs) = when (entry.finalState) {
            SpeechLifecycleState.SELECTED,
            SpeechLifecycleState.QUEUED -> GuidanceTraceEventType.SPEECH_REQUEST to GuidanceTraceObservation.DECISION_ONLY
            SpeechLifecycleState.STARTED -> GuidanceTraceEventType.TTS_START to GuidanceTraceObservation.MEASURED_APP
            SpeechLifecycleState.COMPLETED,
            SpeechLifecycleState.STOPPED,
            SpeechLifecycleState.CANCELED -> GuidanceTraceEventType.TTS_DONE to GuidanceTraceObservation.MEASURED_APP
            SpeechLifecycleState.FAILED -> GuidanceTraceEventType.TTS_ERROR to GuidanceTraceObservation.MEASURED_APP
        }
        val reason = entry.cancelReason?.takeIf { it.isNotBlank() }?.let { " reason=$it" }.orEmpty()
        val err = entry.errorCode?.let { " err=$it" }.orEmpty()
        val detail = "state=${entry.finalState.name} lang=${entry.language.code} prio=${entry.priority.name} " +
            "stage=${entry.stage} seg=${entry.completedSegments}/${entry.segmentCount} audible=unmeasured$reason$err"
        record(
            surface = GuidanceSurface.HEADLESS,
            eventType = eventType,
            observation = obs,
            maneuverIndex = entry.maneuverIndex ?: -1,
            detail = detail
        )
    }

    fun summarizeSettings(settings: UserSettings): String = buildString {
        append("carView=").append(settings.carMapView.name)
        append(",tf=").append(settings.turnFocusModeEnabled)
        append(",tfCityM=").append(settings.turnFocusCityDistanceMeters)
        append(",tfHwyM=").append(settings.turnFocusHighwayDistanceMeters)
        append(",laneOverlay=").append(settings.laneHighlightOnMapEnabled)
        append(",jp=").append(settings.junctionPreviewEnabled)
        append(",lang=").append(settings.language.code)
        append(",unit=").append(settings.distanceUnit.name)
        append(",offline=").append(!settings.devOnlineOregonMode)
    }

    fun summarizeDataAvailability(nav: ActiveNavigationState): String {
        val m = nav.displayedManeuver
        val lanes = m?.lanes?.size ?: 0
        val laneSrc = nav.laneDecision?.confidence?.name ?: "NONE"
        val exitSrc = m?.exitInfoSource?.name ?: "NONE"
        val sigDist = nav.turnFocusFinalSignalDistanceBeforeManeuverMeters?.let { String.format(Locale.US, "%.0fm", it) } ?: "none"
        return "lanes=$lanes,laneConf=$laneSrc,exitSrc=$exitSrc,sig=$sigDist,spdSrc=${nav.speedLimitSource}"
    }

    fun formatExportText(snap: GuidanceTraceSnapshot = snapshotNow()): String = buildString {
        appendLine("=== RahYab Opt-In Guidance Trace ===")
        appendLine("Privacy: NO raw coordinates, NO destination names/addresses, NO uploads.")
        appendLine("Session: ${snap.sessionId} | Enabled: ${snap.enabled} | Total: ${snap.totalRecorded} | Retained: ${snap.records.size}/${MAX_EVENTS} | Dropped: ${snap.droppedCount}")
        appendLine("Unmeasured fields: physical_display_pixels=unmeasured, aa_host_template_pixels=unmeasured, speaker_audibility=unmeasured")
        appendLine("--- Events (monotonic_ns | surface | event | observation | mIdx | distM | speedMps | gpsAgeMs | settings | data | detail) ---")
        snap.records.forEach { r ->
            val dist = r.alongRouteDistanceM?.let { String.format(Locale.US, "%.1f", it) } ?: "-"
            val spd = r.speedMps?.let { String.format(Locale.US, "%.2f", it) } ?: "-"
            val age = r.gpsAgeMs?.toString() ?: "-"
            append(r.seq).append(" | ")
            append(r.elapsedNanos).append(" | ")
            append(r.surface.name).append(" | ")
            append(r.eventType.name).append(" | ")
            append(r.observation.label).append(" | ")
            append("m=").append(r.maneuverIndex).append(" | ")
            append("d=").append(dist).append(" | ")
            append("v=").append(spd).append(" | ")
            append("age=").append(age)
            if (r.settingsSummary.isNotBlank()) append(" | cfg=").append(r.settingsSummary)
            if (r.dataAvailability.isNotBlank()) append(" | data=").append(r.dataAvailability)
            if (r.detail.isNotBlank()) append(" | ").append(r.detail)
            appendLine()
        }
    }

    private fun nextSessionId(label: String): String {
        val safe = label.lowercase(Locale.US).replace(Regex("[^a-z0-9_]"), "_").take(16).ifBlank { "drive" }
        return "s${sessionCounter.incrementAndGet()}_$safe"
    }

    private fun publishSnapshotLocked() {
        _snapshot.value = GuidanceTraceSnapshot(
            enabled = enabledFlag.get(),
            sessionId = currentSessionId,
            totalRecorded = totalRecordedCount,
            droppedCount = droppedEventCount,
            records = ring.toList()
        )
    }

    /** Defensive scrubber ensuring no accidental lat/lon coordinate pairs slip into detail text. */
    private fun sanitizeDetail(raw: String): String {
        if (raw.isEmpty()) return raw
        val scrubbed = raw.replace(COORD_PAIR_REGEX, "[coord_redacted]")
        return if (scrubbed.length > 200) scrubbed.take(200) else scrubbed
    }

    private val COORD_PAIR_REGEX = Regex("""-?\d{1,3}\.\d{4,}\s*,\s*-?\d{1,3}\.\d{4,}""")

    private fun defaultMonotonicClockNanos(): Long =
        try {
            SystemClock.elapsedRealtimeNanos()
        } catch (_: Throwable) {
            System.nanoTime()
        }
}

package com.example.navigation

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque
import java.util.Locale

data class CarSyncEvent(
    val elapsedMs: Long,
    val type: String,
    val detail: String
)

data class CarSyncDiagnosticsSnapshot(
    val currentOwner: String = "NONE",
    val ownerGeneration: Long = 0L,
    val handoffCount: Int = 0,
    val reroutesByPhone: Int = 0,
    val reroutesByHeadless: Int = 0,
    val reroutesBlocked: Int = 0,
    val carAnimRestartsPerMin: Int = 0,
    val carDupSeqDropped: Int = 0,
    val headingOnlyPoses: Int = 0,
    val avgCarApplyLagMs: Long = 0L,
    val maxCarApplyLagMs: Long = 0L,
    val avgDivergenceMeters: Double = 0.0,
    val maxDivergenceMeters: Double = 0.0,
    val activeGpsProfile: String = "—",
    val carSessionConnected: Boolean = false,
    val speedOverlayRefreshesPerMin: Int = 0,
    val recentEvents: List<CarSyncEvent> = emptyList()
)

/** S1/F1/B3: Thread-safe ring buffer (last 300 events) and rolling metrics for phone-to-car sync diagnostics. */
object CarSyncDiagnosticsStore {
    const val MAX_EVENTS = 300
    const val TRANSITION_SUPPRESSION_WINDOW_MS = 5_000L
    private const val RESTART_WINDOW_MS = 60_000L
    private const val POSE_EVENT_MIN_INTERVAL_MS = 1_000L
    private const val DIVERGENCE_SAMPLE_INTERVAL_MS = 1_000L
    private const val POSE_FRESHNESS_MS = 5_000L

    private val lock = Any()
    private val events = ArrayDeque<CarSyncEvent>(MAX_EVENTS)
    private val animRestartTimes = ArrayDeque<Long>()
    private val speedOverlayRefreshTimes = ArrayDeque<Long>()

    private var _snapshot = MutableStateFlow(CarSyncDiagnosticsSnapshot())
    val snapshot: StateFlow<CarSyncDiagnosticsSnapshot> = _snapshot.asStateFlow()

    private var currentOwner = "NONE"; private var ownerGeneration = 0L; private var handoffCount = 0
    private var reroutesByPhone = 0; private var reroutesByHeadless = 0; private var reroutesBlocked = 0
    private var carDupSeqDropped = 0; private var headingOnlyPoses = 0
    private var lagSumMs = 0L; private var lagCount = 0L; private var maxLagMs = 0L
    private var divSumMeters = 0.0; private var divCount = 0L; private var maxDivMeters = 0.0
    private var activeGpsProfile = "—"; private var carSessionConnected = false

    private var lastPoseEventMs = 0L; private var lastCarApplyEventMs = 0L; private var lastDivergenceSampleMs = 0L
    private var lastPhoneLat = Double.NaN; private var lastPhoneLon = Double.NaN; private var lastPhoneAtMs = 0L
    private var lastCarLat = Double.NaN; private var lastCarLon = Double.NaN; private var lastCarAtMs = 0L
    private var suppressMetricsUntilElapsedMs = 0L
    private var lastObservedRouteId: String? = null

    fun monotonicMs(): Long = runCatching { SystemClock.elapsedRealtime() }
        .getOrElse { System.nanoTime() / 1_000_000L }

    fun setCarSessionConnected(connected: Boolean) {
        synchronized(lock) {
            carSessionConnected = connected
            if (!connected) lastCarAtMs = 0L
            publishLocked(monotonicMs())
        }
    }

    fun recordOwnerChange(
        from: String, to: String, generation: Long, reason: String, nowElapsedMs: Long = monotonicMs()
    ) {
        synchronized(lock) {
            currentOwner = to; ownerGeneration = generation
            if (from != to && from != "NONE" && to != "NONE") handoffCount++
            appendEventLocked(nowElapsedMs, "OWNER_CHANGE", "$from->$to gen=$generation ($reason)")
            publishLocked(nowElapsedMs)
        }
    }

    fun recordRerouteRequest(
        origin: String, reason: String, offRouteMeters: Double, accepted: Boolean, detail: String, nowElapsedMs: Long = monotonicMs()
    ) {
        synchronized(lock) {
            if (accepted) {
                when (origin) {
                    "PHONE" -> reroutesByPhone++
                    "HEADLESS" -> reroutesByHeadless++
                }
            } else {
                reroutesBlocked++
            }
            val offStr = String.format(Locale.US, "%.1fm", offRouteMeters)
            val verdict = if (accepted) "ACCEPTED" else "BLOCKED"
            appendEventLocked(nowElapsedMs, "REROUTE_REQUEST", "$verdict origin=$origin reason=$reason off=$offStr $detail".trim())
            publishLocked(nowElapsedMs)
        }
    }

    fun notifyTransition(reason: String, nowElapsedMs: Long = monotonicMs()) {
        synchronized(lock) {
            activateSuppressionLocked(nowElapsedMs)
            appendEventLocked(nowElapsedMs, "SYNC_TRANSITION", reason)
            publishLocked(nowElapsedMs)
        }
    }

    fun isMetricsSuppressed(nowElapsedMs: Long = monotonicMs()): Boolean = synchronized(lock) {
        nowElapsedMs < suppressMetricsUntilElapsedMs
    }

    private fun activateSuppressionLocked(nowElapsedMs: Long) {
        suppressMetricsUntilElapsedMs = maxOf(suppressMetricsUntilElapsedMs, nowElapsedMs + TRANSITION_SUPPRESSION_WINDOW_MS)
        lastPhoneAtMs = 0L
        lastCarAtMs = 0L
    }

    fun recordRerouteResult(applied: Boolean, detail: String, nowElapsedMs: Long = monotonicMs()) {
        synchronized(lock) {
            if (applied) activateSuppressionLocked(nowElapsedMs)
            val status = if (applied) "APPLIED" else "DISCARDED"
            appendEventLocked(nowElapsedMs, "REROUTE_RESULT", "$status $detail".trim())
            publishLocked(nowElapsedMs)
        }
    }

    fun recordGpsProfile(profileLabel: String, intervalMs: Long, holds: Set<GpsForegroundHold>, nowElapsedMs: Long = monotonicMs()) {
        synchronized(lock) {
            val holdsStr = if (holds.isEmpty()) "none" else holds.joinToString("+") { it.name }
            activeGpsProfile = "$profileLabel [$holdsStr]"
            appendEventLocked(nowElapsedMs, "GPS_PROFILE", "$profileLabel interval=${intervalMs}ms holds=$holdsStr")
            publishLocked(nowElapsedMs)
        }
        com.example.diagnostics.CarSessionDiagnosticsRecorder.recordGpsProfileChange()
    }
    fun recordLocationTrackingError(reason: String, nowElapsedMs: Long = monotonicMs()) = synchronized(lock) { appendEventLocked(nowElapsedMs, "GPS_ERROR", reason); publishLocked(nowElapsedMs) }

    fun recordPosePublished(seq: Long, source: String, routeId: String?, nowElapsedMs: Long = monotonicMs()) {
        synchronized(lock) {
            if (routeId != null && lastObservedRouteId != null && routeId != lastObservedRouteId) {
                activateSuppressionLocked(nowElapsedMs)
            }
            if (routeId != null) lastObservedRouteId = routeId
            if (nowElapsedMs - lastPoseEventMs >= POSE_EVENT_MIN_INTERVAL_MS || lastPoseEventMs == 0L) {
                lastPoseEventMs = nowElapsedMs
                appendEventLocked(nowElapsedMs, "POSE", "seq=$seq src=$source route=${routeId ?: "none"}")
                publishLocked(nowElapsedMs)
            }
        }
    }

    fun recordHeadingOnlyPose(seq: Long, nowElapsedMs: Long = monotonicMs()) {
        synchronized(lock) { headingOnlyPoses++; publishLocked(nowElapsedMs) }
    }

    fun recordSpeedOverlayRefresh(nowElapsedMs: Long = monotonicMs()) {
        synchronized(lock) { speedOverlayRefreshTimes.addLast(nowElapsedMs); publishLocked(nowElapsedMs) }
    }

    fun recordCarPoseApplied(seq: Long, lagMs: Long, restartedAnimation: Boolean, nowElapsedMs: Long = monotonicMs()) {
        synchronized(lock) {
            val clampedLag = lagMs.coerceAtLeast(0L)
            if (nowElapsedMs >= suppressMetricsUntilElapsedMs) {
                lagSumMs += clampedLag; lagCount++
                if (clampedLag > maxLagMs) maxLagMs = clampedLag
            }
            if (restartedAnimation) animRestartTimes.addLast(nowElapsedMs)
            pruneRestartsLocked(nowElapsedMs)
            if (nowElapsedMs - lastCarApplyEventMs >= POSE_EVENT_MIN_INTERVAL_MS || clampedLag >= 500L) {
                lastCarApplyEventMs = nowElapsedMs
                appendEventLocked(nowElapsedMs, "CAR_POSE_APPLIED", "seq=$seq lag=${clampedLag}ms")
            }
            publishLocked(nowElapsedMs)
        }
    }

    fun recordCarDuplicateSeqDropped(nowElapsedMs: Long = monotonicMs()) {
        synchronized(lock) { carDupSeqDropped++; publishLocked(nowElapsedMs) }
    }

    fun recordPhoneDrawnPose(lat: Double, lon: Double, nowElapsedMs: Long = monotonicMs()) {
        synchronized(lock) {
            lastPhoneLat = lat; lastPhoneLon = lon; lastPhoneAtMs = nowElapsedMs
            maybeSampleDivergenceLocked(nowElapsedMs)
        }
    }

    fun recordCarDrawnPose(lat: Double, lon: Double, nowElapsedMs: Long = monotonicMs()) {
        synchronized(lock) {
            lastCarLat = lat; lastCarLon = lon; lastCarAtMs = nowElapsedMs
            maybeSampleDivergenceLocked(nowElapsedMs)
        }
    }

    private fun maybeSampleDivergenceLocked(nowElapsedMs: Long) {
        if (nowElapsedMs < suppressMetricsUntilElapsedMs) return
        if (!carSessionConnected || lastPhoneAtMs <= 0L || lastCarAtMs <= 0L) return
        if (nowElapsedMs - lastPhoneAtMs > POSE_FRESHNESS_MS || nowElapsedMs - lastCarAtMs > POSE_FRESHNESS_MS) return
        if (nowElapsedMs - lastDivergenceSampleMs < DIVERGENCE_SAMPLE_INTERVAL_MS && lastDivergenceSampleMs != 0L) return
        lastDivergenceSampleMs = nowElapsedMs
        val dist = GeoMath.haversineMeters(lastPhoneLat, lastPhoneLon, lastCarLat, lastCarLon)
        if (dist.isFinite()) {
            divSumMeters += dist; divCount++
            if (dist > maxDivMeters) maxDivMeters = dist
            publishLocked(nowElapsedMs)
        }
    }

    private fun pruneRestartsLocked(nowElapsedMs: Long) {
        while (animRestartTimes.isNotEmpty() && nowElapsedMs - animRestartTimes.first() > RESTART_WINDOW_MS) animRestartTimes.removeFirst()
        while (speedOverlayRefreshTimes.isNotEmpty() && nowElapsedMs - speedOverlayRefreshTimes.first() > RESTART_WINDOW_MS) speedOverlayRefreshTimes.removeFirst()
    }

    private fun appendEventLocked(nowElapsedMs: Long, type: String, detail: String) {
        if (events.size >= MAX_EVENTS) events.removeFirst()
        events.addLast(CarSyncEvent(elapsedMs = nowElapsedMs, type = type, detail = detail))
    }

    private fun publishLocked(nowElapsedMs: Long) {
        pruneRestartsLocked(nowElapsedMs)
        val avgLag = if (lagCount > 0L) lagSumMs / lagCount else 0L
        val avgDiv = if (divCount > 0L) divSumMeters / divCount.toDouble() else 0.0
        _snapshot.value = CarSyncDiagnosticsSnapshot(
            currentOwner = currentOwner, ownerGeneration = ownerGeneration, handoffCount = handoffCount,
            reroutesByPhone = reroutesByPhone, reroutesByHeadless = reroutesByHeadless, reroutesBlocked = reroutesBlocked,
            carAnimRestartsPerMin = animRestartTimes.size, carDupSeqDropped = carDupSeqDropped,
            headingOnlyPoses = headingOnlyPoses, avgCarApplyLagMs = avgLag, maxCarApplyLagMs = maxLagMs,
            avgDivergenceMeters = avgDiv, maxDivergenceMeters = maxDivMeters,
            activeGpsProfile = activeGpsProfile, carSessionConnected = carSessionConnected,
            speedOverlayRefreshesPerMin = speedOverlayRefreshTimes.size,
            recentEvents = events.toList().reversed()
        )
    }

    fun formatExportText(): String {
        val snap = _snapshot.value
        return buildString {
            appendLine("=== RahYab Car Sync Diagnostics ===")
            appendLine("Owner: ${snap.currentOwner} (gen=${snap.ownerGeneration})")
            appendLine("Car session connected: ${snap.carSessionConnected}")
            appendLine("Handoffs: ${snap.handoffCount}")
            appendLine("Reroutes: phone=${snap.reroutesByPhone}, headless=${snap.reroutesByHeadless}, blocked=${snap.reroutesBlocked}")
            appendLine("Car anim restarts/min: ${snap.carAnimRestartsPerMin}")
            appendLine("Speed overlay refreshes/min: ${snap.speedOverlayRefreshesPerMin}")
            appendLine("Car dup seq dropped: ${snap.carDupSeqDropped}")
            appendLine("Heading-only poses: ${snap.headingOnlyPoses}")
            appendLine("Car apply lag: avg=${snap.avgCarApplyLagMs}ms, max=${snap.maxCarApplyLagMs}ms")
            appendLine(String.format(Locale.US, "Phone-car divergence: avg=%.1fm, max=%.1fm", snap.avgDivergenceMeters, snap.maxDivergenceMeters))
            appendLine("GPS profile: ${snap.activeGpsProfile}")
            appendLine("--- Events (${snap.recentEvents.size}) ---")
            snap.recentEvents.forEach { ev -> appendLine("[${ev.elapsedMs}ms] ${ev.type}: ${ev.detail}") }
        }
    }

    fun clearForTest() {
        synchronized(lock) {
            events.clear(); animRestartTimes.clear(); speedOverlayRefreshTimes.clear()
            currentOwner = "NONE"; ownerGeneration = 0L; handoffCount = 0
            reroutesByPhone = 0; reroutesByHeadless = 0; reroutesBlocked = 0
            carDupSeqDropped = 0; headingOnlyPoses = 0
            lagSumMs = 0L; lagCount = 0L; maxLagMs = 0L
            divSumMeters = 0.0; divCount = 0L; maxDivMeters = 0.0
            activeGpsProfile = "—"; carSessionConnected = false
            lastPoseEventMs = 0L; lastCarApplyEventMs = 0L; lastDivergenceSampleMs = 0L
            lastPhoneAtMs = 0L; lastCarAtMs = 0L
            suppressMetricsUntilElapsedMs = 0L; lastObservedRouteId = null
            _snapshot.value = CarSyncDiagnosticsSnapshot()
        }
    }
}

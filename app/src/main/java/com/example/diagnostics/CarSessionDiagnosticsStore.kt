package com.example.diagnostics

import android.content.Context
import com.example.car.CarScreenDiagnosticsSnapshot
import com.example.car.CarScreenDiagnosticsStore
import com.example.car.CarViewDiagnosticsSnapshot
import com.example.car.CarViewDiagnosticsStore
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.i18n.BilingualFormatter
import com.example.navigation.CarSyncDiagnosticsSnapshot
import com.example.navigation.CarSyncDiagnosticsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * K1/A1/A2: Privacy-safe immutable persisted snapshot of one Android Auto session.
 * Never stores raw GPS coordinates (lat/lon), saved addresses, destinations, or secrets.
 */
data class CarSessionRecord(
    val sessionId: String,
    val startTimeMs: Long,
    val endTimeMs: Long,
    val durationMs: Long,
    val carApiLevel: Int = 0,
    val topScreenClass: String = "—",
    val lastTemplateType: String = "—",
    val lastTemplateError: String? = null,
    val surfaceWidthPx: Int = 0,
    val surfaceHeightPx: Int = 0,
    val dpi: Int = 0,
    val pixelRatio: Float = 0f,
    val usableWidthPx: Int = 0,
    val usableHeightPx: Int = 0,
    val stableArea: String = "none",
    val visibleArea: String = "none",
    val viewportFallbackSource: String = "CONSERVATIVE_FALLBACK",
    val selectedCarMapView: String = "NORMAL",
    val matchPhoneActive: Boolean = false,
    val carZoom: Double? = null,
    val carTilt: Double? = null,
    val avgDivergenceMeters: Double = 0.0,
    val maxDivergenceMeters: Double = 0.0,
    val avgCarApplyLagMs: Long = 0L,
    val maxCarApplyLagMs: Long = 0L,
    val animRestarts: Int = 0,
    val dupSeqDropped: Int = 0,
    val headingOnlyPoses: Int = 0,
    val guardCorrections: Long = 0L,
    val actualClips: Long = 0L,
    val marginViolations: Long = 0L,
    val emergencyReframes: Long = 0L,
    val maxCorrectionDurationMs: Long = 0L,
    val ownerChanges: Int = 0,
    val currentOwner: String = "NONE",
    val ownerGeneration: Long = 0L,
    val reroutesByPhone: Int = 0,
    val reroutesByHeadless: Int = 0,
    val reroutesBlocked: Int = 0,
    val gpsProfileChanges: Int = 0,
    val lastGpsProfile: String = "—",
    val droppedFrames: Long = 0L,
    val worstFrameMs: Float = 0f,
    val avgFrameMs: Float = 0f,
    val turnFocusEntries: Int = 0,
    val templateFallbackCount: Int = 0
)

/**
 * A1/A2/K1: Deadlock-free, non-blocking Android Auto session diagnostics recorder.
 *
 * Locking discipline (A1):
 * - NEVER acquires another store's lock while holding [lock]. External snapshots
 *   ([CarScreenDiagnosticsStore], [CarViewDiagnosticsStore], [CarSyncDiagnosticsStore]) are
 *   always captured BEFORE acquiring [lock].
 * - NEVER performs JSON serialization or disk I/O while holding [lock].
 * - All async disk reads/writes execute on [CarSessionPersistenceWriter]'s single writer thread.
 */
object CarSessionDiagnosticsRecorder {
    const val MAX_SESSIONS = 5
    const val PERIODIC_SAVE_INTERVAL_MS = 60_000L
    private const val DIR_NAME = "diagnostics"
    private const val FILE_NAME = "last_car_session.json"

    private val lock = Any()
    private val _sessions = MutableStateFlow<List<CarSessionRecord>>(emptyList())
    val sessions: StateFlow<List<CarSessionRecord>> = _sessions.asStateFlow()

    @Volatile private var loadedFromDisk = false
    private var activeSessionGeneration: Long = 0L
    private var activeSessionId: String? = null
    private var activeStartMs: Long = 0L
    private var sessionTurnFocusEntries: Int = 0
    private var sessionTemplateFallbacks: Int = 0
    private var sessionGpsProfileChanges: Int = 0
    private var lastTurnFocusStage: String = "NONE"

    fun storageFile(filesDir: File): File = File(File(filesDir, DIR_NAME), FILE_NAME)

    fun latestSession(): CarSessionRecord? = _sessions.value.firstOrNull()

    fun currentGeneration(): Long = synchronized(lock) { activeSessionGeneration }

    fun ensureLoaded(context: Context) {
        if (loadedFromDisk) return
        loadFromFile(storageFile(context.applicationContext.filesDir))
    }

    /** Non-blocking load on background writer thread; merges disk records under existing newer sessions. */
    fun ensureLoadedAsync(context: Context) {
        if (loadedFromDisk) return
        val file = storageFile(context.applicationContext.filesDir)
        CarSessionPersistenceWriter.enqueueLoad(file) { raw ->
            mergeParsedDiskSessions(raw)
        }
    }

    fun loadFromFile(file: File): List<CarSessionRecord> {
        val raw = CarSessionPersistenceWriter.readSafelySync(file)
        return mergeParsedDiskSessions(raw)
    }

    private fun mergeParsedDiskSessions(raw: String?): List<CarSessionRecord> {
        val parsed = if (raw.isNullOrBlank()) emptyList() else CarSessionJsonCodec.parseJsonArray(raw)
        return synchronized(lock) {
            loadedFromDisk = true
            val existingIds = _sessions.value.mapTo(HashSet()) { it.sessionId }
            val merged = buildList {
                addAll(_sessions.value)
                parsed.filter { it.sessionId !in existingIds }.forEach { add(it) }
            }.sortedByDescending { it.endTimeMs }.take(MAX_SESSIONS)
            _sessions.value = merged
            merged
        }
    }

    /** Non-blocking session start safe for Android main thread (zero disk I/O on caller thread). */
    fun startSessionNonBlocking(context: Context, nowMs: Long = System.currentTimeMillis()): Long {
        val gen = startSessionCounters(nowMs)
        ensureLoadedAsync(context)
        return gen
    }

    fun onSessionStarted(context: Context, nowMs: Long = System.currentTimeMillis()): Long {
        ensureLoaded(context)
        return startSessionCounters(nowMs)
    }

    fun startSessionCounters(nowMs: Long = System.currentTimeMillis()): Long = synchronized(lock) {
        activeSessionGeneration++
        activeSessionId = "car_${nowMs}_${activeSessionGeneration}_${UUID.randomUUID().toString().take(6)}"
        activeStartMs = nowMs
        sessionTurnFocusEntries = 0
        sessionTemplateFallbacks = 0
        sessionGpsProfileChanges = 0
        lastTurnFocusStage = "NONE"
        activeSessionGeneration
    }

    fun onTurnFocusStageObserved(stage: String) = synchronized(lock) {
        if (stage != "NONE" && lastTurnFocusStage == "NONE") sessionTurnFocusEntries++
        lastTurnFocusStage = stage
    }

    fun recordTemplateFallback() = synchronized(lock) { sessionTemplateFallbacks++ }
    fun recordGpsProfileChange() = synchronized(lock) { sessionGpsProfileChanges++ }

    /**
     * A2: Non-blocking periodic save gated by [expectedGeneration].
     * If the session has already ended or a newer session has started, returns null without writing.
     */
    fun enqueuePeriodicSave(
        context: Context,
        expectedGeneration: Long,
        nowMs: Long = System.currentTimeMillis()
    ): CarSessionRecord? {
        val file = storageFile(context.applicationContext.filesDir)
        return enqueueSaveToFile(file, isFinal = false, expectedGeneration = expectedGeneration, nowMs = nowMs)
    }

    /**
     * A2: Idempotent, non-blocking final session capture. Captures immutable external snapshots
     * synchronously before renderer/screen teardown, marks the session ended in memory, and
     * enqueues atomic disk persistence on [CarSessionPersistenceWriter].
     */
    fun endSessionNonBlocking(
        context: Context,
        expectedGeneration: Long? = null,
        nowMs: Long = System.currentTimeMillis()
    ): CarSessionRecord? {
        val file = storageFile(context.applicationContext.filesDir)
        return enqueueSaveToFile(file, isFinal = true, expectedGeneration = expectedGeneration, nowMs = nowMs)
    }

    fun enqueueSaveToFile(
        file: File,
        isFinal: Boolean,
        expectedGeneration: Long? = null,
        nowMs: Long = System.currentTimeMillis()
    ): CarSessionRecord? {
        // 1. Capture immutable snapshots from other stores FIRST (zero nested locks!)
        val screen = CarScreenDiagnosticsStore.state.value
        val view = CarViewDiagnosticsStore.snapshot()
        val sync = CarSyncDiagnosticsStore.snapshot.value

        // 2. Build immutable record + update in-memory list under micro-lock (zero disk I/O!)
        val (record, updatedList) = commitSnapshotLocked(
            screen = screen, view = view, sync = sync,
            isFinal = isFinal, expectedGeneration = expectedGeneration,
            requireActiveSession = true, nowMs = nowMs
        ) ?: return null

        // 3. Serialize & enqueue atomic write outside lock on single background writer
        val seq = CarSessionPersistenceWriter.nextSequenceFor(file)
        val json = CarSessionJsonCodec.serializeJsonArray(updatedList)
        CarSessionPersistenceWriter.enqueueWrite(file, json, seq)
        return record
    }

    fun persistCurrentSession(
        context: Context,
        isFinal: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): CarSessionRecord {
        ensureLoaded(context)
        return persistCurrentSessionToFile(storageFile(context.applicationContext.filesDir), isFinal, nowMs)
    }

    fun persistCurrentSessionToFile(
        file: File,
        isFinal: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): CarSessionRecord {
        // 1. Capture immutable snapshots from other stores BEFORE acquiring our lock (A1)
        val screen = CarScreenDiagnosticsStore.state.value
        val view = CarViewDiagnosticsStore.snapshot()
        val sync = CarSyncDiagnosticsStore.snapshot.value

        // 2. Commit in memory under micro-lock (zero I/O inside lock)
        val (record, updatedList) = commitSnapshotLocked(
            screen = screen, view = view, sync = sync,
            isFinal = isFinal, expectedGeneration = null,
            requireActiveSession = false, nowMs = nowMs
        )!!

        // 3. Serialize & write atomically outside lock
        CarSessionPersistenceWriter.nextSequenceFor(file)
        CarSessionPersistenceWriter.writeAtomicallySync(file, CarSessionJsonCodec.serializeJsonArray(updatedList))
        return record
    }

    private fun commitSnapshotLocked(
        screen: CarScreenDiagnosticsSnapshot,
        view: CarViewDiagnosticsSnapshot,
        sync: CarSyncDiagnosticsSnapshot,
        isFinal: Boolean,
        expectedGeneration: Long?,
        requireActiveSession: Boolean,
        nowMs: Long
    ): Pair<CarSessionRecord, List<CarSessionRecord>>? = synchronized(lock) {
        if (expectedGeneration != null && expectedGeneration != activeSessionGeneration) {
            return@synchronized null
        }
        val currentSid = activeSessionId
        if (requireActiveSession && currentSid == null) {
            return@synchronized null
        }
        val sid = currentSid ?: run {
            activeSessionGeneration++
            val generated = "car_${nowMs}_${activeSessionGeneration}_${UUID.randomUUID().toString().take(6)}"
            activeSessionId = generated
            activeStartMs = nowMs
            generated
        }
        val startMs = if (activeStartMs > 0L) activeStartMs else nowMs
        val carVis = view.car.visibility
        val cleanErr = screen.lastTemplateError?.let { AutomotiveDiagnosticsReport.sanitizeLine(it) }

        val record = CarSessionRecord(
            sessionId = sid,
            startTimeMs = startMs,
            endTimeMs = nowMs,
            durationMs = (nowMs - startMs).coerceAtLeast(0L),
            carApiLevel = screen.carApiLevel,
            topScreenClass = screen.topScreenClass,
            lastTemplateType = screen.lastTemplateType,
            lastTemplateError = cleanErr,
            surfaceWidthPx = if (view.car.mapWidthPx > 0) view.car.mapWidthPx else screen.surfaceWidth,
            surfaceHeightPx = if (view.car.mapHeightPx > 0) view.car.mapHeightPx else screen.surfaceHeight,
            dpi = screen.dpi,
            pixelRatio = if (view.car.pixelRatio > 0f) view.car.pixelRatio else screen.pixelRatio,
            usableWidthPx = view.car.usableWidthPx,
            usableHeightPx = view.car.usableHeightPx,
            stableArea = if (view.stableArea.valid) view.stableArea.formatCompact() else screen.stableArea,
            visibleArea = if (view.visibleArea.valid) view.visibleArea.formatCompact() else screen.visibleArea,
            viewportFallbackSource = view.viewportFallbackSource.code,
            selectedCarMapView = view.selectedCarMapView.code,
            matchPhoneActive = view.matchPhoneActive,
            carZoom = if (view.car.zoom.isFinite()) view.car.zoom else screen.currentZoom,
            carTilt = if (view.car.tilt.isFinite()) view.car.tilt else screen.currentTilt,
            avgDivergenceMeters = sync.avgDivergenceMeters,
            maxDivergenceMeters = sync.maxDivergenceMeters,
            avgCarApplyLagMs = sync.avgCarApplyLagMs,
            maxCarApplyLagMs = sync.maxCarApplyLagMs,
            animRestarts = sync.carAnimRestartsPerMin,
            dupSeqDropped = sync.carDupSeqDropped,
            headingOnlyPoses = sync.headingOnlyPoses,
            guardCorrections = carVis.preventedUnsafeFrames + carVis.emergencyCorrections,
            actualClips = carVis.actualMarkerClippingEvents,
            marginViolations = carVis.actualSafetyMarginViolations,
            emergencyReframes = carVis.emergencyCorrections,
            maxCorrectionDurationMs = carVis.maxCorrectionDurationMs,
            ownerChanges = sync.handoffCount,
            currentOwner = sync.currentOwner,
            ownerGeneration = sync.ownerGeneration,
            reroutesByPhone = sync.reroutesByPhone,
            reroutesByHeadless = sync.reroutesByHeadless,
            reroutesBlocked = sync.reroutesBlocked,
            gpsProfileChanges = sessionGpsProfileChanges,
            lastGpsProfile = sync.activeGpsProfile,
            droppedFrames = view.car.droppedFrames,
            worstFrameMs = view.car.maxFrameMs,
            avgFrameMs = view.car.avgFrameMs,
            turnFocusEntries = sessionTurnFocusEntries,
            templateFallbackCount = sessionTemplateFallbacks
        )

        val updated = buildList {
            add(record)
            _sessions.value.filter { it.sessionId != sid }.forEach { add(it) }
        }.sortedByDescending { it.endTimeMs }.take(MAX_SESSIONS)

        _sessions.value = updated
        if (isFinal) {
            activeSessionId = null
            activeStartMs = 0L
        }
        record to updated
    }

    fun formatHeader(record: CarSessionRecord, strings: AppStrings, language: AppLanguage): String {
        val endedHhMm = SimpleDateFormat("HH:mm", Locale.US).format(Date(record.endTimeMs))
        val dur = formatCompactDuration(record.durationMs, language)
        val raw = String.format(Locale.US, strings.diagLastCarSessionHeaderFormat, endedHhMm, dur)
        return BilingualFormatter.localizeDigits(raw, language)
    }

    fun formatCompactDuration(durationMs: Long, language: AppLanguage): String {
        val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
        val hrs = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        val raw = when {
            hrs > 0L -> if (language == AppLanguage.PERSIAN) "${hrs} ساعت ${mins} دقیقه" else "${hrs}h ${mins}m"
            mins > 0L -> if (language == AppLanguage.PERSIAN) "${mins} دقیقه ${secs} ثانیه" else "${mins}m ${secs}s"
            else -> if (language == AppLanguage.PERSIAN) "${secs} ثانیه" else "${secs}s"
        }
        return BilingualFormatter.localizeDigits(raw, language)
    }

    fun clearForTest() = synchronized(lock) {
        loadedFromDisk = false
        activeSessionGeneration = 0L
        activeSessionId = null
        activeStartMs = 0L
        sessionTurnFocusEntries = 0
        sessionTemplateFallbacks = 0
        sessionGpsProfileChanges = 0
        lastTurnFocusStage = "NONE"
        _sessions.value = emptyList()
    }

    internal fun serializeJsonArray(list: List<CarSessionRecord>): String = CarSessionJsonCodec.serializeJsonArray(list)
    internal fun parseJsonArray(raw: String): List<CarSessionRecord> = CarSessionJsonCodec.parseJsonArray(raw)
}

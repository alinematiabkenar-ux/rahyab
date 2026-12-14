package com.example.diagnostics

import android.content.Context
import com.example.car.CarScreenDiagnosticsStore
import com.example.car.CarViewDiagnosticsStore
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.i18n.BilingualFormatter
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
 * K1: Privacy-safe persisted snapshot of one Android Auto session.
 * Never stores raw GPS coordinates (lat/lon), saved addresses, or secrets.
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
 * K1: Persists Android Auto session diagnostics every 60 s while connected and on disconnect
 * to `filesDir/diagnostics/last_car_session.json`, rotating to keep the last 5 sessions.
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
    @Volatile private var activeSessionId: String? = null
    @Volatile private var activeStartMs: Long = 0L
    @Volatile private var sessionTurnFocusEntries: Int = 0
    @Volatile private var sessionTemplateFallbacks: Int = 0
    @Volatile private var sessionGpsProfileChanges: Int = 0
    @Volatile private var lastTurnFocusStage: String = "NONE"

    fun storageFile(filesDir: File): File = File(File(filesDir, DIR_NAME), FILE_NAME)

    fun latestSession(): CarSessionRecord? = _sessions.value.firstOrNull()

    fun ensureLoaded(context: Context) {
        if (loadedFromDisk) return
        loadFromFile(storageFile(context.applicationContext.filesDir))
    }

    fun loadFromFile(file: File): List<CarSessionRecord> = synchronized(lock) {
        loadedFromDisk = true
        if (!file.isFile) {
            _sessions.value = emptyList()
            return emptyList()
        }
        val parsed = runCatching { parseJsonArray(file.readText(Charsets.UTF_8)) }.getOrDefault(emptyList())
        val trimmed = parsed.sortedByDescending { it.endTimeMs }.take(MAX_SESSIONS)
        _sessions.value = trimmed
        trimmed
    }

    fun onSessionStarted(context: Context, nowMs: Long = System.currentTimeMillis()) {
        ensureLoaded(context)
        startSessionCounters(nowMs)
    }

    fun startSessionCounters(nowMs: Long = System.currentTimeMillis()) = synchronized(lock) {
        activeSessionId = "car_${nowMs}_${UUID.randomUUID().toString().take(8)}"
        activeStartMs = nowMs
        sessionTurnFocusEntries = 0
        sessionTemplateFallbacks = 0
        sessionGpsProfileChanges = 0
        lastTurnFocusStage = "NONE"
    }

    fun onTurnFocusStageObserved(stage: String) = synchronized(lock) {
        if (stage != "NONE" && lastTurnFocusStage == "NONE") sessionTurnFocusEntries++
        lastTurnFocusStage = stage
    }

    fun recordTemplateFallback() = synchronized(lock) { sessionTemplateFallbacks++ }
    fun recordGpsProfileChange() = synchronized(lock) { sessionGpsProfileChanges++ }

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
    ): CarSessionRecord = synchronized(lock) {
        val sid = activeSessionId ?: "car_${nowMs}_${UUID.randomUUID().toString().take(8)}".also {
            activeSessionId = it
            activeStartMs = nowMs
        }
        val startMs = if (activeStartMs > 0L) activeStartMs else nowMs
        val screen = CarScreenDiagnosticsStore.state.value
        val view = CarViewDiagnosticsStore.snapshot()
        val sync = CarSyncDiagnosticsStore.snapshot.value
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
        writeAtomically(file, serializeJsonArray(updated))
        record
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
        activeSessionId = null
        activeStartMs = 0L
        sessionTurnFocusEntries = 0
        sessionTemplateFallbacks = 0
        sessionGpsProfileChanges = 0
        lastTurnFocusStage = "NONE"
        _sessions.value = emptyList()
    }

    private fun writeAtomically(file: File, content: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    internal fun serializeJsonArray(list: List<CarSessionRecord>): String = buildString {
        append("[\n")
        list.forEachIndexed { idx, r ->
            if (idx > 0) append(",\n")
            append("  {")
            append("\"sessionId\":").append(q(r.sessionId))
            append(",\"startTimeMs\":").append(r.startTimeMs)
            append(",\"endTimeMs\":").append(r.endTimeMs)
            append(",\"durationMs\":").append(r.durationMs)
            append(",\"carApiLevel\":").append(r.carApiLevel)
            append(",\"topScreenClass\":").append(q(r.topScreenClass))
            append(",\"lastTemplateType\":").append(q(r.lastTemplateType))
            append(",\"lastTemplateError\":").append(r.lastTemplateError?.let { q(it) } ?: "null")
            append(",\"surfaceWidthPx\":").append(r.surfaceWidthPx)
            append(",\"surfaceHeightPx\":").append(r.surfaceHeightPx)
            append(",\"dpi\":").append(r.dpi)
            append(",\"pixelRatio\":").append(fmtNum(r.pixelRatio.toDouble()))
            append(",\"usableWidthPx\":").append(r.usableWidthPx)
            append(",\"usableHeightPx\":").append(r.usableHeightPx)
            append(",\"stableArea\":").append(q(r.stableArea))
            append(",\"visibleArea\":").append(q(r.visibleArea))
            append(",\"viewportFallbackSource\":").append(q(r.viewportFallbackSource))
            append(",\"selectedCarMapView\":").append(q(r.selectedCarMapView))
            append(",\"matchPhoneActive\":").append(r.matchPhoneActive)
            append(",\"carZoom\":").append(r.carZoom?.takeIf { it.isFinite() }?.let { fmtNum(it) } ?: "null")
            append(",\"carTilt\":").append(r.carTilt?.takeIf { it.isFinite() }?.let { fmtNum(it) } ?: "null")
            append(",\"avgDivergenceMeters\":").append(fmtNum(r.avgDivergenceMeters))
            append(",\"maxDivergenceMeters\":").append(fmtNum(r.maxDivergenceMeters))
            append(",\"avgCarApplyLagMs\":").append(r.avgCarApplyLagMs)
            append(",\"maxCarApplyLagMs\":").append(r.maxCarApplyLagMs)
            append(",\"animRestarts\":").append(r.animRestarts)
            append(",\"dupSeqDropped\":").append(r.dupSeqDropped)
            append(",\"headingOnlyPoses\":").append(r.headingOnlyPoses)
            append(",\"guardCorrections\":").append(r.guardCorrections)
            append(",\"actualClips\":").append(r.actualClips)
            append(",\"marginViolations\":").append(r.marginViolations)
            append(",\"emergencyReframes\":").append(r.emergencyReframes)
            append(",\"maxCorrectionDurationMs\":").append(r.maxCorrectionDurationMs)
            append(",\"ownerChanges\":").append(r.ownerChanges)
            append(",\"currentOwner\":").append(q(r.currentOwner))
            append(",\"ownerGeneration\":").append(r.ownerGeneration)
            append(",\"reroutesByPhone\":").append(r.reroutesByPhone)
            append(",\"reroutesByHeadless\":").append(r.reroutesByHeadless)
            append(",\"reroutesBlocked\":").append(r.reroutesBlocked)
            append(",\"gpsProfileChanges\":").append(r.gpsProfileChanges)
            append(",\"lastGpsProfile\":").append(q(r.lastGpsProfile))
            append(",\"droppedFrames\":").append(r.droppedFrames)
            append(",\"worstFrameMs\":").append(fmtNum(r.worstFrameMs.toDouble()))
            append(",\"avgFrameMs\":").append(fmtNum(r.avgFrameMs.toDouble()))
            append(",\"turnFocusEntries\":").append(r.turnFocusEntries)
            append(",\"templateFallbackCount\":").append(r.templateFallbackCount)
            append("}")
        }
        append("\n]")
    }

    internal fun parseJsonArray(raw: String): List<CarSessionRecord> {
        val objects = SimpleFlatJson.splitObjects(raw)
        return objects.mapNotNull { obj ->
            val fields = SimpleFlatJson.parseObject(obj)
            val sid = fields["sessionId"] ?: return@mapNotNull null
            CarSessionRecord(
                sessionId = sid,
                startTimeMs = fields["startTimeMs"]?.toLongOrNull() ?: 0L,
                endTimeMs = fields["endTimeMs"]?.toLongOrNull() ?: 0L,
                durationMs = fields["durationMs"]?.toLongOrNull() ?: 0L,
                carApiLevel = fields["carApiLevel"]?.toIntOrNull() ?: 0,
                topScreenClass = fields["topScreenClass"] ?: "—",
                lastTemplateType = fields["lastTemplateType"] ?: "—",
                lastTemplateError = fields["lastTemplateError"],
                surfaceWidthPx = fields["surfaceWidthPx"]?.toIntOrNull() ?: 0,
                surfaceHeightPx = fields["surfaceHeightPx"]?.toIntOrNull() ?: 0,
                dpi = fields["dpi"]?.toIntOrNull() ?: 0,
                pixelRatio = fields["pixelRatio"]?.toFloatOrNull() ?: 0f,
                usableWidthPx = fields["usableWidthPx"]?.toIntOrNull() ?: 0,
                usableHeightPx = fields["usableHeightPx"]?.toIntOrNull() ?: 0,
                stableArea = fields["stableArea"] ?: "none",
                visibleArea = fields["visibleArea"] ?: "none",
                viewportFallbackSource = fields["viewportFallbackSource"] ?: "CONSERVATIVE_FALLBACK",
                selectedCarMapView = fields["selectedCarMapView"] ?: "NORMAL",
                matchPhoneActive = fields["matchPhoneActive"] == "true",
                carZoom = fields["carZoom"]?.toDoubleOrNull(),
                carTilt = fields["carTilt"]?.toDoubleOrNull(),
                avgDivergenceMeters = fields["avgDivergenceMeters"]?.toDoubleOrNull() ?: 0.0,
                maxDivergenceMeters = fields["maxDivergenceMeters"]?.toDoubleOrNull() ?: 0.0,
                avgCarApplyLagMs = fields["avgCarApplyLagMs"]?.toLongOrNull() ?: 0L,
                maxCarApplyLagMs = fields["maxCarApplyLagMs"]?.toLongOrNull() ?: 0L,
                animRestarts = fields["animRestarts"]?.toIntOrNull() ?: 0,
                dupSeqDropped = fields["dupSeqDropped"]?.toIntOrNull() ?: 0,
                headingOnlyPoses = fields["headingOnlyPoses"]?.toIntOrNull() ?: 0,
                guardCorrections = fields["guardCorrections"]?.toLongOrNull() ?: 0L,
                actualClips = fields["actualClips"]?.toLongOrNull() ?: 0L,
                marginViolations = fields["marginViolations"]?.toLongOrNull() ?: 0L,
                emergencyReframes = fields["emergencyReframes"]?.toLongOrNull() ?: 0L,
                maxCorrectionDurationMs = fields["maxCorrectionDurationMs"]?.toLongOrNull() ?: 0L,
                ownerChanges = fields["ownerChanges"]?.toIntOrNull() ?: 0,
                currentOwner = fields["currentOwner"] ?: "NONE",
                ownerGeneration = fields["ownerGeneration"]?.toLongOrNull() ?: 0L,
                reroutesByPhone = fields["reroutesByPhone"]?.toIntOrNull() ?: 0,
                reroutesByHeadless = fields["reroutesByHeadless"]?.toIntOrNull() ?: 0,
                reroutesBlocked = fields["reroutesBlocked"]?.toIntOrNull() ?: 0,
                gpsProfileChanges = fields["gpsProfileChanges"]?.toIntOrNull() ?: 0,
                lastGpsProfile = fields["lastGpsProfile"] ?: "—",
                droppedFrames = fields["droppedFrames"]?.toLongOrNull() ?: 0L,
                worstFrameMs = fields["worstFrameMs"]?.toFloatOrNull() ?: 0f,
                avgFrameMs = fields["avgFrameMs"]?.toFloatOrNull() ?: 0f,
                turnFocusEntries = fields["turnFocusEntries"]?.toIntOrNull() ?: 0,
                templateFallbackCount = fields["templateFallbackCount"]?.toIntOrNull() ?: 0
            )
        }
    }

    private fun q(s: String): String = SimpleFlatJson.quote(s)
    private fun fmtNum(v: Double): String = if (v.isFinite()) String.format(Locale.US, "%.3f", v) else "0.0"
}

package com.example.car

import android.content.Context
import androidx.annotation.VisibleForTesting
import com.example.diagnostics.AutomotiveDiagnosticsReport
import com.example.diagnostics.CarSessionPersistenceWriter
import com.example.diagnostics.SimpleFlatJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * C1: Privacy-safe persistent log of every Android Auto car session attempt (`filesDir/diagnostics/car_attempts.json`).
 * Keeps the latest [MAX_ATTEMPTS] attempts, never blocks the main thread on disk I/O, marks attempts
 * incomplete if no first map frame renders within 10 seconds, and never stores raw coordinates.
 */
data class CarAttemptRecord(
    val attemptId: Long,
    val startTimeMs: Long,
    val serviceCreateMs: Long = 0L,
    val sessionCreateMs: Long = 0L,
    val onCreateScreenMs: Long = 0L,
    val firstTemplateMs: Long = 0L,
    val firstTemplateScreen: String = "",
    val onSurfaceAvailableMs: Long = 0L,
    val surfaceWidth: Int = 0,
    val surfaceHeight: Int = 0,
    val dpi: Int = 0,
    val firstMapFrameMs: Long = 0L,
    val coldStart: Boolean = true,
    val carApiLevel: Int = 0,
    val fgsNote: String = "",
    val endTimeMs: Long = 0L,
    val durationMs: Long = 0L,
    val endReason: String = "",
    val lastStepReached: String = "service_create",
    val incomplete: Boolean = false
)

object CarSessionAttemptLog {
    const val MAX_ATTEMPTS = 20
    const val DEFAULT_INCOMPLETE_TIMEOUT_MS = 10_000L
    private const val DIR_NAME = "diagnostics"
    private const val FILE_NAME = "car_attempts.json"

    private val lock = Any()
    private val nextAttemptId = AtomicLong(1L)
    private val phoneUiCreated = AtomicBoolean(false)
    private val _attempts = MutableStateFlow<List<CarAttemptRecord>>(emptyList())
    val attempts: StateFlow<List<CarAttemptRecord>> = _attempts.asStateFlow()

    @Volatile private var loadedFromDisk = false
    @Volatile private var activeAttemptId: Long = -1L
    @Volatile private var activeFile: File? = null
    private var pendingTimeoutFuture: ScheduledFuture<*>? = null

    @VisibleForTesting
    @Volatile
    internal var incompleteTimeoutMs: Long = DEFAULT_INCOMPLETE_TIMEOUT_MS

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "rahyab-car-attempt-timer").apply { isDaemon = true }
    }

    fun storageFile(filesDir: File): File = File(File(filesDir, DIR_NAME), FILE_NAME)
    fun markPhoneUiCreated() { phoneUiCreated.set(true) }

    fun ensureLoaded(context: Context): List<CarAttemptRecord> {
        val file = storageFile(context.applicationContext.filesDir); activeFile = file
        return if (loadedFromDisk) _attempts.value else loadFromFile(file)
    }

    fun ensureLoadedAsync(context: Context) {
        val file = storageFile(context.applicationContext.filesDir); activeFile = file
        if (loadedFromDisk) return
        CarSessionPersistenceWriter.enqueueLoad(file) { raw ->
            val parsed = if (raw.isNullOrBlank()) emptyList() else runCatching { parseJsonArray(raw) }.getOrDefault(emptyList())
            synchronized(lock) {
                loadedFromDisk = true
                if (parsed.isNotEmpty()) mergeLoadedLocked(parsed)
            }
        }
    }

    private fun mergeLoadedLocked(parsed: List<CarAttemptRecord>) {
        val merged = (_attempts.value + parsed).distinctBy { it.attemptId }.sortedByDescending { it.startTimeMs }.take(MAX_ATTEMPTS)
        _attempts.value = merged
        val maxId = merged.maxOfOrNull { it.attemptId } ?: 0L
        if (nextAttemptId.get() <= maxId) nextAttemptId.set(maxId + 1L)
    }

    fun loadFromFile(file: File): List<CarAttemptRecord> {
        activeFile = file
        val raw = CarSessionPersistenceWriter.readSafelySync(file)
        val parsed = if (raw.isNullOrBlank()) emptyList() else runCatching { parseJsonArray(raw) }.getOrDefault(emptyList())
        return synchronized(lock) { loadedFromDisk = true; mergeLoadedLocked(parsed); _attempts.value }
    }

    fun recordServiceCreate(context: Context, nowMs: Long = System.currentTimeMillis()): Long {
        val file = storageFile(context.applicationContext.filesDir)
        ensureLoadedAsync(context)
        return synchronized(lock) {
            activeFile = file
            val cur = findActiveLocked()
            if (cur != null && cur.endTimeMs == 0L && cur.sessionCreateMs == 0L && (nowMs - cur.startTimeMs) < 3_000L) {
                return@synchronized cur.attemptId
            }
            startNewAttemptLocked(file, nowMs, "service_create") { rec ->
                rec.copy(serviceCreateMs = nowMs)
            }
        }
    }

    fun recordSessionCreate(context: Context, nowMs: Long = System.currentTimeMillis()): Long {
        val file = storageFile(context.applicationContext.filesDir)
        ensureLoadedAsync(context)
        return synchronized(lock) {
            activeFile = file
            val cur = findActiveLocked()
            if (cur != null && cur.endTimeMs == 0L && cur.sessionCreateMs == 0L) {
                updateAttemptLocked(file, cur.attemptId) {
                    it.copy(sessionCreateMs = nowMs, lastStepReached = "session_create")
                }
                cur.attemptId
            } else {
                startNewAttemptLocked(file, nowMs, "session_create") { rec ->
                    rec.copy(sessionCreateMs = nowMs)
                }
            }
        }
    }

    fun recordOnCreateScreen(context: Context, carApiLevel: Int, nowMs: Long = System.currentTimeMillis()): Long {
        val file = storageFile(context.applicationContext.filesDir)
        ensureLoadedAsync(context)
        return synchronized(lock) {
            activeFile = file
            val cur = findActiveLocked()
            if (cur == null || cur.endTimeMs > 0L) {
                startNewAttemptLocked(file, nowMs, "on_create_screen") { rec ->
                    rec.copy(onCreateScreenMs = nowMs, carApiLevel = carApiLevel)
                }
            } else {
                updateAttemptLocked(file, cur.attemptId) {
                    it.copy(
                        onCreateScreenMs = if (it.onCreateScreenMs == 0L) nowMs else it.onCreateScreenMs,
                        carApiLevel = carApiLevel,
                        lastStepReached = promoteStep(it.lastStepReached, "on_create_screen")
                    )
                }
                cur.attemptId
            }
        }
    }

    fun recordFirstTemplate(context: Context, screenName: String, nowMs: Long = System.currentTimeMillis()) {
        val file = storageFile(context.applicationContext.filesDir)
        val cleanScreen = AutomotiveDiagnosticsReport.sanitizeLine(screenName)
        synchronized(lock) {
            activeFile = file
            val cur = findActiveLocked() ?: return
            if (cur.firstTemplateMs > 0L) return
            updateAttemptLocked(file, cur.attemptId) {
                it.copy(
                    firstTemplateMs = nowMs,
                    firstTemplateScreen = cleanScreen,
                    lastStepReached = promoteStep(it.lastStepReached, "first_template")
                )
            }
        }
    }

    fun recordSurfaceAvailable(
        context: Context,
        width: Int,
        height: Int,
        dpi: Int,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val file = storageFile(context.applicationContext.filesDir)
        synchronized(lock) {
            activeFile = file
            val cur = findActiveLocked() ?: return
            updateAttemptLocked(file, cur.attemptId) {
                it.copy(
                    onSurfaceAvailableMs = if (it.onSurfaceAvailableMs == 0L) nowMs else it.onSurfaceAvailableMs,
                    surfaceWidth = width,
                    surfaceHeight = height,
                    dpi = dpi,
                    lastStepReached = promoteStep(it.lastStepReached, "surface_available")
                )
            }
        }
    }

    fun recordFirstMapFrame(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val file = storageFile(context.applicationContext.filesDir)
        synchronized(lock) {
            activeFile = file
            val cur = findActiveLocked() ?: return
            if (cur.firstMapFrameMs > 0L) return
            pendingTimeoutFuture?.cancel(false)
            pendingTimeoutFuture = null
            updateAttemptLocked(file, cur.attemptId) {
                it.copy(
                    firstMapFrameMs = nowMs,
                    incomplete = false,
                    lastStepReached = "first_map_frame"
                )
            }
        }
    }

    fun recordFgsNote(context: Context, note: String) {
        val file = storageFile(context.applicationContext.filesDir)
        val clean = AutomotiveDiagnosticsReport.sanitizeLine(note)
        synchronized(lock) {
            activeFile = file
            val cur = findActiveLocked() ?: return
            val combined = if (cur.fgsNote.isBlank()) clean else "${cur.fgsNote}; $clean".take(160)
            updateAttemptLocked(file, cur.attemptId) { it.copy(fgsNote = combined) }
        }
    }

    fun recordSessionEnd(context: Context, reason: String, nowMs: Long = System.currentTimeMillis()) {
        val file = storageFile(context.applicationContext.filesDir)
        val cleanReason = AutomotiveDiagnosticsReport.sanitizeLine(reason.ifBlank { "ended" })
        synchronized(lock) {
            activeFile = file
            pendingTimeoutFuture?.cancel(false)
            pendingTimeoutFuture = null
            val cur = findActiveLocked() ?: return
            val endedAt = maxOf(nowMs, cur.startTimeMs)
            updateAttemptLocked(file, cur.attemptId) {
                it.copy(
                    endTimeMs = endedAt,
                    durationMs = (endedAt - it.startTimeMs).coerceAtLeast(0L),
                    endReason = cleanReason,
                    incomplete = it.incomplete || it.firstMapFrameMs == 0L
                )
            }
            activeAttemptId = -1L
        }
    }

    @VisibleForTesting
    internal fun evaluateIncompleteTimeout(attemptId: Long) {
        synchronized(lock) {
            val file = activeFile ?: return
            val cur = _attempts.value.firstOrNull { it.attemptId == attemptId } ?: return
            if (cur.firstMapFrameMs == 0L && cur.endTimeMs == 0L && !cur.incomplete) {
                updateAttemptLocked(file, attemptId) { it.copy(incomplete = true) }
            }
        }
    }

    fun clearForTest() = synchronized(lock) {
        pendingTimeoutFuture?.cancel(false)
        pendingTimeoutFuture = null
        activeAttemptId = -1L
        activeFile = null
        loadedFromDisk = false
        _attempts.value = emptyList()
        phoneUiCreated.set(false)
        incompleteTimeoutMs = DEFAULT_INCOMPLETE_TIMEOUT_MS
    }

    private fun startNewAttemptLocked(
        file: File,
        nowMs: Long,
        initialStep: String,
        transform: (CarAttemptRecord) -> CarAttemptRecord
    ): Long {
        pendingTimeoutFuture?.cancel(false)
        val id = nextAttemptId.getAndIncrement()
        activeAttemptId = id
        val base = transform(
            CarAttemptRecord(
                attemptId = id,
                startTimeMs = nowMs,
                coldStart = !phoneUiCreated.get(),
                lastStepReached = initialStep
            )
        )
        val nextList = (listOf(base) + _attempts.value.filterNot { it.attemptId == id })
            .sortedByDescending { it.startTimeMs }
            .take(MAX_ATTEMPTS)
        _attempts.value = nextList
        enqueuePersistLocked(file, nextList)
        scheduleTimeoutLocked(id)
        return id
    }

    private fun scheduleTimeoutLocked(attemptId: Long) {
        val delay = incompleteTimeoutMs.coerceAtLeast(10L)
        pendingTimeoutFuture = runCatching {
            scheduler.schedule({ evaluateIncompleteTimeout(attemptId) }, delay, TimeUnit.MILLISECONDS)
        }.getOrNull()
    }

    private fun findActiveLocked(): CarAttemptRecord? =
        if (activeAttemptId <= 0L) null else _attempts.value.firstOrNull { it.attemptId == activeAttemptId }

    private fun updateAttemptLocked(file: File, attemptId: Long, transform: (CarAttemptRecord) -> CarAttemptRecord) {
        val list = _attempts.value
        val idx = list.indexOfFirst { it.attemptId == attemptId }
        if (idx < 0) return
        val updated = list.toMutableList()
        updated[idx] = transform(updated[idx])
        _attempts.value = updated
        enqueuePersistLocked(file, updated)
    }

    private fun enqueuePersistLocked(file: File, list: List<CarAttemptRecord>) {
        val seq = CarSessionPersistenceWriter.nextSequenceFor(file)
        val json = serializeJsonArray(list)
        CarSessionPersistenceWriter.enqueueWrite(file, json, seq)
    }

    private val stepOrder = listOf(
        "service_create", "session_create", "on_create_screen",
        "first_template", "surface_available", "first_map_frame"
    )

    private fun promoteStep(existing: String, candidate: String): String {
        val a = stepOrder.indexOf(existing)
        val b = stepOrder.indexOf(candidate)
        return if (b >= a) candidate else existing
    }

    internal fun serializeJsonArray(list: List<CarAttemptRecord>): String = buildString {
        append("[\n")
        list.forEachIndexed { idx, r ->
            if (idx > 0) append(",\n")
            append("  {\"attemptId\":").append(r.attemptId).append(",\"startTimeMs\":").append(r.startTimeMs)
            append(",\"serviceCreateMs\":").append(r.serviceCreateMs).append(",\"sessionCreateMs\":").append(r.sessionCreateMs)
            append(",\"onCreateScreenMs\":").append(r.onCreateScreenMs).append(",\"firstTemplateMs\":").append(r.firstTemplateMs)
            append(",\"firstTemplateScreen\":").append(SimpleFlatJson.quote(r.firstTemplateScreen))
            append(",\"onSurfaceAvailableMs\":").append(r.onSurfaceAvailableMs).append(",\"surfaceWidth\":").append(r.surfaceWidth)
            append(",\"surfaceHeight\":").append(r.surfaceHeight).append(",\"dpi\":").append(r.dpi)
            append(",\"firstMapFrameMs\":").append(r.firstMapFrameMs).append(",\"coldStart\":").append(r.coldStart)
            append(",\"carApiLevel\":").append(r.carApiLevel).append(",\"fgsNote\":").append(SimpleFlatJson.quote(r.fgsNote))
            append(",\"endTimeMs\":").append(r.endTimeMs).append(",\"durationMs\":").append(r.durationMs)
            append(",\"endReason\":").append(SimpleFlatJson.quote(r.endReason))
            append(",\"lastStepReached\":").append(SimpleFlatJson.quote(r.lastStepReached))
            append(",\"incomplete\":").append(r.incomplete).append("}")
        }
        append("\n]")
    }

    internal fun parseJsonArray(raw: String): List<CarAttemptRecord> =
        SimpleFlatJson.splitObjects(raw).mapNotNull { obj ->
            val f = SimpleFlatJson.parseObject(obj)
            val id = f["attemptId"]?.toLongOrNull() ?: return@mapNotNull null
            val start = f["startTimeMs"]?.toLongOrNull() ?: return@mapNotNull null
            CarAttemptRecord(
                attemptId = id,
                startTimeMs = start,
                serviceCreateMs = f["serviceCreateMs"]?.toLongOrNull() ?: 0L,
                sessionCreateMs = f["sessionCreateMs"]?.toLongOrNull() ?: 0L,
                onCreateScreenMs = f["onCreateScreenMs"]?.toLongOrNull() ?: 0L,
                firstTemplateMs = f["firstTemplateMs"]?.toLongOrNull() ?: 0L,
                firstTemplateScreen = f["firstTemplateScreen"] ?: "",
                onSurfaceAvailableMs = f["onSurfaceAvailableMs"]?.toLongOrNull() ?: 0L,
                surfaceWidth = f["surfaceWidth"]?.toIntOrNull() ?: 0,
                surfaceHeight = f["surfaceHeight"]?.toIntOrNull() ?: 0,
                dpi = f["dpi"]?.toIntOrNull() ?: 0,
                firstMapFrameMs = f["firstMapFrameMs"]?.toLongOrNull() ?: 0L,
                coldStart = f["coldStart"] != "false",
                carApiLevel = f["carApiLevel"]?.toIntOrNull() ?: 0,
                fgsNote = f["fgsNote"] ?: "",
                endTimeMs = f["endTimeMs"]?.toLongOrNull() ?: 0L,
                durationMs = f["durationMs"]?.toLongOrNull() ?: 0L,
                endReason = f["endReason"] ?: "",
                lastStepReached = f["lastStepReached"] ?: "service_create",
                incomplete = f["incomplete"] == "true"
            )
        }
}

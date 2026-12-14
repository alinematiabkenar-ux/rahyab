package com.example.util

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Looper
import com.example.diagnostics.AutomotiveDiagnosticsReport
import com.example.diagnostics.SimpleFlatJson
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.i18n.BilingualFormatter
import com.example.navigation.ActiveSessionRecoveryStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RawExitEntry(
    val timestampMs: Long,
    val reasonCode: Int,
    val importance: Int,
    val pssKb: Long,
    val rssKb: Long,
    val description: String,
    val traceStreamProvider: (() -> InputStream?)? = null
)

data class ProcessExitRecord(
    val timestampMs: Long,
    val reasonCode: Int,
    val reasonName: String,
    val importance: Int,
    val importanceName: String,
    val pssKb: Long,
    val rssKb: Long,
    val description: String,
    val navWasActive: Boolean,
    val carSessionWasActive: Boolean,
    val traceFileName: String? = null
) {
    val isCrashOrAnr: Boolean
        get() = reasonCode == ProcessExitRecorder.REASON_CRASH ||
            reasonCode == ProcessExitRecorder.REASON_CRASH_NATIVE ||
            reasonCode == ProcessExitRecorder.REASON_ANR
}

/**
 * R1: Records historical Android process exit reasons (native crashes, ANRs, low-memory kills)
 * on Android 11+ (API 30+) on a background thread without delaying app startup.
 */
object ProcessExitRecorder {
    const val MAX_RECORDS = 10; const val MAX_TRACE_BYTES = 65_536; const val MAX_TRACE_FILES = 5

    const val REASON_UNKNOWN = 0; const val REASON_EXIT_SELF = 1; const val REASON_SIGNALED = 2
    const val REASON_LOW_MEMORY = 3; const val REASON_CRASH = 4; const val REASON_CRASH_NATIVE = 5
    const val REASON_ANR = 6; const val REASON_INITIALIZATION_FAILURE = 7; const val REASON_PERMISSION_CHANGE = 8
    const val REASON_EXCESSIVE_RESOURCE_USAGE = 9; const val REASON_USER_REQUESTED = 10; const val REASON_USER_STOPPED = 11
    const val REASON_DEPENDENCY_DIED = 12; const val REASON_OTHER = 13; const val REASON_FREEZER = 14
    const val REASON_PACKAGE_STATE_CHANGE = 15; const val REASON_PACKAGE_UPDATED = 16

    private const val PREFS_NAME = "rahyab_process_exits"; private const val KEY_LAST_RECORDED_TS = "last_recorded_exit_ts"
    private const val KEY_CAR_SESSION_ACTIVE = "car_session_active"; private const val DIR_DIAGNOSTICS = "diagnostics"
    private const val FILE_EXITS = "process_exits.json"; private const val DIR_TRACES = "exit_traces"

    private val lock = Any()
    private val _records = MutableStateFlow<List<ProcessExitRecord>>(emptyList())
    val records: StateFlow<List<ProcessExitRecord>> = _records.asStateFlow()
    @Volatile private var loadedFromDisk = false

    fun storageFile(filesDir: File): File = File(File(filesDir, DIR_DIAGNOSTICS), FILE_EXITS)
    fun tracesDir(filesDir: File): File = File(File(filesDir, DIR_DIAGNOSTICS), DIR_TRACES)

    fun markCarSessionActive(context: Context, active: Boolean) {
        runCatching { context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_CAR_SESSION_ACTIVE, active).apply() }
    }

    /** Records new historical process exit reasons off the main thread so startup is never delayed. */
    fun recordAsync(
        context: Context,
        onCrashOrAnr: ((ProcessExitRecord) -> Unit)? = null,
        onComplete: ((List<ProcessExitRecord>) -> Unit)? = null
    ): Thread {
        val appCtx = context.applicationContext
        val worker = Thread({
            val recorded = runCatching {
                recordSynchronously(appCtx, onCrashOrAnr = onCrashOrAnr)
            }.getOrDefault(emptyList())
            onComplete?.invoke(recorded)
        }, "rahyab-exit-recorder").apply { isDaemon = true }
        worker.start()
        return worker
    }

    /** Runs synchronously on the caller's thread (called from background worker or unit tests). */
    fun recordSynchronously(
        context: Context,
        provider: () -> List<RawExitEntry> = { querySystemExitInfos(context) },
        onCrashOrAnr: ((ProcessExitRecord) -> Unit)? = null
    ): List<ProcessExitRecord> {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val navWasActive = runCatching { ActiveSessionRecoveryStore(appCtx).readRawSnapshot() != null }.getOrDefault(false)
        val carFlagActive = prefs.getBoolean(KEY_CAR_SESSION_ACTIVE, false)
        val lastCarSessions = runCatching {
            com.example.diagnostics.CarSessionDiagnosticsRecorder.loadFromFile(
                com.example.diagnostics.CarSessionDiagnosticsRecorder.storageFile(appCtx.filesDir)
            )
        }.getOrDefault(emptyList())
        val rawEntries = runCatching { provider() }.getOrDefault(emptyList())

        val newlyRecorded: List<ProcessExitRecord>
        synchronized(lock) {
            val existing = if (loadedFromDisk) _records.value else loadFromFileLocked(storageFile(appCtx.filesDir))
            val lastTs = prefs.getLong(KEY_LAST_RECORDED_TS, 0L)
            val fresh = rawEntries
                .filter { it.timestampMs > lastTs }
                .sortedBy { it.timestampMs }

            if (fresh.isEmpty()) {
                _records.value = existing
                loadedFromDisk = true
                return emptyList()
            }

            val traceFolder = tracesDir(appCtx.filesDir)
            val built = fresh.map { entry ->
                val reasonName = reasonName(entry.reasonCode)
                val traceName = if (
                    (entry.reasonCode == REASON_ANR || entry.reasonCode == REASON_CRASH_NATIVE) &&
                    entry.traceStreamProvider != null
                ) {
                    saveTraceTruncated(traceFolder, reasonName, entry.timestampMs, entry.traceStreamProvider)
                } else {
                    null
                }
                val carNearExit = lastCarSessions.any { s ->
                    entry.timestampMs >= s.startTimeMs &&
                        entry.timestampMs <= s.endTimeMs + 90_000L
                }
                ProcessExitRecord(
                    timestampMs = entry.timestampMs,
                    reasonCode = entry.reasonCode,
                    reasonName = reasonName,
                    importance = entry.importance,
                    importanceName = importanceName(entry.importance),
                    pssKb = entry.pssKb.coerceAtLeast(0L),
                    rssKb = entry.rssKb.coerceAtLeast(0L),
                    description = sanitizeDescription(entry.description),
                    navWasActive = navWasActive,
                    carSessionWasActive = carFlagActive || carNearExit,
                    traceFileName = traceName
                )
            }

            val maxTs = built.maxOf { it.timestampMs }
            val merged = (built + existing)
                .distinctBy { "${it.timestampMs}:${it.reasonCode}" }
                .sortedByDescending { it.timestampMs }
                .take(MAX_RECORDS)

            writeAtomically(storageFile(appCtx.filesDir), encodeRecordsJson(merged))
            prefs.edit()
                .putLong(KEY_LAST_RECORDED_TS, maxTs)
                .putBoolean(KEY_CAR_SESSION_ACTIVE, false)
                .apply()

            _records.value = merged
            loadedFromDisk = true
            newlyRecorded = built.sortedByDescending { it.timestampMs }
        }

        newlyRecorded.forEach { rec ->
            if (rec.isCrashOrAnr) onCrashOrAnr?.invoke(rec)
        }
        return newlyRecorded
    }

    fun ensureLoaded(context: Context): List<ProcessExitRecord> {
        if (loadedFromDisk) return _records.value
        val file = storageFile(context.applicationContext.filesDir)
        return synchronized(lock) {
            if (!loadedFromDisk) {
                _records.value = loadFromFileLocked(file)
                loadedFromDisk = true
            }
            _records.value
        }
    }

    fun isOnMainThread(): Boolean = runCatching {
        Looper.myLooper() == Looper.getMainLooper()
    }.getOrDefault(false)

    private fun querySystemExitInfos(context: Context): List<RawExitEntry> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return emptyList()
        val infos = runCatching {
            am.getHistoricalProcessExitReasons(context.packageName, 0, MAX_RECORDS)
        }.getOrDefault(emptyList())
        return infos.map { info -> info.toRawEntry() }
    }

    private fun ApplicationExitInfo.toRawEntry(): RawExitEntry {
        val infoRef = this
        return RawExitEntry(
            timestampMs = timestamp,
            reasonCode = reason,
            importance = importance,
            pssKb = pss,
            rssKb = rss,
            description = description.orEmpty(),
            traceStreamProvider = if (reason == REASON_ANR || reason == REASON_CRASH_NATIVE) {
                { runCatching { infoRef.traceInputStream }.getOrNull() }
            } else {
                null
            }
        )
    }

    internal fun saveTraceTruncated(
        traceFolder: File,
        reasonName: String,
        timestampMs: Long,
        streamProvider: () -> InputStream?
    ): String? {
        val stream = runCatching { streamProvider() }.getOrNull() ?: return null
        val bytes = stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var remaining = MAX_TRACE_BYTES
            while (remaining > 0) {
                val read = input.read(buf, 0, minOf(buf.size, remaining))
                if (read <= 0) break
                out.write(buf, 0, read)
                remaining -= read
            }
            out.toByteArray()
        }
        if (bytes.isEmpty()) return null
        traceFolder.mkdirs()
        val fileName = "exit_${reasonName.lowercase(Locale.US)}_$timestampMs.txt"
        val target = File(traceFolder, fileName)
        runCatching { target.writeBytes(bytes) }.onFailure { return null }
        pruneOldTraceFiles(traceFolder)
        return fileName
    }

    private fun pruneOldTraceFiles(traceFolder: File) {
        val files = traceFolder.listFiles()?.filter { it.isFile } ?: return
        if (files.size <= MAX_TRACE_FILES) return
        files.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            .drop(MAX_TRACE_FILES)
            .forEach { runCatching { it.delete() } }
    }

    private fun loadFromFileLocked(file: File): List<ProcessExitRecord> {
        if (!file.exists()) return emptyList()
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        return parseRecordsJson(raw).sortedByDescending { it.timestampMs }.take(MAX_RECORDS)
    }

    private fun writeAtomically(target: File, content: String) {
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    internal fun encodeRecordsJson(items: List<ProcessExitRecord>): String = buildString {
        append('[')
        items.forEachIndexed { idx, r ->
            if (idx > 0) append(',')
            append('{')
            append("\"ts\":").append(r.timestampMs)
            append(",\"code\":").append(r.reasonCode)
            append(",\"reason\":").append(SimpleFlatJson.quote(r.reasonName))
            append(",\"imp\":").append(r.importance)
            append(",\"impName\":").append(SimpleFlatJson.quote(r.importanceName))
            append(",\"pss\":").append(r.pssKb)
            append(",\"rss\":").append(r.rssKb)
            append(",\"desc\":").append(SimpleFlatJson.quote(r.description))
            append(",\"nav\":").append(r.navWasActive)
            append(",\"car\":").append(r.carSessionWasActive)
            append(",\"trace\":").append(r.traceFileName?.let { SimpleFlatJson.quote(it) } ?: "null")
            append('}')
        }
        append(']')
    }

    internal fun parseRecordsJson(raw: String): List<ProcessExitRecord> {
        return SimpleFlatJson.splitObjects(raw).mapNotNull { objStr ->
            val m = SimpleFlatJson.parseObject(objStr)
            val ts = m["ts"]?.toLongOrNull() ?: return@mapNotNull null
            val code = m["code"]?.toIntOrNull() ?: REASON_UNKNOWN
            val imp = m["imp"]?.toIntOrNull() ?: 0
            ProcessExitRecord(
                timestampMs = ts,
                reasonCode = code,
                reasonName = m["reason"]?.takeIf { it.isNotBlank() } ?: reasonName(code),
                importance = imp,
                importanceName = m["impName"]?.takeIf { it.isNotBlank() } ?: importanceName(imp),
                pssKb = m["pss"]?.toLongOrNull() ?: 0L,
                rssKb = m["rss"]?.toLongOrNull() ?: 0L,
                description = m["desc"].orEmpty(),
                navWasActive = m["nav"] == "true",
                carSessionWasActive = m["car"] == "true",
                traceFileName = m["trace"]?.takeIf { it.isNotBlank() }
            )
        }
    }

    fun reasonName(code: Int): String = when (code) {
        REASON_EXIT_SELF -> "EXIT_SELF"
        REASON_SIGNALED -> "SIGNALED"
        REASON_LOW_MEMORY -> "LOW_MEMORY"
        REASON_CRASH -> "CRASH"
        REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        REASON_ANR -> "ANR"
        REASON_INITIALIZATION_FAILURE -> "INIT_FAILURE"
        REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCES"
        REASON_USER_REQUESTED -> "USER_REQUESTED"
        REASON_USER_STOPPED -> "USER_STOPPED"
        REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        REASON_OTHER -> "OTHER"
        REASON_FREEZER -> "FREEZER"
        REASON_PACKAGE_STATE_CHANGE -> "PACKAGE_STATE_CHANGE"
        REASON_PACKAGE_UPDATED -> "PACKAGE_UPDATED"
        else -> "UNKNOWN($code)"
    }

    fun importanceName(importance: Int): String = when (importance) {
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "FOREGROUND"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "FOREGROUND_SERVICE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "VISIBLE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE -> "PERCEPTIBLE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> "SERVICE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED -> "CACHED"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE -> "GONE"
        else -> "IMP($importance)"
    }

    private fun sanitizeDescription(raw: String): String {
        return AutomotiveDiagnosticsReport.sanitizeLine(
            raw.replace('\n', ' ').replace('\r', ' ').trim()
        ).take(200)
    }

    fun formatSectionForReport(
        records: List<ProcessExitRecord>,
        strings: AppStrings,
        language: AppLanguage
    ): String = buildString {
        appendLine("[${strings.diagSectionProcessExits}]")
        if (records.isEmpty()) {
            append(strings.diagNoProcessExits)
        } else {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            records.take(MAX_RECORDS).forEachIndexed { idx, r ->
                val ts = BilingualFormatter.localizeDigits(fmt.format(Date(r.timestampMs)), language)
                val pssMb = String.format(Locale.US, "%.1fMB", r.pssKb / 1024.0)
                val rssMb = String.format(Locale.US, "%.1fMB", r.rssKb / 1024.0)
                val tracePart = r.traceFileName?.let { ", trace=$it" }.orEmpty()
                val descPart = r.description.takeIf { it.isNotBlank() }?.let { " | $it" }.orEmpty()
                append("${idx + 1}. $ts | ${r.reasonName} | imp=${r.importanceName} | PSS=$pssMb RSS=$rssMb | nav=${r.navWasActive} car=${r.carSessionWasActive}$tracePart$descPart")
                if (idx < records.take(MAX_RECORDS).lastIndex) appendLine()
            }
        }
    }

    fun resetForTest() {
        synchronized(lock) {
            _records.value = emptyList()
            loadedFromDisk = false
        }
    }
}

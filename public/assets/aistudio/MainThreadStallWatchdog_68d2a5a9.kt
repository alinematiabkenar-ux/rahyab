package com.example.util

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.example.diagnostics.SimpleFlatJson
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.i18n.BilingualFormatter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class MainThreadStallRecord(
    val timestampMs: Long,
    val durationMs: Long,
    val topFrames: List<String>,
    val carSessionConnected: Boolean = false
)

/**
 * Core watchdog engine separated from the Android singleton so unit tests can drive real or
 * virtual clocks and simulated main-thread blocks deterministically.
 */
class MainThreadStallEngine(
    private val tickIntervalMs: Long = MainThreadStallWatchdog.TICK_INTERVAL_MS,
    private val stallThresholdMs: Long = MainThreadStallWatchdog.STALL_THRESHOLD_MS,
    private val maxRecordsPerHour: Int = MainThreadStallWatchdog.MAX_RECORDS_PER_HOUR,
    private val postTick: (Runnable) -> Boolean,
    private val stackTraceProvider: () -> Array<StackTraceElement>,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val isActiveProvider: () -> Boolean,
    private val isCarConnectedProvider: () -> Boolean = { false },
    private val onStallRecorded: (MainThreadStallRecord) -> Unit,
    private val onStallDurationFinalized: ((timestampMs: Long, finalDurationMs: Long) -> Unit)? = null
) {
    private val tickPending = AtomicBoolean(false)
    private val tickPostedAtMs = AtomicLong(0L)
    private val stallCapturedForTick = AtomicBoolean(false)
    private val capturedStallTimestampMs = AtomicLong(0L)
    private val hourlyTimestamps = ArrayDeque<Long>()

    /** Performs one watchdog poll cycle; returns a newly recorded stall if threshold was crossed. */
    fun pollOnce(): MainThreadStallRecord? {
        if (!isActiveProvider()) {
            resetPendingTick()
            return null
        }
        val now = clockMs()
        if (!tickPending.get()) {
            tickPending.set(true)
            tickPostedAtMs.set(now)
            stallCapturedForTick.set(false)
            capturedStallTimestampMs.set(0L)
            val posted = runCatching {
                postTick(Runnable {
                    val finishedAt = clockMs()
                    val startedAt = tickPostedAtMs.get()
                    val capturedTs = capturedStallTimestampMs.get()
                    tickPending.set(false)
                    if (capturedTs > 0L && startedAt > 0L) {
                        val finalDuration = (finishedAt - startedAt).coerceAtLeast(stallThresholdMs)
                        onStallDurationFinalized?.invoke(capturedTs, finalDuration)
                    }
                })
            }.getOrDefault(false)
            if (!posted) {
                tickPending.set(false)
            }
            return null
        }

        val elapsed = now - tickPostedAtMs.get()
        if (elapsed >= stallThresholdMs && stallCapturedForTick.compareAndSet(false, true)) {
            if (!tryAcquireHourlySlot(now)) return null
            val frames = runCatching { stackTraceProvider() }
                .getOrDefault(emptyArray())
                .take(MainThreadStallWatchdog.MAX_STACK_FRAMES)
                .map { it.toString() }
            capturedStallTimestampMs.set(now)
            val record = MainThreadStallRecord(
                timestampMs = now,
                durationMs = elapsed,
                topFrames = frames,
                carSessionConnected = isCarConnectedProvider()
            )
            onStallRecorded(record)
            return record
        }
        return null
    }

    @Synchronized
    private fun tryAcquireHourlySlot(nowMs: Long): Boolean {
        val cutoff = nowMs - MainThreadStallWatchdog.HOUR_MS
        while (hourlyTimestamps.isNotEmpty() && hourlyTimestamps.first() < cutoff) {
            hourlyTimestamps.removeFirst()
        }
        if (hourlyTimestamps.size >= maxRecordsPerHour) return false
        hourlyTimestamps.addLast(nowMs)
        return true
    }

    fun resetPendingTick() {
        tickPending.set(false)
        stallCapturedForTick.set(false)
        capturedStallTimestampMs.set(0L)
    }

    fun tickIntervalMs(): Long = tickIntervalMs
}

/**
 * R4: Captures main-thread stalls (> 700 ms) while the app is in the foreground or an Android Auto
 * car session is connected. Posts a tick every 250 ms from a background daemon thread, captures
 * top 15 stack frames once per stall, and rate-limits to 20 records per rolling hour.
 */
object MainThreadStallWatchdog {
    const val TICK_INTERVAL_MS = 250L
    const val STALL_THRESHOLD_MS = 700L
    const val MAX_STACK_FRAMES = 15
    const val MAX_RECORDS_PER_HOUR = 20
    const val MAX_STORED_RECORDS = 10
    const val HOUR_MS = 3_600_000L

    private const val DIR_DIAGNOSTICS = "diagnostics"
    private const val FILE_STALLS = "main_thread_stalls.json"

    private val lock = Any()
    private val _records = MutableStateFlow<List<MainThreadStallRecord>>(emptyList())
    val records: StateFlow<List<MainThreadStallRecord>> = _records.asStateFlow()

    private val startedActivities = AtomicInteger(0)
    @Volatile private var carSessionConnected = false
    @Volatile private var installed = false
    @Volatile private var loadedFromDisk = false
    @Volatile private var appContextRef: Context? = null
    @Volatile private var workerThread: Thread? = null
    private val wakeLock = Object()

    fun storageFile(filesDir: File): File = File(File(filesDir, DIR_DIAGNOSTICS), FILE_STALLS)

    fun isMonitoringActive(): Boolean = startedActivities.get() > 0 || carSessionConnected

    fun install(application: Application) {
        if (installed) return
        synchronized(lock) {
            if (installed) return
            appContextRef = application.applicationContext
            installed = true
        }
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                startedActivities.incrementAndGet()
                wakeWorker()
            }

            override fun onActivityStopped(activity: Activity) {
                startedActivities.updateAndGet { (it - 1).coerceAtLeast(0) }
                wakeWorker()
            }

            override fun onActivityCreated(a: Activity, b: Bundle?) = Unit
            override fun onActivityResumed(a: Activity) = Unit
            override fun onActivityPaused(a: Activity) = Unit
            override fun onActivitySaveInstanceState(a: Activity, out: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = Unit
        })
        startWorkerThread()
    }

    fun setCarSessionConnected(connected: Boolean) {
        carSessionConnected = connected
        wakeWorker()
    }

    fun setForegroundForTest(foreground: Boolean) {
        startedActivities.set(if (foreground) 1 else 0)
        wakeWorker()
    }

    private fun startWorkerThread() {
        val mainLooper = Looper.getMainLooper() ?: return
        val mainHandler = Handler(mainLooper)
        val engine = MainThreadStallEngine(
            postTick = { r -> mainHandler.post(r) },
            stackTraceProvider = { mainLooper.thread.stackTrace },
            isActiveProvider = { isMonitoringActive() },
            isCarConnectedProvider = { carSessionConnected },
            onStallRecorded = { record -> recordStall(record) },
            onStallDurationFinalized = { ts, dur -> updateStallDuration(ts, dur) }
        )
        val t = Thread({
            while (installed) {
                if (!isMonitoringActive()) {
                    engine.resetPendingTick()
                    synchronized(wakeLock) {
                        if (!isMonitoringActive() && installed) {
                            runCatching { wakeLock.wait(5_000L) }
                        }
                    }
                    continue
                }
                runCatching { engine.pollOnce() }
                runCatching { Thread.sleep(TICK_INTERVAL_MS) }
            }
        }, "rahyab-stall-watchdog").apply { isDaemon = true }
        workerThread = t
        t.start()
    }

    private fun wakeWorker() {
        synchronized(wakeLock) { wakeLock.notifyAll() }
    }

    fun recordStall(record: MainThreadStallRecord) {
        val updated = synchronized(lock) {
            val next = (listOf(record) + _records.value).take(MAX_STORED_RECORDS)
            _records.value = next
            loadedFromDisk = true
            next
        }
        persistToDisk(updated)
    }

    fun updateStallDuration(timestampMs: Long, finalDurationMs: Long) {
        val updated = synchronized(lock) {
            val cur = _records.value
            val idx = cur.indexOfFirst { it.timestampMs == timestampMs }
            if (idx < 0 || cur[idx].durationMs >= finalDurationMs) return
            val mutable = cur.toMutableList()
            mutable[idx] = cur[idx].copy(durationMs = finalDurationMs)
            _records.value = mutable
            mutable
        }
        persistToDisk(updated)
    }

    fun ensureLoaded(context: Context): List<MainThreadStallRecord> {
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

    private fun persistToDisk(items: List<MainThreadStallRecord>) {
        val filesDir = appContextRef?.filesDir ?: return
        val target = storageFile(filesDir)
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            val json = encodeJson(items)
            tmp.writeText(json, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(json, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun loadFromFileLocked(file: File): List<MainThreadStallRecord> {
        if (!file.exists()) return emptyList()
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return emptyList()
        return parseJson(raw).sortedByDescending { it.timestampMs }.take(MAX_STORED_RECORDS)
    }

    internal fun encodeJson(items: List<MainThreadStallRecord>): String = buildString {
        append('[')
        items.forEachIndexed { idx, r ->
            if (idx > 0) append(',')
            append("{\"ts\":").append(r.timestampMs)
            append(",\"dur\":").append(r.durationMs)
            append(",\"car\":").append(r.carSessionConnected)
            append(",\"stack\":").append(SimpleFlatJson.quote(r.topFrames.joinToString("\n")))
            append('}')
        }
        append(']')
    }

    internal fun parseJson(raw: String): List<MainThreadStallRecord> =
        SimpleFlatJson.splitObjects(raw).mapNotNull { obj ->
            val m = SimpleFlatJson.parseObject(obj)
            val ts = m["ts"]?.toLongOrNull() ?: return@mapNotNull null
            val dur = m["dur"]?.toLongOrNull() ?: 0L
            val stack = m["stack"].orEmpty().split('\n').filter { it.isNotBlank() }.take(MAX_STACK_FRAMES)
            MainThreadStallRecord(ts, dur, stack, m["car"] == "true")
        }

    fun formatSectionForReport(
        records: List<MainThreadStallRecord>,
        strings: AppStrings,
        language: AppLanguage
    ): String = buildString {
        appendLine("[${strings.diagSectionMainThreadStalls}]")
        if (records.isEmpty()) {
            append(strings.diagNoMainThreadStalls)
        } else {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            records.take(MAX_STORED_RECORDS).forEachIndexed { idx, r ->
                val ts = BilingualFormatter.localizeDigits(fmt.format(Date(r.timestampMs)), language)
                appendLine("${idx + 1}. $ts | ${r.durationMs}ms | car=${r.carSessionConnected}")
                r.topFrames.take(MAX_STACK_FRAMES).forEach { frame ->
                    appendLine("   at $frame")
                }
            }
        }
    }.trimEnd()

    fun resetForTest() {
        synchronized(lock) {
            _records.value = emptyList()
            loadedFromDisk = false
            startedActivities.set(0)
            carSessionConnected = false
        }
    }
}

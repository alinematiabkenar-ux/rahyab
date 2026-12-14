package com.example.diagnostics

import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * A1/A2: Single serialized, non-blocking background persistence writer for diagnostics files.
 *
 * Guarantees:
 * - Zero disk I/O on the Android main thread or inside any diagnostics store lock.
 * - Monotonic per-file write sequence numbers prevent stale writes from overwriting newer data.
 * - Crash-safe atomic replacement (`*.tmp` + best-effort `fd.sync()` + rename).
 * - Storage failures / full-disk / read-only errors are caught cleanly without disrupting navigation.
 */
object CarSessionPersistenceWriter {

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "rahyab-diag-writer").apply { isDaemon = true }
    }

    private val latestSequenceByPath = ConcurrentHashMap<String, AtomicLong>()
    private val _writeFailureCount = AtomicInteger(0)
    private val _completedWriteCount = AtomicLong(0L)

    @Volatile
    internal var testWriteInterceptor: ((File, String) -> Boolean)? = null

    val writeFailureCount: Int get() = _writeFailureCount.get()
    val completedWriteCount: Long get() = _completedWriteCount.get()

    fun nextSequenceFor(file: File): Long =
        latestSequenceByPath.computeIfAbsent(file.absolutePath) { AtomicLong(0L) }.incrementAndGet()

    fun enqueueWrite(file: File, content: String, sequence: Long = nextSequenceFor(file)) {
        val pathKey = file.absolutePath
        runCatching {
            executor.execute {
                val latest = latestSequenceByPath[pathKey]?.get() ?: sequence
                if (sequence < latest) return@execute // Superseded by a newer snapshot
                writeAtomicallySync(file, content)
            }
        }.onFailure {
            _writeFailureCount.incrementAndGet()
        }
    }

    fun enqueueLoad(file: File, onLoaded: (String?) -> Unit) {
        runCatching {
            executor.execute {
                val raw = readSafelySync(file)
                onLoaded(raw)
            }
        }
    }

    fun readSafelySync(file: File): String? = runCatching {
        if (file.isFile && file.length() > 0L) {
            file.readText(Charsets.UTF_8)
        } else {
            val tmp = File(file.parentFile, "${file.name}.tmp")
            if (tmp.isFile && tmp.length() > 0L) tmp.readText(Charsets.UTF_8) else null
        }
    }.getOrNull()

    fun writeAtomicallySync(file: File, content: String): Boolean {
        val interceptor = testWriteInterceptor
        if (interceptor != null) {
            return runCatching {
                val ok = interceptor(file, content)
                if (ok) _completedWriteCount.incrementAndGet() else _writeFailureCount.incrementAndGet()
                ok
            }.getOrElse {
                _writeFailureCount.incrementAndGet()
                false
            }
        }
        return runCatching {
            val parent = file.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
                _writeFailureCount.incrementAndGet()
                return@runCatching false
            }
            val tmp = File(parent, "${file.name}.tmp")
            FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!tmp.renameTo(file)) {
                // Fallback when target cannot be atomically replaced directly on some filesystems
                FileOutputStream(file).use { fos ->
                    fos.write(content.toByteArray(Charsets.UTF_8))
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                tmp.delete()
            }
            _completedWriteCount.incrementAndGet()
            true
        }.getOrElse {
            _writeFailureCount.incrementAndGet()
            false
        }
    }

    fun awaitIdle(timeoutMs: Long = 5_000L): Boolean {
        val latch = CountDownLatch(1)
        runCatching { executor.execute { latch.countDown() } }.onFailure { return false }
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    fun resetMetricsForTest() {
        latestSequenceByPath.clear()
        _writeFailureCount.set(0)
        _completedWriteCount.set(0L)
        testWriteInterceptor = null
    }
}

package com.example.data.packs

import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Caches [ValhallaPerStateStorage.isReadableValhallaTar] keyed by `(path, size, lastModified)`
 * and tracks per-state Diagnostics routing self-test failures bound to the tar's modification
 * timestamp (STABILITY1 B6). Never reads tar headers synchronously on the Android main thread.
 */
object ValhallaTarReadabilityCache {

    private data class TarMetaKey(val length: Long, val lastModified: Long)
    private data class SelfTestRecord(val tarLastModifiedMs: Long, val passed: Boolean)

    private val readabilityCache = ConcurrentHashMap<String, Pair<TarMetaKey, Boolean>>()
    private val selfTestByState = ConcurrentHashMap<String, SelfTestRecord>()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun isReadable(
        tarFile: File,
        onAsyncWarmComplete: (() -> Unit)? = null
    ): Boolean {
        if (!ValhallaPerStateStorage.isValidValhallaTar(tarFile)) return false
        val path = tarFile.absolutePath
        val key = TarMetaKey(tarFile.length(), tarFile.lastModified())
        readabilityCache[path]?.let { (cachedKey, readable) ->
            if (cachedKey == key) return readable
        }
        if (isAndroidMainThread()) {
            // Never perform tar header I/O on the main thread; pre-warm asynchronously.
            ioScope.launch {
                val readable = ValhallaPerStateStorage.isReadableValhallaTar(tarFile)
                readabilityCache[path] = key to readable
                onAsyncWarmComplete?.invoke()
            }
            return false
        }
        val readable = ValhallaPerStateStorage.isReadableValhallaTar(tarFile)
        readabilityCache[path] = key to readable
        return readable
    }

    fun recordSelfTestResult(stateCode: String, tarLastModifiedMs: Long, passed: Boolean) {
        val code = stateCode.trim().lowercase()
        if (code.isEmpty()) return
        selfTestByState[code] = SelfTestRecord(tarLastModifiedMs = tarLastModifiedMs, passed = passed)
    }

    fun hasFailedRoutingSelfTestSinceModified(stateCode: String, currentTarLastModifiedMs: Long): Boolean {
        val rec = selfTestByState[stateCode.trim().lowercase()] ?: return false
        if (rec.passed) return false
        return rec.tarLastModifiedMs == currentTarLastModifiedMs
    }

    fun invalidateFile(tarFile: File) {
        readabilityCache.remove(tarFile.absolutePath)
    }

    fun clearForTest() {
        readabilityCache.clear()
        selfTestByState.clear()
    }

    private fun isAndroidMainThread(): Boolean = runCatching {
        val mainLooper = Looper.getMainLooper()
        mainLooper != null && Thread.currentThread() === mainLooper.thread
    }.getOrDefault(false)
}

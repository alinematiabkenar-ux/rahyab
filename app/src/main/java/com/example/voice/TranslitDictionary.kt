package com.example.voice

import android.content.Context
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.zip.GZIPInputStream

/**
 * T1: Compact, zero-per-entry-String binary-search dictionary for English->Persian phonetic
 * street-name transliteration (`en_fa_names.tsv.gz`, ~135k sorted rows).
 */
class TranslitDictionary private constructor(
    private val keyChars: CharArray,
    private val keyOffsets: IntArray,
    private val valChars: CharArray,
    private val valOffsets: IntArray,
    val size: Int
) {
    fun lookup(lowerKey: String): String? {
        if (size == 0 || lowerKey.isEmpty()) return null
        var lo = 0
        var hi = size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = compareKeyAt(mid, lowerKey)
            when {
                cmp < 0 -> lo = mid + 1
                cmp > 0 -> hi = mid - 1
                else -> {
                    val vStart = valOffsets[mid]
                    val vEnd = valOffsets[mid + 1]
                    return String(valChars, vStart, vEnd - vStart)
                }
            }
        }
        return null
    }

    private fun compareKeyAt(index: Int, query: String): Int {
        val kStart = keyOffsets[index]
        val kLen = keyOffsets[index + 1] - kStart
        val qLen = query.length
        val minLen = minOf(kLen, qLen)
        for (i in 0 until minLen) {
            val diff = keyChars[kStart + i].code - query[i].code
            if (diff != 0) return diff
        }
        return kLen - qLen
    }

    companion object {
        private class CharBuf(initialCap: Int) {
            var data = CharArray(initialCap)
            var len = 0
            fun append(s: String, start: Int, end: Int) {
                val add = end - start
                if (len + add > data.size) {
                    var next = data.size * 2
                    while (next < len + add) next *= 2
                    data = data.copyOf(next)
                }
                s.toCharArray(data, len, start, end)
                len += add
            }
            fun toExactArray(): CharArray = if (len == data.size) data else data.copyOf(len)
        }

        private class IntBuf(initialCap: Int) {
            var data = IntArray(initialCap)
            var len = 0
            fun add(v: Int) {
                if (len == data.size) data = data.copyOf(data.size * 2)
                data[len++] = v
            }
            fun toExactArray(): IntArray = if (len == data.size) data else data.copyOf(len)
        }

        fun fromMap(entries: Map<String, String>): TranslitDictionary {
            val sorted = entries.entries
                .map { it.key.trim().lowercase() to it.value.trim() }
                .filter { it.first.isNotEmpty() && it.second.isNotEmpty() }
                .sortedBy { it.first }
            val kBuf = CharBuf(sorted.sumOf { it.first.length }.coerceAtLeast(16))
            val vBuf = CharBuf(sorted.sumOf { it.second.length }.coerceAtLeast(16))
            val kOff = IntArray(sorted.size + 1)
            val vOff = IntArray(sorted.size + 1)
            sorted.forEachIndexed { idx, (k, v) ->
                kOff[idx] = kBuf.len; vOff[idx] = vBuf.len
                kBuf.append(k, 0, k.length); vBuf.append(v, 0, v.length)
            }
            kOff[sorted.size] = kBuf.len; vOff[sorted.size] = vBuf.len
            return TranslitDictionary(kBuf.toExactArray(), kOff, vBuf.toExactArray(), vOff, sorted.size)
        }

        fun loadFromStream(input: InputStream): TranslitDictionary {
            val bis = java.io.BufferedInputStream(input, 32 * 1024)
            bis.mark(4)
            val b0 = bis.read()
            val b1 = bis.read()
            bis.reset()
            return if (b0 == 0x1F && b1 == 0x8B) {
                GZIPInputStream(bis, 32 * 1024).use { gz ->
                    loadFromReader(BufferedReader(InputStreamReader(gz, Charsets.UTF_8), 32 * 1024))
                }
            } else {
                BufferedReader(InputStreamReader(bis, Charsets.UTF_8), 32 * 1024).use { reader ->
                    loadFromReader(reader)
                }
            }
        }

        fun loadFromGzipStream(input: InputStream): TranslitDictionary =
            GZIPInputStream(input, 32 * 1024).use { gz -> loadFromReader(BufferedReader(InputStreamReader(gz, Charsets.UTF_8), 32 * 1024)) }

        fun loadFromReader(reader: BufferedReader): TranslitDictionary {
            val kBuf = CharBuf(1_150_000)
            val vBuf = CharBuf(1_350_000)
            val kOff = IntBuf(140_000)
            val vOff = IntBuf(140_000)
            var count = 0
            var prevStart = 0
            var prevLen = 0
            var sorted = true
            var line = reader.readLine()
            while (line != null) {
                val tab = line.indexOf('\t')
                if (tab > 0 && tab < line.length - 1) {
                    val keyStart = kBuf.len; val keyLen = tab
                    kOff.add(keyStart); vOff.add(vBuf.len)
                    kBuf.append(line, 0, tab); vBuf.append(line, tab + 1, line.length)
                    if (sorted && count > 0 && compareSlices(kBuf.data, prevStart, prevLen, kBuf.data, keyStart, keyLen) > 0) sorted = false
                    prevStart = keyStart; prevLen = keyLen; count++
                }
                line = reader.readLine()
            }
            kOff.add(kBuf.len); vOff.add(vBuf.len)
            if (sorted) return TranslitDictionary(kBuf.toExactArray(), kOff.toExactArray(), vBuf.toExactArray(), vOff.toExactArray(), count)
            val map = LinkedHashMap<String, String>(count)
            for (i in 0 until count) map[String(kBuf.data, kOff.data[i], kOff.data[i + 1] - kOff.data[i])] = String(vBuf.data, vOff.data[i], vOff.data[i + 1] - vOff.data[i])
            return fromMap(map)
        }

        private fun compareSlices(a: CharArray, aStart: Int, aLen: Int, b: CharArray, bStart: Int, bLen: Int): Int {
            val minLen = minOf(aLen, bLen)
            for (i in 0 until minLen) {
                val d = a[aStart + i].code - b[bStart + i].code
                if (d != 0) return d
            }
            return aLen - bLen
        }
    }
}

/** Lazy background loader keeping the transliteration dictionary in memory while navigating. */
object TranslitDictionaryHolder {
    const val RETRY_COOLDOWN_MS = 60_000L
    const val DIAG_DICT_MISSING_PREFIX = "translit_dictionary_missing"
    val ASSET_PATHS = listOf(
        "translit/en_fa_names.tsv",
        "translit/en_fa_names.tsv.gz",
        "en_fa_names.tsv",
        "en_fa_names.tsv.gz"
    )
    private val loadLock = Any()
    private val futureLock = Any()
    private val loaderExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RahYab-TranslitDict").apply { isDaemon = true }
    }

    @Volatile private var loaded: TranslitDictionary? = null
    @Volatile private var loadedAssetPath: String? = null
    @Volatile private var testOverride: TranslitDictionary? = null
    @Volatile private var lastFailureMs: Long = 0L
    @Volatile private var inFlightFuture: Future<TranslitDictionary?>? = null
    @Volatile private var nowMsProvider: () -> Long = { System.currentTimeMillis() }
    @Volatile private var assetOpenerOverride: ((String) -> InputStream)? = null

    fun currentOrNull(): TranslitDictionary? = testOverride ?: loaded
    fun loadedAssetPathOrNull(): String? = loadedAssetPath

    fun preloadAsync(context: Context) {
        if (testOverride != null || loaded != null) return
        preloadFuture(context)
    }

    fun preloadFuture(context: Context): Future<TranslitDictionary?> {
        currentOrNull()?.let { d -> return java.util.concurrent.CompletableFuture.completedFuture(d) }
        val now = nowMsProvider()
        val failedAt = lastFailureMs
        if (failedAt > 0L && (now - failedAt) < RETRY_COOLDOWN_MS) {
            return java.util.concurrent.CompletableFuture.completedFuture(null)
        }
        synchronized(futureLock) {
            currentOrNull()?.let { d -> return java.util.concurrent.CompletableFuture.completedFuture(d) }
            inFlightFuture?.takeIf { !it.isDone }?.let { return it }
            val appCtx = context.applicationContext
            val submitted = loaderExecutor.submit(Callable {
                val result = getOrLoad(appCtx)
                if (result == null) synchronized(futureLock) { inFlightFuture = null }
                result
            })
            inFlightFuture = submitted
            return submitted
        }
    }

    fun getOrLoad(context: Context): TranslitDictionary? {
        testOverride?.let { return it }
        loaded?.let { return it }
        synchronized(loadLock) {
            testOverride?.let { return it }
            loaded?.let { return it }
            val now = nowMsProvider()
            if (lastFailureMs > 0L && (now - lastFailureMs) < RETRY_COOLDOWN_MS) return null
            val opener: (String) -> InputStream = assetOpenerOverride ?: { path -> context.applicationContext.assets.open(path) }
            val failureReasons = mutableListOf<String>()
            for (path in ASSET_PATHS) {
                val outcome = runCatching { opener(path).use { TranslitDictionary.loadFromStream(it) } }
                val dict = outcome.getOrNull()
                if (dict != null && dict.size > 0) {
                    loaded = dict
                    loadedAssetPath = path
                    lastFailureMs = 0L
                    VoiceDiagnosticsStore.recordDictionaryLoaded(dict.size, path)
                    return dict
                }
                val err = outcome.exceptionOrNull()
                failureReasons += if (err != null) "$path:${err.javaClass.simpleName}" else "$path:empty"
            }
            lastFailureMs = now
            val reason = failureReasons.joinToString("; ").ifBlank { "no_matching_asset" }
            VoiceDiagnosticsStore.recordDictionaryMissing(reason)
            runCatching {
                com.example.util.CrashLogManager.logError(
                    context = context.applicationContext,
                    tag = "TranslitDictionary",
                    message = "$DIAG_DICT_MISSING_PREFIX: $reason",
                    timestampMs = now
                )
            }
            return null
        }
    }

    /** R2: Drops the in-memory dictionary under critical memory pressure; reloads lazily on next lookup. */
    fun dropCachedDictionary(): Boolean {
        synchronized(futureLock) { inFlightFuture = null }
        synchronized(loadLock) {
            val had = loaded != null
            loaded = null
            loadedAssetPath = null
            lastFailureMs = 0L
            return had
        }
    }

    fun setForTest(dict: TranslitDictionary?) { testOverride = dict }
    fun setTestHooks(nowMs: (() -> Long)? = null, assetOpener: ((String) -> InputStream)? = null) {
        nowMsProvider = nowMs ?: { System.currentTimeMillis() }
        assetOpenerOverride = assetOpener
    }
    fun resetForTest() {
        synchronized(futureLock) { inFlightFuture = null }
        synchronized(loadLock) {
            loaded = null
            loadedAssetPath = null
            testOverride = null
            lastFailureMs = 0L
            nowMsProvider = { System.currentTimeMillis() }
            assetOpenerOverride = null
        }
    }
}

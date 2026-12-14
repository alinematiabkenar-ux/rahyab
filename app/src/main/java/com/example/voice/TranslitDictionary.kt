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
    private val ASSET_PATHS = listOf("translit/en_fa_names.tsv.gz", "en_fa_names.tsv.gz")
    private val loadLock = Any()
    private val futureLock = Any()
    private val loaderExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RahYab-TranslitDict").apply { isDaemon = true }
    }

    @Volatile private var loaded: TranslitDictionary? = null
    @Volatile private var testOverride: TranslitDictionary? = null
    @Volatile private var loadAttempted = false
    @Volatile private var inFlightFuture: Future<TranslitDictionary?>? = null

    fun currentOrNull(): TranslitDictionary? = testOverride ?: loaded

    fun preloadAsync(context: Context) {
        if (testOverride != null || loaded != null) return
        preloadFuture(context)
    }

    fun preloadFuture(context: Context): Future<TranslitDictionary?> {
        currentOrNull()?.let { d -> return java.util.concurrent.CompletableFuture.completedFuture(d) }
        synchronized(futureLock) {
            currentOrNull()?.let { d -> return java.util.concurrent.CompletableFuture.completedFuture(d) }
            inFlightFuture?.let { return it }
            val appCtx = context.applicationContext
            return loaderExecutor.submit(Callable { getOrLoad(appCtx) }).also { inFlightFuture = it }
        }
    }

    fun getOrLoad(context: Context): TranslitDictionary? {
        testOverride?.let { return it }
        loaded?.let { return it }
        synchronized(loadLock) {
            testOverride?.let { return it }
            loaded?.let { return it }
            if (loadAttempted) return null
            loadAttempted = true
            val assets = context.applicationContext.assets
            for (path in ASSET_PATHS) {
                val dict = runCatching { assets.open(path).use { TranslitDictionary.loadFromGzipStream(it) } }.getOrNull()
                if (dict != null) { loaded = dict; return dict }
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
            loadAttempted = false
            return had
        }
    }

    fun setForTest(dict: TranslitDictionary?) { testOverride = dict }
    fun resetForTest() {
        synchronized(futureLock) { inFlightFuture = null }
        synchronized(loadLock) { loaded = null; testOverride = null; loadAttempted = false }
    }
}

package com.example.voice

import java.util.concurrent.Executors
import kotlin.math.roundToInt

data class PrerenderCacheKey(
    val normalizedText: String, val voiceId: String, val rateHundredths: Int,
    val streetNameMode: String = "", val dictionaryLoaded: Boolean = false
)

/**
 * V5: Thread-safe 8-clip LRU PCM cache with background pre-rendering of the next 2 planned phrases
 * so live navigation cues start in < 150 ms.
 */
class VoicePrerenderCache(
    private val maxEntries: Int = MAX_CACHE_ENTRIES
) {
    private val lock = Any()
    private val lru = object : LinkedHashMap<PrerenderCacheKey, SynthesizedPcm>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<PrerenderCacheKey, SynthesizedPcm>?): Boolean =
            size > maxEntries
    }
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RahYab-VoicePrerender").apply { isDaemon = true }
    }

    fun makeKey(
        normalizedText: String, voiceId: String, speechRate: Float,
        streetNameMode: String = "", dictionaryLoaded: Boolean = false
    ): PrerenderCacheKey = PrerenderCacheKey(
        normalizedText, voiceId, (SherpaOfflineTtsEngine.clampSpeechRate(speechRate) * 100f).roundToInt(),
        streetNameMode, dictionaryLoaded
    )

    fun get(key: PrerenderCacheKey): SynthesizedPcm? = synchronized(lock) { lru[key] }
    fun put(key: PrerenderCacheKey, pcm: SynthesizedPcm) { synchronized(lock) { lru[key] = pcm } }
    fun size(): Int = synchronized(lock) { lru.size }
    fun clear() = synchronized(lock) { lru.clear() }

    /** Pre-renders up to the next 2 planned phrases off the main/playback thread. */
    fun prerenderPlannedAsync(
        plannedPhrases: List<String>, voiceId: String, speechRate: Float, streetNameMode: String = "",
        dictionaryLoaded: Boolean = false, synthesize: (String) -> SynthesizedPcm?
    ) {
        val targets = plannedPhrases.filter { it.isNotBlank() }.distinct().take(MAX_PRERENDER_AHEAD)
        if (targets.isEmpty()) return
        executor.execute {
            for (phrase in targets) {
                val key = makeKey(phrase, voiceId, speechRate, streetNameMode, dictionaryLoaded)
                if (get(key) != null) continue
                val pcm = runCatching { synthesize(phrase) }.getOrNull() ?: continue
                if (pcm.samples.isNotEmpty()) put(key, pcm)
            }
        }
    }

    companion object {
        const val MAX_CACHE_ENTRIES = 8
        const val MAX_PRERENDER_AHEAD = 2
    }
}

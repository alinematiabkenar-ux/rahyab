package com.example.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque

enum class VoiceUtteranceStatus {
    COMPLETED,
    INTERRUPTED,
    FALLBACK_SYSTEM_TTS,
    DROPPED_STALE,
    FAILED
}

data class VoiceUtteranceDiag(
    val timestampMs: Long,
    val textPreview: String,
    val engineUsed: String,
    val voiceId: String,
    val synthesisMs: Long,
    val rtf: Double,
    val startLatencyMs: Long,
    val playbackMs: Long,
    val status: VoiceUtteranceStatus,
    val reason: String = "",
    val cacheHit: Boolean = false
)

data class OfflineVoiceDiagnosticsSnapshot(
    val activeEngine: String = "System TTS",
    val activeVoiceLabel: String = "System default",
    val modelLoadTimeMs: Long = 0L,
    val abiFallbackNotice: String? = null,
    val lastFallbackReason: String? = null,
    val recentUtterances: List<VoiceUtteranceDiag> = emptyList(),
    val dictionaryLoadedCount: Int = 0,
    val dictionaryAssetPath: String? = null,
    val dictionaryError: String? = null,
    val prerenderCacheHits: Int = 0
)

/**
 * V11: Thread-safe ring buffer (last 20 utterances) and active engine telemetry
 * displayed in the Diagnostics "Voice" section.
 */
object VoiceDiagnosticsStore {
    const val MAX_UTTERANCES = 20

    private val lock = Any()
    private val ring = ArrayDeque<VoiceUtteranceDiag>(MAX_UTTERANCES)
    private val _snapshot = MutableStateFlow(OfflineVoiceDiagnosticsSnapshot())
    val snapshot: StateFlow<OfflineVoiceDiagnosticsSnapshot> = _snapshot.asStateFlow()

    fun updateActiveEngine(engine: String, voiceLabel: String, modelLoadTimeMs: Long? = null) {
        synchronized(lock) {
            val cur = _snapshot.value
            _snapshot.value = cur.copy(
                activeEngine = engine,
                activeVoiceLabel = voiceLabel,
                modelLoadTimeMs = modelLoadTimeMs ?: cur.modelLoadTimeMs
            )
        }
    }

    fun recordAbiUnsupported(reason: String) {
        synchronized(lock) {
            val cur = _snapshot.value
            _snapshot.value = cur.copy(
                abiFallbackNotice = reason,
                lastFallbackReason = reason
            )
        }
    }

    fun recordFallbackReason(reason: String) {
        synchronized(lock) {
            val cur = _snapshot.value
            _snapshot.value = cur.copy(lastFallbackReason = reason)
        }
    }

    fun recordDictionaryLoaded(entryCount: Int, assetPath: String) {
        synchronized(lock) {
            val cur = _snapshot.value
            _snapshot.value = cur.copy(
                dictionaryLoadedCount = entryCount.coerceAtLeast(0),
                dictionaryAssetPath = assetPath,
                dictionaryError = null
            )
        }
    }

    fun recordDictionaryMissing(reason: String) {
        synchronized(lock) {
            val cur = _snapshot.value
            val clean = reason.trim().ifBlank { "unknown" }
            val formatted = if (clean.startsWith("translit_dictionary_missing:")) clean
            else "translit_dictionary_missing: $clean"
            _snapshot.value = cur.copy(
                dictionaryLoadedCount = 0,
                dictionaryAssetPath = null,
                dictionaryError = formatted
            )
        }
    }

    fun formatDictionaryStatus(snap: OfflineVoiceDiagnosticsSnapshot = _snapshot.value): String = when {
        snap.dictionaryLoadedCount > 0 -> "loaded (${snap.dictionaryLoadedCount} entries)"
        !snap.dictionaryError.isNullOrBlank() -> snap.dictionaryError
        else -> "not loaded"
    }

    fun recordUtterance(entry: VoiceUtteranceDiag) {
        synchronized(lock) {
            if (ring.size >= MAX_UTTERANCES) ring.removeFirst()
            ring.addLast(entry)
            val cur = _snapshot.value
            _snapshot.value = cur.copy(
                recentUtterances = ring.toList().reversed(),
                prerenderCacheHits = cur.prerenderCacheHits + if (entry.cacheHit) 1 else 0
            )
        }
    }

    fun clearForTest() {
        synchronized(lock) {
            ring.clear()
            _snapshot.value = OfflineVoiceDiagnosticsSnapshot()
        }
    }
}

package com.example.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque

data class TranslitDiagEntry(
    val original: String,
    val persian: String
)

data class VoiceTranslitDiagSnapshot(
    val recentTransliterations: List<TranslitDiagEntry> = emptyList(),
    val unknownWords: List<String> = emptyList()
)

/**
 * T1: Thread-safe ring buffer of the last 20 street-name transliterations and unique unknown words
 * encountered by the rule-based fallback, shown in Diagnostics > Voice.
 */
object VoiceTranslitDiagnosticsStore {
    const val MAX_TRANSLITERATIONS = 20
    const val MAX_UNKNOWN_WORDS = 200

    private val lock = Any()
    private val recent = ArrayDeque<TranslitDiagEntry>(MAX_TRANSLITERATIONS)
    private val unknowns = LinkedHashSet<String>()
    private val _snapshot = MutableStateFlow(VoiceTranslitDiagSnapshot())
    val snapshot: StateFlow<VoiceTranslitDiagSnapshot> = _snapshot.asStateFlow()

    fun recordTransliteration(original: String, persian: String) {
        val origTrim = original.trim()
        val faTrim = persian.trim()
        if (origTrim.isEmpty() || faTrim.isEmpty()) return
        synchronized(lock) {
            val last = recent.peekLast()
            if (last != null && last.original == origTrim && last.persian == faTrim) return
            if (recent.size >= MAX_TRANSLITERATIONS) recent.removeFirst()
            recent.addLast(TranslitDiagEntry(origTrim, faTrim))
            _snapshot.value = _snapshot.value.copy(recentTransliterations = recent.toList().reversed())
        }
    }

    fun recordUnknownWord(word: String) {
        val clean = word.trim().lowercase()
        if (clean.isEmpty()) return
        synchronized(lock) {
            if (unknowns.size >= MAX_UNKNOWN_WORDS && !unknowns.contains(clean)) return
            if (unknowns.add(clean)) {
                _snapshot.value = _snapshot.value.copy(unknownWords = unknowns.toList())
            }
        }
    }

    fun formatUnknownWordsForCopy(): String = synchronized(lock) {
        unknowns.joinToString("\n")
    }

    fun clearForTest() {
        synchronized(lock) {
            recent.clear()
            unknowns.clear()
            _snapshot.value = VoiceTranslitDiagSnapshot()
        }
    }
}

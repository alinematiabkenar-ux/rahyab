package com.example.navigation

/**
 * Selects how RahYab speaks navigation guidance when the app language is Persian.
 *
 * [SYSTEM_TTS] honors Android's currently selected Preferred Text-to-Speech engine.
 * Legacy saved `"builtin_offline"` values transparently migrate to [SYSTEM_TTS].
 */
enum class PersianVoiceMode(val code: String) {
    SYSTEM_TTS("system_tts"),
    ENGLISH_VOICE("english_voice");

    companion object {
        const val LEGACY_BUILTIN_OFFLINE_CODE = "builtin_offline"

        fun fromCode(code: String?, legacyUseEnglishVoiceInPersian: Boolean = false): PersianVoiceMode {
            if (!code.isNullOrBlank()) {
                if (code.equals(LEGACY_BUILTIN_OFFLINE_CODE, ignoreCase = true) ||
                    code.equals("BUILTIN_OFFLINE", ignoreCase = true)
                ) {
                    return SYSTEM_TTS
                }
                entries.firstOrNull { it.code.equals(code, ignoreCase = true) }?.let { return it }
            }
            return if (legacyUseEnglishVoiceInPersian) ENGLISH_VOICE else SYSTEM_TTS
        }
    }
}

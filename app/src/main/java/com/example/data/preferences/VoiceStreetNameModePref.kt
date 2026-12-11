package com.example.data.preferences

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey

enum class PersianStreetNameVoiceMode(val code: String) {
    PERSIAN_VOICE("persian_voice"),
    ENGLISH_VOICE("english_voice");

    companion object {
        fun fromCode(code: String?): PersianStreetNameVoiceMode =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: PERSIAN_VOICE
    }
}

object VoiceStreetNameModePref {
    val KEY_PERSIAN_STREET_NAME_VOICE_MODE = stringPreferencesKey("voice_persian_street_name_mode")
}

suspend fun UserPreferencesRepository.setPersianStreetNameVoiceMode(mode: PersianStreetNameVoiceMode) {
    appContext.rahYabDataStore.edit {
        it[VoiceStreetNameModePref.KEY_PERSIAN_STREET_NAME_VOICE_MODE] = mode.code
    }
}

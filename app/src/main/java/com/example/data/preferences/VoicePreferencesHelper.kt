package com.example.data.preferences

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.example.i18n.AppLanguage
import com.example.voice.PcmAudioDsp
import com.example.voice.SherpaOfflineTtsEngine
import com.example.voice.VoicePackCatalog

enum class VoiceEngineMode(val code: String) {
    BUILT_IN("built_in"),
    SYSTEM("system");

    companion object {
        fun fromCode(code: String?): VoiceEngineMode =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: BUILT_IN
    }
}

enum class EnglishVoiceSource(val code: String) {
    BUILT_IN("built_in"),
    SYSTEM_GOOGLE("system_google");

    companion object {
        fun fromCode(code: String?): EnglishVoiceSource =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: SYSTEM_GOOGLE
    }
}

enum class VoiceLanguageOverride(val code: String) {
    SAME_AS_APP("same_as_app"),
    PERSIAN("persian"),
    ENGLISH("english");

    fun resolveLanguage(appLanguage: AppLanguage): AppLanguage = when (this) {
        SAME_AS_APP -> appLanguage
        PERSIAN -> AppLanguage.PERSIAN
        ENGLISH -> AppLanguage.ENGLISH
    }

    companion object {
        fun fromCode(code: String?): VoiceLanguageOverride =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: SAME_AS_APP
    }
}

/**
 * V8 & V9: Persisted offline/system voice preferences.
 * Applied immediately on the next spoken utterance without restarting navigation.
 */
data class VoicePreferencesConfig(
    val engineMode: VoiceEngineMode = VoiceEngineMode.BUILT_IN,
    val engineUserSelected: Boolean = false,
    val selectedPersianVoiceId: String = VoicePackCatalog.ID_FA_GYRO,
    val englishVoiceSource: EnglishVoiceSource = EnglishVoiceSource.SYSTEM_GOOGLE,
    val voiceLanguageOverride: VoiceLanguageOverride = VoiceLanguageOverride.SAME_AS_APP,
    val speechRate: Float = 1.0f,
    val boostDb: Float = 0f,
    val persianStreetNameMode: PersianStreetNameVoiceMode = PersianStreetNameVoiceMode.PERSIAN_VOICE
)

object VoicePreferencesHelper {
    val KEY_VOICE_ENGINE_MODE = stringPreferencesKey("voice_engine_mode")
    val KEY_VOICE_ENGINE_USER_SELECTED = booleanPreferencesKey("voice_engine_user_selected")
    val KEY_SELECTED_PERSIAN_VOICE_ID = stringPreferencesKey("voice_selected_persian_id")
    val KEY_ENGLISH_VOICE_SOURCE = stringPreferencesKey("voice_english_source")
    val KEY_VOICE_LANGUAGE_OVERRIDE = stringPreferencesKey("voice_language_override")
    val KEY_VOICE_SPEECH_RATE = floatPreferencesKey("voice_speech_rate")
    val KEY_VOICE_BOOST_DB = floatPreferencesKey("voice_boost_db")

    fun readVoicePreferences(prefs: Preferences): VoicePreferencesConfig {
        val rawPersianId = prefs[KEY_SELECTED_PERSIAN_VOICE_ID]
        val validPersianId = if (!rawPersianId.isNullOrBlank() && (VoicePackCatalog.allPersianVoices().any { it.id == rawPersianId } || rawPersianId.startsWith("fa-"))) {
            rawPersianId
        } else {
            VoicePackCatalog.ID_FA_GYRO
        }
        return VoicePreferencesConfig(
            engineMode = VoiceEngineMode.fromCode(prefs[KEY_VOICE_ENGINE_MODE]),
            engineUserSelected = prefs[KEY_VOICE_ENGINE_USER_SELECTED] ?: false,
            selectedPersianVoiceId = validPersianId,
            englishVoiceSource = EnglishVoiceSource.fromCode(prefs[KEY_ENGLISH_VOICE_SOURCE]),
            voiceLanguageOverride = VoiceLanguageOverride.fromCode(prefs[KEY_VOICE_LANGUAGE_OVERRIDE]),
            speechRate = SherpaOfflineTtsEngine.clampSpeechRate(prefs[KEY_VOICE_SPEECH_RATE] ?: 1.0f),
            boostDb = (prefs[KEY_VOICE_BOOST_DB] ?: 0f).coerceIn(PcmAudioDsp.MIN_BOOST_DB, PcmAudioDsp.MAX_BOOST_DB),
            persianStreetNameMode = PersianStreetNameVoiceMode.fromCode(prefs[VoiceStreetNameModePref.KEY_PERSIAN_STREET_NAME_VOICE_MODE])
        )
    }
}

suspend fun UserPreferencesRepository.setVoiceEngineMode(mode: VoiceEngineMode, userInitiated: Boolean = true) {
    appContext.rahYabDataStore.edit {
        it[VoicePreferencesHelper.KEY_VOICE_ENGINE_MODE] = mode.code
        if (userInitiated) it[VoicePreferencesHelper.KEY_VOICE_ENGINE_USER_SELECTED] = true
    }
}

suspend fun UserPreferencesRepository.setSelectedPersianVoiceId(voiceId: String) {
    if (VoicePackCatalog.allPersianVoices().none { it.id == voiceId }) return
    appContext.rahYabDataStore.edit {
        it[VoicePreferencesHelper.KEY_SELECTED_PERSIAN_VOICE_ID] = voiceId
    }
}

suspend fun UserPreferencesRepository.setEnglishVoiceSource(source: EnglishVoiceSource) {
    appContext.rahYabDataStore.edit {
        it[VoicePreferencesHelper.KEY_ENGLISH_VOICE_SOURCE] = source.code
    }
}

suspend fun UserPreferencesRepository.setVoiceLanguageOverride(override: VoiceLanguageOverride) {
    appContext.rahYabDataStore.edit {
        it[VoicePreferencesHelper.KEY_VOICE_LANGUAGE_OVERRIDE] = override.code
    }
}

suspend fun UserPreferencesRepository.setVoiceSpeechRate(rate: Float) {
    val clamped = SherpaOfflineTtsEngine.clampSpeechRate(rate)
    appContext.rahYabDataStore.edit { it[VoicePreferencesHelper.KEY_VOICE_SPEECH_RATE] = clamped }
}

suspend fun UserPreferencesRepository.setVoiceBoostDb(boostDb: Float) {
    val clamped = boostDb.coerceIn(PcmAudioDsp.MIN_BOOST_DB, PcmAudioDsp.MAX_BOOST_DB)
    appContext.rahYabDataStore.edit { it[VoicePreferencesHelper.KEY_VOICE_BOOST_DB] = clamped }
}

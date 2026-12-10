package com.example.ui

import androidx.lifecycle.viewModelScope
import com.example.data.preferences.EnglishVoiceSource
import com.example.data.preferences.VoiceEngineMode
import com.example.data.preferences.VoiceLanguageOverride
import com.example.data.preferences.setEnglishVoiceSource
import com.example.data.preferences.setSelectedPersianVoiceId
import com.example.data.preferences.setVoiceBoostDb
import com.example.data.preferences.setVoiceEngineMode
import com.example.data.preferences.setVoiceLanguageOverride
import com.example.data.preferences.setVoiceSpeechRate
import com.example.i18n.stringsFor
import com.example.navigation.ActiveNavigationState
import com.example.navigation.VoiceGuidanceManager
import com.example.voice.VoicePackCatalog
import com.example.voice.VoicePackManager
import kotlinx.coroutines.launch

internal fun RahYabViewModel.initializeOfflineVoicePacksImpl() {
    voicePackManager.onVoiceInstalledCallback = { spec ->
        viewModelScope.launch {
            if (spec.isPersianCapable) {
                val cfg = settings.value.voiceConfig
                if (!cfg.engineUserSelected) {
                    prefs.setVoiceEngineMode(VoiceEngineMode.BUILT_IN, userInitiated = false)
                }
                if (voicePackManager.getInstalledVoice(cfg.selectedPersianVoiceId) == null) {
                    prefs.setSelectedPersianVoiceId(spec.id)
                }
            }
            val str = stringsFor(settings.value.language)
            val name = if (settings.value.language == com.example.i18n.AppLanguage.PERSIAN) spec.displayNameFa else spec.displayNameEn
            _snackbarMessage.value = str.voicePackInstalledToastFormat.format(name)
        }
    }
}

internal fun RahYabViewModel.downloadVoicePackImpl(voiceId: String, allowMobileData: Boolean = false) {
    val wifiOnly = !allowMobileData && settings.value.wifiOnlyLargeDownloads
    if (wifiOnly && !voicePackManager.isOnWifi()) {
        _snackbarMessage.value = stringsFor(settings.value.language).voiceDownloadWifiRequiredNotice
    }
    voicePackManager.downloadVoice(voiceId = voiceId, wifiOnly = wifiOnly)
}

internal fun RahYabViewModel.cancelVoiceDownloadImpl(voiceId: String) {
    voicePackManager.cancelDownload(voiceId)
}

internal fun RahYabViewModel.deleteVoicePackImpl(voiceId: String) {
    val deleted = voicePackManager.deleteVoice(voiceId)
    if (deleted) {
        val nextFa = voicePackManager.firstInstalledPersianVoiceId()
        if (nextFa != null && settings.value.voiceConfig.selectedPersianVoiceId == voiceId) {
            viewModelScope.launch { prefs.setSelectedPersianVoiceId(nextFa) }
        }
        val str = stringsFor(settings.value.language)
        _snackbarMessage.value = str.voicePackDeletedToast
    }
}

internal fun RahYabViewModel.playVoicePackSampleImpl(voiceId: String) {
    val ok = voiceManager.playBuiltInVoicePackSample(voiceId)
    if (!ok) {
        _snackbarMessage.value = stringsFor(settings.value.language).voiceSampleInitFailedError
    }
}

internal fun RahYabViewModel.setVoiceEngineModeImpl(mode: VoiceEngineMode) {
    viewModelScope.launch { prefs.setVoiceEngineMode(mode, userInitiated = true) }
}

internal fun RahYabViewModel.setSelectedPersianVoiceIdImpl(voiceId: String) {
    viewModelScope.launch {
        prefs.setSelectedPersianVoiceId(voiceId)
        if (voicePackManager.getInstalledVoice(voiceId) != null) {
            prefs.setVoiceEngineMode(VoiceEngineMode.BUILT_IN, userInitiated = true)
        }
    }
}

internal fun RahYabViewModel.setEnglishVoiceSourceImpl(source: EnglishVoiceSource) {
    viewModelScope.launch { prefs.setEnglishVoiceSource(source) }
}

internal fun RahYabViewModel.setVoiceLanguageOverrideImpl(override: VoiceLanguageOverride) {
    viewModelScope.launch { prefs.setVoiceLanguageOverride(override) }
}

internal fun RahYabViewModel.setVoiceSpeechRateImpl(rate: Float) {
    viewModelScope.launch { prefs.setVoiceSpeechRate(rate) }
}

internal fun RahYabViewModel.setVoiceBoostDbImpl(boostDb: Float) {
    viewModelScope.launch { prefs.setVoiceBoostDb(boostDb) }
}

/**
 * V5: Feeds the next 2 planned maneuver phrases to [VoiceGuidanceManager] so they are
 * pre-rendered off the main thread immediately after the current utterance finishes.
 */
internal fun RahYabViewModel.updatePlannedVoicePhrasesImpl(state: ActiveNavigationState) {
    val route = state.route ?: return
    if (!state.isNavigating || state.hasArrived) return
    val idx = state.currentManeuverIndex
    val s = settings.value
    val upcoming = buildList {
        val next1 = route.maneuvers.getOrNull(idx + 1)
        val next2 = route.maneuvers.getOrNull(idx + 2)
        if (next1 != null) {
            add(VoiceGuidanceManager.formatSpokenInstruction(next1, 300.0, s.distanceUnit, s.language, includeLaneGuidance = false))
        }
        if (next2 != null) {
            add(VoiceGuidanceManager.formatSpokenInstruction(next2, 300.0, s.distanceUnit, s.language, includeLaneGuidance = false))
        }
    }
    if (upcoming.isNotEmpty()) {
        voiceManager.updatePlannedNextPhrases(s.language, upcoming)
    }
}

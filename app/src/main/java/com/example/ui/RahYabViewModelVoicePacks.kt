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
import com.example.data.preferences.setPersianStreetNameVoiceMode
import com.example.data.preferences.setVoiceSpeechRate
import com.example.i18n.stringsFor
import com.example.navigation.ActiveNavigationState
import com.example.navigation.VoiceGuidanceManager
import com.example.voice.VoicePackCatalog
import kotlinx.coroutines.launch

internal fun RahYabViewModel.initializeOfflineVoicePacksImpl() {
    setupVoiceFailureHooksAndStartupSelfTestImpl()
    voicePackManager.onVoiceInstalledCallback = { spec ->
        runVoiceSelfTestForPackImpl(spec.id)
        viewModelScope.launch {
            if (spec.isPersianCapable) {
                val cfg = settings.value.voiceConfig
                if (!cfg.engineUserSelected) prefs.setVoiceEngineMode(VoiceEngineMode.BUILT_IN, userInitiated = false)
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

internal fun RahYabViewModel.cancelVoiceDownloadImpl(voiceId: String) = voicePackManager.cancelDownload(voiceId)

internal fun RahYabViewModel.deleteVoicePackImpl(voiceId: String) {
    val deleted = voicePackManager.deleteVoice(voiceId)
    voiceManager.getVoiceSelfTest()?.clearResult(voiceId)
    if (deleted) {
        val nextFa = voicePackManager.firstInstalledPersianVoiceId()
        if (nextFa != null && settings.value.voiceConfig.selectedPersianVoiceId == voiceId) {
            viewModelScope.launch { prefs.setSelectedPersianVoiceId(nextFa) }
        }
        _snackbarMessage.value = stringsFor(settings.value.language).voicePackDeletedToast
    }
}

internal fun RahYabViewModel.playVoicePackSampleImpl(voiceId: String) = playVoicePackSampleWithOutcomeImpl(voiceId)

internal fun RahYabViewModel.setVoiceEngineModeImpl(mode: VoiceEngineMode) { viewModelScope.launch { prefs.setVoiceEngineMode(mode, userInitiated = true) } }
internal fun RahYabViewModel.setSelectedPersianVoiceIdImpl(voiceId: String) {
    viewModelScope.launch {
        prefs.setSelectedPersianVoiceId(voiceId)
        if (voicePackManager.getInstalledVoice(voiceId) != null) { prefs.setVoiceEngineMode(VoiceEngineMode.BUILT_IN, userInitiated = true); runVoiceSelfTestForPackImpl(voiceId) }
    }
}
internal fun RahYabViewModel.setEnglishVoiceSourceImpl(source: EnglishVoiceSource) {
    viewModelScope.launch {
        prefs.setEnglishVoiceSource(source)
        if (source == EnglishVoiceSource.BUILT_IN && voicePackManager.getInstalledVoice(VoicePackCatalog.ID_EN_US) != null) runVoiceSelfTestForPackImpl(VoicePackCatalog.ID_EN_US)
    }
}
internal fun RahYabViewModel.setVoiceLanguageOverrideImpl(override: VoiceLanguageOverride) { viewModelScope.launch { prefs.setVoiceLanguageOverride(override) } }
internal fun RahYabViewModel.setVoiceSpeechRateImpl(rate: Float) { viewModelScope.launch { prefs.setVoiceSpeechRate(rate) } }
internal fun RahYabViewModel.setVoiceBoostDbImpl(boostDb: Float) { viewModelScope.launch { prefs.setVoiceBoostDb(boostDb) } }
internal fun RahYabViewModel.setPersianStreetNameVoiceModeImpl(mode: com.example.data.preferences.PersianStreetNameVoiceMode) { viewModelScope.launch { prefs.setPersianStreetNameVoiceMode(mode) } }

fun extraVoiceManifestStateFlow(vm: RahYabViewModel) = vm.voicePackManager.extraManifestRepo.state
fun extraVoiceStreamingIdFlow(vm: RahYabViewModel) = vm.voicePackManager.extraSamplePlayer.streamingVoiceId
fun isWifiAvailableForVoice(vm: RahYabViewModel): Boolean = vm.voicePackManager.isOnWifi()
fun refreshExtraVoicesManifest(vm: RahYabViewModel) = vm.voicePackManager.extraManifestRepo.refreshAsync()
fun streamExtraVoiceRemoteSample(vm: RahYabViewModel, voiceId: String, sampleUrl: String) {
    vm.voicePackManager.extraSamplePlayer.playRemoteSample(voiceId, sampleUrl) { err -> vm._snackbarMessage.value = stringsFor(vm.settings.value.language).voiceSampleFailedFormat.format(err) }
}

internal fun RahYabViewModel.updatePlannedVoicePhrasesImpl(state: ActiveNavigationState) {
    val route = state.route ?: return
    if (!state.isNavigating || state.hasArrived) return
    val idx = state.currentManeuverIndex; val s = settings.value
    val upcoming = buildList {
        route.maneuvers.getOrNull(idx + 1)?.let { add(VoiceGuidanceManager.formatSpokenInstruction(it, 300.0, s.distanceUnit, s.language, includeLaneGuidance = false)) }
        route.maneuvers.getOrNull(idx + 2)?.let { add(VoiceGuidanceManager.formatSpokenInstruction(it, 300.0, s.distanceUnit, s.language, includeLaneGuidance = false)) }
    }
    if (upcoming.isNotEmpty()) voiceManager.updatePlannedNextPhrases(s.language, upcoming)
}

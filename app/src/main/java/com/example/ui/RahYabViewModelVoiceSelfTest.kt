package com.example.ui

import androidx.lifecycle.viewModelScope
import com.example.i18n.stringsFor
import com.example.voice.VoiceSelfTestResult
import com.example.voice.VoiceSelfTestStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** V2/F3: Runs built-in voice self-tests off main thread and surfaces real failures or fallback notices. */
internal fun voiceSelfTestResultsFlow(vm: RahYabViewModel): StateFlow<Map<String, VoiceSelfTestResult>> =
    vm.voiceManager.getVoiceSelfTest()?.results ?: MutableStateFlow(emptyMap())

internal fun RahYabViewModel.setupVoiceFailureHooksAndStartupSelfTestImpl() {
    voiceManager.setOnBuiltInPersianFailedListener(
        listener = { _snackbarMessage.value = stringsFor(settings.value.language).voiceBuiltInFailedFallbackNotice },
        switched = { alt ->
            val lang = settings.value.language
            val name = if (lang == com.example.i18n.AppLanguage.PERSIAN) alt.displayNameFa else alt.displayNameEn
            _snackbarMessage.value = stringsFor(lang).voiceStatusNotWorkingUsingFormat.format(name)
        }
    )
    viewModelScope.launch {
        val selfTest = voiceManager.getVoiceSelfTest() ?: return@launch
        val selectedId = settings.value.voiceConfig.selectedPersianVoiceId
        val pack = voicePackManager.getInstalledVoice(selectedId) ?: voicePackManager.firstInstalledPersianVoiceId()?.let { voicePackManager.getInstalledVoice(it) }
        if (pack != null && !selfTest.hasResultForCurrentVersion(pack.id)) {
            selfTest.runSelfTestAsync(pack) { res ->
                if (res.status == VoiceSelfTestStatus.FAIL) {
                    val lang = settings.value.language
                    val alt = com.example.voice.PersianVoiceFallbackResolver.findFallbackPack(pack.id, voicePackManager, selfTest)
                    _snackbarMessage.value = if (alt != null) {
                        val name = if (lang == com.example.i18n.AppLanguage.PERSIAN) alt.first.displayNameFa else alt.first.displayNameEn
                        stringsFor(lang).voiceStatusNotWorkingUsingFormat.format(name)
                    } else stringsFor(lang).voiceBuiltInFailedFallbackNotice
                }
            }
        }
    }
}

internal fun RahYabViewModel.runVoiceSelfTestForPackImpl(voiceId: String) {
    val selfTest = voiceManager.getVoiceSelfTest() ?: return
    val pack = voicePackManager.getInstalledVoice(voiceId) ?: return
    selfTest.runSelfTestAsync(pack) { res ->
        if (res.status == VoiceSelfTestStatus.FAIL) {
            _snackbarMessage.value = stringsFor(settings.value.language).voiceStatusNotWorkingFormat.format(res.reason.ifBlank { "unknown" })
        }
    }
}

internal fun RahYabViewModel.playVoicePackSampleWithOutcomeImpl(voiceId: String) {
    voiceManager.playBuiltInVoicePackSample(voiceId) { success, reason ->
        if (!success) _snackbarMessage.value = stringsFor(settings.value.language).voiceSampleFailedFormat.format(reason?.ifBlank { "unknown" } ?: "unknown")
    }
}

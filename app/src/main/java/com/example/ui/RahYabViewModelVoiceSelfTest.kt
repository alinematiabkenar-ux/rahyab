package com.example.ui

import androidx.lifecycle.viewModelScope
import com.example.i18n.stringsFor
import com.example.voice.VoiceSelfTestResult
import com.example.voice.VoiceSelfTestStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * V2: Runs built-in voice self-tests off the main thread (on install, on selection, and once at
 * startup if missing for the current library version) and surfaces real failure reasons via snackbar.
 */
internal fun voiceSelfTestResultsFlow(vm: RahYabViewModel): StateFlow<Map<String, VoiceSelfTestResult>> =
    vm.voiceManager.getVoiceSelfTest()?.results ?: MutableStateFlow(emptyMap())

internal fun RahYabViewModel.setupVoiceFailureHooksAndStartupSelfTestImpl() {
    voiceManager.setOnBuiltInPersianFailedListener {
        val msg = stringsFor(settings.value.language).voiceBuiltInFailedFallbackNotice
        _snackbarMessage.value = msg
    }
    viewModelScope.launch {
        val selfTest = voiceManager.getVoiceSelfTest() ?: return@launch
        val selectedId = settings.value.voiceConfig.selectedPersianVoiceId
        val pack = voicePackManager.getInstalledVoice(selectedId)
            ?: voicePackManager.firstInstalledPersianVoiceId()?.let { voicePackManager.getInstalledVoice(it) }
        if (pack != null && !selfTest.hasResultForCurrentVersion(pack.id)) {
            selfTest.runSelfTestAsync(pack) { res ->
                if (res.status == VoiceSelfTestStatus.FAIL) {
                    _snackbarMessage.value = stringsFor(settings.value.language).voiceBuiltInFailedFallbackNotice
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
            val str = stringsFor(settings.value.language)
            _snackbarMessage.value = str.voiceStatusNotWorkingFormat.format(res.reason.ifBlank { "unknown" })
        }
    }
}

internal fun RahYabViewModel.playVoicePackSampleWithOutcomeImpl(voiceId: String) {
    voiceManager.playBuiltInVoicePackSample(voiceId) { success, reason ->
        if (!success) {
            val str = stringsFor(settings.value.language)
            _snackbarMessage.value = str.voiceSampleFailedFormat.format(reason?.ifBlank { "unknown" } ?: "unknown")
        }
    }
}

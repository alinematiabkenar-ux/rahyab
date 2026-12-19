package com.example.ui

import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.example.data.packs.OutdoorPackManager
import com.example.data.packs.OutdoorQueryOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Extension helpers on [RahYabViewModel] for optional offline Outdoor & Forest pilot packs.
 * Advisory only: never mutates routing, lane guidance, or voice guidance state.
 */
fun RahYabViewModel.setOutdoorOverlayEnabled(enabled: Boolean) {
    viewModelScope.launch {
        app.preferencesRepository.setOutdoorOverlayEnabled(enabled)
        if (!enabled) {
            _outdoorViewportOutcome.value = OutdoorQueryOutcome.NoPackInstalled
        }
    }
}

fun RahYabViewModel.importLocalOutdoorPack(
    uri: Uri,
    packId: String = OutdoorPackManager.OREGON_PILOT_PACK_ID
) {
    viewModelScope.launch {
        val res = app.outdoorPackManager.importLocalPackUri(uri, packId)
        val str = com.example.i18n.stringsFor(settings.value.language)
        if (res.isSuccess) {
            showSnackbar(str.outdoorImportSuccess)
        } else {
            showSnackbar(res.exceptionOrNull()?.message ?: str.outdoorImportFailed)
        }
    }
}

fun RahYabViewModel.deleteOutdoorPack(packId: String = OutdoorPackManager.OREGON_PILOT_PACK_ID) {
    viewModelScope.launch(Dispatchers.IO) {
        app.outdoorPackManager.deletePack(packId)
        app.preferencesRepository.setOutdoorOverlayEnabled(false)
        _outdoorViewportOutcome.value = OutdoorQueryOutcome.NoPackInstalled
    }
}

fun RahYabViewModel.refreshOutdoorViewportFeatures(
    minLat: Double,
    maxLat: Double,
    minLon: Double,
    maxLon: Double
) {
    if (!settings.value.outdoorOverlayEnabled || navigationState.value.route != null) {
        _outdoorViewportOutcome.value = OutdoorQueryOutcome.NoPackInstalled
        return
    }
    val pack = app.outdoorPackManager.getInstalledPack()
    if (pack == null) {
        _outdoorViewportOutcome.value = OutdoorQueryOutcome.NoPackInstalled
        return
    }
    viewModelScope.launch(Dispatchers.IO) {
        _outdoorViewportOutcome.value = app.outdoorPackManager.reader.queryFeaturesInBounds(
            pack = pack,
            minLat = minLat,
            maxLat = maxLat,
            minLon = minLon,
            maxLon = maxLon
        )
    }
}

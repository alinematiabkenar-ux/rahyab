package com.example.ui

import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.example.data.packs.BuildingsQueryOutcome
import com.example.data.packs.TopoBuildingsPackManager
import com.example.data.packs.TopoQueryOutcome
import com.example.data.preferences.setBuildingsDetailEnabled
import com.example.data.preferences.setTopoDetailEnabled
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Extension helpers on [RahYabViewModel] for TASK 06 optional offline Topography
 * and Building Detail pilot packs. Independent from Outdoor, routing, and voice.
 */
fun RahYabViewModel.setTopoDetailEnabled(enabled: Boolean) {
    viewModelScope.launch {
        app.preferencesRepository.setTopoDetailEnabled(enabled)
        if (!enabled) _topoViewportOutcome.value = TopoQueryOutcome.NoPackInstalled
        else refreshTopoBuildingsViewport(
            lastViewportLat - 0.08, lastViewportLat + 0.08,
            lastViewportLon - 0.08, lastViewportLon + 0.08,
            lastViewportZoom
        )
    }
}

fun RahYabViewModel.setBuildingsDetailEnabled(enabled: Boolean) {
    viewModelScope.launch {
        app.preferencesRepository.setBuildingsDetailEnabled(enabled)
        if (!enabled) _buildingsViewportOutcome.value = BuildingsQueryOutcome.NoPackInstalled
        else refreshTopoBuildingsViewport(
            lastViewportLat - 0.03, lastViewportLat + 0.03,
            lastViewportLon - 0.03, lastViewportLon + 0.03,
            lastViewportZoom
        )
    }
}

fun RahYabViewModel.importLocalTopoPack(
    uri: Uri,
    packId: String = TopoBuildingsPackManager.OREGON_TOPO_PACK_ID
) {
    viewModelScope.launch {
        val res = app.topoBuildingsPackManager.importTopoUri(uri, packId)
        val str = com.example.i18n.stringsFor(settings.value.language)
        showSnackbar(if (res.isSuccess) str.topoImportSuccess else (res.exceptionOrNull()?.message ?: str.topoImportFailed))
    }
}

fun RahYabViewModel.importLocalBuildingsPack(
    uri: Uri,
    packId: String = TopoBuildingsPackManager.OREGON_BUILDINGS_PACK_ID
) {
    viewModelScope.launch {
        val res = app.topoBuildingsPackManager.importBuildingsUri(uri, packId)
        val str = com.example.i18n.stringsFor(settings.value.language)
        showSnackbar(if (res.isSuccess) str.buildingsImportSuccess else (res.exceptionOrNull()?.message ?: str.buildingsImportFailed))
    }
}

fun RahYabViewModel.deleteTopoPack(packId: String = TopoBuildingsPackManager.OREGON_TOPO_PACK_ID) {
    viewModelScope.launch(Dispatchers.IO) {
        app.topoBuildingsPackManager.deleteTopoPack(packId)
        app.preferencesRepository.setTopoDetailEnabled(false)
        _topoViewportOutcome.value = TopoQueryOutcome.NoPackInstalled
    }
}

fun RahYabViewModel.deleteBuildingsPack(packId: String = TopoBuildingsPackManager.OREGON_BUILDINGS_PACK_ID) {
    viewModelScope.launch(Dispatchers.IO) {
        app.topoBuildingsPackManager.deleteBuildingsPack(packId)
        app.preferencesRepository.setBuildingsDetailEnabled(false)
        _buildingsViewportOutcome.value = BuildingsQueryOutcome.NoPackInstalled
    }
}

fun RahYabViewModel.refreshTopoBuildingsViewport(
    minLat: Double,
    maxLat: Double,
    minLon: Double,
    maxLon: Double,
    zoom: Double
) {
    val s = settings.value
    val topoPack = app.topoBuildingsPackManager.installedTopoPack.value
    val bldgPack = app.topoBuildingsPackManager.installedBuildingsPack.value
    if (!s.topoDetailEnabled || topoPack == null || zoom < 10.5) {
        _topoViewportOutcome.value = TopoQueryOutcome.NoPackInstalled
    } else {
        viewModelScope.launch(Dispatchers.IO) {
            _topoViewportOutcome.value = app.topoBuildingsPackManager.reader.queryContoursInBounds(
                pack = topoPack, minLat = minLat, maxLat = maxLat, minLon = minLon, maxLon = maxLon, maxZoom = zoom
            )
        }
    }
    if (!s.buildingsDetailEnabled || bldgPack == null || zoom < 14.0) {
        _buildingsViewportOutcome.value = BuildingsQueryOutcome.NoPackInstalled
    } else {
        viewModelScope.launch(Dispatchers.IO) {
            _buildingsViewportOutcome.value = app.topoBuildingsPackManager.reader.queryBuildingsInBounds(
                pack = bldgPack, minLat = minLat, maxLat = maxLat, minLon = minLon, maxLon = maxLon
            )
        }
    }
}

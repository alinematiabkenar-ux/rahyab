package com.example.ui

import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.example.data.packs.AdvancedRoadPackEntry
import com.example.i18n.stringsFor
import kotlinx.coroutines.launch

/**
 * ViewModel helpers for optional offline Advanced Road Data Packs (`filesDir/enhancement_packs`).
 */
internal fun RahYabViewModel.getAdvancedRoadCatalogImpl(): List<AdvancedRoadPackEntry> {
    val s = settings.value
    return app.advancedRoadPackManager.buildCatalog(s.githubOwner, s.githubRepo)
}

internal fun RahYabViewModel.refreshAdvancedRoadManifestImpl() {
    val s = settings.value
    viewModelScope.launch {
        val res = app.advancedRoadPackManager.refreshManifest(s.githubOwner, s.githubRepo)
        res.onSuccess { count ->
            showSnackbar(
                if (count > 0) "Advanced Road Data updated ($count packs)"
                else "No Advanced Road Data packs published yet"
            )
        }.onFailure { err ->
            showSnackbar(err.message ?: "Advanced Road Data update check failed")
        }
    }
}

internal fun RahYabViewModel.downloadAdvancedRoadPackImpl(entry: AdvancedRoadPackEntry) {
    val s = settings.value
    val net = networkState.value
    app.advancedRoadPackManager.startDownload(
        entry = entry,
        scope = viewModelScope,
        requireWifi = s.wifiOnlyLargeDownloads,
        isWifiConnected = net.isWifi,
        onWifiBlocked = {
            showSnackbar(stringsFor(s.language).imageryWifiOnlyHint)
        }
    )
}

internal fun RahYabViewModel.pauseAdvancedRoadDownloadImpl(packId: String) {
    app.advancedRoadPackManager.pauseDownload(packId)
}

internal fun RahYabViewModel.deleteAdvancedRoadPackImpl(entry: AdvancedRoadPackEntry) {
    app.advancedRoadPackManager.deletePack(entry)
}

internal fun RahYabViewModel.importLocalAdvancedRoadPackImpl(regionId: String, uri: Uri) {
    val s = settings.value
    viewModelScope.launch {
        val result = app.advancedRoadPackManager.importLocalPack(regionId, uri)
        result.onSuccess { installed ->
            showSnackbar("${stringsFor(s.language).importSuccess} (${installed.entry.nameEn})")
        }.onFailure { err ->
            showSnackbar(err.message ?: stringsFor(s.language).importFailed)
        }
    }
}

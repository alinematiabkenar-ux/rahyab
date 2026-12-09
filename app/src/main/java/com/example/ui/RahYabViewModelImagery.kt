package com.example.ui

import androidx.lifecycle.viewModelScope
import com.example.data.local.PackInstallStatus
import com.example.data.packs.GnisSummitPoint
import com.example.data.packs.GnisSummitReader
import com.example.data.packs.ImageryCoverageResolver
import com.example.data.packs.ImageryPackEntry
import com.example.data.packs.ImageryViewportStatus
import com.example.i18n.BilingualFormatter
import com.example.i18n.stringsFor
import com.example.map.MapDisplayMode
import com.example.map.MapModePackBadge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * M4/M5/M8: ViewModel helpers for optional offline Satellite & Terrain imagery packs,
 * viewport coverage banners, map mode badges, and TERRAIN GNIS summit queries.
 */
internal fun RahYabViewModel.getInstalledStateCodesForImagery(): Set<String> {
    val codes = statePacks.value
        .filter {
            it.status == PackInstallStatus.INSTALLED ||
                it.status == PackInstallStatus.UPDATE_AVAILABLE
        }
        .map { it.stateCode }
        .toMutableSet()
    if (codes.isEmpty()) {
        packManager.getInstalledPmtilesFiles().forEach { (stateCode, _) -> codes.add(stateCode) }
    }
    return codes
}

internal fun RahYabViewModel.getImageryCatalogForInstalledStates(): List<ImageryPackEntry> {
    val s = settings.value
    return imageryPackManager.buildCatalogForStates(
        installedStateCodes = getInstalledStateCodesForImagery(),
        owner = s.githubOwner,
        repo = s.githubRepo
    )
}

internal fun RahYabViewModel.refreshImageryManifestImpl() {
    val s = settings.value
    viewModelScope.launch {
        val result = imageryPackManager.refreshImageryManifest(s.githubOwner, s.githubRepo)
        result.onSuccess { count ->
            showSnackbar(
                if (count > 0) "Imagery catalog updated ($count packs)" else "No imagery packs published yet"
            )
            recomputeImageryViewportStatusImpl()
        }.onFailure { err ->
            showSnackbar(err.message ?: "Imagery check failed")
        }
    }
}

internal fun RahYabViewModel.downloadImageryPackImpl(entry: ImageryPackEntry) {
    val s = settings.value
    val net = networkState.value
    imageryPackManager.startDownload(
        entry = entry,
        scope = viewModelScope,
        requireWifi = s.wifiOnlyLargeDownloads,
        isWifiConnected = net.isWifi,
        onWifiBlocked = {
            showSnackbar(stringsFor(s.language).imageryWifiOnlyHint)
        }
    )
}

internal fun RahYabViewModel.pauseImageryDownloadImpl(packId: String) {
    imageryPackManager.pauseDownload(packId)
}

internal fun RahYabViewModel.deleteImageryPackImpl(entry: ImageryPackEntry) {
    imageryPackManager.deletePack(entry)
    recomputeImageryViewportStatusImpl()
}

internal fun RahYabViewModel.onMapViewportChangedImpl(lat: Double, lon: Double, zoom: Double) {
    lastViewportLat = lat
    lastViewportLon = lon
    lastViewportZoom = zoom
    recomputeImageryViewportStatusImpl()

    if (settings.value.mapDisplayMode == MapDisplayMode.TERRAIN) {
        val movedEnough = lastSummitQueryLat == null ||
            abs(lat - (lastSummitQueryLat ?: 0.0)) > 0.05 ||
            abs(lon - (lastSummitQueryLon ?: 0.0)) > 0.05
        if (movedEnough) {
            lastSummitQueryLat = lat
            lastSummitQueryLon = lon
            summitQueryJob?.cancel()
            summitQueryJob = viewModelScope.launch {
                val spanDeg = if (zoom >= 13.0) 0.35 else 0.90
                val summits: List<GnisSummitPoint> = withContext(Dispatchers.IO) {
                    GnisSummitReader.querySummitsInBounds(
                        extrasFiles = packManager.getInstalledExtrasDatabases(),
                        minLat = lat - spanDeg,
                        maxLat = lat + spanDeg,
                        minLon = lon - spanDeg,
                        maxLon = lon + spanDeg
                    )
                }
                _terrainSummits.value = summits
            }
        }
    } else if (_terrainSummits.value.isNotEmpty()) {
        _terrainSummits.value = emptyList()
        lastSummitQueryLat = null
        lastSummitQueryLon = null
    }
}

internal fun RahYabViewModel.recomputeImageryViewportStatusImpl() {
    val s = settings.value
    val catalog = getImageryCatalogForInstalledStates()
    val installed = imageryPackManager.installedImageryPacks.value
    _imageryViewportStatus.value = ImageryCoverageResolver.resolveForViewport(
        displayMode = s.mapDisplayMode,
        viewLat = lastViewportLat,
        viewLon = lastViewportLon,
        viewZoom = lastViewportZoom,
        installedPacks = installed,
        catalogPacks = catalog
    )
}

internal fun RahYabViewModel.computeModeBadgesImpl(): Map<MapDisplayMode, MapModePackBadge> {
    val s = settings.value
    val installed = imageryPackManager.installedImageryPacks.value
    val catalog = getImageryCatalogForInstalledStates()
    val satStatus = ImageryCoverageResolver.resolveForViewport(
        MapDisplayMode.SATELLITE, lastViewportLat, lastViewportLon, lastViewportZoom, installed, catalog
    )
    val terrainStatus = ImageryCoverageResolver.resolveForViewport(
        MapDisplayMode.TERRAIN, lastViewportLat, lastViewportLon, lastViewportZoom, installed, catalog
    )
    val satBaseSize = catalog.firstOrNull {
        it.kind == com.example.data.packs.ImageryPackKind.SAT_BASE && it.bbox.contains(lastViewportLat, lastViewportLon)
    }?.sizeBytes ?: 65_000_000L
    val reliefSize = catalog.firstOrNull {
        it.kind == com.example.data.packs.ImageryPackKind.RELIEF && it.bbox.contains(lastViewportLat, lastViewportLon)
    }?.sizeBytes ?: 42_000_000L

    return mapOf(
        MapDisplayMode.SATELLITE to MapModePackBadge(
            needsDownload = satStatus.needsSatelliteFallbackBanner,
            estimatedSizeLabel = "~${BilingualFormatter.formatBytes(satBaseSize, s.language)}"
        ),
        MapDisplayMode.TERRAIN to MapModePackBadge(
            needsDownload = terrainStatus.needsTerrainFallbackBanner,
            estimatedSizeLabel = "~${BilingualFormatter.formatBytes(reliefSize, s.language)}"
        )
    )
}

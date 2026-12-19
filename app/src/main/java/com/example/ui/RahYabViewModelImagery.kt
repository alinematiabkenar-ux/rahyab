package com.example.ui

import androidx.lifecycle.viewModelScope
import com.example.data.local.PackInstallStatus
import com.example.data.packs.GnisSummitPoint
import com.example.data.packs.GnisSummitReader
import com.example.data.packs.ImageryCoverageResolver
import com.example.data.packs.ImageryPackEntry
import com.example.data.packs.ImageryPackKind
import com.example.data.search.RoadHazardPoint
import com.example.i18n.BilingualFormatter
import com.example.i18n.stringsFor
import com.example.map.MapDetailToggle
import com.example.map.MapDetailsLayerController
import com.example.map.MapDisplayMode
import com.example.map.MapModePackBadge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * M4/M5/M8 & S2/S4/S5: ViewModel helpers for optional offline Satellite & Terrain imagery packs,
 * viewport coverage banners, map mode badges with live download progress + auto-select,
 * TERRAIN GNIS summits, and viewport Road Alerts hazards overlay (max 500 features, z14+).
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

internal fun RahYabViewModel.selectMapModeOrStartDownloadImpl(mode: MapDisplayMode) {
    val badges = computeModeBadgesImpl()
    val badge = badges[mode]
    if (badge != null && badge.needsDownload) {
        val catalog = getImageryCatalogForInstalledStates()
        val entry = badge.packId?.let { id -> catalog.firstOrNull { it.id == id } }
            ?: findMatchingImageryEntryForMode(mode, catalog)
        if (entry != null) {
            pendingSelectModeAfterPackId = entry.id to mode
            downloadImageryPackImpl(entry)
            observePendingImageryInstall()
        }
    }
    setMapDisplayMode(mode)
}

internal fun RahYabViewModel.selectCarMapModeOrStartDownloadImpl(mode: MapDisplayMode) {
    val badges = computeModeBadgesImpl()
    val badge = badges[mode]
    if (badge != null && badge.needsDownload) {
        val catalog = getImageryCatalogForInstalledStates()
        val entry = badge.packId?.let { id -> catalog.firstOrNull { it.id == id } }
            ?: findMatchingImageryEntryForMode(mode, catalog)
        if (entry != null) {
            downloadImageryPackImpl(entry)
        }
    }
    setCarMapDisplayMode(mode, showConfirmation = true)
}

internal fun RahYabViewModel.toggleMapDetailImpl(toggle: MapDetailToggle) {
    val s = settings.value
    if (toggle == MapDetailToggle.RELIEF_SHADING && !hasAnyInstalledReliefPack()) {
        val catalog = getImageryCatalogForInstalledStates()
        val entry = findMatchingImageryEntryForMode(MapDisplayMode.TERRAIN, catalog)
        if (entry != null) {
            pendingEnableReliefAfterPackId = entry.id
            downloadImageryPackImpl(entry)
            observePendingImageryInstall()
        }
        return
    }
    val nextEnabled = !s.mapDetails.isEnabled(toggle)
    setMapDetail(toggle, nextEnabled)
}

private fun RahYabViewModel.observePendingImageryInstall() {
    viewModelScope.launch {
        imageryPackManager.installedImageryPacks.collect { installed ->
            val pendingMode = pendingSelectModeAfterPackId
            if (pendingMode != null && installed.any { it.entry.id == pendingMode.first }) {
                pendingSelectModeAfterPackId = null
                setMapDisplayMode(pendingMode.second)
            }
            val pendingRelief = pendingEnableReliefAfterPackId
            if (pendingRelief != null && installed.any { it.entry.id == pendingRelief }) {
                pendingEnableReliefAfterPackId = null
                setMapDetail(MapDetailToggle.RELIEF_SHADING, true)
            }
        }
    }
}

internal fun RahYabViewModel.onMapViewportChangedImpl(
    lat: Double,
    lon: Double,
    zoom: Double,
    explicitModeOverride: MapDisplayMode? = null
) {
    lastViewportLat = lat
    lastViewportLon = lon
    lastViewportZoom = zoom
    recomputeImageryViewportStatusImpl(explicitModeOverride)
    val outdoorSpan = (180.0 / Math.pow(2.0, zoom.coerceIn(5.0, 18.0))).coerceIn(0.03, 0.85)
    refreshOutdoorViewportFeatures(lat - outdoorSpan, lat + outdoorSpan, lon - outdoorSpan, lon + outdoorSpan)
    refreshTopoBuildingsViewport(lat - outdoorSpan, lat + outdoorSpan, lon - outdoorSpan, lon + outdoorSpan, zoom)

    val activeMode = explicitModeOverride ?: settings.value.mapDisplayMode
    if (activeMode == MapDisplayMode.TERRAIN) {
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

    // S4: Viewport Road Alerts hazards overlay (speed cameras, railroad crossings, school zones,
    // traffic signals, stop signs; max 500 features, z14+).
    if (settings.value.mapDetails.roadAlerts && zoom >= 13.5) {
        val movedEnough = lastRoadAlertQueryLat == null ||
            abs(lat - (lastRoadAlertQueryLat ?: 0.0)) > 0.012 ||
            abs(lon - (lastRoadAlertQueryLon ?: 0.0)) > 0.012
        if (movedEnough) {
            lastRoadAlertQueryLat = lat
            lastRoadAlertQueryLon = lon
            roadAlertQueryJob?.cancel()
            roadAlertQueryJob = viewModelScope.launch {
                val spanDeg = if (zoom >= 15.0) 0.03 else 0.06
                val minLat = lat - spanDeg
                val maxLat = lat + spanDeg
                val minLon = lon - spanDeg
                val maxLon = lon + spanDeg
                val combined = withContext(Dispatchers.IO) {
                    val base = offlineSearch.queryRoadHazardsInBounds(minLat, maxLat, minLon, maxLon)
                    val fra = com.example.data.packs.ExtrasDbReader(packManager).queryFraCrossingsInBounds(
                        minLat = minLat,
                        maxLat = maxLat,
                        minLon = minLon,
                        maxLon = maxLon,
                        limitPerPack = 150
                    ).mapIndexed { idx, c ->
                        RoadHazardPoint(
                            id = 9_000_000L + idx,
                            type = "railroad",
                            lat = c.lat,
                            lon = c.lon,
                            label = listOf(c.street, c.railroad).filter { it.isNotBlank() }.joinToString(" • "),
                            speedLimitMph = null
                        )
                    }
                    (base + fra)
                        .filter { MapDetailsLayerController.resolveHazardIconId(it.type) != null }
                        .take(MapDetailsLayerController.MAX_VIEWPORT_ROAD_ALERTS)
                }
                _viewportRoadAlerts.value = combined
            }
        }
    } else if (_viewportRoadAlerts.value.isNotEmpty()) {
        _viewportRoadAlerts.value = emptyList()
        lastRoadAlertQueryLat = null
        lastRoadAlertQueryLon = null
    }
}

internal fun RahYabViewModel.startEffectiveMapModeObserverImpl() {
    viewModelScope.launch {
        kotlinx.coroutines.flow.combine(
            settings,
            imageryPackManager.installedImageryPacks,
            navigationState
        ) { s, _, nav -> s.mapDisplayMode to nav.snappedLocation }
            .collect { (requestedMode, snappedLoc) ->
                if (snappedLoc != null) {
                    lastViewportLat = snappedLoc.lat
                    lastViewportLon = snappedLoc.lon
                }
                recomputeImageryViewportStatusImpl(explicitModeOverride = requestedMode)
            }
    }
}

internal fun RahYabViewModel.recomputeImageryViewportStatusImpl(
    explicitModeOverride: MapDisplayMode? = null
) {
    val activeMode = explicitModeOverride ?: settings.value.mapDisplayMode
    val catalog = getImageryCatalogForInstalledStates()
    val installed = imageryPackManager.installedImageryPacks.value
    val effective = com.example.map.MapEffectiveModeResolver.resolve(
        requestedMode = activeMode,
        centerLat = lastViewportLat,
        centerLon = lastViewportLon,
        installedImageryPacks = installed
    )
    _effectivePhoneMapMode.value = effective
    com.example.map.MapDisplayDiagnosticsStore.updatePhoneCoverage(effective)
    _imageryViewportStatus.value = ImageryCoverageResolver.resolveForViewport(
        displayMode = activeMode,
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
    val dlStates = imageryPackManager.downloadStates.value
    val satStatus = ImageryCoverageResolver.resolveForViewport(
        MapDisplayMode.SATELLITE, lastViewportLat, lastViewportLon, lastViewportZoom, installed, catalog
    )
    val terrainStatus = ImageryCoverageResolver.resolveForViewport(
        MapDisplayMode.TERRAIN, lastViewportLat, lastViewportLon, lastViewportZoom, installed, catalog
    )
    val satEntry = findMatchingImageryEntryForMode(MapDisplayMode.SATELLITE, catalog)
    val reliefEntry = findMatchingImageryEntryForMode(MapDisplayMode.TERRAIN, catalog)
    val satBaseSize = satEntry?.sizeBytes ?: 65_000_000L
    val reliefSize = reliefEntry?.sizeBytes ?: 42_000_000L
    val satDl = satEntry?.let { dlStates[it.id] }
    val reliefDl = reliefEntry?.let { dlStates[it.id] }

    val isSatActive = satDl?.status == com.example.data.packs.ImageryDownloadStatus.DOWNLOADING ||
        satDl?.status == com.example.data.packs.ImageryDownloadStatus.VERIFYING
    val isReliefActive = reliefDl?.status == com.example.data.packs.ImageryDownloadStatus.DOWNLOADING ||
        reliefDl?.status == com.example.data.packs.ImageryDownloadStatus.VERIFYING

    return mapOf(
        MapDisplayMode.SATELLITE to MapModePackBadge(
            needsDownload = satStatus.needsSatelliteFallbackBanner,
            estimatedSizeLabel = BilingualFormatter.formatBytes(satBaseSize, s.language),
            packId = satEntry?.id,
            isDownloading = isSatActive,
            downloadProgress = satDl?.progress ?: 0f
        ),
        MapDisplayMode.TERRAIN to MapModePackBadge(
            needsDownload = terrainStatus.needsTerrainFallbackBanner,
            estimatedSizeLabel = BilingualFormatter.formatBytes(reliefSize, s.language),
            packId = reliefEntry?.id,
            isDownloading = isReliefActive,
            downloadProgress = reliefDl?.progress ?: 0f
        )
    )
}

internal fun RahYabViewModel.computeReliefDetailBadgeImpl(): MapModePackBadge {
    val s = settings.value
    val catalog = getImageryCatalogForInstalledStates()
    val dlStates = imageryPackManager.downloadStates.value
    val reliefEntry = findMatchingImageryEntryForMode(MapDisplayMode.TERRAIN, catalog)
    val reliefDl = reliefEntry?.let { dlStates[it.id] }
    val hasRelief = hasAnyInstalledReliefPack()
    val isReliefActive = reliefDl?.status == com.example.data.packs.ImageryDownloadStatus.DOWNLOADING ||
        reliefDl?.status == com.example.data.packs.ImageryDownloadStatus.VERIFYING
    return MapModePackBadge(
        needsDownload = !hasRelief,
        estimatedSizeLabel = BilingualFormatter.formatBytes(reliefEntry?.sizeBytes ?: 42_000_000L, s.language),
        packId = reliefEntry?.id,
        isDownloading = isReliefActive,
        downloadProgress = reliefDl?.progress ?: 0f
    )
}

private fun RahYabViewModel.findMatchingImageryEntryForMode(
    mode: MapDisplayMode,
    catalog: List<ImageryPackEntry>
): ImageryPackEntry? {
    val targetKind = when (mode) {
        MapDisplayMode.SATELLITE -> ImageryPackKind.SAT_BASE
        MapDisplayMode.TERRAIN -> ImageryPackKind.RELIEF
        else -> return null
    }
    return catalog.firstOrNull { it.kind == targetKind && it.bbox.contains(lastViewportLat, lastViewportLon) }
        ?: catalog.firstOrNull { it.kind == targetKind }
}

package com.example.car

import androidx.car.app.CarContext
import androidx.car.app.CarToast
import com.example.data.packs.InstalledImageryPack
import com.example.data.preferences.UserSettings
import com.example.i18n.AppLanguage
import com.example.i18n.stringsFor
import com.example.map.EffectiveMapModeResult
import com.example.map.MapDisplayDiagnosticsStore
import com.example.map.MapDisplayMode
import com.example.map.MapEffectiveModeResolver
import com.example.map.MapStyleReloadTracker
import java.io.File

/**
 * T2/T3: Encapsulates Android Auto map mode coverage resolution, explicit reload tracking,
 * and deduplicated [CarToast] notifications so [CarMapSurfaceRenderer] stays concise.
 */
class CarMapModeHelper {

    val reloadTracker = MapStyleReloadTracker()

    private var lastRequestedMode: MapDisplayMode? = null
    private var lastResolvedMode: MapDisplayMode? = null
    private var lastUncoveredToastKey: String? = null

    fun evaluate(
        settings: UserSettings,
        centerLat: Double,
        centerLon: Double,
        installedImageryPacks: List<InstalledImageryPack>
    ): EffectiveMapModeResult {
        val requested = settings.effectiveCarMapDisplayMode
        val result = MapEffectiveModeResolver.resolve(
            requestedMode = requested,
            centerLat = centerLat,
            centerLon = centerLon,
            installedImageryPacks = installedImageryPacks
        )
        MapDisplayDiagnosticsStore.updateCarCoverage(result)
        return result
    }

    fun shouldReloadStyle(
        effectiveMode: MapDisplayMode,
        isNightMode: Boolean,
        languageCode: String,
        installedPmtiles: List<Pair<String, File>>,
        installedImageryPacks: List<InstalledImageryPack>,
        useDevOnlineBasemap: Boolean,
        force: Boolean
    ): Boolean {
        val key = reloadTracker.buildKey(
            effectiveMode = effectiveMode,
            isNightMode = isNightMode,
            languageCode = languageCode,
            installedPmtiles = installedPmtiles,
            installedImageryPacks = installedImageryPacks,
            useDevOnlineBasemap = useDevOnlineBasemap
        )
        return reloadTracker.shouldReload(key, force = force)
    }

    /**
     * Pure helper returning the [CarToast] message to show on a mode/coverage transition,
     * or `null` if no toast should be shown.
     */
    fun consumeNotificationToast(
        result: EffectiveMapModeResult,
        language: AppLanguage,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        val prevRequested = lastRequestedMode
        val prevResolved = lastResolvedMode
        val requestedChanged = prevRequested != null && prevRequested != result.requestedMode
        val becameCovered = prevResolved != null &&
            prevResolved != result.effectiveMode &&
            !result.isUncoveredFallback

        lastRequestedMode = result.requestedMode
        lastResolvedMode = result.effectiveMode

        if (result.isUncoveredFallback) {
            val uncoveredKey = "${result.requestedMode.code}_uncovered"
            if (requestedChanged || lastUncoveredToastKey != uncoveredKey) {
                lastUncoveredToastKey = uncoveredKey
                return buildUncoveredToastText(result.requestedMode, language)
            }
            return null
        }

        lastUncoveredToastKey = null
        if (requestedChanged || becameCovered) {
            if (!becameCovered && CarMapTypeCycler.wasRecentlyToasted(nowMs)) {
                return null
            }
            return CarMapTypeCycler.formatModeToastText(result.effectiveMode, language)
        }
        return null
    }

    fun maybeShowToast(
        carContext: CarContext,
        result: EffectiveMapModeResult,
        language: AppLanguage
    ) {
        val message = consumeNotificationToast(result, language) ?: return
        runCatching {
            CarToast.makeText(carContext, message, CarToast.LENGTH_SHORT).show()
        }
    }

    fun reset() {
        reloadTracker.reset()
        lastRequestedMode = null
        lastResolvedMode = null
        lastUncoveredToastKey = null
    }

    companion object {
        fun buildUncoveredToastText(requestedMode: MapDisplayMode, language: AppLanguage): String? {
            val str = stringsFor(language)
            return when (requestedMode) {
                MapDisplayMode.SATELLITE -> str.carToastSatelliteNotDownloaded
                MapDisplayMode.TERRAIN -> str.carToastTerrainNotDownloaded
                else -> null
            }
        }
    }
}

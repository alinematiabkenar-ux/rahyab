package com.example.map

import com.example.data.packs.ImageryPackKind
import com.example.data.packs.InstalledImageryPack
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Result of resolving the effective [MapDisplayMode] at a specific map center after checking
 * installed offline imagery coverage (satellite base/metro and relief hillshade packs).
 */
data class EffectiveMapModeResult(
    val requestedMode: MapDisplayMode,
    val effectiveMode: MapDisplayMode,
    val hasCoveringSatellite: Boolean,
    val hasCoveringRelief: Boolean,
    val coveringPackIds: List<String>,
    val isUncoveredFallback: Boolean
)

/**
 * T3: Computes the effective [MapDisplayMode] for the CURRENT map center rather than merely
 * checking whether any imagery file exists anywhere on disk.
 *
 * - If [MapDisplayMode.SATELLITE] is requested and no installed `SAT_BASE` or `SAT_METRO` pack
 *   contains `(centerLat, centerLon)`, resolves to [MapDisplayMode.CITY] with
 *   [EffectiveMapModeResult.isUncoveredFallback] = `true` (never silent).
 * - If [MapDisplayMode.TERRAIN] is requested and no installed `RELIEF` pack contains
 *   `(centerLat, centerLon)`, resolves to [MapDisplayMode.CITY] with
 *   [EffectiveMapModeResult.isUncoveredFallback] = `true`.
 * - As soon as the center enters a covered bounding box, automatically resolves back to
 *   [MapDisplayMode.SATELLITE] or [MapDisplayMode.TERRAIN].
 */
object MapEffectiveModeResolver {

    fun resolve(
        requestedMode: MapDisplayMode,
        centerLat: Double,
        centerLon: Double,
        installedImageryPacks: List<InstalledImageryPack>
    ): EffectiveMapModeResult {
        val coveringSat = installedImageryPacks.filter { pack ->
            (pack.entry.kind == ImageryPackKind.SAT_BASE || pack.entry.kind == ImageryPackKind.SAT_METRO) &&
                pack.file.exists() &&
                pack.file.length() > 0L &&
                pack.entry.bbox.contains(centerLat, centerLon)
        }
        val coveringRelief = installedImageryPacks.filter { pack ->
            pack.entry.kind == ImageryPackKind.RELIEF &&
                pack.file.exists() &&
                pack.file.length() > 0L &&
                pack.entry.bbox.contains(centerLat, centerLon)
        }
        val hasSat = coveringSat.isNotEmpty()
        val hasRelief = coveringRelief.isNotEmpty()
        val coveringIds = (coveringSat + coveringRelief).map { it.entry.id }.distinct()

        return when (requestedMode) {
            MapDisplayMode.SATELLITE -> EffectiveMapModeResult(
                requestedMode = requestedMode,
                effectiveMode = if (hasSat) MapDisplayMode.SATELLITE else MapDisplayMode.CITY,
                hasCoveringSatellite = hasSat,
                hasCoveringRelief = hasRelief,
                coveringPackIds = coveringIds,
                isUncoveredFallback = !hasSat
            )
            MapDisplayMode.TERRAIN -> EffectiveMapModeResult(
                requestedMode = requestedMode,
                effectiveMode = if (hasRelief) MapDisplayMode.TERRAIN else MapDisplayMode.CITY,
                hasCoveringSatellite = hasSat,
                hasCoveringRelief = hasRelief,
                coveringPackIds = coveringIds,
                isUncoveredFallback = !hasRelief
            )
            MapDisplayMode.CITY, MapDisplayMode.DRIVE_SIMPLE -> EffectiveMapModeResult(
                requestedMode = requestedMode,
                effectiveMode = requestedMode,
                hasCoveringSatellite = hasSat,
                hasCoveringRelief = hasRelief,
                coveringPackIds = coveringIds,
                isUncoveredFallback = false
            )
        }
    }
}

/**
 * T2: Explicit reload key tracker for phone and Android Auto map surfaces.
 *
 * Never relies only on style JSON string comparison: any change in [effectiveMode], theme,
 * language, vector packs, imagery packs, or dev online flag produces a distinct reload key,
 * guaranteeing immediate reload on mode change and exactly one reload per distinct state.
 */
class MapStyleReloadTracker {
    var lastReloadKey: String? = null
        private set
    var reloadCount: Int = 0
        private set

    fun buildKey(
        effectiveMode: MapDisplayMode,
        isNightMode: Boolean,
        languageCode: String,
        installedPmtiles: List<Pair<String, File>>,
        installedImageryPacks: List<InstalledImageryPack>,
        useDevOnlineBasemap: Boolean,
        extraTick: Long = 0L
    ): String {
        val vecSig = installedPmtiles.joinToString(",") { (code, f) -> "$code:${f.length()}:${f.lastModified()}" }
        val imgSig = installedImageryPacks.joinToString(",") { "${it.entry.id}:${it.entry.version}:${it.file.length()}" }
        return "${effectiveMode.code}|night=$isNightMode|lang=$languageCode|dev=$useDevOnlineBasemap|t=$extraTick|v=$vecSig|i=$imgSig"
    }

    fun shouldReload(key: String, force: Boolean = false): Boolean {
        if (!force && lastReloadKey == key) return false
        lastReloadKey = key
        reloadCount++
        return true
    }

    fun reset() {
        lastReloadKey = null
        reloadCount = 0
    }
}

/**
 * T5: Live snapshot of Phone & Car map display state for Diagnostics screen and text export.
 */
data class MapDisplayDiagnosticsSnapshot(
    val phoneEffectiveMode: MapDisplayMode = MapDisplayMode.CITY,
    val carEffectiveMode: MapDisplayMode = MapDisplayMode.CITY,
    val phoneCoveringPackIds: List<String> = emptyList(),
    val carCoveringPackIds: List<String> = emptyList(),
    val phoneLastReloadEpochMs: Long = 0L,
    val carLastReloadEpochMs: Long = 0L,
    val phoneReloadCount: Int = 0,
    val carReloadCount: Int = 0
)

object MapDisplayDiagnosticsStore {
    private val _state = MutableStateFlow(MapDisplayDiagnosticsSnapshot())
    val state: StateFlow<MapDisplayDiagnosticsSnapshot> = _state.asStateFlow()

    fun updatePhoneCoverage(result: EffectiveMapModeResult) {
        _state.value = _state.value.copy(
            phoneEffectiveMode = result.effectiveMode,
            phoneCoveringPackIds = result.coveringPackIds
        )
    }

    fun updateCarCoverage(result: EffectiveMapModeResult) {
        _state.value = _state.value.copy(
            carEffectiveMode = result.effectiveMode,
            carCoveringPackIds = result.coveringPackIds
        )
    }

    fun recordPhoneReload(effectiveMode: MapDisplayMode, nowEpochMs: Long = System.currentTimeMillis()) {
        val cur = _state.value
        _state.value = cur.copy(
            phoneEffectiveMode = effectiveMode,
            phoneLastReloadEpochMs = nowEpochMs,
            phoneReloadCount = cur.phoneReloadCount + 1
        )
    }

    fun recordCarReload(effectiveMode: MapDisplayMode, nowEpochMs: Long = System.currentTimeMillis()) {
        val cur = _state.value
        _state.value = cur.copy(
            carEffectiveMode = effectiveMode,
            carLastReloadEpochMs = nowEpochMs,
            carReloadCount = cur.carReloadCount + 1
        )
    }

    fun resetForTesting() {
        _state.value = MapDisplayDiagnosticsSnapshot()
    }
}

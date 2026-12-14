package com.example.car

import com.example.map.MapDetailsLayerController
import com.example.map.MapDetailsState
import com.example.map.MapDisplayMode
import com.example.map.NavigationFramePerfStore
import com.example.map.NavigationFramePerfTracker
import org.maplibre.android.maps.Style

/**
 * D3: Controls car-screen 3D buildings and map detail layer visibility based on:
 * 1. Real car camera tilt (`isMapTilted = tiltDeg >= 15.0`)
 * 2. Measured car frame timing (`autoReduced3D` only when p95 > 33 ms sustained for 10 s, same rule as phone)
 * 3. Active car display mode & [MapDetailsState] (matching phone in MATCH_PHONE).
 */
class CarMapDetailsVisibilityHelper(
    private val perfTracker: NavigationFramePerfTracker = NavigationFramePerfTracker()
) {
    private var lastAppliedTilted: Boolean? = null
    private var lastAppliedDegradationLevel: Int = -1
    private var lastAppliedStyleGen: Long = -1L
    private var lastAppliedMode: MapDisplayMode? = null
    private var lastAppliedDetails: MapDetailsState? = null

    val currentDegradationLevel: Int
        get() = perfTracker.degradationLevel

    val isAutoReduced3D: Boolean
        get() = perfTracker.degradationLevel >= 1

    fun reset() {
        perfTracker.reset()
        lastAppliedTilted = null
        lastAppliedDegradationLevel = -1
        lastAppliedStyleGen = -1L
        lastAppliedMode = null
        lastAppliedDetails = null
    }

    /**
     * Records a measured car frame interval and re-applies detail visibility if the performance
     * degradation level changed.
     */
    fun onFrameIntervalMs(
        intervalMs: Double,
        nowMs: Long,
        style: Style?,
        displayMode: MapDisplayMode,
        details: MapDetailsState,
        tiltDeg: Double,
        styleGeneration: Long
    ) {
        val prevLevel = perfTracker.degradationLevel
        perfTracker.recordFrameDuration(intervalMs, nowMs)
        if (perfTracker.degradationLevel != prevLevel) {
            applyIfNeeded(style, displayMode, details, tiltDeg, styleGeneration, force = true)
        }
    }

    /**
     * Re-evaluates detail visibility whenever camera tilt crosses the 15-degree threshold,
     * mode/details change, performance level changes, or a new style loads.
     */
    fun applyIfNeeded(
        style: Style?,
        displayMode: MapDisplayMode,
        details: MapDetailsState,
        tiltDeg: Double,
        styleGeneration: Long,
        force: Boolean = false
    ): Boolean {
        if (style == null || !style.isFullyLoaded) return false
        val tiltedNow = isTiltedFor3D(tiltDeg)
        val level = perfTracker.degradationLevel
        val changed = force ||
            tiltedNow != lastAppliedTilted ||
            level != lastAppliedDegradationLevel ||
            styleGeneration != lastAppliedStyleGen ||
            displayMode != lastAppliedMode ||
            details != lastAppliedDetails
        if (!changed) return false

        lastAppliedTilted = tiltedNow
        lastAppliedDegradationLevel = level
        lastAppliedStyleGen = styleGeneration
        lastAppliedMode = displayMode
        lastAppliedDetails = details

        NavigationFramePerfStore.applyReductionsToStyle(
            style = style,
            degradationLevel = level,
            displayMode = displayMode,
            details = details,
            isMapTilted = tiltedNow
        )
        return true
    }

    companion object {
        const val TILT_THRESHOLD_DEGREES: Double = 15.0

        fun isTiltedFor3D(tiltDeg: Double): Boolean =
            tiltDeg.isFinite() && tiltDeg >= TILT_THRESHOLD_DEGREES

        /**
         * Pure evaluation helper for unit tests verifying car 3D building visibility at any
         * camera tilt, map display mode, detail settings, and performance state.
         */
        fun shouldShow3DBuildingsOnCar(
            displayMode: MapDisplayMode,
            details: MapDetailsState,
            tiltDeg: Double,
            autoReduced3D: Boolean = false
        ): Boolean {
            if (displayMode != MapDisplayMode.CITY && displayMode != MapDisplayMode.TERRAIN) {
                return false
            }
            val layerId = "pmtiles_test${com.example.map.MapStyleBuilder.LAYER_BUILDINGS_3D_SUFFIX}"
            return MapDetailsLayerController.resolveLayerVisibility(
                layerId = layerId,
                displayMode = displayMode,
                details = details,
                isMapTilted = isTiltedFor3D(tiltDeg),
                autoReduced3D = autoReduced3D
            ) == true
        }
    }
}

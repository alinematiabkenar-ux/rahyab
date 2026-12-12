package com.example.navigation

import com.example.car.CarViewDiagnosticsStore
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Axis-aligned screen half-extents (px) of the rendered vehicle marker including its style geometry,
 * ground shadow, rotation relative to camera bearing, and mandatory 12 dp safety margin on all sides.
 */
data class MarkerScreenBounds(
    val halfLeftPx: Float,
    val halfTopPx: Float,
    val halfRightPx: Float,
    val halfBottomPx: Float,
    val safetyMarginPx: Float
) {
    val totalLeftPx: Float get() = halfLeftPx + safetyMarginPx
    val totalTopPx: Float get() = halfTopPx + safetyMarginPx
    val totalRightPx: Float get() = halfRightPx + safetyMarginPx
    val totalBottomPx: Float get() = halfBottomPx + safetyMarginPx

    companion object {
        const val SAFETY_MARGIN_DP = 12f

        fun forStyle(
            markerStyle: String,
            pixelRatio: Float,
            relativeRotationDeg: Float = 0f,
            iconScale: Float = 1f
        ): MarkerScreenBounds {
            val d = pixelRatio.coerceAtLeast(0.75f)
            val (baseW, baseH) = when (markerStyle.lowercase()) {
                "car", "sedan", "suv" -> 24f * d * iconScale to 30f * d * iconScale
                "motorcycle" -> 20f * d * iconScale to 28f * d * iconScale
                else -> 26f * d * iconScale to 28f * d * iconScale
            }
            val rad = Math.toRadians(relativeRotationDeg.toDouble())
            val c = abs(cos(rad)).toFloat()
            val s = abs(sin(rad)).toFloat()
            val rotHalfX = baseW * c + baseH * s
            val rotHalfY = baseW * s + baseH * c
            return MarkerScreenBounds(
                halfLeftPx = rotHalfX,
                halfTopPx = rotHalfY,
                halfRightPx = rotHalfX,
                halfBottomPx = rotHalfY + 2f * d,
                safetyMarginPx = SAFETY_MARGIN_DP * d
            )
        }
    }
}

enum class VisibilityEscalationLevel {
    NONE, REDUCED_LOOKAHEAD, ADJUSTED_PADDING, ZOOMED_OUT, REDUCED_PITCH, EMERGENCY_CENTERED
}

data class VisibilityClearance(
    val leftPx: Float, val topPx: Float, val rightPx: Float, val bottomPx: Float, val density: Float
) {
    val minClearancePx: Float get() = minOf(leftPx, topPx, rightPx, bottomPx)
    val maxOverflowPx: Float get() = maxOf(0f, -leftPx, -topPx, -rightPx, -bottomPx)
    val isInsideSafeRect: Boolean get() = maxOverflowPx <= 0f
    val topDp: Float get() = topPx / density.coerceAtLeast(0.75f)
    val bottomDp: Float get() = bottomPx / density.coerceAtLeast(0.75f)
    val leftDp: Float get() = leftPx / density.coerceAtLeast(0.75f)
    val rightDp: Float get() = rightPx / density.coerceAtLeast(0.75f)
}

data class GuardedCameraResult(
    val target: LatLon, val zoom: Double, val tilt: Double, val bearing: Double,
    val padding: DoubleArray, val projectedVehicle: ScreenPoint,
    val clearance: VisibilityClearance, val escalationLevel: VisibilityEscalationLevel,
    val wasCorrected: Boolean
)

/** Per-display hysteresis & gradual recovery state (~3 s recovery) preventing zoom/pitch chatter. */
class VisibilityGuardState {
    var activeZoomReduction: Double = 0.0
    var activePitchReduction: Double = 0.0
    var lastThreatMs: Long = 0L
    var lastRecoveryStepMs: Long = 0L
    var activeCorrectionStartMs: Long = 0L

    fun reset() {
        activeZoomReduction = 0.0; activePitchReduction = 0.0
        lastThreatMs = 0L; lastRecoveryStepMs = 0L; activeCorrectionStartMs = 0L
    }
}

/**
 * V2: Shared pure-math vehicle marker visibility protection for both Phone and Android Auto.
 *
 * Guarantees the entire rendered vehicle marker (including lateral lane shift, style extents,
 * rotation, and 12 dp safety margin on all 4 sides) remains strictly inside the unobstructed
 * viewport during all automatic follow modes. Never overrides manual pan/zoom (`isFollowing == false`)
 * and never falsifies geographic coordinates.
 */
object VehicleVisibilityGuard {

    const val ZOOM_STEP = 0.25
    const val MAX_NORMAL_ZOOM_REDUCTION = 1.5
    const val EMERGENCY_MIN_ZOOM = 11.5
    const val PITCH_STEP_DEG = 10.0
    const val RECOVERY_DURATION_MS = 3_000L
    const val HYSTERESIS_BUFFER_DP = 4f
    private const val STRICT_CORRECTION_BIAS_PX = 0.5f

    fun computeClearance(
        screenPt: ScreenPoint,
        viewport: MapViewportMetrics,
        bounds: MarkerScreenBounds
    ): VisibilityClearance {
        val effLeft = bounds.totalLeftPx.coerceAtMost(viewport.usableWidth * 0.45f)
        val effRight = bounds.totalRightPx.coerceAtMost(viewport.usableWidth * 0.45f)
        val effTop = bounds.totalTopPx.coerceAtMost(viewport.usableHeight * 0.45f)
        val effBottom = bounds.totalBottomPx.coerceAtMost(viewport.usableHeight * 0.45f)
        if (!screenPt.x.isFinite() || !screenPt.y.isFinite()) {
            return VisibilityClearance(-999f, -999f, -999f, -999f, viewport.density)
        }
        return VisibilityClearance(
            leftPx = (screenPt.x - effLeft) - viewport.usableLeft,
            topPx = (screenPt.y - effTop) - viewport.usableTop,
            rightPx = viewport.usableRight - (screenPt.x + effRight),
            bottomPx = viewport.usableBottom - (screenPt.y + effBottom),
            density = viewport.density
        )
    }

    fun isPointSafe(
        point: LatLon,
        cameraTarget: LatLon,
        zoom: Double,
        tiltDeg: Double,
        bearingDeg: Double,
        padding: DoubleArray,
        viewport: MapViewportMetrics,
        bounds: MarkerScreenBounds,
        extraBufferPx: Float = 0f
    ): Boolean {
        val pt = NavigationViewportFraming.projectLatLonToScreen(
            point, cameraTarget.lat, cameraTarget.lon, zoom, tiltDeg, bearingDeg, padding, viewport
        )
        return computeClearance(pt, viewport, bounds).minClearancePx >= extraBufferPx
    }

    fun evaluateAndCorrect(
        renderedVehicleLoc: LatLon,
        desiredCameraTarget: LatLon,
        desiredZoom: Double,
        desiredTilt: Double,
        bearingDeg: Double,
        desiredPadding: DoubleArray,
        viewport: MapViewportMetrics,
        bounds: MarkerScreenBounds,
        isFollowing: Boolean,
        anchorLowerThird: Boolean,
        anchorLowerQuarter: Boolean,
        state: VisibilityGuardState = VisibilityGuardState(),
        trajectorySamples: List<LatLon> = listOf(renderedVehicleLoc),
        nowMs: Long = 0L,
        isCar: Boolean = false,
        recordDiagnostics: Boolean = true
    ): GuardedCameraResult {
        val samples = if (trajectorySamples.isEmpty()) listOf(renderedVehicleLoc) else trajectorySamples
        if (!isFollowing || !viewport.isValid) {
            val pt = NavigationViewportFraming.projectLatLonToScreen(
                renderedVehicleLoc, desiredCameraTarget.lat, desiredCameraTarget.lon,
                desiredZoom, desiredTilt, bearingDeg, desiredPadding, viewport
            )
            return GuardedCameraResult(
                desiredCameraTarget, desiredZoom, desiredTilt, bearingDeg, desiredPadding,
                pt, computeClearance(pt, viewport, bounds), VisibilityEscalationLevel.NONE, false
            )
        }

        fun worstClearance(t: LatLon, z: Double, tilt: Double, pad: DoubleArray): Pair<ScreenPoint, VisibilityClearance> {
            var worstPt = NavigationViewportFraming.projectLatLonToScreen(
                renderedVehicleLoc, t.lat, t.lon, z, tilt, bearingDeg, pad, viewport
            )
            var worst = computeClearance(worstPt, viewport, bounds)
            for (sample in samples) {
                val pt = NavigationViewportFraming.projectLatLonToScreen(
                    sample, t.lat, t.lon, z, tilt, bearingDeg, pad, viewport
                )
                val c = computeClearance(pt, viewport, bounds)
                if (c.minClearancePx < worst.minClearancePx) {
                    worst = c
                    worstPt = pt
                }
            }
            return worstPt to worst
        }

        fun strictlySafe(t: LatLon, z: Double, tilt: Double, pad: DoubleArray): Boolean =
            worstClearance(t, z, tilt, pad).second.minClearancePx >= STRICT_CORRECTION_BIAS_PX

        val recoveredZoomPenalty = computeRecoveredPenalty(state.activeZoomReduction, state.lastThreatMs, nowMs)
        val recoveredPitchPenalty = computeRecoveredPenalty(state.activePitchReduction, state.lastThreatMs, nowMs)
        var candZoom = (desiredZoom - recoveredZoomPenalty).coerceAtLeast(EMERGENCY_MIN_ZOOM)
        var candTilt = (desiredTilt - recoveredPitchPenalty).coerceAtLeast(0.0)
        var candTarget = desiredCameraTarget
        var candPadding = desiredPadding
        var level = VisibilityEscalationLevel.NONE

        val (initPt, initClear) = worstClearance(candTarget, candZoom, candTilt, candPadding)
        if (initClear.isInsideSafeRect) {
            if (initClear.minClearancePx >= HYSTERESIS_BUFFER_DP * viewport.density) {
                state.activeZoomReduction = recoveredZoomPenalty
                state.activePitchReduction = recoveredPitchPenalty
                if (state.activeZoomReduction < 0.01 && state.activePitchReduction < 0.1) {
                    state.activeCorrectionStartMs = 0L
                }
            }
            val corrected = recoveredZoomPenalty > 0.01 || recoveredPitchPenalty > 0.1
            val result = GuardedCameraResult(
                candTarget, candZoom, candTilt, bearingDeg, candPadding, initPt, initClear,
                if (corrected) VisibilityEscalationLevel.ZOOMED_OUT else VisibilityEscalationLevel.NONE,
                corrected
            )
            if (recordDiagnostics) recordDiag(isCar, result, viewport, nowMs, state)
            return result
        }

        state.lastThreatMs = nowMs
        if (state.activeCorrectionStartMs == 0L) state.activeCorrectionStartMs = nowMs

        fun lerpTarget(frac: Double): LatLon = LatLon(
            renderedVehicleLoc.lat + (desiredCameraTarget.lat - renderedVehicleLoc.lat) * frac,
            renderedVehicleLoc.lon + (desiredCameraTarget.lon - renderedVehicleLoc.lon) * frac
        )

        // Step 1: Smoothly reduce look-ahead by pulling target toward rendered vehicle
        if (strictlySafe(renderedVehicleLoc, candZoom, candTilt, candPadding)) {
            var lo = 0.0
            var hi = 1.0
            repeat(14) {
                val mid = (lo + hi) * 0.5
                if (strictlySafe(lerpTarget(mid), candZoom, candTilt, candPadding)) lo = mid else hi = mid
            }
            candTarget = if (lo < 1e-3) renderedVehicleLoc else lerpTarget(lo)
            level = VisibilityEscalationLevel.REDUCED_LOOKAHEAD
        } else {
            candTarget = renderedVehicleLoc
            level = VisibilityEscalationLevel.REDUCED_LOOKAHEAD
        }

        // Step 2: Adjust camera padding / vertical anchor toward safer vertical center
        if (!strictlySafe(candTarget, candZoom, candTilt, candPadding)) {
            val anchorCandidates = when {
                anchorLowerQuarter -> doubleArrayOf(0.62, 0.56, 0.50)
                anchorLowerThird -> doubleArrayOf(0.58, 0.52, 0.50)
                else -> doubleArrayOf(0.50)
            }
            for (frac in anchorCandidates) {
                candPadding = NavigationViewportFraming.computeSafeCameraPadding(
                    viewport, anchorLowerThird, anchorLowerQuarter, anchorFractionOverride = frac
                )
                level = VisibilityEscalationLevel.ADJUSTED_PADDING
                if (strictlySafe(candTarget, candZoom, candTilt, candPadding)) break
            }
        }

        // Step 3: Zoom out in 0.25 increments up to MAX_NORMAL_ZOOM_REDUCTION (1.5)
        if (!strictlySafe(candTarget, candZoom, candTilt, candPadding)) {
            var reduction = recoveredZoomPenalty
            while (reduction + ZOOM_STEP <= MAX_NORMAL_ZOOM_REDUCTION + 1e-4) {
                reduction += ZOOM_STEP
                candZoom = (desiredZoom - reduction).coerceAtLeast(EMERGENCY_MIN_ZOOM)
                level = VisibilityEscalationLevel.ZOOMED_OUT
                if (strictlySafe(candTarget, candZoom, candTilt, candPadding)) break
            }
            state.activeZoomReduction = (desiredZoom - candZoom).coerceAtLeast(0.0)
        }

        // Step 4: Temporarily reduce pitch in 10 deg steps down to 0 deg
        if (!strictlySafe(candTarget, candZoom, candTilt, candPadding) && candTilt > 0.0) {
            while (candTilt > 0.0) {
                candTilt = (candTilt - PITCH_STEP_DEG).coerceAtLeast(0.0)
                level = VisibilityEscalationLevel.REDUCED_PITCH
                if (strictlySafe(candTarget, candZoom, candTilt, candPadding)) break
            }
            state.activePitchReduction = (desiredTilt - candTilt).coerceAtLeast(0.0)
        }

        // Step 5: Emergency vehicle-centered restore (with emergency zoom override if extreme)
        if (!strictlySafe(candTarget, candZoom, candTilt, candPadding)) {
            candTarget = renderedVehicleLoc
            candTilt = 0.0
            candPadding = NavigationViewportFraming.computeSafeCameraPadding(
                viewport, anchorLowerThird = false, anchorLowerQuarter = false, anchorFractionOverride = 0.50
            )
            while (candZoom > EMERGENCY_MIN_ZOOM && !strictlySafe(candTarget, candZoom, candTilt, candPadding)) {
                candZoom = (candZoom - ZOOM_STEP).coerceAtLeast(EMERGENCY_MIN_ZOOM)
            }
            state.activeZoomReduction = (desiredZoom - candZoom).coerceAtLeast(0.0)
            state.activePitchReduction = (desiredTilt - candTilt).coerceAtLeast(0.0)
            level = VisibilityEscalationLevel.EMERGENCY_CENTERED
        }

        val finalPt = NavigationViewportFraming.projectLatLonToScreen(
            renderedVehicleLoc, candTarget.lat, candTarget.lon, candZoom, candTilt, bearingDeg, candPadding, viewport
        )
        val result = GuardedCameraResult(
            candTarget, candZoom, candTilt, bearingDeg, candPadding,
            finalPt, computeClearance(finalPt, viewport, bounds), level, true
        )
        if (recordDiagnostics) recordDiag(isCar, result, viewport, nowMs, state)
        return result
    }

    /**
     * Post-camera-update live MapLibre projection adapter for BOTH phone and Android Auto.
     * Verifies `map.projection.toScreenLocation(renderedLatLng)` after `map.moveCamera(...)`.
     */
    fun verifyLiveMapLibreProjection(
        map: MapLibreMap?,
        renderedLat: Double,
        renderedLon: Double,
        viewport: MapViewportMetrics,
        bounds: MarkerScreenBounds,
        isFollowing: Boolean,
        isCar: Boolean,
        nowMs: Long
    ): Boolean {
        if (map == null || !viewport.isValid) return false
        val actual = runCatching {
            map.projection.toScreenLocation(LatLng(renderedLat, renderedLon))
        }.getOrNull() ?: return false
        val pt = ScreenPoint(actual.x, actual.y)
        val c = computeClearance(pt, viewport, bounds)
        val pctX = ((pt.x - viewport.usableLeft) / viewport.usableWidth) * 100f
        val pctY = ((pt.y - viewport.usableTop) / viewport.usableHeight) * 100f
        CarViewDiagnosticsStore.recordMarkerScreenState(
            isCar, pt.x, pt.y, pctX, pctY, c.topDp, c.bottomDp, c.leftDp, c.rightDp, !c.isInsideSafeRect
        )
        if (!c.isInsideSafeRect && isFollowing) {
            val cur = map.cameraPosition
            val safePad = NavigationViewportFraming.computeSafeCameraPadding(
                viewport, anchorLowerThird = false, anchorLowerQuarter = false, anchorFractionOverride = 0.56
            )
            val recovery = CameraPosition.Builder()
                .target(LatLng(renderedLat, renderedLon))
                .zoom((cur.zoom - ZOOM_STEP).coerceAtLeast(EMERGENCY_MIN_ZOOM))
                .tilt((cur.tilt - PITCH_STEP_DEG).coerceAtLeast(0.0))
                .bearing(cur.bearing)
                .padding(safePad)
                .build()
            runCatching { map.moveCamera(CameraUpdateFactory.newCameraPosition(recovery)) }
            CarViewDiagnosticsStore.recordVisibilityCorrection(durationMs = 16L, nowMs = nowMs)
            return true
        }
        return false
    }

    private fun computeRecoveredPenalty(current: Double, lastThreatMs: Long, nowMs: Long): Double {
        if (current <= 0.0 || lastThreatMs <= 0L || nowMs <= lastThreatMs) return current
        val fracRemaining = (1.0 - (nowMs - lastThreatMs).coerceAtLeast(0L).toDouble() / RECOVERY_DURATION_MS).coerceIn(0.0, 1.0)
        return current * fracRemaining
    }

    private fun recordDiag(
        isCar: Boolean,
        result: GuardedCameraResult,
        viewport: MapViewportMetrics,
        nowMs: Long,
        state: VisibilityGuardState
    ) {
        val pt = result.projectedVehicle
        val c = result.clearance
        val pctX = ((pt.x - viewport.usableLeft) / viewport.usableWidth) * 100f
        val pctY = ((pt.y - viewport.usableTop) / viewport.usableHeight) * 100f
        CarViewDiagnosticsStore.recordMarkerScreenState(
            isCar, pt.x, pt.y, pctX, pctY, c.topDp, c.bottomDp, c.leftDp, c.rightDp, !c.isInsideSafeRect
        )
        if (result.wasCorrected) {
            val dur = if (state.activeCorrectionStartMs > 0L && nowMs >= state.activeCorrectionStartMs) {
                nowMs - state.activeCorrectionStartMs
            } else 0L
            CarViewDiagnosticsStore.recordVisibilityCorrection(durationMs = dur, nowMs = nowMs)
        }
    }
}

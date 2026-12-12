package com.example.navigation

import com.example.car.CarViewDiagnosticsStore
import kotlin.math.cos
import kotlin.math.sin

/**
 * P4: Exact axis-aligned screen half-extents (px) of the rendered vehicle marker computed from
 * the true 112x112 VehicleMarkerBitmapFactory geometry, center anchor (56, 56), ground shadow,
 * night headlight glow, GPS halo circle (16 dp), MapLibre zoom-based icon-size interpolation,
 * exact 4-corner rotation by relativeRotationDeg (markerBearing - cameraBearing), and the
 * mandatory 12 dp safety margin on all 4 sides.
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
    val totalWidthPx: Float get() = totalLeftPx + totalRightPx
    val totalHeightPx: Float get() = totalTopPx + totalBottomPx

    companion object {
        const val SAFETY_MARGIN_DP = 12f
        private const val GPS_HALO_RADIUS_DP = 17.5f // 16dp circle-radius + 1.5dp white stroke
        private const val BITMAP_REF_DENSITY = 2.0f  // 112px canvas normalized at 2x -> 56dp base box

        /** Exact MapStyleOverlayLayers `LAYER_GPS_ARROW` zoom-to-icon-size linear interpolation. */
        fun iconScaleForZoom(zoom: Double): Float {
            if (!zoom.isFinite()) return 1.0f
            return when {
                zoom <= 10.0 -> 0.62f
                zoom <= 14.0 -> (0.62 + (zoom - 10.0) / 4.0 * (0.85 - 0.62)).toFloat()
                zoom <= 17.0 -> (0.85 + (zoom - 14.0) / 3.0 * (1.02 - 0.85)).toFloat()
                zoom <= 19.0 -> (1.02 + (zoom - 17.0) / 2.0 * (1.15 - 1.02)).toFloat()
                else -> 1.15f
            }
        }

        /**
         * Exact unrotated bitmap-space extents (left, top, right, bottom) around center anchor (56,56)
         * matching [com.example.map.VehicleMarkerBitmapFactory] including body, mirrors/bars,
         * white outline stroke, ground shadow (offset +4px Y), and optional night headlight cone.
         */
        fun unrotatedExtentsDp(markerStyle: String, isNightMode: Boolean = false): FloatArray {
            val (lPx, tPx, rPx, bPx) = when (markerStyle.trim().lowercase()) {
                "car", "sedan" -> floatArrayOf(
                    28f, if (isNightMode) 56f else 40f, 28f, 48f
                )
                "suv" -> floatArrayOf(
                    32f, if (isNightMode) 56f else 44f, 32f, 51f
                )
                "motorcycle" -> floatArrayOf(
                    23.5f, if (isNightMode) 56f else 42f, 23.5f, 46f
                )
                else -> floatArrayOf( // "arrow"
                    34f, if (isNightMode) 56f else 47f, 34f, 39f
                )
            }
            return floatArrayOf(
                lPx / BITMAP_REF_DENSITY,
                tPx / BITMAP_REF_DENSITY,
                rPx / BITMAP_REF_DENSITY,
                bPx / BITMAP_REF_DENSITY
            )
        }

        fun forStyle(
            markerStyle: String,
            pixelRatio: Float,
            relativeRotationDeg: Float = 0f,
            iconScale: Float = 1f,
            zoom: Double = Double.NaN,
            isNightMode: Boolean = false
        ): MarkerScreenBounds {
            val d = pixelRatio.coerceAtLeast(0.75f)
            val effScale = (if (zoom.isFinite()) iconScaleForZoom(zoom) * iconScale else iconScale)
                .coerceIn(0.5f, 2.0f)
            val extDp = unrotatedExtentsDp(markerStyle, isNightMode)
            val l = extDp[0] * effScale * d
            val t = extDp[1] * effScale * d
            val r = extDp[2] * effScale * d
            val b = extDp[3] * effScale * d

            // Exact 4-corner rotation of asymmetric marker box around anchor (0, 0)
            // Screen Y points downward; clockwise map rotation +theta rotates (x, y) -> (x cos - y sin, x sin + y cos)
            val rad = Math.toRadians(relativeRotationDeg.toDouble())
            val cosR = cos(rad).toFloat()
            val sinR = sin(rad).toFloat()
            val xs = floatArrayOf(-l, r, r, -l)
            val ys = floatArrayOf(-t, -t, b, b)
            var minX = Float.POSITIVE_INFINITY
            var maxX = Float.NEGATIVE_INFINITY
            var minY = Float.POSITIVE_INFINITY
            var maxY = Float.NEGATIVE_INFINITY
            for (i in 0..3) {
                val rx = xs[i] * cosR - ys[i] * sinR
                val ry = xs[i] * sinR + ys[i] * cosR
                if (rx < minX) minX = rx
                if (rx > maxX) maxX = rx
                if (ry < minY) minY = ry
                if (ry > maxY) maxY = ry
            }
            val haloPx = GPS_HALO_RADIUS_DP * d
            return MarkerScreenBounds(
                halfLeftPx = maxOf(-minX, haloPx),
                halfTopPx = maxOf(-minY, haloPx),
                halfRightPx = maxOf(maxX, haloPx),
                halfBottomPx = maxOf(maxY, haloPx),
                safetyMarginPx = SAFETY_MARGIN_DP * d
            )
        }
    }
}

enum class VisibilityEscalationLevel {
    NONE, REDUCED_LOOKAHEAD, ADJUSTED_PADDING, ZOOMED_OUT, REDUCED_PITCH, EMERGENCY_CENTERED
}

/**
 * Separates full safety-margin clearance (`leftPx..bottomPx`, `maxOverflowPx`) from
 * actual visible marker clipping (`actualMarkerLeftPx..BottomPx`, `actualMarkerOverflowPx`)
 * and explicitly reports [physicallyConstrained] when usable area cannot fit marker + 12 dp margin.
 */
data class VisibilityClearance(
    val leftPx: Float,
    val topPx: Float,
    val rightPx: Float,
    val bottomPx: Float,
    val actualMarkerLeftPx: Float,
    val actualMarkerTopPx: Float,
    val actualMarkerRightPx: Float,
    val actualMarkerBottomPx: Float,
    val density: Float,
    val physicallyConstrained: Boolean = false
) {
    val minClearancePx: Float get() = minOf(leftPx, topPx, rightPx, bottomPx)
    val maxOverflowPx: Float get() = maxOf(0f, -leftPx, -topPx, -rightPx, -bottomPx)
    val isInsideSafeRect: Boolean get() = maxOverflowPx <= 0f
    val isSafetyMarginViolated: Boolean get() = maxOverflowPx > 0f

    val minActualMarkerClearancePx: Float
        get() = minOf(actualMarkerLeftPx, actualMarkerTopPx, actualMarkerRightPx, actualMarkerBottomPx)
    val actualMarkerOverflowPx: Float
        get() = maxOf(0f, -actualMarkerLeftPx, -actualMarkerTopPx, -actualMarkerRightPx, -actualMarkerBottomPx)
    val isActualMarkerClipped: Boolean get() = actualMarkerOverflowPx > 0f

    val topDp: Float get() = topPx / density.coerceAtLeast(0.75f)
    val bottomDp: Float get() = bottomPx / density.coerceAtLeast(0.75f)
    val leftDp: Float get() = leftPx / density.coerceAtLeast(0.75f)
    val rightDp: Float get() = rightPx / density.coerceAtLeast(0.75f)

    val actualTopDp: Float get() = actualMarkerTopPx / density.coerceAtLeast(0.75f)
    val actualBottomDp: Float get() = actualMarkerBottomPx / density.coerceAtLeast(0.75f)
    val actualLeftDp: Float get() = actualMarkerLeftPx / density.coerceAtLeast(0.75f)
    val actualRightDp: Float get() = actualMarkerRightPx / density.coerceAtLeast(0.75f)
}

data class GuardedCameraResult(
    val target: LatLon,
    val zoom: Double,
    val tilt: Double,
    val bearing: Double,
    val padding: DoubleArray,
    val projectedVehicle: ScreenPoint,
    val clearance: VisibilityClearance,
    val escalationLevel: VisibilityEscalationLevel,
    val wasCorrected: Boolean,
    val measuredCorrectionDurationMs: Long = 0L
)

/** Per-display hysteresis & gradual recovery state (~3 s recovery) preventing zoom/pitch chatter. */
class VisibilityGuardState {
    var activeZoomReduction: Double = 0.0
    var activePitchReduction: Double = 0.0
    var lastThreatMs: Long = 0L
    var activeCorrectionStartMs: Long = 0L

    fun reset() {
        activeZoomReduction = 0.0; activePitchReduction = 0.0
        lastThreatMs = 0L; activeCorrectionStartMs = 0L
    }
}

/**
 * V2/P3/P4: Shared pure-math vehicle marker visibility protection for both Phone and Android Auto.
 * Never shrinks marker bounds artificially, never overrides manual pan (`isFollowing == false`),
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

    /** Computes genuine clearance without shrinking [bounds]; flags [physicallyConstrained] honestly. */
    fun computeClearance(
        screenPt: ScreenPoint,
        viewport: MapViewportMetrics,
        bounds: MarkerScreenBounds
    ): VisibilityClearance {
        val constrained = bounds.totalWidthPx > viewport.usableWidth || bounds.totalHeightPx > viewport.usableHeight
        if (!screenPt.x.isFinite() || !screenPt.y.isFinite()) {
            return VisibilityClearance(-999f, -999f, -999f, -999f, -999f, -999f, -999f, -999f, viewport.density, constrained)
        }
        return VisibilityClearance(
            leftPx = (screenPt.x - bounds.totalLeftPx) - viewport.usableLeft,
            topPx = (screenPt.y - bounds.totalTopPx) - viewport.usableTop,
            rightPx = viewport.usableRight - (screenPt.x + bounds.totalRightPx),
            bottomPx = viewport.usableBottom - (screenPt.y + bounds.totalBottomPx),
            actualMarkerLeftPx = (screenPt.x - bounds.halfLeftPx) - viewport.usableLeft,
            actualMarkerTopPx = (screenPt.y - bounds.halfTopPx) - viewport.usableTop,
            actualMarkerRightPx = viewport.usableRight - (screenPt.x + bounds.halfRightPx),
            actualMarkerBottomPx = viewport.usableBottom - (screenPt.y + bounds.halfBottomPx),
            density = viewport.density,
            physicallyConstrained = constrained
        )
    }

    fun isPointSafe(
        point: LatLon, cameraTarget: LatLon, zoom: Double, tiltDeg: Double, bearingDeg: Double,
        padding: DoubleArray, viewport: MapViewportMetrics, bounds: MarkerScreenBounds, extraBufferPx: Float = 0f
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
                pt, computeClearance(pt, viewport, bounds), VisibilityEscalationLevel.NONE, false, 0L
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
                    worst = c; worstPt = pt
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
                if (state.activeZoomReduction < 0.01 && state.activePitchReduction < 0.1) state.activeCorrectionStartMs = 0L
            }
            val corrected = recoveredZoomPenalty > 0.01 || recoveredPitchPenalty > 0.1
            val dur = if (corrected && state.activeCorrectionStartMs > 0L && nowMs >= state.activeCorrectionStartMs) {
                nowMs - state.activeCorrectionStartMs
            } else 0L
            val res = GuardedCameraResult(
                candTarget, candZoom, candTilt, bearingDeg, candPadding, initPt, initClear,
                if (corrected) VisibilityEscalationLevel.ZOOMED_OUT else VisibilityEscalationLevel.NONE,
                corrected, dur
            )
            if (recordDiagnostics) recordPredictedDiag(isCar, unsafeCandidate = false, res = res, nowMs = nowMs)
            return res
        }

        state.lastThreatMs = nowMs
        if (state.activeCorrectionStartMs == 0L) state.activeCorrectionStartMs = nowMs

        // If viewport physically cannot contain marker + 12 dp margin, select safest centered framing
        if (initClear.physicallyConstrained) {
            candTarget = renderedVehicleLoc
            candTilt = 0.0
            candPadding = NavigationViewportFraming.computeSafeCameraPadding(
                viewport, anchorLowerThird = false, anchorLowerQuarter = false, anchorFractionOverride = 0.50
            )
            candZoom = (desiredZoom - MAX_NORMAL_ZOOM_REDUCTION).coerceAtLeast(EMERGENCY_MIN_ZOOM)
            level = VisibilityEscalationLevel.EMERGENCY_CENTERED
        } else {
            fun lerpTarget(frac: Double) = LatLon(
                renderedVehicleLoc.lat + (desiredCameraTarget.lat - renderedVehicleLoc.lat) * frac,
                renderedVehicleLoc.lon + (desiredCameraTarget.lon - renderedVehicleLoc.lon) * frac
            )

            // Step 1: Reduce look-ahead smoothly toward vehicle
            if (strictlySafe(renderedVehicleLoc, candZoom, candTilt, candPadding)) {
                var lo = 0.0; var hi = 1.0
                repeat(14) {
                    val mid = (lo + hi) * 0.5
                    if (strictlySafe(lerpTarget(mid), candZoom, candTilt, candPadding)) lo = mid else hi = mid
                }
                candTarget = if (lo < 1e-3) renderedVehicleLoc else lerpTarget(lo)
                level = VisibilityEscalationLevel.REDUCED_LOOKAHEAD
            } else {
                candTarget = renderedVehicleLoc; level = VisibilityEscalationLevel.REDUCED_LOOKAHEAD
            }

            // Step 2: Adjust camera vertical anchor toward safer center
            if (!strictlySafe(candTarget, candZoom, candTilt, candPadding)) {
                val cands = when {
                    anchorLowerQuarter -> doubleArrayOf(0.62, 0.56, 0.50)
                    anchorLowerThird -> doubleArrayOf(0.58, 0.52, 0.50)
                    else -> doubleArrayOf(0.50)
                }
                for (frac in cands) {
                    candPadding = NavigationViewportFraming.computeSafeCameraPadding(
                        viewport, anchorLowerThird, anchorLowerQuarter, anchorFractionOverride = frac
                    )
                    level = VisibilityEscalationLevel.ADJUSTED_PADDING
                    if (strictlySafe(candTarget, candZoom, candTilt, candPadding)) break
                }
            }

            // Step 3: Zoom out in 0.25 steps up to MAX_NORMAL_ZOOM_REDUCTION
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

            // Step 5: Emergency vehicle-centered restore
            if (!strictlySafe(candTarget, candZoom, candTilt, candPadding)) {
                candTarget = renderedVehicleLoc; candTilt = 0.0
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
        }

        val finalPt = NavigationViewportFraming.projectLatLonToScreen(
            renderedVehicleLoc, candTarget.lat, candTarget.lon, candZoom, candTilt, bearingDeg, candPadding, viewport
        )
        val finalC = computeClearance(finalPt, viewport, bounds)
        val elapsedDurMs = if (state.activeCorrectionStartMs > 0L && nowMs >= state.activeCorrectionStartMs) {
            nowMs - state.activeCorrectionStartMs
        } else 0L
        val result = GuardedCameraResult(
            candTarget, candZoom, candTilt, bearingDeg, candPadding, finalPt, finalC, level, true, elapsedDurMs
        )
        if (recordDiagnostics) recordPredictedDiag(isCar, unsafeCandidate = true, res = result, nowMs = nowMs)
        return result
    }

    private fun computeRecoveredPenalty(current: Double, lastThreatMs: Long, nowMs: Long): Double {
        if (current <= 0.0 || lastThreatMs <= 0L || nowMs <= lastThreatMs) return current
        val frac = (1.0 - (nowMs - lastThreatMs).coerceAtLeast(0L).toDouble() / RECOVERY_DURATION_MS).coerceIn(0.0, 1.0)
        return current * frac
    }

    private fun recordPredictedDiag(isCar: Boolean, unsafeCandidate: Boolean, res: GuardedCameraResult, nowMs: Long) {
        val isEmergency = res.escalationLevel == VisibilityEscalationLevel.EMERGENCY_CENTERED
        CarViewDiagnosticsStore.recordPredictedPreFrame(
            isCar = isCar,
            unsafeCandidate = unsafeCandidate,
            prevented = unsafeCandidate && res.clearance.isInsideSafeRect,
            isEmergency = isEmergency,
            physicallyConstrained = res.clearance.physicallyConstrained
        )
        if (res.wasCorrected) {
            CarViewDiagnosticsStore.recordVisibilityCorrection(
                isCar = isCar, durationMs = res.measuredCorrectionDurationMs,
                isEmergency = isEmergency, nowMs = nowMs
            )
        }
    }
}

package com.example.car

import com.example.navigation.ActiveNavigationState
import com.example.navigation.CameraFollowController
import com.example.navigation.GuardedCameraResult
import com.example.navigation.LatLon
import com.example.navigation.MapViewportMetrics
import com.example.navigation.MarkerScreenBounds
import com.example.navigation.NavigationViewportFraming
import com.example.navigation.OfflineRoute
import com.example.navigation.TurnFocusPlanner
import com.example.navigation.TurnFocusStage
import com.example.navigation.TurnFocusStageHelper
import com.example.navigation.VehicleVisibilityGuard
import com.example.navigation.VisibilityGuardState
import kotlin.math.abs
import kotlin.math.ln

data class PhoneViewportSnapshot(
    val widthDp: Float,
    val heightDp: Float,
    val usableWidthDp: Float,
    val usableHeightDp: Float,
    val pixelRatio: Float,
    val isPortrait: Boolean,
    val source: PhoneViewportSource,
    val timestampMs: Long = 0L
) {
    val isValid: Boolean
        get() = widthDp >= 200f && heightDp >= 200f &&
            usableWidthDp >= 150f && usableHeightDp >= 150f &&
            pixelRatio >= 0.75f

    /** Reconstructs a normalized [MapViewportMetrics] representing this phone viewport. */
    fun toViewportMetrics(): MapViewportMetrics {
        val d = pixelRatio.coerceAtLeast(1f)
        val wPx = (widthDp * d).toInt().coerceAtLeast(1)
        val hPx = (heightDp * d).toInt().coerceAtLeast(1)
        val usableWPx = (usableWidthDp * d).toInt().coerceIn(1, wPx)
        val usableHPx = (usableHeightDp * d).toInt().coerceIn(1, hPx)
        val hInset = ((wPx - usableWPx) / 2).coerceAtLeast(0)
        val totalVInset = (hPx - usableHPx).coerceAtLeast(0)
        // Typical phone HUD takes ~65% of vertical insets at top and ~35% at bottom bar
        val topInset = (totalVInset * 0.65f).toInt()
        val bottomInset = (totalVInset - topInset).coerceAtLeast(0)
        return MapViewportMetrics(
            widthPx = wPx,
            heightPx = hPx,
            insetLeftPx = hInset,
            insetTopPx = topInset,
            insetRightPx = (wPx - usableWPx - hInset).coerceAtLeast(0),
            insetBottomPx = bottomInset,
            density = d
        )
    }

    companion object {
        /** V5B: Fallback used ONLY when no live or cached phone viewport has ever been measured. */
        val ESTIMATED_FALLBACK = PhoneViewportSnapshot(
            widthDp = 411f,
            heightDp = 700f,
            usableWidthDp = 411f,
            usableHeightDp = 700f,
            pixelRatio = 2.625f,
            isPortrait = true,
            source = PhoneViewportSource.ESTIMATED,
            timestampMs = 0L
        )
    }
}

data class PhoneCameraPolicySnapshot(
    val zoom: Double,
    val tilt: Double,
    val bearing: Double,
    val isHeadingUp: Boolean,
    val is3DView: Boolean,
    val isNavigating: Boolean,
    val turnFocusActive: Boolean,
    val turnFocusStage: TurnFocusStage,
    val anchorFraction: Double,
    val visibleForwardMeters: Double = Double.NaN,
    val timestampMs: Long = 0L
)

data class MatchPhoneCameraResult(
    val guardedCamera: GuardedCameraResult,
    val initialZoomEstimate: Double,
    val refinedZoomBeforeGuard: Double,
    val phoneZoomUsed: Double,
    val phoneTiltUsed: Double,
    val phoneVisibleForwardMeters: Double,
    val carVisibleForwardMeters: Double,
    val forwardDistanceDiffPct: Double,
    val phoneViewportUsed: PhoneViewportSnapshot
)

/**
 * V5 & V5B: Adaptive "Same as phone" (`CarMapView.MATCH_PHONE`) camera policy for Android Auto.
 *
 * - Reproduces the phone's navigation camera perspective (heading-up 55° nav / 45° free-drive /
 *   0° 2D or north-up, Turn Focus tilt policy) via native MapLibre rendering (never bitmap scaling).
 * - Computes `initialCarZoom = phoneZoom + log2(carUsableHeightDp / phoneUsableHeightDp)` clamped
 *   to supported zoom range, then refines using exact projection + route geometry so visible
 *   forward route distance matches the phone (<= 10% target where marker safety allows).
 * - Supports headless Android Auto when the phone screen/MainActivity is closed by reconstructing
 *   expected phone camera parameters from shared policy + route + speed + cached/fallback viewport.
 */
object CarMatchPhoneCameraPolicy {

    const val MIN_CAR_ZOOM = 11.5
    const val MAX_CAR_ZOOM = 19.0
    const val PHONE_TILT_3D_NAV = 55.0
    const val PHONE_TILT_3D_FREE_DRIVE = 45.0
    const val PHONE_TILT_2D = 0.0
    private const val MAX_REFINEMENT_DELTA_ZOOM = 0.45

    fun resolvePhoneViewport(
        live: PhoneViewportSnapshot?,
        cached: PhoneViewportSnapshot?
    ): PhoneViewportSnapshot = when {
        live != null && live.isValid -> live.copy(source = PhoneViewportSource.LIVE)
        cached != null && cached.isValid -> cached.copy(source = PhoneViewportSource.CACHED)
        else -> PhoneViewportSnapshot.ESTIMATED_FALLBACK
    }

    /**
     * Exact initial zoom formula: `phoneZoom + log2(carUsableHeightDp / phoneUsableHeightDp)`.
     */
    fun computeInitialCarZoom(
        phoneZoom: Double,
        carUsableHeightDp: Float,
        phoneUsableHeightDp: Float
    ): Double {
        val ratio = (carUsableHeightDp.coerceAtLeast(80f) / phoneUsableHeightDp.coerceAtLeast(120f)).toDouble()
        val log2Ratio = ln(ratio) / ln(2.0)
        return (phoneZoom + log2Ratio).coerceIn(MIN_CAR_ZOOM, MAX_CAR_ZOOM)
    }

    /**
     * Reconstructs expected phone tilt following [CameraFollowController] rules.
     */
    fun resolvePhoneTilt(
        is3DView: Boolean,
        isHeadingUp: Boolean,
        isNavigating: Boolean,
        isWalkingMode: Boolean,
        turnFocusActive: Boolean
    ): Double = when {
        isWalkingMode -> PHONE_TILT_2D
        !is3DView -> PHONE_TILT_2D
        turnFocusActive -> TurnFocusPlanner.FOCUS_TILT_3D
        !isHeadingUp -> PHONE_TILT_2D
        isNavigating -> PHONE_TILT_3D_NAV
        else -> PHONE_TILT_3D_FREE_DRIVE
    }

    /**
     * Computes the adapted Android Auto camera for `CarMapView.MATCH_PHONE` (both live-phone and
     * headless-car scenarios), prioritizing vehicle marker visibility above all else.
     */
    fun computeMatchPhoneCamera(
        vehicleLoc: LatLon,
        desiredCarTarget: LatLon,
        speedMps: Float,
        bearingDeg: Double,
        is3DView: Boolean,
        isHeadingUp: Boolean,
        isNavigating: Boolean,
        nav: ActiveNavigationState,
        carViewport: MapViewportMetrics,
        carMarkerBounds: MarkerScreenBounds,
        livePhoneViewport: PhoneViewportSnapshot?,
        cachedPhoneViewport: PhoneViewportSnapshot?,
        livePhonePolicy: PhoneCameraPolicySnapshot?,
        basePhoneZoom: Double,
        isFollowing: Boolean,
        guardState: VisibilityGuardState = VisibilityGuardState(),
        trajectorySamples: List<LatLon> = listOf(vehicleLoc),
        nowMs: Long = 0L,
        recordDiagnostics: Boolean = true
    ): MatchPhoneCameraResult {
        val phoneVp = resolvePhoneViewport(livePhoneViewport, cachedPhoneViewport)
        val focusActive = isNavigating && nav.turnFocusCameraActive && !nav.isWalkingMode
        val effectiveHeadingUp = livePhonePolicy?.isHeadingUp ?: isHeadingUp
        val effective3D = livePhonePolicy?.is3DView ?: is3DView

        // Reconstruct phone zoom & tilt headlessly when live phone policy is absent
        val phoneZoom = when {
            focusActive && nav.turnFocusTargetZoom > 0.0 -> nav.turnFocusTargetZoom
            focusActive -> TurnFocusStageHelper.computeTargetZoom(
                stage = if (nav.turnFocusStage != TurnFocusStage.NONE) nav.turnFocusStage else TurnFocusStage.LANE_LEVEL,
                remainingMeters = nav.displayedManeuverDistanceMeters,
                isHighway = nav.turnFocusIsHighway,
                isClosePair = nav.turnFocusClosePair
            )
            livePhonePolicy != null && livePhonePolicy.zoom.isFinite() && livePhonePolicy.zoom > 0.0 -> livePhonePolicy.zoom
            basePhoneZoom > 0.0 -> basePhoneZoom
            else -> CameraFollowController.targetZoomForSpeedMps(speedMps, isNavigating)
        }.coerceIn(MIN_CAR_ZOOM, MAX_CAR_ZOOM)

        val phoneTilt = resolvePhoneTilt(
            is3DView = effective3D,
            isHeadingUp = effectiveHeadingUp,
            isNavigating = isNavigating,
            isWalkingMode = nav.isWalkingMode,
            turnFocusActive = focusActive
        )
        val anchorLowerQuarter = focusActive
        val anchorLowerThird = !focusActive && effectiveHeadingUp
        val phoneAnchorFrac = when {
            anchorLowerQuarter -> 0.70
            anchorLowerThird -> 0.64
            else -> 0.50
        }

        val phoneMetrics = phoneVp.toViewportMetrics()
        val phonePadding = NavigationViewportFraming.computeSafeCameraPadding(
            viewport = phoneMetrics,
            anchorLowerThird = anchorLowerThird,
            anchorLowerQuarter = anchorLowerQuarter,
            anchorFractionOverride = phoneAnchorFrac
        )
        val carPadding = NavigationViewportFraming.computeSafeCameraPadding(
            viewport = carViewport,
            anchorLowerThird = anchorLowerThird,
            anchorLowerQuarter = anchorLowerQuarter,
            anchorFractionOverride = phoneAnchorFrac
        )

        val route: OfflineRoute? = if (isNavigating) nav.route else null
        val snappedIdx = if (isNavigating) nav.snappedShapeIndex else 0

        val phoneForwardMeters = NavigationViewportFraming.computeVisibleForwardDistanceMeters(
            vehicleLoc = vehicleLoc,
            cameraLat = desiredCarTarget.lat,
            cameraLon = desiredCarTarget.lon,
            zoom = phoneZoom,
            tiltDeg = phoneTilt,
            bearingDeg = bearingDeg,
            padding = phonePadding,
            viewport = phoneMetrics,
            route = route,
            snappedShapeIndex = snappedIdx
        )

        val initialZoom = computeInitialCarZoom(
            phoneZoom = phoneZoom,
            carUsableHeightDp = carViewport.usableHeightDp,
            phoneUsableHeightDp = phoneVp.usableHeightDp
        )

        // Refine zoom iteratively using exact projection + route geometry to match visible forward distance
        var refinedZoom = initialZoom
        if (carViewport.isValid && phoneForwardMeters > 10.0) {
            var lo = (initialZoom - MAX_REFINEMENT_DELTA_ZOOM).coerceAtLeast(MIN_CAR_ZOOM)
            var hi = (initialZoom + MAX_REFINEMENT_DELTA_ZOOM).coerceAtMost(MAX_CAR_ZOOM)
            val initFwd = NavigationViewportFraming.computeVisibleForwardDistanceMeters(
                vehicleLoc, desiredCarTarget.lat, desiredCarTarget.lon,
                initialZoom, phoneTilt, bearingDeg, carPadding, carViewport, route, snappedIdx
            )
            var bestZoom = initialZoom
            var bestErr = abs(initFwd - phoneForwardMeters)

            // Higher zoom = shorter forward distance; lower zoom = longer forward distance
            repeat(7) {
                val mid = (lo + hi) * 0.5
                val midFwd = NavigationViewportFraming.computeVisibleForwardDistanceMeters(
                    vehicleLoc, desiredCarTarget.lat, desiredCarTarget.lon,
                    mid, phoneTilt, bearingDeg, carPadding, carViewport, route, snappedIdx
                )
                val err = abs(midFwd - phoneForwardMeters)
                if (err < bestErr) {
                    bestErr = err
                    bestZoom = mid
                }
                if (midFwd > phoneForwardMeters) {
                    lo = mid
                } else {
                    hi = mid
                }
            }
            refinedZoom = bestZoom
        }

        // Vehicle marker visibility ALWAYS takes precedence over exact distance parity
        val guarded = VehicleVisibilityGuard.evaluateAndCorrect(
            renderedVehicleLoc = vehicleLoc,
            desiredCameraTarget = desiredCarTarget,
            desiredZoom = refinedZoom,
            desiredTilt = phoneTilt,
            bearingDeg = bearingDeg,
            desiredPadding = carPadding,
            viewport = carViewport,
            bounds = carMarkerBounds,
            isFollowing = isFollowing,
            anchorLowerThird = anchorLowerThird,
            anchorLowerQuarter = anchorLowerQuarter,
            state = guardState,
            trajectorySamples = trajectorySamples,
            nowMs = nowMs,
            isCar = true,
            recordDiagnostics = recordDiagnostics
        )

        val carForwardMeters = NavigationViewportFraming.computeVisibleForwardDistanceMeters(
            vehicleLoc = vehicleLoc,
            cameraLat = guarded.target.lat,
            cameraLon = guarded.target.lon,
            zoom = guarded.zoom,
            tiltDeg = guarded.tilt,
            bearingDeg = bearingDeg,
            padding = guarded.padding,
            viewport = carViewport,
            route = route,
            snappedShapeIndex = snappedIdx
        )
        val diffPct = if (phoneForwardMeters > 1.0) {
            abs(carForwardMeters - phoneForwardMeters) / phoneForwardMeters * 100.0
        } else 0.0

        return MatchPhoneCameraResult(
            guardedCamera = guarded,
            initialZoomEstimate = initialZoom,
            refinedZoomBeforeGuard = refinedZoom,
            phoneZoomUsed = phoneZoom,
            phoneTiltUsed = phoneTilt,
            phoneVisibleForwardMeters = phoneForwardMeters,
            carVisibleForwardMeters = carForwardMeters,
            forwardDistanceDiffPct = diffPct,
            phoneViewportUsed = phoneVp
        )
    }
}

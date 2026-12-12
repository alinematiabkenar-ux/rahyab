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
import com.example.navigation.VisibilityEscalationLevel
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
    val timestampMs: Long = 0L,
    val isLiveSurfaceActive: Boolean = source == PhoneViewportSource.LIVE,
    val surfaceOwnerId: Long = 0L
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
        val topInset = (totalVInset * 0.65f).toInt()
        val bottomInset = (totalVInset - topInset).coerceAtLeast(0)
        return MapViewportMetrics(
            widthPx = wPx, heightPx = hPx, insetLeftPx = hInset, insetTopPx = topInset,
            insetRightPx = (wPx - usableWPx - hInset).coerceAtLeast(0), insetBottomPx = bottomInset, density = d
        )
    }

    companion object {
        /** V5B/P6: Fallback used ONLY when no valid live or cached phone viewport exists. */
        val ESTIMATED_FALLBACK = PhoneViewportSnapshot(
            widthDp = 411f, heightDp = 700f, usableWidthDp = 411f, usableHeightDp = 700f,
            pixelRatio = 2.625f, isPortrait = true, source = PhoneViewportSource.ESTIMATED,
            timestampMs = 0L, isLiveSurfaceActive = false, surfaceOwnerId = 0L
        )
    }
}

/**
 * P5/P6: Actual final applied phone camera state with lifecycle ownership and freshness metadata.
 */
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
    val timestampMs: Long = 0L,
    val cameraLat: Double = Double.NaN,
    val cameraLon: Double = Double.NaN,
    val padLeft: Double = 0.0,
    val padTop: Double = 0.0,
    val padRight: Double = 0.0,
    val padBottom: Double = 0.0,
    val viewport: MapViewportMetrics? = null,
    val vehicleLat: Double = Double.NaN,
    val vehicleLon: Double = Double.NaN,
    val snappedShapeIndex: Int = 0,
    val routeId: String? = null,
    val maneuverIndex: Int = -1,
    val isFollowing: Boolean = true,
    val isManualExploration: Boolean = false,
    val isLiveSurfaceActive: Boolean = true,
    val surfaceOwnerId: Long = 0L,
    val cameraGeneration: Long = 0L
) {
    val hasAppliedCameraCoordinates: Boolean
        get() = cameraLat.isFinite() && cameraLon.isFinite() && zoom.isFinite() && zoom > 0.0
    fun paddingArray(): DoubleArray = doubleArrayOf(padLeft, padTop, padRight, padBottom)
}

data class ResolvedPhoneState(
    val viewport: PhoneViewportSnapshot,
    val usableLivePolicy: PhoneCameraPolicySnapshot?,
    val rejectReason: String?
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
    val phoneViewportUsed: PhoneViewportSnapshot,
    val usedLivePhoneAppliedCamera: Boolean = false,
    val phoneFreshnessRejectReason: String? = null,
    val parityRelaxationReason: String? = null
)

/**
 * V5/V5B/P5/P6: Adaptive "Same as phone" (`CarMapView.MATCH_PHONE`) camera policy for Android Auto.
 *
 * - Evaluates lifecycle ownership, monotonic freshness, route identity, manual-pan status, and
 *   camera generation before accepting a phone snapshot as LIVE.
 * - Uses the phone's ACTUAL final applied camera state when LIVE (never desiredCarTarget).
 * - Measures phone and car forward visible route distance independently from the same matched-route
 *   progress and records explicit relaxation reasons whenever marker safety or geometry takes priority.
 */
object CarMatchPhoneCameraPolicy {

    const val MIN_CAR_ZOOM = 11.5
    const val MAX_CAR_ZOOM = 19.0
    const val PHONE_TILT_3D_NAV = 55.0
    const val PHONE_TILT_3D_FREE_DRIVE = 45.0
    const val PHONE_TILT_2D = 0.0
    const val MAX_LIVE_POLICY_AGE_MS = 4_000L
    const val PARITY_TARGET_PCT = 10.0
    private const val MAX_REFINEMENT_DELTA_ZOOM = 0.85

    /**
     * P6: Strict fallback order:
     * 1. Valid LIVE phone viewport + fresh, active, route-matching, following phone camera
     * 2. CACHED valid phone viewport (stable dimensions only) + reconstructed current policy
     * 3. ESTIMATED 411 x 700 dp viewport + reconstructed current policy
     */
    fun resolvePhoneState(
        liveViewport: PhoneViewportSnapshot?,
        cachedViewport: PhoneViewportSnapshot?,
        livePolicy: PhoneCameraPolicySnapshot?,
        currentRouteId: String?,
        nowElapsedMs: Long,
        minValidGeneration: Long = 0L
    ): ResolvedPhoneState {
        val reject = validateLivePolicy(liveViewport, livePolicy, currentRouteId, nowElapsedMs, minValidGeneration)
        if (reject == null && liveViewport != null && liveViewport.isValid && livePolicy != null) {
            return ResolvedPhoneState(
                viewport = liveViewport.copy(source = PhoneViewportSource.LIVE),
                usableLivePolicy = livePolicy,
                rejectReason = null
            )
        }
        val fallbackVp = when {
            liveViewport != null && liveViewport.isValid && liveViewport.isLiveSurfaceActive && reject == "NO_LIVE_POLICY" ->
                liveViewport.copy(source = PhoneViewportSource.LIVE)
            cachedViewport != null && cachedViewport.isValid ->
                cachedViewport.copy(source = PhoneViewportSource.CACHED, isLiveSurfaceActive = false)
            else -> PhoneViewportSnapshot.ESTIMATED_FALLBACK
        }
        return ResolvedPhoneState(viewport = fallbackVp, usableLivePolicy = null, rejectReason = reject)
    }

    fun resolvePhoneViewport(
        live: PhoneViewportSnapshot?,
        cached: PhoneViewportSnapshot?,
        nowElapsedMs: Long = 0L
    ): PhoneViewportSnapshot {
        val liveFresh = live != null && live.isValid && live.isLiveSurfaceActive &&
            (nowElapsedMs <= 0L || live.timestampMs <= 0L || (nowElapsedMs - live.timestampMs) in 0L..MAX_LIVE_POLICY_AGE_MS * 3)
        return when {
            liveFresh -> live!!.copy(source = PhoneViewportSource.LIVE)
            cached != null && cached.isValid -> cached.copy(source = PhoneViewportSource.CACHED, isLiveSurfaceActive = false)
            else -> PhoneViewportSnapshot.ESTIMATED_FALLBACK
        }
    }

    private fun validateLivePolicy(
        liveViewport: PhoneViewportSnapshot?,
        livePolicy: PhoneCameraPolicySnapshot?,
        currentRouteId: String?,
        nowElapsedMs: Long,
        minValidGeneration: Long
    ): String? {
        if (livePolicy == null) return "NO_LIVE_POLICY"
        if (!livePolicy.isLiveSurfaceActive) return "SURFACE_INACTIVE"
        if (liveViewport == null || !liveViewport.isValid || !liveViewport.isLiveSurfaceActive) return "VIEWPORT_INACTIVE"
        if (livePolicy.surfaceOwnerId != 0L && liveViewport.surfaceOwnerId != 0L &&
            livePolicy.surfaceOwnerId != liveViewport.surfaceOwnerId
        ) return "OWNER_MISMATCH"
        if (!livePolicy.isFollowing || livePolicy.isManualExploration) return "MANUAL_EXPLORATION"
        if (livePolicy.cameraGeneration < minValidGeneration) return "STALE_GENERATION"
        if (currentRouteId != null && livePolicy.routeId != null && livePolicy.routeId != currentRouteId) {
            return "ROUTE_MISMATCH"
        }
        if (nowElapsedMs > 0L && livePolicy.timestampMs > 0L) {
            val ageMs = nowElapsedMs - livePolicy.timestampMs
            if (ageMs < 0L || ageMs > MAX_LIVE_POLICY_AGE_MS) return "STALE_TIMESTAMP"
        }
        return null
    }

    /** Exact initial zoom formula: `phoneZoom + log2(carUsableHeightDp / phoneUsableHeightDp)`. */
    fun computeInitialCarZoom(
        phoneZoom: Double,
        carUsableHeightDp: Float,
        phoneUsableHeightDp: Float
    ): Double {
        val ratio = (carUsableHeightDp.coerceAtLeast(80f) / phoneUsableHeightDp.coerceAtLeast(120f)).toDouble()
        return (phoneZoom + ln(ratio) / ln(2.0)).coerceIn(MIN_CAR_ZOOM, MAX_CAR_ZOOM)
    }

    fun resolvePhoneTilt(
        is3DView: Boolean, isHeadingUp: Boolean, isNavigating: Boolean,
        isWalkingMode: Boolean, turnFocusActive: Boolean
    ): Double = when {
        isWalkingMode || !is3DView -> PHONE_TILT_2D
        turnFocusActive -> TurnFocusPlanner.FOCUS_TILT_3D
        !isHeadingUp -> PHONE_TILT_2D
        isNavigating -> PHONE_TILT_3D_NAV
        else -> PHONE_TILT_3D_FREE_DRIVE
    }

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
        recordDiagnostics: Boolean = true,
        minValidPhoneGeneration: Long = 0L
    ): MatchPhoneCameraResult {
        val resolved = resolvePhoneState(
            liveViewport = livePhoneViewport,
            cachedViewport = cachedPhoneViewport,
            livePolicy = livePhonePolicy,
            currentRouteId = if (isNavigating) nav.route?.id else null,
            nowElapsedMs = nowMs,
            minValidGeneration = minValidPhoneGeneration
        )
        val phoneVp = resolved.viewport
        val livePol = resolved.usableLivePolicy

        val focusActive = isNavigating && nav.turnFocusCameraActive && !nav.isWalkingMode
        val effectiveHeadingUp = livePol?.isHeadingUp ?: isHeadingUp
        val effective3D = livePol?.is3DView ?: is3DView
        val effectiveCarBearing = if (effectiveHeadingUp) bearingDeg else 0.0

        // P5: Use actual live phone zoom/tilt/target/padding/viewport when LIVE; otherwise reconstruct independently
        val phoneZoom = when {
            livePol != null && livePol.zoom.isFinite() && livePol.zoom > 0.0 -> livePol.zoom
            focusActive && nav.turnFocusTargetZoom > 0.0 -> nav.turnFocusTargetZoom
            focusActive -> TurnFocusStageHelper.computeTargetZoom(
                stage = if (nav.turnFocusStage != TurnFocusStage.NONE) nav.turnFocusStage else TurnFocusStage.LANE_LEVEL,
                remainingMeters = nav.displayedManeuverDistanceMeters,
                isHighway = nav.turnFocusIsHighway, isClosePair = nav.turnFocusClosePair
            )
            basePhoneZoom > 0.0 -> basePhoneZoom
            else -> CameraFollowController.targetZoomForSpeedMps(speedMps, isNavigating)
        }.coerceIn(MIN_CAR_ZOOM, MAX_CAR_ZOOM)

        val phoneTilt = livePol?.tilt?.takeIf { it.isFinite() } ?: resolvePhoneTilt(
            is3DView = effective3D, isHeadingUp = effectiveHeadingUp,
            isNavigating = isNavigating, isWalkingMode = nav.isWalkingMode, turnFocusActive = focusActive
        )
        val anchorLowerQuarter = focusActive
        val anchorLowerThird = !focusActive && effectiveHeadingUp
        val phoneAnchorFrac = livePol?.anchorFraction?.takeIf { it in 0.40..0.78 } ?: when {
            anchorLowerQuarter -> 0.70; anchorLowerThird -> 0.64; else -> 0.50
        }

        val phoneMetrics = livePol?.viewport?.takeIf { it.isValid } ?: phoneVp.toViewportMetrics()
        val phonePadding = if (livePol != null && livePol.viewport?.isValid == true) {
            livePol.paddingArray()
        } else {
            NavigationViewportFraming.computeSafeCameraPadding(
                phoneMetrics, anchorLowerThird, anchorLowerQuarter, anchorFractionOverride = phoneAnchorFrac
            )
        }
        val phoneTarget = when {
            livePol != null && livePol.hasAppliedCameraCoordinates -> LatLon(livePol.cameraLat, livePol.cameraLon)
            focusActive && isNavigating -> TurnFocusStageHelper.computeApproachCameraTarget(
                nav.route, nav.displayedManeuver, vehicleLoc, nav.displayedManeuverDistanceMeters,
                if (nav.turnFocusStage != TurnFocusStage.NONE) nav.turnFocusStage else TurnFocusStage.LANE_LEVEL
            )
            else -> vehicleLoc // Reconstructed phone follow camera centers on vehicle with lower-third padding
        }
        val phoneBearing = livePol?.bearing?.takeIf { it.isFinite() } ?: effectiveCarBearing

        val carPadding = NavigationViewportFraming.computeSafeCameraPadding(
            carViewport, anchorLowerThird, anchorLowerQuarter, anchorFractionOverride = phoneAnchorFrac
        )
        val route: OfflineRoute? = if (isNavigating) nav.route else null
        val snappedIdx = if (isNavigating) nav.snappedShapeIndex else 0

        // Measure phone forward distance independently from the SAME matched-route progress (vehicleLoc, snappedIdx)
        val phoneForwardMeters = NavigationViewportFraming.computeVisibleForwardDistanceMeters(
            vehicleLoc = vehicleLoc,
            cameraLat = phoneTarget.lat,
            cameraLon = phoneTarget.lon,
            zoom = phoneZoom,
            tiltDeg = phoneTilt,
            bearingDeg = phoneBearing,
            padding = phonePadding,
            viewport = phoneMetrics,
            route = route,
            snappedShapeIndex = snappedIdx
        )

        val initialZoom = computeInitialCarZoom(phoneZoom, carViewport.usableHeightDp, phoneMetrics.usableHeightDp)
        var refinedZoom = initialZoom
        if (carViewport.isValid && phoneForwardMeters > 10.0) {
            var lo = (initialZoom - MAX_REFINEMENT_DELTA_ZOOM).coerceAtLeast(MIN_CAR_ZOOM)
            var hi = (initialZoom + MAX_REFINEMENT_DELTA_ZOOM).coerceAtMost(MAX_CAR_ZOOM)
            var bestZoom = initialZoom
            var bestErr = abs(
                NavigationViewportFraming.computeVisibleForwardDistanceMeters(
                    vehicleLoc, desiredCarTarget.lat, desiredCarTarget.lon,
                    initialZoom, phoneTilt, effectiveCarBearing, carPadding, carViewport, route, snappedIdx
                ) - phoneForwardMeters
            )
            repeat(8) {
                val mid = (lo + hi) * 0.5
                val midFwd = NavigationViewportFraming.computeVisibleForwardDistanceMeters(
                    vehicleLoc, desiredCarTarget.lat, desiredCarTarget.lon,
                    mid, phoneTilt, effectiveCarBearing, carPadding, carViewport, route, snappedIdx
                )
                val err = abs(midFwd - phoneForwardMeters)
                if (err < bestErr) { bestErr = err; bestZoom = mid }
                if (midFwd > phoneForwardMeters) lo = mid else hi = mid
            }
            refinedZoom = bestZoom
        }

        val guarded = VehicleVisibilityGuard.evaluateAndCorrect(
            renderedVehicleLoc = vehicleLoc,
            desiredCameraTarget = desiredCarTarget,
            desiredZoom = refinedZoom,
            desiredTilt = phoneTilt,
            bearingDeg = effectiveCarBearing,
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
            bearingDeg = guarded.bearing,
            padding = guarded.padding,
            viewport = carViewport,
            route = route,
            snappedShapeIndex = snappedIdx
        )
        val diffPct = if (phoneForwardMeters > 1.0) {
            abs(carForwardMeters - phoneForwardMeters) / phoneForwardMeters * 100.0
        } else 0.0

        val relaxReason = if (diffPct > PARITY_TARGET_PCT) {
            when {
                guarded.wasCorrected && guarded.escalationLevel != VisibilityEscalationLevel.NONE ->
                    "VISIBILITY_GUARD_${guarded.escalationLevel.name}"
                !effectiveHeadingUp && phoneTilt < 1.0 -> "NORTH_UP_2D_ASPECT"
                refinedZoom <= MIN_CAR_ZOOM + 0.05 || refinedZoom >= MAX_CAR_ZOOM - 0.05 -> "ZOOM_RANGE_CLAMP"
                else -> "GEOMETRY_OR_ASPECT_LIMIT"
            }
        } else null

        return MatchPhoneCameraResult(
            guardedCamera = guarded,
            initialZoomEstimate = initialZoom,
            refinedZoomBeforeGuard = refinedZoom,
            phoneZoomUsed = phoneZoom,
            phoneTiltUsed = phoneTilt,
            phoneVisibleForwardMeters = phoneForwardMeters,
            carVisibleForwardMeters = carForwardMeters,
            forwardDistanceDiffPct = diffPct,
            phoneViewportUsed = phoneVp,
            usedLivePhoneAppliedCamera = livePol != null && livePol.hasAppliedCameraCoordinates,
            phoneFreshnessRejectReason = resolved.rejectReason,
            parityRelaxationReason = relaxReason
        )
    }
}

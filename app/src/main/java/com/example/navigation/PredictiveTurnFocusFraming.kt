package com.example.navigation

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

data class PredictiveTurnFocusRequest(
    val route: OfflineRoute?,
    val maneuver: RouteManeuver?,
    val vehicleLoc: LatLon,
    val snappedShapeIndex: Int,
    val speedMps: Float,
    val bearingDeg: Double,
    val remainingMeters: Double,
    val stage: TurnFocusStage,
    val baseZoom: Double,
    val tiltDeg: Double,
    val animDurationMs: Int,
    val useEaseOut: Boolean,
    val viewport: MapViewportMetrics,
    val markerBounds: MarkerScreenBounds,
    val isFollowing: Boolean,
    val isCar: Boolean,
    val simulationSpeedMultiplier: Int = 1,
    val gpsAgeMs: Long = Long.MAX_VALUE,
    val gpsAccuracyMeters: Float = Float.NaN,
    val alreadyInterpolatedMeters: Double = 0.0,
    val nowMs: Long = 0L
)

data class PredictiveTurnFocusResult(
    val guardedCamera: GuardedCameraResult,
    val predictedTrajectory: List<LatLon>,
    val junctionPivot: LatLon?,
    val outgoingRoadPoint: LatLon?,
    val junctionVisible: Boolean
)

/**
 * V3/P8: Predictive Turn Focus framing along active route geometry (never straight-line extrapolation).
 *
 * Samples the vehicle's current, intermediate, and final predicted positions during the camera
 * transition using actual animation duration, easing, speed, simulation multiplier, and real GPS
 * age/accuracy damping, without ever extrapolating blindly through an intersection during outages.
 */
object PredictiveTurnFocusFraming {

    private const val STATIONARY_SPEED_MPS = 0.5f
    private const val MAX_PREDICTION_HORIZON_SEC = 1.6
    private const val OUTGOING_PREVIEW_METERS = 35.0
    const val GPS_OUTAGE_STOP_EXTRAPOLATION_MS = 5_000L
    private val SAMPLE_FRACTIONS = doubleArrayOf(0.0, 0.25, 0.50, 0.75, 1.0)

    /** Resolves monotonic GPS fix age; returns [Long.MAX_VALUE] when unknown (never assumes fresh). */
    fun resolveGpsAgeMs(fixElapsedMs: Long, nowElapsedMs: Long, isSimulated: Boolean): Long {
        if (isSimulated) return 0L
        if (fixElapsedMs <= 0L || nowElapsedMs <= 0L) return Long.MAX_VALUE
        return (nowElapsedMs - fixElapsedMs).coerceAtLeast(0L)
    }

    /**
     * Predicts positions along [route] geometry from [vehicleLoc] over [animDurationMs], accounting
     * for easing curve, speed, simulation multiplier, real GPS age/accuracy damping, and preventing
     * stale/weak GPS from predicting the vehicle past an upcoming intersection.
     */
    fun predictPositionsAlongRoute(
        route: OfflineRoute?,
        vehicleLoc: LatLon,
        snappedShapeIndex: Int,
        speedMps: Float,
        bearingDeg: Double,
        animDurationMs: Int,
        useEaseOut: Boolean,
        simulationSpeedMultiplier: Int = 1,
        gpsAgeMs: Long = 0L,
        gpsAccuracyMeters: Float = Float.NaN,
        alreadyInterpolatedMeters: Double = 0.0,
        distanceToManeuverMeters: Double = Double.POSITIVE_INFINITY
    ): List<LatLon> {
        if (speedMps < STATIONARY_SPEED_MPS || animDurationMs <= 0) {
            return listOf(vehicleLoc)
        }
        val effectiveSim = simulationSpeedMultiplier.coerceIn(1, 16)
        val horizonSec = (animDurationMs / 1000.0).coerceIn(0.0, MAX_PREDICTION_HORIZON_SEC)
        // P8: Real monotonic GPS age damping — stop extrapolating during outages (>= 5 s or unknown)
        val ageDamp = when {
            gpsAgeMs < 0L -> 0.25
            gpsAgeMs == Long.MAX_VALUE || gpsAgeMs >= GPS_OUTAGE_STOP_EXTRAPOLATION_MS -> 0.0
            gpsAgeMs <= 1_000L -> 1.0
            else -> (1.0 - (gpsAgeMs - 1_000L).toDouble() / (GPS_OUTAGE_STOP_EXTRAPOLATION_MS - 1_000L)).coerceIn(0.0, 1.0)
        }
        // P8: Never assume unknown accuracy is 5m — treat NaN/non-positive conservatively
        val accDamp = when {
            !gpsAccuracyMeters.isFinite() || gpsAccuracyMeters <= 0f -> 0.25
            gpsAccuracyMeters <= 12f -> 1.0
            gpsAccuracyMeters >= 40f -> 0.20
            else -> 1.0 - 0.80 * ((gpsAccuracyMeters - 12f) / 28f)
        }
        var totalDistMeters = (speedMps.toDouble() * effectiveSim * horizonSec * ageDamp * accDamp - alreadyInterpolatedMeters)
            .coerceIn(0.0, 120.0)
        // Never move predicted position through an upcoming intersection when GPS is stale or weak
        val gpsDegraded = gpsAgeMs > 1_500L || !gpsAccuracyMeters.isFinite() || gpsAccuracyMeters <= 0f || gpsAccuracyMeters > 20f
        if (gpsDegraded && distanceToManeuverMeters.isFinite() && distanceToManeuverMeters > 0.0) {
            totalDistMeters = totalDistMeters.coerceAtMost((distanceToManeuverMeters - 5.0).coerceAtLeast(0.0))
        }
        if (totalDistMeters < 1.0) return listOf(vehicleLoc)

        val out = ArrayList<LatLon>(SAMPLE_FRACTIONS.size)
        for (rawT in SAMPLE_FRACTIONS) {
            val easedT = if (useEaseOut) {
                val inv = 1.0 - rawT
                1.0 - inv.pow(3.0)
            } else {
                rawT
            }
            val dist = totalDistMeters * easedT
            out.add(advanceAlongRoute(route, vehicleLoc, snappedShapeIndex, bearingDeg, dist))
        }
        return out
    }

    /** Advances [distanceMeters] strictly along [route] polyline vertices from [vehicleLoc]. */
    fun advanceAlongRoute(
        route: OfflineRoute?,
        vehicleLoc: LatLon,
        snappedShapeIndex: Int,
        fallbackBearingDeg: Double,
        distanceMeters: Double
    ): LatLon {
        if (distanceMeters <= 0.1) return vehicleLoc
        val shape = route?.shape
        if (shape == null || shape.size < 2) {
            // Only used when no route exists (free-drive)
            val rad = Math.toRadians(fallbackBearingDeg)
            val mLat = GeoMath.metersPerDegreeLat(vehicleLoc.lat)
            val mLon = GeoMath.metersPerDegreeLon(vehicleLoc.lat)
            return LatLon(
                lat = vehicleLoc.lat + (distanceMeters * cos(rad)) / mLat,
                lon = vehicleLoc.lon + (distanceMeters * sin(rad)) / mLon
            )
        }
        var remaining = distanceMeters
        var prev = vehicleLoc
        val startIdx = snappedShapeIndex.coerceIn(0, shape.lastIndex)
        for (i in (startIdx + 1)..shape.lastIndex) {
            val next = shape[i]
            val segLen = GeoMath.haversineMeters(prev.lat, prev.lon, next.lat, next.lon)
            if (segLen <= 1e-4) continue
            if (remaining <= segLen) {
                val frac = (remaining / segLen).coerceIn(0.0, 1.0)
                return LatLon(
                    lat = prev.lat + (next.lat - prev.lat) * frac,
                    lon = prev.lon + (next.lon - prev.lon) * frac
                )
            }
            remaining -= segLen
            prev = next
        }
        return shape.last()
    }

    fun computePredictiveFocusFraming(
        request: PredictiveTurnFocusRequest,
        guardState: VisibilityGuardState = VisibilityGuardState(),
        recordDiagnostics: Boolean = true
    ): PredictiveTurnFocusResult {
        val desiredTarget = TurnFocusStageHelper.computeApproachCameraTarget(
            route = request.route,
            maneuver = request.maneuver,
            vehicleLoc = request.vehicleLoc,
            remainingMeters = request.remainingMeters,
            stage = request.stage
        )
        val junctionPivot = request.route?.let { r ->
            request.maneuver?.let { m ->
                r.shape.getOrNull(m.beginShapeIndex.coerceIn(0, r.shape.lastIndex.coerceAtLeast(0)))
            }
        }
        val outgoingPoint = if (request.route != null && request.maneuver != null && junctionPivot != null) {
            advanceAlongRoute(
                route = request.route,
                vehicleLoc = junctionPivot,
                snappedShapeIndex = request.maneuver.beginShapeIndex,
                fallbackBearingDeg = request.bearingDeg,
                distanceMeters = OUTGOING_PREVIEW_METERS
            )
        } else null

        val trajectory = predictPositionsAlongRoute(
            route = request.route,
            vehicleLoc = request.vehicleLoc,
            snappedShapeIndex = request.snappedShapeIndex,
            speedMps = request.speedMps,
            bearingDeg = request.bearingDeg,
            animDurationMs = request.animDurationMs,
            useEaseOut = request.useEaseOut,
            simulationSpeedMultiplier = request.simulationSpeedMultiplier,
            gpsAgeMs = request.gpsAgeMs,
            gpsAccuracyMeters = request.gpsAccuracyMeters,
            alreadyInterpolatedMeters = request.alreadyInterpolatedMeters,
            distanceToManeuverMeters = request.remainingMeters
        )

        val basePadding = NavigationViewportFraming.computeSafeCameraPadding(
            viewport = request.viewport,
            anchorLowerThird = false,
            anchorLowerQuarter = true
        )

        var chosenZoom = request.baseZoom
        var guarded = VehicleVisibilityGuard.evaluateAndCorrect(
            renderedVehicleLoc = request.vehicleLoc,
            desiredCameraTarget = desiredTarget,
            desiredZoom = chosenZoom,
            desiredTilt = request.tiltDeg,
            bearingDeg = request.bearingDeg,
            desiredPadding = basePadding,
            viewport = request.viewport,
            bounds = request.markerBounds,
            isFollowing = request.isFollowing,
            anchorLowerThird = false,
            anchorLowerQuarter = true,
            state = guardState,
            trajectorySamples = trajectory,
            nowMs = request.nowMs,
            isCar = request.isCar,
            recordDiagnostics = false
        )

        // If look-ahead was pulled back to protect the marker and pushed the junction above the top
        // edge, widen zoom moderately (never sacrificing marker safety!) to keep junction + outgoing road in view.
        if (request.isFollowing && request.viewport.isValid && junctionPivot != null) {
            val topMargin = request.viewport.usableTop + 12f * request.viewport.density
            var jPt = NavigationViewportFraming.projectLatLonToScreen(
                junctionPivot, guarded.target.lat, guarded.target.lon,
                guarded.zoom, guarded.tilt, request.bearingDeg, guarded.padding, request.viewport
            )
            var attempts = 0
            while (jPt.y < topMargin && chosenZoom > NavigationViewportFraming.MIN_ADAPTIVE_FOCUS_ZOOM + 0.05 && attempts < 8) {
                attempts++
                chosenZoom = (chosenZoom - VehicleVisibilityGuard.ZOOM_STEP)
                    .coerceAtLeast(NavigationViewportFraming.MIN_ADAPTIVE_FOCUS_ZOOM)
                val nextGuarded = VehicleVisibilityGuard.evaluateAndCorrect(
                    renderedVehicleLoc = request.vehicleLoc,
                    desiredCameraTarget = desiredTarget,
                    desiredZoom = chosenZoom,
                    desiredTilt = request.tiltDeg,
                    bearingDeg = request.bearingDeg,
                    desiredPadding = basePadding,
                    viewport = request.viewport,
                    bounds = request.markerBounds,
                    isFollowing = true,
                    anchorLowerThird = false,
                    anchorLowerQuarter = true,
                    state = guardState,
                    trajectorySamples = trajectory,
                    nowMs = request.nowMs,
                    isCar = request.isCar,
                    recordDiagnostics = false
                )
                if (nextGuarded.clearance.isInsideSafeRect) {
                    guarded = nextGuarded
                    jPt = NavigationViewportFraming.projectLatLonToScreen(
                        junctionPivot, guarded.target.lat, guarded.target.lon,
                        guarded.zoom, guarded.tilt, request.bearingDeg, guarded.padding, request.viewport
                    )
                } else {
                    break
                }
            }
        }

        // Final diagnostic recording once per decision
        if (recordDiagnostics && request.viewport.isValid) {
            val finalGuarded = VehicleVisibilityGuard.evaluateAndCorrect(
                renderedVehicleLoc = request.vehicleLoc,
                desiredCameraTarget = guarded.target,
                desiredZoom = guarded.zoom,
                desiredTilt = guarded.tilt,
                bearingDeg = request.bearingDeg,
                desiredPadding = guarded.padding,
                viewport = request.viewport,
                bounds = request.markerBounds,
                isFollowing = request.isFollowing,
                anchorLowerThird = false,
                anchorLowerQuarter = true,
                state = guardState,
                trajectorySamples = trajectory,
                nowMs = request.nowMs,
                isCar = request.isCar,
                recordDiagnostics = true
            )
            guarded = finalGuarded
        }

        val jVisible = if (junctionPivot != null && request.viewport.isValid) {
            val jPt = NavigationViewportFraming.projectLatLonToScreen(
                junctionPivot, guarded.target.lat, guarded.target.lon,
                guarded.zoom, guarded.tilt, request.bearingDeg, guarded.padding, request.viewport
            )
            jPt.y >= request.viewport.usableTop && jPt.y <= request.viewport.usableBottom
        } else true

        return PredictiveTurnFocusResult(
            guardedCamera = guarded,
            predictedTrajectory = trajectory,
            junctionPivot = junctionPivot,
            outgoingRoadPoint = outgoingPoint,
            junctionVisible = jVisible
        )
    }

    /**
     * V3: Safe stationary skip check. Returns true ONLY when stationary AND viewport is unchanged
     * AND current marker is strictly inside the safe rectangle AND framing is still valid.
     */
    fun shouldSkipStationaryUpdate(
        speedMps: Float,
        previousViewport: MapViewportMetrics?,
        currentViewport: MapViewportMetrics,
        markerCurrentlySafe: Boolean,
        routeUnchanged: Boolean,
        maneuverUnchanged: Boolean,
        zoomDelta: Double,
        tiltDelta: Double,
        bearingDelta: Double,
        targetShiftMeters: Double
    ): Boolean {
        if (speedMps >= STATIONARY_SPEED_MPS) return false
        if (!markerCurrentlySafe) return false
        if (previousViewport == null || previousViewport != currentViewport) return false
        return routeUnchanged &&
            maneuverUnchanged &&
            abs(zoomDelta) < 0.05 &&
            abs(tiltDelta) < 0.5 &&
            bearingDelta < 4.0 &&
            targetShiftMeters < 2.5
    }
}

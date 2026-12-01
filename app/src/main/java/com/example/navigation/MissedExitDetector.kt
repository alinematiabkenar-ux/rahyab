package com.example.navigation

/**
 * A6: Faster off-route & missed-exit detector used by [NavigationSessionController].
 *
 * Preserves the baseline fallback (`> 48 m` DRIVE / `> 30 m` WALK/BIKE for 3 consecutive fixes)
 * and the `12_000 ms` reroute cooldown, while detecting missed highway exits / wrong branches
 * earlier in DRIVE mode via three deterministic rules:
 *  (a) After passing a maneuver's begin point by > 60 m, GPS bearing differs from route bearing
 *      by > 35° for 2 consecutive fixes at speed >= 5 m/s.
 *  (b) Lateral distance > 25 m and strictly increasing for 3 consecutive fixes on a highway segment.
 *  (c) Snapped position moves past the active/next maneuver's begin point while lateral distance > 20 m.
 */
internal class MissedExitDetector {

    data class Evaluation(
        val isOffRouteNow: Boolean,
        val shouldReroute: Boolean,
        val triggerReason: String? = null
    )

    private var baselineOffRouteCount = 0
    private var headingDivergenceCount = 0
    private var highwayDriftCount = 0
    private var lastHighwayLateralDist = -1.0
    private var lastRerouteRequestMs = 0L

    fun reset() {
        baselineOffRouteCount = 0
        headingDivergenceCount = 0
        highwayDriftCount = 0
        lastHighwayLateralDist = -1.0
        lastRerouteRequestMs = 0L
    }

    fun resetTrackersOnly() {
        baselineOffRouteCount = 0
        headingDivergenceCount = 0
        highwayDriftCount = 0
        lastHighwayLateralDist = -1.0
    }

    fun evaluate(
        route: OfflineRoute,
        previousState: ActiveNavigationState,
        fix: GpsFix,
        snap: NavigationSessionController.SnapProjection,
        upcomingManeuverIdx: Int,
        vehicleProgressMeters: Double,
        mode: TravelMode,
        nowMs: Long
    ): Evaluation {
        val isDrive = mode == TravelMode.DRIVE
        val offRouteThresholdMeters = if (mode == TravelMode.DRIVE) 48.0 else 30.0
        val minRerouteSpeedMps = when (mode) {
            TravelMode.WALK -> 0.5f
            TravelMode.BIKE -> 1.0f
            TravelMode.DRIVE -> NavigationSessionController.MIN_REROUTE_SPEED_MPS
        }
        val movingEnough = fix.speedMps >= minRerouteSpeedMps

        // Baseline fallback rule: > 48 m (DRIVE) or > 30 m (WALK/BIKE) for 3 consecutive fixes
        val baselineOffNow = snap.distanceMeters > offRouteThresholdMeters && movingEnough
        if (baselineOffNow) {
            baselineOffRouteCount++
        } else {
            baselineOffRouteCount = 0
        }

        var earlyReason: String? = null
        if (isDrive && movingEnough && route.shape.size >= 2 && route.maneuvers.isNotEmpty()) {
            // Rule (a): Passed a maneuver begin point by > 60 m, bearing differs > 35° for 2 fixes at >= 5 m/s
            val prevManeuver = route.maneuvers.getOrNull(upcomingManeuverIdx - 1)
            val passedPrevByOver60m = if (prevManeuver != null && prevManeuver.type != ManeuverType.DEPART) {
                val prevProg = NavigationGeometryHelper.vertexProgressMeters(route.shape, prevManeuver.beginShapeIndex)
                (vehicleProgressMeters - prevProg) > RULE_A_PAST_MANEUVER_METERS
            } else {
                false
            }
            val hasKnownBearing = fix.bearing.isFinite() && (fix.hasBearing || fix.provider == "simulation")
            val bearingDiff = if (hasKnownBearing) {
                ValhallaResponseParser.angleDiffDegrees(fix.bearing.toDouble(), snap.roadBearing.toDouble())
            } else {
                0.0
            }
            if (passedPrevByOver60m &&
                fix.speedMps >= RULE_A_MIN_SPEED_MPS &&
                hasKnownBearing &&
                bearingDiff > RULE_A_MAX_BEARING_DIFF_DEG
            ) {
                headingDivergenceCount++
            } else {
                headingDivergenceCount = 0
            }
            if (headingDivergenceCount >= RULE_A_CONSECUTIVE_FIXES) {
                earlyReason = "missed_exit_heading_divergence"
            }

            // Rule (b): Lateral distance > 25 m and strictly increasing for 3 consecutive fixes on highway
            val upcoming = route.maneuvers[upcomingManeuverIdx]
            val isHighwaySegment = upcoming.isHighwayRoad ||
                upcoming.isHighwayExitOrSplit ||
                prevManeuver?.isHighwayRoad == true ||
                prevManeuver?.isHighwayExitOrSplit == true ||
                fix.speedMps >= HIGHWAY_SPEED_MPS
            if (isHighwaySegment && snap.distanceMeters > RULE_B_MIN_LATERAL_METERS) {
                if (highwayDriftCount == 0 || snap.distanceMeters > lastHighwayLateralDist + 0.25) {
                    highwayDriftCount++
                } else {
                    // Still > 25m, restart increasing streak from this fix
                    highwayDriftCount = 1
                }
                lastHighwayLateralDist = snap.distanceMeters
            } else {
                highwayDriftCount = 0
                lastHighwayLateralDist = -1.0
            }
            if (earlyReason == null && highwayDriftCount >= RULE_B_CONSECUTIVE_FIXES) {
                earlyReason = "missed_exit_highway_lateral_drift"
            }

            // Rule (c): Snapped position moved past the next/active maneuver's begin point while lateral > 20 m
            if (earlyReason == null && snap.distanceMeters > RULE_C_MIN_LATERAL_METERS) {
                val prevTrackedIdx = previousState.currentManeuverIndex
                val prevTracked = if (previousState.route?.id == route.id) {
                    route.maneuvers.getOrNull(prevTrackedIdx)
                } else {
                    null
                }
                val passedTrackedTarget = prevTracked != null &&
                    prevTracked.type != ManeuverType.DEPART &&
                    (upcomingManeuverIdx > prevTrackedIdx ||
                        snap.segmentIndex > prevTracked.beginShapeIndex ||
                        vehicleProgressMeters > NavigationGeometryHelper.vertexProgressMeters(
                            route.shape, prevTracked.beginShapeIndex
                        ) + 5.0)
                val passedUpcoming = upcoming.type != ManeuverType.DEPART &&
                    (snap.segmentIndex > upcoming.beginShapeIndex ||
                        vehicleProgressMeters > NavigationGeometryHelper.vertexProgressMeters(
                            route.shape, upcoming.beginShapeIndex
                        ) + 5.0)
                if (passedTrackedTarget || passedUpcoming) {
                    earlyReason = "missed_exit_passed_maneuver_lateral"
                }
            }
        } else {
            headingDivergenceCount = 0
            highwayDriftCount = 0
            lastHighwayLateralDist = -1.0
        }

        val triggeredReason = earlyReason ?: if (baselineOffRouteCount >= BASELINE_CONSECUTIVE_FIXES) {
            "baseline_off_route"
        } else {
            null
        }
        val cooldownReady = (nowMs - lastRerouteRequestMs) > REROUTE_COOLDOWN_MS
        val shouldReroute = movingEnough && triggeredReason != null && cooldownReady
        if (shouldReroute) {
            lastRerouteRequestMs = nowMs
            resetTrackersOnly()
        }
        return Evaluation(
            isOffRouteNow = baselineOffNow || earlyReason != null,
            shouldReroute = shouldReroute,
            triggerReason = if (shouldReroute) triggeredReason else null
        )
    }

    companion object {
        const val REROUTE_COOLDOWN_MS = 12_000L
        const val BASELINE_CONSECUTIVE_FIXES = 3
        const val RULE_A_PAST_MANEUVER_METERS = 60.0
        const val RULE_A_MAX_BEARING_DIFF_DEG = 35.0
        const val RULE_A_MIN_SPEED_MPS = 5.0f
        const val RULE_A_CONSECUTIVE_FIXES = 2
        const val RULE_B_MIN_LATERAL_METERS = 25.0
        const val RULE_B_CONSECUTIVE_FIXES = 3
        const val RULE_C_MIN_LATERAL_METERS = 20.0
        private const val HIGHWAY_SPEED_MPS = 20.0f
    }
}

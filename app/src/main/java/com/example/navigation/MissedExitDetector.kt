package com.example.navigation

import kotlin.math.max

/**
 * A6 + G6: Accuracy-aware off-route & missed-exit detector used by [NavigationSessionController].
 *
 * - Never triggers off-route/reroute on poor fixes with `accuracyMeters > 50 m`.
 * - Scales thresholds by GPS accuracy:
 *   - Baseline off-route (DRIVE): `clamp(25 + 1.5 * accuracy, 35, 80) m` for 3 consecutive fixes.
 *   - Rule (a): Passed a maneuver begin point by > 60 m, GPS bearing differs > 35° for 2 fixes at >= 5 m/s.
 *   - Rule (b): Lateral distance `> max(25, 1.5 * accuracy)` and strictly increasing for 3 consecutive fixes on a highway segment.
 *   - Rule (c): Snapped position moves past the active/next maneuver's begin point while lateral distance `> max(20, 1.2 * accuracy)`.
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
        val rawAccuracy = fix.accuracyMeters
        if (rawAccuracy.isFinite() && rawAccuracy > MAX_USABLE_ACCURACY_METERS) {
            return Evaluation(
                isOffRouteNow = previousState.isOffRoute,
                shouldReroute = false,
                triggerReason = null
            )
        }
        val accuracy = if (rawAccuracy.isFinite() && rawAccuracy > 0f) {
            rawAccuracy.toDouble()
        } else {
            DEFAULT_ACCURACY_METERS
        }

        val isDrive = mode == TravelMode.DRIVE
        val offRouteThresholdMeters = if (isDrive) {
            baselineDriveThresholdMeters(accuracy)
        } else {
            (20.0 + 1.2 * accuracy).coerceIn(30.0, 60.0)
        }
        val ruleBLateralThreshold = ruleBLateralThresholdMeters(accuracy)
        val ruleCLateralThreshold = ruleCLateralThresholdMeters(accuracy)

        val minRerouteSpeedMps = when (mode) {
            TravelMode.WALK -> 0.5f
            TravelMode.BIKE -> 1.0f
            TravelMode.DRIVE -> NavigationSessionController.MIN_REROUTE_SPEED_MPS
        }
        val movingEnough = fix.speedMps >= minRerouteSpeedMps

        val baselineOffNow = snap.distanceMeters > offRouteThresholdMeters && movingEnough
        if (baselineOffNow) {
            baselineOffRouteCount++
        } else {
            baselineOffRouteCount = 0
        }

        val geoIndex = route.geoIndex
        var earlyReason: String? = null
        if (isDrive && movingEnough && route.shape.size >= 2 && route.maneuvers.isNotEmpty()) {
            // Rule (a): Passed a maneuver begin point by > 60 m, bearing differs > 35° for 2 fixes at >= 5 m/s
            val prevManeuver = route.maneuvers.getOrNull(upcomingManeuverIdx - 1)
            val passedPrevByOver60m = if (prevManeuver != null && prevManeuver.type != ManeuverType.DEPART) {
                val prevProg = geoIndex.vertexProgressMeters(prevManeuver.beginShapeIndex)
                (vehicleProgressMeters - prevProg) > RULE_A_PAST_MANEUVER_METERS
            } else {
                false
            }
            val hasKnownBearing = fix.bearing.isFinite() && (fix.hasBearing || fix.provider == "simulation")
            val bearingDiff = if (hasKnownBearing) {
                GeoMath.angleDiffDegrees(fix.bearing.toDouble(), snap.roadBearing.toDouble())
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

            // Rule (b): Lateral distance > max(25, 1.5 * accuracy) and strictly increasing for 3 consecutive fixes on highway
            val upcoming = route.maneuvers[upcomingManeuverIdx]
            val isHighwaySegment = upcoming.isHighwayRoad ||
                upcoming.isHighwayExitOrSplit ||
                prevManeuver?.isHighwayRoad == true ||
                prevManeuver?.isHighwayExitOrSplit == true ||
                fix.speedMps >= HIGHWAY_SPEED_MPS
            if (isHighwaySegment && snap.distanceMeters > ruleBLateralThreshold) {
                if (highwayDriftCount == 0 || snap.distanceMeters > lastHighwayLateralDist + 0.25) {
                    highwayDriftCount++
                } else {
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

            // Rule (c): Snapped position moved past the next/active maneuver's begin point while lateral > max(20, 1.2 * accuracy)
            if (earlyReason == null && snap.distanceMeters > ruleCLateralThreshold) {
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
                        vehicleProgressMeters > geoIndex.vertexProgressMeters(prevTracked.beginShapeIndex) + 5.0)
                val passedUpcoming = upcoming.type != ManeuverType.DEPART &&
                    (snap.segmentIndex > upcoming.beginShapeIndex ||
                        vehicleProgressMeters > geoIndex.vertexProgressMeters(upcoming.beginShapeIndex) + 5.0)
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
        const val MAX_USABLE_ACCURACY_METERS = 50.0f
        const val DEFAULT_ACCURACY_METERS = 10.0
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

        fun baselineDriveThresholdMeters(accuracyMeters: Double): Double =
            (25.0 + 1.5 * accuracyMeters).coerceIn(35.0, 80.0)

        fun ruleBLateralThresholdMeters(accuracyMeters: Double): Double =
            max(RULE_B_MIN_LATERAL_METERS, 1.5 * accuracyMeters)

        fun ruleCLateralThresholdMeters(accuracyMeters: Double): Double =
            max(RULE_C_MIN_LATERAL_METERS, 1.2 * accuracyMeters)
    }
}

package com.example.navigation

import com.example.data.search.RoadHazardPoint
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.i18n.BilingualFormatter
import com.example.i18n.DistanceUnit

data class UnprotectedLeftTurnInfo(
    val maneuverIndex: Int,
    val location: LatLon,
    val streetName: String
)

data class RouteScoringEvaluation(
    val route: OfflineRoute,
    val metrics: RoutePreferenceMetrics,
    val unprotectedLefts: List<UnprotectedLeftTurnInfo>
)

/**
 * R3/R4/R5: Pure Kotlin scorer for route preference trade-offs:
 * - Prefer main roads (`0.6 * minorRoadSeconds` outside first/last 400 m)
 * - Avoid unpaved roads (`300 s / km` unpaved)
 * - Avoid unprotected left turns (`Some = 45 s`, `Strongly = 150 s` each)
 * - Hard auto-selection guardrail: never auto-pick a route `> 25%` OR `> 8 min` slower than fastest.
 */
object RoutePreferenceScorer {

    const val ENDPOINT_EXCLUSION_METERS = 400.0
    const val SIGNAL_OR_STOP_RADIUS_METERS = 15.0
    const val PREFER_MAIN_MINOR_SECONDS_WEIGHT = 0.6
    const val UNPAVED_PENALTY_SECONDS_PER_KM = 300.0
    const val LEFT_PENALTY_SOME_SECONDS = 45.0
    const val LEFT_PENALTY_STRONGLY_SECONDS = 150.0
    const val MAX_AUTO_PICK_SLOWDOWN_RATIO = 1.25
    const val MAX_AUTO_PICK_EXTRA_SECONDS = 480.0
    const val STRONGLY_RETRY_EXCLUDE_RADIUS_METERS = 10
    const val STRONGLY_RETRY_TIME_BUDGET_MS = 1_500L

    private val MINOR_ROAD_CLASSES = setOf("residential", "service_other", "service", "unclassified", "living_street")
    private val MAJOR_OR_TERTIARY_CLASSES = setOf(
        "motorway", "trunk", "primary", "secondary", "tertiary",
        "motorway_link", "trunk_link", "primary_link", "secondary_link", "tertiary_link"
    )
    private val UNPAVED_SURFACES = setOf(
        "unpaved", "gravel", "fine_gravel", "compacted", "dirt", "earth", "ground",
        "mud", "sand", "grass", "woodchips", "pebblestone", "impassable"
    )
    private val LEFT_OR_UTURN_TYPES = setOf(
        ManeuverType.LEFT, ManeuverType.SHARP_LEFT, ManeuverType.U_TURN_LEFT, ManeuverType.U_TURN_RIGHT
    )

    fun evaluateRoute(
        route: OfflineRoute,
        options: RouteOptions,
        dbHazards: List<RoadHazardPoint> = emptyList(),
        fastestDurationSeconds: Double = route.durationSeconds
    ): RouteScoringEvaluation {
        val geo = route.geoIndex
        val totalDist = geo.totalDistanceMeters.coerceAtLeast(route.distanceMeters).coerceAtLeast(1.0)
        val interiorStart = ENDPOINT_EXCLUSION_METERS.coerceAtMost(totalDist * 0.5)
        val interiorEnd = (totalDist - ENDPOINT_EXCLUSION_METERS).coerceAtLeast(interiorStart)

        var interiorTotalMeters = 0.0
        var minorMeters = 0.0
        var minorSeconds = 0.0
        var unpavedMeters = 0.0

        val avgSpeedMps = (totalDist / route.durationSeconds.coerceAtLeast(1.0)).coerceIn(3.0, 35.0)
        val shape = route.shape
        val cumDist = geo.cumulativeDistanceMeters

        for (i in 0 until (shape.size - 1).coerceAtLeast(0)) {
            val segStart = cumDist[i]
            val segEnd = cumDist[i + 1]
            val segLen = (segEnd - segStart).coerceAtLeast(0.0)
            if (segLen <= 0.0) continue

            val roadClass = route.roadClassByShapeIndex[i]?.trim()?.lowercase().orEmpty()
            val surface = route.surfaceByShapeIndex[i]?.trim()?.lowercase().orEmpty()
            val isUnpaved = route.unpavedByShapeIndex[i] == true ||
                surface in UNPAVED_SURFACES ||
                route.edgeUseByShapeIndex[i]?.equals("track", ignoreCase = true) == true
            if (isUnpaved) unpavedMeters += segLen

            val clipStart = maxOf(segStart, interiorStart)
            val clipEnd = minOf(segEnd, interiorEnd)
            val interiorOverlap = (clipEnd - clipStart).coerceAtLeast(0.0)
            if (interiorOverlap > 0.0) {
                interiorTotalMeters += interiorOverlap
                if (roadClass in MINOR_ROAD_CLASSES) {
                    minorMeters += interiorOverlap
                    val speedMph = route.speedLimitsByShapeIndex[i]
                    val segSpeedMps = if (speedMph != null && speedMph > 5) speedMph * 0.44704 else avgSpeedMps.coerceAtMost(11.2)
                    minorSeconds += interiorOverlap / segSpeedMps.coerceAtLeast(3.0)
                }
            }
        }

        val minorShare = if (interiorTotalMeters > 1.0) (minorMeters / interiorTotalMeters).coerceIn(0.0, 1.0) else 0.0
        val refPoints = RouteReferencePoints.build(route, dbHazards)
        val unprotectedLefts = findUnprotectedLeftTurns(route, refPoints)

        val leftPenaltyPerTurn = when (options.avoidUnprotectedLeftTurns) {
            LeftTurnAvoidance.OFF -> 0.0
            LeftTurnAvoidance.SOME -> LEFT_PENALTY_SOME_SECONDS
            LeftTurnAvoidance.STRONGLY -> LEFT_PENALTY_STRONGLY_SECONDS
        }
        val mainPenalty = if (options.preferMainRoads) PREFER_MAIN_MINOR_SECONDS_WEIGHT * minorSeconds else 0.0
        val unpavedPenalty = if (options.avoidUnpavedRoads) UNPAVED_PENALTY_SECONDS_PER_KM * (unpavedMeters / 1000.0) else 0.0
        val leftPenalty = leftPenaltyPerTurn * unprotectedLefts.size
        val score = route.durationSeconds + mainPenalty + unpavedPenalty + leftPenalty

        val withinLimits = isWithinAutoPickLimits(route.durationSeconds, fastestDurationSeconds)
        val metrics = RoutePreferenceMetrics(
            minorRoadShare = minorShare,
            minorRoadSeconds = minorSeconds,
            unpavedMeters = unpavedMeters,
            unprotectedLeftCount = unprotectedLefts.size,
            unprotectedLeftLocations = unprotectedLefts.map { it.location },
            effectiveScoreSeconds = score,
            wasCappedByTimeLimit = !withinLimits
        )
        return RouteScoringEvaluation(route.copy(preferenceMetrics = metrics), metrics, unprotectedLefts)
    }

    fun isWithinAutoPickLimits(routeDurationSeconds: Double, fastestDurationSeconds: Double): Boolean {
        val base = fastestDurationSeconds.coerceAtLeast(1.0)
        val extraSeconds = routeDurationSeconds - base
        return routeDurationSeconds <= base * MAX_AUTO_PICK_SLOWDOWN_RATIO + 1e-6 &&
            extraSeconds <= MAX_AUTO_PICK_EXTRA_SECONDS + 1e-6
    }

    fun findUnprotectedLeftTurns(route: OfflineRoute, refPoints: RouteReferencePoints): List<UnprotectedLeftTurnInfo> {
        if (route.shape.size < 2) return emptyList()
        val geo = route.geoIndex
        val out = mutableListOf<UnprotectedLeftTurnInfo>()
        for (maneuver in route.maneuvers) {
            if (maneuver.type !in LEFT_OR_UTURN_TYPES) continue
            val pivotIdx = maneuver.beginShapeIndex.coerceIn(0, route.shape.lastIndex)
            val pivotLoc = route.shape[pivotIdx]
            val pivotProg = geo.vertexProgressMeters(pivotIdx)

            if (refPoints.hasSignalAtManeuver(pivotProg, pivotLoc, SIGNAL_OR_STOP_RADIUS_METERS)) continue
            val stopAt = refPoints.findStopSignAtManeuver(pivotProg, pivotLoc, SIGNAL_OR_STOP_RADIUS_METERS)
            if (stopAt?.isAllWay == true) continue

            val approachIdx = (pivotIdx - 1).coerceAtLeast(0)
            val enteredIdx = pivotIdx.coerceAtMost((route.shape.lastIndex - 1).coerceAtLeast(0))
            val approachClass = route.roadClassByShapeIndex[approachIdx]?.trim()?.lowercase().orEmpty()
            val enteredClass = route.roadClassByShapeIndex[enteredIdx]?.trim()?.lowercase().orEmpty()
            val approachLanes = route.edgeLaneCountsByShapeIndex[approachIdx] ?: maneuver.laneCount
            val enteredLanes = route.edgeLaneCountsByShapeIndex[enteredIdx] ?: 0

            val involvesMajorOrMultiLane = approachClass in MAJOR_OR_TERTIARY_CLASSES ||
                enteredClass in MAJOR_OR_TERTIARY_CLASSES ||
                approachLanes >= 2 ||
                enteredLanes >= 2
            if (!involvesMajorOrMultiLane) continue

            out.add(
                UnprotectedLeftTurnInfo(
                    maneuverIndex = maneuver.index,
                    location = pivotLoc,
                    streetName = maneuver.streetNames.firstOrNull().orEmpty()
                )
            )
        }
        return out
    }

    /**
     * Scores all candidate routes and places the best eligible route (respecting the 25% / 8 min
     * slowdown guardrail) at index 0 while keeping all others as selectable alternatives.
     */
    fun rankCandidates(
        candidates: List<OfflineRoute>,
        options: RouteOptions,
        dbHazards: List<RoadHazardPoint> = emptyList()
    ): List<RouteScoringEvaluation> {
        if (candidates.isEmpty()) return emptyList()
        val fastestDuration = candidates.minOf { it.durationSeconds }
        val evaluated = candidates.map { evaluateRoute(it, options, dbHazards, fastestDuration) }
        val eligible = evaluated.filter { !it.metrics.wasCappedByTimeLimit }
        val winner = eligible.minByOrNull { it.metrics.effectiveScoreSeconds } ?: evaluated.minBy { it.route.durationSeconds }
        val rest = evaluated
            .filter { it.route.id != winner.route.id }
            .sortedWith(compareBy<RouteScoringEvaluation> { it.metrics.wasCappedByTimeLimit }.thenBy { it.metrics.effectiveScoreSeconds })
        return listOf(winner) + rest
    }

    /** R4: Builds the single retry `RouteOptions` excluding the first unprotected left intersection with 10 m radius. */
    fun buildStronglyRetryOptions(
        bestEvaluation: RouteScoringEvaluation,
        options: RouteOptions
    ): RouteOptions? {
        if (options.travelMode != TravelMode.DRIVE || options.avoidUnprotectedLeftTurns != LeftTurnAvoidance.STRONGLY) {
            return null
        }
        val firstLeft = bestEvaluation.unprotectedLefts.firstOrNull() ?: return null
        return options.copy(
            avoidLocations = (options.avoidLocations + firstLeft.location).distinctBy {
                "${(it.lat * 100_000).toLong()}_${(it.lon * 100_000).toLong()}"
            },
            excludeLocationRadiusMeters = STRONGLY_RETRY_EXCLUDE_RADIUS_METERS
        )
    }

    /** R4: Accepts retry candidate only if within R3 slowdown limits and strictly better than [currentBest]. */
    fun shouldAcceptRetryCandidate(
        currentBest: RouteScoringEvaluation,
        retryEvaluation: RouteScoringEvaluation,
        fastestDurationSeconds: Double
    ): Boolean {
        if (!isWithinAutoPickLimits(retryEvaluation.route.durationSeconds, fastestDurationSeconds)) return false
        return retryEvaluation.metrics.effectiveScoreSeconds + 1e-3 < currentBest.metrics.effectiveScoreSeconds
    }

    /** R5: Formats compact badges shown on route preview cards. */
    fun formatPreviewBadges(
        route: OfflineRoute,
        unit: DistanceUnit,
        language: AppLanguage,
        strings: AppStrings
    ): List<String> {
        val m = route.preferenceMetrics ?: return emptyList()
        val badges = mutableListOf<String>()
        if (m.unprotectedLeftCount > 0) {
            val countText = BilingualFormatter.formatNumber(m.unprotectedLeftCount, language)
            badges.add(strings.routeBadgeUnprotectedLeftsFormat.format(countText))
        }
        if (m.unpavedMeters >= 50.0) {
            val distText = BilingualFormatter.formatDistance(m.unpavedMeters, unit, language)
            badges.add(strings.routeBadgeUnpavedFormat.format(distText))
        }
        if (route.roadClassByShapeIndex.isNotEmpty() && route.distanceMeters >= 1_000.0 && m.minorRoadShare <= 0.25) {
            badges.add(strings.routeBadgeMostlyMainRoads)
        }
        return badges
    }

    fun formatAuditScoreLine(index: Int, route: OfflineRoute): String {
        val m = route.preferenceMetrics
        return if (m == null) {
            "candidate#$index id=${route.id} dur=${route.durationSeconds.toInt()}s dist=${route.distanceMeters.toInt()}m (not scored)"
        } else {
            val minorPct = (m.minorRoadShare * 100.0).toInt()
            "candidate#$index id=${route.id} dur=${route.durationSeconds.toInt()}s score=${m.effectiveScoreSeconds.toInt()}s " +
                "minorShare=${minorPct}% minorSec=${m.minorRoadSeconds.toInt()}s unpaved=${m.unpavedMeters.toInt()}m " +
                "unprotectedLefts=${m.unprotectedLeftCount} withinLimit=${!m.wasCappedByTimeLimit}"
        }
    }
}

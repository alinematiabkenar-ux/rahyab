package com.example.navigation

import com.example.data.packs.OsmLaneWayRecord
import com.example.data.search.OfflinePlaceSearchEngine
import kotlin.math.abs

/**
 * A3 precision rules extracted to keep [LaneGuidanceValidator] compact and modular (< 400 lines):
 *  - Exit-only lane detection (lane added on exit side within 700 m before an EXIT/RAMP maneuver)
 *  - Through-only exit target check (`exit_target_is_through`)
 *  - Unmarked outer lane fallback (`unmarked_outer_lane`) for RIGHT/LEFT turns without explicit arrows
 *  - OSM `lanes` count & `turn:lanes` arrow cross-check against Valhalla
 */
object LaneGuidancePrecisionHelper {

    const val EXIT_ONLY_LOOKBACK_METERS = 700.0
    private const val NEAR_EXIT_ZONE_METERS = 120.0

    data class OsmCrossCheckResult(
        val reasons: List<String>,
        val downgradeCount: Int
    )

    fun isExitOrRamp(type: ManeuverType): Boolean = type in setOf(
        ManeuverType.EXIT_RIGHT,
        ManeuverType.EXIT_LEFT,
        ManeuverType.RAMP_RIGHT,
        ManeuverType.RAMP_LEFT
    )

    /**
     * Returns true if the approach to an EXIT/RAMP maneuver increases by at least 1 lane within
     * 700 m before [maneuver.beginShapeIndex], using Valhalla edge lane counts and/or OSM `lanes`.
     */
    fun detectAddedExitLaneWithin700m(
        route: OfflineRoute,
        maneuver: RouteManeuver,
        osmWaysById: Map<Long, OsmLaneWayRecord> = emptyMap()
    ): Boolean {
        if (!isExitOrRamp(maneuver.type)) return false
        val shape = route.shape
        val pivot = maneuver.beginShapeIndex.coerceIn(0, (shape.size - 1).coerceAtLeast(0))
        if (shape.size < 2 || pivot <= 0) return false

        val approachBearing = OsmLaneTagParser.computeApproachBearingDegrees(route, maneuver)
        var nearCount: Int? = maneuver.lanes.size.takeIf { it >= 2 }
        var earlierMinCount: Int? = null
        var acc = 0.0
        var i = pivot

        while (i > 0 && acc <= EXIT_ONLY_LOOKBACK_METERS) {
            val edgeIdx = i - 1
            val edgeCount = resolveEdgeLaneCount(route, edgeIdx, osmWaysById, approachBearing)
            if (edgeCount != null && edgeCount > 0) {
                if (acc <= NEAR_EXIT_ZONE_METERS) {
                    nearCount = maxOf(nearCount ?: edgeCount, edgeCount)
                } else {
                    earlierMinCount = minOf(earlierMinCount ?: edgeCount, edgeCount)
                }
            }
            acc += OfflinePlaceSearchEngine.haversineMeters(
                shape[i].lat, shape[i].lon,
                shape[i - 1].lat, shape[i - 1].lon
            )
            i--
        }

        val near = nearCount ?: return false
        val earlier = earlierMinCount ?: return false
        return near >= earlier + 1
    }

    /**
     * Checks whether an EXIT/RAMP maneuver's target lane(s) are strictly through-only
     * (no exit/ramp/turn arrow in directions or activeDirections).
     */
    fun isExitTargetThroughOnly(
        maneuverType: ManeuverType,
        lanes: List<LaneInfo>,
        targetIndices: List<Int>
    ): Boolean {
        if (!isExitOrRamp(maneuverType) || targetIndices.isEmpty()) return false
        val exitArrows = when (maneuverType) {
            ManeuverType.EXIT_RIGHT, ManeuverType.RAMP_RIGHT ->
                setOf(LaneDirection.RIGHT, LaneDirection.SLIGHT_RIGHT, LaneDirection.SHARP_RIGHT, LaneDirection.MERGE_RIGHT)
            ManeuverType.EXIT_LEFT, ManeuverType.RAMP_LEFT ->
                setOf(LaneDirection.LEFT, LaneDirection.SLIGHT_LEFT, LaneDirection.SHARP_LEFT, LaneDirection.MERGE_LEFT)
            else -> emptySet()
        }
        return targetIndices.all { idx ->
            val lane = lanes[idx]
            val allDirs = lane.directions + lane.activeDirections
            allDirs.isNotEmpty() &&
                allDirs.none { it in exitArrows } &&
                allDirs.all { it == LaneDirection.THROUGH }
        }
    }

    /**
     * Returns the outer lane index for a RIGHT/SHARP_RIGHT or LEFT/SHARP_LEFT maneuver ONLY when:
     * - Valhalla supplied no explicit targets,
     * - No lane anywhere in [lanes] has an explicit arrow matching the turn direction, AND
     * - The outer lane on the turn side is unmarked (`isUnmarkedSlot` or empty `directions`) and not restricted.
     */
    fun tryUnmarkedOuterLaneFallback(
        maneuverType: ManeuverType,
        lanes: List<LaneInfo>
    ): Int? {
        if (lanes.size < 2) return null
        val isRight = maneuverType == ManeuverType.RIGHT || maneuverType == ManeuverType.SHARP_RIGHT
        val isLeft = maneuverType == ManeuverType.LEFT || maneuverType == ManeuverType.SHARP_LEFT
        if (!isRight && !isLeft) return null

        val explicitTurnArrows = if (isRight) {
            setOf(LaneDirection.RIGHT, LaneDirection.SHARP_RIGHT, LaneDirection.SLIGHT_RIGHT)
        } else {
            setOf(LaneDirection.LEFT, LaneDirection.SHARP_LEFT, LaneDirection.SLIGHT_LEFT)
        }
        val anyExplicitArrow = lanes.any { lane ->
            !lane.isRestrictedForCars && lane.directions.any { it in explicitTurnArrows }
        }
        if (anyExplicitArrow) return null

        val outerIdx = if (isRight) lanes.lastIndex else 0
        val outer = lanes[outerIdx]
        val isUnmarked = outer.isUnmarkedSlot || outer.directions.isEmpty()
        return if (isUnmarked && !outer.isRestrictedForCars) outerIdx else null
    }

    /**
     * Returns the outer exit-side lane index if an added exit-only lane was detected and no target
     * was already marked, or returns null when existing targets already cover the exit.
     */
    fun addedExitLaneIndex(maneuverType: ManeuverType, lanes: List<LaneInfo>): Int? {
        if (lanes.size < 2) return null
        val idx = when (maneuverType) {
            ManeuverType.EXIT_RIGHT, ManeuverType.RAMP_RIGHT -> lanes.lastIndex
            ManeuverType.EXIT_LEFT, ManeuverType.RAMP_LEFT -> 0
            else -> return null
        }
        return idx.takeIf { !lanes[it].isRestrictedForCars }
    }

    /**
     * Cross-checks Valhalla's lane list against the OSM approach way's directional lane count
     * and directional `turn:lanes` arrows on the target lanes.
     */
    fun crossCheckWithOsmWay(
        lanes: List<LaneInfo>,
        targetIndices: List<Int>,
        osmWay: OsmLaneWayRecord?,
        approachBearingDeg: Double?
    ): OsmCrossCheckResult {
        if (osmWay == null || lanes.isEmpty()) return OsmCrossCheckResult(emptyList(), 0)
        val reasons = mutableListOf<String>()
        var downgrades = 0

        val osmLaneCount = OsmLaneTagParser.resolveDirectionalLaneCount(osmWay, approachBearingDeg)
        if (osmLaneCount != null && abs(osmLaneCount - lanes.size) >= 1) {
            reasons.add("osm_lane_count_mismatch")
            downgrades++
        }

        val osmTurnLanes = OsmLaneTagParser.resolveDirectionalTurnLanes(osmWay, approachBearingDeg)
        if (osmTurnLanes != null && targetIndices.isNotEmpty()) {
            val osmSlots = OsmLaneTagParser.parseTurnLanesSlots(osmTurnLanes)
            if (osmSlots.size == lanes.size) {
                val anyDisagreement = targetIndices.any { idx ->
                    val osmDirs = osmSlots[idx]
                    val valhallaDirs = lanes[idx].directions.toSet()
                    osmDirs.isNotEmpty() && valhallaDirs.isNotEmpty() && osmDirs != valhallaDirs
                }
                if (anyDisagreement) {
                    reasons.add("osm_turn_lanes_mismatch")
                    downgrades++
                }
            }
        }
        return OsmCrossCheckResult(reasons, downgrades)
    }

    private fun resolveEdgeLaneCount(
        route: OfflineRoute,
        edgeIdx: Int,
        osmWaysById: Map<Long, OsmLaneWayRecord>,
        approachBearing: Double?
    ): Int? {
        route.edgeLaneCountsByShapeIndex[edgeIdx]?.takeIf { it > 0 }?.let { return it }
        val wayId = route.edgeWayIdsByShapeIndex[edgeIdx] ?: return null
        val way = osmWaysById[wayId] ?: return null
        return OsmLaneTagParser.resolveDirectionalLaneCount(way, approachBearing)
    }
}

package com.example.map

import com.example.navigation.AssumedLane
import com.example.navigation.LaneConfidence
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LaneTargetSide
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import kotlin.math.abs

/**
 * P1: Pure-Kotlin display-lane selector for the active lane overlay.
 *
 * Visual display ONLY — never influences snapping, route progress, off-route detection,
 * voice timing, or lane confidence. Uses the exact same lateral offsets as
 * [LaneOverlayBuilder.computeLaneOffsetsMeters].
 */
data class DisplayLanePlan(
    val displayLaneIndex: Int,
    val lateralOffsetMeters: Double
)

enum class DisplayManeuverSide {
    LEFT,
    RIGHT,
    STRAIGHT,
    NONE
}

object DisplayLanePlanner {

    fun maneuverSide(
        maneuverType: ManeuverType,
        sideHint: LaneTargetSide? = null
    ): DisplayManeuverSide {
        if (sideHint != null) {
            return when (sideHint) {
                LaneTargetSide.LEFT -> DisplayManeuverSide.LEFT
                LaneTargetSide.RIGHT -> DisplayManeuverSide.RIGHT
                LaneTargetSide.MIDDLE -> DisplayManeuverSide.STRAIGHT
            }
        }
        return when (maneuverType) {
            ManeuverType.RIGHT,
            ManeuverType.SLIGHT_RIGHT,
            ManeuverType.SHARP_RIGHT,
            ManeuverType.EXIT_RIGHT,
            ManeuverType.RAMP_RIGHT,
            ManeuverType.STAY_RIGHT,
            ManeuverType.U_TURN_RIGHT,
            ManeuverType.ARRIVE_RIGHT -> DisplayManeuverSide.RIGHT

            ManeuverType.LEFT,
            ManeuverType.SLIGHT_LEFT,
            ManeuverType.SHARP_LEFT,
            ManeuverType.EXIT_LEFT,
            ManeuverType.RAMP_LEFT,
            ManeuverType.STAY_LEFT,
            ManeuverType.U_TURN_LEFT,
            ManeuverType.ARRIVE_LEFT -> DisplayManeuverSide.LEFT

            ManeuverType.STRAIGHT -> DisplayManeuverSide.STRAIGHT

            ManeuverType.DEPART,
            ManeuverType.MERGE,
            ManeuverType.ROUNDABOUT,
            ManeuverType.FERRY,
            ManeuverType.ARRIVE -> DisplayManeuverSide.NONE
        }
    }

    /**
     * Selects the displayed lane index and lateral offset in meters for an active lane overlay.
     *
     * Rules (in priority order):
     * 1. Restricted (HOV/bus) lanes (`isRestrictedForCars == true`) are NEVER chosen.
     * 2. When confidence != LOW and target lanes exist (preferring ACTIVE, else VALID):
     *    - Single target -> that lane.
     *    - Multiple targets -> closest to [assumedLane] if known; else closest to maneuver side
     *      (rightmost for right turns, leftmost for left turns, middle-most for straight/other).
     * 3. When confidence == LOW (or no target lanes) and a left/right side hint exists:
     *    - Outermost non-restricted lane on that side.
     * 4. No target and no left/right side:
     *    - Two-way road -> lane closest to centerline + 1 (lane 0 for 1-2 lanes, lane 1 for 3+ lanes).
     *    - One-way road -> middle lane.
     */
    fun plan(
        lanes: List<LaneInfo>,
        isOneWay: Boolean,
        maneuverType: ManeuverType,
        laneConfidence: LaneConfidence = LaneConfidence.HIGH,
        assumedLane: AssumedLane = AssumedLane.UNKNOWN,
        sideHint: LaneTargetSide? = null
    ): DisplayLanePlan? {
        if (lanes.size < 2) return null
        val offsets = LaneOverlayBuilder.computeLaneOffsetsMeters(lanes.size, isOneWay)
        if (offsets.size != lanes.size) return null

        val usable = lanes.indices.filter { !lanes[it].isRestrictedForCars }
        if (usable.isEmpty()) return null

        val side = maneuverSide(maneuverType, sideHint)
        val chosenIndex = if (laneConfidence != LaneConfidence.LOW) {
            val activeTargets = usable.filter { idx ->
                val lane = lanes[idx]
                lane.highlightTier == LaneHighlightTier.ACTIVE ||
                    lane.isActive ||
                    lane.activeDirections.isNotEmpty()
            }
            val validTargets = usable.filter { idx ->
                val lane = lanes[idx]
                lane.highlightTier == LaneHighlightTier.VALID ||
                    lane.isValid ||
                    lane.isRecommended
            }
            val targets = activeTargets.ifEmpty { validTargets }
            when {
                targets.size == 1 -> targets.first()
                targets.size > 1 -> pickFromMultipleTargets(
                    targets = targets,
                    totalLanes = lanes.size,
                    assumedLane = assumedLane,
                    side = side
                )
                else -> fallbackNoTargets(usable, lanes.size, isOneWay, side)
            }
        } else {
            fallbackNoTargets(usable, lanes.size, isOneWay, side)
        }

        return DisplayLanePlan(
            displayLaneIndex = chosenIndex,
            lateralOffsetMeters = offsets[chosenIndex]
        )
    }

    private fun pickFromMultipleTargets(
        targets: List<Int>,
        totalLanes: Int,
        assumedLane: AssumedLane,
        side: DisplayManeuverSide
    ): Int {
        val assumedIdx = assumedLane.laneIndexFor(totalLanes)
        if (assumedIdx != null) {
            val minDist = targets.minOf { abs(it - assumedIdx) }
            val closest = targets.filter { abs(it - assumedIdx) == minDist }
            return if (closest.size == 1) closest.first() else pickBySide(closest, totalLanes, side)
        }
        return pickBySide(targets, totalLanes, side)
    }

    private fun pickBySide(
        candidates: List<Int>,
        totalLanes: Int,
        side: DisplayManeuverSide
    ): Int = when (side) {
        DisplayManeuverSide.RIGHT -> candidates.max()
        DisplayManeuverSide.LEFT -> candidates.min()
        DisplayManeuverSide.STRAIGHT,
        DisplayManeuverSide.NONE -> {
            val mid = (totalLanes - 1) / 2.0
            candidates.minWith(compareBy<Int> { abs(it - mid) }.thenBy { it })
        }
    }

    private fun fallbackNoTargets(
        usable: List<Int>,
        totalLanes: Int,
        isOneWay: Boolean,
        side: DisplayManeuverSide
    ): Int = when (side) {
        DisplayManeuverSide.RIGHT -> usable.last()
        DisplayManeuverSide.LEFT -> usable.first()
        DisplayManeuverSide.STRAIGHT,
        DisplayManeuverSide.NONE -> {
            if (!isOneWay) {
                // Two-way road: lane closest to centerline + 1 (lane 0 for 1-2 lanes, lane 1 for 3+)
                val preferred = if (totalLanes <= 2) 0 else 1
                usable.minWith(compareBy<Int> { abs(it - preferred) }.thenBy { it })
            } else {
                // One-way road: middle lane
                val mid = (totalLanes - 1) / 2.0
                usable.minWith(compareBy<Int> { abs(it - mid) }.thenBy { it })
            }
        }
    }

    /**
     * Resolves whether the outgoing road immediately after [pivotIdx] is one-way.
     */
    fun isOutgoingRoadOneWay(route: OfflineRoute, maneuver: RouteManeuver, pivotIdx: Int): Boolean {
        val last = (route.shape.size - 1).coerceAtLeast(0)
        val probeOrder = listOf(pivotIdx + 1, pivotIdx + 2, pivotIdx + 3, pivotIdx)
        for (idx in probeOrder) {
            if (idx in 0..last) {
                route.oneWayByShapeIndex[idx]?.let { return it }
            }
        }
        return maneuver.isHighwayExitOrSplit || maneuver.isHighwayRoad
    }

    /**
     * Resolves the outgoing road lane count immediately after [pivotIdx], if known.
     */
    fun outgoingRoadLaneCount(route: OfflineRoute, pivotIdx: Int): Int? {
        val last = (route.shape.size - 1).coerceAtLeast(0)
        val probeOrder = listOf(pivotIdx + 1, pivotIdx + 2)
        for (idx in probeOrder) {
            if (idx in 0..last) {
                val count = route.edgeLaneCountsByShapeIndex[idx]
                if (count != null && count > 0) return count
            }
        }
        return null
    }

    /**
     * Computes the lateral offset in meters for the outgoing leg after the maneuver pivot:
     * - Two-way outgoing road -> `+0.5 * LANE_WIDTH_METERS` (first lane to right of centerline).
     * - One-way outgoing road -> `0.0`, or the lane nearest the turn side when outgoing lane count >= 2 is known.
     */
    fun computeOutgoingLateralOffsetMeters(
        outgoingIsOneWay: Boolean,
        outgoingLaneCount: Int?,
        maneuverType: ManeuverType
    ): Double {
        if (!outgoingIsOneWay) {
            return 0.5 * LaneOverlayBuilder.LANE_WIDTH_METERS
        }
        if (outgoingLaneCount != null && outgoingLaneCount >= 2) {
            val offsets = LaneOverlayBuilder.computeLaneOffsetsMeters(outgoingLaneCount, isOneWay = true)
            return when (maneuverSide(maneuverType)) {
                DisplayManeuverSide.RIGHT -> offsets.last()
                DisplayManeuverSide.LEFT -> offsets.first()
                else -> 0.0
            }
        }
        return 0.0
    }
}

package com.example.map

import com.example.navigation.AssumedLane
import com.example.navigation.GeoMath
import com.example.navigation.LaneConfidence
import com.example.navigation.LaneDirection
import com.example.navigation.LaneInfo
import com.example.navigation.LaneSource
import com.example.navigation.LaneTargetSide
import com.example.navigation.LaneWideningStatus
import com.example.navigation.LatLon
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import kotlin.math.abs

/**
 * D1: Keeps the vehicle marker and follow camera in a neutral "own lane" during the approach
 * by default (never shifting laterally toward a turn-only lane or opposite traffic), while
 * starting the lane-change connector at the lane-change zone (OSM widening point or the last
 * 100 m city / 400 m highway before the pivot).
 */
object OwnLanePositionPlanner {

    const val CITY_LANE_CHANGE_ZONE_METERS = 100.0
    const val HIGHWAY_LANE_CHANGE_ZONE_METERS = 400.0

    data class DisplayAndConnectorPlan(
        val displayLaneIndex: Int,
        val displayLaneOffsetMeters: Double,
        val targetLaneIndex: Int,
        val targetLaneOffsetMeters: Double,
        val connectorPoints: List<LatLon>
    )

    /**
     * Picks the neutral "own lane" for the vehicle marker:
     * - LOW confidence, NONE lane source, or < 2 lanes -> null (0.0 lateral offset on route line).
     * - Two-way road -> non-restricted through lane on the driver's own side of the centerline
     *   (never opposite side, never center two-way left-turn lane, never turn-only lane).
     * - One-way road -> middle-most non-restricted through lane.
     * - If every non-restricted lane is turn-only -> null (keep neutral route-line position).
     */
    fun planOwnLane(
        lanes: List<LaneInfo>,
        isOneWay: Boolean,
        laneConfidence: LaneConfidence,
        laneSource: LaneSource = LaneSource.DIRECT
    ): DisplayLanePlan? {
        if (lanes.size < 2 || laneConfidence == LaneConfidence.LOW || laneSource == LaneSource.NONE) {
            return null
        }
        val offsets = LaneOverlayBuilder.computeLaneOffsetsMeters(lanes.size, isOneWay)
        if (offsets.size != lanes.size) return null

        val usable = lanes.indices.filter { !lanes[it].isRestrictedForCars }
        val allThrough = usable.filter { idx -> LaneDirection.THROUGH in lanes[idx].directions }
        if (allThrough.isEmpty()) return null

        val pureThrough = allThrough.filter { idx -> lanes[idx].directions.size == 1 }
        val candidates = pureThrough.ifEmpty { allThrough }

        val chosenIndex = if (!isOneWay) {
            // Two-way road: offsets are strictly positive (+0.5W, +1.5W, ...) on driver's own side.
            // Choose the through lane closest to the centerline (never opposite side or turn-only).
            candidates.min()
        } else {
            // One-way road: middle-most through lane.
            val mid = (lanes.size - 1) / 2.0
            candidates.minWith(compareBy<Int> { abs(it - mid) }.thenBy { it })
        }

        return DisplayLanePlan(
            displayLaneIndex = chosenIndex,
            lateralOffsetMeters = offsets[chosenIndex]
        )
    }

    /**
     * Resolves display-lane placement and connector points according to
     * [showVehicleInRecommendedLane] (default OFF = own-lane mode; ON = legacy target-lane mode).
     */
    fun resolveDisplayAndConnector(
        route: OfflineRoute,
        maneuver: RouteManeuver,
        pivotIdx: Int,
        centerLine: List<LatLon>,
        pivotLocalIndex: Int,
        origin: LatLon,
        lanes: List<LaneInfo>,
        isOneWay: Boolean,
        isHighway: Boolean,
        laneConfidence: LaneConfidence,
        assumedLane: AssumedLane,
        sideHint: LaneTargetSide?,
        showVehicleInRecommendedLane: Boolean
    ): DisplayAndConnectorPlan {
        val targetPlan = if (laneConfidence != LaneConfidence.LOW) {
            DisplayLanePlanner.plan(lanes, isOneWay, maneuver.type, laneConfidence, assumedLane, sideHint)
        } else {
            null
        }

        if (showVehicleInRecommendedLane) {
            val legacyPlan = DisplayLanePlanner.plan(lanes, isOneWay, maneuver.type, laneConfidence, assumedLane, sideHint)
            val connector = if (legacyPlan != null) {
                LaneDisplayShiftController.buildLaneChangeConnector(
                    centerLine = centerLine,
                    pivotLocalIndex = pivotLocalIndex,
                    origin = origin,
                    displayLaneOffsetMeters = legacyPlan.lateralOffsetMeters
                )
            } else {
                emptyList()
            }
            return DisplayAndConnectorPlan(
                displayLaneIndex = legacyPlan?.displayLaneIndex ?: -1,
                displayLaneOffsetMeters = legacyPlan?.lateralOffsetMeters ?: 0.0,
                targetLaneIndex = targetPlan?.displayLaneIndex ?: (legacyPlan?.displayLaneIndex ?: -1),
                targetLaneOffsetMeters = targetPlan?.lateralOffsetMeters ?: (legacyPlan?.lateralOffsetMeters ?: 0.0),
                connectorPoints = connector
            )
        }

        val ownPlan = planOwnLane(lanes, isOneWay, laneConfidence, maneuver.laneSource)
        val ownOffset = ownPlan?.lateralOffsetMeters ?: 0.0
        val connector = if (targetPlan != null && abs(targetPlan.lateralOffsetMeters - ownOffset) >= 0.1) {
            val actualApproach = LaneOverlayGeometryHelper.distanceAlongShape(centerLine, 0, pivotLocalIndex)
            val zoneBeforePivot = computeLaneChangeZoneBeforePivotMeters(
                route = route,
                maneuver = maneuver,
                pivotIdx = pivotIdx,
                isHighway = isHighway,
                actualApproachMeters = actualApproach
            )
            buildOwnToTargetLaneChangeConnector(
                centerLine = centerLine,
                pivotLocalIndex = pivotLocalIndex,
                origin = origin,
                fromOffsetMeters = ownOffset,
                toOffsetMeters = targetPlan.lateralOffsetMeters,
                zoneBeforePivotMeters = zoneBeforePivot
            )
        } else {
            emptyList()
        }

        return DisplayAndConnectorPlan(
            displayLaneIndex = ownPlan?.displayLaneIndex ?: -1,
            displayLaneOffsetMeters = ownOffset,
            targetLaneIndex = targetPlan?.displayLaneIndex ?: -1,
            targetLaneOffsetMeters = targetPlan?.lateralOffsetMeters ?: ownOffset,
            connectorPoints = connector
        )
    }

    /**
     * Determines how many meters before the maneuver pivot the lane-change connector starts:
     * 1. Explicit OSM lane-section widening point ([LaneWideningStatus.WIDENS]) if present.
     * 2. Edge lane-count widening point in [OfflineRoute.edgeLaneCountsByShapeIndex] if present.
     * 3. Default lane-change zone: 100 m in city / 400 m on highway.
     */
    fun computeLaneChangeZoneBeforePivotMeters(
        route: OfflineRoute,
        maneuver: RouteManeuver,
        pivotIdx: Int,
        isHighway: Boolean,
        actualApproachMeters: Double
    ): Double {
        val profile = route.laneSectionProfilesByManeuverIndex[maneuver.index]
        if (profile?.status == LaneWideningStatus.WIDENS &&
            profile.wideningDistanceBeforeManeuverMeters != null &&
            profile.wideningDistanceBeforeManeuverMeters > 0.0
        ) {
            return profile.wideningDistanceBeforeManeuverMeters.coerceAtMost(actualApproachMeters)
        }

        val edgeCounts = route.edgeLaneCountsByShapeIndex
        if (edgeCounts.isNotEmpty() && maneuver.lanes.size >= 2) {
            var widenIdx: Int? = null
            for (idx in (pivotIdx - 1) downTo 0) {
                val c = edgeCounts[idx] ?: continue
                if (c in 1 until maneuver.lanes.size) {
                    widenIdx = (idx + 1).coerceAtMost(pivotIdx)
                    break
                }
            }
            if (widenIdx != null && widenIdx < pivotIdx) {
                val dist = route.geoIndex.distanceBetweenVertices(widenIdx, pivotIdx)
                if (dist >= 5.0) {
                    return dist.coerceAtMost(actualApproachMeters)
                }
            }
        }

        val fallbackZone = if (isHighway) HIGHWAY_LANE_CHANGE_ZONE_METERS else CITY_LANE_CHANGE_ZONE_METERS
        return fallbackZone.coerceAtMost(actualApproachMeters)
    }

    /**
     * Builds a smoothstep S-curve connector from [fromOffsetMeters] (own lane) to
     * [toOffsetMeters] (target lane) starting [zoneBeforePivotMeters] before the pivot.
     */
    fun buildOwnToTargetLaneChangeConnector(
        centerLine: List<LatLon>,
        pivotLocalIndex: Int,
        origin: LatLon,
        fromOffsetMeters: Double,
        toOffsetMeters: Double,
        zoneBeforePivotMeters: Double,
        entryMeters: Double = LaneDisplayShiftController.ENTRY_TRANSITION_METERS,
        sampleStepMeters: Double = 2.5
    ): List<LatLon> {
        if (abs(toOffsetMeters - fromOffsetMeters) < 0.1 || centerLine.size < 2 || pivotLocalIndex <= 0) {
            return emptyList()
        }
        val safePivot = pivotLocalIndex.coerceIn(1, centerLine.lastIndex)
        val cum = DoubleArray(safePivot + 1)
        for (i in 1..safePivot) {
            cum[i] = cum[i - 1] + GeoMath.haversineMeters(
                centerLine[i - 1].lat, centerLine[i - 1].lon,
                centerLine[i].lat, centerLine[i].lon
            )
        }
        val approachLen = cum[safePivot]
        if (approachLen < 2.0) return emptyList()

        val startDist = (approachLen - zoneBeforePivotMeters.coerceIn(0.0, approachLen)).coerceAtLeast(0.0)
        val remaining = approachLen - startDist
        val span = minOf(entryMeters, remaining)
        if (span < 2.0) return emptyList()

        val steps = (span / sampleStepMeters).toInt().coerceIn(6, 24)
        val out = ArrayList<LatLon>(steps + 1)
        var segIdx = 0
        for (k in 0..steps) {
            val u = k.toDouble() / steps.toDouble()
            val targetDist = startDist + span * u
            while (segIdx < safePivot - 1 && cum[segIdx + 1] < targetDist) {
                segIdx++
            }
            val segLen = (cum[segIdx + 1] - cum[segIdx]).coerceAtLeast(1e-6)
            val frac = ((targetDist - cum[segIdx]) / segLen).coerceIn(0.0, 1.0)
            val a = centerLine[segIdx]
            val b = centerLine[segIdx + 1]
            val pt = LatLon(a.lat + (b.lat - a.lat) * frac, a.lon + (b.lon - a.lon) * frac)
            val bearingDeg = GeoMath.initialBearingDegrees(a, b)
            val offsetM = fromOffsetMeters + (toOffsetMeters - fromOffsetMeters) * LaneDisplayShiftController.smoothstep(u)
            out.add(LaneDisplayShiftController.shiftPointPerpendicular(pt, bearingDeg, origin, offsetM))
        }
        return out
    }
}

package com.example.navigation

import com.example.data.packs.OsmLaneWayRecord
import com.example.data.search.OfflinePlaceSearchEngine

enum class LaneCountSource {
    OSM_LANES,
    OSM_TURN_LANES,
    HPMS,
    VALHALLA_TAGGED,
    UNKNOWN
}

enum class LaneWideningStatus {
    NO_CHANGE,
    WIDENS,
    UNKNOWN_BEFORE
}

enum class AddedLaneSide {
    LEFT,
    RIGHT,
    UNKNOWN
}

data class LaneCountSection(
    val laneCount: Int?,
    val source: LaneCountSource,
    val startShapeIndex: Int,
    val endShapeIndex: Int,
    val lengthMeters: Double,
    val startDistanceBeforeManeuverMeters: Double,
    val endDistanceBeforeManeuverMeters: Double,
    val turnLanesTag: String? = null
)

data class LaneSectionProfile(
    val maneuverIndex: Int,
    val status: LaneWideningStatus,
    val targetLaneCount: Int,
    val previousSectionCount: Int? = null,
    val wideningShapeIndex: Int? = null,
    val wideningPoint: LatLon? = null,
    val wideningDistanceBeforeManeuverMeters: Double? = null,
    val addedSide: AddedLaneSide = AddedLaneSide.UNKNOWN,
    val sections: List<LaneCountSection> = emptyList()
)

/**
 * W1: Pure-Kotlin road-widening profiler.
 *
 * For each DRIVE maneuver with a lane list, walks backward from the maneuver (max 1500 m highway,
 * 600 m city) building constant-lane-count sections in the travel direction.
 *
 * Edge lane count trust order:
 * 1. OSM `lanes:forward`/`lanes:backward` (by route bearing vs way direction; plain `lanes` for oneway)
 * 2. Number of OSM `turn:lanes` slots
 * 3. HPMS through lanes
 * 4. Valhalla `edge.lane_count` ONLY if the edge's OSM way has an explicit OSM lane tag
 * 5. Otherwise UNKNOWN (never uses Valhalla's default lane count as real data)
 */
object LaneSectionProfiler {

    const val MAX_WALK_HIGHWAY_METERS = 1500.0
    const val MAX_WALK_CITY_METERS = 600.0

    private val LEFT_ONLY_ARROWS = setOf(
        LaneDirection.LEFT, LaneDirection.SHARP_LEFT, LaneDirection.SLIGHT_LEFT,
        LaneDirection.U_TURN_LEFT, LaneDirection.MERGE_LEFT
    )
    private val RIGHT_ONLY_ARROWS = setOf(
        LaneDirection.RIGHT, LaneDirection.SHARP_RIGHT, LaneDirection.SLIGHT_RIGHT,
        LaneDirection.U_TURN_RIGHT, LaneDirection.MERGE_RIGHT
    )

    data class EdgeLaneEstimate(
        val count: Int?,
        val source: LaneCountSource,
        val turnLanesTag: String? = null
    )

    fun hasExplicitOsmLaneTag(way: OsmLaneWayRecord?): Boolean {
        if (way == null) return false
        return (way.lanes != null && way.lanes > 0) ||
            (way.lanesFwd != null && way.lanesFwd > 0) ||
            (way.lanesBwd != null && way.lanesBwd > 0) ||
            !way.turnLanes.isNullOrBlank() ||
            !way.turnLanesFwd.isNullOrBlank() ||
            !way.turnLanesBwd.isNullOrBlank()
    }

    fun resolveEdgeLaneEstimate(
        route: OfflineRoute,
        edgeShapeIndex: Int,
        segmentBearingDeg: Double?,
        osmWaysById: Map<Long, OsmLaneWayRecord>,
        hpmsThroughLanes: Int? = null,
        hpmsLazyLookup: (() -> Int?)? = null
    ): EdgeLaneEstimate {
        val wayId = route.edgeWayIdsByShapeIndex[edgeShapeIndex]
        val way = wayId?.let { osmWaysById[it] }
        val turnLanesTag = way?.let { OsmLaneTagParser.resolveDirectionalTurnLanes(it, segmentBearingDeg) }

        // 1. OSM lanes:forward/backward (or plain lanes for oneway)
        val osmLanes = way?.let { OsmLaneTagParser.resolveDirectionalLaneCount(it, segmentBearingDeg) }
        if (osmLanes != null && osmLanes > 0) {
            return EdgeLaneEstimate(osmLanes, LaneCountSource.OSM_LANES, turnLanesTag)
        }

        // 2. Number of OSM turn:lanes slots
        if (!turnLanesTag.isNullOrBlank()) {
            val slotCount = OsmLaneTagParser.parseTurnLanesSlots(turnLanesTag).size
            if (slotCount > 0) {
                return EdgeLaneEstimate(slotCount, LaneCountSource.OSM_TURN_LANES, turnLanesTag)
            }
        }

        // 3. HPMS through lanes (lazily queried only when OSM lane tags are absent)
        val hpms = hpmsThroughLanes ?: hpmsLazyLookup?.invoke()
        if (hpms != null && hpms > 0) {
            return EdgeLaneEstimate(hpms, LaneCountSource.HPMS, turnLanesTag)
        }

        // 4. Valhalla edge.lane_count ONLY if the edge's way has an explicit OSM lane tag
        val valhallaCount = route.edgeLaneCountsByShapeIndex[edgeShapeIndex]?.takeIf { it > 0 }
        if (valhallaCount != null && hasExplicitOsmLaneTag(way)) {
            return EdgeLaneEstimate(valhallaCount, LaneCountSource.VALHALLA_TAGGED, turnLanesTag)
        }

        // 5. Never trust untagged Valhalla default lane count
        return EdgeLaneEstimate(null, LaneCountSource.UNKNOWN, turnLanesTag)
    }

    fun profileManeuver(
        route: OfflineRoute,
        maneuver: RouteManeuver,
        osmWaysById: Map<Long, OsmLaneWayRecord> = emptyMap(),
        hpmsThroughLanesLookup: ((edgeShapeIndex: Int, wayId: Long?) -> Int?)? = null
    ): LaneSectionProfile {
        val targetCount = maneuver.lanes.size
        if (route.travelMode != TravelMode.DRIVE || targetCount == 0 || route.shape.size < 2) {
            return LaneSectionProfile(
                maneuverIndex = maneuver.index,
                status = LaneWideningStatus.NO_CHANGE,
                targetLaneCount = targetCount
            )
        }
        val pivotIdx = maneuver.beginShapeIndex.coerceIn(0, route.shape.lastIndex)
        if (pivotIdx <= 0) {
            return LaneSectionProfile(
                maneuverIndex = maneuver.index,
                status = LaneWideningStatus.UNKNOWN_BEFORE,
                targetLaneCount = targetCount
            )
        }

        val isHighway = maneuver.isHighwayRoad || maneuver.isHighwayExitOrSplit
        val maxWalk = if (isHighway) MAX_WALK_HIGHWAY_METERS else MAX_WALK_CITY_METERS
        val sectionsBackToFront = mutableListOf<LaneCountSection>()
        val hpmsCacheByWayId = HashMap<Long, Int?>()

        var acc = 0.0
        var i = pivotIdx
        while (i > 0 && acc < maxWalk) {
            val edgeIdx = i - 1
            val fromPt = route.shape[edgeIdx]
            val toPt = route.shape[i]
            val segLen = OfflinePlaceSearchEngine.haversineMeters(fromPt.lat, fromPt.lon, toPt.lat, toPt.lon)
            if (segLen <= 0.01) {
                i--
                continue
            }
            val bearing = ValhallaResponseParser.bearingDegrees(fromPt, toPt)
            val wayId = route.edgeWayIdsByShapeIndex[edgeIdx]
            val est = resolveEdgeLaneEstimate(
                route = route,
                edgeShapeIndex = edgeIdx,
                segmentBearingDeg = bearing,
                osmWaysById = osmWaysById,
                hpmsLazyLookup = hpmsThroughLanesLookup?.let { lookup ->
                    {
                        if (wayId != null && hpmsCacheByWayId.containsKey(wayId)) {
                            hpmsCacheByWayId[wayId]
                        } else {
                            val v = lookup(edgeIdx, wayId)
                            if (wayId != null) hpmsCacheByWayId[wayId] = v
                            v
                        }
                    }
                }
            )

            val prevEndDist = acc
            val newStartDist = acc + segLen
            val existing = sectionsBackToFront.lastOrNull()
            if (existing != null && existing.laneCount == est.count) {
                // Merge consecutive edges with identical lane count (preserve highest-trust source)
                val mergedSource = if (est.source.ordinal < existing.source.ordinal) est.source else existing.source
                sectionsBackToFront[sectionsBackToFront.lastIndex] = existing.copy(
                    source = mergedSource,
                    startShapeIndex = edgeIdx,
                    lengthMeters = existing.lengthMeters + segLen,
                    startDistanceBeforeManeuverMeters = newStartDist,
                    turnLanesTag = existing.turnLanesTag ?: est.turnLanesTag
                )
            } else {
                sectionsBackToFront += LaneCountSection(
                    laneCount = est.count,
                    source = est.source,
                    startShapeIndex = edgeIdx,
                    endShapeIndex = i,
                    lengthMeters = segLen,
                    startDistanceBeforeManeuverMeters = newStartDist,
                    endDistanceBeforeManeuverMeters = prevEndDist,
                    turnLanesTag = est.turnLanesTag
                )
            }
            acc = newStartDist
            i--
        }

        // Put sections in travel direction (earliest -> closest to maneuver)
        val sections = sectionsBackToFront.asReversed()
        if (sections.isEmpty()) {
            return LaneSectionProfile(
                maneuverIndex = maneuver.index,
                status = LaneWideningStatus.UNKNOWN_BEFORE,
                targetLaneCount = targetCount
            )
        }

        // Find the LAST section (closest to maneuver, within 35 m stub tolerance) whose known laneCount == targetCount
        val rawMatchingIdx = sections.indexOfLast { it.laneCount == targetCount }
        val lastMatchingIdx = if (rawMatchingIdx >= 0 && sections[rawMatchingIdx].endDistanceBeforeManeuverMeters <= 35.0) {
            rawMatchingIdx
        } else {
            -1
        }
        if (lastMatchingIdx < 0) {
            // No approach section matched targetCount. Only treat as NO_CHANGE when all walked sections
            // have known lane counts >= targetCount (i.e. road did not widen to targetCount).
            val allKnownNotNarrower = sections.all { it.laneCount != null && it.laneCount >= targetCount }
            return LaneSectionProfile(
                maneuverIndex = maneuver.index,
                status = if (allKnownNotNarrower) LaneWideningStatus.NO_CHANGE else LaneWideningStatus.UNKNOWN_BEFORE,
                targetLaneCount = targetCount,
                sections = sections
            )
        }

        val matchingSection = sections[lastMatchingIdx]
        if (lastMatchingIdx == 0) {
            // Constant known count all the way back to maxWalk (or route start)
            return LaneSectionProfile(
                maneuverIndex = maneuver.index,
                status = LaneWideningStatus.NO_CHANGE,
                targetLaneCount = targetCount,
                sections = sections
            )
        }

        val prevSection = sections[lastMatchingIdx - 1]
        val prevCount = prevSection.laneCount
        if (prevCount == null) {
            return LaneSectionProfile(
                maneuverIndex = maneuver.index,
                status = LaneWideningStatus.UNKNOWN_BEFORE,
                targetLaneCount = targetCount,
                sections = sections
            )
        }

        // Lane drop (count decreases toward maneuver) or unchanged count -> NO_CHANGE
        if (prevCount >= targetCount) {
            return LaneSectionProfile(
                maneuverIndex = maneuver.index,
                status = LaneWideningStatus.NO_CHANGE,
                targetLaneCount = targetCount,
                previousSectionCount = prevCount,
                sections = sections
            )
        }

        // WIDENS: known smaller count immediately before the target-count section
        val wideningIdx = matchingSection.startShapeIndex.coerceIn(0, route.shape.lastIndex)
        val addedSide = detectAddedSide(
            maneuver = maneuver,
            prevTurnLanesTag = prevSection.turnLanesTag,
            newTurnLanesTag = matchingSection.turnLanesTag,
            isHighway = isHighway
        )
        return LaneSectionProfile(
            maneuverIndex = maneuver.index,
            status = LaneWideningStatus.WIDENS,
            targetLaneCount = targetCount,
            previousSectionCount = prevCount,
            wideningShapeIndex = wideningIdx,
            wideningPoint = route.shape[wideningIdx],
            wideningDistanceBeforeManeuverMeters = matchingSection.startDistanceBeforeManeuverMeters,
            addedSide = addedSide,
            sections = sections
        )
    }

    fun profileRoute(
        route: OfflineRoute,
        osmWaysById: Map<Long, OsmLaneWayRecord> = emptyMap(),
        hpmsThroughLanesLookup: ((edgeShapeIndex: Int, wayId: Long?) -> Int?)? = null
    ): Map<Int, LaneSectionProfile> {
        if (route.travelMode != TravelMode.DRIVE || route.maneuvers.isEmpty()) return emptyMap()
        val result = linkedMapOf<Int, LaneSectionProfile>()
        for (m in route.maneuvers) {
            if (m.lanes.isNotEmpty()) {
                result[m.index] = profileManeuver(route, m, osmWaysById, hpmsThroughLanesLookup)
            }
        }
        return result
    }

    fun enrichRouteWithProfiles(
        route: OfflineRoute,
        osmWaysById: Map<Long, OsmLaneWayRecord> = emptyMap(),
        hpmsThroughLanesLookup: ((edgeShapeIndex: Int, wayId: Long?) -> Int?)? = null
    ): OfflineRoute {
        val profiles = profileRoute(route, osmWaysById, hpmsThroughLanesLookup)
        return if (profiles == route.laneSectionProfilesByManeuverIndex) route
        else route.copy(laneSectionProfilesByManeuverIndex = profiles)
    }

    private fun detectAddedSide(
        maneuver: RouteManeuver,
        prevTurnLanesTag: String?,
        newTurnLanesTag: String?,
        isHighway: Boolean
    ): AddedLaneSide {
        // 1. Diff OSM turn:lanes slots between previous and new sections when both exist
        if (!prevTurnLanesTag.isNullOrBlank() && !newTurnLanesTag.isNullOrBlank()) {
            val prevSlots = OsmLaneTagParser.parseTurnLanesSlots(prevTurnLanesTag)
            val newSlots = OsmLaneTagParser.parseTurnLanesSlots(newTurnLanesTag)
            if (prevSlots.isNotEmpty() && newSlots.size > prevSlots.size) {
                val delta = newSlots.size - prevSlots.size
                val trailingMatches = newSlots.subList(delta, newSlots.size) == prevSlots
                val leadingMatches = newSlots.subList(0, prevSlots.size) == prevSlots
                if (trailingMatches && !leadingMatches) return AddedLaneSide.LEFT
                if (leadingMatches && !trailingMatches) return AddedLaneSide.RIGHT
            }
        }

        // 2. Inspect outer slots of maneuver.lanes (and newTurnLanesTag if maneuver lanes lack arrows)
        val lanes = maneuver.lanes
        val newSlots = newTurnLanesTag?.let { OsmLaneTagParser.parseTurnLanesSlots(it) }.orEmpty()
        val leftDirs = lanes.firstOrNull()?.directions.orEmpty().ifEmpty { newSlots.firstOrNull().orEmpty().toList() }
        val rightDirs = lanes.lastOrNull()?.directions.orEmpty().ifEmpty { newSlots.lastOrNull().orEmpty().toList() }

        val leftIsLeftOnly = leftDirs.isNotEmpty() && leftDirs.all { it in LEFT_ONLY_ARROWS }
        val rightIsRightOnly = rightDirs.isNotEmpty() && rightDirs.all { it in RIGHT_ONLY_ARROWS }

        if (leftIsLeftOnly && !rightIsRightOnly) return AddedLaneSide.LEFT
        if (rightIsRightOnly && !leftIsLeftOnly) return AddedLaneSide.RIGHT

        // 3. Highway exit/ramp on right or left when an extra lane opens before the exit
        if (isHighway) {
            when (maneuver.type) {
                ManeuverType.EXIT_RIGHT, ManeuverType.RAMP_RIGHT -> if (!leftIsLeftOnly) return AddedLaneSide.RIGHT
                ManeuverType.EXIT_LEFT, ManeuverType.RAMP_LEFT -> if (!rightIsRightOnly) return AddedLaneSide.LEFT
                else -> {}
            }
        }
        return AddedLaneSide.UNKNOWN
    }
}

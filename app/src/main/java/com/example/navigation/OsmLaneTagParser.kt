package com.example.navigation

import com.example.data.packs.OsmLaneWayRecord
import com.example.data.packs.RouteOsmLaneData
import org.json.JSONObject

/**
 * A2 & A3 helper: Parses OSM directional lane tags (`lanes`, `turn:lanes`, and `restricted_lanes`
 * JSON) for a given travel bearing along a way, detects HOV/bus/PSV/taxi/access-restricted lanes
 * unusable by normal cars, and applies restrictions to [OfflineRoute] maneuvers.
 */
object OsmLaneTagParser {

    enum class WayDirection {
        ONEWAY_FORWARD,
        FORWARD,
        BACKWARD
    }

    private val GENERAL_ACCESS_BASES = listOf("access:lanes", "vehicle:lanes", "motor_vehicle:lanes")
    private val SPECIAL_MODE_BASES = listOf("hov:lanes", "bus:lanes", "psv:lanes", "taxi:lanes")
    private val GENERAL_RESTRICTED_TOKENS = setOf("no", "private", "designated", "hov", "bus", "psv", "taxi")
    private val SPECIAL_RESTRICTED_TOKENS = setOf("designated")

    /**
     * Resolves whether the vehicle is traveling in the OSM way's forward or backward direction
     * by comparing [routeBearingDeg] with the way's `first -> last` bearing.
     */
    fun resolveWayDirection(
        way: OsmLaneWayRecord,
        routeBearingDeg: Double?
    ): WayDirection {
        val ow = way.oneway?.trim()?.lowercase().orEmpty()
        if (ow in setOf("yes", "1", "true")) return WayDirection.ONEWAY_FORWARD
        if (ow == "-1") return WayDirection.BACKWARD
        if (way.highway.equals("motorway", ignoreCase = true) && ow !in setOf("no", "0", "false")) {
            return WayDirection.ONEWAY_FORWARD
        }
        val fLat = way.firstLat
        val fLon = way.firstLon
        val lLat = way.lastLat
        val lLon = way.lastLon
        if (routeBearingDeg == null || !routeBearingDeg.isFinite() ||
            fLat == null || fLon == null || lLat == null || lLon == null
        ) {
            return WayDirection.FORWARD
        }
        val wayBearing = ValhallaResponseParser.bearingDegrees(LatLon(fLat, fLon), LatLon(lLat, lLon))
        val diff = ValhallaResponseParser.angleDiffDegrees(routeBearingDeg, wayBearing)
        return if (diff <= 90.0) WayDirection.FORWARD else WayDirection.BACKWARD
    }

    /**
     * Computes approach bearing along [route.shape] entering [maneuver.beginShapeIndex].
     */
    fun computeApproachBearingDegrees(route: OfflineRoute, maneuver: RouteManeuver): Double? {
        val shape = route.shape
        if (shape.size < 2) return null
        val endIdx = maneuver.beginShapeIndex.coerceIn(0, shape.lastIndex)
        if (endIdx > 0) {
            for (i in endIdx - 1 downTo maxOf(0, endIdx - 6)) {
                val a = shape[i]
                val b = shape[endIdx]
                if (a.lat != b.lat || a.lon != b.lon) {
                    return ValhallaResponseParser.bearingDegrees(a, b)
                }
            }
        }
        if (endIdx < shape.lastIndex) {
            val a = shape[endIdx]
            val b = shape[endIdx + 1]
            if (a.lat != b.lat || a.lon != b.lon) {
                return ValhallaResponseParser.bearingDegrees(a, b)
            }
        }
        return null
    }

    /**
     * Returns directional OSM lane count for [way] in the direction of [routeBearingDeg].
     * For two-way ways with only total `lanes` and no `:forward`/`:backward`, returns null so we
     * don't compare total two-way lane count against one-direction Valhalla lanes.
     */
    fun resolveDirectionalLaneCount(
        way: OsmLaneWayRecord,
        routeBearingDeg: Double?
    ): Int? {
        return when (resolveWayDirection(way, routeBearingDeg)) {
            WayDirection.ONEWAY_FORWARD -> way.lanes ?: way.lanesFwd
            WayDirection.FORWARD -> way.lanesFwd ?: if (isImplicitOneWay(way)) way.lanes else null
            WayDirection.BACKWARD -> way.lanesBwd ?: if (way.oneway?.trim() == "-1") way.lanes else null
        }?.takeIf { it > 0 }
    }

    /**
     * Returns directional OSM `turn:lanes` string (e.g. `left|through|right`) for [way].
     */
    fun resolveDirectionalTurnLanes(
        way: OsmLaneWayRecord,
        routeBearingDeg: Double?
    ): String? {
        return when (resolveWayDirection(way, routeBearingDeg)) {
            WayDirection.ONEWAY_FORWARD -> way.turnLanes ?: way.turnLanesFwd
            WayDirection.FORWARD -> way.turnLanesFwd ?: way.turnLanes
            WayDirection.BACKWARD -> way.turnLanesBwd ?: way.turnLanes
        }?.trim()?.takeIf { it.isNotEmpty() }
    }

    /**
     * Parses an OSM `turn:lanes` string into per-lane direction sets (`emptySet()` for `none`/blank).
     */
    fun parseTurnLanesSlots(turnLanesTag: String): List<Set<LaneDirection>> {
        if (turnLanesTag.isBlank()) return emptyList()
        return turnLanesTag.split('|').map { rawSlot ->
            val slot = rawSlot.trim().lowercase()
            if (slot.isEmpty() || slot == "none") {
                emptySet()
            } else {
                slot.split(';').mapNotNull { token -> parseTurnToken(token.trim()) }.toSet()
            }
        }
    }

    /**
     * Evaluates `restricted_lanes` JSON on [way] for [routeBearingDeg] and returns a Boolean list
     * where `true` means that lane slot is NOT usable by a normal passenger car.
     * Returns null if no directional restricted tag applies or if its slot count != [expectedLaneCount].
     */
    fun resolveRestrictedLaneFlags(
        way: OsmLaneWayRecord,
        routeBearingDeg: Double?,
        expectedLaneCount: Int
    ): List<Boolean>? {
        val rawJson = way.restrictedLanes?.trim().orEmpty()
        if (rawJson.isEmpty() || expectedLaneCount <= 0) return null
        val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        val dir = resolveWayDirection(way, routeBearingDeg)
        val bearingForward = isRouteBearingForwardOnWay(way, routeBearingDeg)
        val flags = BooleanArray(expectedLaneCount)
        var anyMatchedTag = false

        for (base in GENERAL_ACCESS_BASES) {
            val tagValue = selectDirectionalJsonTag(json, base, dir, bearingForward) ?: continue
            val slots = tagValue.split('|')
            if (slots.size != expectedLaneCount) continue
            anyMatchedTag = true
            slots.forEachIndexed { idx, slot ->
                if (isGeneralAccessRestricted(slot)) flags[idx] = true
            }
        }
        for (base in SPECIAL_MODE_BASES) {
            val tagValue = selectDirectionalJsonTag(json, base, dir, bearingForward) ?: continue
            val slots = tagValue.split('|')
            if (slots.size != expectedLaneCount) continue
            anyMatchedTag = true
            slots.forEachIndexed { idx, slot ->
                if (isSpecialModeRestricted(slot)) flags[idx] = true
            }
        }
        return if (anyMatchedTag) flags.toList() else null
    }

    data class OsmRestrictionResult(
        val lanes: List<LaneInfo>,
        val isImplausible: Boolean
    )

    /**
     * Detects explicit contradictions between general access restriction tags on the same lane
     * slot (e.g., `access:lanes=yes` vs `motor_vehicle:lanes=no` or `vehicle:lanes=no`).
     * Note: `access:lanes=no` combined with `bus:lanes=designated` is valid transit-only tagging,
     * NOT a contradiction.
     */
    fun hasConflictingRestrictionTags(
        way: OsmLaneWayRecord?,
        routeBearingDeg: Double?,
        expectedLaneCount: Int
    ): Boolean {
        val rawJson = way?.restrictedLanes?.trim().orEmpty()
        if (rawJson.isEmpty() || expectedLaneCount <= 0) return false
        val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return false
        val dir = resolveWayDirection(way!!, routeBearingDeg)
        val bearingForward = isRouteBearingForwardOnWay(way, routeBearingDeg)
        val accessSlots = selectDirectionalJsonTag(json, "access:lanes", dir, bearingForward)
            ?.split('|')?.takeIf { it.size == expectedLaneCount }
            ?: return false
        for (base in listOf("vehicle:lanes", "motor_vehicle:lanes")) {
            val otherSlots = selectDirectionalJsonTag(json, base, dir, bearingForward)
                ?.split('|')?.takeIf { it.size == expectedLaneCount } ?: continue
            for (i in 0 until expectedLaneCount) {
                val a = accessSlots[i].trim().lowercase()
                val b = otherSlots[i].trim().lowercase()
                if ((a == "yes" && b == "no") || (a == "no" && b == "yes")) return true
            }
        }
        return false
    }

    /**
     * F2: Returns true when directional OSM restriction tags would mark EVERY lane slot as
     * restricted or contain contradictory general access declarations.
     */
    fun isRestrictionDataImplausible(
        way: OsmLaneWayRecord?,
        routeBearingDeg: Double?,
        expectedLaneCount: Int
    ): Boolean {
        if (way == null || expectedLaneCount <= 0) return false
        if (hasConflictingRestrictionTags(way, routeBearingDeg, expectedLaneCount)) return true
        val flags = resolveRestrictedLaneFlags(way, routeBearingDeg, expectedLaneCount) ?: return false
        return flags.isNotEmpty() && flags.all { it }
    }

    /**
     * Evaluates OSM `restricted_lanes` with the F2 plausibility guard: if ALL lanes would be
     * marked restricted or tags contradict each other, returns `isImplausible = true` so callers
     * suppress unsafe recommendations instead of treating the road as unrestricted.
     */
    fun applyOsmRestrictionsWithStatus(
        lanes: List<LaneInfo>,
        way: OsmLaneWayRecord?,
        routeBearingDeg: Double?
    ): OsmRestrictionResult {
        if (lanes.isEmpty() || way == null) return OsmRestrictionResult(lanes, isImplausible = false)
        if (hasConflictingRestrictionTags(way, routeBearingDeg, lanes.size)) {
            return OsmRestrictionResult(lanes, isImplausible = true)
        }
        val flags = resolveRestrictedLaneFlags(way, routeBearingDeg, lanes.size)
            ?: return OsmRestrictionResult(lanes, isImplausible = false)
        if (flags.none { it }) return OsmRestrictionResult(lanes, isImplausible = false)
        if (flags.all { it }) return OsmRestrictionResult(lanes, isImplausible = true)
        val updated = lanes.mapIndexed { idx, lane ->
            if (flags[idx]) {
                lane.copy(
                    isRestrictedForCars = true,
                    isActive = false,
                    isValid = false,
                    isRecommended = false,
                    level = LaneHighlightTier.INACTIVE,
                    activeDirections = emptyList()
                )
            } else {
                lane
            }
        }
        return OsmRestrictionResult(updated, isImplausible = false)
    }

    /**
     * Marks lanes restricted for normal cars based on OSM `restricted_lanes` tags and strips
     * their active/valid/recommended flags so they can never be recommended to a normal car.
     */
    fun applyOsmRestrictions(
        lanes: List<LaneInfo>,
        way: OsmLaneWayRecord?,
        routeBearingDeg: Double?
    ): List<LaneInfo> = applyOsmRestrictionsWithStatus(lanes, way, routeBearingDeg).lanes

    /**
     * Applies OSM restricted-lane flags from [osmData] onto all maneuvers of [route].
     */
    fun enrichRouteWithOsmRestrictions(
        route: OfflineRoute,
        osmData: RouteOsmLaneData
    ): OfflineRoute {
        if (osmData.waysById.isEmpty() || route.maneuvers.isEmpty()) return route
        var changed = false
        val updatedManeuvers = route.maneuvers.map { maneuver ->
            if (maneuver.lanes.isEmpty()) return@map maneuver
            val wayId = LaneGuidanceValidator.findApproachEdgeWayId(route, maneuver) ?: return@map maneuver
            val way = osmData.waysById[wayId] ?: return@map maneuver
            val bearing = computeApproachBearingDegrees(route, maneuver)
            val result = applyOsmRestrictionsWithStatus(maneuver.lanes, way, bearing)
            if (result.lanes != maneuver.lanes || result.isImplausible != maneuver.hasImplausibleOsmRestrictions) {
                changed = true
                maneuver.copy(
                    lanes = result.lanes,
                    hasImplausibleOsmRestrictions = result.isImplausible
                )
            } else {
                maneuver
            }
        }
        return if (changed) route.copy(maneuvers = updatedManeuvers) else route
    }

    /**
     * Applies both A2 OSM lane restrictions and A4 OSM exit-node cross-check onto [route].
     */
    fun enrichRouteWithOsmData(
        route: OfflineRoute,
        osmData: RouteOsmLaneData,
        hpmsThroughLanesLookup: ((edgeShapeIndex: Int, wayId: Long?) -> Int?)? = null
    ): OfflineRoute {
        val withRestrictions = enrichRouteWithOsmRestrictions(route, osmData)
        val withExits = enrichRouteWithOsmExits(withRestrictions, osmData)
        return LaneSectionProfiler.enrichRouteWithProfiles(withExits, osmData.waysById, hpmsThroughLanesLookup)
    }

    /**
     * A4: Cross-checks EXIT/RAMP/STAY maneuvers against nearby `osm_exit_nodes` (<= 150 m).
     * Fills ONLY missing exit number, destination, branch ref, or exit name fields without ever
     * overwriting non-empty Valhalla signpost values, and sets [RouteManeuver.exitInfoSource].
     */
    fun enrichRouteWithOsmExits(
        route: OfflineRoute,
        osmData: RouteOsmLaneData
    ): OfflineRoute {
        if (route.maneuvers.isEmpty()) return route
        var changed = false
        val updated = route.maneuvers.map { maneuver ->
            val existing = maneuver.signpost
            val hasValhalla = existing?.hasContent == true
            val osmExit = if (com.example.data.packs.OsmLaneRepository.isExitOrForkManeuver(maneuver.type)) {
                osmData.exitNodesByManeuverIndex[maneuver.index]
            } else {
                null
            }
            if (osmExit == null || !osmExit.hasUsefulInfo) {
                val src = if (hasValhalla) ExitInfoSource.VALHALLA else ExitInfoSource.NONE
                if (maneuver.exitInfoSource != src || maneuver.osmExitNodeId != osmExit?.nodeId) {
                    changed = true
                    maneuver.copy(exitInfoSource = src, osmExitNodeId = osmExit?.nodeId)
                } else {
                    maneuver
                }
            } else {
                val mergedSignpost = HighwaySignpost(
                    exitNumbers = existing?.exitNumbers.orEmpty().ifEmpty { splitOsmTag(osmExit.ref) },
                    exitBranches = existing?.exitBranches.orEmpty().ifEmpty { splitOsmTag(osmExit.destinationRef) },
                    exitTowards = existing?.exitTowards.orEmpty().ifEmpty {
                        splitOsmTag(osmExit.destination).ifEmpty { splitOsmTag(osmExit.exitTo) }
                    },
                    exitNames = existing?.exitNames.orEmpty().ifEmpty { splitOsmTag(osmExit.name) }
                )
                val source = when {
                    hasValhalla -> ExitInfoSource.BOTH
                    mergedSignpost.hasContent -> ExitInfoSource.OSM
                    else -> ExitInfoSource.NONE
                }
                val prov = SignpostProvenance(
                    numberSource = when {
                        !existing?.exitNumbers.isNullOrEmpty() -> maneuver.signpostProvenance.numberSource
                            .takeUnless { it == ExitFieldSource.NONE } ?: ExitFieldSource.VALHALLA
                        mergedSignpost.exitNumbers.isNotEmpty() -> ExitFieldSource.OSM_CORE_PROVISIONAL
                        else -> ExitFieldSource.NONE
                    },
                    branchSource = when {
                        !existing?.exitBranches.isNullOrEmpty() -> maneuver.signpostProvenance.branchSource
                            .takeUnless { it == ExitFieldSource.NONE } ?: ExitFieldSource.VALHALLA
                        mergedSignpost.exitBranches.isNotEmpty() -> ExitFieldSource.OSM_CORE_PROVISIONAL
                        else -> ExitFieldSource.NONE
                    },
                    towardsSource = when {
                        !existing?.exitTowards.isNullOrEmpty() -> maneuver.signpostProvenance.towardsSource
                            .takeUnless { it == ExitFieldSource.NONE } ?: ExitFieldSource.VALHALLA
                        mergedSignpost.exitTowards.isNotEmpty() -> ExitFieldSource.OSM_CORE_PROVISIONAL
                        else -> ExitFieldSource.NONE
                    },
                    nameSource = when {
                        !existing?.exitNames.isNullOrEmpty() -> maneuver.signpostProvenance.nameSource
                            .takeUnless { it == ExitFieldSource.NONE } ?: ExitFieldSource.VALHALLA
                        mergedSignpost.exitNames.isNotEmpty() -> ExitFieldSource.OSM_CORE_PROVISIONAL
                        else -> ExitFieldSource.NONE
                    },
                    matchedDatasetId = "osm_exit_nodes_core",
                    matchedRecordId = osmExit.nodeId.toString()
                )
                changed = true
                maneuver.copy(
                    signpost = mergedSignpost.takeIf { it.hasContent },
                    exitInfoSource = source,
                    osmExitNodeId = osmExit.nodeId,
                    signpostProvenance = prov
                )
            }
        }
        return if (changed) route.copy(maneuvers = updated) else route
    }

    private fun splitOsmTag(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(';').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    private fun isRouteBearingForwardOnWay(way: OsmLaneWayRecord, routeBearingDeg: Double?): Boolean? {
        val fLat = way.firstLat ?: return null
        val fLon = way.firstLon ?: return null
        val lLat = way.lastLat ?: return null
        val lLon = way.lastLon ?: return null
        if (routeBearingDeg == null || !routeBearingDeg.isFinite()) return null
        val wayBearing = ValhallaResponseParser.bearingDegrees(LatLon(fLat, fLon), LatLon(lLat, lLon))
        return ValhallaResponseParser.angleDiffDegrees(routeBearingDeg, wayBearing) <= 90.0
    }

    private fun selectDirectionalJsonTag(
        json: JSONObject,
        base: String,
        dir: WayDirection,
        bearingForward: Boolean?
    ): String? {
        val candidates = when (dir) {
            WayDirection.ONEWAY_FORWARD -> when (bearingForward) {
                false -> listOf(base, "$base:backward")
                else -> listOf(base, "$base:forward")
            }
            WayDirection.FORWARD -> listOf("$base:forward", base)
            WayDirection.BACKWARD -> listOf("$base:backward", base)
        }
        for (key in candidates) {
            if (json.has(key) && !json.isNull(key)) {
                val value = json.optString(key, "").trim()
                if (value.isNotEmpty()) return value
            }
        }
        return null
    }

    private fun isGeneralAccessRestricted(rawSlot: String): Boolean {
        val tokens = rawSlot.trim().lowercase().split(';').map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false
        return tokens.all { it in GENERAL_RESTRICTED_TOKENS }
    }

    private fun isSpecialModeRestricted(rawSlot: String): Boolean {
        val tokens = rawSlot.trim().lowercase().split(';').map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false
        return tokens.all { it in SPECIAL_RESTRICTED_TOKENS }
    }

    private fun isImplicitOneWay(way: OsmLaneWayRecord): Boolean {
        val ow = way.oneway?.trim()?.lowercase().orEmpty()
        if (ow in setOf("yes", "1", "true")) return true
        return way.highway.equals("motorway", ignoreCase = true) && ow !in setOf("no", "0", "false")
    }

    private fun parseTurnToken(token: String): LaneDirection? = when (token) {
        "sharp_left" -> LaneDirection.SHARP_LEFT
        "left" -> LaneDirection.LEFT
        "slight_left" -> LaneDirection.SLIGHT_LEFT
        "through" -> LaneDirection.THROUGH
        "slight_right" -> LaneDirection.SLIGHT_RIGHT
        "right" -> LaneDirection.RIGHT
        "sharp_right" -> LaneDirection.SHARP_RIGHT
        "reverse" -> LaneDirection.U_TURN_LEFT
        "merge_to_left" -> LaneDirection.MERGE_LEFT
        "merge_to_right" -> LaneDirection.MERGE_RIGHT
        else -> null
    }
}

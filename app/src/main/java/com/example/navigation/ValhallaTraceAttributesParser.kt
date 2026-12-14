package com.example.navigation

import com.example.data.search.OfflinePlaceSearchEngine
import com.example.i18n.AppLanguage
import com.example.i18n.BilingualFormatter
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Parses and validates Valhalla `trace_attributes` payloads and enriches [OfflineRoute] instances
 * with real OSM speed limits, edge lane counts (DRIVE only), and elevation steep-grade warnings.
 */
internal object ValhallaTraceAttributesParser {

    sealed class ParsedTracePayload {
        object EmptyResponse : ParsedTracePayload()
        data class MalformedJson(val reason: String) : ParsedTracePayload()
        data class ValhallaError(
            val reason: String,
            val isUnsupportedExtendedAttribute: Boolean
        ) : ParsedTracePayload()

        data class ValidEdges(
            val edges: List<TraceGeometryAligner.ParsedTraceEdge>,
            val matchedPolyline6: String?,
            val maxEndShapeIndex: Int
        ) : ParsedTracePayload()
    }

    fun parseStructuredTraceResponse(traceJson: String): ParsedTracePayload {
        if (traceJson.isBlank()) return ParsedTracePayload.EmptyResponse
        val root = runCatching { JSONObject(traceJson) }.getOrElse { err ->
            if (traceJson.contains("Failed to parse", ignoreCase = true)) {
                return ParsedTracePayload.ValhallaError(
                    reason = traceJson.take(220),
                    isUnsupportedExtendedAttribute = looksLikeExtendedAttributeError(traceJson)
                )
            }
            return ParsedTracePayload.MalformedJson(err.message ?: "Invalid JSON")
        }
        if (root.has("error_code") || root.has("error")) {
            val errMsg = buildString {
                if (root.has("error_code")) append("code=").append(root.opt("error_code")).append(' ')
                append(root.optString("error", root.optString("status", "Valhalla error")))
            }.trim().take(220)
            return ParsedTracePayload.ValhallaError(
                reason = errMsg,
                isUnsupportedExtendedAttribute = looksLikeExtendedAttributeError(errMsg)
            )
        }
        val edgesArr = root.optJSONArray("edges")
            ?: return ParsedTracePayload.MalformedJson("Missing edges array in trace_attributes response")
        if (edgesArr.length() == 0) {
            return ParsedTracePayload.MalformedJson("Empty edges array in trace_attributes response")
        }

        val parsed = ArrayList<TraceGeometryAligner.ParsedTraceEdge>(edgesArr.length())
        var maxEnd = -1
        var invalidCount = 0

        for (i in 0 until edgesArr.length()) {
            val edge = edgesArr.optJSONObject(i)
            if (edge == null) {
                invalidCount++
                continue
            }
            if (!edge.has("begin_shape_index") || !edge.has("end_shape_index") ||
                edge.isNull("begin_shape_index") || edge.isNull("end_shape_index")
            ) {
                invalidCount++
                continue
            }
            val beginRaw = edge.optInt("begin_shape_index", -1)
            val endRaw = edge.optInt("end_shape_index", -1)
            if (beginRaw < 0 || endRaw < beginRaw) {
                invalidCount++
                continue
            }
            if (endRaw > maxEnd) maxEnd = endRaw
            parsed.add(parseEdgeObject(edge, beginRaw, endRaw))
        }

        if (parsed.isEmpty() || invalidCount > 0) {
            return ParsedTracePayload.MalformedJson(
                "Malformed edge shape indices (valid=${parsed.size}, invalid=$invalidCount)"
            )
        }

        val matchedShape = root.optString("shape", "").trim().takeIf { it.isNotEmpty() }
        return ParsedTracePayload.ValidEdges(
            edges = parsed,
            matchedPolyline6 = matchedShape,
            maxEndShapeIndex = maxEnd
        )
    }

    fun parseTraceAttributes(
        traceJson: String,
        shapeSize: Int
    ): ValhallaResponseParser.TraceAttributesData {
        if (traceJson.isBlank() || shapeSize <= 0) {
            return ValhallaResponseParser.TraceAttributesData(emptyMap(), emptyMap(), emptyList())
        }
        val root = JSONObject(traceJson)
        if (root.has("error_code") || root.has("error")) {
            return ValhallaResponseParser.TraceAttributesData(emptyMap(), emptyMap(), emptyList())
        }
        val edgesArr = root.optJSONArray("edges")
            ?: return ValhallaResponseParser.TraceAttributesData(emptyMap(), emptyMap(), emptyList())
        val lastIdx = shapeSize - 1
        val parsedEdges = ArrayList<TraceGeometryAligner.ParsedTraceEdge>(edgesArr.length())
        for (i in 0 until edgesArr.length()) {
            val edge = edgesArr.optJSONObject(i) ?: continue
            val beginRaw = edge.optInt("begin_shape_index", -1)
            val endRaw = edge.optInt("end_shape_index", -1)
            if (beginRaw < 0 || endRaw < beginRaw) continue
            val beginIdx = beginRaw.coerceIn(0, lastIdx)
            val endIdx = endRaw.coerceIn(beginIdx, lastIdx)
            parsedEdges.add(parseEdgeObject(edge, beginIdx, endIdx))
        }
        val identityGroups = List(shapeSize) { intArrayOf(it) }
        return TraceGeometryAligner.buildAlignedTraceData(parsedEdges, identityGroups, shapeSize)
    }

    private fun parseEdgeObject(
        edge: JSONObject,
        beginIdx: Int,
        endIdx: Int
    ): TraceGeometryAligner.ParsedTraceEdge {
        val speedKph = if (edge.has("speed_limit") && !edge.isNull("speed_limit")) {
            edge.optDouble("speed_limit", 0.0)
        } else 0.0
        val speedMph = if (speedKph > 0.0 && speedKph < 250.0) {
            (speedKph * 0.621371).roundToInt().coerceIn(5, 85)
        } else null

        val expectedKph = optFiniteDouble(edge, "speed")
        val edgeSpeedMps = if (expectedKph != null && expectedKph > 1.0 && expectedKph < 250.0) {
            expectedKph / 3.6
        } else null

        val laneCount = if (edge.has("lane_count") && !edge.isNull("lane_count")) {
            edge.optInt("lane_count", 0).takeIf { it > 0 }
        } else null

        val wayId = if (edge.has("way_id") && !edge.isNull("way_id")) {
            edge.optLong("way_id", 0L).takeIf { it > 0L }
        } else null

        val traversability = edge.optString("traversability", "").trim().lowercase()
        val isOneWay = when (traversability) {
            "forward", "backward" -> true
            "both" -> false
            else -> null
        }

        val edgeUse = edge.optString("use", "").trim().lowercase().takeIf { it.isNotEmpty() }
        val isRampStart = edgeUse == "ramp" || edgeUse == "turn_channel"
        val roadClass = edge.optString("road_class", "").trim().lowercase().takeIf { it.isNotEmpty() }
        val surface = edge.optString("surface", "").trim().lowercase().takeIf { it.isNotEmpty() }
        val explicitUnpaved = if (edge.has("unpaved") && !edge.isNull("unpaved")) {
            edge.optBoolean("unpaved", false)
        } else null
        val inferredUnpaved = explicitUnpaved ?: isUnpavedSurface(surface.orEmpty())

        val endNode = edge.optJSONObject("end_node")
        val hasSignal = endNode?.optBoolean("traffic_signal", false) == true
        val intersecting = endNode?.optJSONArray("intersecting_edges")
        val hasJunction = intersecting != null && intersecting.length() > 0

        return TraceGeometryAligner.ParsedTraceEdge(
            beginShapeIndex = beginIdx,
            endShapeIndex = endIdx,
            speedLimitMph = speedMph,
            edgeSpeedMps = edgeSpeedMps,
            laneCount = laneCount,
            wayId = wayId,
            isOneWay = isOneWay,
            edgeUse = edgeUse,
            isRampStart = isRampStart,
            roadClass = roadClass,
            surface = surface,
            isUnpaved = inferredUnpaved,
            hasTrafficSignalAtEnd = hasSignal,
            hasJunctionAtEnd = hasJunction,
            maxUpwardGrade = optFiniteDouble(edge, "max_upward_grade"),
            maxDownwardGrade = optFiniteDouble(edge, "max_downward_grade"),
            weightedGrade = optFiniteDouble(edge, "weighted_grade")
        )
    }

    private fun looksLikeExtendedAttributeError(msg: String): Boolean {
        val lower = msg.lowercase()
        return lower.contains("edge.surface") ||
            lower.contains("edge.unpaved") ||
            lower.contains("node.traffic_signal") ||
            lower.contains("node.intersecting_edges") ||
            lower.contains("invalid filter") ||
            lower.contains("unknown attribute") ||
            lower.contains("unsupported attribute") ||
            lower.contains("filter attribute")
    }

    private fun isUnpavedSurface(surface: String): Boolean? = when (surface) {
        "" -> null
        "paved_smooth", "paved", "paved_rough", "asphalt", "concrete", "paved_low_grade" -> false
        "compacted", "dirt", "gravel", "path", "impassable", "unpaved", "sand", "ground", "mud", "grass", "earth" -> true
        else -> null
    }

    private fun optFiniteDouble(obj: JSONObject, key: String): Double? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val v = obj.optDouble(key, Double.NaN)
        return if (v.isFinite()) v else null
    }

    fun enrichRouteWithTraceAttributes(route: OfflineRoute, traceJson: String): OfflineRoute {
        if (route.shape.isEmpty() || traceJson.isBlank()) return route
        val traceData = runCatching { parseTraceAttributes(traceJson, route.shape.size) }.getOrNull()
            ?: return route
        return applyTraceDataToRoute(route, traceData).first
    }

    /**
     * Applies pre-aligned [traceData] onto [route], returning `(updatedRoute, hadApplicableAttributes)`.
     */
    fun applyTraceDataToRoute(
        route: OfflineRoute,
        traceData: ValhallaResponseParser.TraceAttributesData
    ): Pair<OfflineRoute, Boolean> {
        val existingGradeIds = route.roadAlerts
            .filter { it.kind == RoadAlertKind.STEEP_GRADE }
            .map { it.id }
            .toSet()
        val steepGradeAlerts = SteepGradeEvaluator
            .detectSteepGradeAlerts(route.shape, traceData.gradeSpans)
            .filterNot { it.id in existingGradeIds }

        // M2: For WALK and BIKE, never attach speed limits or speed-drop alerts
        if (route.travelMode != TravelMode.DRIVE) {
            return if (steepGradeAlerts.isEmpty()) {
                route to false
            } else {
                route.copy(roadAlerts = route.roadAlerts + steepGradeAlerts) to true
            }
        }

        val hasAnyDriveAttr = traceData.speedLimitsByShapeIndex.isNotEmpty() ||
            traceData.laneCountsByShapeIndex.isNotEmpty() ||
            traceData.wayIdsByShapeIndex.isNotEmpty() ||
            traceData.oneWayByShapeIndex.isNotEmpty() ||
            traceData.rampStartShapeIndices.isNotEmpty() ||
            traceData.roadClassByShapeIndex.isNotEmpty() ||
            traceData.edgeSpeedMpsByShapeIndex.isNotEmpty() ||
            traceData.unpavedByShapeIndex.isNotEmpty() ||
            traceData.surfaceByShapeIndex.isNotEmpty() ||
            traceData.trafficSignalShapeIndices.isNotEmpty() ||
            traceData.junctionShapeIndices.isNotEmpty() ||
            traceData.edgeUseByShapeIndex.isNotEmpty() ||
            steepGradeAlerts.isNotEmpty()

        if (!hasAnyDriveAttr) return route to false

        val mergedSpeedLimits = LinkedHashMap<Int, Int>(
            route.speedLimitsByShapeIndex.size + traceData.speedLimitsByShapeIndex.size
        ).apply {
            putAll(route.speedLimitsByShapeIndex)
            putAll(traceData.speedLimitsByShapeIndex)
        }
        val mergedOneWay = LinkedHashMap<Int, Boolean>(
            route.oneWayByShapeIndex.size + traceData.oneWayByShapeIndex.size
        ).apply {
            putAll(route.oneWayByShapeIndex)
            putAll(traceData.oneWayByShapeIndex)
        }
        val mergedEdgeLaneCounts = LinkedHashMap<Int, Int>(
            route.edgeLaneCountsByShapeIndex.size + traceData.laneCountsByShapeIndex.size
        ).apply {
            putAll(route.edgeLaneCountsByShapeIndex)
            putAll(traceData.laneCountsByShapeIndex)
        }
        val mergedEdgeWayIds = LinkedHashMap<Int, Long>(
            route.edgeWayIdsByShapeIndex.size + traceData.wayIdsByShapeIndex.size
        ).apply {
            putAll(route.edgeWayIdsByShapeIndex)
            putAll(traceData.wayIdsByShapeIndex)
        }
        val mergedRoadClasses = LinkedHashMap<Int, String>(
            route.roadClassByShapeIndex.size + traceData.roadClassByShapeIndex.size
        ).apply {
            putAll(route.roadClassByShapeIndex)
            putAll(traceData.roadClassByShapeIndex)
        }
        val mergedEdgeSpeeds = LinkedHashMap<Int, Double>(
            route.edgeSpeedMpsByShapeIndex.size + traceData.edgeSpeedMpsByShapeIndex.size
        ).apply {
            putAll(route.edgeSpeedMpsByShapeIndex)
            putAll(traceData.edgeSpeedMpsByShapeIndex)
        }

        val updatedManeuvers = route.maneuvers.map { maneuver ->
            val edgeSpeedMph = mergedSpeedLimits[maneuver.beginShapeIndex]
            val edgeLaneCount = traceData.laneCountsByShapeIndex[maneuver.beginShapeIndex] ?: 0
            val finalLaneCount = maxOf(maneuver.laneCount, edgeLaneCount, maneuver.lanes.size)
            val finalSpeedMph = maneuver.speedLimitMph ?: edgeSpeedMph
            val verifiedGeometry = hasVerifiedApproachLaneGeometry(
                shape = route.shape,
                maneuver = maneuver,
                oneWayByShapeIndex = mergedOneWay,
                edgeLaneCountsByShapeIndex = mergedEdgeLaneCounts
            )
            val goreIdx = ExitGoreTimingHelper.resolveGoreShapeIndex(
                shape = route.shape,
                maneuver = maneuver,
                rampStartShapeIndices = traceData.rampStartShapeIndices
            )
            maneuver.copy(
                speedLimitMph = finalSpeedMph,
                laneCount = finalLaneCount,
                isMultiLaneRoad = maneuver.isMultiLaneRoad ||
                    finalLaneCount >= 2 ||
                    (finalSpeedMph != null && finalSpeedMph >= 35),
                hasRoadLaneGeometry = maneuver.hasRoadLaneGeometry || verifiedGeometry,
                goreShapeIndex = goreIdx
            )
        }

        val existingDropIds = route.roadAlerts
            .filter { it.kind == RoadAlertKind.SPEED_LIMIT_DROP }
            .map { it.id }
            .toSet()
        val extraAlerts = mutableListOf<AheadAlert>()
        extraAlerts.addAll(steepGradeAlerts)
        var prevSpeed: Int? = null
        for (m in updatedManeuvers) {
            val curSpeed = m.speedLimitMph
            if (curSpeed != null) {
                val dropId = "speed_drop_${m.index}"
                if (prevSpeed != null && (prevSpeed - curSpeed) >= 15 && dropId !in existingDropIds) {
                    val faSpeed = BilingualFormatter.formatNumber(curSpeed, AppLanguage.PERSIAN)
                    extraAlerts.add(
                        AheadAlert(
                            id = dropId,
                            kind = RoadAlertKind.SPEED_LIMIT_DROP,
                            lat = m.lat,
                            lon = m.lon,
                            distanceMeters = 0.0,
                            titleEn = "Speed limit drops to $curSpeed ahead",
                            titleFa = "سرعت مجاز جلوتر به $faSpeed مایل کاهش پیدا می‌کند",
                            newSpeedLimitMph = curSpeed
                        )
                    )
                }
                prevSpeed = curSpeed
            }
        }

        val routeHasVerifiedGeometry = route.hasRoadLaneGeometry || updatedManeuvers.any { it.hasRoadLaneGeometry }

        val updated = route.copy(
            maneuvers = updatedManeuvers,
            speedLimitsByShapeIndex = mergedSpeedLimits,
            oneWayByShapeIndex = mergedOneWay,
            edgeLaneCountsByShapeIndex = mergedEdgeLaneCounts,
            edgeWayIdsByShapeIndex = mergedEdgeWayIds,
            roadClassByShapeIndex = mergedRoadClasses,
            edgeSpeedMpsByShapeIndex = mergedEdgeSpeeds,
            unpavedByShapeIndex = route.unpavedByShapeIndex + traceData.unpavedByShapeIndex,
            surfaceByShapeIndex = route.surfaceByShapeIndex + traceData.surfaceByShapeIndex,
            valhallaTrafficSignalShapeIndices = route.valhallaTrafficSignalShapeIndices + traceData.trafficSignalShapeIndices,
            junctionShapeIndices = route.junctionShapeIndices + traceData.junctionShapeIndices,
            edgeUseByShapeIndex = route.edgeUseByShapeIndex + traceData.edgeUseByShapeIndex,
            roadAlerts = if (extraAlerts.isEmpty()) route.roadAlerts else route.roadAlerts + extraAlerts,
            hasRoadLaneGeometry = routeHasVerifiedGeometry
        )
        return updated to true
    }

    private fun hasVerifiedApproachLaneGeometry(
        shape: List<LatLon>,
        maneuver: RouteManeuver,
        oneWayByShapeIndex: Map<Int, Boolean>,
        edgeLaneCountsByShapeIndex: Map<Int, Int>
    ): Boolean {
        if (shape.size < 2 || maneuver.lanes.size < 2) return false
        val pivotIdx = maneuver.beginShapeIndex.coerceIn(0, shape.lastIndex)
        if (pivotIdx <= 0) return false
        val lookbackStart = (pivotIdx - 1).coerceAtLeast(0)
        val lookbackMin = (lookbackStart - 12).coerceAtLeast(0)
        var approachOneWay: Boolean? = null
        var approachEdgeLanes: Int? = null
        for (i in lookbackStart downTo lookbackMin) {
            if (approachOneWay == null) approachOneWay = oneWayByShapeIndex[i]
            if (approachEdgeLanes == null) approachEdgeLanes = edgeLaneCountsByShapeIndex[i]?.takeIf { it > 0 }
            if (approachOneWay != null && approachEdgeLanes != null) break
        }
        if (approachOneWay == null) approachOneWay = oneWayByShapeIndex[pivotIdx]
        if (approachEdgeLanes == null) approachEdgeLanes = edgeLaneCountsByShapeIndex[pivotIdx]?.takeIf { it > 0 }
        if (approachOneWay == null || approachEdgeLanes == null) return false
        if (abs(approachEdgeLanes - maneuver.lanes.size) > 1) return false
        var approachMeters = 0.0
        var i = pivotIdx
        while (i > 0 && approachMeters < 10.0) {
            approachMeters += OfflinePlaceSearchEngine.haversineMeters(
                shape[i].lat, shape[i].lon, shape[i - 1].lat, shape[i - 1].lon
            )
            i--
        }
        return approachMeters >= 10.0
    }
}

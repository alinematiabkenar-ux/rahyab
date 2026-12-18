package com.example.navigation

import com.example.data.packs.AdvancedExitMatcher
import com.example.data.packs.AdvancedRoadDataMatcher
import com.example.data.packs.AdvancedRoadDataReader
import com.example.data.packs.AdvancedRoadSegmentRecord
import com.example.data.packs.AdvancedRoadSignalRecord
import com.example.data.packs.ExtrasDbReader
import com.example.data.packs.OsmLaneRepository
import com.example.data.search.RoadHazardPoint

/**
 * Enriches routes and runtime navigation lookups using optional installed
 * Advanced Road Data SQLite packs.
 *
 * Uses per-maneuver R*Tree lookups for exits/lanes and windowed corridor chunks
 * for speed limits & traffic signals so long routes NEVER silently drop later exits,
 * lanes, speed limits, or signals due to route-wide LIMIT truncation.
 */
object AdvancedRoadRouteEnricher {

    private const val EXIT_MANEUVER_PAD_LAT = 0.0022
    private const val EXIT_MANEUVER_PAD_LON = 0.0030
    private const val LANE_MANEUVER_PAD_DEG = 0.0012
    private const val CORRIDOR_WINDOW_STEP_DEG = 0.14
    private const val CORRIDOR_WINDOW_PAD_DEG = 0.012
    private const val SIGNAL_WINDOW_PAD_DEG = 0.03

    fun enrichRouteExitsAndSpeedLimits(
        route: OfflineRoute,
        reader: AdvancedRoadDataReader?
    ): OfflineRoute {
        if (reader == null || !reader.hasAnyValidPack() || route.shape.size < 2) return route

        val updatedManeuvers = if (route.maneuvers.isNotEmpty()) {
            var mChanged = false
            val mapped = route.maneuvers.map { m ->
                var cur = m
                if (OsmLaneRepository.isExitOrForkManeuver(cur.type)) {
                    cur = enrichSingleExitManeuver(route, cur, reader)
                }
                if (route.travelMode == TravelMode.DRIVE) {
                    cur = enrichSingleManeuverLanes(route, cur, reader)
                }
                if (cur !== m) mChanged = true
                cur
            }
            if (mChanged) mapped else route.maneuvers
        } else {
            route.maneuvers
        }

        val updatedSpeeds = if (route.travelMode == TravelMode.DRIVE) {
            fillMissingSpeedLimits(route, reader)
        } else {
            route.speedLimitsByShapeIndex
        }

        return if (updatedManeuvers !== route.maneuvers || updatedSpeeds !== route.speedLimitsByShapeIndex) {
            route.copy(maneuvers = updatedManeuvers, speedLimitsByShapeIndex = updatedSpeeds)
        } else {
            route
        }
    }

    private fun enrichSingleExitManeuver(
        route: OfflineRoute,
        m: RouteManeuver,
        reader: AdvancedRoadDataReader
    ): RouteManeuver {
        val existing = m.signpost
        val needNumber = existing?.exitNumbers.isNullOrEmpty()
        val needBranch = existing?.exitBranches.isNullOrEmpty()
        val needName = existing?.exitNames.isNullOrEmpty()
        if (!needNumber && !needBranch && !needName) return m

        // Per-maneuver R*Tree query ensures long routes with 100+ exits never truncate later exits
        val exits = runCatching {
            reader.queryExitsInBounds(
                m.lat - EXIT_MANEUVER_PAD_LAT,
                m.lat + EXIT_MANEUVER_PAD_LAT,
                m.lon - EXIT_MANEUVER_PAD_LON,
                m.lon + EXIT_MANEUVER_PAD_LON,
                limitPerPack = 64
            )
        }.getOrDefault(emptyList())
        val osmExitNodes = runCatching {
            reader.queryOsmExitNodesInBounds(
                m.lat - EXIT_MANEUVER_PAD_LAT,
                m.lat + EXIT_MANEUVER_PAD_LAT,
                m.lon - EXIT_MANEUVER_PAD_LON,
                m.lon + EXIT_MANEUVER_PAD_LON,
                limitPerPack = 32
            )
        }.getOrDefault(emptyList())
        if (exits.isEmpty() && osmExitNodes.isEmpty()) return m

        val approachBrg = OsmLaneTagParser.computeApproachBearingDegrees(route, m)?.toFloat()
        val outgoingBrg = computeOutgoingBearing(route, m)
        val ident = m.streetNames.firstOrNull() ?: existing?.exitBranches?.firstOrNull()
        val destHint = existing?.exitTowards?.firstOrNull()
            ?: existing?.exitNames?.firstOrNull()
            ?: m.instructionEn.takeIf { it.isNotBlank() }
        val match = AdvancedExitMatcher.matchBestExit(
            maneuverLat = m.lat,
            maneuverLon = m.lon,
            maneuverType = m.type,
            approachBearingDeg = approachBrg,
            outgoingBearingDeg = outgoingBrg,
            routeRoadIdentifier = ident,
            destinationHint = destHint,
            exitRecords = exits,
            osmExitNodes = osmExitNodes
        ) ?: return m

        val exitNums = if (needNumber && !match.exitNumber.isNullOrBlank()) {
            listOf(match.exitNumber)
        } else {
            existing?.exitNumbers.orEmpty()
        }
        val exitBranches = if (needBranch && !match.highwayNumber.isNullOrBlank()) {
            listOf(match.highwayNumber)
        } else {
            existing?.exitBranches.orEmpty()
        }
        val exitNames = if (needName && !match.connectionName.isNullOrBlank()) {
            listOf(match.connectionName)
        } else {
            existing?.exitNames.orEmpty()
        }
        val merged = HighwaySignpost(
            exitNumbers = exitNums,
            exitBranches = exitBranches,
            exitTowards = existing?.exitTowards.orEmpty(),
            exitNames = exitNames
        )
        return if (merged != existing && merged.hasContent) {
            val updatedSource = when {
                existing?.hasContent == true -> ExitInfoSource.BOTH
                match.datasetId.startsWith("osm") -> ExitInfoSource.OSM
                else -> m.exitInfoSource
            }
            m.copy(signpost = merged, exitInfoSource = updatedSource)
        } else {
            m
        }
    }

    private fun enrichSingleManeuverLanes(
        route: OfflineRoute,
        m: RouteManeuver,
        reader: AdvancedRoadDataReader
    ): RouteManeuver {
        if (m.type == ManeuverType.DEPART || m.type == ManeuverType.ARRIVE) return m
        val pivot = m.beginShapeIndex.coerceIn(0, route.shape.lastIndex)
        if (pivot <= 0) return m
        // Probe the approach point ~20 m before the maneuver vertex
        val approachPt = route.shape[(pivot - 1).coerceAtLeast(0)]
        val wayCandidates = runCatching {
            reader.queryOsmLaneWaysNear(approachPt.lat, approachPt.lon, padDeg = LANE_MANEUVER_PAD_DEG, limitPerPack = 48)
        }.getOrDefault(emptyList())
        if (wayCandidates.isEmpty()) return m

        val approachBrg = OsmLaneTagParser.computeApproachBearingDegrees(route, m)
        val isRamp = route.edgeUseByShapeIndex[(pivot - 1).coerceAtLeast(0)]?.contains("ramp", ignoreCase = true)
        val ident = m.streetNames.firstOrNull()
        val matched = AdvancedLaneEnricher.matchApproachOsmLaneWay(
            approachLat = approachPt.lat,
            approachLon = approachPt.lon,
            approachBearingDeg = approachBrg?.toFloat(),
            isRouteRamp = isRamp,
            routeRoadIdentifier = ident,
            candidates = wayCandidates
        ) ?: return m
        return AdvancedLaneEnricher.enrichManeuverLanes(m, matched, approachBrg)
    }

    private fun computeOutgoingBearing(route: OfflineRoute, m: RouteManeuver): Float? {
        val idx = m.beginShapeIndex.coerceIn(0, route.shape.lastIndex)
        val a = route.shape.getOrNull(idx) ?: return null
        val b = route.shape.getOrNull(idx + 1) ?: return null
        return ValhallaResponseParser.bearingDegrees(a, b).toFloat()
    }

    private fun fillMissingSpeedLimits(
        route: OfflineRoute,
        reader: AdvancedRoadDataReader
    ): Map<Int, Int> {
        val windows = buildRouteWindows(route.shape, CORRIDOR_WINDOW_STEP_DEG, CORRIDOR_WINDOW_PAD_DEG)
        val segsByKey = LinkedHashMap<String, AdvancedRoadSegmentRecord>()
        for (w in windows) {
            val batch = runCatching {
                reader.queryRoadSegmentsInBounds(w.minLat, w.maxLat, w.minLon, w.maxLon, limitPerPack = 2500)
            }.getOrDefault(emptyList())
            for (seg in batch) {
                if (seg.speedLimitMph != null) {
                    segsByKey["${seg.datasetId}:${seg.id}"] = seg
                }
            }
        }
        val segments = segsByKey.values.toList()
        if (segments.isEmpty()) return route.speedLimitsByShapeIndex

        val out = LinkedHashMap(route.speedLimitsByShapeIndex)
        var addedAny = false
        val maneuverStreetByShape = buildShapeStreetLookup(route)

        for (i in 0 until route.shape.lastIndex) {
            if (out.containsKey(i)) continue
            val a = route.shape[i]
            val b = route.shape[i + 1]
            val midLat = (a.lat + b.lat) * 0.5
            val midLon = (a.lon + b.lon) * 0.5
            val pad = 0.00045
            val localCandidates = segments.filter { seg ->
                seg.minLat <= midLat + pad && seg.maxLat >= midLat - pad &&
                    seg.minLon <= midLon + pad && seg.maxLon >= midLon - pad
            }
            if (localCandidates.isEmpty()) continue
            val brg = ValhallaResponseParser.bearingDegrees(a, b).toFloat()
            val edgeUse = route.edgeUseByShapeIndex[i]
            val isRamp = edgeUse?.contains("ramp", ignoreCase = true)
            val street = maneuverStreetByShape[i]
            val match = AdvancedRoadDataMatcher.matchSpeedLimitMph(
                lat = midLat,
                lon = midLon,
                bearingDeg = brg,
                routeRoadIdentifier = street,
                isRouteRamp = isRamp,
                candidates = localCandidates
            )
            if (match != null) {
                out[i] = match.speedLimitMph
                addedAny = true
            }
        }
        return if (addedAny) out else route.speedLimitsByShapeIndex
    }

    private data class GeoWindow(val minLat: Double, val maxLat: Double, val minLon: Double, val maxLon: Double)

    private fun buildRouteWindows(shape: List<LatLon>, maxSpanDeg: Double, padDeg: Double): List<GeoWindow> {
        if (shape.isEmpty()) return emptyList()
        val out = mutableListOf<GeoWindow>()
        var minLat = shape[0].lat
        var maxLat = shape[0].lat
        var minLon = shape[0].lon
        var maxLon = shape[0].lon
        for (i in 1 until shape.size) {
            val p = shape[i]
            val nMinLat = minOf(minLat, p.lat)
            val nMaxLat = maxOf(maxLat, p.lat)
            val nMinLon = minOf(minLon, p.lon)
            val nMaxLon = maxOf(maxLon, p.lon)
            if ((nMaxLat - nMinLat) > maxSpanDeg || (nMaxLon - nMinLon) > maxSpanDeg) {
                out.add(GeoWindow(minLat - padDeg, maxLat + padDeg, minLon - padDeg, maxLon + padDeg))
                minLat = p.lat
                maxLat = p.lat
                minLon = p.lon
                maxLon = p.lon
            } else {
                minLat = nMinLat
                maxLat = nMaxLat
                minLon = nMinLon
                maxLon = nMaxLon
            }
        }
        out.add(GeoWindow(minLat - padDeg, maxLat + padDeg, minLon - padDeg, maxLon + padDeg))
        return out
    }

    private fun buildShapeStreetLookup(route: OfflineRoute): Map<Int, String> {
        if (route.maneuvers.isEmpty()) return emptyMap()
        val map = HashMap<Int, String>(route.shape.size)
        for (m in route.maneuvers) {
            val street = m.streetNames.firstOrNull { it.isNotBlank() } ?: continue
            val start = m.beginShapeIndex.coerceIn(0, route.shape.lastIndex)
            val end = m.endShapeIndex.coerceIn(start, route.shape.lastIndex)
            for (idx in start..end) {
                map[idx] = street
            }
        }
        return map
    }

    fun loadCorridorSignals(
        route: OfflineRoute,
        existingHazards: List<RoadHazardPoint>,
        reader: AdvancedRoadDataReader?
    ): List<RoadHazardPoint> {
        if (reader == null || !reader.hasAnyValidPack() || route.shape.isEmpty()) return emptyList()
        val windows = buildRouteWindows(route.shape, CORRIDOR_WINDOW_STEP_DEG, SIGNAL_WINDOW_PAD_DEG)
        val rawByKey = LinkedHashMap<String, AdvancedRoadSignalRecord>()
        for (w in windows) {
            val batch = runCatching {
                reader.queryTrafficSignalsInBounds(w.minLat, w.maxLat, w.minLon, w.maxLon, limitPerPack = 1500)
            }.getOrDefault(emptyList())
            for (sig in batch) {
                rawByKey["${sig.datasetId}:${sig.id}"] = sig
            }
        }
        return AdvancedRoadDataMatcher.toDeduplicatedSignalHazards(rawByKey.values.toList(), existingHazards)
    }

    fun lookupFallbackSpeedMph(
        reader: AdvancedRoadDataReader?,
        extrasDbReader: ExtrasDbReader?,
        lat: Double,
        lon: Double,
        headingDegrees: Float?,
        routeRoadIdentifier: String? = null,
        isRouteRamp: Boolean? = null
    ): Int? {
        if (reader != null && reader.hasAnyValidPack()) {
            val candidates: List<AdvancedRoadSegmentRecord> = runCatching {
                reader.queryRoadSegmentsNear(lat, lon)
            }.getOrDefault(emptyList())
            val advMatch = AdvancedRoadDataMatcher.matchSpeedLimitMph(
                lat = lat,
                lon = lon,
                bearingDeg = headingDegrees,
                routeRoadIdentifier = routeRoadIdentifier,
                isRouteRamp = isRouteRamp,
                candidates = candidates
            )
            if (advMatch != null) return advMatch.speedLimitMph
        }
        return extrasDbReader?.lookupHpmsSpeedLimitMph(lat, lon, headingDegrees)
    }
}

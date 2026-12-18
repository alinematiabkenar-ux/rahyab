package com.example.navigation

import com.example.data.packs.AdvancedRoadDataMatcher
import com.example.data.packs.AdvancedRoadDataReader
import com.example.data.packs.AdvancedRoadSegmentRecord
import com.example.data.packs.ExtrasDbReader
import com.example.data.packs.OsmLaneRepository
import com.example.data.search.RoadHazardPoint
import kotlin.math.abs

/**
 * Enriches routes and runtime navigation lookups using optional installed
 * Advanced Road Data SQLite packs. Completely non-blocking (IO/Default only)
 * and safely no-ops when no optional pack is installed.
 */
object AdvancedRoadRouteEnricher {

    fun enrichRouteExitsAndSpeedLimits(
        route: OfflineRoute,
        reader: AdvancedRoadDataReader?
    ): OfflineRoute {
        if (reader == null || !reader.hasAnyValidPack() || route.shape.size < 2) return route
        val minLat = route.shape.minOf { it.lat } - 0.005
        val maxLat = route.shape.maxOf { it.lat } + 0.005
        val minLon = route.shape.minOf { it.lon } - 0.006
        val maxLon = route.shape.maxOf { it.lon } + 0.006

        val exits = runCatching { reader.queryExitsInBounds(minLat, maxLat, minLon, maxLon, limitPerPack = 600) }
            .getOrDefault(emptyList())
        val updatedManeuvers = if (exits.isNotEmpty() && route.maneuvers.isNotEmpty()) {
            var mChanged = false
            val mapped = route.maneuvers.map { m ->
                if (!OsmLaneRepository.isExitOrForkManeuver(m.type)) return@map m
                val existing = m.signpost
                val needNumber = existing?.exitNumbers.isNullOrEmpty()
                val needBranch = existing?.exitBranches.isNullOrEmpty()
                val needName = existing?.exitNames.isNullOrEmpty()
                if (!needNumber && !needBranch && !needName) return@map m

                val brg = OsmLaneTagParser.computeApproachBearingDegrees(route, m)?.toFloat()
                val ident = m.streetNames.firstOrNull() ?: existing?.exitBranches?.firstOrNull()
                val match = AdvancedRoadDataMatcher.matchBestExitForManeuver(
                    lat = m.lat, lon = m.lon, approachBearingDeg = brg, routeRoadIdentifier = ident, candidates = exits
                ) ?: return@map m

                val exitNums = if (needNumber && !match.exitNumber.isNullOrBlank()) listOf(match.exitNumber) else existing?.exitNumbers.orEmpty()
                val exitBranches = if (needBranch && !match.highwayNumber.isNullOrBlank()) listOf(match.highwayNumber) else existing?.exitBranches.orEmpty()
                val exitNames = if (needName && !match.connectionName.isNullOrBlank()) listOf(match.connectionName) else existing?.exitNames.orEmpty()
                val merged = HighwaySignpost(
                    exitNumbers = exitNums,
                    exitBranches = exitBranches,
                    exitTowards = existing?.exitTowards.orEmpty(),
                    exitNames = exitNames
                )
                if (merged != existing && merged.hasContent) {
                    mChanged = true
                    m.copy(signpost = merged)
                } else {
                    m
                }
            }
            if (mChanged) mapped else route.maneuvers
        } else {
            route.maneuvers
        }

        // Fill only missing OSM shape-point speed limits for DRIVE routes using strict geometry/bearing match
        val updatedSpeeds = if (route.travelMode == TravelMode.DRIVE) {
            fillMissingSpeedLimits(route, reader, minLat, maxLat, minLon, maxLon)
        } else {
            route.speedLimitsByShapeIndex
        }

        return if (updatedManeuvers !== route.maneuvers || updatedSpeeds !== route.speedLimitsByShapeIndex) {
            route.copy(maneuvers = updatedManeuvers, speedLimitsByShapeIndex = updatedSpeeds)
        } else {
            route
        }
    }

    private fun fillMissingSpeedLimits(
        route: OfflineRoute,
        reader: AdvancedRoadDataReader,
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double
    ): Map<Int, Int> {
        val segments = runCatching {
            reader.queryRoadSegmentsInBounds(minLat, maxLat, minLon, maxLon, limitPerPack = 4000)
        }.getOrDefault(emptyList()).filter { it.speedLimitMph != null }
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
        val minLat = route.shape.minOf { it.lat } - 0.05
        val maxLat = route.shape.maxOf { it.lat } + 0.05
        val minLon = route.shape.minOf { it.lon } - 0.05
        val maxLon = route.shape.maxOf { it.lon } + 0.05
        val raw = runCatching {
            reader.queryTrafficSignalsInBounds(minLat, maxLat, minLon, maxLon, limitPerPack = 2000)
        }.getOrDefault(emptyList())
        return AdvancedRoadDataMatcher.toDeduplicatedSignalHazards(raw, existingHazards)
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

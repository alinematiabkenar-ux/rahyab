package com.example.navigation

import com.example.data.packs.AdvancedRoadDataMatcher
import com.example.data.packs.AdvancedRoadDataReader
import com.example.data.packs.AdvancedRoadSegmentRecord
import com.example.data.packs.AdvancedRoadSignalRecord
import com.example.data.packs.ExtrasDbReader
import com.example.data.search.RoadHazardPoint

/**
 * Windowed corridor enrichment helpers for speed limits and traffic signals from optional
 * Advanced Road Data packs, extracted from [AdvancedRoadRouteEnricher] to keep file sizes small.
 */
internal object AdvancedRoadCorridorEnricher {

    private const val CORRIDOR_WINDOW_STEP_DEG = 0.14
    private const val CORRIDOR_WINDOW_PAD_DEG = 0.012
    private const val SIGNAL_WINDOW_PAD_DEG = 0.03

    fun fillMissingSpeedLimits(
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
                if (seg.speedLimitMph != null) segsByKey["${seg.datasetId}:${seg.id}"] = seg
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
            val isRamp = route.edgeUseByShapeIndex[i]?.contains("ramp", ignoreCase = true)
            val match = AdvancedRoadDataMatcher.matchSpeedLimitMph(
                lat = midLat, lon = midLon, bearingDeg = brg,
                routeRoadIdentifier = maneuverStreetByShape[i], isRouteRamp = isRamp,
                candidates = localCandidates
            )
            if (match != null) {
                out[i] = match.speedLimitMph
                addedAny = true
            }
        }
        return if (addedAny) out else route.speedLimitsByShapeIndex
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
            for (sig in batch) rawByKey["${sig.datasetId}:${sig.id}"] = sig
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
            val candidates = runCatching { reader.queryRoadSegmentsNear(lat, lon) }.getOrDefault(emptyList())
            val advMatch = AdvancedRoadDataMatcher.matchSpeedLimitMph(
                lat = lat, lon = lon, bearingDeg = headingDegrees,
                routeRoadIdentifier = routeRoadIdentifier, isRouteRamp = isRouteRamp,
                candidates = candidates
            )
            if (advMatch != null) return advMatch.speedLimitMph
        }
        return extrasDbReader?.lookupHpmsSpeedLimitMph(lat, lon, headingDegrees)
    }

    private data class GeoWindow(val minLat: Double, val maxLat: Double, val minLon: Double, val maxLon: Double)

    private fun buildRouteWindows(shape: List<LatLon>, maxSpanDeg: Double, padDeg: Double): List<GeoWindow> {
        if (shape.isEmpty()) return emptyList()
        val out = mutableListOf<GeoWindow>()
        var minLat = shape[0].lat; var maxLat = shape[0].lat
        var minLon = shape[0].lon; var maxLon = shape[0].lon
        for (i in 1 until shape.size) {
            val p = shape[i]
            val nMinLat = minOf(minLat, p.lat); val nMaxLat = maxOf(maxLat, p.lat)
            val nMinLon = minOf(minLon, p.lon); val nMaxLon = maxOf(maxLon, p.lon)
            if ((nMaxLat - nMinLat) > maxSpanDeg || (nMaxLon - nMinLon) > maxSpanDeg) {
                out.add(GeoWindow(minLat - padDeg, maxLat + padDeg, minLon - padDeg, maxLon + padDeg))
                minLat = p.lat; maxLat = p.lat; minLon = p.lon; maxLon = p.lon
            } else {
                minLat = nMinLat; maxLat = nMaxLat; minLon = nMinLon; maxLon = nMaxLon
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
            for (idx in start..end) map[idx] = street
        }
        return map
    }
}

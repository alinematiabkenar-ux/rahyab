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

    private const val SPEED_TILE_DEG = 0.015
    private const val SPEED_TILE_PAD_DEG = 0.0006
    private const val CORRIDOR_WINDOW_STEP_DEG = 0.06
    private const val SIGNAL_WINDOW_PAD_DEG = 0.03

    fun fillMissingSpeedLimits(
        route: OfflineRoute,
        reader: AdvancedRoadDataReader,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): Map<Int, Int> {
        if (route.shape.size < 2) return route.speedLimitsByShapeIndex
        val missingIndices = ArrayList<Int>()
        for (i in 0 until route.shape.lastIndex) {
            if (!route.speedLimitsByShapeIndex.containsKey(i)) missingIndices.add(i)
        }
        if (missingIndices.isEmpty()) return route.speedLimitsByShapeIndex

        // Bucket only missing route segments into bounded local corridor tiles (never whole-state scans).
        val tileBuckets = LinkedHashMap<Long, MutableList<Int>>()
        for (i in missingIndices) {
            val a = route.shape[i]
            val b = route.shape[i + 1]
            val midLat = (a.lat + b.lat) * 0.5
            val midLon = (a.lon + b.lon) * 0.5
            val tLat = kotlin.math.floor(midLat / SPEED_TILE_DEG).toInt()
            val tLon = kotlin.math.floor(midLon / SPEED_TILE_DEG).toInt()
            val key = (tLat.toLong() shl 32) or (tLon.toLong() and 0xFFFF_FFFFL)
            tileBuckets.getOrPut(key) { ArrayList() }.add(i)
        }

        val out = LinkedHashMap(route.speedLimitsByShapeIndex)
        var addedAny = false
        val maneuverStreetByShape = buildShapeStreetLookup(route)
        val pad = 0.00045

        for ((_, segIndices) in tileBuckets) {
            if (isCancelled()) break
            var minLat = Double.MAX_VALUE
            var maxLat = -Double.MAX_VALUE
            var minLon = Double.MAX_VALUE
            var maxLon = -Double.MAX_VALUE
            for (i in segIndices) {
                val a = route.shape[i]
                val b = route.shape[i + 1]
                val midLat = (a.lat + b.lat) * 0.5
                val midLon = (a.lon + b.lon) * 0.5
                if (midLat < minLat) minLat = midLat
                if (midLat > maxLat) maxLat = midLat
                if (midLon < minLon) minLon = midLon
                if (midLon > maxLon) maxLon = midLon
            }
            val tileResult = runCatching {
                reader.querySpeedSegmentsInBoundsPaged(
                    minLat = minLat - SPEED_TILE_PAD_DEG,
                    maxLat = maxLat + SPEED_TILE_PAD_DEG,
                    minLon = minLon - SPEED_TILE_PAD_DEG,
                    maxLon = maxLon + SPEED_TILE_PAD_DEG,
                    isCancelled = isCancelled
                )
            }.getOrNull() ?: continue
            if (tileResult.cancelled) break
            val segments = tileResult.items
            if (segments.isEmpty()) continue

            for (i in segIndices) {
                val a = route.shape[i]
                val b = route.shape[i + 1]
                val midLat = (a.lat + b.lat) * 0.5
                val midLon = (a.lon + b.lon) * 0.5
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
        }
        return if (addedAny) out else route.speedLimitsByShapeIndex
    }

    fun loadCorridorSignals(
        route: OfflineRoute,
        existingHazards: List<RoadHazardPoint>,
        reader: AdvancedRoadDataReader?,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): List<RoadHazardPoint> {
        if (reader == null || !reader.hasAnyValidPack() || route.shape.isEmpty()) return emptyList()
        val windows = buildRouteWindows(route.shape, CORRIDOR_WINDOW_STEP_DEG, SIGNAL_WINDOW_PAD_DEG)
        val rawByKey = LinkedHashMap<String, AdvancedRoadSignalRecord>()
        for (w in windows) {
            if (isCancelled()) break
            val res = runCatching {
                reader.queryTrafficSignalsInBoundsPaged(
                    w.minLat, w.maxLat, w.minLon, w.maxLon, isCancelled = isCancelled
                )
            }.getOrNull() ?: continue
            for (sig in res.items) rawByKey[sig.stableIdentityKey()] = sig
            if (res.cancelled) break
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
            val pad = 0.00045
            val candidates = runCatching {
                reader.querySpeedSegmentsInBoundsPaged(lat - pad, lat + pad, lon - pad, lon + pad).items
            }.getOrDefault(emptyList())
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

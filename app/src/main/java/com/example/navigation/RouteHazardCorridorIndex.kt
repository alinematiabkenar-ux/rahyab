package com.example.navigation

import com.example.data.search.RoadHazardPoint
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * G5: Precomputed on-route DB hazard corridor built ONCE per `(route, dbHazards)` instead of
 * re-scanning all DB hazards with straight-line distance and a 75-degree cone on every GPS fix.
 *
 * Corridor rules:
 * - Lateral distance `<= 12 m` for stop signs, traffic signals, and railroad crossings.
 * - Lateral distance `<= 18 m` for speed and red-light cameras.
 * - Lateral distance `<= 30 m` for school zones, speed bumps, and toll booths.
 * - Directional match `<= 50 deg` against the matched route segment bearing for directional
 *   hazards (stop signs / cameras / signals with OSM `directionDegrees`), excluding cross-street
 *   stop signs whose approach differs by `> 50 deg`.
 * - Per-fix queries use binary search on precomputed along-route progress so only strictly ahead
 *   hazards are returned with exact along-route distances.
 */
class RouteHazardCorridorIndex private constructor(
    val routeId: String,
    val hazards: List<CorridorHazard>
) {
    data class CorridorHazard(
        val hazard: RoadHazardPoint,
        val alongRouteProgressMeters: Double,
        val lateralMeters: Double,
        val segmentBearingDegrees: Double,
        val segmentIndex: Int
    )

    /**
     * O(log n + k) query returning all corridor hazards strictly ahead of [currentProgressMeters]
     * whose along-route distance is within `[minDistMeters, maxDistMeters]`, paired with their
     * exact along-route distance in meters.
     */
    fun hazardsAhead(
        currentProgressMeters: Double,
        minDistMeters: Double,
        maxDistMeters: Double
    ): List<Pair<CorridorHazard, Double>> {
        if (hazards.isEmpty() || maxDistMeters < minDistMeters) return emptyList()
        val minProgress = currentProgressMeters + minDistMeters
        val maxProgress = currentProgressMeters + maxDistMeters
        var lo = 0
        var hi = hazards.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (hazards[mid].alongRouteProgressMeters < minProgress) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        val result = ArrayList<Pair<CorridorHazard, Double>>(4)
        var i = lo
        while (i < hazards.size) {
            val item = hazards[i]
            if (item.alongRouteProgressMeters > maxProgress) break
            result.add(item to (item.alongRouteProgressMeters - currentProgressMeters))
            i++
        }
        return result
    }

    /**
     * Lightweight per-controller cache so the corridor is built once per route/hazard-set change
     * and reused in O(1) across subsequent GPS fixes.
     */
    class Cache {
        private var cachedRouteId: String? = null
        private var cachedListRef: List<RoadHazardPoint>? = null
        private var cachedSize: Int = -1
        private var cachedFingerprint: Long = 0L
        private var cachedIndex: RouteHazardCorridorIndex? = null

        fun clear() {
            cachedRouteId = null
            cachedListRef = null
            cachedSize = -1
            cachedFingerprint = 0L
            cachedIndex = null
        }

        fun getOrBuild(route: OfflineRoute, dbHazards: List<RoadHazardPoint>): RouteHazardCorridorIndex {
            val existing = cachedIndex
            if (existing != null && cachedRouteId == route.id && cachedListRef === dbHazards && cachedSize == dbHazards.size) {
                return existing
            }
            val fp = listFingerprint(dbHazards)
            if (existing != null && cachedRouteId == route.id && cachedSize == dbHazards.size && cachedFingerprint == fp) {
                cachedListRef = dbHazards
                return existing
            }
            val built = build(route, dbHazards)
            cachedRouteId = route.id
            cachedListRef = dbHazards
            cachedSize = dbHazards.size
            cachedFingerprint = fp
            cachedIndex = built
            return built
        }

        private fun listFingerprint(list: List<RoadHazardPoint>): Long {
            val n = list.size
            if (n == 0) return 0L
            val first = list[0]
            val mid = list[n ushr 1]
            val last = list[n - 1]
            var h = n.toLong() * 31L
            h = h * 31L + first.id + first.lat.toBits() + first.lon.toBits()
            h = h * 31L + mid.id + mid.lat.toBits() + mid.lon.toBits()
            h = h * 31L + last.id + last.lat.toBits() + last.lon.toBits()
            return h
        }
    }

    companion object {
        const val STOP_SIGNAL_RAIL_MAX_LATERAL_M = 12.0
        const val CAMERA_MAX_LATERAL_M = 18.0
        const val SCHOOL_BUMP_TOLL_MAX_LATERAL_M = 30.0
        const val DIRECTIONAL_MAX_BEARING_DIFF_DEG = 50.0
        const val FREE_DRIVE_MIN_SPEED_MPS = 3.0f
        private const val PASS_SEPARATION_METERS = 60.0

        fun maxLateralMetersForType(rawType: String): Double = when (rawType.lowercase()) {
            "stop", "stop_sign",
            "traffic_signals", "traffic_light",
            "railroad", "railway_crossing" -> STOP_SIGNAL_RAIL_MAX_LATERAL_M
            "speed_camera", "red_light_camera" -> CAMERA_MAX_LATERAL_M
            "school_zone", "school",
            "speed_bump",
            "toll", "toll_booth" -> SCHOOL_BUMP_TOLL_MAX_LATERAL_M
            else -> STOP_SIGNAL_RAIL_MAX_LATERAL_M
        }

        fun build(route: OfflineRoute, dbHazards: List<RoadHazardPoint>): RouteHazardCorridorIndex {
            val shape = route.shape
            if (shape.size < 2 || dbHazards.isEmpty()) {
                return RouteHazardCorridorIndex(route.id, emptyList())
            }
            val geoIndex = route.geoIndex
            val segCount = shape.size - 1
            val segMinLat = DoubleArray(segCount)
            val segMaxLat = DoubleArray(segCount)
            val segMinLon = DoubleArray(segCount)
            val segMaxLon = DoubleArray(segCount)
            val segBearings = DoubleArray(segCount)

            var routeMinLat = Double.POSITIVE_INFINITY
            var routeMaxLat = Double.NEGATIVE_INFINITY
            var routeMinLon = Double.POSITIVE_INFINITY
            var routeMaxLon = Double.NEGATIVE_INFINITY

            for (i in 0 until segCount) {
                val a = shape[i]
                val b = shape[i + 1]
                val loLat = min(a.lat, b.lat)
                val hiLat = max(a.lat, b.lat)
                val loLon = min(a.lon, b.lon)
                val hiLon = max(a.lon, b.lon)
                segMinLat[i] = loLat
                segMaxLat[i] = hiLat
                segMinLon[i] = loLon
                segMaxLon[i] = hiLon
                segBearings[i] = GeoMath.initialBearingDegrees(a, b)
                if (loLat < routeMinLat) routeMinLat = loLat
                if (hiLat > routeMaxLat) routeMaxLat = hiLat
                if (loLon < routeMinLon) routeMinLon = loLon
                if (hiLon > routeMaxLon) routeMaxLon = hiLon
            }

            val midLat = (routeMinLat + routeMaxLat) * 0.5
            val latMarginPerMeter = 1.0 / GeoMath.metersPerDegreeLat(midLat).coerceAtLeast(1.0)
            val lonMarginPerMeter = 1.0 / GeoMath.metersPerDegreeLon(midLat).coerceAtLeast(1.0)
            val maxLatPad = (SCHOOL_BUMP_TOLL_MAX_LATERAL_M + 5.0) * latMarginPerMeter
            val maxLonPad = (SCHOOL_BUMP_TOLL_MAX_LATERAL_M + 5.0) * lonMarginPerMeter

            val matched = ArrayList<CorridorHazard>(dbHazards.size.coerceAtMost(64))

            for (hazard in dbHazards) {
                if (hazard.lat < routeMinLat - maxLatPad || hazard.lat > routeMaxLat + maxLatPad ||
                    hazard.lon < routeMinLon - maxLonPad || hazard.lon > routeMaxLon + maxLonPad
                ) {
                    continue
                }
                val maxLatMeters = maxLateralMetersForType(hazard.type)
                val latPad = (maxLatMeters + 4.0) * latMarginPerMeter
                val lonPad = (maxLatMeters + 4.0) * lonMarginPerMeter
                val dirDeg = hazard.directionDegrees?.takeIf { it.isFinite() }?.toDouble()

                var activePassBest: CorridorHazard? = null
                var activePassLastProgress = Double.NEGATIVE_INFINITY

                for (i in 0 until segCount) {
                    if (hazard.lat < segMinLat[i] - latPad || hazard.lat > segMaxLat[i] + latPad ||
                        hazard.lon < segMinLon[i] - lonPad || hazard.lon > segMaxLon[i] + lonPad
                    ) {
                        continue
                    }
                    val segBearing = segBearings[i]
                    if (dirDeg != null && GeoMath.angleDiffDegrees(dirDeg, segBearing) > DIRECTIONAL_MAX_BEARING_DIFF_DEG) {
                        continue
                    }

                    val a = shape[i]
                    val b = shape[i + 1]
                    val localB = GeoMath.toLocalEastNorth(a, b)
                    val localP = GeoMath.toLocalEastNorth(a, LatLon(hazard.lat, hazard.lon))
                    val lenSq = localB.eastMeters * localB.eastMeters + localB.northMeters * localB.northMeters
                    val t = if (lenSq > 1e-9) {
                        ((localP.eastMeters * localB.eastMeters + localP.northMeters * localB.northMeters) / lenSq)
                            .coerceIn(0.0, 1.0)
                    } else {
                        0.0
                    }
                    val dx = localP.eastMeters - t * localB.eastMeters
                    val dy = localP.northMeters - t * localB.northMeters
                    val lateral = sqrt(dx * dx + dy * dy)
                    if (lateral > maxLatMeters) continue

                    val segLen = geoIndex.cumulativeDistanceMeters[i + 1] - geoIndex.cumulativeDistanceMeters[i]
                    val progress = geoIndex.cumulativeDistanceMeters[i] + segLen * t
                    val candidate = CorridorHazard(
                        hazard = hazard,
                        alongRouteProgressMeters = progress,
                        lateralMeters = lateral,
                        segmentBearingDegrees = segBearing,
                        segmentIndex = i
                    )

                    val prev = activePassBest
                    if (prev == null) {
                        activePassBest = candidate
                        activePassLastProgress = progress
                    } else if (progress - activePassLastProgress > PASS_SEPARATION_METERS) {
                        matched.add(prev)
                        activePassBest = candidate
                        activePassLastProgress = progress
                    } else {
                        activePassLastProgress = progress
                        if (candidate.lateralMeters < prev.lateralMeters) {
                            activePassBest = candidate
                        }
                    }
                }
                if (activePassBest != null) {
                    matched.add(activePassBest)
                }
            }

            matched.sortBy { it.alongRouteProgressMeters }
            return RouteHazardCorridorIndex(route.id, matched)
        }

        /**
         * Projects a single ahead point (e.g. a route alert or user report) onto [geoIndex] inside
         * `[currentProgressMeters + minDistMeters, currentProgressMeters + maxDistMeters]`, returning
         * `(alongRouteDistanceMeters, matchedSegmentBearingDegrees)` or `null` if off-corridor or behind.
         */
        fun projectPointAhead(
            geoIndex: RouteGeoIndex,
            lat: Double,
            lon: Double,
            currentProgressMeters: Double,
            maxLateralMeters: Double,
            minDistMeters: Double,
            maxDistMeters: Double
        ): Pair<Double, Double>? {
            val shape = geoIndex.shape
            if (shape.size < 2 || maxDistMeters < minDistMeters) return null
            val range = geoIndex.segmentRangeForProgressWindow(
                minProgressMeters = (currentProgressMeters + minDistMeters - maxLateralMeters).coerceAtLeast(0.0),
                maxProgressMeters = currentProgressMeters + maxDistMeters + maxLateralMeters
            )
            var bestLateral = Double.MAX_VALUE
            var bestAlongDist = Double.MAX_VALUE
            var bestBearing = 0.0
            for (i in range) {
                if (i >= shape.lastIndex) break
                val a = shape[i]
                val b = shape[i + 1]
                val localB = GeoMath.toLocalEastNorth(a, b)
                val localP = GeoMath.toLocalEastNorth(a, LatLon(lat, lon))
                val lenSq = localB.eastMeters * localB.eastMeters + localB.northMeters * localB.northMeters
                val t = if (lenSq > 1e-9) {
                    ((localP.eastMeters * localB.eastMeters + localP.northMeters * localB.northMeters) / lenSq)
                        .coerceIn(0.0, 1.0)
                } else 0.0
                val dx = localP.eastMeters - t * localB.eastMeters
                val dy = localP.northMeters - t * localB.northMeters
                val lateral = sqrt(dx * dx + dy * dy)
                if (lateral > maxLateralMeters) continue
                val segLen = geoIndex.cumulativeDistanceMeters[i + 1] - geoIndex.cumulativeDistanceMeters[i]
                val alongDist = (geoIndex.cumulativeDistanceMeters[i] + segLen * t) - currentProgressMeters
                if (alongDist < minDistMeters || alongDist > maxDistMeters) continue
                if (lateral < bestLateral || (lateral == bestLateral && alongDist < bestAlongDist)) {
                    bestLateral = lateral
                    bestAlongDist = alongDist
                    bestBearing = GeoMath.initialBearingDegrees(a, b)
                }
            }
            return if (bestLateral <= maxLateralMeters) bestAlongDist to bestBearing else null
        }
    }
}

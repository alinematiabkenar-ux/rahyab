package com.example.navigation

/**
 * G2: Precomputed per-route geometric & temporal index built ONCE per [OfflineRoute] (and per reroute).
 *
 * Eliminates repeated O(n) polyline re-summations on every GPS fix by providing O(1) vertex/segment
 * lookups for cumulative distance, expected travel time, and road class, plus O(log n) progress queries.
 */
class RouteGeoIndex private constructor(
    val shape: List<LatLon>,
    val cumulativeDistanceMeters: DoubleArray,
    val cumulativeTimeSeconds: DoubleArray,
    val roadClassByVertex: Array<String?>
) {
    val vertexCount: Int get() = shape.size
    val totalDistanceMeters: Double get() = cumulativeDistanceMeters.lastOrNull() ?: 0.0
    val totalExpectedTimeSeconds: Double get() = cumulativeTimeSeconds.lastOrNull() ?: 0.0

    /** O(1) cumulative distance from route start to `shape[vertexIdx]`. */
    fun vertexProgressMeters(vertexIdx: Int): Double {
        if (cumulativeDistanceMeters.isEmpty()) return 0.0
        return cumulativeDistanceMeters[vertexIdx.coerceIn(0, cumulativeDistanceMeters.lastIndex)]
    }

    /** O(1) cumulative distance along the route between [fromIdx] and [toIdx] (>= 0). */
    fun distanceBetweenVertices(fromIdx: Int, toIdx: Int): Double {
        if (cumulativeDistanceMeters.size < 2 || fromIdx >= toIdx) return 0.0
        val a = fromIdx.coerceIn(0, cumulativeDistanceMeters.lastIndex)
        val b = toIdx.coerceIn(a, cumulativeDistanceMeters.lastIndex)
        return (cumulativeDistanceMeters[b] - cumulativeDistanceMeters[a]).coerceAtLeast(0.0)
    }

    /**
     * O(1) exact progress in meters along the route for [point] matched to segment `segIdx -> segIdx + 1`.
     * Matches `NavigationGeometryHelper.progressAlongRouteMeters` within sub-millimeter precision.
     */
    fun progressMeters(segIdx: Int, point: LatLon): Double {
        if (shape.size < 2) return 0.0
        val clampedSeg = segIdx.coerceIn(0, shape.lastIndex)
        val baseDist = cumulativeDistanceMeters[clampedSeg]
        if (clampedSeg >= shape.lastIndex) return baseDist
        val segStart = shape[clampedSeg]
        val segEnd = shape[clampedSeg + 1]
        val segLen = cumulativeDistanceMeters[clampedSeg + 1] - baseDist
        if (segLen <= 1e-6) return baseDist
        val localEnd = GeoMath.toLocalEastNorth(segStart, segEnd)
        val localPt = GeoMath.toLocalEastNorth(segStart, point)
        val lenSq = localEnd.eastMeters * localEnd.eastMeters + localEnd.northMeters * localEnd.northMeters
        val frac = if (lenSq > 1e-12) {
            ((localPt.eastMeters * localEnd.eastMeters + localPt.northMeters * localEnd.northMeters) / lenSq)
                .coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        return baseDist + segLen * frac
    }

    /** O(1) non-negative along-route distance from `(segIdx, point)` to `shape[targetVertexIdx]`. */
    fun distanceToVertex(segIdx: Int, point: LatLon, targetVertexIdx: Int): Double =
        signedDistanceToVertex(segIdx, point, targetVertexIdx).coerceAtLeast(0.0)

    /** O(1) non-negative along-route distance from [progressMeters] to `shape[targetVertexIdx]`. */
    fun distanceToVertex(progressMeters: Double, targetVertexIdx: Int): Double =
        signedDistanceToVertex(progressMeters, targetVertexIdx).coerceAtLeast(0.0)

    /** O(1) signed along-route distance to `shape[targetVertexIdx]` (+ ahead, - passed). */
    fun signedDistanceToVertex(segIdx: Int, point: LatLon, targetVertexIdx: Int): Double {
        if (shape.size < 2) return 0.0
        return vertexProgressMeters(targetVertexIdx) - progressMeters(segIdx, point)
    }

    /** O(1) signed along-route distance from [progressMeters] to `shape[targetVertexIdx]`. */
    fun signedDistanceToVertex(progressMeters: Double, targetVertexIdx: Int): Double {
        if (shape.size < 2) return 0.0
        return vertexProgressMeters(targetVertexIdx) - progressMeters
    }

    /** O(1) remaining along-route distance from `(segIdx, point)` to the end of the route. */
    fun remainingDistanceMeters(segIdx: Int, point: LatLon): Double {
        if (shape.size < 2) return 0.0
        return (totalDistanceMeters - progressMeters(segIdx, point)).coerceAtLeast(0.0)
    }

    /** O(1) remaining along-route distance from [progressMeters] to the end of the route. */
    fun remainingDistanceMeters(progressMeters: Double): Double {
        if (shape.size < 2) return 0.0
        return (totalDistanceMeters - progressMeters).coerceAtLeast(0.0)
    }

    /** O(1) expected travel time in seconds between two shape vertices. */
    fun expectedTimeBetween(fromVertexIdx: Int, toVertexIdx: Int): Double {
        if (cumulativeTimeSeconds.size < 2 || fromVertexIdx >= toVertexIdx) return 0.0
        val a = fromVertexIdx.coerceIn(0, cumulativeTimeSeconds.lastIndex)
        val b = toVertexIdx.coerceIn(a, cumulativeTimeSeconds.lastIndex)
        return (cumulativeTimeSeconds[b] - cumulativeTimeSeconds[a]).coerceAtLeast(0.0)
    }

    /** O(log n) expected travel time in seconds between two route progress distances (meters). */
    fun expectedTimeBetween(fromProgressMeters: Double, toProgressMeters: Double): Double {
        if (cumulativeTimeSeconds.size < 2 || toProgressMeters <= fromProgressMeters) return 0.0
        return (expectedTimeAtProgress(toProgressMeters) - expectedTimeAtProgress(fromProgressMeters))
            .coerceAtLeast(0.0)
    }

    /** O(1) cumulative expected time from route start to `(segIdx, point)`. */
    fun expectedTimeAt(segIdx: Int, point: LatLon): Double {
        if (shape.size < 2) return 0.0
        val clampedSeg = segIdx.coerceIn(0, shape.lastIndex)
        val baseTime = cumulativeTimeSeconds[clampedSeg]
        if (clampedSeg >= shape.lastIndex) return baseTime
        val baseDist = cumulativeDistanceMeters[clampedSeg]
        val segLen = cumulativeDistanceMeters[clampedSeg + 1] - baseDist
        if (segLen <= 1e-6) return baseTime
        val frac = ((progressMeters(clampedSeg, point) - baseDist) / segLen).coerceIn(0.0, 1.0)
        return baseTime + (cumulativeTimeSeconds[clampedSeg + 1] - baseTime) * frac
    }

    /** O(log n) cumulative expected time from route start to [progressMeters]. */
    fun expectedTimeAtProgress(progressMeters: Double): Double {
        val n = cumulativeDistanceMeters.size
        if (n < 2) return 0.0
        if (progressMeters <= 0.0) return 0.0
        if (progressMeters >= totalDistanceMeters) return totalExpectedTimeSeconds
        val segIdx = findSegmentIndexForProgress(progressMeters)
        val d0 = cumulativeDistanceMeters[segIdx]
        val d1 = cumulativeDistanceMeters[segIdx + 1]
        val segLen = d1 - d0
        val frac = if (segLen > 1e-6) ((progressMeters - d0) / segLen).coerceIn(0.0, 1.0) else 0.0
        val t0 = cumulativeTimeSeconds[segIdx]
        val t1 = cumulativeTimeSeconds[segIdx + 1]
        return t0 + (t1 - t0) * frac
    }

    /** O(log n) expected remaining travel time from [progressMeters] to the destination. */
    fun expectedRemainingTimeSeconds(progressMeters: Double): Double =
        (totalExpectedTimeSeconds - expectedTimeAtProgress(progressMeters)).coerceAtLeast(0.0)

    /** O(1) OSM/Valhalla road class string at [vertexIdx], or null when unavailable. */
    fun roadClassAt(vertexIdx: Int): String? {
        if (roadClassByVertex.isEmpty()) return null
        return roadClassByVertex[vertexIdx.coerceIn(0, roadClassByVertex.lastIndex)]
    }

    /** O(1) initial bearing of segment starting at [vertexIdx] (or previous segment at last vertex). */
    fun bearingAtVertex(vertexIdx: Int): Float {
        if (shape.size < 2) return 0f
        val idx = vertexIdx.coerceIn(0, shape.lastIndex)
        return if (idx < shape.lastIndex) {
            GeoMath.initialBearingDegrees(shape[idx], shape[idx + 1]).toFloat()
        } else {
            GeoMath.initialBearingDegrees(shape[idx - 1], shape[idx]).toFloat()
        }
    }

    /** O(log n) maps a progress distance along the route to `(segmentIndex, point, bearingDegrees)`. */
    fun pointAndSegmentAtProgress(progressMeters: Double): Triple<Int, LatLon, Float> {
        if (shape.isEmpty()) return Triple(0, LatLon(0.0, 0.0), 0f)
        if (shape.size == 1) return Triple(0, shape[0], 0f)
        if (progressMeters <= 0.0) return Triple(0, shape[0], bearingAtVertex(0))
        if (progressMeters >= totalDistanceMeters) {
            return Triple(shape.lastIndex, shape.last(), bearingAtVertex(shape.lastIndex))
        }
        val segIdx = findSegmentIndexForProgress(progressMeters)
        val d0 = cumulativeDistanceMeters[segIdx]
        val d1 = cumulativeDistanceMeters[segIdx + 1]
        val segLen = d1 - d0
        val frac = if (segLen > 1e-6) ((progressMeters - d0) / segLen).coerceIn(0.0, 1.0) else 0.0
        val a = shape[segIdx]
        val b = shape[segIdx + 1]
        val pt = LatLon(a.lat + (b.lat - a.lat) * frac, a.lon + (b.lon - a.lon) * frac)
        val bearing = GeoMath.initialBearingDegrees(a, b).toFloat()
        return Triple(segIdx, pt, bearing)
    }

    /** O(log n) segment index range `[startSeg..endSegInclusive]` covering `[minProgressMeters, maxProgressMeters]`. */
    fun segmentRangeForProgressWindow(minProgressMeters: Double, maxProgressMeters: Double): IntRange {
        if (shape.size < 2) return 0..0
        val maxSeg = shape.lastIndex - 1
        val lo = findSegmentIndexForProgress(minProgressMeters.coerceAtLeast(0.0)).coerceIn(0, maxSeg)
        val hi = findSegmentIndexForProgress(maxProgressMeters.coerceAtLeast(minProgressMeters)).coerceIn(lo, maxSeg)
        return lo..hi
    }

    /** Binary search returning `i` in `0..(n-2)` such that `cumDist[i] <= progressMeters <= cumDist[i+1]`. */
    fun findSegmentIndexForProgress(progressMeters: Double): Int {
        val lastSeg = (cumulativeDistanceMeters.size - 2).coerceAtLeast(0)
        if (progressMeters <= 0.0) return 0
        if (progressMeters >= totalDistanceMeters) return lastSeg
        var lo = 0
        var hi = lastSeg
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (cumulativeDistanceMeters[mid] <= progressMeters) {
                lo = mid
            } else {
                hi = mid - 1
            }
        }
        return lo
    }

    companion object {
        private const val MIN_VALID_SPEED_MPS = 0.5
        private const val DEFAULT_DRIVE_SPEED_MPS = 13.4 // ~30 mph fallback
        private const val DEFAULT_WALK_SPEED_MPS = 1.4
        private const val DEFAULT_BIKE_SPEED_MPS = 5.0

        fun build(route: OfflineRoute): RouteGeoIndex {
            val shape = route.shape
            val n = shape.size
            if (n == 0) {
                return RouteGeoIndex(emptyList(), DoubleArray(0), DoubleArray(0), emptyArray())
            }

            val cumDist = DoubleArray(n)
            for (i in 1 until n) {
                cumDist[i] = cumDist[i - 1] + GeoMath.haversineMeters(shape[i - 1], shape[i])
            }

            var lastRoadClass: String? = null
            val roadClasses = Array<String?>(n) { idx ->
                val explicit = route.roadClassByShapeIndex[idx]
                if (!explicit.isNullOrBlank()) {
                    lastRoadClass = explicit
                }
                explicit ?: lastRoadClass
            }
            val cumTime = buildCumulativeTimes(route, cumDist)
            return RouteGeoIndex(
                shape = shape,
                cumulativeDistanceMeters = cumDist,
                cumulativeTimeSeconds = cumTime,
                roadClassByVertex = roadClasses
            )
        }

        private fun buildCumulativeTimes(route: OfflineRoute, cumDist: DoubleArray): DoubleArray {
            val n = cumDist.size
            val cumTime = DoubleArray(n)
            if (n < 2) return cumTime

            val segCount = n - 1
            val maneuverRateSecPerMeter = DoubleArray(segCount) { -1.0 }
            for (m in route.maneuvers) {
                if (m.timeSeconds <= 0.0) continue
                val start = m.beginShapeIndex.coerceIn(0, n - 1)
                val end = m.endShapeIndex.coerceIn(start, n - 1)
                if (end <= start) continue
                val spanLen = (cumDist[end] - cumDist[start]).coerceAtLeast(0.0)
                if (spanLen > 0.1) {
                    val rate = m.timeSeconds / spanLen
                    for (s in start until end) {
                        maneuverRateSecPerMeter[s] = rate
                    }
                }
            }

            val fallbackSpeed = when {
                route.durationSeconds > 0.5 && cumDist.last() > 1.0 ->
                    (cumDist.last() / route.durationSeconds).coerceAtLeast(MIN_VALID_SPEED_MPS)
                route.travelMode == TravelMode.WALK -> DEFAULT_WALK_SPEED_MPS
                route.travelMode == TravelMode.BIKE -> DEFAULT_BIKE_SPEED_MPS
                else -> DEFAULT_DRIVE_SPEED_MPS
            }
            val fallbackRate = 1.0 / fallbackSpeed

            for (s in 0 until segCount) {
                val segLen = (cumDist[s + 1] - cumDist[s]).coerceAtLeast(0.0)
                val edgeSpeed = route.edgeSpeedMpsByShapeIndex[s]
                val segTime = when {
                    segLen <= 1e-6 -> 0.0
                    edgeSpeed != null && edgeSpeed >= MIN_VALID_SPEED_MPS -> segLen / edgeSpeed
                    maneuverRateSecPerMeter[s] > 0.0 -> segLen * maneuverRateSecPerMeter[s]
                    else -> segLen * fallbackRate
                }
                cumTime[s + 1] = cumTime[s] + segTime
            }
            return cumTime
        }
    }
}

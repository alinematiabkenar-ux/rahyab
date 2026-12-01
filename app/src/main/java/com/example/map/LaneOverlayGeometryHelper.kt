package com.example.map

import com.example.data.search.OfflinePlaceSearchEngine
import com.example.navigation.LatLon
import kotlin.math.cos
import kotlin.math.hypot

/**
 * Pure geometric helpers extracted from [LaneOverlayBuilder] for polyline offsetting,
 * approach/outgoing distance sampling, and verified outgoing highway ramp guidance paths.
 */
internal object LaneOverlayGeometryHelper {

    private const val METERS_PER_DEG_LAT = 111_320.0
    const val HIGHWAY_RAMP_GUIDANCE_METERS = 210.0

    fun offsetPolylineMeters(
        points: List<LatLon>,
        origin: LatLon,
        rightOffsetMeters: Double
    ): List<LatLon> {
        if (points.size < 2) return points
        val cosLat = cos(Math.toRadians(origin.lat)).coerceAtLeast(0.1)
        val metersPerDegLon = METERS_PER_DEG_LAT * cosLat

        val xs = DoubleArray(points.size) { i -> (points[i].lon - origin.lon) * metersPerDegLon }
        val ys = DoubleArray(points.size) { i -> (points[i].lat - origin.lat) * METERS_PER_DEG_LAT }

        val out = ArrayList<LatLon>(points.size)
        for (i in points.indices) {
            var tx = 0.0
            var ty = 0.0
            if (i > 0) {
                val dx = xs[i] - xs[i - 1]
                val dy = ys[i] - ys[i - 1]
                val len = hypot(dx, dy)
                if (len > 1e-4) {
                    tx += dx / len
                    ty += dy / len
                }
            }
            if (i < points.lastIndex) {
                val dx = xs[i + 1] - xs[i]
                val dy = ys[i + 1] - ys[i]
                val len = hypot(dx, dy)
                if (len > 1e-4) {
                    tx += dx / len
                    ty += dy / len
                }
            }
            val tLen = hypot(tx, ty)
            val nx: Double
            val ny: Double
            if (tLen > 1e-4) {
                val ux = tx / tLen
                val uy = ty / tLen
                nx = uy
                ny = -ux
            } else {
                nx = 0.0
                ny = 0.0
            }
            val ox = xs[i] + nx * rightOffsetMeters
            val oy = ys[i] + ny * rightOffsetMeters
            out.add(
                LatLon(
                    lat = origin.lat + oy / METERS_PER_DEG_LAT,
                    lon = origin.lon + ox / metersPerDegLon
                )
            )
        }
        return out
    }

    fun distanceAlongShape(shape: List<LatLon>, fromIdx: Int, toIdx: Int): Double {
        val a = fromIdx.coerceIn(0, shape.lastIndex)
        val b = toIdx.coerceIn(0, shape.lastIndex)
        if (b <= a) return 0.0
        var sum = 0.0
        for (i in a until b) {
            sum += OfflinePlaceSearchEngine.haversineMeters(
                shape[i].lat, shape[i].lon, shape[i + 1].lat, shape[i + 1].lon
            )
        }
        return sum
    }

    data class CollectedPolyline(
        val points: List<LatLon>,
        val boundaryShapeIndex: Int
    )

    fun collectBackward(shape: List<LatLon>, pivotIdx: Int, targetMeters: Double): List<LatLon> =
        collectBackwardWithIndex(shape, pivotIdx, targetMeters).points

    fun collectForward(shape: List<LatLon>, pivotIdx: Int, targetMeters: Double): List<LatLon> =
        collectForwardWithIndex(shape, pivotIdx, targetMeters).points

    fun collectBackwardWithIndex(shape: List<LatLon>, pivotIdx: Int, targetMeters: Double): CollectedPolyline {
        val (pts, boundary) = collectAlongWithIndex(shape, pivotIdx, targetMeters, step = -1)
        return CollectedPolyline(points = pts.asReversed(), boundaryShapeIndex = boundary)
    }

    fun collectForwardWithIndex(shape: List<LatLon>, pivotIdx: Int, targetMeters: Double): CollectedPolyline {
        val (pts, boundary) = collectAlongWithIndex(shape, pivotIdx, targetMeters, step = 1)
        return CollectedPolyline(points = pts, boundaryShapeIndex = boundary)
    }

    /**
     * Builds the verified blue outgoing ramp guidance path along the active route centerline
     * for longer highway exits/ramps (up to [HIGHWAY_RAMP_GUIDANCE_METERS] past the split).
     * As the vehicle advances past [pivotIdx] onto the ramp, trims behind [snappedShapeIndex]
     * so the outgoing ramp path stays ahead of the vehicle until established on the ramp.
     */
    fun buildOutgoingRampPath(
        shape: List<LatLon>,
        pivotIdx: Int,
        snappedShapeIndex: Int,
        maxMetersPastSplit: Double = HIGHWAY_RAMP_GUIDANCE_METERS
    ): List<LatLon> {
        if (shape.size < 2) return emptyList()
        val safePivot = pivotIdx.coerceIn(0, shape.lastIndex)
        if (safePivot >= shape.lastIndex) return emptyList()
        val safeSnap = snappedShapeIndex.coerceIn(0, shape.lastIndex)
        val distPastPivot = if (safeSnap > safePivot) {
            distanceAlongShape(shape, safePivot, safeSnap)
        } else {
            0.0
        }
        val remainingAhead = (maxMetersPastSplit - distPastPivot).coerceAtLeast(0.0)
        if (remainingAhead < 8.0) return emptyList()
        val startIdx = if (safeSnap > safePivot) safeSnap else safePivot
        val forward = collectForward(shape, startIdx, remainingAhead)
        if (forward.isEmpty()) return emptyList()
        return ArrayList<LatLon>(forward.size + 1).apply {
            add(shape[startIdx])
            addAll(forward)
        }
    }

    private fun collectAlongWithIndex(
        shape: List<LatLon>,
        pivotIdx: Int,
        targetMeters: Double,
        step: Int
    ): Pair<List<LatLon>, Int> {
        val out = ArrayList<LatLon>()
        var acc = 0.0
        var i = pivotIdx
        while (acc < targetMeters && (if (step < 0) i > 0 else i < shape.lastIndex)) {
            val cur = shape[i]
            val adj = shape[i + step]
            val seg = OfflinePlaceSearchEngine.haversineMeters(cur.lat, cur.lon, adj.lat, adj.lon)
            if (seg <= 0.05) { i += step; continue }
            if (acc + seg >= targetMeters) {
                out.add(interpolate(cur, adj, ((targetMeters - acc) / seg).coerceIn(0.0, 1.0)))
                return out to (i + step).coerceIn(0, shape.lastIndex)
            }
            out.add(adj)
            acc += seg
            i += step
        }
        return out to i.coerceIn(0, shape.lastIndex)
    }

    fun buildArrowMarkersForStrip(
        strip: LaneStripFeature,
        pivotLocalIndex: Int,
        isFocusMode: Boolean,
        intervalMeters: Double,
        repeatWhenNotFocus: Boolean,
        arrowBeforeManeuverMeters: Double = LaneOverlayBuilder.ARROW_BEFORE_MANEUVER_METERS,
        maxFocusStartMeters: Double = LaneOverlayBuilder.MAX_FOCUS_START_METERS
    ): List<LaneArrowMarker> {
        val primary = buildArrowMarkerAtDistanceBeforePivot(
            strip = strip,
            pivotLocalIndex = pivotLocalIndex,
            distanceBeforePivotMeters = arrowBeforeManeuverMeters,
            isLargeArrow = isFocusMode || repeatWhenNotFocus,
            fallbackToMidpoint = true
        ) ?: return emptyList()
        if (!isFocusMode && !repeatWhenNotFocus) return listOf(primary)
        val out = ArrayList<LaneArrowMarker>()
        out.add(primary)
        var d = arrowBeforeManeuverMeters + intervalMeters
        while (d <= maxFocusStartMeters) {
            val marker = buildArrowMarkerAtDistanceBeforePivot(
                strip = strip,
                pivotLocalIndex = pivotLocalIndex,
                distanceBeforePivotMeters = d,
                isLargeArrow = false,
                fallbackToMidpoint = false
            ) ?: break
            out.add(marker)
            d += intervalMeters
        }
        return out
    }

    private fun buildArrowMarkerAtDistanceBeforePivot(
        strip: LaneStripFeature,
        pivotLocalIndex: Int,
        distanceBeforePivotMeters: Double,
        isLargeArrow: Boolean,
        fallbackToMidpoint: Boolean
    ): LaneArrowMarker? {
        val pts = strip.points
        if (pts.size < 2) return null
        val safePivot = pivotLocalIndex.coerceIn(1, pts.lastIndex)
        val isHighlighted = strip.visualTier == com.example.navigation.LaneVisualTier.STRONG ||
            strip.visualTier == com.example.navigation.LaneVisualTier.LIGHT
        var acc = 0.0
        var i = safePivot
        while (i > 0) {
            val cur = pts[i]
            val prev = pts[i - 1]
            val seg = OfflinePlaceSearchEngine.haversineMeters(cur.lat, cur.lon, prev.lat, prev.lon)
            if (seg > 0.05) {
                if (acc + seg >= distanceBeforePivotMeters) {
                    val frac = ((distanceBeforePivotMeters - acc) / seg).coerceIn(0.0, 1.0)
                    val pos = interpolate(cur, prev, frac)
                    val bearing = com.example.navigation.ValhallaResponseParser.bearingDegrees(prev, cur).toFloat()
                    return LaneArrowMarker(
                        laneIndex = strip.laneIndex,
                        position = pos,
                        bearingDegrees = bearing,
                        direction = strip.arrowDirection,
                        isLargeArrow = isLargeArrow,
                        isTarget = isHighlighted,
                        directions = strip.allDirections,
                        isRestricted = strip.isRestrictedForCars
                    )
                }
                acc += seg
            }
            i--
        }
        if (!fallbackToMidpoint) return null
        val pos = interpolate(pts[0], pts[safePivot], 0.5)
        val bearing = com.example.navigation.ValhallaResponseParser.bearingDegrees(pts[0], pts[safePivot]).toFloat()
        return LaneArrowMarker(
            laneIndex = strip.laneIndex,
            position = pos,
            bearingDegrees = bearing,
            direction = strip.arrowDirection,
            isLargeArrow = isLargeArrow,
            isTarget = isHighlighted,
            directions = strip.allDirections,
            isRestricted = strip.isRestrictedForCars
        )
    }

    fun interpolate(a: LatLon, b: LatLon, frac: Double): LatLon =
        LatLon(a.lat + (b.lat - a.lat) * frac, a.lon + (b.lon - a.lon) * frac)
}

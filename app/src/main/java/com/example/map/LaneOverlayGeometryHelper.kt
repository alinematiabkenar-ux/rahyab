package com.example.map

import com.example.navigation.GeoMath
import com.example.navigation.LatLon
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Pure geometric helpers extracted from [LaneOverlayBuilder] for polyline offsetting,
 * approach/outgoing distance sampling, and verified outgoing highway ramp guidance paths.
 */
internal object LaneOverlayGeometryHelper {

    const val HIGHWAY_RAMP_GUIDANCE_METERS = 210.0
    const val MITER_LIMIT_MULTIPLIER = 2.0
    const val ROUND_JOIN_MIN_TURN_DEGREES = 120.0
    const val ROUND_JOIN_POINT_COUNT = 5

    fun offsetPolylineMeters(
        points: List<LatLon>,
        origin: LatLon,
        rightOffsetMeters: Double
    ): List<LatLon> = offsetPolylineMetersWithPivot(points, origin, rightOffsetMeters, -1).first

    /**
     * Offsets [points] laterally by [rightOffsetMeters] on the local WGS84 tangent plane using:
     * - Exact miter joins `offset / cos(halfAngle)` capped at [MITER_LIMIT_MULTIPLIER] (2x) for
     *   bends `<= 120 deg`, preserving full lane width through 90-degree corners.
     * - A [ROUND_JOIN_POINT_COUNT]-point (5-point) round arc join on the outer side of turns
     *   sharper than `120 deg` and a safe 2x-capped bisector join on the inner side so adjacent
     *   lane strips never pinch or cross.
     *
     * Returns `(offsetPoints, mappedPivotIndex)` so arrow placement stays aligned when round-join
     * vertices are inserted before [pivotIndex].
     */
    fun offsetPolylineMetersWithPivot(
        points: List<LatLon>,
        origin: LatLon,
        rightOffsetMeters: Double,
        pivotIndex: Int
    ): Pair<List<LatLon>, Int> {
        if (points.size < 2) return points to pivotIndex.coerceIn(0, (points.size - 1).coerceAtLeast(0))
        if (abs(rightOffsetMeters) < 1e-6) {
            return points to pivotIndex.coerceIn(0, points.lastIndex)
        }

        val metersPerDegLat = GeoMath.metersPerDegreeLat(origin.lat)
        val metersPerDegLon = GeoMath.metersPerDegreeLon(origin.lat)
        val xs = DoubleArray(points.size) { i -> (points[i].lon - origin.lon) * metersPerDegLon }
        val ys = DoubleArray(points.size) { i -> (points[i].lat - origin.lat) * metersPerDegLat }

        // Precompute segment unit tangents, right-hand unit normals, and lengths
        val segCount = points.size - 1
        val segTx = DoubleArray(segCount)
        val segTy = DoubleArray(segCount)
        val segLen = DoubleArray(segCount)
        for (k in 0 until segCount) {
            val dx = xs[k + 1] - xs[k]
            val dy = ys[k + 1] - ys[k]
            val len = hypot(dx, dy)
            segLen[k] = len
            if (len > 1e-4) {
                segTx[k] = dx / len
                segTy[k] = dy / len
            }
        }

        fun toLatLon(ox: Double, oy: Double): LatLon = LatLon(
            lat = origin.lat + oy / metersPerDegLat,
            lon = origin.lon + ox / metersPerDegLon
        )

        val out = ArrayList<LatLon>(points.size + 8)
        var mappedPivot = pivotIndex.coerceIn(0, points.lastIndex)

        for (i in points.indices) {
            val inIdx = findValidSegBackward(segLen, i - 1)
            val outIdx = findValidSegForward(segLen, i)
            if (i == pivotIndex) mappedPivot = out.size

            if (inIdx < 0 && outIdx < 0) {
                out.add(points[i])
                continue
            }
            if (inIdx < 0 || outIdx < 0) {
                val seg = if (outIdx >= 0) outIdx else inIdx
                val nx = segTy[seg]
                val ny = -segTx[seg]
                out.add(toLatLon(xs[i] + nx * rightOffsetMeters, ys[i] + ny * rightOffsetMeters))
                continue
            }

            val t1x = segTx[inIdx]
            val t1y = segTy[inIdx]
            val t2x = segTx[outIdx]
            val t2y = segTy[outIdx]
            val n1x = t1y
            val n1y = -t1x
            val n2x = t2y
            val n2y = -t2x

            val dot = (t1x * t2x + t1y * t2y).coerceIn(-1.0, 1.0)
            val cross = t1x * t2y - t1y * t2x
            val turnRad = acos(dot)
            val turnDeg = Math.toDegrees(turnRad)

            val isOuter = cross * rightOffsetMeters > 0.0 || (abs(cross) < 1e-6 && turnDeg > ROUND_JOIN_MIN_TURN_DEGREES)

            if (turnDeg > ROUND_JOIN_MIN_TURN_DEGREES && isOuter) {
                // 5-point round join along outer circular arc of radius |rightOffsetMeters|
                val v1x = n1x * rightOffsetMeters
                val v1y = n1y * rightOffsetMeters
                val startAngle = atan2(v1y, v1x)
                val sweep = if (cross < 0.0) -turnRad else turnRad
                val radius = abs(rightOffsetMeters)
                val steps = ROUND_JOIN_POINT_COUNT - 1
                if (i == pivotIndex) mappedPivot = out.size + steps / 2
                for (s in 0..steps) {
                    val angle = startAngle + sweep * (s.toDouble() / steps.toDouble())
                    out.add(toLatLon(xs[i] + cos(angle) * radius, ys[i] + sin(angle) * radius))
                }
            } else {
                // Miter join with 1 / cos(halfAngle) capped at 2x
                val bx = n1x + n2x
                val by = n1y + n2y
                val bLen = hypot(bx, by)
                if (bLen > 1e-6) {
                    val ux = bx / bLen
                    val uy = by / bLen
                    val cosHalf = cos(turnRad * 0.5).coerceAtLeast(0.1)
                    val miterScale = (1.0 / cosHalf).coerceAtMost(MITER_LIMIT_MULTIPLIER)
                    val rawOffset = rightOffsetMeters * miterScale
                    val adjLimit = min(segLen[inIdx], segLen[outIdx]) * 0.95
                    val clampedOffset = if (turnDeg > ROUND_JOIN_MIN_TURN_DEGREES && abs(rawOffset) > adjLimit && adjLimit > 0.5) {
                        if (rawOffset >= 0.0) adjLimit else -adjLimit
                    } else {
                        rawOffset
                    }
                    out.add(toLatLon(xs[i] + ux * clampedOffset, ys[i] + uy * clampedOffset))
                } else {
                    out.add(toLatLon(xs[i] + n1x * rightOffsetMeters, ys[i] + n1y * rightOffsetMeters))
                }
            }
        }
        return out to mappedPivot.coerceIn(0, (out.size - 1).coerceAtLeast(0))
    }

    private fun findValidSegBackward(segLen: DoubleArray, start: Int): Int {
        var idx = start
        while (idx >= 0) {
            if (segLen[idx] > 1e-4) return idx
            idx--
        }
        return -1
    }

    private fun findValidSegForward(segLen: DoubleArray, start: Int): Int {
        var idx = start
        while (idx < segLen.size) {
            if (segLen[idx] > 1e-4) return idx
            idx++
        }
        return -1
    }

    fun distanceAlongShape(shape: List<LatLon>, fromIdx: Int, toIdx: Int): Double {
        val a = fromIdx.coerceIn(0, shape.lastIndex)
        val b = toIdx.coerceIn(0, shape.lastIndex)
        if (b <= a) return 0.0
        var sum = 0.0
        for (i in a until b) {
            sum += GeoMath.haversineMeters(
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
            val seg = GeoMath.haversineMeters(cur.lat, cur.lon, adj.lat, adj.lon)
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
            val seg = GeoMath.haversineMeters(cur.lat, cur.lon, prev.lat, prev.lon)
            if (seg > 0.05) {
                if (acc + seg >= distanceBeforePivotMeters) {
                    val frac = ((distanceBeforePivotMeters - acc) / seg).coerceIn(0.0, 1.0)
                    val pos = interpolate(cur, prev, frac)
                    val bearing = GeoMath.initialBearingDegrees(prev, cur).toFloat()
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
        val bearing = GeoMath.initialBearingDegrees(pts[0], pts[safePivot]).toFloat()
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

package com.example.map

import com.example.navigation.GeoMath
import com.example.navigation.LatLon
import com.example.navigation.OfflineRoute
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * P3: Pure-Kotlin geometry helper that offsets a maneuver arrow into the display lane on the
 * approach and into the first outgoing lane after the pivot, joined by a short smooth round
 * fillet so a right turn from the right lane never crosses adjacent lane polygons.
 */
internal object LaneAlignedArrowHelper {

    const val FILLET_RADIUS_METERS = 4.0
    private const val FILLET_STEPS = 6

    private data class Pt2(val x: Double, val y: Double)

    /**
     * Builds the lane-aligned maneuver arrow polyline when the lane overlay is visible.
     *
     * - Approach points follow [overlay.displayLaneOffsetMeters] (respecting the 35 m smoothstep
     *   entry transition so the start point matches the displayed vehicle marker within <= 0.3 m).
     * - Outgoing points follow [overlay.outgoingLateralOffsetMeters].
     * - Approach and outgoing legs meet via a short round quadratic fillet around their exact
     *   offset-line intersection so turns stay cleanly inside the turning lane.
     */
    fun buildLaneAlignedArrow(
        route: OfflineRoute,
        pivotIdx: Int,
        beforePts: List<LatLon>,
        afterPts: List<LatLon>,
        overlay: LaneOverlayData
    ): ManeuverArrowData? {
        if (beforePts.isEmpty() || afterPts.isEmpty()) return null
        val pivot = route.shape[pivotIdx]
        val origin = overlay.origin ?: pivot
        val mLat = GeoMath.metersPerDegreeLat(origin.lat)
        val mLon = GeoMath.metersPerDegreeLon(origin.lat)

        fun toLocal(p: LatLon): Pt2 = Pt2((p.lon - origin.lon) * mLon, (p.lat - origin.lat) * mLat)
        fun fromLocal(p: Pt2): LatLon = LatLon(origin.lat + p.y / mLat, origin.lon + p.x / mLon)

        // 1. Build incoming polyline (beforePts + pivot) and compute progress at each vertex
        val inCenter = ArrayList<LatLon>(beforePts.size + 1).apply {
            addAll(beforePts)
            add(pivot)
        }
        val inCumFromStart = DoubleArray(inCenter.size)
        for (i in 1 until inCenter.size) {
            inCumFromStart[i] = inCumFromStart[i - 1] + GeoMath.haversineMeters(
                inCenter[i - 1].lat, inCenter[i - 1].lon, inCenter[i].lat, inCenter[i].lon
            )
        }
        val inTotalLen = inCumFromStart.last()
        val inStartProgress = overlay.pivotProgressMeters - inTotalLen

        // Offset each incoming vertex along its local tangent using the target lane offset (equals displayLaneOffsetMeters when marker is in target lane)
        val inOffsetLocal = ArrayList<Pt2>(inCenter.size)
        val arrowOverlay = if (overlay.targetLaneIndex >= 0) {
            overlay.copy(displayLaneIndex = overlay.targetLaneIndex, displayLaneOffsetMeters = overlay.targetLaneOffsetMeters)
        } else overlay
        for (i in inCenter.indices) {
            val prog = inStartProgress + inCumFromStart[i]
            val offsetM = LaneDisplayShiftController.computeOverlayLateralOffsetMeters(arrowOverlay, prog)
            val bearingDeg = if (i < inCenter.lastIndex) {
                GeoMath.initialBearingDegrees(inCenter[i], inCenter[i + 1])
            } else {
                GeoMath.initialBearingDegrees(inCenter[i - 1], inCenter[i])
            }
            val shifted = LaneDisplayShiftController.shiftPointPerpendicular(inCenter[i], bearingDeg, origin, offsetM)
            inOffsetLocal.add(toLocal(shifted))
        }

        // 2. Build outgoing polyline (pivot + afterPts) offset by outgoingLateralOffsetMeters
        val outCenter = ArrayList<LatLon>(afterPts.size + 1).apply {
            add(pivot)
            addAll(afterPts)
        }
        val outOffsetMeters = overlay.outgoingLateralOffsetMeters
        val outOffsetGeo = LaneOverlayGeometryHelper.offsetPolylineMeters(outCenter, origin, outOffsetMeters)
        val outOffsetLocal = outOffsetGeo.map { toLocal(it) }
        if (inOffsetLocal.size < 2 || outOffsetLocal.size < 2) return null

        // 3. Join incoming & outgoing offset polylines around their offset-line intersection with a round fillet
        val joinedLocal = joinWithRoundFillet(inOffsetLocal, outOffsetLocal)
        if (joinedLocal.size < 2) return null

        val joinedGeo = joinedLocal.map { fromLocal(it) }
        val tip = joinedGeo.last()
        val prev = joinedGeo[joinedGeo.lastIndex - 1]
        val bearing = GeoMath.initialBearingDegrees(prev, tip).toFloat()
        return ManeuverArrowData(
            points = joinedGeo,
            tip = tip,
            tipBearingDegrees = bearing
        )
    }

    private fun joinWithRoundFillet(
        inPts: List<Pt2>,
        outPts: List<Pt2>
    ): List<Pt2> {
        val a = inPts.last()
        val aPrev = inPts[inPts.lastIndex - 1]
        val b = outPts.first()
        val bNext = outPts[1]

        val t1x = a.x - aPrev.x
        val t1y = a.y - aPrev.y
        val l1 = hypot(t1x, t1y)
        val t2x = bNext.x - b.x
        val t2y = bNext.y - b.y
        val l2 = hypot(t2x, t2y)
        if (l1 < 1e-4 || l2 < 1e-4) return inPts + outPts

        val u1x = t1x / l1
        val u1y = t1y / l1
        val u2x = t2x / l2
        val u2y = t2y / l2

        val cross = u1x * u2y - u1y * u2x
        val inTotal = polylineLength(inPts)
        val outTotal = polylineLength(outPts)

        // Straight / very shallow turn: smooth blend between A and B
        if (abs(cross) < 0.12) {
            val mid = Pt2((a.x + b.x) * 0.5, (a.y + b.y) * 0.5)
            val result = ArrayList<Pt2>(inPts.size + outPts.size + 1)
            result.addAll(inPts)
            if (hypot(a.x - b.x, a.y - b.y) > 0.2) result.add(mid)
            result.addAll(outPts)
            return deduplicateClose(result)
        }

        val dx = b.x - a.x
        val dy = b.y - a.y
        val rawS1 = (dx * u2y - dy * u2x) / cross
        val rawS2 = (dx * u1y - dy * u1x) / cross

        // Guard against extreme overshoot on very shallow angles
        if (abs(rawS1) > 25.0 || abs(rawS2) > 25.0) {
            return deduplicateClose(inPts + outPts)
        }

        val corner = Pt2(a.x + rawS1 * u1x, a.y + rawS1 * u1y)

        // Available length along incoming line up to corner, and along outgoing line past corner
        val availIn = inTotal + rawS1
        val availOut = outTotal - rawS2
        if (availIn <= 0.5 || availOut <= 0.5) {
            val result = ArrayList<Pt2>(inPts.size + outPts.size + 1)
            result.addAll(inPts)
            result.add(corner)
            result.addAll(outPts)
            return deduplicateClose(result)
        }

        val r = minOf(FILLET_RADIUS_METERS, availIn * 0.45, availOut * 0.45)

        // Trim or extend incoming polyline to end at `s1 - r` relative to `a`
        val inEndFromStart = availIn - r
        val trimmedIn = if (inEndFromStart <= inTotal) {
            prefixByDistance(inPts, inEndFromStart)
        } else {
            val extra = inEndFromStart - inTotal
            inPts + Pt2(a.x + u1x * extra, a.y + u1y * extra)
        }

        // Trim or extend outgoing polyline to start at `s2 + r` relative to `b`
        val outStartOffset = rawS2 + r
        val trimmedOut = if (outStartOffset >= 0.0) {
            suffixAfterDistance(outPts, outStartOffset)
        } else {
            val leadPt = Pt2(b.x + u2x * outStartOffset, b.y + u2y * outStartOffset)
            listOf(leadPt) + outPts
        }

        val p0 = trimmedIn.last()
        val p2 = trimmedOut.first()

        val result = ArrayList<Pt2>(trimmedIn.size + FILLET_STEPS + trimmedOut.size)
        result.addAll(trimmedIn)
        for (step in 1 until FILLET_STEPS) {
            val u = step.toDouble() / FILLET_STEPS.toDouble()
            val inv = 1.0 - u
            val fx = inv * inv * p0.x + 2.0 * inv * u * corner.x + u * u * p2.x
            val fy = inv * inv * p0.y + 2.0 * inv * u * corner.y + u * u * p2.y
            result.add(Pt2(fx, fy))
        }
        result.addAll(trimmedOut)
        return deduplicateClose(result)
    }

    private fun polylineLength(pts: List<Pt2>): Double {
        var sum = 0.0
        for (i in 1 until pts.size) {
            sum += hypot(pts[i].x - pts[i - 1].x, pts[i].y - pts[i - 1].y)
        }
        return sum
    }

    private fun prefixByDistance(pts: List<Pt2>, targetDist: Double): List<Pt2> {
        if (pts.size < 2 || targetDist <= 0.0) return listOf(pts.first())
        val out = ArrayList<Pt2>(pts.size)
        out.add(pts.first())
        var acc = 0.0
        for (i in 1 until pts.size) {
            val seg = hypot(pts[i].x - pts[i - 1].x, pts[i].y - pts[i - 1].y)
            if (seg <= 1e-6) continue
            if (acc + seg >= targetDist) {
                val frac = ((targetDist - acc) / seg).coerceIn(0.0, 1.0)
                out.add(Pt2(
                    pts[i - 1].x + (pts[i].x - pts[i - 1].x) * frac,
                    pts[i - 1].y + (pts[i].y - pts[i - 1].y) * frac
                ))
                return out
            }
            out.add(pts[i])
            acc += seg
        }
        return out
    }

    private fun suffixAfterDistance(pts: List<Pt2>, skipDist: Double): List<Pt2> {
        if (pts.size < 2 || skipDist <= 0.0) return pts
        var acc = 0.0
        for (i in 1 until pts.size) {
            val seg = hypot(pts[i].x - pts[i - 1].x, pts[i].y - pts[i - 1].y)
            if (seg <= 1e-6) continue
            if (acc + seg >= skipDist) {
                val frac = ((skipDist - acc) / seg).coerceIn(0.0, 1.0)
                val startPt = Pt2(
                    pts[i - 1].x + (pts[i].x - pts[i - 1].x) * frac,
                    pts[i - 1].y + (pts[i].y - pts[i - 1].y) * frac
                )
                val out = ArrayList<Pt2>(pts.size - i + 1)
                out.add(startPt)
                for (k in i until pts.size) out.add(pts[k])
                return out
            }
            acc += seg
        }
        return listOf(pts.last())
    }

    private fun deduplicateClose(pts: List<Pt2>): List<Pt2> {
        if (pts.size < 2) return pts
        val out = ArrayList<Pt2>(pts.size)
        out.add(pts.first())
        for (i in 1 until pts.size) {
            val prev = out.last()
            if (hypot(pts[i].x - prev.x, pts[i].y - prev.y) > 0.05) {
                out.add(pts[i])
            }
        }
        if (out.size < 2 && pts.size >= 2) out.add(pts.last())
        return out
    }
}

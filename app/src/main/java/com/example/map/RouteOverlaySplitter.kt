package com.example.map

import com.example.navigation.LatLon

/**
 * V2: Pure-Kotlin geometry & zoom-width calculations for the redesigned on-map lane overlay:
 * - 1.5x lane width stops (zoom 18 = 22.8 px >= 22 px) and opaque road base width math.
 * - Separator & outer edge line width stops (2 px at zoom 16 up to 4 px at zoom 19).
 * - Splitting the remaining active route polyline around the lane-overlay segment so the
 *   normal blue route line and route chevrons are hidden along the overlay and resume after it.
 */
object RouteOverlaySplitter {

    val OLD_LANE_WIDTH_STOPS: List<Pair<Int, Float>> = listOf(
        16 to 4.0f,
        17 to 7.8f,
        18 to 15.2f,
        19 to 30.0f,
        20 to 58.0f
    )

    const val WIDTH_SCALE_MULTIPLIER = 1.5f

    /** Every stop is 1.5x the previous stop (zoom 18 = 22.8 px >= 22 px). */
    val LANE_WIDTH_STOPS: List<Pair<Int, Float>> = OLD_LANE_WIDTH_STOPS.map { (z, w) ->
        z to (w * WIDTH_SCALE_MULTIPLIER)
    }

    /** White dashed lane separators and solid outer edges: 2 px at zoom 16 up to 4 px at zoom 19. */
    val SEPARATOR_WIDTH_STOPS: List<Pair<Int, Float>> = listOf(
        16 to 2.0f,
        17 to 2.65f,
        18 to 3.3f,
        19 to 4.0f,
        20 to 4.6f
    )

    /** Total outer edge margin (2 * single edge margin) added to `laneCount * laneWidth` for the opaque road base. */
    val ROAD_BASE_EXTRA_MARGIN_STOPS: List<Pair<Int, Float>> = listOf(
        16 to 4.0f,
        17 to 5.2f,
        18 to 6.8f,
        19 to 8.4f,
        20 to 10.0f
    )

    fun laneWidthAtZoom(zoom: Double): Float = interpolateStops(LANE_WIDTH_STOPS, zoom)

    fun separatorWidthAtZoom(zoom: Double): Float = interpolateStops(SEPARATOR_WIDTH_STOPS, zoom)

    fun roadBaseExtraMarginAtZoom(zoom: Double): Float = interpolateStops(ROAD_BASE_EXTRA_MARGIN_STOPS, zoom)

    fun roadBaseWidthAtZoom(zoom: Double, laneCount: Int): Float {
        if (laneCount <= 0) return 0f
        return laneCount * laneWidthAtZoom(zoom) + roadBaseExtraMarginAtZoom(zoom)
    }

    /**
     * Splits the remaining route (`snappedShapeIndex..shape.lastIndex`) into 0, 1, or 2 polylines
     * with the lane-overlay segment (`overlay.overlayStartShapeIndex..overlay.overlayEndShapeIndex`)
     * excluded so the regular blue route line and chevrons never run underneath the lane overlay.
     *
     * When [overlay] is null or has no valid shape span, returns the single remaining route polyline.
     */
    fun splitRemainingRouteExcludingOverlay(
        shape: List<LatLon>,
        snappedShapeIndex: Int,
        overlay: LaneOverlayData?
    ): List<List<LatLon>> {
        if (shape.size < 2) return emptyList()
        val splitIdx = snappedShapeIndex.coerceIn(0, shape.lastIndex)
        if (splitIdx >= shape.lastIndex) return emptyList()

        if (overlay == null || overlay.overlayStartShapeIndex < 0 || overlay.overlayEndShapeIndex < 0) {
            return listOf(shape.subList(splitIdx, shape.size))
        }

        val ovStart = overlay.overlayStartShapeIndex.coerceIn(0, shape.lastIndex)
        val ovEnd = overlay.overlayEndShapeIndex.coerceIn(ovStart, shape.lastIndex)
        val startPt = overlay.overlayStartPoint
        val endPt = overlay.overlayEndPoint

        val segments = ArrayList<List<LatLon>>(2)

        // 1. Segment BEFORE the lane overlay (if driver is still ahead of overlay start)
        if (splitIdx < ovStart) {
            val before = ArrayList<LatLon>(ovStart - splitIdx + 2)
            for (i in splitIdx..ovStart) {
                before.add(shape[i])
            }
            if (startPt != null && !isSamePoint(before.last(), startPt)) {
                before.add(startPt)
            }
            if (before.size >= 2) {
                segments.add(before)
            }
        } else if (splitIdx == ovStart && startPt != null && !isSamePoint(shape[splitIdx], startPt)) {
            segments.add(listOf(shape[splitIdx], startPt))
        }

        // 2. Segment AFTER the lane overlay (continues smoothly past the maneuver)
        val resumeIdx = maxOf(splitIdx, ovEnd)
        if (resumeIdx < shape.lastIndex) {
            val after = ArrayList<LatLon>(shape.size - resumeIdx + 1)
            if (splitIdx <= ovEnd && endPt != null && !isSamePoint(endPt, shape[resumeIdx])) {
                after.add(endPt)
            }
            for (i in resumeIdx until shape.size) {
                after.add(shape[i])
            }
            if (after.size >= 2) {
                segments.add(after)
            }
        }

        return segments
    }

    private fun interpolateStops(stops: List<Pair<Int, Float>>, zoom: Double): Float {
        if (stops.isEmpty()) return 0f
        if (zoom <= stops.first().first) return stops.first().second
        if (zoom >= stops.last().first) return stops.last().second
        for (i in 0 until stops.lastIndex) {
            val (z0, v0) = stops[i]
            val (z1, v1) = stops[i + 1]
            if (zoom >= z0 && zoom <= z1) {
                val frac = ((zoom - z0) / (z1 - z0)).toFloat().coerceIn(0f, 1f)
                return v0 + (v1 - v0) * frac
            }
        }
        return stops.last().second
    }

    private fun isSamePoint(a: LatLon, b: LatLon): Boolean =
        kotlin.math.abs(a.lat - b.lat) < 1e-6 && kotlin.math.abs(a.lon - b.lon) < 1e-6
}

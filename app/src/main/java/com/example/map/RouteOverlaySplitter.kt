package com.example.map

import com.example.data.search.OfflinePlaceSearchEngine
import com.example.navigation.LatLon
import com.example.navigation.OfflineRoute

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

    // L3: Maximum hidden route distance around a maneuver; outside this span the blue route line stays drawn.
    const val MAX_HIDE_BEFORE_HIGHWAY_METERS = 1000.0
    const val MAX_HIDE_BEFORE_CITY_METERS = 600.0
    const val MAX_HIDE_AFTER_MANEUVER_METERS = 60.0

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
        if (ovStart >= ovEnd || splitIdx >= ovEnd) {
            return listOf(shape.subList(splitIdx, shape.size))
        }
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
            if (splitIdx < ovEnd && endPt != null && !isSamePoint(endPt, shape[resumeIdx])) {
                after.add(endPt)
            }
            for (i in resumeIdx until shape.size) {
                after.add(shape[i])
            }
            if (after.size >= 2) {
                segments.add(after)
            }
        } else if (resumeIdx == shape.lastIndex && splitIdx < ovEnd && endPt != null && !isSamePoint(endPt, shape[resumeIdx])) {
            segments.add(listOf(endPt, shape[resumeIdx]))
        }

        return segments
    }

    /**
     * L2: Extracts the exact route polyline removed by [splitRemainingRouteExcludingOverlay],
     * clipped to the remaining route ahead of [snappedShapeIndex].
     *
     * Rendered in the `"route-overlay-gap"` layer with `maxZoom = LaneMapLayerHelper.LANE_OVERLAY_MIN_ZOOM`
     * so below zoom 15 the blue route line is completely continuous with zero white gaps.
     * Returns emptyList() when [overlay] is null, invalid, or already behind [snappedShapeIndex].
     */
    fun extractOverlayGap(
        shape: List<LatLon>,
        snappedShapeIndex: Int,
        overlay: LaneOverlayData?
    ): List<LatLon> {
        if (shape.size < 2 || overlay == null) return emptyList()
        if (overlay.overlayStartShapeIndex < 0 || overlay.overlayEndShapeIndex < 0) return emptyList()

        val splitIdx = snappedShapeIndex.coerceIn(0, shape.lastIndex)
        if (splitIdx >= shape.lastIndex) return emptyList()

        val ovStart = overlay.overlayStartShapeIndex.coerceIn(0, shape.lastIndex)
        val ovEnd = overlay.overlayEndShapeIndex.coerceIn(ovStart, shape.lastIndex)
        if (ovStart >= ovEnd || splitIdx >= ovEnd) return emptyList()

        val startPt = overlay.overlayStartPoint
        val endPt = overlay.overlayEndPoint

        val gap = ArrayList<LatLon>(ovEnd - maxOf(splitIdx, ovStart) + 3)

        // Start of gap matches the exact end of `before` (or `shape[splitIdx]` when already inside overlay)
        val firstVertexIdx: Int
        if (splitIdx <= ovStart) {
            val gapStart = startPt ?: shape[ovStart]
            gap.add(gapStart)
            firstVertexIdx = ovStart + 1
        } else {
            gap.add(shape[splitIdx])
            firstVertexIdx = splitIdx + 1
        }

        // Intermediate shape vertices strictly inside the gap
        for (i in firstVertexIdx until ovEnd) {
            val pt = shape[i]
            if (!isSamePoint(gap.last(), pt)) {
                gap.add(pt)
            }
        }

        // End of gap matches the exact start of `after`
        val gapEnd = if (endPt != null && !isSamePoint(endPt, shape[ovEnd])) {
            endPt
        } else {
            shape[ovEnd]
        }
        if (!isSamePoint(gap.last(), gapEnd)) {
            gap.add(gapEnd)
        }

        return if (gap.size >= 2) gap else emptyList()
    }

    /**
     * L3 & L4: Never hides the blue route line without something drawn in its place.
     *
     * Returns null (keeping the full route line intact) whenever:
     * - not actively navigating (route preview never splits),
     * - lane highlight on map is OFF,
     * - lane overlay layers failed to register / style is not loaded,
     * - overlay is null, has no lane features with >= 2 points, or has < 2 road base points.
     *
     * Otherwise clamps the hidden route span to at most [MAX_HIDE_BEFORE_HIGHWAY_METERS] (1000 m)
     * before a highway maneuver, [MAX_HIDE_BEFORE_CITY_METERS] (600 m) before a city maneuver,
     * and [MAX_HIDE_AFTER_MANEUVER_METERS] (60 m) after the maneuver point.
     */
    fun resolveEffectiveOverlayForSplit(
        route: OfflineRoute?,
        overlay: LaneOverlayData?,
        isNavigating: Boolean,
        laneHighlightEnabled: Boolean,
        laneLayersReady: Boolean
    ): LaneOverlayData? {
        if (!isNavigating || !laneHighlightEnabled || !laneLayersReady) return null
        if (route == null || route.shape.size < 2 || overlay == null) return null
        if (overlay.lanes.isEmpty() || overlay.lanes.none { it.points.size >= 2 }) return null
        if (overlay.roadBasePoints.size < 2) return null
        if (overlay.overlayStartShapeIndex < 0 || overlay.overlayEndShapeIndex < 0) return null

        val shape = route.shape
        var startIdx = overlay.overlayStartShapeIndex.coerceIn(0, shape.lastIndex)
        var endIdx = overlay.overlayEndShapeIndex.coerceIn(startIdx, shape.lastIndex)
        if (startIdx >= endIdx) return null
        var startPt = overlay.overlayStartPoint
        var endPt = overlay.overlayEndPoint

        val maneuver = route.maneuvers.firstOrNull { it.index == overlay.maneuverIndex }
        val pivotIdx = (maneuver?.beginShapeIndex ?: endIdx).coerceIn(0, shape.lastIndex)
        val isHighway = maneuver?.isHighwayRoad == true || maneuver?.isHighwayExitOrSplit == true
        val maxBefore = if (isHighway) MAX_HIDE_BEFORE_HIGHWAY_METERS else MAX_HIDE_BEFORE_CITY_METERS
        val maxAfter = MAX_HIDE_AFTER_MANEUVER_METERS

        if (startIdx < pivotIdx) {
            val distBefore = distanceBeforePivot(shape, startIdx, startPt, pivotIdx)
            if (distBefore > maxBefore + 0.05) {
                val clampedBefore = LaneOverlayGeometryHelper.collectBackwardWithIndex(shape, pivotIdx, maxBefore)
                startIdx = clampedBefore.boundaryShapeIndex.coerceIn(0, pivotIdx)
                startPt = clampedBefore.points.firstOrNull() ?: shape[startIdx]
            }
        }

        if (endIdx > pivotIdx) {
            val distAfter = distanceAfterPivot(shape, pivotIdx, endIdx, endPt)
            if (distAfter > maxAfter + 0.05) {
                val clampedAfter = LaneOverlayGeometryHelper.collectForwardWithIndex(shape, pivotIdx, maxAfter)
                endIdx = clampedAfter.boundaryShapeIndex.coerceIn(pivotIdx, shape.lastIndex)
                endPt = clampedAfter.points.lastOrNull() ?: shape[endIdx]
            }
        }

        if (startIdx >= endIdx) return null
        return overlay.copy(
            overlayStartShapeIndex = startIdx,
            overlayEndShapeIndex = endIdx,
            overlayStartPoint = startPt,
            overlayEndPoint = endPt
        )
    }

    private fun distanceBeforePivot(
        shape: List<LatLon>,
        startIdx: Int,
        startPt: LatLon?,
        pivotIdx: Int
    ): Double {
        if (startIdx >= pivotIdx) return 0.0
        var sum = 0.0
        val firstVertex: Int
        if (startPt != null && !isSamePoint(shape[startIdx], startPt)) {
            val nextIdx = (startIdx + 1).coerceAtMost(pivotIdx)
            sum += OfflinePlaceSearchEngine.haversineMeters(
                startPt.lat, startPt.lon, shape[nextIdx].lat, shape[nextIdx].lon
            )
            firstVertex = nextIdx
        } else {
            firstVertex = startIdx
        }
        for (i in firstVertex until pivotIdx) {
            sum += OfflinePlaceSearchEngine.haversineMeters(
                shape[i].lat, shape[i].lon, shape[i + 1].lat, shape[i + 1].lon
            )
        }
        return sum
    }

    private fun distanceAfterPivot(
        shape: List<LatLon>,
        pivotIdx: Int,
        endIdx: Int,
        endPt: LatLon?
    ): Double {
        if (endIdx <= pivotIdx) return 0.0
        var sum = 0.0
        val lastFullVertex = if (endPt != null && !isSamePoint(endPt, shape[endIdx])) {
            (endIdx - 1).coerceAtLeast(pivotIdx)
        } else {
            endIdx
        }
        for (i in pivotIdx until lastFullVertex) {
            sum += OfflinePlaceSearchEngine.haversineMeters(
                shape[i].lat, shape[i].lon, shape[i + 1].lat, shape[i + 1].lon
            )
        }
        if (endPt != null && !isSamePoint(endPt, shape[endIdx])) {
            sum += OfflinePlaceSearchEngine.haversineMeters(
                shape[lastFullVertex].lat, shape[lastFullVertex].lon, endPt.lat, endPt.lon
            )
        }
        return sum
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

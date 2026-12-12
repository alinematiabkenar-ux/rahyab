package com.example.map

import com.example.navigation.GeoMath
import com.example.navigation.LatLon
import com.example.navigation.OfflineRoute
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * P2: Display-only lateral vehicle marker & follow-camera shift along an active lane overlay.
 *
 * Pure Kotlin (zero Android dependencies) so smoothstep transitions, perpendicular shifting
 * with the overlay's local tangent-plane origin, and 0.4 s zoom-out fade are fully unit-tested.
 * NEVER mutates snapping, route progress, off-route state, voice timing, or lane confidence.
 */
class LaneDisplayShiftController {

    data class DisplayShiftDelta(
        val dLat: Double,
        val dLon: Double,
        val appliedOffsetMeters: Double,
        val isAnimatingFade: Boolean
    )

    data class RouteProjection(
        val progressMeters: Double,
        val routeBearingDeg: Double,
        val projectedPoint: LatLon
    )

    private var initialized: Boolean = false
    private var zoomFactor: Double = 0.0
    private var lastTickMs: Long = 0L
    private var lastFullDLat: Double = 0.0
    private var lastFullDLon: Double = 0.0
    private var lastRawOffsetMeters: Double = 0.0
    private var lastOverlayVisible: Boolean = false

    fun reset() {
        initialized = false
        zoomFactor = 0.0
        lastTickMs = 0L
        lastFullDLat = 0.0
        lastFullDLon = 0.0
        lastRawOffsetMeters = 0.0
        lastOverlayVisible = false
    }

    /**
     * Returns true if a zoom change crossed [MIN_VISIBLE_ZOOM] or a fade animation is active,
     * signaling the caller to pump the Choreographer frame loop even when the car is stationary.
     */
    fun onZoomObserved(
        zoom: Double,
        hasActiveOverlay: Boolean,
        minVisibleZoom: Double = MIN_VISIBLE_ZOOM
    ): Boolean {
        val visibleNow = hasActiveOverlay && zoom >= minVisibleZoom
        val crossed = visibleNow != lastOverlayVisible
        return crossed || (zoomFactor > 0.0 && zoomFactor < 1.0) || (!visibleNow && zoomFactor > 0.0)
    }

    /**
     * Computes the display-only `(dLat, dLon)` lateral shift for BOTH the vehicle marker and
     * follow camera on frame [nowMs] at camera [zoom].
     */
    fun computeShift(
        nowMs: Long,
        zoom: Double,
        route: OfflineRoute?,
        overlay: LaneOverlayData?,
        markerLat: Double,
        markerLon: Double,
        markerBearingDeg: Float,
        snappedShapeIndex: Int,
        minVisibleZoom: Double = MIN_VISIBLE_ZOOM
    ): DisplayShiftDelta {
        val overlayVisible = route != null &&
            overlay != null &&
            overlay.displayLaneIndex >= 0 &&
            zoom >= minVisibleZoom

        if (!initialized) {
            initialized = true
            lastTickMs = nowMs
            zoomFactor = if (overlayVisible) 1.0 else 0.0
        } else {
            val dtMs = (nowMs - lastTickMs).coerceAtLeast(0L)
            lastTickMs = nowMs
            val step = dtMs.toDouble() / ZOOM_FADE_DURATION_MS.toDouble()
            zoomFactor = if (overlayVisible) {
                (zoomFactor + step).coerceAtMost(1.0)
            } else {
                (zoomFactor - step).coerceAtLeast(0.0)
            }
        }
        lastOverlayVisible = overlayVisible

        if (route != null && overlay != null && overlayVisible) {
            val markerPt = LatLon(markerLat, markerLon)
            val proj = projectOnRouteLocal(route, markerPt, snappedShapeIndex, overlay)
            val progressMeters = proj?.progressMeters ?: route.geoIndex.progressMeters(snappedShapeIndex, markerPt)
            val bearingDeg = proj?.routeBearingDeg ?: markerBearingDeg.toDouble()
            val rawOffset = computeOverlayLateralOffsetMeters(overlay, progressMeters)
            val origin = overlay.origin ?: markerPt
            val shifted = shiftPointPerpendicular(markerPt, bearingDeg, origin, rawOffset)
            lastFullDLat = shifted.lat - markerLat
            lastFullDLon = shifted.lon - markerLon
            lastRawOffsetMeters = rawOffset

            val blend = smoothstep(zoomFactor)
            val animating = zoomFactor < 1.0
            return DisplayShiftDelta(
                dLat = lastFullDLat * blend,
                dLon = lastFullDLon * blend,
                appliedOffsetMeters = rawOffset * blend,
                isAnimatingFade = animating
            )
        }

        if (zoomFactor > 0.0 && (abs(lastFullDLat) > 1e-12 || abs(lastFullDLon) > 1e-12)) {
            val blend = smoothstep(zoomFactor)
            return DisplayShiftDelta(
                dLat = lastFullDLat * blend,
                dLon = lastFullDLon * blend,
                appliedOffsetMeters = lastRawOffsetMeters * blend,
                isAnimatingFade = true
            )
        }

        lastFullDLat = 0.0
        lastFullDLon = 0.0
        lastRawOffsetMeters = 0.0
        return DisplayShiftDelta(0.0, 0.0, 0.0, isAnimatingFade = false)
    }

    companion object {
        const val ENTRY_TRANSITION_METERS = 35.0
        const val EXIT_TRANSITION_METERS = 25.0
        const val ZOOM_FADE_DURATION_MS = 400L
        const val MIN_VISIBLE_ZOOM = LaneMapLayerHelper.LANE_OVERLAY_MIN_ZOOM.toDouble()

        fun smoothstep(x: Double): Double {
            val t = x.coerceIn(0.0, 1.0)
            return t * t * (3.0 - 2.0 * t)
        }

        /**
         * Computes the lateral offset in meters along the route:
         * - Before [overlayStartProgressMeters]: `0.0`
         * - First [ENTRY_TRANSITION_METERS] (35 m) of overlay: smoothstep `0 -> displayOffsetMeters`
         * - Main approach up to [pivotProgressMeters]: full `displayOffsetMeters`
         * - First [EXIT_TRANSITION_METERS] (25 m) past pivot: smoothstep to [outgoingOffsetMeters]
         *   (when [keepOutgoingOffset] is true and within [overlayEndProgressMeters]) or back to `0.0`.
         */
        fun computeAlongRouteLateralOffsetMeters(
            progressMeters: Double,
            overlayStartProgressMeters: Double,
            pivotProgressMeters: Double,
            displayOffsetMeters: Double,
            outgoingOffsetMeters: Double = 0.0,
            keepOutgoingOffset: Boolean = false,
            overlayEndProgressMeters: Double = Double.POSITIVE_INFINITY
        ): Double {
            if (abs(displayOffsetMeters) < 1e-6 && (!keepOutgoingOffset || abs(outgoingOffsetMeters) < 1e-6)) {
                return 0.0
            }
            if (progressMeters <= overlayStartProgressMeters) return 0.0

            val approachLen = (pivotProgressMeters - overlayStartProgressMeters).coerceAtLeast(1.0)
            val entrySpan = minOf(ENTRY_TRANSITION_METERS, approachLen)
            if (progressMeters < overlayStartProgressMeters + entrySpan) {
                val frac = (progressMeters - overlayStartProgressMeters) / entrySpan
                return displayOffsetMeters * smoothstep(frac)
            }
            if (progressMeters <= pivotProgressMeters) {
                return displayOffsetMeters
            }
            val distPast = progressMeters - pivotProgressMeters
            val targetAfter = if (keepOutgoingOffset && progressMeters <= overlayEndProgressMeters) {
                outgoingOffsetMeters
            } else {
                0.0
            }
            val exitFrac = smoothstep(distPast / EXIT_TRANSITION_METERS)
            return displayOffsetMeters + (targetAfter - displayOffsetMeters) * exitFrac
        }

        fun computeOverlayLateralOffsetMeters(
            overlay: LaneOverlayData,
            progressMeters: Double
        ): Double {
            if (overlay.displayLaneIndex < 0) return 0.0
            val keepOutgoing = !overlay.outgoingIsOneWay &&
                overlay.overlayEndProgressMeters > overlay.pivotProgressMeters
            return computeAlongRouteLateralOffsetMeters(
                progressMeters = progressMeters,
                overlayStartProgressMeters = overlay.overlayStartProgressMeters,
                pivotProgressMeters = overlay.pivotProgressMeters,
                displayOffsetMeters = overlay.displayLaneOffsetMeters,
                outgoingOffsetMeters = overlay.outgoingLateralOffsetMeters,
                keepOutgoingOffset = keepOutgoing,
                overlayEndProgressMeters = overlay.overlayEndProgressMeters
            )
        }

        /**
         * Shifts [routePoint] perpendicular to [routeBearingDeg] by [rightOffsetMeters] on the
         * EXACT same local tangent plane around [origin] used by [LaneOverlayGeometryHelper].
         */
        fun shiftPointPerpendicular(
            routePoint: LatLon,
            routeBearingDeg: Double,
            origin: LatLon,
            rightOffsetMeters: Double
        ): LatLon {
            if (abs(rightOffsetMeters) < 1e-6) return routePoint
            val mLat = GeoMath.metersPerDegreeLat(origin.lat)
            val mLon = GeoMath.metersPerDegreeLon(origin.lat)
            val rad = Math.toRadians(routeBearingDeg)
            val nx = cos(rad)
            val ny = -sin(rad)
            val x = (routePoint.lon - origin.lon) * mLon + nx * rightOffsetMeters
            val y = (routePoint.lat - origin.lat) * mLat + ny * rightOffsetMeters
            return LatLon(
                lat = origin.lat + y / mLat,
                lon = origin.lon + x / mLon
            )
        }

        /**
         * Projects [point] onto the local route segments around [hintShapeIndex] (covering the active
         * [overlay] span) to obtain continuous along-route progress and exact segment bearing.
         */
        fun projectOnRouteLocal(
            route: OfflineRoute,
            point: LatLon,
            hintShapeIndex: Int,
            overlay: LaneOverlayData? = null
        ): RouteProjection? {
            val shape = route.shape
            if (shape.size < 2) return null
            val lastSeg = shape.lastIndex - 1
            val safeHint = hintShapeIndex.coerceIn(0, lastSeg)
            val startSeg = if (overlay != null && overlay.overlayStartShapeIndex >= 0) {
                minOf(safeHint - 4, overlay.overlayStartShapeIndex - 2).coerceIn(0, lastSeg)
            } else {
                (safeHint - 6).coerceIn(0, lastSeg)
            }
            val endSeg = if (overlay != null && overlay.overlayEndShapeIndex >= 0) {
                maxOf(safeHint + 4, overlay.overlayEndShapeIndex + 2).coerceIn(0, lastSeg)
            } else {
                (safeHint + 6).coerceIn(0, lastSeg)
            }

            var bestDistSq = Double.POSITIVE_INFINITY
            var bestSeg = safeHint
            var bestFrac = 0.0
            var bestProj = shape[safeHint]

            for (seg in startSeg..endSeg) {
                val a = shape[seg]
                val b = shape[seg + 1]
                val localB = GeoMath.toLocalEastNorth(a, b)
                val localP = GeoMath.toLocalEastNorth(a, point)
                val lenSq = localB.eastMeters * localB.eastMeters + localB.northMeters * localB.northMeters
                val frac = if (lenSq > 1e-9) {
                    ((localP.eastMeters * localB.eastMeters + localP.northMeters * localB.northMeters) / lenSq)
                        .coerceIn(0.0, 1.0)
                } else {
                    0.0
                }
                val projE = localB.eastMeters * frac
                val projN = localB.northMeters * frac
                val de = localP.eastMeters - projE
                val dn = localP.northMeters - projN
                val distSq = de * de + dn * dn
                if (distSq < bestDistSq) {
                    bestDistSq = distSq
                    bestSeg = seg
                    bestFrac = frac
                    bestProj = LatLon(
                        lat = a.lat + (b.lat - a.lat) * frac,
                        lon = a.lon + (b.lon - a.lon) * frac
                    )
                }
            }

            val baseDist = route.geoIndex.vertexProgressMeters(bestSeg)
            val segLen = route.geoIndex.distanceBetweenVertices(bestSeg, bestSeg + 1)
            val bearing = GeoMath.initialBearingDegrees(shape[bestSeg], shape[bestSeg + 1])
            return RouteProjection(
                progressMeters = baseDist + segLen * bestFrac,
                routeBearingDeg = bearing,
                projectedPoint = bestProj
            )
        }

        /**
         * P4: Builds a smoothstep S-curve connector from the route centerline at overlay start
         * to the display lane center [ENTRY_TRANSITION_METERS] (35 m) later — matching the exact
         * smoothstep path followed by the shifted vehicle marker.
         */
        fun buildLaneChangeConnector(
            centerLine: List<LatLon>,
            pivotLocalIndex: Int,
            origin: LatLon,
            displayLaneOffsetMeters: Double,
            entryMeters: Double = ENTRY_TRANSITION_METERS,
            sampleStepMeters: Double = 2.5
        ): List<LatLon> {
            if (abs(displayLaneOffsetMeters) < 0.1 || centerLine.size < 2 || pivotLocalIndex <= 0) {
                return emptyList()
            }
            val safePivot = pivotLocalIndex.coerceIn(1, centerLine.lastIndex)
            val cum = DoubleArray(safePivot + 1)
            for (i in 1..safePivot) {
                cum[i] = cum[i - 1] + GeoMath.haversineMeters(
                    centerLine[i - 1].lat, centerLine[i - 1].lon,
                    centerLine[i].lat, centerLine[i].lon
                )
            }
            val approachLen = cum[safePivot]
            val span = minOf(entryMeters, approachLen)
            if (span < 2.0) return emptyList()

            val steps = (span / sampleStepMeters).toInt().coerceIn(6, 24)
            val out = ArrayList<LatLon>(steps + 1)
            var segIdx = 0
            for (k in 0..steps) {
                val targetDist = span * (k.toDouble() / steps.toDouble())
                while (segIdx < safePivot - 1 && cum[segIdx + 1] < targetDist) {
                    segIdx++
                }
                val segLen = (cum[segIdx + 1] - cum[segIdx]).coerceAtLeast(1e-6)
                val frac = ((targetDist - cum[segIdx]) / segLen).coerceIn(0.0, 1.0)
                val a = centerLine[segIdx]
                val b = centerLine[segIdx + 1]
                val pt = LatLon(a.lat + (b.lat - a.lat) * frac, a.lon + (b.lon - a.lon) * frac)
                val bearingDeg = GeoMath.initialBearingDegrees(a, b)
                val offsetM = displayLaneOffsetMeters * smoothstep(targetDist / span)
                out.add(shiftPointPerpendicular(pt, bearingDeg, origin, offsetM))
            }
            return out
        }
    }
}

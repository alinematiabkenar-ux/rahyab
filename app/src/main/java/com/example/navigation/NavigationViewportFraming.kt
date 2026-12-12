package com.example.navigation

import com.example.car.CarViewDiagnosticsStore
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/**
 * Unobstructed map viewport dimensions and safe marker clearance metrics for Phone and Android Auto.
 * [density] represents the MapLibre surface `pixelRatio` for this specific display (phone MapView
 * pixelRatio vs Android Auto VirtualDisplay pixelRatio).
 */
data class MapViewportMetrics(
    val widthPx: Int,
    val heightPx: Int,
    val insetLeftPx: Int = 0,
    val insetTopPx: Int = 0,
    val insetRightPx: Int = 0,
    val insetBottomPx: Int = 0,
    val density: Float = 1f,
    val markerRadiusPx: Float = 26f * density
) {
    val usableLeft: Float get() = insetLeftPx.coerceIn(0, widthPx).toFloat()
    val usableTop: Float get() = insetTopPx.coerceIn(0, heightPx).toFloat()
    val usableRight: Float get() = (widthPx - insetRightPx).coerceIn(insetLeftPx.coerceIn(0, widthPx), widthPx).toFloat()
    val usableBottom: Float get() = (heightPx - insetBottomPx).coerceIn(insetTopPx.coerceIn(0, heightPx), heightPx).toFloat()
    val usableWidth: Float get() = (usableRight - usableLeft).coerceAtLeast(1f)
    val usableHeight: Float get() = (usableBottom - usableTop).coerceAtLeast(1f)
    val usableWidthDp: Float get() = usableWidth / density.coerceAtLeast(0.75f)
    val usableHeightDp: Float get() = usableHeight / density.coerceAtLeast(0.75f)
    val isLandscape: Boolean get() = widthPx > heightPx
    val isValid: Boolean get() = widthPx > 0 && heightPx > 0

    fun isMarkerFullyInside(pt: ScreenPoint, extraMarginPx: Float = 0f): Boolean {
        val margin = markerRadiusPx + extraMarginPx
        return pt.x.isFinite() && pt.y.isFinite() &&
            pt.x - margin >= usableLeft &&
            pt.x + margin <= usableRight &&
            pt.y - margin >= usableTop &&
            pt.y + margin <= usableBottom
    }
}

data class ScreenPoint(val x: Float, val y: Float)

data class BoundedFocusFraming(
    val cameraTarget: LatLon,
    val zoom: Double,
    val padding: DoubleArray,
    val lookAheadMeters: Double,
    val projectedVehicle: ScreenPoint,
    val vehicleFullyVisible: Boolean
)

/**
 * Pure Web Mercator + 3D perspective camera projection and unobstructed-viewport framing helper.
 *
 * V1 Projection Parity:
 * MapLibre Native Android uses 512 logical-dp tiles at zoom 0, scaled by `2^zoom` and multiplied
 * ONCE by the display's `pixelRatio` (`worldSizePx = 512 * 2^zoom * pixelRatio`).
 * At the equator, zoom 0, pixelRatio 1.0: 40,075,016.686 m / 512 px = 78,271.517 m per pixel.
 * At pixelRatio 2.0: 78,271.517 m = 2.0 px.
 */
object NavigationViewportFraming {

    const val EARTH_CIRCUMFERENCE_METERS = 40_075_016.686
    const val BASE_TILE_SIZE_DP = 512.0
    const val MAPLIBRE_VERTICAL_FOV_DEG = 36.86989764584402 // 2 * atan((h/2) / (1.5*h))
    const val MIN_ADAPTIVE_FOCUS_ZOOM = 14.2
    const val MARKER_SAFETY_MARGIN_DP = 12f
    private const val MAX_MERCATOR_LAT = 85.05112878

    /**
     * Computes MapLibre `[left, top, right, bottom]` camera padding placing the camera anchor
     * centered horizontally in the unobstructed area and vertically at ~64% (normal heading-up),
     * ~70% (Turn Focus), or 50% (north-up), while guaranteeing marker + 12 dp clearance.
     */
    fun computeSafeCameraPadding(
        viewport: MapViewportMetrics,
        anchorLowerThird: Boolean,
        anchorLowerQuarter: Boolean,
        anchorFractionOverride: Double? = null
    ): DoubleArray {
        if (!viewport.isValid) return doubleArrayOf(0.0, 0.0, 0.0, 0.0)
        val padLeft = viewport.usableLeft.toDouble()
        val padRight = (viewport.widthPx - viewport.usableRight).toDouble().coerceAtLeast(0.0)
        val padBottom = (viewport.heightPx - viewport.usableBottom).toDouble().coerceAtLeast(0.0)

        val safeMarginPx = (viewport.markerRadiusPx + MARKER_SAFETY_MARGIN_DP * viewport.density).toDouble()
        val minBottomClearance = (safeMarginPx + 10.0 * viewport.density)
            .coerceAtMost(viewport.usableHeight * 0.45)
        val minTopClearance = (safeMarginPx + 6.0 * viewport.density)
            .coerceAtMost(viewport.usableHeight * 0.45)

        val desiredFraction = anchorFractionOverride ?: when {
            anchorLowerQuarter -> 0.70
            anchorLowerThird -> 0.64
            else -> 0.50
        }
        val minY = viewport.usableTop + minTopClearance
        val maxY = (viewport.usableBottom - minBottomClearance).coerceAtLeast(minY)
        val anchorY = (viewport.usableTop + viewport.usableHeight * desiredFraction).coerceIn(minY, maxY)

        // MapLibre places camera target at anchorY = (heightPx + padTop - padBottom) / 2
        val maxTopPad = (viewport.heightPx - padBottom - viewport.markerRadiusPx * 2.0)
            .coerceAtLeast(viewport.usableTop.toDouble())
        val padTop = (2.0 * anchorY - viewport.heightPx + padBottom)
            .coerceIn(viewport.usableTop.toDouble(), maxTopPad)

        return doubleArrayOf(padLeft, padTop, padRight, padBottom)
    }

    /** Normalized Web Mercator X in [0, 1]. */
    fun mercatorX(lonDeg: Double): Double = (lonDeg + 180.0) / 360.0

    /** Normalized Web Mercator Y in [0, 1] (0 = north pole, 1 = south pole). */
    fun mercatorY(latDeg: Double): Double {
        val clamped = latDeg.coerceIn(-MAX_MERCATOR_LAT, MAX_MERCATOR_LAT)
        val sinLat = sin(Math.toRadians(clamped))
        return 0.5 - ln((1.0 + sinLat) / (1.0 - sinLat)) / (4.0 * PI)
    }

    /** Exact Web Mercator world size in physical pixels for MapLibre Native 512 dp tiles. */
    fun worldSizePx(zoom: Double, pixelRatio: Float): Double =
        BASE_TILE_SIZE_DP * 2.0.pow(zoom) * pixelRatio.coerceAtLeast(0.75f).toDouble()

    /**
     * Projects [point] onto screen pixels for a MapLibre camera at ([cameraLat], [cameraLon]),
     * [zoom], [tiltDeg], [bearingDeg], and [padding] (`[left, top, right, bottom]`).
     * Uses exact Web Mercator world coordinates + MapLibre 3D camera perspective projection.
     */
    fun projectLatLonToScreen(
        point: LatLon,
        cameraLat: Double,
        cameraLon: Double,
        zoom: Double,
        tiltDeg: Double,
        bearingDeg: Double,
        padding: DoubleArray,
        viewport: MapViewportMetrics
    ): ScreenPoint {
        val padLeft = padding.getOrElse(0) { 0.0 }
        val padTop = padding.getOrElse(1) { 0.0 }
        val padRight = padding.getOrElse(2) { 0.0 }
        val padBottom = padding.getOrElse(3) { 0.0 }

        val anchorX = (viewport.widthPx + padLeft - padRight) * 0.5
        val anchorY = (viewport.heightPx + padTop - padBottom) * 0.5

        val worldPx = worldSizePx(zoom, viewport.density)
        var dMercX = mercatorX(point.lon) - mercatorX(cameraLon)
        if (dMercX > 0.5) dMercX -= 1.0 else if (dMercX < -0.5) dMercX += 1.0
        val dMercY = mercatorY(point.lat) - mercatorY(cameraLat)

        val eastPx = dMercX * worldPx
        val northPx = -dMercY * worldPx

        val bearRad = Math.toRadians(bearingDeg)
        val cosB = cos(bearRad)
        val sinB = sin(bearRad)
        val rightPx = eastPx * cosB - northPx * sinB
        val fwdPx = eastPx * sinB + northPx * cosB

        // Un-tilted plane coordinates (+y downward = behind camera target)
        val planeX = rightPx
        val planeY = -fwdPx

        val clampedTiltRad = Math.toRadians(tiltDeg.coerceIn(0.0, 65.0))
        if (clampedTiltRad < 0.001) {
            return ScreenPoint((anchorX + planeX).toFloat(), (anchorY + planeY).toFloat())
        }

        val fovRad = Math.toRadians(MAPLIBRE_VERTICAL_FOV_DEG)
        val cameraDist = (viewport.heightPx.coerceAtLeast(1) * 0.5) / tan(fovRad * 0.5)
        val zCam = (cameraDist - planeY * sin(clampedTiltRad)).coerceAtLeast(cameraDist * 0.10)
        val perspectiveScale = cameraDist / zCam

        val screenX = anchorX + planeX * perspectiveScale
        val screenY = anchorY + planeY * cos(clampedTiltRad) * perspectiveScale
        return ScreenPoint(screenX.toFloat(), screenY.toFloat())
    }

    /**
     * Computes visible forward distance (meters) from [vehicleLoc] along [route] (or along
     * [bearingDeg] ray when [route] is null) until the projected point reaches the top of
     * [viewport]'s unobstructed area.
     */
    fun computeVisibleForwardDistanceMeters(
        vehicleLoc: LatLon,
        cameraLat: Double,
        cameraLon: Double,
        zoom: Double,
        tiltDeg: Double,
        bearingDeg: Double,
        padding: DoubleArray,
        viewport: MapViewportMetrics,
        route: OfflineRoute? = null,
        snappedShapeIndex: Int = 0,
        maxSearchMeters: Double = 3_000.0
    ): Double {
        if (!viewport.isValid) return 0.0
        val topBound = viewport.usableTop
        val leftBound = viewport.usableLeft
        val rightBound = viewport.usableRight
        val bottomBound = viewport.usableBottom

        fun isInsideUsable(pt: ScreenPoint): Boolean =
            pt.x.isFinite() && pt.y.isFinite() &&
                pt.y >= topBound && pt.y <= bottomBound &&
                pt.x >= leftBound && pt.x <= rightBound

        if (route != null && route.shape.size >= 2) {
            val startIdx = snappedShapeIndex.coerceIn(0, route.shape.lastIndex)
            var accum = 0.0
            var prev = vehicleLoc
            var lastVisibleDist = 0.0
            for (i in (startIdx + 1)..route.shape.lastIndex) {
                val next = route.shape[i]
                val segLen = GeoMath.haversineMeters(prev.lat, prev.lon, next.lat, next.lon)
                if (segLen < 0.2) continue
                val steps = (segLen / 10.0).toInt().coerceIn(1, 20)
                for (s in 1..steps) {
                    val f = s.toDouble() / steps.toDouble()
                    val sample = LatLon(prev.lat + (next.lat - prev.lat) * f, prev.lon + (next.lon - prev.lon) * f)
                    val d = accum + segLen * f
                    val pt = projectLatLonToScreen(sample, cameraLat, cameraLon, zoom, tiltDeg, bearingDeg, padding, viewport)
                    if (isInsideUsable(pt)) {
                        lastVisibleDist = d
                    } else if (d > 5.0) {
                        return lastVisibleDist
                    }
                    if (d >= maxSearchMeters) return maxSearchMeters
                }
                accum += segLen
                prev = next
            }
            return lastVisibleDist
        }

        // Free-drive: binary search along forward bearing ray
        var lo = 0.0
        var hi = maxSearchMeters
        val bearRad = Math.toRadians(bearingDeg)
        val mLat = GeoMath.metersPerDegreeLat(vehicleLoc.lat)
        val mLon = GeoMath.metersPerDegreeLon(vehicleLoc.lat)
        repeat(18) {
            val mid = (lo + hi) * 0.5
            val sample = LatLon(
                lat = vehicleLoc.lat + (mid * cos(bearRad)) / mLat,
                lon = vehicleLoc.lon + (mid * sin(bearRad)) / mLon
            )
            val pt = projectLatLonToScreen(sample, cameraLat, cameraLon, zoom, tiltDeg, bearingDeg, padding, viewport)
            if (isInsideUsable(pt)) lo = mid else hi = mid
        }
        return lo
    }

    /**
     * Bounds Turn Focus look-ahead and optionally widens zoom on compact viewports so:
     * 1. The entire vehicle marker + 12 dp safety margin stays strictly inside [viewport].
     * 2. As much of the upcoming junction and outgoing road as fits stays framed ahead.
     */
    fun computeBoundedFocusFraming(
        vehicleLoc: LatLon,
        desiredCameraTarget: LatLon,
        baseZoom: Double,
        tiltDeg: Double,
        bearingDeg: Double,
        viewport: MapViewportMetrics,
        junctionPivot: LatLon? = null,
        anchorLowerQuarter: Boolean = true
    ): BoundedFocusFraming {
        val padding = computeSafeCameraPadding(
            viewport = viewport,
            anchorLowerThird = !anchorLowerQuarter,
            anchorLowerQuarter = anchorLowerQuarter
        )
        if (!viewport.isValid) {
            val shift = GeoMath.haversineMeters(
                vehicleLoc.lat, vehicleLoc.lon, desiredCameraTarget.lat, desiredCameraTarget.lon
            )
            return BoundedFocusFraming(
                cameraTarget = desiredCameraTarget,
                zoom = baseZoom,
                padding = padding,
                lookAheadMeters = shift,
                projectedVehicle = ScreenPoint(0f, 0f),
                vehicleFullyVisible = true
            )
        }

        val safetyMarginPx = (MARKER_SAFETY_MARGIN_DP * viewport.density)
            .coerceAtMost(viewport.usableHeight * 0.14f)
        fun lerpTarget(frac: Double): LatLon = LatLon(
            lat = vehicleLoc.lat + (desiredCameraTarget.lat - vehicleLoc.lat) * frac,
            lon = vehicleLoc.lon + (desiredCameraTarget.lon - vehicleLoc.lon) * frac
        )

        fun maxSafeFractionForZoom(zoomCandidate: Double): Double {
            val fullPt = projectLatLonToScreen(
                vehicleLoc, desiredCameraTarget.lat, desiredCameraTarget.lon,
                zoomCandidate, tiltDeg, bearingDeg, padding, viewport
            )
            if (viewport.isMarkerFullyInside(fullPt, safetyMarginPx)) return 1.0

            var lo = 0.0
            var hi = 1.0
            repeat(14) {
                val mid = (lo + hi) * 0.5
                val t = lerpTarget(mid)
                val pt = projectLatLonToScreen(
                    vehicleLoc, t.lat, t.lon, zoomCandidate, tiltDeg, bearingDeg, padding, viewport
                )
                if (viewport.isMarkerFullyInside(pt, safetyMarginPx)) lo = mid else hi = mid
            }
            return lo
        }

        var chosenZoom = baseZoom
        var chosenFrac = maxSafeFractionForZoom(chosenZoom)

        if (junctionPivot != null && chosenFrac < 0.85) {
            var candidateZoom = chosenZoom
            while (candidateZoom > MIN_ADAPTIVE_FOCUS_ZOOM + 0.05) {
                val t = lerpTarget(chosenFrac)
                val jPt = projectLatLonToScreen(
                    junctionPivot, t.lat, t.lon, candidateZoom, tiltDeg, bearingDeg, padding, viewport
                )
                if (jPt.y >= viewport.usableTop + 12f * viewport.density) break
                candidateZoom = (candidateZoom - 0.25).coerceAtLeast(MIN_ADAPTIVE_FOCUS_ZOOM)
                val nextFrac = maxSafeFractionForZoom(candidateZoom)
                chosenZoom = candidateZoom
                chosenFrac = nextFrac
            }
        }

        val finalTarget = if (abs(chosenFrac) < 1e-4) vehicleLoc else lerpTarget(chosenFrac)
        val projectedVehicle = projectLatLonToScreen(
            vehicleLoc, finalTarget.lat, finalTarget.lon, chosenZoom, tiltDeg, bearingDeg, padding, viewport
        )
        val lookAheadMeters = GeoMath.haversineMeters(
            vehicleLoc.lat, vehicleLoc.lon, finalTarget.lat, finalTarget.lon
        )
        return BoundedFocusFraming(
            cameraTarget = finalTarget,
            zoom = chosenZoom,
            padding = padding,
            lookAheadMeters = lookAheadMeters,
            projectedVehicle = projectedVehicle,
            vehicleFullyVisible = viewport.isMarkerFullyInside(projectedVehicle, safetyMarginPx)
        )
    }

    /** Euclidean screen-pixel error between two projected screen points. */
    fun screenErrorPx(a: ScreenPoint, b: ScreenPoint): Float =
        hypot((a.x - b.x).toDouble(), (a.y - b.y).toDouble()).toFloat()
}

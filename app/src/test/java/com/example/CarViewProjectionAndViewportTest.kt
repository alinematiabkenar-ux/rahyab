package com.example

import com.example.car.CarViewportTracker
import com.example.car.IntRectBounds
import com.example.car.ViewportFallbackSource
import com.example.navigation.GeoMath
import com.example.navigation.LatLon
import com.example.navigation.MapViewportMetrics
import com.example.navigation.MarkerScreenBounds
import com.example.navigation.NavigationViewportFraming
import com.example.navigation.PhoneViewportMetricsHelper
import com.example.navigation.VehicleVisibilityGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/**
 * V9 (A & B): Projection accuracy against an independent Web Mercator reference
 * and adaptive portrait/landscape display & Android Auto viewport area regression tests.
 */
class CarViewProjectionAndViewportTest {

    private fun independentMercatorProject(
        lat: Double,
        lon: Double,
        camLat: Double,
        camLon: Double,
        zoom: Double,
        tiltDeg: Double,
        bearingDeg: Double,
        padding: DoubleArray,
        w: Int,
        h: Int,
        pixelRatio: Float
    ): Pair<Double, Double> {
        val world = 512.0 * 2.0.pow(zoom) * pixelRatio.toDouble()
        fun mx(l: Double) = (l + 180.0) / 360.0
        fun my(phi: Double): Double {
            val s = sin(Math.toRadians(phi))
            return 0.5 - ln((1.0 + s) / (1.0 - s)) / (4.0 * PI)
        }
        val east = (mx(lon) - mx(camLon)) * world
        val north = -(my(lat) - my(camLat)) * world
        val b = Math.toRadians(bearingDeg)
        val px = east * cos(b) - north * sin(b)
        val py = -(east * sin(b) + north * cos(b))
        val ax = (w + padding[0] - padding[2]) * 0.5
        val ay = (h + padding[1] - padding[3]) * 0.5
        if (tiltDeg < 0.05) return (ax + px) to (ay + py)
        val t = Math.toRadians(tiltDeg)
        val camDist = (h * 0.5) / tan(Math.toRadians(NavigationViewportFraming.MAPLIBRE_VERTICAL_FOV_DEG) * 0.5)
        val scale = camDist / (camDist - py * sin(t))
        return (ax + px * scale) to (ay + py * cos(t) * scale)
    }

    @Test
    fun equatorZoom0ProjectionMatchesExact512DpWorldScale() {
        val lonStepDeg = (78_271.51696484375 / NavigationViewportFraming.EARTH_CIRCUMFERENCE_METERS) * 360.0
        val pad = doubleArrayOf(0.0, 0.0, 0.0, 0.0)

        val vp1 = MapViewportMetrics(widthPx = 1000, heightPx = 1000, density = 1f)
        val origin1 = NavigationViewportFraming.projectLatLonToScreen(LatLon(0.0, 0.0), 0.0, 0.0, 0.0, 0.0, 0.0, pad, vp1)
        val east1 = NavigationViewportFraming.projectLatLonToScreen(LatLon(0.0, lonStepDeg), 0.0, 0.0, 0.0, 0.0, 0.0, pad, vp1)
        assertEquals("Equator zoom 0 pixelRatio 1: 78,271.517 m must equal 1.0 px", 1.0f, east1.x - origin1.x, 0.01f)
        assertEquals(0.0f, east1.y - origin1.y, 0.01f)

        val vp2 = MapViewportMetrics(widthPx = 1000, heightPx = 1000, density = 2f)
        val origin2 = NavigationViewportFraming.projectLatLonToScreen(LatLon(0.0, 0.0), 0.0, 0.0, 0.0, 0.0, 0.0, pad, vp2)
        val east2 = NavigationViewportFraming.projectLatLonToScreen(LatLon(0.0, lonStepDeg), 0.0, 0.0, 0.0, 0.0, 0.0, pad, vp2)
        assertEquals("Equator zoom 0 pixelRatio 2: 78,271.517 m must equal 2.0 px", 2.0f, east2.x - origin2.x, 0.01f)
    }

    @Test
    fun projectionMatchesIndependentReferenceAcrossLatitudesBearingsPaddingsAndTilts() {
        val latitudes = listOf(0.0, 34.05, 44.05, 51.5, -33.86)
        val bearings = listOf(0.0, 45.0, 90.0, 180.0, 270.0)
        val tilts = listOf(0.0, 30.0, 45.0, 55.0)
        val paddings = listOf(
            doubleArrayOf(0.0, 0.0, 0.0, 0.0),
            doubleArrayOf(448.0, 180.0, 0.0, 40.0),
            doubleArrayOf(0.0, 420.0, 360.0, 120.0)
        )
        var maxErr = 0.0
        for (lat in latitudes) {
            for (bearing in bearings) {
                for (tilt in tilts) {
                    for (pad in paddings) {
                        val vp = MapViewportMetrics(1280, 720, pad[0].toInt(), 0, pad[2].toInt(), pad[3].toInt(), density = 1.5f)
                        val pt = LatLon(lat + 0.0008, -123.08 + 0.0005)
                        val got = NavigationViewportFraming.projectLatLonToScreen(pt, lat, -123.08, 16.5, tilt, bearing, pad, vp)
                        val (rx, ry) = independentMercatorProject(pt.lat, pt.lon, lat, -123.08, 16.5, tilt, bearing, pad, 1280, 720, 1.5f)
                        val err = kotlin.math.hypot(got.x - rx, got.y - ry)
                        if (err > maxErr) maxErr = err
                        assertTrue("Projection mismatch err=$err at lat=$lat b=$bearing tilt=$tilt", err < 0.05)
                    }
                }
            }
        }
        assertTrue("Max error across 300 combinations should be < 0.05 px, got $maxErr", maxErr < 0.05)
    }

    @Test
    fun higherTiltMagnifiesBehindAnchorDisplacementAndStaysGuarded() {
        val vp = MapViewportMetrics(1080, 2400, insetTopPx = 560, insetBottomPx = 280, density = 2.625f)
        val pad = NavigationViewportFraming.computeSafeCameraPadding(vp, anchorLowerThird = false, anchorLowerQuarter = true)
        val cam = LatLon(44.0530, -123.0868)
        val behind = LatLon(44.0522, -123.0868) // ~89m south (behind when heading North)
        val p0 = NavigationViewportFraming.projectLatLonToScreen(behind, cam.lat, cam.lon, 17.5, 0.0, 0.0, pad, vp)
        val p55 = NavigationViewportFraming.projectLatLonToScreen(behind, cam.lat, cam.lon, 17.5, 55.0, 0.0, pad, vp)
        assertTrue("Points behind anchor must be below anchor on screen", p0.y > vp.usableTop && p55.y > vp.usableTop)

        val bounds = MarkerScreenBounds.forStyle("arrow", vp.density)
        val guarded = VehicleVisibilityGuard.evaluateAndCorrect(
            renderedVehicleLoc = behind, desiredCameraTarget = cam, desiredZoom = 18.0, desiredTilt = 55.0,
            bearingDeg = 0.0, desiredPadding = pad, viewport = vp, bounds = bounds,
            isFollowing = true, anchorLowerThird = false, anchorLowerQuarter = true, recordDiagnostics = false
        )
        assertTrue("Guard must keep marker strictly inside safe rect at 55 deg tilt", guarded.clearance.isInsideSafeRect)
        assertEquals(0f, guarded.clearance.maxOverflowPx, 0.001f)
    }

    @Test
    fun allMandatoryPhoneAndCarDisplaySizesFrameSafely() {
        data class DisplaySpec(val name: String, val w: Int, val h: Int, val pr: Float, val l: Int, val t: Int, val r: Int, val b: Int)
        val specs = listOf(
            DisplaySpec("Phone 1080x2400 portrait", 1080, 2400, 2.625f, 0, 520, 0, 280),
            DisplaySpec("Phone 1080x1920 portrait", 1080, 1920, 2.625f, 0, 460, 0, 240),
            DisplaySpec("Car 800x480 landscape", 800, 480, 1.0f, 260, 20, 16, 20),
            DisplaySpec("Car 1024x600 landscape", 1024, 600, 1.25f, 320, 24, 20, 24),
            DisplaySpec("Car 1280x720@1.5x 448px left card", 1280, 720, 1.5f, 448, 24, 24, 24),
            DisplaySpec("Car 1280x720@1.5x 448px right card", 1280, 720, 1.5f, 24, 24, 448, 24),
            DisplaySpec("Car 1920x720 ultrawide", 1920, 720, 1.5f, 520, 24, 24, 24),
            DisplaySpec("Car 1920x1080 HD", 1920, 1080, 2.0f, 560, 32, 32, 32)
        )
        val veh = LatLon(44.0521, -123.0868)
        val ahead = LatLon(44.0531, -123.0868) // ~111m ahead
        for (spec in specs) {
            val vp = MapViewportMetrics(spec.w, spec.h, spec.l, spec.t, spec.r, spec.b, density = spec.pr)
            val bounds = MarkerScreenBounds.forStyle("arrow", spec.pr)
            val pad = NavigationViewportFraming.computeSafeCameraPadding(vp, anchorLowerThird = false, anchorLowerQuarter = true)
            val res = VehicleVisibilityGuard.evaluateAndCorrect(
                renderedVehicleLoc = veh, desiredCameraTarget = ahead, desiredZoom = 17.8, desiredTilt = 55.0,
                bearingDeg = 0.0, desiredPadding = pad, viewport = vp, bounds = bounds,
                isFollowing = true, anchorLowerThird = false, anchorLowerQuarter = true, recordDiagnostics = false
            )
            assertTrue("${spec.name}: marker must stay inside safe rect (clearance=${res.clearance})", res.clearance.isInsideSafeRect)
            assertEquals("${spec.name}: overflow must be 0", 0f, res.clearance.maxOverflowPx, 0.001f)
            // Horizontal centering in unobstructed area
            val expectedCenterX = (vp.usableLeft + vp.usableRight) * 0.5f
            assertTrue("${spec.name}: marker X (${res.projectedVehicle.x}) must center near $expectedCenterX", abs(res.projectedVehicle.x - expectedCenterX) < 12f * spec.pr)
        }
    }

    @Test
    fun carViewportTrackerHandlesDelayedEmptyInvalidDynamicAndRtlAreas() {
        val tracker = CarViewportTracker()
        // 1. Surface available without host areas -> conservative temporary fallback, NOT confirmed full screen
        assertTrue(tracker.onSurfaceAvailable(1280, 720, 1.5f))
        tracker.updateOverlayContext(isNavigating = true, isRtlLayout = false)
        val init = tracker.currentResolution()
        assertEquals(ViewportFallbackSource.CONSERVATIVE_FALLBACK, init.fallbackSource)
        assertFalse(init.stableSummary.valid)
        assertFalse(init.visibleSummary.valid)
        assertTrue("LTR fallback reserves left side conservatively", init.viewport.insetLeftPx > 100)

        // 2. RTL fallback reserves right side conservatively (never hardcoded left!)
        tracker.updateOverlayContext(isNavigating = true, isRtlLayout = true)
        val rtlFallback = tracker.currentResolution()
        assertTrue("RTL fallback reserves right side conservatively", rtlFallback.viewport.insetRightPx > 100)
        assertTrue("RTL fallback leaves left side open", rtlFallback.viewport.insetLeftPx < 50)

        // 3. Invalid / empty host rect is ignored and does not corrupt fallback
        tracker.onStableAreaChanged(IntRectBounds(0, 0, 0, 0))
        assertEquals(ViewportFallbackSource.CONSERVATIVE_FALLBACK, tracker.currentResolution().fallbackSource)

        // 4. Host delivers valid stableArea (448px left card) -> replaces fallback immediately
        assertTrue(tracker.onStableAreaChanged(IntRectBounds(448, 24, 1256, 696)))
        val stableOnly = tracker.currentResolution()
        assertEquals(ViewportFallbackSource.HOST_STABLE_ONLY, stableOnly.fallbackSource)
        assertEquals(448, stableOnly.viewport.insetLeftPx)
        // Duplicate update is coalesced (returns false)
        assertFalse(tracker.onStableAreaChanged(IntRectBounds(448, 24, 1256, 696)))

        // 5. Temporary bottom toast shrinks visibleArea -> intersected with stableArea
        assertTrue(tracker.onVisibleAreaChanged(IntRectBounds(448, 24, 1256, 560)))
        val combined = tracker.currentResolution()
        assertEquals(ViewportFallbackSource.HOST_STABLE_AND_VISIBLE, combined.fallbackSource)
        assertEquals(448, combined.viewport.insetLeftPx)
        assertEquals(720 - 560, combined.viewport.insetBottomPx)

        // 6. Right-hand card host stableArea works symmetrically (no 35% left assumption!)
        assertTrue(tracker.onStableAreaChanged(IntRectBounds(24, 24, 832, 696)))
        assertTrue(tracker.onVisibleAreaChanged(IntRectBounds(24, 24, 832, 696)))
        val rightCard = tracker.currentResolution()
        assertEquals(24, rightCard.viewport.insetLeftPx)
        assertEquals(1280 - 832, rightCard.viewport.insetRightPx)
    }

    @Test
    fun phoneLocalInsetConversionDoesNotDoubleCountSystemBars() {
        // MapView starts at y=100 in window (below status bar), height=2200; top overlay ends at y=480 in window
        val vp = PhoneViewportMetricsHelper.computeLocalViewportMetrics(
            mapWidthPx = 1080, mapHeightPx = 2200,
            mapTopInWindowPx = 100, mapBottomInWindowPx = 2300,
            mapLeftInWindowPx = 0, mapRightInWindowPx = 1080,
            topOverlayBottomInWindowPx = 480, bottomOverlayTopInWindowPx = 2060,
            minTopSystemInsetPx = 0, minBottomSystemInsetPx = 0, pixelRatio = 2.625f
        )
        assertEquals(380, vp.insetTopPx) // 480 - 100 (NOT 480!)
        assertEquals(240, vp.insetBottomPx) // 2300 - 2060
        assertEquals(1580f, vp.usableHeight, 0.5f)
    }
}

package com.example

import com.example.car.CarViewDiagnosticsStore
import com.example.car.CarViewportTracker
import com.example.car.IntRectBounds
import com.example.car.MeasurementSource
import com.example.car.ViewportFallbackSource
import com.example.navigation.LatLon
import com.example.navigation.MapViewportMetrics
import com.example.navigation.MarkerScreenBounds
import com.example.navigation.NavigationViewportFraming
import com.example.navigation.PhoneViewportMetricsHelper
import com.example.navigation.ScreenPoint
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
 * V9 (A & B) + P4 + P9:
 * - Projection accuracy against an independent Web Mercator reference
 * - Adaptive portrait/landscape display & Android Auto viewport area regression tests
 * - P4 exact asymmetric/rotated/zoom-scaled/day+night MarkerScreenBounds without margin shrinking
 * - P9 separated Phone vs Car, predicted vs actual clipping, and measurement source diagnostics
 */
class CarViewProjectionAndViewportTest {

    private fun independentMercatorProject(
        lat: Double, lon: Double, camLat: Double, camLon: Double, zoom: Double,
        tiltDeg: Double, bearingDeg: Double, padding: DoubleArray, w: Int, h: Int, pixelRatio: Float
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
        assertEquals(1.0f, east1.x - origin1.x, 0.01f)
        assertEquals(0.0f, east1.y - origin1.y, 0.01f)

        val vp2 = MapViewportMetrics(widthPx = 1000, heightPx = 1000, density = 2f)
        val origin2 = NavigationViewportFraming.projectLatLonToScreen(LatLon(0.0, 0.0), 0.0, 0.0, 0.0, 0.0, 0.0, pad, vp2)
        val east2 = NavigationViewportFraming.projectLatLonToScreen(LatLon(0.0, lonStepDeg), 0.0, 0.0, 0.0, 0.0, 0.0, pad, vp2)
        assertEquals(2.0f, east2.x - origin2.x, 0.01f)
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
    fun p4MarkerScreenBoundsAccountsForAllStylesRotationsZoomScalingNightHeadlightAndGenuineMargin() {
        val styles = listOf("arrow", "car", "sedan", "suv", "motorcycle")
        val rotations = listOf(0f, 30f, 45f, 60f, 90f, 135f, 180f, 225f, 270f, 315f)
        val zooms = listOf(10.0, 12.0, 15.0, 17.3, 18.0, 19.0)
        val pr = 2.0f

        // 1. Zoom scaling increases monotonically with zoom (matching MapStyleOverlayLayers stops 10/14/17/19)
        assertEquals(0.62f, MarkerScreenBounds.iconScaleForZoom(10.0), 0.001f)
        assertEquals(0.85f, MarkerScreenBounds.iconScaleForZoom(14.0), 0.001f)
        assertEquals(0.9067f, MarkerScreenBounds.iconScaleForZoom(15.0), 0.001f)
        assertEquals(1.02f, MarkerScreenBounds.iconScaleForZoom(17.0), 0.001f)
        assertEquals(1.15f, MarkerScreenBounds.iconScaleForZoom(19.0), 0.001f)

        for (style in styles) {
            val z12 = MarkerScreenBounds.forStyle(style, pr, relativeRotationDeg = 0f, zoom = 12.0, isNightMode = false)
            val z18 = MarkerScreenBounds.forStyle(style, pr, relativeRotationDeg = 0f, zoom = 18.0, isNightMode = false)
            assertTrue("$style: zoom 18 bounds must be >= zoom 12 bounds", z18.halfTopPx >= z12.halfTopPx)

            // Night mode vehicle styles include forward headlight cone extending halfTopPx!
            if (style != "arrow") {
                val day = MarkerScreenBounds.forStyle(style, pr, relativeRotationDeg = 0f, zoom = 18.0, isNightMode = false)
                val night = MarkerScreenBounds.forStyle(style, pr, relativeRotationDeg = 0f, zoom = 18.0, isNightMode = true)
                assertTrue("$style: night headlight must increase top extent (${night.halfTopPx} > ${day.halfTopPx})", night.halfTopPx > day.halfTopPx)
            }

            // All 10 rotations must preserve genuine 12 dp margin and valid asymmetric extents
            for (rot in rotations) {
                for (z in zooms) {
                    val b = MarkerScreenBounds.forStyle(style, pr, relativeRotationDeg = rot, zoom = z, isNightMode = true)
                    assertEquals("Genuine 12 dp safety margin must NEVER be shrunk", 12f * pr, b.safetyMarginPx, 0.01f)
                    assertTrue("$style rot=$rot z=$z: totalTop > halfTop", b.totalTopPx > b.halfTopPx)
                    assertTrue("$style rot=$rot z=$z: all extents finite & positive", b.halfTopPx > 0f && b.halfBottomPx > 0f && b.halfLeftPx > 0f && b.halfRightPx > 0f)
                }
            }

            // 90 deg rotation swaps longitudinal vs lateral extents (vertical vehicle rotated sideways becomes wider!)
            val upright = MarkerScreenBounds.forStyle(style, pr, relativeRotationDeg = 0f, zoom = 18.0, isNightMode = false)
            val sideways = MarkerScreenBounds.forStyle(style, pr, relativeRotationDeg = 90f, zoom = 18.0, isNightMode = false)
            if (style == "sedan" || style == "suv" || style == "motorcycle") {
                assertTrue("$style: rotated 90 deg should have wider horizontal extent than upright", sideways.halfRightPx > upright.halfRightPx)
            }
        }

        // Tiny constrained viewport MUST NOT shrink bounds; must honestly report physicallyConstrained = true
        val tinyVp = MapViewportMetrics(widthPx = 120, heightPx = 120, density = 2.0f) // 60 dp x 60 dp (< marker + 24 dp margins)
        val b = MarkerScreenBounds.forStyle("suv", 2.0f, relativeRotationDeg = 45f, zoom = 18.0, isNightMode = true)
        val c = VehicleVisibilityGuard.computeClearance(ScreenPoint(60f, 60f), tinyVp, b)
        assertTrue("Tiny viewport must report physicallyConstrained=true instead of silently shrinking margin", c.physicallyConstrained)
        assertTrue("Safety margin violation must be reported honestly", c.isSafetyMarginViolated)
    }

    @Test
    fun higherTiltMagnifiesBehindAnchorDisplacementAndStaysGuarded() {
        val vp = MapViewportMetrics(1080, 2400, insetTopPx = 560, insetBottomPx = 280, density = 2.625f)
        val pad = NavigationViewportFraming.computeSafeCameraPadding(vp, anchorLowerThird = false, anchorLowerQuarter = true)
        val cam = LatLon(44.0530, -123.0868)
        val behind = LatLon(44.0522, -123.0868)
        val p0 = NavigationViewportFraming.projectLatLonToScreen(behind, cam.lat, cam.lon, 17.5, 0.0, 0.0, pad, vp)
        val p55 = NavigationViewportFraming.projectLatLonToScreen(behind, cam.lat, cam.lon, 17.5, 55.0, 0.0, pad, vp)
        assertTrue("Points behind anchor must be below anchor on screen", p0.y > vp.usableTop && p55.y > vp.usableTop)

        val bounds = MarkerScreenBounds.forStyle("arrow", vp.density, 0f, zoom = 18.0, isNightMode = false)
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
        val ahead = LatLon(44.0531, -123.0868)
        for (spec in specs) {
            val vp = MapViewportMetrics(spec.w, spec.h, spec.l, spec.t, spec.r, spec.b, density = spec.pr)
            val bounds = MarkerScreenBounds.forStyle("suv", spec.pr, relativeRotationDeg = 45f, zoom = 17.8, isNightMode = true)
            val pad = NavigationViewportFraming.computeSafeCameraPadding(vp, anchorLowerThird = false, anchorLowerQuarter = true)
            val res = VehicleVisibilityGuard.evaluateAndCorrect(
                renderedVehicleLoc = veh, desiredCameraTarget = ahead, desiredZoom = 17.8, desiredTilt = 55.0,
                bearingDeg = 0.0, desiredPadding = pad, viewport = vp, bounds = bounds,
                isFollowing = true, anchorLowerThird = false, anchorLowerQuarter = true, recordDiagnostics = false
            )
            assertTrue("${spec.name}: marker must stay inside safe rect (clearance=${res.clearance})", res.clearance.isInsideSafeRect)
            assertEquals("${spec.name}: overflow must be 0", 0f, res.clearance.maxOverflowPx, 0.001f)
            val expectedCenterX = (vp.usableLeft + vp.usableRight) * 0.5f
            assertTrue("${spec.name}: marker X (${res.projectedVehicle.x}) must center near $expectedCenterX", abs(res.projectedVehicle.x - expectedCenterX) < 12f * spec.pr)
        }
    }

    @Test
    fun carViewportTrackerHandlesDelayedEmptyInvalidDynamicAndRtlAreas() {
        val tracker = CarViewportTracker()
        assertTrue(tracker.onSurfaceAvailable(1280, 720, 1.5f))
        tracker.updateOverlayContext(isNavigating = true, isRtlLayout = false)
        val init = tracker.currentResolution()
        assertEquals(ViewportFallbackSource.CONSERVATIVE_FALLBACK, init.fallbackSource)
        assertFalse(init.stableSummary.valid)
        assertFalse(init.visibleSummary.valid)
        assertTrue(init.viewport.insetLeftPx > 100)

        tracker.updateOverlayContext(isNavigating = true, isRtlLayout = true)
        val rtlFallback = tracker.currentResolution()
        assertTrue(rtlFallback.viewport.insetRightPx > 100)
        assertTrue(rtlFallback.viewport.insetLeftPx < 50)

        tracker.onStableAreaChanged(IntRectBounds(0, 0, 0, 0))
        assertEquals(ViewportFallbackSource.CONSERVATIVE_FALLBACK, tracker.currentResolution().fallbackSource)

        assertTrue(tracker.onStableAreaChanged(IntRectBounds(448, 24, 1256, 696)))
        assertEquals(ViewportFallbackSource.HOST_STABLE_ONLY, tracker.currentResolution().fallbackSource)
        assertEquals(448, tracker.currentResolution().viewport.insetLeftPx)
        assertFalse(tracker.onStableAreaChanged(IntRectBounds(448, 24, 1256, 696)))

        assertTrue(tracker.onVisibleAreaChanged(IntRectBounds(448, 24, 1256, 560)))
        val combined = tracker.currentResolution()
        assertEquals(ViewportFallbackSource.HOST_STABLE_AND_VISIBLE, combined.fallbackSource)
        assertEquals(448, combined.viewport.insetLeftPx)
        assertEquals(720 - 560, combined.viewport.insetBottomPx)

        assertTrue(tracker.onStableAreaChanged(IntRectBounds(24, 24, 832, 696)))
        assertTrue(tracker.onVisibleAreaChanged(IntRectBounds(24, 24, 832, 696)))
        assertEquals(24, tracker.currentResolution().viewport.insetLeftPx)
        assertEquals(1280 - 832, tracker.currentResolution().viewport.insetRightPx)
    }

    @Test
    fun phoneLocalInsetConversionDoesNotDoubleCountSystemBars() {
        val vp = PhoneViewportMetricsHelper.computeLocalViewportMetrics(
            mapWidthPx = 1080, mapHeightPx = 2200,
            mapTopInWindowPx = 100, mapBottomInWindowPx = 2300,
            mapLeftInWindowPx = 0, mapRightInWindowPx = 1080,
            topOverlayBottomInWindowPx = 480, bottomOverlayTopInWindowPx = 2060,
            minTopSystemInsetPx = 0, minBottomSystemInsetPx = 0, pixelRatio = 2.625f
        )
        assertEquals(380, vp.insetTopPx)
        assertEquals(240, vp.insetBottomPx)
        assertEquals(1580f, vp.usableHeight, 0.5f)
    }

    @Test
    fun p9DiagnosticsStrictlySeparatesPhoneVsCarPredictedVsActualAndMeasurementSource() {
        CarViewDiagnosticsStore.reset()
        CarViewDiagnosticsStore.setMeasurementSource(MeasurementSource.SIMULATED_TEST)
        CarViewDiagnosticsStore.recordPredictedPreFrame(isCar = false, unsafeCandidate = true, prevented = true, isEmergency = false, physicallyConstrained = false)
        CarViewDiagnosticsStore.recordVisibilityCorrection(isCar = false, durationMs = 24L, isEmergency = false, nowMs = 1_000L)
        CarViewDiagnosticsStore.recordActualMarkerScreenState(
            isCar = false, screenX = 540f, screenY = 1600f, usablePctX = 50f, usablePctY = 66f,
            topClearanceDp = 300f, bottomClearanceDp = 90f, leftClearanceDp = 180f, rightClearanceDp = 180f,
            actualMarkerTopDp = 312f, actualMarkerBottomDp = 102f, actualMarkerLeftDp = 192f, actualMarkerRightDp = 192f,
            safetyMarginViolated = false, actualMarkerClipped = false
        )
        CarViewDiagnosticsStore.recordPredictedPreFrame(isCar = true, unsafeCandidate = true, prevented = true, isEmergency = true, physicallyConstrained = false)
        CarViewDiagnosticsStore.recordVisibilityCorrection(isCar = true, durationMs = 48L, isEmergency = true, nowMs = 1_050L)
        CarViewDiagnosticsStore.recordActualMarkerScreenState(
            isCar = true, screenX = 852f, screenY = 500f, usablePctX = 50f, usablePctY = 70f,
            topClearanceDp = 200f, bottomClearanceDp = -3f, leftClearanceDp = 150f, rightClearanceDp = 150f,
            actualMarkerTopDp = 212f, actualMarkerBottomDp = 9f, actualMarkerLeftDp = 162f, actualMarkerRightDp = 162f,
            safetyMarginViolated = true, actualMarkerClipped = false
        )

        val snap = CarViewDiagnosticsStore.snapshot()
        assertEquals(MeasurementSource.SIMULATED_TEST, snap.measurementSource)
        assertEquals(1, snap.phone.visibility.predictedUnsafeCandidates)
        assertEquals(0, snap.phone.visibility.emergencyCorrections)
        assertEquals(24L, snap.phone.visibility.maxCorrectionDurationMs)
        assertEquals(0, snap.phone.visibility.actualSafetyMarginViolations)
        assertEquals(0, snap.phone.visibility.actualMarkerClippingEvents)

        assertEquals(1, snap.car.visibility.predictedUnsafeCandidates)
        assertEquals(1, snap.car.visibility.emergencyCorrections)
        assertEquals(48L, snap.car.visibility.maxCorrectionDurationMs)
        assertEquals(1, snap.car.visibility.actualSafetyMarginViolations)
        assertEquals(0, snap.car.visibility.actualMarkerClippingEvents)
    }
}

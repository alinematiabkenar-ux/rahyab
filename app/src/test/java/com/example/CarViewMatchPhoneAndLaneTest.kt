package com.example

import androidx.datastore.preferences.core.mutablePreferencesOf
import com.example.car.CarCameraProfile
import com.example.car.CarMapView
import com.example.car.CarMatchPhoneCameraPolicy
import com.example.car.CarViewDiagnosticsStore
import com.example.car.PhoneCameraPolicySnapshot
import com.example.car.PhoneViewportSnapshot
import com.example.car.PhoneViewportSource
import com.example.data.preferences.PhoneViewportPreferencesHelper
import com.example.data.preferences.UserPreferencesRepository
import com.example.data.preferences.UserSettings
import com.example.i18n.EnglishStrings
import com.example.i18n.PersianStrings
import com.example.map.LaneDisplayShiftController
import com.example.map.LaneMapLayerHelper
import com.example.map.LaneOverlayData
import com.example.map.LaneVisibilityPolicy
import com.example.map.MapDetailsState
import com.example.map.MapDisplayMode
import com.example.navigation.ActiveNavigationState
import com.example.navigation.GeoMath
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.MapViewportMetrics
import com.example.navigation.MarkerScreenBounds
import com.example.navigation.NavigationViewportFraming
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import com.example.navigation.TurnFocusStage
import com.example.ui.screens.formatCarViewDiagnosticsSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * V9 (D & E) + V8 Diagnostics tests:
 * - MATCH_PHONE adaptive zoom (700dp -> 420dp => 15.55 -> ~14.81), forward route distance <= 10%
 * - Headless Android Auto reconstruction (CACHED and 411x700dp ESTIMATED fallback)
 * - Preservation of Close/Normal/Wide and independent car map mode/details when toggling MATCH_PHONE off
 * - Blue-lane visibility continuity below zoom 15.0 (phone 15.55 vs car 14.81) with zero flicker/gaps
 * - Dedicated "Car view" / "نمایش نقشه خودرو" diagnostics formatting & privacy (zero raw lat/lon)
 */
class CarViewMatchPhoneAndLaneTest {

    private fun buildStraightNorthRoute(): OfflineRoute {
        val start = LatLon(44.0500, -123.0868)
        val mLat = GeoMath.metersPerDegreeLat(start.lat)
        val pts = (0..100).map { i -> LatLon(start.lat + (i * 20.0) / mLat, start.lon) }
        return OfflineRoute(
            id = "straight_hwy", summaryLabel = "I-5 N", distanceMeters = 2000.0, durationSeconds = 80.0,
            shape = pts, maneuvers = listOf(
                RouteManeuver(
                    index = 0, type = ManeuverType.RIGHT, instructionEn = "Exit right",
                    streetNames = listOf("Exit 194"), lengthMeters = 1000.0, timeSeconds = 40.0,
                    beginShapeIndex = 50, endShapeIndex = 100, lat = pts[50].lat, lon = pts[50].lon
                )
            )
        )
    }

    @Test
    fun matchPhoneInitialZoomAndForwardDistanceParityAcrossCarDisplays() {
        val initial = CarMatchPhoneCameraPolicy.computeInitialCarZoom(
            phoneZoom = 15.55, carUsableHeightDp = 420f, phoneUsableHeightDp = 700f
        )
        assertEquals("15.55 + log2(420/700) must equal ~14.813", 14.813, initial, 0.01)

        val route = buildStraightNorthRoute()
        val nav = ActiveNavigationState(isNavigating = true, route = route, snappedShapeIndex = 10)
        val veh = route.shape[10]
        val phoneVp = PhoneViewportSnapshot(
            widthDp = 411f, heightDp = 914f, usableWidthDp = 411f, usableHeightDp = 700f,
            pixelRatio = 2.625f, isPortrait = true, source = PhoneViewportSource.LIVE
        )
        val livePolicy = PhoneCameraPolicySnapshot(
            zoom = 15.55, tilt = 55.0, bearing = 0.0, isHeadingUp = true, is3DView = true,
            isNavigating = true, turnFocusActive = false, turnFocusStage = TurnFocusStage.NONE, anchorFraction = 0.64
        )

        val carDisplays = listOf(
            "800x480@1.0" to MapViewportMetrics(800, 480, 240, 20, 20, 20, density = 1.0f),
            "1024x600@1.25" to MapViewportMetrics(1024, 600, 320, 24, 24, 24, density = 1.25f),
            "1280x720@1.5_448L" to MapViewportMetrics(1280, 720, 448, 24, 24, 24, density = 1.5f),
            "1920x720@1.5" to MapViewportMetrics(1920, 720, 500, 24, 24, 24, density = 1.5f),
            "1920x1080@2.0" to MapViewportMetrics(1920, 1080, 560, 32, 32, 32, density = 2.0f)
        )
        for ((name, carVp) in carDisplays) {
            val res = CarMatchPhoneCameraPolicy.computeMatchPhoneCamera(
                vehicleLoc = veh, desiredCarTarget = veh, speedMps = 25f, bearingDeg = 0.0,
                is3DView = true, isHeadingUp = true, isNavigating = true, nav = nav,
                carViewport = carVp, carMarkerBounds = MarkerScreenBounds.forStyle("arrow", carVp.density),
                livePhoneViewport = phoneVp, cachedPhoneViewport = null, livePhonePolicy = livePolicy,
                basePhoneZoom = 15.55, isFollowing = true, recordDiagnostics = false
            )
            assertTrue("$name: marker must remain strictly safe", res.guardedCamera.clearance.isInsideSafeRect)
            assertEquals("$name: phone tilt 55 deg must be matched", 55.0, res.guardedCamera.tilt, 0.1)
            assertTrue(
                "$name: forward distance diff must be <= 10%, got ${res.forwardDistanceDiffPct}% (phone=${res.phoneVisibleForwardMeters}m, car=${res.carVisibleForwardMeters}m)",
                res.forwardDistanceDiffPct <= 10.0
            )
            println("MATCH_PHONE $name zoom=${String.format(java.util.Locale.US, "%.2f", res.guardedCamera.zoom)} phoneFwd=${res.phoneVisibleForwardMeters.toInt()}m carFwd=${res.carVisibleForwardMeters.toInt()}m diff=${String.format(java.util.Locale.US, "%.1f", res.forwardDistanceDiffPct)}%")
        }
    }

    @Test
    fun headlessMatchPhoneUsesCachedViewportAndFallsBackTo411x700WhenEmpty() {
        val route = buildStraightNorthRoute()
        val nav = ActiveNavigationState(isNavigating = true, route = route, snappedShapeIndex = 5)
        val veh = route.shape[5]
        val carVp = MapViewportMetrics(1280, 720, 448, 24, 24, 24, density = 1.5f)
        val bounds = MarkerScreenBounds.forStyle("arrow", 1.5f)

        // 1. No live & no cached -> ESTIMATED 411x700 dp
        val estRes = CarMatchPhoneCameraPolicy.computeMatchPhoneCamera(
            vehicleLoc = veh, desiredCarTarget = veh, speedMps = 26f, bearingDeg = 0.0,
            is3DView = true, isHeadingUp = true, isNavigating = true, nav = nav,
            carViewport = carVp, carMarkerBounds = bounds,
            livePhoneViewport = null, cachedPhoneViewport = null, livePhonePolicy = null,
            basePhoneZoom = 15.6, isFollowing = true, recordDiagnostics = false
        )
        assertEquals(PhoneViewportSource.ESTIMATED, estRes.phoneViewportUsed.source)
        assertEquals(411f, estRes.phoneViewportUsed.usableWidthDp, 0.1f)
        assertEquals(700f, estRes.phoneViewportUsed.usableHeightDp, 0.1f)
        assertTrue(estRes.guardedCamera.clearance.isInsideSafeRect)

        // 2. Persisted cached viewport round-trip via DataStore Preferences
        val prefs = mutablePreferencesOf()
        val measured = PhoneViewportSnapshot(412f, 915f, 412f, 660f, 2.625f, true, PhoneViewportSource.LIVE)
        PhoneViewportPreferencesHelper.write(prefs, measured)
        val restored = PhoneViewportPreferencesHelper.read(prefs)
        assertNotNull(restored)
        assertEquals(PhoneViewportSource.CACHED, restored!!.source)
        assertEquals(660f, restored.usableHeightDp, 0.1f)

        val cachedRes = CarMatchPhoneCameraPolicy.computeMatchPhoneCamera(
            vehicleLoc = veh, desiredCarTarget = veh, speedMps = 26f, bearingDeg = 0.0,
            is3DView = true, isHeadingUp = true, isNavigating = true, nav = nav,
            carViewport = carVp, carMarkerBounds = bounds,
            livePhoneViewport = null, cachedPhoneViewport = restored, livePhonePolicy = null,
            basePhoneZoom = 15.6, isFollowing = true, recordDiagnostics = false
        )
        assertEquals(PhoneViewportSource.CACHED, cachedRes.phoneViewportUsed.source)
        assertTrue(cachedRes.guardedCamera.clearance.isInsideSafeRect)
    }

    @Test
    fun existingCarMapViewsAndIndependentCarSettingsArePreserved() {
        assertEquals(CarMapView.NORMAL, CarMapView.fromCode(null))
        assertEquals(CarMapView.MATCH_PHONE, CarMapView.fromCode("match_phone"))
        assertEquals(0.0, CarMapView.CLOSE.zoomOffset, 0.001)
        assertEquals(-0.8, CarMapView.NORMAL.zoomOffset, 0.001)
        assertEquals(-1.5, CarMapView.WIDE.zoomOffset, 0.001)

        // Persistence via UserPreferencesRepository.mapPreferencesToSettings
        val prefs = mutablePreferencesOf()
        prefs[UserPreferencesRepository.KEY_CAR_MAP_VIEW] = CarMapView.MATCH_PHONE.code
        assertEquals(CarMapView.MATCH_PHONE, UserPreferencesRepository.mapPreferencesToSettings(prefs).carMapView)

        // Toggling MATCH_PHONE on follows phone mode & details without overwriting stored car prefs
        val base = UserSettings(
            mapDisplayMode = MapDisplayMode.TERRAIN,
            carMapDisplayMode = MapDisplayMode.DRIVE_SIMPLE,
            carFollowsPhoneMapDisplayMode = false,
            mapDetails = MapDetailsState.PHONE_DEFAULT,
            carMapDetails = MapDetailsState.CAR_DEFAULT,
            carMapView = CarMapView.MATCH_PHONE
        )
        assertEquals(MapDisplayMode.TERRAIN, base.effectiveCarMapDisplayMode)
        assertEquals(MapDetailsState.PHONE_DEFAULT, base.effectiveCarMapDetails)

        // Toggling MATCH_PHONE off restores stored independent car settings
        val off = base.copy(carMapView = CarMapView.NORMAL)
        assertEquals(MapDisplayMode.DRIVE_SIMPLE, off.effectiveCarMapDisplayMode)
        assertEquals(MapDetailsState.CAR_DEFAULT, off.effectiveCarMapDetails)

        // CarCameraProfile tilt policy: MATCH_PHONE uses phone 55/45/0; NORMAL keeps 40/30/0
        assertEquals(55.0, CarCameraProfile.computeCarCameraTarget(16.0, CarMapView.MATCH_PHONE, true, true).tilt, 0.01)
        assertEquals(45.0, CarCameraProfile.computeCarCameraTarget(16.0, CarMapView.MATCH_PHONE, false, true).tilt, 0.01)
        assertEquals(0.0, CarCameraProfile.computeCarCameraTarget(16.0, CarMapView.MATCH_PHONE, true, false).tilt, 0.01)
        assertEquals(40.0, CarCameraProfile.computeCarCameraTarget(16.0, CarMapView.NORMAL, true, true).tilt, 0.01)
    }

    @Test
    fun blueLanesRemainVisibleAndContinuousAtAdaptedCarZoomBelow15() {
        // Phone zoom = 15.55 (700 dp), car initial adapted zoom = 14.81 (420 dp)
        val phoneMinZoom = LaneVisibilityPolicy.computeEffectiveMinZoom(
            isCar = false, carMapView = CarMapView.MATCH_PHONE, carUsableHeightDp = 420f, phoneUsableHeightDp = 700f
        )
        assertEquals(15.0f, phoneMinZoom, 0.001f)
        assertEquals(15.0f, LaneMapLayerHelper.LANE_OVERLAY_MIN_ZOOM, 0.001f)

        val carMinZoom = LaneVisibilityPolicy.computeEffectiveMinZoom(
            isCar = true, carMapView = CarMapView.MATCH_PHONE, carUsableHeightDp = 420f, phoneUsableHeightDp = 700f
        )
        assertTrue("Adapted car minZoom ($carMinZoom) must be < 14.81 so blue lanes stay visible", carMinZoom < 14.7f)
        assertTrue(LaneVisibilityPolicy.isLaneOverlayVisibleAtZoom(14.81, carMinZoom))
        assertTrue(LaneVisibilityPolicy.isLaneOverlayVisibleAtZoom(15.55, phoneMinZoom))

        // Repeated zoom out / in cycles across threshold using LaneDisplayShiftController without flicker/NaN
        val route = buildStraightNorthRoute()
        val shiftCtrl = LaneDisplayShiftController()
        val overlay = LaneOverlayData(
            maneuverIndex = 0,
            isOneWay = true,
            lanes = emptyList(),
            separators = emptyList(),
            arrowMarkers = emptyList(),
            origin = route.shape[10],
            displayLaneIndex = 2,
            displayLaneOffsetMeters = 3.5,
            overlayStartShapeIndex = 10,
            overlayEndShapeIndex = 55,
            overlayStartProgressMeters = 200.0,
            pivotProgressMeters = 1000.0,
            overlayEndProgressMeters = 1100.0
        )
        var t = 1_000L
        val zoomCycle = listOf(14.81, 14.5, 13.7, 13.5, 14.3, 14.81, 16.5, 13.6, 14.81)
        for (z in zoomCycle) {
            repeat(15) {
                t += 50L
                val s = shiftCtrl.computeShift(
                    nowMs = t, zoom = z, route = route, overlay = overlay,
                    markerLat = route.shape[25].lat, markerLon = route.shape[25].lon,
                    markerBearingDeg = 0f, snappedShapeIndex = 25,
                    minVisibleZoom = carMinZoom.toDouble()
                )
                assertTrue(s.dLat.isFinite() && s.dLon.isFinite() && s.appliedOffsetMeters.isFinite())
            }
        }
        // At final zoom 14.81 after settling (> 400ms fade), lane shift must be fully active (blue lane aligned)
        val settled = shiftCtrl.computeShift(
            nowMs = t + 500L, zoom = 14.81, route = route, overlay = overlay,
            markerLat = route.shape[25].lat, markerLon = route.shape[25].lon,
            markerBearingDeg = 0f, snappedShapeIndex = 25, minVisibleZoom = carMinZoom.toDouble()
        )
        assertTrue("Lane display shift must stay active at adapted car zoom 14.81", settled.appliedOffsetMeters > 3.0)
    }

    @Test
    fun carViewDiagnosticsFormatsAllFieldsLocalizedAndExcludesRawCoordinates() {
        CarViewDiagnosticsStore.reset()
        CarViewDiagnosticsStore.updatePhoneViewport(1080, 2400, 1080, 1560, 2.625f)
        CarViewDiagnosticsStore.updatePhoneCamera(15.55, 55.0, 12.0, 260.0, "APPROACH", true, 15.0f)
        CarViewDiagnosticsStore.updateCarViewport(
            1280, 720, 808, 672, 1.5f,
            com.example.car.RectBoundsSummary(448, 24, 1256, 696, true),
            com.example.car.RectBoundsSummary(448, 24, 1256, 696, true),
            com.example.car.ViewportFallbackSource.HOST_STABLE_AND_VISIBLE
        )
        CarViewDiagnosticsStore.updateCarCamera(
            CarMapView.MATCH_PHONE, true, PhoneViewportSource.LIVE, 14.81, 55.0, 12.0, 255.0, "APPROACH", true, 14.11f
        )
        CarViewDiagnosticsStore.recordProjectionErrorSample(0.4f)
        CarViewDiagnosticsStore.recordFrameTiming(isCar = true, frameIntervalMs = 16.5f)

        val snap = CarViewDiagnosticsStore.snapshot()
        val en = formatCarViewDiagnosticsSection(snap, EnglishStrings)
        val fa = formatCarViewDiagnosticsSection(snap, PersianStrings)

        assertTrue(en.contains("[Car view]"))
        assertTrue(fa.contains("[نمایش نقشه خودرو]"))
        assertTrue(en.contains("MATCH_PHONE=true"))
        assertTrue(en.contains("HOST_STABLE_AND_VISIBLE"))
        assertTrue(en.contains("14.81"))
        assertTrue(en.contains("14.11"))
        // Privacy check: must NEVER contain raw latitude/longitude coordinates
        assertFalse(en.contains("44.05"))
        assertFalse(en.contains("-123.08"))
    }
}

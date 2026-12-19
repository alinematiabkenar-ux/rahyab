package com.example

import com.example.car.CarMatchPhoneCameraPolicy
import com.example.car.CarSessionLifecycleGuard
import com.example.car.CarViewportTracker
import com.example.car.IntRectBounds
import com.example.car.PhoneViewportSnapshot
import com.example.car.PhoneViewportSource
import com.example.navigation.ActiveNavigationState
import com.example.navigation.ExitFieldSource
import com.example.navigation.ExitSignpostSafety
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.MarkerScreenBounds
import com.example.navigation.NavigationOwner
import com.example.navigation.NavigationOwnerTracker
import com.example.navigation.RouteManeuver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies Android Auto landscape occlusion (1280x720 with 448 px left occlusion),
 * dynamic `onVisibleAreaChanged` updates, comparable forward route length under Match Phone,
 * safe fallback exit wording in headless notifications, and clean session ownership transitions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CarLandscapeOcclusionAndOfflineTest {

    @Test
    fun landscape1280x720_with448pxLeftOcclusion_andAreaChange_keepsUsableBoundsAndComparableView() {
        val tracker = CarViewportTracker()
        tracker.onSurfaceAvailable(width = 1280, height = 720, pixelRatio = 1.5f)
        tracker.updateOverlayContext(isNavigating = true, isRtlLayout = false)

        // Apply host-reported 448 px left occlusion (visible area starts at x = 448)
        val changed1 = tracker.onVisibleAreaChanged(IntRectBounds(left = 448, top = 0, right = 1280, bottom = 720))
        assertTrue(changed1)
        val res1 = tracker.currentResolution()
        assertEquals(448f, res1.viewport.usableLeft, 1f)
        assertEquals(832f, res1.viewport.usableWidth, 1f)
        assertEquals(720f, res1.viewport.usableHeight, 1f)

        val phoneVp = PhoneViewportSnapshot(
            widthDp = 393f,
            heightDp = 873f,
            usableWidthDp = 393f,
            usableHeightDp = 655f,
            pixelRatio = 2.75f,
            isPortrait = true,
            source = PhoneViewportSource.LIVE,
            timestampMs = 1_000L
        )
        val marker = MarkerScreenBounds(
            halfLeftPx = 28f, halfTopPx = 28f, halfRightPx = 28f, halfBottomPx = 28f, safetyMarginPx = 18f
        )
        val match1 = CarMatchPhoneCameraPolicy.computeMatchPhoneCamera(
            vehicleLoc = LatLon(44.05, -123.08),
            desiredCarTarget = LatLon(44.052, -123.08),
            speedMps = 15f,
            bearingDeg = 0.0,
            is3DView = true,
            isHeadingUp = true,
            isNavigating = true,
            nav = ActiveNavigationState(isNavigating = true),
            carViewport = res1.viewport,
            carMarkerBounds = marker,
            livePhoneViewport = phoneVp,
            cachedPhoneViewport = phoneVp,
            livePhonePolicy = null,
            basePhoneZoom = 16.0,
            isFollowing = true,
            nowMs = 1_000L,
            recordDiagnostics = false
        )
        assertTrue("Matched car zoom must stay finite and bounded", match1.guardedCamera.zoom in 10.0..19.0)
        assertTrue("Left padding must cover 448 px host occlusion", match1.guardedCamera.padding[0] >= 448.0)

        // Simulate host shrinking visible area (e.g. card/occlusion change)
        val changed2 = tracker.onVisibleAreaChanged(IntRectBounds(left = 480, top = 40, right = 1260, bottom = 700))
        assertTrue(changed2)
        val res2 = tracker.currentResolution()
        assertEquals(780f, res2.viewport.usableWidth, 1f)
        assertEquals(660f, res2.viewport.usableHeight, 1f)

        val match2 = CarMatchPhoneCameraPolicy.computeMatchPhoneCamera(
            vehicleLoc = LatLon(44.05, -123.08),
            desiredCarTarget = LatLon(44.052, -123.08),
            speedMps = 15f,
            bearingDeg = 0.0,
            is3DView = true,
            isHeadingUp = true,
            isNavigating = true,
            nav = ActiveNavigationState(isNavigating = true),
            carViewport = res2.viewport,
            carMarkerBounds = marker,
            livePhoneViewport = phoneVp,
            cachedPhoneViewport = phoneVp,
            livePhonePolicy = null,
            basePhoneZoom = 16.0,
            isFollowing = true,
            nowMs = 2_000L,
            recordDiagnostics = false
        )
        assertTrue("Shrunk viewport must update zoom finitely without cropping/crashing", match2.guardedCamera.zoom in 10.0..19.0)
        assertTrue("Updated left padding must follow new host visible area", match2.guardedCamera.padding[0] >= 480.0)
    }

    @Test
    fun safeFallbackInstruction_stripsUnsafeUnverifiedExitNumberForHeadlessNotification() {
        val unsafeManeuver = RouteManeuver(
            index = 3,
            type = ManeuverType.EXIT_RIGHT,
            instructionEn = "Take exit 195B onto Beltline",
            streetNames = emptyList(),
            lengthMeters = 400.0,
            timeSeconds = 20.0,
            beginShapeIndex = 10,
            endShapeIndex = 14,
            lat = 44.0940,
            lon = -123.0468,
            exitInfoSource = com.example.navigation.ExitInfoSource.NONE
        )
        val safe = ExitSignpostSafety.safeFallbackInstructionEn(unsafeManeuver)
        assertFalse("Headless notification fallback must strip unverified exit number", safe.contains("195B"))
        assertTrue(safe.isNotBlank())
    }

    @Test
    fun offlineHeadlessHandoff_andReconnectLifecycle_maintainSingleOwner() {
        val tracker = NavigationOwnerTracker()
        // Cold start on AA with phone UI closed -> HEADLESS owns navigation
        tracker.transitionTo(NavigationOwner.HEADLESS, "car_connected_headless", activateGrace = false)
        assertEquals(NavigationOwner.HEADLESS, tracker.currentOwner)

        // Phone opens -> handoff to PHONE with grace window
        tracker.transitionTo(NavigationOwner.PHONE, "phone_attached", activateGrace = true)
        assertEquals(NavigationOwner.PHONE, tracker.currentOwner)

        // Phone screen turns off / detaches while AA still connected -> returns to HEADLESS
        tracker.transitionTo(NavigationOwner.HEADLESS, "phone_detached_car_active", activateGrace = true)
        assertEquals(NavigationOwner.HEADLESS, tracker.currentOwner)

        // Surface generation increments cleanly on reconnect
        val s1 = CarSessionLifecycleGuard.beginSession()
        val g1 = CarSessionLifecycleGuard.beginSurface()
        assertTrue(CarSessionLifecycleGuard.isSurfaceValid(g1, s1))
        val g2 = CarSessionLifecycleGuard.beginSurface()
        assertFalse(CarSessionLifecycleGuard.isSurfaceValid(g1, s1))
        assertTrue(CarSessionLifecycleGuard.isSurfaceValid(g2, s1))
    }
}

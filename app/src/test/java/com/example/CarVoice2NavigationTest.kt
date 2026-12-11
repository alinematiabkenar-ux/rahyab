package com.example

import com.example.car.CarPoseGate
import com.example.data.search.PlaceSearchResult
import com.example.navigation.ActiveNavigationState
import com.example.navigation.ArrivalParkingCardController
import com.example.navigation.ArrivalParkingOutcome
import com.example.navigation.CarSyncDiagnosticsStore
import com.example.navigation.DestinationParkingOption
import com.example.navigation.DisplayPoseResolver
import com.example.navigation.GpsFix
import com.example.navigation.LatLon
import com.example.navigation.ParkingSpotType
import com.example.navigation.PoseIntervalTracker
import com.example.navigation.SharedNavigationStateStore
import com.example.navigation.TravelMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * F4: Unit tests covering CARVOICE2 navigation/sync items F1 (free-drive heading parity),
 * F2 (monotonic poseElapsedMs + anim interval fallback), and P1 (arrival-only parking card).
 */
class CarVoice2NavigationTest {

    @Before
    fun setUp() {
        CarSyncDiagnosticsStore.clearForTest()
    }

    // --- F1: Free-drive heading parity ---

    @Test
    fun f1_freeDriveHeadingOnlyPublishAndCarPoseGate() {
        val store = SharedNavigationStateStore()
        val freeDriveNav = ActiveNavigationState(isNavigating = false)
        val fix = GpsFix(
            44.0521, -123.0868, bearing = 90f, hasBearing = true, speedMps = 0f,
            accuracyMeters = 5f, timestampMs = 1_000L, elapsedRealtimeMs = 10_000L
        )
        val basePose = store.publishDisplayPose(freeDriveNav, fix, userHeadingDegrees = 90f, nowElapsedMs = 10_000L)
        assertNotNull(basePose)
        assertFalse(basePose!!.isHeadingOnly)

        // 1-degree heading change must NOT publish
        val tooSmall = store.publishHeadingOnlyDisplayPose(91f, freeDriveNav, nowElapsedMs = 10_200L)
        assertNull("1-degree heading change must be ignored", tooSmall)

        // 5-degree heading change in free drive MUST publish heading-only pose
        val rotPose = store.publishHeadingOnlyDisplayPose(95f, freeDriveNav, nowElapsedMs = 10_250L)
        assertNotNull("5-degree heading change must publish", rotPose)
        assertTrue(rotPose!!.isHeadingOnly)
        assertEquals(basePose.seq + 1L, rotPose.seq)
        assertEquals(basePose.lat, rotPose.lat, 1e-7)
        assertEquals(basePose.lon, rotPose.lon, 1e-7)
        assertEquals(basePose.speedMps, rotPose.speedMps, 1e-4f)
        assertEquals(basePose.poseElapsedMs, rotPose.poseElapsedMs)
        assertEquals(95.0f, rotPose.bearingDeg, 1e-3f)

        // No heading-only poses during active navigation
        val activeNav = ActiveNavigationState(isNavigating = true, snappedLocation = LatLon(44.0521, -123.0868))
        val navRot = store.publishHeadingOnlyDisplayPose(140f, activeNav, nowElapsedMs = 10_500L)
        assertNull("Heading-only pose must never publish during active navigation", navRot)

        // CarPoseGate accepts heading-only pose without altering prevPoseElapsedMs for next position fix
        val gate = CarPoseGate()
        val d1 = gate.evaluate(basePose)
        assertTrue(d1 is CarPoseGate.Decision.Accepted)
        val dRot = gate.evaluate(rotPose)
        assertTrue("CarPoseGate must accept heading-only pose", dRot is CarPoseGate.Decision.Accepted)
        assertEquals(10_000L, (dRot as CarPoseGate.Decision.Accepted).prevPoseElapsedMs)

        // Next position pose 1000 ms later sees exact prevPoseElapsedMs == 10_000L (interval 1000 ms unchanged)
        val fix2 = fix.copy(lat = 44.0525, elapsedRealtimeMs = 11_000L, timestampMs = 2_000L)
        val posPose2 = store.publishDisplayPose(freeDriveNav, fix2, userHeadingDegrees = 95f)!!
        val d2 = gate.evaluate(posPose2)
        assertTrue(d2 is CarPoseGate.Decision.Accepted)
        assertEquals(1000L, posPose2.poseElapsedMs - (d2 as CarPoseGate.Decision.Accepted).prevPoseElapsedMs)

        // Counted in headingOnlyPoses, NOT duplicates or restarts
        val snap = CarSyncDiagnosticsStore.snapshot.value
        assertEquals("Heading-only pose must be counted in headingOnlyPoses", 1, snap.headingOnlyPoses)
        assertEquals("Heading-only pose must not be counted as duplicate", 0, snap.carDupSeqDropped)
        assertEquals("Heading-only pose must not be counted as restart", 0, snap.carAnimRestartsPerMin)
    }

    // --- F2: Pose time never goes backwards ---

    @Test
    fun f2_deadReckoningThenOlderRealFixIsClampedAndAccepted() {
        val store = SharedNavigationStateStore()
        val nav = ActiveNavigationState(
            isNavigating = true,
            snappedLocation = LatLon(44.0521, -123.0868),
            snappedBearing = 180f,
            currentSpeedMps = 12f
        )
        val drFix = GpsFix(
            44.0521, -123.0868, bearing = 180f, hasBearing = true, speedMps = 12f,
            accuracyMeters = 5f, timestampMs = 50_000L, elapsedRealtimeMs = 50_000L
        )
        val poseAtT = store.publishDisplayPose(nav, drFix, userHeadingDegrees = 180f)!!
        assertEquals(50_000L, poseAtT.poseElapsedMs)

        // Delayed real fix arrives with elapsedRealtimeMs = T - 300 (49_700)
        val olderFix = drFix.copy(lat = 44.0523, elapsedRealtimeMs = 49_700L, timestampMs = 49_700L)
        val poseAfterOlder = store.publishDisplayPose(
            nav.copy(snappedLocation = LatLon(44.0523, -123.0868)), olderFix, userHeadingDegrees = 180f
        )!!
        assertTrue("poseElapsedMs must never go backwards", poseAfterOlder.poseElapsedMs >= poseAtT.poseElapsedMs)
        assertEquals("Original fixElapsedMs must be preserved for diagnostics", 49_700L, poseAfterOlder.fixElapsedMs)

        // CarPoseGate accepts the clamped pose
        val gate = CarPoseGate()
        assertTrue(gate.evaluate(poseAtT) is CarPoseGate.Decision.Accepted)
        assertTrue(
            "CarPoseGate must accept post-tunnel fix with clamped poseElapsedMs",
            gate.evaluate(poseAfterOlder) is CarPoseGate.Decision.Accepted
        )
    }

    @Test
    fun f2_zeroIntervalReusesLastValidOrDefaultsTo1000Ms() {
        // Zero interval with no prior valid interval -> default 1000 ms
        assertEquals(
            DisplayPoseResolver.DEFAULT_POSE_ANIM_MS,
            DisplayPoseResolver.computePoseAnimDurationMs(
                prevPoseElapsedMs = 10_000L, currentPoseElapsedMs = 10_000L,
                isSimulated = false, lastValidIntervalMs = 0L
            )
        )
        // Zero interval with prior valid 650 ms -> reuses 650 ms
        assertEquals(
            650,
            DisplayPoseResolver.computePoseAnimDurationMs(
                prevPoseElapsedMs = 10_000L, currentPoseElapsedMs = 10_000L,
                isSimulated = false, lastValidIntervalMs = 650L
            )
        )
        // Zero interval with huge prior interval -> clamped to 1200 ms
        assertEquals(
            1200,
            DisplayPoseResolver.computePoseAnimDurationMs(
                prevPoseElapsedMs = 10_000L, currentPoseElapsedMs = 10_000L,
                isSimulated = false, lastValidIntervalMs = 2500L
            )
        )

        // PoseIntervalTracker unifies phone & car behavior
        val tracker = PoseIntervalTracker()
        assertEquals(1000, tracker.nextAnimDurationMs(10_000L, isSimulated = false, simMultiplier = 1, forceImmediate = false))
        assertEquals(700, tracker.nextAnimDurationMs(10_700L, isSimulated = false, simMultiplier = 1, forceImmediate = false))
        // Repeated timestamp (clamped after tunnel) reuses last valid 700 ms instead of jumping/freezing
        assertEquals(700, tracker.nextAnimDurationMs(10_700L, isSimulated = false, simMultiplier = 1, forceImmediate = false))
    }

    // --- P1: Parking card only after arrival ---

    @Test
    fun p1_parkingCardHiddenWhileDrivingShownOnArrivalAndAutoHidesProperly() {
        val ctrl = ArrivalParkingCardController()
        val origDest = PlaceSearchResult(
            id = "dest1", name = "Downtown Cafe", brand = "", category = "cafe",
            address = "100 Oak St", city = "Eugene", stateCode = "OR", postcode = "97401",
            lat = 44.0521, lon = -123.0868, distanceMeters = 0.0, relevanceScore = 100.0, source = "fts"
        )
        val lot = DestinationParkingOption(
            id = "lot1", name = "Oak Garage", lat = 44.0525, lon = -123.0865,
            type = ParkingSpotType.GARAGE, straightLineMeters = 55.0, walkDistanceMeters = 70.0, walkMinutes = 1
        )

        // At 500 m remaining while driving: start background search
        assertTrue(ctrl.shouldStartBackgroundSearch("r1", isNavigating = true, hasArrived = false, TravelMode.DRIVE, 500.0, false))
        ctrl.markBackgroundSearchStarted("r1")
        // Search finishes while still driving -> MUST NOT show card!
        val showWhileDriving = ctrl.onBackgroundSearchFinished("r1", listOf(lot), nowMs = 1_000L)
        assertFalse("Card must NEVER show while driving at 500 m left", showWhileDriving)
        assertFalse(ctrl.isArrivalCardVisible)

        // On arrival in DRIVE mode -> card IS shown
        val outcome = ctrl.onArrivedInDriveMode("r1", nowMs = 20_000L, origDest, wasSimulating = false, routingPackCode = "OR")
        assertTrue(outcome is ArrivalParkingOutcome.ShowNow)
        assertEquals(listOf(lot), (outcome as ArrivalParkingOutcome.ShowNow).options)
        assertTrue(ctrl.isArrivalCardVisible)
        // Survives post-arrival stopNavigation()
        assertTrue("Arrival card must survive automatic post-arrival stopNavigation", ctrl.isPreservingArrivalState())

        // Speed > 15 km/h for only 5 s -> NOT hidden yet; drop below 15 km/h resets timer
        assertFalse(ctrl.shouldAutoHide(speedMps = 5.0f, nowMs = 25_000L))
        assertFalse(ctrl.shouldAutoHide(speedMps = 5.0f, nowMs = 30_000L))
        assertFalse(ctrl.shouldAutoHide(speedMps = 2.0f, nowMs = 31_000L))
        assertTrue(ctrl.isArrivalCardVisible)

        // Sustained > 15 km/h for 10 continuous seconds -> auto-hides!
        assertFalse(ctrl.shouldAutoHide(speedMps = 5.0f, nowMs = 40_000L))
        assertTrue("Card must auto-hide after >15 km/h for 10s", ctrl.shouldAutoHide(speedMps = 5.0f, nowMs = 50_000L))
        assertFalse(ctrl.isArrivalCardVisible)

        // Re-test 5-minute timeout
        ctrl.markBackgroundSearchStarted("r2")
        ctrl.onBackgroundSearchFinished("r2", listOf(lot), nowMs = 60_000L)
        ctrl.onArrivedInDriveMode("r2", nowMs = 70_000L, origDest, wasSimulating = false, routingPackCode = "OR")
        assertFalse(ctrl.shouldAutoHide(speedMps = 0f, nowMs = 70_000L + 299_000L))
        assertTrue("Card must auto-hide after 5 minutes", ctrl.shouldAutoHide(speedMps = 0f, nowMs = 70_000L + 300_000L))

        // Re-test selecting an option after navigation ended preserves original destination
        ctrl.markBackgroundSearchStarted("r3")
        ctrl.onBackgroundSearchFinished("r3", listOf(lot), nowMs = 400_000L)
        ctrl.onArrivedInDriveMode("r3", nowMs = 410_000L, origDest, wasSimulating = true, routingPackCode = "OR")
        val ctx = ctrl.consumeForSelectedParking()
        assertNotNull("Selecting from arrival card must return ArrivalParkingSelectionContext", ctx)
        assertEquals(origDest, ctx!!.originalDestination)
        assertTrue(ctx.wasSimulating)
        assertEquals("OR", ctx.routingPackCode)
        assertFalse("Selecting option must hide card", ctrl.isArrivalCardVisible)

        // Dismiss / new route hides card
        ctrl.markBackgroundSearchStarted("r4")
        ctrl.onBackgroundSearchFinished("r4", listOf(lot), nowMs = 500_000L)
        ctrl.onArrivedInDriveMode("r4", nowMs = 510_000L, origDest, wasSimulating = false, routingPackCode = "OR")
        ctrl.clearAll()
        assertFalse(ctrl.isArrivalCardVisible)
        assertFalse(ctrl.isPreservingArrivalState())
    }
}

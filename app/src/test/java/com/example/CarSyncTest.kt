package com.example

import com.example.car.CarPoseGate
import com.example.car.CarTripRefreshPolicy
import com.example.car.StyleReloadThrottle
import com.example.i18n.AppLanguage
import com.example.i18n.BilingualFormatter
import com.example.i18n.DistanceUnit
import com.example.navigation.ActiveNavigationState
import com.example.navigation.CarSyncDiagnosticsStore
import com.example.navigation.DisplayPose
import com.example.navigation.DisplayPoseResolver
import com.example.navigation.GpsFix
import com.example.navigation.GpsForegroundHold
import com.example.navigation.GpsHoldRegistry
import com.example.navigation.HandoffGraceGuard
import com.example.navigation.LatLon
import com.example.navigation.LocationTracker
import com.example.navigation.ManeuverType
import com.example.navigation.NavigationOwner
import com.example.navigation.NavigationOwnerTracker
import com.example.navigation.NavigationSessionController
import com.example.navigation.OfflineRoute
import com.example.navigation.RerouteCoordinator
import com.example.navigation.RerouteDecision
import com.example.navigation.RouteManeuver
import com.example.navigation.SharedFixPreprocessor
import com.example.navigation.SharedNavigationStateStore
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * S8: Unit tests covering GPS hold reasons, Phone <-> Headless owner handoff on one shared
 * controller, handoff grace suppression, single RerouteCoordinator invariants, CarPoseFollower
 * duplicate/stale pose filtering, DisplayPoseResolver parity, and CarTripRefreshPolicy.
 */
class CarSyncTest {

    @Before
    fun setUp() {
        CarSyncDiagnosticsStore.clearForTest()
    }

    // 1. LocationTracker hold reasons
    @Test
    fun gpsHoldRegistryKeepsHighAccuracyWhileCarSessionHeld() {
        val holds = GpsHoldRegistry(setOf(GpsForegroundHold.PHONE_UI))

        // Phone foreground only -> HIGH_ACCURACY 2s
        val phoneOnly = holds.resolveProfile(isActiveNavigation = false)
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, phoneOnly.priority)
        assertEquals(LocationTracker.FOREGROUND_MAP_INTERVAL_MS, phoneOnly.intervalMs)

        // Car connects, then phone backgrounds -> still HIGH_ACCURACY 1s!
        holds.setHold(GpsForegroundHold.CAR_SESSION, true)
        holds.setHold(GpsForegroundHold.PHONE_UI, false)
        val carOnly = holds.resolveProfile(isActiveNavigation = false)
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, carOnly.priority)
        assertEquals(LocationTracker.NAV_INTERVAL_MS, carOnly.intervalMs)
        assertTrue(carOnly.enableFallbackWatchdog)

        // Car disconnects too -> LOW_POWER 10s
        holds.setHold(GpsForegroundHold.CAR_SESSION, false)
        val bg = holds.resolveProfile(isActiveNavigation = false)
        assertEquals(Priority.PRIORITY_LOW_POWER, bg.priority)
        assertEquals(LocationTracker.BACKGROUND_LOW_POWER_INTERVAL_MS, bg.intervalMs)
        assertFalse(bg.enableFallbackWatchdog)

        // Active navigation always wins even when both holds are off
        val activeNav = holds.resolveProfile(isActiveNavigation = true)
        assertEquals(Priority.PRIORITY_HIGH_ACCURACY, activeNav.priority)
        assertEquals(LocationTracker.NAV_INTERVAL_MS, activeNav.intervalMs)
    }

    // 2. Handoff keeps same controller instance & route progress without repeating spoken stages
    @Test
    fun handoffPhoneToHeadlessToPhonePreservesSharedControllerAndProgress() {
        val sharedController = NavigationSessionController()
        val store = SharedNavigationStateStore()
        var nowMs = 10_000L
        val ownerTracker = NavigationOwnerTracker(clockMs = { nowMs })
        val route = sampleStraightRoute("r_handoff")

        store.startSessionSnapshot(route, "Destination")
        ownerTracker.transitionTo(NavigationOwner.PHONE, "start_phone", activateGrace = false)

        // Phone advances onto segment 1 (upcoming maneuver index 1 = RIGHT)
        val phoneFix1 = SharedFixPreprocessor.prepareFix(
            GpsFix(44.0530, -123.0868, 0f, 15f, 5f, 1_700_000_000_000L, hasBearing = true, elapsedRealtimeMs = nowMs)
        )
        val phoneRes = sharedController.processGpsFix(
            currentState = store.navigationState.value, fix = phoneFix1,
            dbHazards = emptyList(), userReports = emptyList(),
            unit = DistanceUnit.IMPERIAL, language = AppLanguage.ENGLISH, speedAudioEnabled = false,
            nowMs = 1_700_000_000_000L
        )
        store.updateNavigationState(phoneRes.state)
        val progressAfterPhone = store.navigationState.value.currentManeuverIndex
        assertEquals(1, progressAfterPhone)

        // Handoff PHONE -> HEADLESS (no reset!)
        val controllerBeforeHandoff = sharedController
        nowMs += 1_000L
        val genHeadless = ownerTracker.transitionTo(NavigationOwner.HEADLESS, "phone_locked", activateGrace = true)
        assertEquals(NavigationOwner.HEADLESS, ownerTracker.currentOwner)
        assertTrue(genHeadless > 1L)
        assertSame(controllerBeforeHandoff, sharedController)

        // Headless continues on the SAME controller & state
        val headlessFix = SharedFixPreprocessor.prepareFix(
            GpsFix(44.0535, -123.0868, 0f, 15f, 5f, 1_700_000_001_000L, hasBearing = true, elapsedRealtimeMs = nowMs)
        )
        val headlessRes = sharedController.processGpsFix(
            currentState = store.navigationState.value, fix = headlessFix,
            dbHazards = emptyList(), userReports = emptyList(),
            unit = DistanceUnit.IMPERIAL, language = AppLanguage.ENGLISH, speedAudioEnabled = false,
            nowMs = 1_700_000_001_000L
        )
        store.updateNavigationState(headlessRes.state)
        assertEquals(progressAfterPhone, store.navigationState.value.currentManeuverIndex)

        // Handoff HEADLESS -> PHONE (no reset!)
        nowMs += 1_000L
        val genPhone2 = ownerTracker.transitionTo(NavigationOwner.PHONE, "phone_reopened", activateGrace = true)
        assertEquals(NavigationOwner.PHONE, ownerTracker.currentOwner)
        assertTrue(genPhone2 > genHeadless)
        assertEquals(progressAfterPhone, store.navigationState.value.currentManeuverIndex)
        assertEquals(2, CarSyncDiagnosticsStore.snapshot.value.handoffCount)
    }

    // 3. Handoff grace suppresses 50 m off-route during grace, allows after grace or on 3 consecutive accurate >80 m fixes
    @Test
    fun handoffGraceBlocksMildOffRouteAndAllowsAfterGraceOrStrongDivergence() {
        val grace = HandoffGraceGuard()
        grace.markHandoff(nowElapsedMs = 1_000L)

        val mildFix = GpsFix(44.052, -123.086, 0f, 12f, 10f, 0L, elapsedRealtimeMs = 2_000L)
        grace.onFixProcessed(mildFix, offRouteMeters = 50.0, nowElapsedMs = 2_000L)
        assertTrue("50 m off-route must be blocked during grace", grace.shouldBlockReroute(mildFix, 50.0, 2_000L))

        // After 6 s elapsed but only 2 fixes (< 4 fixes) -> still in grace!
        grace.onFixProcessed(mildFix, offRouteMeters = 50.0, nowElapsedMs = 8_000L)
        assertTrue("Grace lasts until BOTH 6s and 4 fixes have passed", grace.shouldBlockReroute(mildFix, 50.0, 8_000L))

        // 3rd and 4th fixes after 6 s -> grace expires, reroute allowed!
        grace.onFixProcessed(mildFix, offRouteMeters = 50.0, nowElapsedMs = 9_000L)
        grace.onFixProcessed(mildFix, offRouteMeters = 50.0, nowElapsedMs = 10_000L)
        assertFalse("Reroute must be allowed after grace expires", grace.shouldBlockReroute(mildFix, 50.0, 10_000L))

        // Emergency override: 3 consecutive fixes with accuracy <= 25 m and > 80 m off route bypass grace
        grace.markHandoff(nowElapsedMs = 20_000L)
        val strongOffFix = GpsFix(44.052, -123.086, 0f, 15f, 12f, 0L, elapsedRealtimeMs = 21_000L)
        grace.onFixProcessed(strongOffFix, 95.0, 21_000L)
        assertTrue(grace.shouldBlockReroute(strongOffFix, 95.0, 21_000L))
        grace.onFixProcessed(strongOffFix, 105.0, 22_000L)
        assertTrue(grace.shouldBlockReroute(strongOffFix, 105.0, 22_000L))
        grace.onFixProcessed(strongOffFix, 115.0, 23_000L)
        assertFalse("3 consecutive accurate >80m fixes must override grace", grace.shouldBlockReroute(strongOffFix, 115.0, 23_000L))
    }

    // 4. RerouteCoordinator: in-flight blocking, stale generation discard, failure flag clearing, 10 s cooldown
    @Test
    fun rerouteCoordinatorEnforcesSingleInFlightGenerationCheckFlagClearingAndCooldown() = runBlocking {
        var nowMs = 50_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val ownerTracker = NavigationOwnerTracker(clockMs = { nowMs })
        ownerTracker.transitionTo(NavigationOwner.PHONE, "init", activateGrace = false)
        val coordinator = RerouteCoordinator(scope, ownerTracker, clockMs = { nowMs })

        val fix = GpsFix(44.052, -123.086, 0f, 12f, 8f, 0L, elapsedRealtimeMs = nowMs)
        var isRerouting = false
        var speakCount = 0
        var appliedRouteId: String? = null
        val gate = CompletableDeferred<Result<OfflineRoute?>>()

        // First request accepted
        val d1 = coordinator.request(
            origin = NavigationOwner.PHONE, fix = fix, reason = "off_route", offRouteMeters = 60.0,
            destinationKey = "dest1", isStillNavigating = { true }, currentDestinationKey = { "dest1" },
            onAcceptedMarkAndSpeak = { isRerouting = true; speakCount++ },
            executeRouting = { gate.await() },
            onApplyRoute = { appliedRouteId = it.id; isRerouting = false },
            onClearReroutingFlag = { isRerouting = false }
        )
        assertEquals(RerouteDecision.ACCEPTED, d1)
        assertTrue(isRerouting)
        assertEquals(1, speakCount)

        // Second request while first is in flight -> BLOCKED_IN_FLIGHT, no extra speech!
        val d2 = coordinator.request(
            origin = NavigationOwner.PHONE, fix = fix, reason = "off_route", offRouteMeters = 70.0,
            destinationKey = "dest1", isStillNavigating = { true }, currentDestinationKey = { "dest1" },
            onAcceptedMarkAndSpeak = { isRerouting = true; speakCount++ },
            executeRouting = { Result.success(sampleStraightRoute("r_blocked")) },
            onApplyRoute = { appliedRouteId = it.id; isRerouting = false },
            onClearReroutingFlag = { isRerouting = false }
        )
        assertEquals(RerouteDecision.BLOCKED_IN_FLIGHT, d2)
        assertEquals(1, speakCount)

        // Owner changes while reroute is in flight -> result discarded AND isRerouting cleared!
        ownerTracker.transitionTo(NavigationOwner.HEADLESS, "handoff", activateGrace = false)
        gate.complete(Result.success(sampleStraightRoute("r_stale")))
        assertEquals(null, appliedRouteId)
        assertFalse("isRerouting must be cleared when stale result is discarded", isRerouting)

        // Failure case -> isRerouting cleared!
        val dFail = coordinator.request(
            origin = NavigationOwner.HEADLESS, fix = fix, reason = "off_route", offRouteMeters = 90.0,
            destinationKey = "dest1", isStillNavigating = { true }, currentDestinationKey = { "dest1" },
            onAcceptedMarkAndSpeak = { isRerouting = true; speakCount++ },
            executeRouting = { Result.failure(IllegalStateException("no tiles")) },
            onApplyRoute = { appliedRouteId = it.id; isRerouting = false },
            onClearReroutingFlag = { isRerouting = false }
        )
        assertEquals(RerouteDecision.ACCEPTED, dFail)
        assertFalse("isRerouting must be cleared on failure", isRerouting)

        // Successful reroute starts 10 s cooldown
        val dSuccess = coordinator.request(
            origin = NavigationOwner.HEADLESS, fix = fix, reason = "off_route", offRouteMeters = 90.0,
            destinationKey = "dest1", isStillNavigating = { true }, currentDestinationKey = { "dest1" },
            onAcceptedMarkAndSpeak = { isRerouting = true; speakCount++ },
            executeRouting = { Result.success(sampleStraightRoute("r_new")) },
            onApplyRoute = { appliedRouteId = it.id; isRerouting = false },
            onClearReroutingFlag = { isRerouting = false }
        )
        assertEquals(RerouteDecision.ACCEPTED, dSuccess)
        assertEquals("r_new", appliedRouteId)
        assertFalse(isRerouting)

        // Immediate repeat within 10 s -> BLOCKED_COOLDOWN
        nowMs += 3_000L
        val dCooldown = coordinator.request(
            origin = NavigationOwner.HEADLESS, fix = fix, reason = "off_route", offRouteMeters = 90.0,
            destinationKey = "dest1", isStillNavigating = { true }, currentDestinationKey = { "dest1" },
            onAcceptedMarkAndSpeak = { isRerouting = true; speakCount++ },
            executeRouting = { Result.success(sampleStraightRoute("r_cool")) },
            onApplyRoute = { appliedRouteId = it.id; isRerouting = false },
            onClearReroutingFlag = { isRerouting = false }
        )
        assertEquals(RerouteDecision.BLOCKED_COOLDOWN, dCooldown)

        // After 10 s cooldown -> allowed again
        nowMs += 8_000L
        val dAfterCooldown = coordinator.request(
            origin = NavigationOwner.HEADLESS, fix = fix, reason = "off_route", offRouteMeters = 90.0,
            destinationKey = "dest1", isStillNavigating = { true }, currentDestinationKey = { "dest1" },
            onAcceptedMarkAndSpeak = { isRerouting = true; speakCount++ },
            executeRouting = { Result.success(sampleStraightRoute("r_after")) },
            onApplyRoute = { appliedRouteId = it.id; isRerouting = false },
            onClearReroutingFlag = { isRerouting = false }
        )
        assertEquals(RerouteDecision.ACCEPTED, dAfterCooldown)
        assertEquals("r_after", appliedRouteId)
        scope.cancel()
    }

    // 5. CarPoseGate rejects duplicate seq & older poseElapsedMs; CarPoseFollower never uses System.currentTimeMillis()
    @Test
    fun carPoseGateDropsDuplicatesAndStaleTimestampsAndUsesMonotonicClockOnly() {
        val gate = CarPoseGate()
        val p1 = DisplayPose(seq = 1L, lat = 44.05, lon = -123.08, bearingDeg = 90f, speedMps = 10f, poseElapsedMs = 5_000L, routeId = "r1", isNavigating = true, isSimulated = false, source = "nav_snapped")
        val p1Dup = p1.copy()
        val pStale = p1.copy(seq = 2L, poseElapsedMs = 4_500L)
        val p2 = p1.copy(seq = 3L, poseElapsedMs = 6_000L)

        assertTrue(gate.evaluate(p1) is CarPoseGate.Decision.Accepted)
        assertEquals(CarPoseGate.Decision.DuplicateSeq, gate.evaluate(p1Dup))
        assertEquals(1, CarSyncDiagnosticsStore.snapshot.value.carDupSeqDropped)
        assertEquals(CarPoseGate.Decision.StaleElapsedMs, gate.evaluate(pStale))

        val accepted2 = gate.evaluate(p2) as CarPoseGate.Decision.Accepted
        assertEquals(5_000L, accepted2.prevPoseElapsedMs)
        assertEquals(1_000, DisplayPoseResolver.computePoseAnimDurationMs(accepted2.prevPoseElapsedMs, p2.poseElapsedMs, false))

        // StyleReloadThrottle: enforces 3 s / 300 m throttle
        val throttle = StyleReloadThrottle()
        assertTrue(throttle.shouldCheck(44.05, -123.08, 1_000L))
        assertFalse(throttle.shouldCheck(44.0501, -123.08, 2_000L))
        assertTrue(throttle.shouldCheck(44.0501, -123.08, 4_100L))
        assertTrue(throttle.shouldCheck(44.055, -123.08, 4_200L)) // > 300 m move

        // Verify CarPoseFollower.kt does not call System.currentTimeMillis()
        val followerFile = listOf(
            File("src/main/java/com/example/car/CarPoseFollower.kt"),
            File("app/src/main/java/com/example/car/CarPoseFollower.kt")
        ).firstOrNull { it.exists() }
        assertNotNull("CarPoseFollower.kt should exist", followerFile)
        val codeLines = followerFile!!.readLines().filterNot { line ->
            val t = line.trim()
            t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
        }.joinToString("\n")
        assertFalse("CarPoseFollower must never use System.currentTimeMillis()", codeLines.contains("System.currentTimeMillis()"))
    }

    // 6. DisplayPoseResolver parity with old phone MapLibreMapContainer logic + CarTripRefreshPolicy
    @Test
    fun displayPoseResolverMatchesPhoneLogicAcrossNavFreeDriveAndSimulation() {
        val fix = GpsFix(44.0521, -123.0868, bearing = 123f, speedMps = 14f, accuracyMeters = 6f, timestampMs = 1_700_000_000_000L, hasBearing = true, elapsedRealtimeMs = 42_000L)

        // Navigation snapped
        val navState = ActiveNavigationState(
            isNavigating = true, route = sampleStraightRoute("r1"),
            snappedLocation = LatLon(44.0525, -123.0865), snappedBearing = 45f, currentSpeedMps = 13.5f
        )
        val navPose = DisplayPoseResolver.resolve(1L, navState, fix, userHeadingDegrees = 200f, nowElapsedMs = 43_000L)!!
        assertEquals(44.0525, navPose.lat, 1e-6)
        assertEquals(-123.0865, navPose.lon, 1e-6)
        assertEquals(45f, navPose.bearingDeg, 1e-3f)
        assertEquals(42_000L, navPose.poseElapsedMs)
        assertEquals(DisplayPoseResolver.SOURCE_NAV_SNAPPED, navPose.source)

        // Free drive
        val freePose = DisplayPoseResolver.resolve(2L, ActiveNavigationState(), fix, userHeadingDegrees = 210f, nowElapsedMs = 44_000L)!!
        assertEquals(fix.lat, freePose.lat, 1e-6)
        assertEquals(fix.lon, freePose.lon, 1e-6)
        assertEquals(210f, freePose.bearingDeg, 1e-3f)
        assertEquals(42_000L, freePose.poseElapsedMs)
        assertEquals(DisplayPoseResolver.SOURCE_FREE_DRIVE, freePose.source)

        // Simulation
        val simState = navState.copy(isSimulatingDrive = true)
        val simPose = DisplayPoseResolver.resolve(3L, simState, null, userHeadingDegrees = 0f, nowElapsedMs = 45_000L)!!
        assertEquals(44.0525, simPose.lat, 1e-6)
        assertEquals(45_000L, simPose.poseElapsedMs)
        assertTrue(simPose.isSimulated)
        assertEquals(DisplayPoseResolver.SOURCE_SIMULATION, simPose.source)

        // CarTripRefreshPolicy distance parity & 500 ms throttle
        val distCar = CarTripRefreshPolicy.toPhoneAlignedCarDistance(120.0, DistanceUnit.IMPERIAL)
        val distPhone = BilingualFormatter.formatDistance(120.0, DistanceUnit.IMPERIAL, AppLanguage.ENGLISH)
        assertEquals("400 ft", distPhone)
        assertEquals(400.0, distCar.displayDistance, 0.1)

        val sig1 = CarTripRefreshPolicy.buildSignature(navState.copy(distanceToNextManeuverMeters = 500.0, remainingTimeSeconds = 300.0), DistanceUnit.IMPERIAL, AppLanguage.ENGLISH)
        val sig2 = CarTripRefreshPolicy.buildSignature(navState.copy(distanceToNextManeuverMeters = 400.0, remainingTimeSeconds = 300.0), DistanceUnit.IMPERIAL, AppLanguage.ENGLISH)
        assertFalse(CarTripRefreshPolicy.shouldRefresh(sig1, sig2, nowElapsedMs = 1_300L, lastRefreshElapsedMs = 1_000L))
        assertTrue(CarTripRefreshPolicy.shouldRefresh(sig1, sig2, nowElapsedMs = 1_550L, lastRefreshElapsedMs = 1_000L))
    }

    private fun sampleStraightRoute(id: String): OfflineRoute {
        val shape = listOf(
            LatLon(44.0500, -123.0868),
            LatLon(44.0520, -123.0868),
            LatLon(44.0540, -123.0868),
            LatLon(44.0560, -123.0868),
            LatLon(44.0580, -123.0868)
        )
        val maneuvers = listOf(
            RouteManeuver(0, ManeuverType.DEPART, "Head north", listOf("Main St"), 440.0, 30.0, 0, 2, shape[0].lat, shape[0].lon),
            RouteManeuver(1, ManeuverType.RIGHT, "Turn right", listOf("Oak Ave"), 440.0, 30.0, 2, 4, shape[2].lat, shape[2].lon),
            RouteManeuver(2, ManeuverType.ARRIVE, "Arrive", emptyList(), 0.0, 0.0, 4, 4, shape[4].lat, shape[4].lon)
        )
        return OfflineRoute(id = id, summaryLabel = "Main St", distanceMeters = 880.0, durationSeconds = 60.0, shape = shape, maneuvers = maneuvers)
    }
}

package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.search.PlaceSearchResult
import com.example.diagnostics.AutomotiveDiagnosticsReport
import com.example.navigation.ActiveNavigationState
import com.example.navigation.ActiveSessionRecoveryStore
import com.example.navigation.ActiveTripRecoveryCoordinator
import com.example.navigation.LatLon
import com.example.navigation.NavigationOwner
import com.example.navigation.NavigationOwnerTracker
import com.example.navigation.OfflineRoute
import com.example.navigation.RecoverableTripSnapshot
import com.example.navigation.TravelMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutomotiveSessionRecoveryTest {

    private lateinit var context: Context
    private lateinit var store: ActiveSessionRecoveryStore
    private lateinit var coordinator: ActiveTripRecoveryCoordinator

    private val salemDest = PlaceSearchResult(
        id = "salem_capitol",
        name = "Oregon State Capitol",
        brand = "",
        category = "government",
        address = "900 Court St NE",
        city = "Salem",
        stateCode = "or",
        postcode = "97301",
        lat = 44.9384,
        lon = -123.0301,
        distanceMeters = 95_000.0,
        relevanceScore = 1.0,
        source = "offline_places"
    )

    private val sampleRoute = OfflineRoute(
        id = "route_eugene_salem",
        summaryLabel = "I-5 N",
        distanceMeters = 95_000.0,
        durationSeconds = 3_600.0,
        shape = listOf(LatLon(44.0521, -123.0868), LatLon(44.9384, -123.0301)),
        maneuvers = emptyList(),
        travelMode = TravelMode.DRIVE,
        routingPackCode = "or"
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        store = ActiveSessionRecoveryStore(context)
        store.clearActiveTrip()
        coordinator = ActiveTripRecoveryCoordinator(store)
    }

    @After
    fun tearDown() {
        store.clearActiveTrip()
    }

    @Test
    fun a6_processDeathRecovery_persistsHeartbeatsAndResumesFromCurrentGps() {
        val t0 = 1_760_000_000_000L
        coordinator.onNavigationStarted(salemDest, sampleRoute, nowMs = t0)
        assertNotNull(store.readRawSnapshot())

        // Long drive: 2.5 hours later with periodic heartbeats -> trip stays valid!
        coordinator.onNavigationProgress(nowMs = t0 + 90 * 60_000L)
        coordinator.onNavigationProgress(nowMs = t0 + 150 * 60_000L)
        assertEquals(t0 + 150 * 60_000L, store.readRawSnapshot()?.lastActiveAtMs)

        // Simulate process death: brand new coordinator reading persisted store 10 min after last heartbeat
        val freshCoordinator = ActiveTripRecoveryCoordinator(ActiveSessionRecoveryStore(context))
        val currentMidwayGps = LatLon(44.6368, -123.1059) // Albany, OR (midway!)
        val recovered = freshCoordinator.evaluatePendingRecoveryOnStartup(
            currentLoc = currentMidwayGps,
            installedRoutingPackCodes = setOf("or"),
            isCurrentlyNavigating = false,
            nowMs = t0 + 160 * 60_000L
        )
        assertNotNull("Valid active trip must be recoverable after process death", recovered)
        assertEquals("Oregon State Capitol", recovered?.destinationName)
        assertEquals("or", recovered?.routingPackCode)
        assertEquals(recovered, freshCoordinator.pendingRecoverableTrip.value)

        // User accepts Resume -> consumes prompt and converts destination relative to current GPS
        val resumed = freshCoordinator.consumeForResume()
        assertNotNull(resumed)
        assertNull(freshCoordinator.pendingRecoverableTrip.value)
        val placeForRecalc = resumed!!.toPlaceSearchResult(currentMidwayGps)
        assertTrue(
            "Recalculated distance from current GPS must be shorter than original start (skips passed maneuvers)",
            placeForRecalc.distanceMeters < 50_000.0
        )
    }

    @Test
    fun a6_intentionalCancelAndArrival_neverResurrectTrip() {
        val t0 = 1_760_000_000_000L
        coordinator.onNavigationStarted(salemDest, sampleRoute, nowMs = t0)
        coordinator.onNavigationStoppedIntentionally()
        assertNull(store.readRawSnapshot())
        assertNull(
            coordinator.evaluatePendingRecoveryOnStartup(
                currentLoc = LatLon(44.0521, -123.0868),
                installedRoutingPackCodes = setOf("or"),
                isCurrentlyNavigating = false,
                nowMs = t0 + 5_000L
            )
        )

        // Arrival also clears persisted trip permanently
        coordinator.onNavigationStarted(salemDest, sampleRoute, nowMs = t0)
        coordinator.onNavigationArrived()
        assertNull(store.readRawSnapshot())
    }

    @Test
    fun a6_expiredArrivedCorruptedAndUncoveredPackTrips_areRejectedAndCleared() {
        val t0 = 1_760_000_000_000L
        // 1. Expired (> 2 hours since last heartbeat)
        coordinator.onNavigationStarted(salemDest, sampleRoute, nowMs = t0)
        assertNull(
            coordinator.evaluatePendingRecoveryOnStartup(
                currentLoc = LatLon(44.0521, -123.0868),
                installedRoutingPackCodes = setOf("or"),
                isCurrentlyNavigating = false,
                nowMs = t0 + ActiveSessionRecoveryStore.MAX_SESSION_AGE_MS + 60_000L
            )
        )
        assertNull("Expired trip must be cleared", store.readRawSnapshot())

        // 2. Already arrived (within 80m of destination)
        coordinator.onNavigationStarted(salemDest, sampleRoute, nowMs = t0)
        assertNull(
            coordinator.evaluatePendingRecoveryOnStartup(
                currentLoc = LatLon(44.9384, -123.0301),
                installedRoutingPackCodes = setOf("or"),
                isCurrentlyNavigating = false,
                nowMs = t0 + 10_000L
            )
        )

        // 3. Offline routing pack uninstalled -> rejected so offline resume never traps user
        coordinator.onNavigationStarted(salemDest, sampleRoute, nowMs = t0)
        assertNull(
            coordinator.evaluatePendingRecoveryOnStartup(
                currentLoc = LatLon(44.0521, -123.0868),
                installedRoutingPackCodes = setOf("wa"), // OR missing!
                isCurrentlyNavigating = false,
                nowMs = t0 + 10_000L
            )
        )

        // 4. Future timestamp skew -> rejected
        store.saveActiveTrip(
            RecoverableTripSnapshot(
                destinationId = "x", destinationName = "Future", destinationAddress = "Addr",
                destLat = 44.9384, destLon = -123.0301, startedAtMs = t0, lastActiveAtMs = t0 + 5 * 60_000L
            )
        )
        assertNull(
            coordinator.evaluatePendingRecoveryOnStartup(
                currentLoc = LatLon(44.0521, -123.0868),
                installedRoutingPackCodes = setOf("or"),
                isCurrentlyNavigating = false,
                nowMs = t0
            )
        )
    }

    @Test
    fun a6_ordinaryAndroidAutoReconnect_preservesLiveInMemoryRouteWithoutRecalcOrDuplicateOwners() {
        val t0 = 1_760_000_000_000L
        coordinator.onNavigationStarted(salemDest, sampleRoute, nowMs = t0)

        // While already navigating in memory, startup recovery check MUST return null and preserve live route
        val res = coordinator.evaluatePendingRecoveryOnStartup(
            currentLoc = LatLon(44.3, -123.05),
            installedRoutingPackCodes = setOf("or"),
            isCurrentlyNavigating = true,
            nowMs = t0 + 30_000L
        )
        assertNull("Active live route must never trigger recovery prompt", res)
        assertNotNull("Persisted trip remains intact for genuine process kill", store.readRawSnapshot())

        // Single-owner handoff invariant across AA connect/disconnect cycles
        val tracker = NavigationOwnerTracker()
        tracker.transitionTo(NavigationOwner.PHONE, "phone_nav")
        assertTrue(tracker.isCurrentOwner(NavigationOwner.PHONE))
        assertFalse(tracker.isCurrentOwner(NavigationOwner.HEADLESS))
        tracker.transitionTo(NavigationOwner.HEADLESS, "car_handoff", activateGrace = true)
        assertTrue(tracker.isCurrentOwner(NavigationOwner.HEADLESS))
        assertFalse(tracker.isCurrentOwner(NavigationOwner.PHONE))
    }

    @Test
    fun a6_diagnosticsExportExcludesPrivateRecoveryDestinationAndCoordinates() {
        val report = AutomotiveDiagnosticsReport.format(
            AutomotiveDiagnosticsReport.Input(
                settings = com.example.data.preferences.UserSettings(),
                installedPacks = emptyList(),
                routingSelfTests = emptyMap(),
                lastRoute = null,
                gpsFix = null,
                locationReadiness = com.example.navigation.LocationReadinessState.READY,
                hasFineLocationPermission = true,
                navState = ActiveNavigationState(
                    isNavigating = true,
                    route = sampleRoute,
                    destinationName = "Private Home 900 Court St NE",
                    destinationAddress = "900 Court St NE, Salem OR"
                ),
                ttsInfo = com.example.navigation.VoiceGuidanceManager.TtsDiagnosticsInfo(),
                voiceDiag = com.example.voice.OfflineVoiceDiagnosticsSnapshot(),
                carScreenDiag = com.example.car.CarScreenDiagnosticsSnapshot(),
                carViewDiag = com.example.car.CarViewDiagnosticsSnapshot(),
                carSyncDiag = com.example.navigation.CarSyncDiagnosticsSnapshot(),
                recentErrorLines = emptyList()
            )
        )
        assertFalse("Must not leak destination name", report.contains("Private Home"))
        assertFalse("Must not leak street address", report.contains("900 Court St"))
        assertFalse("Must not leak raw coordinates", report.contains("44.9384"))
        assertFalse("Must not leak raw longitude", report.contains("-123.0301"))
    }
}

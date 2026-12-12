package com.example

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.location.Location
import android.os.SystemClock
import androidx.car.app.validation.HostValidator
import androidx.test.core.app.ApplicationProvider
import com.example.car.CarScreenDiagnosticsSnapshot
import com.example.car.CarViewDiagnosticsSnapshot
import com.example.car.RahYabCarAppService
import com.example.data.preferences.UserSettings
import com.example.diagnostics.AutomotiveDiagnosticsReport
import com.example.diagnostics.PreDriveCheckStatus
import com.example.diagnostics.PreDriveSelfTestRunner
import com.example.i18n.AppLanguage
import com.example.navigation.ActiveNavigationState
import com.example.navigation.ActiveSessionRecoveryStore
import com.example.navigation.CarSyncDiagnosticsSnapshot
import com.example.navigation.GpsFix
import com.example.navigation.LaneDisplaySurface
import com.example.navigation.LatLon
import com.example.navigation.LocationReadinessState
import com.example.navigation.LocationRequestSpec
import com.example.navigation.LocationSubscriptionController
import com.example.navigation.LocationTracker
import com.example.navigation.RecoverableTripSnapshot
import com.example.navigation.SpeechContextTag
import com.example.navigation.SpeechPriority
import com.example.navigation.TravelMode
import com.example.navigation.TripRecoveryValidation
import com.example.navigation.TtsEngineDriver
import com.example.navigation.TtsUtteranceCallbacks
import com.example.navigation.VoiceGuidanceManager
import com.example.service.NavigationForegroundService
import com.example.voice.OfflineVoiceDiagnosticsSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

/**
 * DRIVE-READY D2/D3/D4/D7/D12/D13/D14/D15 Robolectric verification covering:
 * - Scenario 9: Screen lock/unlock & LaneDisplaySurface transitions
 * - Scenario 17: Competing audio interruption & speech queue recovery
 * - Scenario 18: Offline cold start with zero internet connectivity
 * - Scenario 19: Process kill & ActiveSessionRecoveryStore validation/rejection
 * - D3: Notification Stop action stops headless Android Auto navigation
 * - D4: LocationTracker non-finite/out-of-order rejection & async fused -> raw GPS fallback
 * - D13: RahYabCarAppService HostValidator debug vs release enforcement
 * - D15: AutomotiveDiagnosticsReport privacy redaction & PreDriveSelfTestRunner honest verdicts
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DriveReadyLifecycleAndSecurityTest {

    @Test
    fun d13_carAppService_usesAllowAllInDebugAndAllowlistInRelease() {
        val service = Robolectric.buildService(RahYabCarAppService::class.java).create().get()
        val debugValidator = service.createHostValidatorForFlags(ApplicationInfo.FLAG_DEBUGGABLE)
        val releaseValidator = service.createHostValidatorForFlags(0)
        assertEquals(HostValidator.ALLOW_ALL_HOSTS_VALIDATOR, debugValidator)
        assertNotEquals(
            "Release builds MUST NOT use HostValidator.ALLOW_ALL_HOSTS_VALIDATOR",
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR,
            releaseValidator
        )
    }

    @Test
    fun d4_locationTracker_rejectsNonFiniteZeroAndOutOfOrderStaleFixes() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val tracker = LocationTracker(ctx)

        assertFalse(LocationTracker.isValidCoordinate(Double.NaN, -123.0))
        assertFalse(LocationTracker.isValidCoordinate(44.0, Double.POSITIVE_INFINITY))
        assertFalse(LocationTracker.isValidCoordinate(0.0, 0.0))
        assertFalse(LocationTracker.isValidCoordinate(91.0, -123.0))
        assertTrue(LocationTracker.isValidCoordinate(44.0521, -123.0868))

        val baseNanos = SystemClock.elapsedRealtimeNanos()
        val goodLoc = Location("gps").apply {
            latitude = 44.0521; longitude = -123.0868; accuracy = 5f; speed = 15f; bearing = 90f
            time = System.currentTimeMillis(); elapsedRealtimeNanos = baseNanos + 2_000_000_000L
        }
        tracker.emitLocation(goodLoc)
        assertEquals(44.0521, tracker.currentFix.value!!.lat, 1e-6)

        // Out-of-order older fix (1 second earlier) must be rejected so vehicle marker never jumps backward
        val staleLoc = Location("fused").apply {
            latitude = 44.0500; longitude = -123.0868; accuracy = 4f; speed = 15f; bearing = 90f
            time = System.currentTimeMillis() - 1000L; elapsedRealtimeNanos = baseNanos + 1_000_000_000L
        }
        tracker.emitLocation(staleLoc)
        assertEquals("Stale out-of-order fix MUST be dropped", 44.0521, tracker.currentFix.value!!.lat, 1e-6)

        // (0.0, 0.0) null-island fix must be rejected
        val zeroLoc = Location("gps").apply {
            latitude = 0.0; longitude = 0.0; accuracy = 5f
            elapsedRealtimeNanos = baseNanos + 4_000_000_000L
        }
        tracker.emitLocation(zeroLoc)
        assertEquals("Null-island (0,0) fix MUST be dropped", 44.0521, tracker.currentFix.value!!.lat, 1e-6)
    }

    @Test
    fun d4_asyncFusedFailure_immediatelyActivatesRawGpsFallback() {
        var gpsFallbackCalls = 0
        val spec = LocationRequestSpec(
            label = "nav_1hz", priority = 100, intervalMs = 1000L, minIntervalMs = 500L,
            minDistanceMeters = 0f, enableFallbackWatchdog = true
        )
        val ctrl = LocationSubscriptionController(
            hasLocationPermission = { true },
            isLocationEnabled = { true },
            requestFused = { Result.success(Unit) },
            removeFused = {},
            requestGpsFallback = { gpsFallbackCalls++; Result.success(Unit) },
            removeGpsFallback = {}
        )
        assertTrue(ctrl.startOrApply(spec, forceRefresh = true))
        assertTrue(ctrl.isFusedSubscribed)
        assertFalse(ctrl.isGpsFallbackActive)

        // Simulate Play Services async failure while offline
        ctrl.markFusedAsyncFailure("API_UNAVAILABLE", fallbackSpec = spec)
        assertEquals("Raw GPS fallback must activate immediately on async fused failure", 1, gpsFallbackCalls)
        assertTrue("Tracking must remain active via raw GPS fallback", ctrl.isTracking)
        assertTrue(ctrl.isGpsFallbackActive)
    }

    @Test
    fun d3_scenario9_screenLockSurfaceResolution_andNotificationStopStopsHeadlessNav() {
        val app = ApplicationProvider.getApplicationContext<RahYabApplication>()
        val hub = app.navigationHub

        // Scenario 9: Screen lock/unlock & Android Auto surface resolution
        hub.setCarSessionConnected(false)
        hub.setPhoneUiInForeground(true)
        assertEquals(LaneDisplaySurface.PHONE_SCREEN, hub.resolveActiveLaneDisplaySurface(isScreenInteractiveOverride = true))
        assertEquals(LaneDisplaySurface.SCREEN_OFF, hub.resolveActiveLaneDisplaySurface(isScreenInteractiveOverride = false))
        hub.setCarSessionConnected(true)
        assertEquals(LaneDisplaySurface.ANDROID_AUTO, hub.resolveActiveLaneDisplaySurface(isScreenInteractiveOverride = false))
        hub.setCarSessionConnected(false)

        // D3: Notification Stop button stops headless navigation even when MainActivity is not running
        hub.stateStore._navigationState.value = ActiveNavigationState(isNavigating = true, destinationName = "Headless Test")
        val stopController = Robolectric.buildService(NavigationForegroundService::class.java).create()
        val stopIntent = Intent(app, NavigationForegroundService::class.java).apply {
            action = NavigationForegroundService.ACTION_STOP
        }
        stopController.get().onStartCommand(stopIntent, 0, 1)
        assertFalse("Notification ACTION_STOP must stop active headless navigation in hub", hub.navigationState.value.isNavigating)
    }

    @Test
    fun d12_scenario19_activeSessionRecoveryStore_acceptsFreshTripAndRejectsStaleArrivedInvalid() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = ActiveSessionRecoveryStore(ctx)
        store.clearActiveTrip()

        val now = 1_750_000_000_000L
        val eugene = LatLon(44.0521, -123.0868)
        val portland = LatLon(45.5152, -122.6784)

        // 1. Fresh trip saved 5 minutes ago -> VALID
        store.saveActiveTrip(
            RecoverableTripSnapshot(
                destinationId = "pdx", destinationName = "Portland", destinationAddress = "Portland, OR",
                destLat = portland.lat, destLon = portland.lon, travelMode = TravelMode.DRIVE,
                routingPackCode = "or", startedAtMs = now - 600_000L, lastActiveAtMs = now - 300_000L
            )
        )
        val valid = store.loadValidRecoverableTrip(currentLoc = eugene, nowMs = now)
        assertTrue("Fresh active trip should be recoverable", valid is TripRecoveryValidation.Valid)

        // 2. Expired trip (> 2 hours old) -> REJECTED & cleared
        val expired = store.loadValidRecoverableTrip(currentLoc = eugene, nowMs = now + ActiveSessionRecoveryStore.MAX_SESSION_AGE_MS + 10_000L)
        assertTrue("Expired trip MUST be rejected", expired is TripRecoveryValidation.Rejected)
        assertEquals(null, store.readRawSnapshot())

        // 3. Already near destination (< 80 m) -> REJECTED
        store.saveActiveTrip(
            RecoverableTripSnapshot(
                destinationId = "pdx", destinationName = "Portland", destinationAddress = "Portland, OR",
                destLat = portland.lat, destLon = portland.lon, startedAtMs = now - 10_000L, lastActiveAtMs = now - 1_000L
            )
        )
        val arrived = store.loadValidRecoverableTrip(currentLoc = portland, nowMs = now)
        assertTrue("Already-arrived destination MUST be rejected", arrived is TripRecoveryValidation.Rejected)
    }

    @Test
    fun d7_scenario17_competingAudioInterruption_recoversAndDeliversNextManeuver() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        var clock = 1_000L
        val spoken = mutableListOf<String>()
        val driver = object : TtsEngineDriver {
            override val isReady: Boolean = true
            override var isSpeaking: Boolean = false
            override fun speakSegment(text: String, isEnglish: Boolean, useFallbackEngine: Boolean, utteranceId: String, callbacks: TtsUtteranceCallbacks): Boolean {
                isSpeaking = true
                spoken.add(text)
                callbacks.onStart(utteranceId)
                // First utterance gets interrupted (e.g., incoming call / competing audio); second completes cleanly
                if (spoken.size == 1) {
                    isSpeaking = false
                    callbacks.onStop(utteranceId, true)
                } else {
                    isSpeaking = false
                    callbacks.onDone(utteranceId)
                }
                return true
            }
            override fun stopAll() { isSpeaking = false }
        }
        val vm = VoiceGuidanceManager(
            context = ctx, clockMs = { clock }, initExecutor = Executor { it.run() }
        )
        vm.setTestEngineDriver(driver)
        vm.speakCustomText("In half a mile, take exit 194B", AppLanguage.ENGLISH)
        clock += 5_000L
        vm.speakCustomText("Now take exit 194B", AppLanguage.ENGLISH)
        assertEquals(2, spoken.size)
        assertFalse("Voice queue must not deadlock after competing audio interruption", vm.isSpeakingOrQueued())
        vm.shutdown()
    }

    @Test
    fun d15_scenario18_automotiveReportPrivacySanitization_andHonestOfflinePreDriveSelfTest() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<RahYabApplication>()
        val report = AutomotiveDiagnosticsReport.format(
            AutomotiveDiagnosticsReport.Input(
                settings = UserSettings(language = AppLanguage.PERSIAN),
                installedPacks = emptyList(),
                routingSelfTests = emptyMap(),
                lastRoute = null,
                gpsFix = GpsFix(44.052112, -123.086845, 0f, 0f, 6.5f, System.currentTimeMillis(), provider = "gps"),
                locationReadiness = LocationReadinessState.READY,
                hasFineLocationPermission = true,
                navState = ActiveNavigationState(),
                ttsInfo = VoiceGuidanceManager.TtsDiagnosticsInfo(isInitialized = true, isEnglishUsInstalled = true),
                voiceDiag = OfflineVoiceDiagnosticsSnapshot(),
                carScreenDiag = CarScreenDiagnosticsSnapshot(),
                carViewDiag = CarViewDiagnosticsSnapshot(),
                carSyncDiag = CarSyncDiagnosticsSnapshot(),
                recentErrorLines = listOf("Err at 44.052112, -123.086845 with api_key=SECRET12345")
            )
        )
        assertTrue("Report must contain all 18 sections", report.contains("18. Errors"))
        assertFalse("Report MUST NOT leak raw GPS coordinates", report.contains("44.052112"))
        assertFalse("Report MUST NOT leak raw API keys/secrets", report.contains("SECRET12345"))
        assertTrue("Report must redact sensitive tokens", report.contains("[redacted]"))

        // Offline Pre-Drive Self-Test must never report false PASS for missing packs or unplugged Android Auto
        val selfTest = PreDriveSelfTestRunner.run(app)
        assertNotNull(selfTest)
        val packsCheck = selfTest.checks.first { it.id == "offline_packs" }
        val aaCheck = selfTest.checks.first { it.id == "android_auto" }
        assertEquals("Missing offline packs must FAIL honestly", PreDriveCheckStatus.FAIL, packsCheck.status)
        assertEquals("Unplugged Android Auto must report NOT_TESTED (never false PASS)", PreDriveCheckStatus.NOT_TESTED, aaCheck.status)
    }
}

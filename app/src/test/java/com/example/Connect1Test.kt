package com.example

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.car.CarScreenDiagnosticsSnapshot
import com.example.car.CarSessionAttemptLog
import com.example.car.CarSessionLifecycleGuard
import com.example.data.preferences.UserSettings
import com.example.diagnostics.CarSessionPersistenceWriter
import com.example.i18n.AppLanguage
import com.example.i18n.EnglishStrings
import com.example.i18n.PersianStrings
import com.example.navigation.LocationReadinessResolver
import com.example.navigation.LocationReadinessState
import com.example.navigation.RahYabNavigationHub
import com.example.service.NavigationForegroundService
import com.example.ui.screens.DiagnosticsCarLastSessionHelper
import com.example.ui.screens.DiagnosticsFullReportBuilder
import com.example.util.CrashLogManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Connect1Test {

    private lateinit var app: RahYabApplication

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        CarSessionAttemptLog.clearForTest()
        CarSessionAttemptLog.storageFile(app.filesDir).delete()
        CarSessionLifecycleGuard.clearForTest()
        NavigationForegroundService.resetForTesting()
        CrashLogManager.clearErrorLog(app)
    }

    @After
    fun tearDown() {
        CarSessionAttemptLog.clearForTest()
        CarSessionAttemptLog.storageFile(app.filesDir).delete()
        CarSessionLifecycleGuard.clearForTest()
        NavigationForegroundService.resetForTesting()
        CrashLogManager.clearErrorLog(app)
    }

    @Test
    fun c1_carAttemptLogRecordsLifecycleRotatesTo20MarksTimeoutAndFormatsReport() {
        val base = 1_765_000_000_000L
        // Record 22 attempts -> persists and keeps latest 20
        for (i in 1..22) {
            if (i == 22) CarSessionAttemptLog.markPhoneUiCreated()
            val t = base + i * 60_000L
            CarSessionAttemptLog.recordServiceCreate(app, nowMs = t)
            CarSessionAttemptLog.recordSessionCreate(app, nowMs = t + 10L)
            CarSessionAttemptLog.recordOnCreateScreen(app, carApiLevel = 7, nowMs = t + 25L)
            CarSessionAttemptLog.recordFirstTemplate(app, "CarHomeScreen", nowMs = t + 75L)
            CarSessionAttemptLog.recordSurfaceAvailable(app, 1280, 720, 240, nowMs = t + 110L)
            CarSessionAttemptLog.recordFirstMapFrame(app, nowMs = t + 240L)
            CarSessionAttemptLog.recordSessionEnd(app, "onDestroy near 44.0521,-123.0868", nowMs = t + 5_000L)
        }
        // Flush background persistence by waiting briefly for file write
        val file = CarSessionAttemptLog.storageFile(app.filesDir)
        val deadline = System.currentTimeMillis() + 2_000L
        while (!file.isFile && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        Thread.sleep(80)
        assertTrue("car_attempts.json should be persisted", file.isFile)
        val raw = file.readText(Charsets.UTF_8)
        assertFalse("Must not leak raw lat", raw.contains("44.0521"))
        assertFalse("Must not leak raw lon", raw.contains("-123.0868"))
        assertFalse("Must not contain lat key", raw.contains("\"lat\""))

        CarSessionAttemptLog.clearForTest()
        val loaded = CarSessionAttemptLog.ensureLoaded(app)
        assertEquals("Must rotate to max 20 attempts", 20, loaded.size)
        val newest = loaded.first()
        assertFalse("Attempt 22 after markPhoneUiCreated must be warm", newest.coldStart)
        assertTrue("Attempt 21 before markPhoneUiCreated must be cold", loaded[1].coldStart)
        assertEquals("first_map_frame", newest.lastStepReached)
        assertFalse(newest.incomplete)
        assertEquals(7, newest.carApiLevel)

        // Report contains [Car connection attempts] right after [Car screen] and before [Car view]
        val report = DiagnosticsFullReportBuilder.build(
            DiagnosticsFullReportBuilder.Input(
                strings = EnglishStrings,
                language = AppLanguage.ENGLISH,
                settings = UserSettings(),
                nowMs = base + 3_000_000L,
                carAttempts = loaded
            )
        )
        val carScreenIdx = report.indexOf("[${EnglishStrings.diagSectionCarScreen}]")
        val attemptsIdx = report.indexOf("[${EnglishStrings.diagSectionCarAttempts}]")
        val carViewIdx = report.indexOf("[${EnglishStrings.diagSectionCarView}]")
        assertTrue(carScreenIdx >= 0 && attemptsIdx > carScreenIdx && carViewIdx > attemptsIdx)
        val attemptsSection = report.substring(attemptsIdx, carViewIdx)
        // Shows at most 10 entries in Copy all
        assertTrue(attemptsSection.contains("10. "))
        assertFalse(attemptsSection.contains("11. "))
    }

    @Test
    fun c1_incompleteAttemptTimeoutMarksIncompleteAfterDelay() {
        CarSessionAttemptLog.incompleteTimeoutMs = 30L
        CarSessionAttemptLog.recordServiceCreate(app, nowMs = 1_765_001_000_000L)
        CarSessionAttemptLog.recordSessionCreate(app, nowMs = 1_765_001_000_010L)
        CarSessionAttemptLog.recordOnCreateScreen(app, carApiLevel = 7, nowMs = 1_765_001_000_020L)
        CarSessionAttemptLog.recordFirstTemplate(app, "CarHomeScreen", nowMs = 1_765_001_000_040L)

        val deadline = System.currentTimeMillis() + 1_500L
        while (CarSessionAttemptLog.attempts.value.firstOrNull()?.incomplete != true &&
            System.currentTimeMillis() < deadline
        ) {
            Thread.sleep(20)
        }
        val latest = CarSessionAttemptLog.attempts.value.first()
        assertTrue("Attempt without first map frame must be marked incomplete", latest.incomplete)
        assertEquals("first_template", latest.lastStepReached)
    }

    @Test
    fun c2_carServiceOnCreateAndHubCreationRemainLightweightAndLazy() {
        val t0 = System.nanoTime()
        val service = Robolectric.buildService(com.example.car.RahYabCarAppService::class.java).create().get()
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertNotNull(service)
        assertTrue("CarAppService.onCreate took too long (${elapsedMs}ms)", elapsedMs < 300L)
        assertFalse("MapLibre must stay uninitialized on CarAppService.onCreate", app.isMapLibreInitialized)
        assertFalse("PackManager must stay uninitialized on CarAppService.onCreate", app.isPackManagerInitialized)
        assertFalse("VoiceGuidanceManager must stay uninitialized on CarAppService.onCreate", app.isVoiceGuidanceInitialized)
        assertFalse("NavigationHub must stay uninitialized on CarAppService.onCreate", app.isNavigationHubInitialized)

        val attempt = CarSessionAttemptLog.attempts.value.firstOrNull()
        assertNotNull("Service creation must record a car attempt", attempt)
        assertEquals("service_create", attempt?.lastStepReached)

        // Constructing RahYabNavigationHub must keep VoiceGuidanceManager lazy
        val hub = RahYabNavigationHub(app)
        assertNotNull(hub)
        assertFalse("VoiceGuidanceManager must remain lazy when hub is constructed", app.isVoiceGuidanceInitialized)
    }

    @Test
    fun c3_foregroundServiceCatchesBlockedStartsRetriesOnceAndMissingPermissionIsClean() {
        // 1. Missing location permission does not crash and records diagnostic note + UI label
        shadowOf(app).denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        CarSessionAttemptLog.recordServiceCreate(app, nowMs = 1_765_002_000_000L)
        NavigationForegroundService.startOrUpdate(app, "Nav", "Head east")
        assertTrue(
            CarSessionAttemptLog.attempts.value.first().fgsNote.contains("location_permission_missing")
        )
        assertEquals(
            EnglishStrings.locationPermissionNeeded,
            LocationReadinessResolver.formatWaitingLabel(LocationReadinessState.PERMISSION_NEEDED, EnglishStrings)
        )
        assertEquals(
            PersianStrings.locationPermissionNeeded,
            LocationReadinessResolver.formatWaitingLabel(LocationReadinessState.PERMISSION_NEEDED, PersianStrings)
        )

        // 2. ForegroundServiceStartNotAllowedException / SecurityException / IllegalStateException caught cleanly
        shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        val blockedExceptions: List<Throwable> = listOf(
            ForegroundServiceStartNotAllowedException("background car start blocked"),
            SecurityException("denied"),
            IllegalStateException("background restricted")
        )
        for (ex in blockedExceptions) {
            NavigationForegroundService.resetForTesting()
            val invocations = AtomicInteger(0)
            NavigationForegroundService.startServiceInvoker = { _, _ ->
                if (invocations.incrementAndGet() == 1) throw ex
            }
            NavigationForegroundService.startOrUpdate(app, "Nav", "Route active")
            assertFalse(NavigationForegroundService.isRunning())
            val note = CarSessionAttemptLog.attempts.value.first().fgsNote
            assertTrue("Expected FGS blocked note for ${ex::class.java.simpleName}, got $note", note.contains("FGS blocked"))
            val crashLog = CrashLogManager.readLastErrorLines(app).joinToString("\n")
            assertTrue("Expected FGS error logged in CrashLogManager", crashLog.contains("startForegroundService blocked"))

            // First retry when car becomes visible succeeds once; second call is a no-op
            assertTrue(NavigationForegroundService.retryPendingStartIfCarVisible(app))
            assertEquals(2, invocations.get())
            assertFalse(NavigationForegroundService.retryPendingStartIfCarVisible(app))
            assertEquals(2, invocations.get())
        }
    }

    @Test
    fun c4_lifecycleGuardTracksResourcesZeroOnDisconnectInvalidatesStaleGenAndWaitsOffMainThread() {
        val gen1 = CarSessionLifecycleGuard.beginSession()
        val surf1 = CarSessionLifecycleGuard.beginSurface()
        assertTrue(CarSessionLifecycleGuard.isSessionActive(gen1))
        assertTrue(CarSessionLifecycleGuard.isSurfaceValid(surf1, gen1))

        val vd = Any()
        val pres = Any()
        val mv = Any()
        val surf = Any()
        CarSessionLifecycleGuard.onVirtualDisplayAcquired(vd)
        CarSessionLifecycleGuard.onPresentationAcquired(pres)
        CarSessionLifecycleGuard.onMapViewAcquired(mv)
        CarSessionLifecycleGuard.onSurfaceAcquired(surf)
        assertEquals(4, CarSessionLifecycleGuard.totalLiveResources())

        // Rapid reconnect starts before prior VirtualDisplay is released -> must wait off main thread
        val gen2 = CarSessionLifecycleGuard.beginSession()
        val surf2 = CarSessionLifecycleGuard.beginSurface()
        assertFalse("Old session gen must be invalid", CarSessionLifecycleGuard.isSessionActive(gen1))
        assertFalse("Old surface gen must be invalid", CarSessionLifecycleGuard.isSurfaceValid(surf1, gen1))
        assertTrue(CarSessionLifecycleGuard.isSurfaceValid(surf2, gen2))

        val readyCalled = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        CarSessionLifecycleGuard.awaitVirtualDisplayClearThenRun(
            timeoutMs = 1_500L,
            isStillValid = { CarSessionLifecycleGuard.isSurfaceValid(surf2, gen2) },
            onReadyOnMain = {
                readyCalled.set(true)
                latch.countDown()
            }
        )
        // Must NOT immediately invoke while vd is still held
        Thread.sleep(60)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse("Must not allocate a second VirtualDisplay while prior one is alive", readyCalled.get())

        // Release all resources (including double-release protection)
        CarSessionLifecycleGuard.onVirtualDisplayReleased(vd)
        CarSessionLifecycleGuard.onVirtualDisplayReleased(vd)
        CarSessionLifecycleGuard.onPresentationReleased(pres)
        CarSessionLifecycleGuard.onMapViewReleased(mv)
        CarSessionLifecycleGuard.onSurfaceReleased(surf)
        CarSessionLifecycleGuard.onSurfaceReleased(surf)
        assertEquals(0, CarSessionLifecycleGuard.totalLiveResources())

        val waitDeadline = System.currentTimeMillis() + 1_500L
        while (latch.count > 0 && System.currentTimeMillis() < waitDeadline) {
            shadowOf(Looper.getMainLooper()).idle()
            latch.await(25, TimeUnit.MILLISECONDS)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("onReadyOnMain should run after prior VirtualDisplay releases", readyCalled.get())

        CarSessionLifecycleGuard.endSession(gen2)
        assertEquals("0 (vd=0, pres=0, mv=0, surf=0)", CarSessionLifecycleGuard.resourceSummary())

        val carSection = DiagnosticsCarLastSessionHelper.formatCarScreenWithFallback(
            diag = CarScreenDiagnosticsSnapshot(isConnected = false),
            lastSession = null,
            strings = EnglishStrings,
            language = AppLanguage.ENGLISH
        )
        assertTrue(carSection.contains("Live car resources: 0 (vd=0, pres=0, mv=0, surf=0)"))
    }
}

package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.car.CarMapView
import com.example.car.CarMatchPhoneCameraPolicy
import com.example.car.CarPoseGate
import com.example.car.CarScreenDiagnosticsStore
import com.example.car.CarViewDiagnosticsStore
import com.example.car.PhoneViewportSnapshot
import com.example.car.PhoneViewportSource
import com.example.data.local.RahYabDatabase
import com.example.data.online.ValidatedInternetGate
import com.example.data.packs.StatePackManager
import com.example.data.search.PlaceSearchResult
import com.example.diagnostics.*
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.navigation.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A11 (Part 2): Automotive lifecycle, concurrency, reconnect, surface recreation,
 * low-memory trip recovery, pack corruption, offline gate, and bilingual voice stress tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutomotiveEnduranceLifecycleStressTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ValidatedInternetGate.clearForTest()
        CarSessionPersistenceWriter.awaitIdle(3_000L)
        CarSessionPersistenceWriter.resetMetricsForTest()
        CarSessionDiagnosticsRecorder.clearForTest()
        CarScreenDiagnosticsStore.resetForTest()
        CarViewDiagnosticsStore.reset()
        CarSyncDiagnosticsStore.clearForTest()
    }

    @After
    fun tearDown() {
        CarSessionPersistenceWriter.awaitIdle(3_000L)
        ValidatedInternetGate.clearForTest()
        File(context.filesDir, "packs").deleteRecursively()
        File(context.filesDir, "valhalla_tiles").deleteRecursively()
    }

    @Test(timeout = 20_000L)
    fun stress55AndroidAutoReconnectCyclesWithSimultaneousCameraAndDiagnosticsSaves() {
        val targetFile = File(tempFolder.newFolder("diag_stress"), "last_car_session.json")
        val ownerTracker = NavigationOwnerTracker()
        val errors = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(4)
        val latch = CountDownLatch(4)

        // Worker 1: 55 AA connect / disconnect / reconnect cycles
        pool.submit {
            try {
                for (cycle in 1..55) {
                    val now = 1_760_000_000_000L + cycle * 2_000L
                    ownerTracker.transitionTo(NavigationOwner.HEADLESS, "aa_connect_$cycle", activateGrace = true)
                    CarSessionDiagnosticsRecorder.startSessionCounters(now)
                    CarScreenDiagnosticsStore.onSessionConnected(6)
                    CarSyncDiagnosticsStore.setCarSessionConnected(true)
                    CarSessionDiagnosticsRecorder.enqueueSaveToFile(targetFile, isFinal = false, nowMs = now + 500L)
                    CarViewDiagnosticsStore.onCarDisconnected()
                    CarSyncDiagnosticsStore.setCarSessionConnected(false)
                    CarScreenDiagnosticsStore.onSessionDisconnected()
                    CarSessionDiagnosticsRecorder.enqueueSaveToFile(targetFile, isFinal = true, nowMs = now + 1_000L)
                    ownerTracker.transitionTo(NavigationOwner.PHONE, "aa_disconnect_$cycle", activateGrace = true)
                }
            } catch (_: Throwable) { errors.incrementAndGet() } finally { latch.countDown() }
        }
        // Worker 2: Simultaneous camera updates
        pool.submit {
            try {
                for (i in 1..400) {
                    CarViewDiagnosticsStore.updateCarCamera(
                        selectedCarMapView = CarMapView.MATCH_PHONE,
                        matchPhoneActive = true,
                        phoneViewportSource = PhoneViewportSource.LIVE,
                        zoom = 15.0 + (i % 4),
                        tilt = 45.0,
                        bearing = (i % 360).toDouble(),
                        visibleForwardMeters = 240.0,
                        turnFocusStage = if (i % 3 == 0) "APPROACH" else "NONE",
                        laneOverlayVisible = i % 2 == 0,
                        laneEffectiveMinZoom = 15.0f
                    )
                }
            } catch (_: Throwable) { errors.incrementAndGet() } finally { latch.countDown() }
        }
        // Worker 3: Simultaneous GPS profile & pose diagnostics
        pool.submit {
            try {
                for (i in 1..400) {
                    CarSyncDiagnosticsStore.recordGpsProfile("active_nav", 1_000L, GpsForegroundHold.entries.toSet())
                    CarSyncDiagnosticsStore.recordPosePublished(i.toLong(), "nav_snapped", "r1")
                }
            } catch (_: Throwable) { errors.incrementAndGet() } finally { latch.countDown() }
        }
        // Worker 4: Continuous snapshot reads & history persistence loads
        pool.submit {
            try {
                for (i in 1..150) {
                    val hist = CarSessionDiagnosticsRecorder.sessions.value
                    CarSessionJsonCodec.serializeJsonArray(hist)
                }
            } catch (_: Throwable) { errors.incrementAndGet() } finally { latch.countDown() }
        }

        assertTrue("Concurrent AA reconnect stress must complete without deadlock", latch.await(15, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertTrue(CarSessionPersistenceWriter.awaitIdle(5_000L))
        assertEquals("Zero uncaught exceptions across 55 reconnect cycles", 0, errors.get())
        assertEquals("Owner tracker must record monotonic transitions", 110L, ownerTracker.ownerGeneration)
        assertTrue("Persisted diagnostics file must exist", targetFile.exists())
        val loaded = CarSessionDiagnosticsRecorder.loadFromFile(targetFile)
        assertTrue("Persisted history must contain valid recovered sessions", loaded.isNotEmpty())
    }

    @Test
    fun stressPhoneLockUnlockSurfaceRecreationAndLowMemoryTripRecovery() {
        val phoneLive = PhoneViewportSnapshot(
            392f, 872f, 392f, 740f, 2.75f, true, PhoneViewportSource.LIVE,
            timestampMs = 5_000L, isLiveSurfaceActive = true, surfaceOwnerId = 1L
        )
        val phoneCached = phoneLive.copy(source = PhoneViewportSource.CACHED, isLiveSurfaceActive = false)

        // Phone lock -> live surface inactive -> policy must fall back cleanly to CACHED
        val lockedResolved = CarMatchPhoneCameraPolicy.resolvePhoneState(
            liveViewport = phoneLive.copy(isLiveSurfaceActive = false),
            cachedViewport = phoneCached, livePolicy = null, currentRouteId = "r1", nowElapsedMs = 8_000L
        )
        assertEquals(PhoneViewportSource.CACHED, lockedResolved.viewport.source)

        // AA surface recreation -> CarPoseGate reset allows fresh pose sequence cleanly
        val gate = CarPoseGate()
        val pose1 = DisplayPose(50L, 45.5, -122.6, 0f, 20f, 9_000L, "r1", true, false, DisplayPoseResolver.SOURCE_NAV_SNAPPED)
        assertTrue(gate.evaluate(pose1) is CarPoseGate.Decision.Accepted)
        gate.reset()
        assertTrue(gate.evaluate(pose1) is CarPoseGate.Decision.Accepted)

        // Low-memory process death -> restart -> recover -> arrive -> clear
        val t0 = 1_760_000_000_000L
        val store = ActiveSessionRecoveryStore(context)
        store.clearActiveTrip()
        val coordinator = ActiveTripRecoveryCoordinator(store)
        val dest = PlaceSearchResult(
            id = "moda", name = "Moda Center", brand = "", category = "arena",
            address = "1 N Center Ct St", city = "Portland", stateCode = "or",
            postcode = "97227", lat = 45.5316, lon = -122.6668, distanceMeters = 12_000.0,
            relevanceScore = 1.0, source = "offline_places"
        )
        val route = OfflineRoute(
            id = "rec_r1", summaryLabel = "I-5", distanceMeters = 12_000.0, durationSeconds = 900.0,
            shape = listOf(LatLon(45.4500, -122.6700), LatLon(45.5316, -122.6668)),
            maneuvers = emptyList(), travelMode = TravelMode.DRIVE, routingPackCode = "or"
        )
        coordinator.onNavigationStarted(dest, route, nowMs = t0)
        coordinator.onNavigationProgress(nowMs = t0 + 120_000L)
        val freshCoordinator = ActiveTripRecoveryCoordinator(ActiveSessionRecoveryStore(context))
        val pending = freshCoordinator.evaluatePendingRecoveryOnStartup(
            currentLoc = LatLon(45.4900, -122.6680), installedRoutingPackCodes = setOf("or"),
            isCurrentlyNavigating = false, nowMs = t0 + 240_000L
        )
        assertNotNull("Trip must be recoverable after simulated process death", pending)
        assertEquals("Moda Center", pending!!.destinationName)
        freshCoordinator.onNavigationArrived()
        assertNull(freshCoordinator.evaluatePendingRecoveryOnStartup(LatLon(45.5316, -122.6668), setOf("or"), false, t0 + 300_000L))
    }

    @Test
    fun stressOfflineStartupValidAndCorruptedPacksInterruptedWritesAndOnlineOfflineTransitions() = runBlocking {
        // 1) Valid + corrupted packs validated independently
        val db = Room.inMemoryDatabaseBuilder(context, RahYabDatabase::class.java).allowMainThreadQueries().build()
        try {
            val packManager = StatePackManager(context, db.installedPackDao())
            val orPm = packManager.pmtilesFile("or").apply { parentFile?.mkdirs(); writeBytes("PMTiles".toByteArray() + ByteArray(256)) }
            assertTrue(orPm.exists())
            packManager.valhallaTarFile("or").apply {
                parentFile?.mkdirs()
                val b = ByteArray(1024); "2/000/000/001.gph".toByteArray().copyInto(b, 0); b[156] = '0'.code.toByte(); writeBytes(b)
            }
            val orDb = packManager.placesDbFile("or").apply { parentFile?.mkdirs(); delete() }
            SQLiteDatabase.openOrCreateDatabase(orDb, null).use { sqlite ->
                sqlite.execSQL("CREATE TABLE places (id INTEGER PRIMARY KEY, name TEXT, lat REAL, lon REAL)")
                sqlite.execSQL("CREATE VIRTUAL TABLE places_fts USING fts4(name)")
                sqlite.execSQL("INSERT INTO places(id, name, lat, lon) VALUES (1, 'Powell Books', 45.52, -122.68)")
                sqlite.execSQL("INSERT INTO places_fts(docid, name) VALUES (1, 'Powell Books')")
            }
            val orExtras = packManager.extrasDbFile("or").apply { parentFile?.mkdirs(); delete() }
            SQLiteDatabase.openOrCreateDatabase(orExtras, null).use { sqlite ->
                sqlite.execSQL("CREATE TABLE meta (k TEXT PRIMARY KEY, v TEXT)")
                sqlite.execSQL("INSERT INTO meta(k, v) VALUES ('schema', '1')")
            }
            // Corrupted WA pack + leftover .part file
            packManager.pmtilesFile("wa").apply { parentFile?.mkdirs(); writeBytes(ByteArray(12)) }
            packManager.placesDbFile("wa").apply { parentFile?.mkdirs(); writeText("NOT_SQLITE") }
            File(packManager.valhallaTarFile("wa").parentFile, "wa_valhalla.tar.part").writeBytes(ByteArray(64))

            val audit = PerStatePackHealthValidator.auditAllPacks(context, packManager, LatLon(45.52, -122.68)) { code ->
                if (code == "or") RoutingPackSelfTestResult(stateCode = "or", openedOk = true, routeSucceeded = true, distanceMeters = 12_000.0, durationSeconds = 600.0)
                else RoutingPackSelfTestResult(stateCode = code, openedOk = false, routeSucceeded = false, openError = "corrupt")
            }
            val orRes = audit.perState.first { it.stateCode == "or" }
            val waRes = audit.perState.first { it.stateCode == "wa" }
            assertEquals("Valid OR pack must PASS independently", PreDriveCheckStatus.PASS, orRes.status)
            assertEquals("Corrupted WA pack must FAIL", PreDriveCheckStatus.FAIL, waRes.status)
        } finally { db.close() }

        // 2) Interrupted/corrupt diagnostics files recover cleanly without throwing
        val badFile = File(tempFolder.newFolder("corrupt_diag"), "last_car_session.json")
        badFile.writeBytes(byteArrayOf(0x00, 0xFF.toByte(), 0x13, 0x37))
        assertTrue(CarSessionDiagnosticsRecorder.loadFromFile(badFile).isEmpty())
        File(badFile.parentFile, "last_car_session.json.tmp").writeText("{truncated")
        CarSessionDiagnosticsRecorder.startSessionCounters(1_760_000_000_000L)
        CarSessionDiagnosticsRecorder.enqueueSaveToFile(badFile, isFinal = true, nowMs = 1_760_000_005_000L)
        assertTrue(CarSessionPersistenceWriter.awaitIdle(5_000L))
        assertTrue(CarSessionDiagnosticsRecorder.loadFromFile(badFile).isNotEmpty())

        // 3) 30 online/offline transitions: 0 fetches allowed offline, retries throttled online
        var nowMs = 5_000_000L
        ValidatedInternetGate.clockMs = { nowMs }
        var offlineAllowedCount = 0; var onlineRetries = 0
        for (i in 1..30) {
            ValidatedInternetGate.testValidatedOverride = false
            if (ValidatedInternetGate.allowFetchOrDefer(context, ValidatedInternetGate.KEY_WEATHER)) offlineAllowedCount++
            nowMs += 60_000L
            ValidatedInternetGate.testValidatedOverride = true
            val due = ValidatedInternetGate.consumeDueRetriesOnValidated(nowMs = nowMs)
            if (ValidatedInternetGate.KEY_WEATHER in due) onlineRetries++
            nowMs += 60_000L
        }
        assertEquals("Zero online fetches permitted while offline", 0, offlineAllowedCount)
        assertTrue("Online retries must be throttled to <= 3 over 60 min (was $onlineRetries)", onlineRetries in 1..3)
    }

    @Test
    fun stressBilingualPersianAndEnglishVoiceGuidanceWithAudioInterruptions() {
        var now = 50_000L
        val directExec = Executor { it.run() }
        val spokenCount = AtomicInteger(0)
        var callCounter = 0
        val manager = VoiceGuidanceManager(context, clockMs = { now }, initExecutor = directExec)
        manager.setTestEngineDriver(object : TtsEngineDriver {
            override val isReady: Boolean = true
            override val isSpeaking: Boolean = false
            override fun speakSegment(
                text: String, isEnglish: Boolean, useFallbackEngine: Boolean,
                utteranceId: String, callbacks: TtsUtteranceCallbacks
            ): Boolean {
                callCounter++
                if (callCounter % 10 == 0 && !useFallbackEngine) return false
                spokenCount.incrementAndGet()
                callbacks.onStart(utteranceId)
                callbacks.onDone(utteranceId)
                return true
            }
            override fun stopAll() {}
        })

        for (i in 1..120) {
            now += 2_000L
            val lang = if (i % 2 == 0) AppLanguage.PERSIAN else AppLanguage.ENGLISH
            val maneuver = RouteManeuver(
                index = i, type = if (i % 3 == 0) ManeuverType.LEFT else ManeuverType.RIGHT,
                instructionEn = "Turn onto Street $i", streetNames = listOf("Street $i"),
                lengthMeters = 300.0, timeSeconds = 20.0, beginShapeIndex = i, endShapeIndex = i + 1,
                lat = 45.52 + i * 0.001, lon = -122.67
            )
            manager.speakManeuver(
                maneuver = maneuver, distanceMeters = 300.0, unit = DistanceUnit.METRIC,
                language = lang, announcementStage = NavigationSessionController.STAGE_CITY_1000FT,
                routeId = "voice_stress_route"
            )
            if (i % 15 == 0) manager.cancelStaleForManeuverOrReroute("voice_stress_route", i + 1)
        }
        assertTrue("Expected >= 100 bilingual utterances completed, got ${spokenCount.get()}", spokenCount.get() >= 100)
        manager.shutdown()
    }
}

package com.example

import android.content.Context
import android.hardware.SensorManager
import androidx.test.core.app.ApplicationProvider
import com.example.car.CarScreenDiagnosticsSnapshot
import com.example.car.CarScreenDiagnosticsStore
import com.example.car.CarViewDiagnosticsSnapshot
import com.example.car.CarViewDiagnosticsStore
import com.example.data.preferences.UserSettings
import com.example.diagnostics.CarSessionDiagnosticsRecorder
import com.example.diagnostics.PreDriveCheckItem
import com.example.diagnostics.PreDriveCheckStatus
import com.example.diagnostics.PreDriveSelfTestHistoryStore
import com.example.diagnostics.PreDriveSelfTestReport
import com.example.diagnostics.RouteDiagnosticsHistoryStore
import com.example.i18n.AppLanguage
import com.example.i18n.EnglishStrings
import com.example.i18n.PersianStrings
import com.example.navigation.CarSyncDiagnosticsSnapshot
import com.example.navigation.CarSyncDiagnosticsStore
import com.example.navigation.GpsFix
import com.example.navigation.LastRouteDiagnostics
import com.example.navigation.VoiceGuidanceManager
import com.example.ui.screens.DiagnosticsCarLastSessionHelper
import com.example.ui.screens.DiagnosticsFullReportBuilder
import com.example.voice.OfflineVoiceDiagnosticsSnapshot
import com.example.voice.VoiceSelfTestResult
import com.example.voice.VoiceSelfTestStatus
import com.example.voice.VoiceUtteranceDiag
import com.example.voice.VoiceUtteranceStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagFixCarAndReportTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        CarSessionDiagnosticsRecorder.clearForTest()
        RouteDiagnosticsHistoryStore.clearForTest()
        PreDriveSelfTestHistoryStore.clearForTest()
        CarScreenDiagnosticsStore.onSessionDisconnected()
        CarSyncDiagnosticsStore.clearForTest()
        CarViewDiagnosticsStore.reset()
        CarSessionDiagnosticsRecorder.storageFile(context.filesDir).delete()
        RouteDiagnosticsHistoryStore.storageFile(context.filesDir).delete()
    }

    @After
    fun tearDown() {
        CarSessionDiagnosticsRecorder.clearForTest()
        RouteDiagnosticsHistoryStore.clearForTest()
        PreDriveSelfTestHistoryStore.clearForTest()
        CarSessionDiagnosticsRecorder.storageFile(context.filesDir).delete()
        RouteDiagnosticsHistoryStore.storageFile(context.filesDir).delete()
    }

    @Test
    fun k1_disconnectSavesLastCarSession_rotatesTo5_andContainsZeroRawCoordinates() {
        val storageFile = CarSessionDiagnosticsRecorder.storageFile(context.filesDir)

        // Simulate 7 distinct Android Auto sessions to verify rotation keeps only last 5
        val baseMs = 1_760_000_000_000L
        for (i in 1..7) {
            CarScreenDiagnosticsStore.onSessionConnected(carApiLevel = 7)
            CarScreenDiagnosticsStore.onSurfaceAvailable(
                width = 1280 + i,
                height = 720,
                dpi = 240,
                pixelRatio = 1.5f
            )
            CarScreenDiagnosticsStore.onCameraUpdated(zoom = 16.5 + i * 0.1, tilt = 42.0)
            CarScreenDiagnosticsStore.onTopScreenChanged("CarNavigationScreen")
            // Inject a template error containing raw coordinates to verify sanitizer strips them
            CarScreenDiagnosticsStore.onTemplateBuilt(
                templateType = "NavigationTemplate-fallback",
                routingInfoHadStep = true
            )
            CarScreenDiagnosticsStore.onTemplateError("Failed near 44.052123, -123.086754")
            CarSyncDiagnosticsStore.setCarSessionConnected(true)
            CarSyncDiagnosticsStore.recordCarPoseApplied(seq = i.toLong(), lagMs = 18L + i, restartedAnimation = false)
            CarSyncDiagnosticsStore.recordPhoneDrawnPose(44.0521, -123.0868, nowElapsedMs = 10_000L + i * 100L)
            CarSyncDiagnosticsStore.recordCarDrawnPose(44.05212, -123.0868, nowElapsedMs = 10_010L + i * 100L)
            CarSyncDiagnosticsStore.recordGpsProfile("ACTIVE_DRIVE", 1_000L, emptySet())

            val startMs = baseMs + i * 600_000L
            val endMs = startMs + 312_000L // 5m 12s
            CarSessionDiagnosticsRecorder.onSessionStarted(context, nowMs = startMs)
            CarScreenDiagnosticsStore.onTemplateBuilt("NavigationTemplate-fallback", routingInfoHadStep = true)
            CarSessionDiagnosticsRecorder.onTurnFocusStageObserved("PRE_APPROACH")
            CarSessionDiagnosticsRecorder.persistCurrentSession(context, isFinal = true, nowMs = endMs)
            CarScreenDiagnosticsStore.onSessionDisconnected()
            CarSyncDiagnosticsStore.setCarSessionConnected(false)
        }

        assertTrue("Expected last_car_session.json to exist", storageFile.isFile)
        val rawJson = storageFile.readText(Charsets.UTF_8)

        // Privacy check: zero raw coordinate keys or coordinate numbers in saved JSON
        assertFalse("JSON must not contain raw latitude 44.0521", rawJson.contains("44.0521"))
        assertFalse("JSON must not contain raw longitude -123.0867", rawJson.contains("-123.0867"))
        assertFalse("JSON must not contain lat key", rawJson.contains("\"lat\""))
        assertFalse("JSON must not contain lon key", rawJson.contains("\"lon\""))
        assertFalse("JSON must not contain latitude key", rawJson.contains("\"latitude\""))
        assertFalse("JSON must not contain longitude key", rawJson.contains("\"longitude\""))

        // Clear memory to simulate app restart and reload from disk
        CarSessionDiagnosticsRecorder.clearForTest()
        CarSessionDiagnosticsRecorder.ensureLoaded(context)
        val loaded = CarSessionDiagnosticsRecorder.sessions.value
        assertEquals("Must rotate and keep only last 5 sessions", 5, loaded.size)
        val latest = loaded.first()
        assertEquals(1287, latest.surfaceWidthPx)
        assertEquals(720, latest.surfaceHeightPx)
        assertEquals(1, latest.turnFocusEntries)
        assertEquals(1, latest.templateFallbackCount)
        assertEquals(312_000L, latest.durationMs)

        // When disconnected, Diagnostics formatters display "Last car session (ended HH:mm, duration)"
        val disconnectedScreen = CarScreenDiagnosticsSnapshot(isConnected = false)
        val screenText = DiagnosticsCarLastSessionHelper.formatCarScreenWithFallback(
            disconnectedScreen, latest, EnglishStrings, AppLanguage.ENGLISH
        )
        assertTrue(screenText.contains("Last car session (ended "))
        assertTrue(screenText.contains("5m 12s"))
        assertTrue(screenText.contains("1287x720"))

        val viewText = DiagnosticsCarLastSessionHelper.formatCarViewWithFallback(
            CarViewDiagnosticsSnapshot(carConnected = false), latest, EnglishStrings, AppLanguage.ENGLISH
        )
        assertTrue(viewText.contains("Last car session (ended "))
        assertTrue(viewText.contains("1287x720"))

        val syncText = DiagnosticsCarLastSessionHelper.formatCarSyncWithFallback(
            CarSyncDiagnosticsSnapshot(carSessionConnected = false), latest, EnglishStrings, AppLanguage.ENGLISH
        )
        assertTrue(syncText.contains("Last car session (ended "))
        assertTrue(syncText.contains("ACTIVE_DRIVE"))

        // Persian header also renders cleanly without crashing
        val headerFa = CarSessionDiagnosticsRecorder.formatHeader(latest, PersianStrings, AppLanguage.PERSIAN)
        assertTrue(headerFa.contains("آخرین جلسه خودرو"))
    }

    @Test
    fun k2_copyAllReportContainsAll17OrderedSections_connectedAndDisconnected() {
        val nowMs = 1_760_100_000_000L
        val sessionFile = File(context.filesDir, "diagnostics/last_car_session.json")
        CarScreenDiagnosticsStore.onSessionConnected(7)
        CarScreenDiagnosticsStore.onSurfaceAvailable(1920, 1080, 240, 1.5f)
        CarSessionDiagnosticsRecorder.startSessionCounters(nowMs - 180_000L)
        val savedSession = CarSessionDiagnosticsRecorder.persistCurrentSessionToFile(sessionFile, isFinal = true, nowMs = nowMs)

        val preDrive = PreDriveSelfTestReport(
            timestampMs = nowMs - 12_000L,
            checks = listOf(
                PreDriveCheckItem("pack", "Map pack", "بسته نقشه", PreDriveCheckStatus.PASS, "OR ready", "آماده"),
                PreDriveCheckItem("voice", "Voice", "صدا", PreDriveCheckStatus.PASS, "Offline FA", "آفلاین")
            )
        )
        PreDriveSelfTestHistoryStore.record(preDrive)

        val routeDiag = LastRouteDiagnostics(
            maneuverCount = 12,
            maneuversWithLaneDataCount = 8,
            shapePointsWithSpeedLimitCount = 240,
            totalShapePoints = 260,
            routingTimeMs = 142L,
            traceAttributesEnriched = true,
            timestampMs = nowMs - 5_000L,
            routingPackCode = "or",
            routeSource = "offline:or",
            speedLimitSource = "valhalla_trace",
            laneSource = "OSM",
            exitInfoSource = "VALHALLA",
            traceMethod = "map_snap",
            traceFailureCount = 1
        )
        RouteDiagnosticsHistoryStore.record(context, routeDiag)

        val voiceDiag = OfflineVoiceDiagnosticsSnapshot(
            activeEngine = "VITS_PERSIAN",
            activeVoiceLabel = "Persian (Amir)",
            recentUtterances = listOf(
                VoiceUtteranceDiag(
                    timestampMs = nowMs - 2_000L,
                    textPreview = "Turn right",
                    engineUsed = "VITS_PERSIAN",
                    voiceId = "vits_fa_amir",
                    synthesisMs = 42L,
                    rtf = 0.2,
                    startLatencyMs = 45L,
                    playbackMs = 0L,
                    status = VoiceUtteranceStatus.FAILED,
                    reason = "audio_track_busy"
                )
            )
        )
        val voiceSelfTest = VoiceSelfTestResult(
            voiceId = "vits_fa_amir",
            libVersion = "sherpa-1.10",
            status = VoiceSelfTestStatus.PASS,
            reason = "ok",
            synthesisMs = 85L,
            testedAtMs = nowMs - 9_000L
        )

        val expectedHeadersInOrder = listOf(
            "[${EnglishStrings.diagSectionAppDevice}]",
            "[${EnglishStrings.diagSectionAutomotiveReadiness}]",
            "[${EnglishStrings.diagSectionCarScreen}]",
            "[${EnglishStrings.diagSectionCarView}]",
            "[${EnglishStrings.diagSectionCarSync}]",
            "[${EnglishStrings.diagSectionLastCarSessions}]",
            "[${EnglishStrings.diagSectionMapDisplay}]",
            "[${EnglishStrings.diagSectionPacks}]",
            "[${EnglishStrings.diagSectionRouting}]",
            "[${EnglishStrings.diagSectionGpsCompass}]",
            "[${EnglishStrings.diagSectionLastRoute}]",
            "[${EnglishStrings.diagSectionBuiltInVoiceStatus}]",
            "[${EnglishStrings.diagSectionTts}]",
            "[${EnglishStrings.diagSectionLaneReports}]",
            "[${EnglishStrings.diagSectionLaneVoiceLog}]",
            "[${EnglishStrings.diagSectionExitReports}]",
            "[${EnglishStrings.diagSectionErrorLog}]"
        )

        fun assertAll17InExactOrder(report: String) {
            var prevIndex = -1
            for (header in expectedHeadersInOrder) {
                val idx = report.indexOf(header)
                assertTrue("Missing section header $header", idx >= 0)
                assertTrue("Section $header out of order (idx=$idx <= prev=$prevIndex)", idx > prevIndex)
                prevIndex = idx
            }
            assertTrue("Must include pre-drive self-test summary", report.contains("Pre-Drive Self-Test"))
            assertTrue("Must include route trace method", report.contains("map_snap"))
            assertTrue("Must include built-in voice self-test result", report.contains("PASS"))
            assertTrue("Must include last synthesis error", report.contains("audio_track_busy"))
            assertTrue("Must include unknown street words count", report.contains("Unknown street words count: 3"))
        }

        // Case A: Car connected (live)
        val liveReport = DiagnosticsFullReportBuilder.build(
            DiagnosticsFullReportBuilder.Input(
                strings = EnglishStrings,
                language = AppLanguage.ENGLISH,
                settings = UserSettings(),
                gpsFix = GpsFix(
                    lat = 44.05,
                    lon = -123.08,
                    speedMps = 10f,
                    bearing = 90f,
                    accuracyMeters = 4f,
                    timestampMs = nowMs - 1_000L,
                    provider = "fused"
                ),
                nowMs = nowMs,
                hasFineLocationPermission = true,
                compassHeadingDegrees = 90f,
                compassSensorAccuracy = SensorManager.SENSOR_STATUS_ACCURACY_HIGH,
                lastRoute = routeDiag,
                persistedRoutes = RouteDiagnosticsHistoryStore.routes.value,
                ttsInfo = VoiceGuidanceManager.TtsDiagnosticsInfo(engineLabel = "Google TTS", isInitialized = true),
                voiceDiag = voiceDiag,
                voiceSelfTestResult = voiceSelfTest,
                unknownStreetWordsCount = 3,
                carScreenDiag = CarScreenDiagnosticsSnapshot(isConnected = true, surfaceWidth = 1920, surfaceHeight = 1080, dpi = 240),
                carViewDiag = CarViewDiagnosticsSnapshot(carConnected = true),
                carSyncDiag = CarSyncDiagnosticsSnapshot(carSessionConnected = true, currentOwner = "PHONE"),
                carSessions = listOf(savedSession),
                preDriveSelfTest = preDrive
            )
        )
        assertAll17InExactOrder(liveReport)

        // Case B: Car disconnected (falls back to persisted last car session)
        val disconnectedReport = DiagnosticsFullReportBuilder.build(
            DiagnosticsFullReportBuilder.Input(
                strings = EnglishStrings,
                language = AppLanguage.ENGLISH,
                settings = UserSettings(),
                nowMs = nowMs,
                lastRoute = null, // verify fallback to persistedRoutes
                persistedRoutes = RouteDiagnosticsHistoryStore.routes.value,
                voiceDiag = voiceDiag,
                voiceSelfTestResult = voiceSelfTest,
                unknownStreetWordsCount = 3,
                carScreenDiag = CarScreenDiagnosticsSnapshot(isConnected = false),
                carViewDiag = CarViewDiagnosticsSnapshot(carConnected = false),
                carSyncDiag = CarSyncDiagnosticsSnapshot(carSessionConnected = false),
                carSessions = listOf(savedSession),
                preDriveSelfTest = preDrive
            )
        )
        assertAll17InExactOrder(disconnectedReport)
        assertTrue("Disconnected report must show Last car session header", disconnectedReport.contains("Last car session (ended "))
    }

    @Test
    fun k2_routeDiagnosticsHistoryPersistsAcrossRestarts_rotatesTo5_noCoordinates() {
        val file = RouteDiagnosticsHistoryStore.storageFile(context.filesDir)
        val baseMs = 1_760_200_000_000L
        for (i in 1..7) {
            RouteDiagnosticsHistoryStore.record(
                context,
                LastRouteDiagnostics(
                    maneuverCount = 5 + i,
                    maneuversWithLaneDataCount = 3,
                    shapePointsWithSpeedLimitCount = 100 + i,
                    totalShapePoints = 150,
                    routingTimeMs = 90L + i,
                    traceAttributesEnriched = true,
                    timestampMs = baseMs + i * 10_000L,
                    routingPackCode = "or",
                    routeSource = "offline:or",
                    speedLimitSource = "valhalla_trace",
                    laneSource = "OSM",
                    exitInfoSource = "VALHALLA",
                    traceMethod = if (i % 2 == 0) "map_snap" else "edge_walk",
                    traceFailureCount = if (i % 2 == 0) 1 else 0
                )
            )
        }
        assertTrue(file.isFile)
        val raw = file.readText(Charsets.UTF_8)
        assertFalse(raw.contains("\"lat\""))
        assertFalse(raw.contains("\"lon\""))

        // Simulate app restart
        RouteDiagnosticsHistoryStore.clearForTest()
        val reloaded = RouteDiagnosticsHistoryStore.ensureLoaded(context)
        assertEquals(5, reloaded.size)
        val latest = reloaded.first()
        assertEquals("offline:or", latest.routeSource)
        assertEquals("valhalla_trace", latest.speedLimitSource)
        assertEquals("OSM", latest.laneSource)
        assertEquals("VALHALLA", latest.exitInfoSource)
        assertEquals("edge_walk", latest.traceMethod)
        assertNotNull(latest.toLastRouteDiagnostics())
    }
}

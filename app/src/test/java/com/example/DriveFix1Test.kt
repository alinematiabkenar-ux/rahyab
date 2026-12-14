package com.example

import android.content.Context
import android.graphics.Color
import androidx.test.core.app.ApplicationProvider
import com.example.car.CarLaneBitmapRenderer
import com.example.car.CarLanePanelBitmapRenderer
import com.example.car.CarMapDetailsVisibilityHelper
import com.example.car.CarMapView
import com.example.car.CarScreenDiagnosticsSnapshot
import com.example.car.CarViewDiagnosticsSnapshot
import com.example.car.CarViewDiagnosticsStore
import com.example.data.preferences.UserSettings
import com.example.diagnostics.AutomotiveDiagnosticsReport
import com.example.diagnostics.RouteDiagnosticsHistoryStore
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.i18n.stringsFor
import com.example.map.LaneVisibilityPolicy
import com.example.map.MapDetailsState
import com.example.map.MapDisplayMode
import com.example.map.OwnLanePositionPlanner
import com.example.navigation.ActiveNavigationState
import com.example.navigation.AssumedLane
import com.example.navigation.CarSyncDiagnosticsSnapshot
import com.example.navigation.CarSyncDiagnosticsStore
import com.example.navigation.GeoMath
import com.example.navigation.LaneConfidence
import com.example.navigation.LaneDirection
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LaneSectionProfile
import com.example.navigation.LaneSource
import com.example.navigation.LaneVoiceCueBuilder
import com.example.navigation.LaneVoiceCueScheduler
import com.example.navigation.LaneVoiceStepInput
import com.example.navigation.LaneWideningStatus
import com.example.navigation.LaneWideningVoiceHelper
import com.example.navigation.LastRouteDiagnostics
import com.example.navigation.LatLon
import com.example.navigation.LocationReadinessState
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import com.example.navigation.RoutingPackSelfTestResult
import com.example.navigation.TravelMode
import com.example.navigation.VoiceGuidanceManager
import com.example.ui.screens.DiagnosticsFullReportBuilder
import com.example.util.CrashLogManager
import com.example.voice.OfflineVoiceDiagnosticsSnapshot
import com.example.voice.TranslitDictionaryHolder
import com.example.voice.VoiceDiagnosticsStore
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
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.util.zip.GZIPOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DriveFix1Test {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        TranslitDictionaryHolder.resetForTest()
        VoiceDiagnosticsStore.clearForTest()
        CarSyncDiagnosticsStore.clearForTest()
        CarViewDiagnosticsStore.reset()
        RouteDiagnosticsHistoryStore.clearForTest()
    }

    @After
    fun tearDown() {
        TranslitDictionaryHolder.resetForTest()
        VoiceDiagnosticsStore.clearForTest()
        CarSyncDiagnosticsStore.clearForTest()
        CarViewDiagnosticsStore.reset()
        RouteDiagnosticsHistoryStore.clearForTest()
    }

    @Test
    fun d1_defaultOwnLaneStaysInThroughLaneAndConnectorUsesLaneChangeZone() {
        assertFalse(UserSettings().showVehicleInRecommendedLane)
        val lanes = listOf(
            lane(listOf(LaneDirection.LEFT), active = true),
            lane(listOf(LaneDirection.THROUGH), active = false),
            lane(listOf(LaneDirection.THROUGH, LaneDirection.RIGHT), active = false)
        )
        assertNull(OwnLanePositionPlanner.planOwnLane(lanes, isOneWay = false, LaneConfidence.LOW, LaneSource.DIRECT))
        assertNull(OwnLanePositionPlanner.planOwnLane(lanes, isOneWay = false, LaneConfidence.HIGH, LaneSource.NONE))

        val own = OwnLanePositionPlanner.planOwnLane(lanes, isOneWay = false, LaneConfidence.HIGH, LaneSource.DIRECT)
        assertNotNull(own)
        assertEquals(1, own!!.displayLaneIndex)
        assertTrue(own.lateralOffsetMeters > 0.0)

        val shape = (0..30).map { i -> LatLon(45.5000 + i * 0.00018, -122.6700) }
        val maneuver = maneuver(index = 1, type = ManeuverType.LEFT, beginIdx = 20, endIdx = 25, lanes = lanes)
        val route = OfflineRoute(id = "r_d1", summaryLabel = "Main St", distanceMeters = 600.0, durationSeconds = 60.0, shape = shape, maneuvers = listOf(maneuver))
        val center = shape.subList(0, 21)

        val defaultPlan = OwnLanePositionPlanner.resolveDisplayAndConnector(
            route, maneuver, 20, center, 20, shape.first(), lanes, isOneWay = false, isHighway = false,
            laneConfidence = LaneConfidence.HIGH, assumedLane = AssumedLane.MIDDLE, sideHint = null,
            showVehicleInRecommendedLane = false
        )
        val recPlan = OwnLanePositionPlanner.resolveDisplayAndConnector(
            route, maneuver, 20, center, 20, shape.first(), lanes, isOneWay = false, isHighway = false,
            laneConfidence = LaneConfidence.HIGH, assumedLane = AssumedLane.MIDDLE, sideHint = null,
            showVehicleInRecommendedLane = true
        )
        assertEquals(1, defaultPlan.displayLaneIndex)
        assertEquals(0, defaultPlan.targetLaneIndex)
        assertEquals(0, recPlan.displayLaneIndex)
        assertTrue(defaultPlan.connectorPoints.size >= 6)

        val distStartToPivot = GeoMath.haversineMeters(
            defaultPlan.connectorPoints.first().lat, defaultPlan.connectorPoints.first().lon,
            shape[20].lat, shape[20].lon
        )
        assertTrue("Connector start should be within city 100m zone, was $distStartToPivot", distStartToPivot in 20.0..115.0)
        assertEquals(400.0, OwnLanePositionPlanner.computeLaneChangeZoneBeforePivotMeters(route, maneuver, 20, isHighway = true, actualApproachMeters = 600.0), 0.1)

        val wideningRoute = route.copy(
            laneSectionProfilesByManeuverIndex = mapOf(
                1 to LaneSectionProfile(
                    maneuverIndex = 1, status = LaneWideningStatus.WIDENS,
                    targetLaneCount = 3, previousSectionCount = 2,
                    wideningDistanceBeforeManeuverMeters = 220.0
                )
            )
        )
        assertEquals(220.0, OwnLanePositionPlanner.computeLaneChangeZoneBeforePivotMeters(wideningRoute, maneuver, 20, isHighway = true, actualApproachMeters = 600.0), 0.1)
    }

    @Test
    fun d2_carLaneBitmapBigPanelThresholdAndOnMapArrowFloor() {
        val lanes = listOf(
            lane(listOf(LaneDirection.THROUGH), active = true),
            lane(listOf(LaneDirection.RIGHT), active = false)
        )
        val bmp = CarLaneBitmapRenderer.renderLanesBitmap(
            lanes = lanes, confidence = LaneConfidence.HIGH, wideningLabel = "Road widens in 300 ft"
        )
        assertNotNull(bmp)
        assertEquals(CarLaneBitmapRenderer.LANE_CELL_HEIGHT_PX, bmp!!.height)
        assertTrue(CarLaneBitmapRenderer.ARROW_HALF_SPAN_RATIO * 2f >= 0.85f)

        var minY = bmp.height
        var maxY = -1
        val cx = CarLaneBitmapRenderer.LANE_CELL_WIDTH_PX / 2
        for (y in 4 until (bmp.height - 4)) {
            val c = bmp.getPixel(cx, y)
            if (Color.red(c) > 235 && Color.green(c) > 235 && Color.blue(c) > 235) {
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        assertTrue(((maxY - minY + 1).toFloat() / bmp.height.toFloat()) >= 0.85f)

        val cityM = maneuver(index = 0, type = ManeuverType.RIGHT, beginIdx = 5, endIdx = 8, lanes = twoActionableLanes())
        val hwyM = cityM.copy(isHighwayRoad = true, isHighwayExitOrSplit = true)
        val shape = (0..10).map { LatLon(45.5 + it * 0.001, -122.67) }
        val cityRoute = OfflineRoute(id = "r_city", summaryLabel = "City", distanceMeters = 1000.0, durationSeconds = 60.0, shape = shape, maneuvers = listOf(cityM))
        val hwyRoute = OfflineRoute(id = "r_hwy", summaryLabel = "Hwy", distanceMeters = 3000.0, durationSeconds = 120.0, shape = shape, maneuvers = listOf(hwyM))
        val dec = LaneGuidanceDecision.evaluate(cityM)
        val baseNav = ActiveNavigationState(
            isNavigating = true, route = cityRoute, currentManeuverIndex = 0,
            travelMode = TravelMode.DRIVE, laneDecision = dec, laneConfidence = LaneConfidence.HIGH,
            turnFocusActive = false
        )
        assertTrue(CarLanePanelBitmapRenderer.shouldShowLanePanel(baseNav.copy(distanceToNextManeuverMeters = 350.0), junctionPreviewEnabled = true))
        assertFalse(CarLanePanelBitmapRenderer.shouldShowLanePanel(baseNav.copy(distanceToNextManeuverMeters = 450.0), junctionPreviewEnabled = true))
        assertFalse(CarLanePanelBitmapRenderer.shouldShowLanePanel(baseNav.copy(distanceToNextManeuverMeters = 200.0), junctionPreviewEnabled = false))
        assertTrue(CarLanePanelBitmapRenderer.shouldShowLanePanel(baseNav.copy(route = hwyRoute, distanceToNextManeuverMeters = 1800.0), junctionPreviewEnabled = true))
        assertFalse(CarLanePanelBitmapRenderer.shouldShowLanePanel(baseNav.copy(route = hwyRoute, distanceToNextManeuverMeters = 2200.0), junctionPreviewEnabled = true))

        val widthScale = LaneVisibilityPolicy.computeCarLaneWidthScale(CarMapView.MATCH_PHONE, 420f, 700f)
        for (zoom in 14..20) {
            val renderedPx = LaneVisibilityPolicy.computeCarArrowIconSizeForZoom(zoom, widthScale, pixelRatio = 1.0f) *
                LaneVisibilityPolicy.ARROW_BITMAP_SIZE_PX
            assertTrue("Zoom $zoom car arrow must be >= 28px (was $renderedPx)", renderedPx >= 28.0f)
        }
    }

    @Test
    fun d3_car3DBuildingsVisibilityFollowsTiltAndMapMode() {
        val details = MapDetailsState(buildings3d = true)
        assertTrue(CarMapDetailsVisibilityHelper.shouldShow3DBuildingsOnCar(MapDisplayMode.CITY, details, tiltDeg = 45.0))
        assertTrue(CarMapDetailsVisibilityHelper.shouldShow3DBuildingsOnCar(MapDisplayMode.TERRAIN, details, tiltDeg = 45.0))
        assertFalse(CarMapDetailsVisibilityHelper.shouldShow3DBuildingsOnCar(MapDisplayMode.CITY, details, tiltDeg = 0.0))
        assertFalse(CarMapDetailsVisibilityHelper.shouldShow3DBuildingsOnCar(MapDisplayMode.TERRAIN, details, tiltDeg = 0.0))
        assertFalse(CarMapDetailsVisibilityHelper.shouldShow3DBuildingsOnCar(MapDisplayMode.DRIVE_SIMPLE, details, tiltDeg = 45.0))
        assertFalse(CarMapDetailsVisibilityHelper.shouldShow3DBuildingsOnCar(MapDisplayMode.SATELLITE, details, tiltDeg = 45.0))
        assertFalse(CarMapDetailsVisibilityHelper.shouldShow3DBuildingsOnCar(MapDisplayMode.CITY, details, tiltDeg = 45.0, autoReduced3D = true))
    }

    @Test
    fun d4_translitDictionaryLoadsPlainTsvAndGzipAndRetriesAfterCooldown() {
        val sampleTsv = "burnside\tبرنساید\npowell\tپاول\n".toByteArray(Charsets.UTF_8)
        val gzOut = ByteArrayOutputStream()
        GZIPOutputStream(gzOut).use { it.write(sampleTsv) }
        val sampleGz = gzOut.toByteArray()

        TranslitDictionaryHolder.setTestHooks(assetOpener = { path ->
            if (path == "translit/en_fa_names.tsv") ByteArrayInputStream(sampleTsv) else throw FileNotFoundException(path)
        })
        val plainDict = TranslitDictionaryHolder.getOrLoad(context)
        assertNotNull(plainDict)
        assertEquals("برنساید", plainDict!!.lookup("burnside"))
        assertEquals("loaded (2 entries)", VoiceDiagnosticsStore.formatDictionaryStatus())

        TranslitDictionaryHolder.resetForTest()
        VoiceDiagnosticsStore.clearForTest()
        TranslitDictionaryHolder.setTestHooks(assetOpener = { path ->
            if (path == "translit/en_fa_names.tsv.gz") ByteArrayInputStream(sampleGz) else throw FileNotFoundException(path)
        })
        assertEquals("پاول", TranslitDictionaryHolder.getOrLoad(context)?.lookup("powell"))

        TranslitDictionaryHolder.resetForTest()
        VoiceDiagnosticsStore.clearForTest()
        CrashLogManager.clearErrorLog(context)
        var now = 100_000L
        var available = false
        var openAttempts = 0
        TranslitDictionaryHolder.setTestHooks(
            nowMs = { now },
            assetOpener = { path ->
                openAttempts++
                if (available && path == "translit/en_fa_names.tsv") ByteArrayInputStream(sampleTsv) else throw FileNotFoundException(path)
            }
        )
        assertNull(TranslitDictionaryHolder.getOrLoad(context))
        val firstAttempts = openAttempts
        assertTrue(VoiceDiagnosticsStore.snapshot.value.dictionaryError?.contains(TranslitDictionaryHolder.DIAG_DICT_MISSING_PREFIX) == true)
        assertTrue(CrashLogManager.readLastErrorLines(context, 10).any { it.contains(TranslitDictionaryHolder.DIAG_DICT_MISSING_PREFIX) })

        now += 30_000L
        available = true
        assertNull(TranslitDictionaryHolder.getOrLoad(context))
        assertEquals(firstAttempts, openAttempts)

        now += 31_000L
        assertEquals("برنساید", TranslitDictionaryHolder.getOrLoad(context)?.lookup("burnside"))
    }

    @Test
    fun d5_laneVoiceRulesRateLimitCloseManeuverAndWideningUnits() {
        val singleM = maneuver(0, ManeuverType.RIGHT, 5, 8, listOf(lane(listOf(LaneDirection.RIGHT), active = true)))
        val singleDec = LaneGuidanceDecision.evaluate(singleM)
        assertFalse(LaneVoiceCueBuilder.isUsefulLaneDecision(singleDec))
        assertNull(LaneVoiceCueBuilder.buildStandaloneCue(singleDec, ManeuverType.RIGHT, AppLanguage.ENGLISH))

        val actionM = maneuver(1, ManeuverType.RIGHT, 5, 8, twoActionableLanes())
        val highDec = LaneGuidanceDecision.evaluate(actionM)
        val lowDec = highDec.copy(confidence = LaneConfidence.LOW)
        val medDec = highDec.copy(confidence = LaneConfidence.MEDIUM)
        assertNull(LaneVoiceCueBuilder.buildStandaloneCue(lowDec, ManeuverType.RIGHT, AppLanguage.ENGLISH))
        assertNull(LaneVoiceCueBuilder.buildStandaloneCue(null, ManeuverType.RIGHT, AppLanguage.ENGLISH))

        val scheduler = LaneVoiceCueScheduler()
        assertNull(scheduler.evaluateStep(stepInput(actionM.copy(index = 2), medDec, AssumedLane.LEFTMOST, 10_000L, prevDist = 100.0)))
        assertNull(scheduler.evaluateStep(stepInput(actionM.copy(index = 3), highDec, AssumedLane.RIGHTMOST, 10_000L, prevDist = 100.0)))
        assertNotNull(scheduler.evaluateStep(stepInput(actionM.copy(index = 3), highDec, AssumedLane.LEFTMOST, 10_000L, prevDist = 100.0)))

        // 8 s rate limit (distinct maneuver phrase: left lane vs previous right lane)
        val nextM = maneuver(
            4, ManeuverType.LEFT, 5, 8,
            listOf(lane(listOf(LaneDirection.LEFT), active = true), lane(listOf(LaneDirection.THROUGH), active = false))
        )
        val nextDec = LaneGuidanceDecision.evaluate(nextM)
        assertNull(scheduler.evaluateStep(stepInput(nextM, nextDec, AssumedLane.RIGHTMOST, 14_000L)))
        assertNotNull(scheduler.evaluateStep(stepInput(nextM, nextDec, AssumedLane.RIGHTMOST, 19_000L)))

        val profile = LaneSectionProfile(3, LaneWideningStatus.WIDENS, targetLaneCount = 3, previousSectionCount = 2, wideningDistanceBeforeManeuverMeters = 100.0)
        val imp = LaneWideningVoiceHelper.buildWideningCue(profile, highDec, ManeuverType.RIGHT, 100.0, false, false, DistanceUnit.IMPERIAL, AppLanguage.ENGLISH)
        val met = LaneWideningVoiceHelper.buildWideningCue(profile, highDec, ManeuverType.RIGHT, 100.0, false, false, DistanceUnit.METRIC, AppLanguage.ENGLISH)
        assertTrue("Imperial widening cue must use feet: $imp", imp?.contains("feet") == true)
        assertTrue("Metric widening cue must use meters: $met", met?.contains("meters") == true)
    }

    @Test
    fun d6_selfTestNotRunSyncSuppressionPhoneClipVisibilityAndTraceStatus() {
        val routeDiag = LastRouteDiagnostics(
            maneuverCount = 12, maneuversWithLaneDataCount = 4, shapePointsWithSpeedLimitCount = 0,
            totalShapePoints = 420, routingTimeMs = 150L, traceAttributesEnriched = false,
            traceMethod = "edge_walk", traceStatus = "VALID_NO_APPLICABLE_ATTRIBUTES",
            timestampMs = 1_700_000_000_000L
        )
        val report = AutomotiveDiagnosticsReport.format(
            AutomotiveDiagnosticsReport.Input(
                settings = UserSettings(), installedPacks = emptyList(),
                routingSelfTests = linkedMapOf(
                    "or" to RoutingPackSelfTestResult("or", true, true, routeSucceeded = null),
                    "wa" to RoutingPackSelfTestResult("wa", true, true, routeSucceeded = true),
                    "ca" to RoutingPackSelfTestResult("ca", true, true, routeSucceeded = false)
                ),
                lastRoute = routeDiag, gpsFix = null, locationReadiness = LocationReadinessState.WAITING_FOR_GPS,
                hasFineLocationPermission = true, navState = ActiveNavigationState(),
                ttsInfo = VoiceGuidanceManager.TtsDiagnosticsInfo(), voiceDiag = OfflineVoiceDiagnosticsSnapshot(),
                carScreenDiag = CarScreenDiagnosticsSnapshot(), carViewDiag = CarViewDiagnosticsSnapshot(),
                carSyncDiag = CarSyncDiagnosticsSnapshot(), recentErrorLines = emptyList()
            )
        )
        assertTrue(report.contains("OR=NOT_RUN"))
        assertTrue(report.contains("WA=PASS"))
        assertTrue(report.contains("CA=FAIL"))
        assertTrue(report.contains("VALID_NO_APPLICABLE_ATTRIBUTES"))

        CarSyncDiagnosticsStore.setCarSessionConnected(true)
        CarSyncDiagnosticsStore.notifyTransition("simulation_start", nowElapsedMs = 10_000L)
        CarSyncDiagnosticsStore.recordCarPoseApplied(1L, 2500L, false, nowElapsedMs = 12_000L)
        CarSyncDiagnosticsStore.recordPhoneDrawnPose(45.50, -122.67, nowElapsedMs = 12_000L)
        CarSyncDiagnosticsStore.recordCarDrawnPose(45.55, -122.67, nowElapsedMs = 12_000L)
        assertEquals(0L, CarSyncDiagnosticsStore.snapshot.value.maxCarApplyLagMs)
        assertEquals(0.0, CarSyncDiagnosticsStore.snapshot.value.maxDivergenceMeters, 0.001)

        CarSyncDiagnosticsStore.recordCarPoseApplied(2L, 35L, false, nowElapsedMs = 16_000L)
        CarSyncDiagnosticsStore.recordPhoneDrawnPose(45.5000, -122.6700, nowElapsedMs = 16_000L)
        CarSyncDiagnosticsStore.recordCarDrawnPose(45.5001, -122.6700, nowElapsedMs = 16_000L)
        assertEquals(35L, CarSyncDiagnosticsStore.snapshot.value.maxCarApplyLagMs)
        assertTrue(CarSyncDiagnosticsStore.snapshot.value.maxDivergenceMeters > 5.0)

        CarViewDiagnosticsStore.setPhoneMapVisible(false)
        recordPhoneClip()
        assertEquals(0L, CarViewDiagnosticsStore.snapshot().phone.visibility.actualMarkerClippingEvents)
        CarViewDiagnosticsStore.setPhoneMapVisible(true)
        recordPhoneClip()
        assertEquals(1L, CarViewDiagnosticsStore.snapshot().phone.visibility.actualMarkerClippingEvents)

        val tmpFile = File(context.cacheDir, "drivefix1_route_diag.json").apply { delete() }
        RouteDiagnosticsHistoryStore.recordToFile(tmpFile, routeDiag)
        RouteDiagnosticsHistoryStore.clearForTest()
        val reloaded = RouteDiagnosticsHistoryStore.loadFromFile(tmpFile)
        assertEquals("VALID_NO_APPLICABLE_ATTRIBUTES", reloaded.first().traceStatus)
        val full = DiagnosticsFullReportBuilder.build(
            DiagnosticsFullReportBuilder.Input(
                strings = stringsFor(AppLanguage.ENGLISH), language = AppLanguage.ENGLISH,
                lastRoute = reloaded.first().toLastRouteDiagnostics(), persistedRoutes = reloaded
            )
        )
        assertTrue(full.contains("VALID_NO_APPLICABLE_ATTRIBUTES"))
        tmpFile.delete()
    }

    private fun lane(dirs: List<LaneDirection>, active: Boolean) = LaneInfo(
        directions = dirs, activeDirections = if (active) dirs else emptyList(),
        isRecommended = active, isActive = active, isValid = active,
        level = if (active) LaneHighlightTier.ACTIVE else LaneHighlightTier.INACTIVE
    )

    private fun twoActionableLanes() = listOf(
        lane(listOf(LaneDirection.THROUGH), active = false),
        lane(listOf(LaneDirection.RIGHT), active = true)
    )

    private fun maneuver(index: Int, type: ManeuverType, beginIdx: Int, endIdx: Int, lanes: List<LaneInfo>) = RouteManeuver(
        index = index, type = type, instructionEn = "Turn", streetNames = listOf("Main St"),
        lengthMeters = 300.0, timeSeconds = 25.0, beginShapeIndex = beginIdx, endShapeIndex = endIdx,
        lat = 45.5, lon = -122.67, lanes = lanes, laneSource = LaneSource.DIRECT
    )

    private fun stepInput(
        m: RouteManeuver, dec: LaneGuidanceDecision, assumed: AssumedLane, nowMs: Long, prevDist: Double? = null
    ) = LaneVoiceStepInput(
        routeId = "r1", maneuver = m, distanceToManeuverMeters = 120.0, speedMps = 12f, isHighway = false,
        decision = dec, assumedLane = assumed, language = AppLanguage.ENGLISH, spokenLaneEnabled = true,
        nowMs = nowMs, distanceFromPreviousManeuverMeters = prevDist
    )

    private fun recordPhoneClip() {
        CarViewDiagnosticsStore.recordActualMarkerScreenState(
            isCar = false, screenX = -20f, screenY = -20f, usablePctX = 0f, usablePctY = 0f,
            topClearanceDp = -10f, bottomClearanceDp = 100f, leftClearanceDp = -10f, rightClearanceDp = 100f,
            actualMarkerTopDp = -5f, actualMarkerBottomDp = 100f, actualMarkerLeftDp = -5f, actualMarkerRightDp = 100f,
            safetyMarginViolated = true, actualMarkerClipped = true
        )
    }
}

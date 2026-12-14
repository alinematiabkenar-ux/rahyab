package com.example

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.car.app.validation.HostValidator
import androidx.test.core.app.ApplicationProvider
import com.example.car.CarMatchPhoneCameraPolicy
import com.example.car.CarPoseGate
import com.example.car.PhoneCameraPolicySnapshot
import com.example.car.PhoneViewportSnapshot
import com.example.car.PhoneViewportSource
import com.example.car.RahYabCarAppService
import com.example.data.online.ValidatedInternetGate
import com.example.data.search.RoadHazardPoint
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.map.MapDisplayMode
import com.example.map.MapStyleBuilder
import com.example.navigation.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutomotiveOfflineCameraAndGuidanceTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ValidatedInternetGate.clearForTest()
    }

    // ---- A7: Offline Android Auto startup, style URLs, and host validator ----

    @Test
    fun offlineMapStylesEmitZeroRemoteUrlsAcrossProfilesLanguagesAndThemes() {
        val fakePmtiles = listOf("OR" to File("/tmp/rahyab_or.pmtiles"))
        for (profile in listOf(MapStyleBuilder.StyleProfile.CAR, MapStyleBuilder.StyleProfile.PHONE)) {
            for (night in listOf(false, true)) {
                for (lang in listOf(AppLanguage.ENGLISH, AppLanguage.PERSIAN)) {
                    val json = MapStyleBuilder.buildOfflineStyleJson(
                        installedPmtiles = fakePmtiles,
                        isNightMode = night,
                        useDevOnlineBasemap = false,
                        language = lang,
                        styleProfile = profile,
                        displayMode = MapDisplayMode.CITY
                    )
                    assertFalse("Offline style must not contain http://", json.contains("http://"))
                    assertFalse("Offline style must not contain https://", json.contains("https://"))
                    assertEquals(
                        "Offline style must reference local asset glyphs",
                        MapStyleBuilder.OFFLINE_GLYPHS_URL,
                        org.json.JSONObject(json).getString("glyphs")
                    )
                }
            }
        }
    }

    @Test
    fun offlineStyleWithNoPacksAndOfflineGateEmitsZeroRemoteUrls() {
        ValidatedInternetGate.testValidatedOverride = false
        val allowOnline = true && ValidatedInternetGate.hasValidatedInternet(context)
        assertFalse(allowOnline)
        val json = MapStyleBuilder.buildOfflineStyleJson(
            installedPmtiles = emptyList(),
            isNightMode = false,
            useDevOnlineBasemap = allowOnline,
            language = AppLanguage.PERSIAN,
            styleProfile = MapStyleBuilder.StyleProfile.CAR
        )
        assertFalse(json.contains("http://"))
        assertFalse(json.contains("https://"))
        assertEquals(MapStyleBuilder.OFFLINE_GLYPHS_URL, org.json.JSONObject(json).getString("glyphs"))
    }

    @Test
    fun carAppServiceHostValidatorAllowsAllInDebugAndRestrictsInRelease() {
        val service = Robolectric.buildService(RahYabCarAppService::class.java).create().get()
        val debugValidator = service.createHostValidatorForFlags(ApplicationInfo.FLAG_DEBUGGABLE)
        val releaseValidator = service.createHostValidatorForFlags(0)
        assertSame(HostValidator.ALLOW_ALL_HOSTS_VALIDATOR, debugValidator)
        assertNotSame(HostValidator.ALLOW_ALL_HOSTS_VALIDATOR, releaseValidator)
    }

    // ---- A8: Portrait phone -> 5 landscape AA displays + marker visibility + pose gate ----

    @Test
    fun matchPhoneCameraMaintainsMarkerVisibilityAndParityAcrossAllSixDisplays() {
        val route = buildHighwayExitRoute(lengthMeters = 4_000.0)
        val phoneViewport = PhoneViewportSnapshot(
            widthDp = 1080f / 2.75f,
            heightDp = 2400f / 2.75f,
            usableWidthDp = 1080f / 2.75f,
            usableHeightDp = (2400f - 360f) / 2.75f,
            pixelRatio = 2.75f,
            isPortrait = true,
            source = PhoneViewportSource.LIVE,
            timestampMs = 10_000L,
            isLiveSurfaceActive = true,
            surfaceOwnerId = 1L
        )
        val phoneMetrics = phoneViewport.toViewportMetrics()
        val carDisplays = listOf(
            "800x480" to MapViewportMetrics(800, 480, insetLeftPx = 0, insetTopPx = 48, insetRightPx = 0, insetBottomPx = 24, density = 1.0f),
            "1024x600" to MapViewportMetrics(1024, 600, insetLeftPx = 0, insetTopPx = 60, insetRightPx = 0, insetBottomPx = 30, density = 1.25f),
            "1280x720_card448" to MapViewportMetrics(1280, 720, insetLeftPx = 448, insetTopPx = 56, insetRightPx = 16, insetBottomPx = 24, density = 1.5f),
            "1920x720_wide" to MapViewportMetrics(1920, 720, insetLeftPx = 448, insetTopPx = 48, insetRightPx = 16, insetBottomPx = 24, density = 1.5f),
            "1920x1080_fhd" to MapViewportMetrics(1920, 1080, insetLeftPx = 520, insetTopPx = 72, insetRightPx = 24, insetBottomPx = 36, density = 2.0f)
        )
        data class Phase(val name: String, val shapeIdx: Int, val zoom: Double, val tilt: Double, val focusActive: Boolean, val stage: TurnFocusStage, val distM: Double)
        val phases = listOf(
            Phase("straight_highway", 10, 16.0, 55.0, false, TurnFocusStage.NONE, 2400.0),
            Phase("turn_focus_approach", 28, 17.0, 52.0, true, TurnFocusStage.APPROACH, 600.0),
            Phase("turn_focus_tighten", 35, 18.0, 45.0, true, TurnFocusStage.LANE_LEVEL, 140.0),
            Phase("post_turn_recovery", 39, 16.5, 55.0, false, TurnFocusStage.NONE, 800.0)
        )

        assertEquals(12f, MarkerScreenBounds.SAFETY_MARGIN_DP, 0.001f)
        for ((displayName, carVp) in carDisplays) {
            val guardState = VisibilityGuardState()
            for ((step, phase) in phases.withIndex()) {
                val veh = route.shape[phase.shapeIdx]
                val lookAhead = route.shape[(phase.shapeIdx + 2).coerceAtMost(route.shape.lastIndex)]
                val nowMs = 10_000L + step * 1_000L
                val nav = ActiveNavigationState(
                    isNavigating = true,
                    route = route,
                    snappedLocation = veh,
                    snappedShapeIndex = phase.shapeIdx,
                    currentManeuverIndex = 1,
                    distanceToNextManeuverMeters = phase.distM,
                    currentSpeedMps = 26f,
                    turnFocusActive = phase.focusActive,
                    turnFocusCameraActive = phase.focusActive,
                    turnFocusStage = phase.stage,
                    turnFocusTargetZoom = phase.zoom,
                    turnFocusIsHighway = true
                )
                val phoneAnchor = if (phase.focusActive) 0.70 else 0.64
                val phonePad = NavigationViewportFraming.computeSafeCameraPadding(
                    phoneMetrics, anchorLowerThird = !phase.focusActive, anchorLowerQuarter = phase.focusActive,
                    anchorFractionOverride = phoneAnchor
                )
                val livePolicy = PhoneCameraPolicySnapshot(
                    zoom = phase.zoom, tilt = phase.tilt, bearing = 0.0,
                    isHeadingUp = true, is3DView = true, isNavigating = true,
                    turnFocusActive = phase.focusActive, turnFocusStage = phase.stage,
                    anchorFraction = phoneAnchor, timestampMs = nowMs,
                    cameraLat = veh.lat, cameraLon = veh.lon,
                    padLeft = phonePad[0], padTop = phonePad[1], padRight = phonePad[2], padBottom = phonePad[3],
                    viewport = phoneMetrics, vehicleLat = veh.lat, vehicleLon = veh.lon,
                    snappedShapeIndex = phase.shapeIdx, routeId = route.id, maneuverIndex = 1,
                    isFollowing = true, isManualExploration = false, isLiveSurfaceActive = true,
                    surfaceOwnerId = 1L, cameraGeneration = 10L + step
                )
                val bounds = MarkerScreenBounds.forStyle("arrow", carVp.density, relativeRotationDeg = 15f, zoom = phase.zoom)
                val res = CarMatchPhoneCameraPolicy.computeMatchPhoneCamera(
                    vehicleLoc = veh, desiredCarTarget = lookAhead, speedMps = 26f, bearingDeg = 0.0,
                    is3DView = true, isHeadingUp = true, isNavigating = true, nav = nav,
                    carViewport = carVp, carMarkerBounds = bounds,
                    livePhoneViewport = phoneViewport.copy(timestampMs = nowMs),
                    cachedPhoneViewport = phoneViewport, livePhonePolicy = livePolicy,
                    basePhoneZoom = phase.zoom, isFollowing = true, guardState = guardState,
                    trajectorySamples = listOf(veh), nowMs = nowMs, recordDiagnostics = false
                )
                assertFalse("$displayName/${phase.name}: vehicle marker clipped!", res.guardedCamera.clearance.isActualMarkerClipped)
                if (!res.guardedCamera.clearance.physicallyConstrained) {
                    assertTrue(
                        "$displayName/${phase.name}: 12dp margin violated (minPx=${res.guardedCamera.clearance.minClearancePx})",
                        res.guardedCamera.clearance.isInsideSafeRect
                    )
                }
                assertTrue(
                    "$displayName/${phase.name}: forward diff ${res.forwardDistanceDiffPct}% without relaxation reason",
                    res.forwardDistanceDiffPct <= CarMatchPhoneCameraPolicy.PARITY_TARGET_PCT + 0.5 ||
                        !res.parityRelaxationReason.isNullOrBlank()
                )
            }
        }
    }

    @Test
    fun carPoseGateRejectsDuplicateSeqAndBackwardsElapsedTime() {
        val gate = CarPoseGate()
        val p1 = DisplayPose(
            seq = 10L, lat = 45.5, lon = -122.6, bearingDeg = 0f, speedMps = 20f,
            poseElapsedMs = 5_000L, routeId = "r1", isNavigating = true, isSimulated = false,
            source = DisplayPoseResolver.SOURCE_NAV_SNAPPED
        )
        assertTrue(gate.evaluate(p1) is CarPoseGate.Decision.Accepted)
        assertTrue(gate.evaluate(p1.copy(poseElapsedMs = 5_500L)) is CarPoseGate.Decision.DuplicateSeq)
        assertTrue(gate.evaluate(p1.copy(seq = 11L, poseElapsedMs = 4_900L)) is CarPoseGate.Decision.StaleElapsedMs)
        assertTrue(gate.evaluate(p1.copy(seq = 12L, poseElapsedMs = 6_000L)) is CarPoseGate.Decision.Accepted)
    }

    // ---- A9: Highway & city timing, close turns <= 100m, blue-lane ordering, voice resilience ----

    @Test
    fun highwayExitCuesFireAt2Mi1Mi500mAndFinalInChronologicalOrder() {
        val route = buildHighwayExitRoute(lengthMeters = 4_000.0)
        val exitManeuver = route.maneuvers[1]
        val approach = route.maneuvers[0]
        val spoken = mutableSetOf<String>()
        val fired = mutableListOf<String>()
        var prevDist: Double? = null
        val distances = listOf(3500.0, 3200.0, 3150.0, 2200.0, 1600.0, 1550.0, 900.0, 500.0, 480.0, 140.0)
        var t = 1_000L
        for (d in distances) {
            val res = NavigationVoiceTriggerPolicy.evaluateVoiceTrigger(
                hasArrived = false, isWalkingMode = false, speedMps = 29f, isHighway = true,
                upcomingManeuver = exitManeuver, approachManeuver = approach,
                distToNextManeuver = d, unit = DistanceUnit.IMPERIAL,
                spokenForManeuver = spoken, eventTimeMs = t,
                lastSpokenManeuverIndex = -1, lastSpokenManeuverTimeMs = 0L,
                route = route, upcomingManeuverIdx = 1, vehicleProgressMeters = 4_000.0 - d,
                previousDistMeters = prevDist
            )
            res.maneuverToSpeak?.second?.let { fired.add(it) }
            prevDist = d; t += 4_000L
        }
        assertEquals(
            listOf(
                NavigationSessionController.STAGE_HW_2MI,
                NavigationSessionController.STAGE_HW_1MI,
                NavigationSessionController.STAGE_HW_500M,
                NavigationSessionController.STAGE_HW_NOW
            ),
            fired
        )
    }

    @Test
    fun cityCuesFireAt1000mPreStopLineAndFinalTurn() {
        val route = buildCityRouteWithSignal()
        val turn = route.maneuvers[1]
        val approach = route.maneuvers[0]
        val targetPt = route.shape[turn.beginShapeIndex]
        val targetSignal = RoadHazardPoint(
            id = 1L, type = "traffic_signals",
            lat = targetPt.lat, lon = targetPt.lon, label = "Main & 5th"
        )
        val spoken = mutableSetOf<String>()
        val fired = mutableListOf<String>()
        var prevDist: Double? = null
        val totalToTurn = route.geoIndex.distanceBetweenVertices(0, turn.beginShapeIndex)
        for ((i, d) in listOf(1200.0, 980.0, 600.0, 240.0, 60.0).withIndex()) {
            val res = NavigationVoiceTriggerPolicy.evaluateVoiceTrigger(
                hasArrived = false, isWalkingMode = false, speedMps = 13.4f, isHighway = false,
                upcomingManeuver = turn, approachManeuver = approach,
                distToNextManeuver = d, unit = DistanceUnit.METRIC,
                spokenForManeuver = spoken, eventTimeMs = 1_000L + i * 5_000L,
                lastSpokenManeuverIndex = -1, lastSpokenManeuverTimeMs = 0L,
                route = route, upcomingManeuverIdx = 1,
                vehicleProgressMeters = (totalToTurn - d).coerceAtLeast(0.0),
                previousDistMeters = prevDist, trafficSignals = listOf(targetSignal)
            )
            res.maneuverToSpeak?.second?.let { fired.add(it) }
            prevDist = d
        }
        assertTrue("Expected 1km stage in $fired", NavigationSessionController.STAGE_CITY_1KM in fired)
        assertTrue("Expected pre-stop-line stage in $fired", NavigationSessionController.STAGE_CITY_PRE_STOP_LINE in fired)
        assertTrue("Expected final turn stage in $fired", NavigationSessionController.STAGE_CITY_NOW in fired)
    }

    @Test
    fun closeConsecutiveTurnsUseExactShortBilingualPhrasesAndSuppressFollowUp() {
        val route = buildCloseConsecutiveTurnsRoute(gapMeters = 75.0)
        assertTrue(CloseTurnVoicePolicy.shouldUseShortTurnCue(route, 2))
        assertNull(CloseTurnVoicePolicy.filterSpokenFollowUpManeuver(route, route.maneuvers[1], 1, route.maneuvers[2]))
        assertEquals("به راست بپیچید", CloseTurnVoicePolicy.formatShortTurnPhrase(ManeuverType.RIGHT, AppLanguage.PERSIAN))
        assertEquals("به چپ بپیچید", CloseTurnVoicePolicy.formatShortTurnPhrase(ManeuverType.LEFT, AppLanguage.PERSIAN))
        assertEquals("Turn right", CloseTurnVoicePolicy.formatShortTurnPhrase(ManeuverType.RIGHT, AppLanguage.ENGLISH))
        assertEquals("Turn left", CloseTurnVoicePolicy.formatShortTurnPhrase(ManeuverType.LEFT, AppLanguage.ENGLISH))
        val spokenFa = VoicePhraseBuilder.formatSpokenInstruction(
            maneuver = route.maneuvers[2], distanceMeters = 45.0, unit = DistanceUnit.METRIC,
            language = AppLanguage.PERSIAN, announcementStage = NavigationSessionController.STAGE_CITY_NOW,
            useShortCloseTurn = true
        )
        assertEquals("به راست بپیچید", spokenFa)
    }

    @Test
    fun laneGuidancePreservesLeftToRightOrderSeparatesPreferredVsValidAndExcludesHov() {
        val maneuver = RouteManeuver(
            index = 1, type = ManeuverType.EXIT_RIGHT, instructionEn = "Exit right",
            streetNames = listOf("I-5 Exit"), lengthMeters = 600.0, timeSeconds = 25.0,
            beginShapeIndex = 10, endShapeIndex = 20, lat = 45.53, lon = -122.67,
            isHighwayExitOrSplit = true,
            lanes = listOf(
                LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), isRecommended = false, isActive = false, isValid = false, level = LaneHighlightTier.INACTIVE, isRestrictedForCars = true),
                LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), isRecommended = false, isActive = false, isValid = false, level = LaneHighlightTier.INACTIVE),
                LaneInfo(listOf(LaneDirection.THROUGH, LaneDirection.SLIGHT_RIGHT), listOf(LaneDirection.SLIGHT_RIGHT), isRecommended = false, isActive = false, isValid = true, level = LaneHighlightTier.VALID),
                LaneInfo(listOf(LaneDirection.SLIGHT_RIGHT), listOf(LaneDirection.SLIGHT_RIGHT), isRecommended = true, isActive = true, isValid = true, level = LaneHighlightTier.ACTIVE)
            )
        )
        val decision = LaneGuidanceDecision.evaluate(maneuver)
        assertEquals(listOf(0, 1, 2, 3), decision.slots.map { it.index })
        assertTrue(decision.slots[0].isRestrictedForCars)
        assertEquals(LaneHighlightTier.INACTIVE, decision.slots[0].tier)
        assertEquals(listOf(3), decision.preferredIndices)
        assertEquals(listOf(2), decision.otherValidIndices)
        assertTrue(decision.hasActionableLaneGuidance)
    }

    @Test
    fun voiceGuidanceManagerRecoversFromTtsErrorsAndDeduplicatesSingleOwnerStages() {
        var now = 10_000L
        val directExecutor = Executor { it.run() }
        var failCallsRemaining = 2
        val spokenIds = mutableListOf<String>()
        val manager = VoiceGuidanceManager(context, clockMs = { now }, initExecutor = directExecutor)
        manager.setTestEngineDriver(object : TtsEngineDriver {
            override val isReady: Boolean = true
            override val isSpeaking: Boolean = false
            override fun speakSegment(
                text: String, isEnglish: Boolean, useFallbackEngine: Boolean,
                utteranceId: String, callbacks: TtsUtteranceCallbacks
            ): Boolean {
                if (failCallsRemaining > 0) { failCallsRemaining--; return false }
                spokenIds.add(utteranceId)
                callbacks.onStart(utteranceId)
                callbacks.onDone(utteranceId)
                return true
            }
            override fun stopAll() {}
        })
        val m = buildHighwayExitRoute(2_000.0).maneuvers[1]
        // Primary + fallback both fail -> stage claim must be released so next retry succeeds
        manager.speakManeuver(m, 500.0, DistanceUnit.METRIC, AppLanguage.ENGLISH, NavigationSessionController.STAGE_HW_500M, routeId = "r1")
        assertTrue(spokenIds.isEmpty())
        // Next retry succeeds (and immediate fallback retry works when only primary fails)
        failCallsRemaining = 1
        now += 1_000L
        manager.speakManeuver(m, 480.0, DistanceUnit.METRIC, AppLanguage.ENGLISH, NavigationSessionController.STAGE_HW_500M, routeId = "r1")
        assertEquals(1, spokenIds.size)
        // Duplicate claim for same route+maneuver+stage must be suppressed
        now += 500L
        manager.speakManeuver(m, 470.0, DistanceUnit.METRIC, AppLanguage.ENGLISH, NavigationSessionController.STAGE_HW_500M, routeId = "r1")
        assertEquals(1, spokenIds.size)
        manager.shutdown()
    }

    private fun buildHighwayExitRoute(lengthMeters: Double): OfflineRoute {
        val pts = (0..40).map { i -> LatLon(45.5000 + (i / 40.0) * (lengthMeters / 111_320.0), -122.6700) }
        val m0 = RouteManeuver(0, ManeuverType.DEPART, "Head north on I-5", listOf("I-5"), lengthMeters, 140.0, 0, 38, pts[0].lat, pts[0].lon, speedLimitMph = 65)
        val m1 = RouteManeuver(1, ManeuverType.EXIT_RIGHT, "Take exit 300", listOf("Exit 300"), 300.0, 15.0, 38, 40, pts[38].lat, pts[38].lon, isHighwayExitOrSplit = true, speedLimitMph = 55)
        val m2 = RouteManeuver(2, ManeuverType.ARRIVE, "Arrive", emptyList(), 0.0, 0.0, 40, 40, pts[40].lat, pts[40].lon)
        return OfflineRoute("hw_r1", "I-5", lengthMeters + 300.0, 155.0, pts, listOf(m0, m1, m2))
    }

    private fun buildCityRouteWithSignal(): OfflineRoute {
        val pts = (0..30).map { i -> LatLon(45.5200 + i * (50.0 / 111_320.0), -122.6760) }
        val m0 = RouteManeuver(0, ManeuverType.DEPART, "Head north", listOf("SW 5th Ave"), 1300.0, 100.0, 0, 26, pts[0].lat, pts[0].lon, speedLimitMph = 30, laneCount = 2)
        val m1 = RouteManeuver(1, ManeuverType.RIGHT, "Turn right onto Oak St", listOf("Oak St"), 200.0, 20.0, 26, 30, pts[26].lat, pts[26].lon, speedLimitMph = 25)
        val m2 = RouteManeuver(2, ManeuverType.ARRIVE, "Arrive", emptyList(), 0.0, 0.0, 30, 30, pts[30].lat, pts[30].lon)
        return OfflineRoute("city_r1", "City", 1500.0, 120.0, pts, listOf(m0, m1, m2))
    }

    private fun buildCloseConsecutiveTurnsRoute(gapMeters: Double): OfflineRoute {
        val p0 = LatLon(45.5200, -122.6760)
        val p1 = LatLon(45.5200 + 300.0 / 111_320.0, -122.6760)
        val p2 = LatLon(p1.lat, p1.lon + gapMeters / (111_320.0 * kotlin.math.cos(Math.toRadians(p1.lat))))
        val p3 = LatLon(p2.lat - 200.0 / 111_320.0, p2.lon)
        val m0 = RouteManeuver(0, ManeuverType.DEPART, "Start", listOf("1st Ave"), 300.0, 25.0, 0, 1, p0.lat, p0.lon)
        val m1 = RouteManeuver(1, ManeuverType.RIGHT, "Turn right onto Pine St", listOf("Pine St"), gapMeters, 8.0, 1, 2, p1.lat, p1.lon)
        val m2 = RouteManeuver(2, ManeuverType.RIGHT, "Turn right onto 2nd Ave", listOf("2nd Ave"), 200.0, 20.0, 2, 3, p2.lat, p2.lon)
        val m3 = RouteManeuver(3, ManeuverType.ARRIVE, "Arrive", emptyList(), 0.0, 0.0, 3, 3, p3.lat, p3.lon)
        return OfflineRoute("close_r1", "Close", 500.0 + gapMeters, 53.0, listOf(p0, p1, p2, p3), listOf(m0, m1, m2, m3))
    }
}

package com.example

import com.example.data.packs.OsmLaneWayRecord
import com.example.data.packs.RouteOsmLaneData
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.map.LaneOverlayBuilder
import com.example.navigation.AddedLaneSide
import com.example.navigation.AssumedLane
import com.example.navigation.LaneCountSource
import com.example.navigation.LaneDirection
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LaneSectionProfile
import com.example.navigation.LaneSectionProfiler
import com.example.navigation.LaneSource
import com.example.navigation.LaneVoiceCueScheduler
import com.example.navigation.LaneVoiceLogEntry
import com.example.navigation.LaneVoiceLogStore
import com.example.navigation.LaneVoiceStepInput
import com.example.navigation.LaneWideningDemoScenarios
import com.example.navigation.LaneWideningStatus
import com.example.navigation.LaneWideningVoiceHelper
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.NavigationSessionController
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteAuditExporter
import com.example.navigation.RouteManeuver
import com.example.navigation.ScheduledLaneCueKind
import com.example.navigation.TravelMode
import com.example.navigation.VoicePhraseBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * W7: Unit tests for road-widening lane profiling, spoken widening timing & EN/FA phrases,
 * pre-widening suppression, Turn Focus interaction, visuals, diagnostics, and demo scenarios.
 */
class RoadWideningLaneTest {

    private fun buildApproachRoute(
        segments: Int,
        isHighway: Boolean,
        maneuverType: ManeuverType,
        lanes: List<LaneInfo>,
        edgeLanes: Map<Int, Int>,
        edgeWays: Map<Int, Long>
    ): OfflineRoute {
        val stepLat = 0.00008993 // ~10.0 m
        val shape = (0..(segments + 15)).map { i -> LatLon(44.04 + i * stepLat, -123.09) }
        val depart = RouteManeuver(
            index = 0, type = ManeuverType.DEPART, instructionEn = "Start",
            streetNames = listOf("Main St"), lengthMeters = segments * 10.0, timeSeconds = 40.0,
            beginShapeIndex = 0, endShapeIndex = segments, lat = shape.first().lat, lon = shape.first().lon,
            isHighwayRoad = isHighway, speedLimitMph = if (isHighway) 65 else 35
        )
        val m = RouteManeuver(
            index = 1, type = maneuverType, instructionEn = "Continue",
            streetNames = listOf("Main St"), lengthMeters = 150.0, timeSeconds = 12.0,
            beginShapeIndex = segments, endShapeIndex = shape.lastIndex,
            lat = shape[segments].lat, lon = shape[segments].lon,
            lanes = lanes, laneCount = lanes.size, isMultiLaneRoad = true,
            isHighwayRoad = isHighway, isHighwayExitOrSplit = maneuverType == ManeuverType.EXIT_RIGHT,
            speedLimitMph = if (isHighway) 65 else 35, laneSource = LaneSource.DIRECT,
            hasRoadLaneGeometry = true
        )
        return OfflineRoute(
            id = "test_widening_route", summaryLabel = "Test",
            distanceMeters = shape.lastIndex * 10.0, durationSeconds = 52.0,
            shape = shape, maneuvers = listOf(depart, m),
            speedLimitsByShapeIndex = shape.indices.associateWith { if (isHighway) 65 else 35 },
            oneWayByShapeIndex = shape.indices.associateWith { true },
            edgeLaneCountsByShapeIndex = edgeLanes, edgeWayIdsByShapeIndex = edgeWays,
            hasRoadLaneGeometry = true, travelMode = TravelMode.DRIVE
        )
    }

    private fun threeLaneMiddleTarget(): List<LaneInfo> = listOf(
        LaneInfo(listOf(LaneDirection.LEFT), emptyList(), false, false, false, LaneHighlightTier.INACTIVE),
        LaneInfo(listOf(LaneDirection.THROUGH), listOf(LaneDirection.THROUGH), true, true, true, LaneHighlightTier.ACTIVE),
        LaneInfo(listOf(LaneDirection.RIGHT), emptyList(), false, false, false, LaneHighlightTier.INACTIVE)
    )

    private fun threeLaneRightExitTarget(): List<LaneInfo> = listOf(
        LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), false, false, false, LaneHighlightTier.INACTIVE),
        LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), false, false, false, LaneHighlightTier.INACTIVE),
        LaneInfo(listOf(LaneDirection.SLIGHT_RIGHT), listOf(LaneDirection.SLIGHT_RIGHT), true, true, true, LaneHighlightTier.ACTIVE)
    )

    @Test
    fun profilerDetectsCityWideningAndTrustOrderAndUnknownBefore() {
        // 1. Eugene city 2->3 left pocket 70 m before signal
        val cityRoute = LaneWideningDemoScenarios.buildCityLeftPocketWideningRoute()
        val cityProfile = cityRoute.laneSectionProfilesByManeuverIndex[1]
        assertNotNull(cityProfile)
        assertEquals(LaneWideningStatus.WIDENS, cityProfile!!.status)
        assertEquals(2, cityProfile.previousSectionCount)
        assertEquals(3, cityProfile.targetLaneCount)
        assertEquals(AddedLaneSide.LEFT, cityProfile.addedSide)
        assertTrue("wideningDist ~70m, was ${cityProfile.wideningDistanceBeforeManeuverMeters}",
            cityProfile.wideningDistanceBeforeManeuverMeters!! in 65.0..75.0)
        assertTrue(cityProfile.sections.all { it.source == LaneCountSource.OSM_LANES })

        // 2. Untagged Valhalla edge_lane_count must NEVER be trusted -> UNKNOWN_BEFORE
        val edgeLanes = (0..69).associateWith { if (it < 60) 2 else 3 }
        val edgeWays = (0..69).associateWith { if (it < 60) 10L else 11L }
        val untaggedRoute = buildApproachRoute(70, false, ManeuverType.STRAIGHT, threeLaneMiddleTarget(), edgeLanes, edgeWays)
        val osmOnlyLast = mapOf(11L to OsmLaneWayRecord(11L, highway = "primary", oneway = "yes", lanes = 3))
        val unknownProfile = LaneSectionProfiler.profileManeuver(untaggedRoute, untaggedRoute.maneuvers[1], osmOnlyLast)
        assertEquals(LaneWideningStatus.UNKNOWN_BEFORE, unknownProfile.status)

        // 3. HPMS fallback fills preceding section when OSM tags absent -> WIDENS
        val hpmsProfile = LaneSectionProfiler.profileManeuver(
            route = untaggedRoute, maneuver = untaggedRoute.maneuvers[1], osmWaysById = osmOnlyLast,
            hpmsThroughLanesLookup = { _, _ -> 2 }
        )
        assertEquals(LaneWideningStatus.WIDENS, hpmsProfile.status)
        assertEquals(2, hpmsProfile.previousSectionCount)
        assertTrue(hpmsProfile.sections.any { it.source == LaneCountSource.HPMS })

        // 4. Constant 3 lanes throughout (derived from OSM turn:lanes) -> NO_CHANGE
        val constWays = mapOf(
            10L to OsmLaneWayRecord(10L, highway = "primary", oneway = "yes", turnLanes = "left|through|right"),
            11L to OsmLaneWayRecord(11L, highway = "primary", oneway = "yes", turnLanes = "left|through|right")
        )
        val noChangeProfile = LaneSectionProfiler.profileManeuver(untaggedRoute, untaggedRoute.maneuvers[1], constWays)
        assertEquals(LaneWideningStatus.NO_CHANGE, noChangeProfile.status)
        assertTrue(noChangeProfile.sections.any { it.source == LaneCountSource.OSM_TURN_LANES })
    }

    @Test
    fun cityWideningVoiceExactTimingAndBilingualPhrasesFeetAndMeters() {
        val route = LaneWideningDemoScenarios.buildCityLeftPocketWideningRoute()
        val maneuver = route.maneuvers[1]
        val profile = route.laneSectionProfilesByManeuverIndex[1]!!
        val decision = LaneGuidanceDecision.evaluate(maneuver, edgeLaneCountBeforeManeuver = 3)

        // Exact phrases in Imperial & Metric, EN & FA at 100 m before widening
        assertEquals(
            "In 300 feet the road becomes three lanes. Move to the middle lane.",
            LaneWideningVoiceHelper.buildWideningCue(
                profile, decision, maneuver.type, 100.0, false, false, DistanceUnit.IMPERIAL, AppLanguage.ENGLISH
            )
        )
        assertEquals(
            "In 100 meters the road becomes three lanes. Move to the middle lane.",
            LaneWideningVoiceHelper.buildWideningCue(
                profile, decision, maneuver.type, 100.0, false, false, DistanceUnit.METRIC, AppLanguage.ENGLISH
            )
        )
        assertEquals(
            "در ۳۰۰ فوت جلوتر جاده سه خطه می‌شود. به خط وسط بروید.",
            LaneWideningVoiceHelper.buildWideningCue(
                profile, decision, maneuver.type, 100.0, false, false, DistanceUnit.IMPERIAL, AppLanguage.PERSIAN
            )
        )
        assertEquals(
            "در ۱۰۰ متر جلوتر جاده سه خطه می‌شود. به خط وسط بروید.",
            LaneWideningVoiceHelper.buildWideningCue(
                profile, decision, maneuver.type, 100.0, false, false, DistanceUnit.METRIC, AppLanguage.PERSIAN
            )
        )

        // Scheduler stays silent at 1000 m, 500 m, 250 m; fires at wideningDist (70 m) + 100 m = 170 m
        val scheduler = LaneVoiceCueScheduler()
        for (dist in listOf(1000.0, 500.0, 250.0, 185.0)) {
            val early = scheduler.evaluateStep(
                LaneVoiceStepInput(
                    routeId = route.id, maneuver = maneuver, distanceToManeuverMeters = dist,
                    speedMps = 15f, isHighway = false, decision = decision, assumedLane = AssumedLane.RIGHTMOST,
                    language = AppLanguage.ENGLISH, spokenLaneEnabled = true, nowMs = 1_000L,
                    sectionProfile = profile, distanceUnit = DistanceUnit.IMPERIAL
                )
            )
            assertNull("Must NOT announce middle lane at $dist m before maneuver", early)
        }
        val atWideningLead = scheduler.evaluateStep(
            LaneVoiceStepInput(
                routeId = route.id, maneuver = maneuver, distanceToManeuverMeters = 170.0,
                speedMps = 15f, isHighway = false, decision = decision, assumedLane = AssumedLane.RIGHTMOST,
                language = AppLanguage.ENGLISH, spokenLaneEnabled = true, nowMs = 5_000L,
                sectionProfile = profile, distanceUnit = DistanceUnit.IMPERIAL
            )
        )
        assertNotNull(atWideningLead)
        assertEquals(ScheduledLaneCueKind.SEPARATE_MAIN, atWideningLead!!.kind)
        assertTrue(atWideningLead.isWideningCue)
        assertEquals("In 300 feet the road becomes three lanes. Move to the middle lane.", atWideningLead.phrase)
    }

    @Test
    fun highwayAddedExitLaneWideningPhraseAndPreWideningSuppression() {
        val route = LaneWideningDemoScenarios.buildHighwayAddedExitLaneRoute()
        val maneuver = route.maneuvers[1]
        val profile = route.laneSectionProfilesByManeuverIndex[1]!!
        assertEquals(LaneWideningStatus.WIDENS, profile.status)
        assertEquals(AddedLaneSide.RIGHT, profile.addedSide)
        assertTrue(profile.wideningDistanceBeforeManeuverMeters!! in 390.0..410.0)

        val decision = LaneGuidanceDecision.evaluate(maneuver, edgeLaneCountBeforeManeuver = 3, hasAddedExitLaneWithin700m = true)
        val enPhrase = LaneWideningVoiceHelper.buildWideningCue(
            profile, decision, maneuver.type, 240.0, true, true, DistanceUnit.IMPERIAL, AppLanguage.ENGLISH
        )
        assertNotNull(enPhrase)
        assertTrue("Expected exit lane opens phrase, got: $enPhrase", enPhrase!!.contains("exit lane opens on the right"))

        val faPhrase = LaneWideningVoiceHelper.buildWideningCue(
            profile, decision, maneuver.type, 240.0, true, true, DistanceUnit.METRIC, AppLanguage.PERSIAN
        )
        assertNotNull(faPhrase)
        assertTrue("Expected Persian exit lane opens phrase, got: $faPhrase", faPhrase!!.contains("خط خروجی سمت راست باز می‌شود"))

        // Staged distance announcement far before widening: outer-side target gets side hint only, NOT middle/lane position
        val farExitSpeech = VoicePhraseBuilder.formatSpokenInstruction(
            maneuver = maneuver, distanceMeters = 1200.0, unit = DistanceUnit.IMPERIAL,
            language = AppLanguage.ENGLISH, announcementStage = NavigationSessionController.STAGE_HW_HALF_MI,
            includeLaneGuidance = true, laneDecision = decision, sectionProfile = profile,
            speedMps = 29f, isHighway = true
        )
        assertTrue("Outer target pre-widening should keep side hint: $farExitSpeech", farExitSpeech.contains("Keep right"))
        assertFalse("Must not say right lane before widening: $farExitSpeech", farExitSpeech.contains("Use the right lane"))

        // Staged distance announcement far before city 2->3 middle target: NO lane clause at all
        val cityRoute = LaneWideningDemoScenarios.buildCityLeftPocketWideningRoute()
        val cityM = cityRoute.maneuvers[1]
        val cityProfile = cityRoute.laneSectionProfilesByManeuverIndex[1]!!
        val cityDec = LaneGuidanceDecision.evaluate(cityM, edgeLaneCountBeforeManeuver = 3)
        val farCitySpeech = VoicePhraseBuilder.formatSpokenInstruction(
            maneuver = cityM, distanceMeters = 500.0, unit = DistanceUnit.IMPERIAL,
            language = AppLanguage.ENGLISH, announcementStage = NavigationSessionController.STAGE_CITY_1KM_POST_SIGNAL,
            includeLaneGuidance = true, laneDecision = cityDec, sectionProfile = cityProfile,
            speedMps = 15f, isHighway = false
        )
        assertFalse("Must not mention middle lane at 500 m: $farCitySpeech", farCitySpeech.contains("middle lane", ignoreCase = true))
    }

    @Test
    fun shortPocketSkipsReminderAndMergeDedupeAndUnknownCapWork() {
        val route = LaneWideningDemoScenarios.buildCityLeftPocketWideningRoute()
        val m = route.maneuvers[1]
        val dec = LaneGuidanceDecision.evaluate(m, edgeLaneCountBeforeManeuver = 3)
        val shortPocketProfile = LaneSectionProfile(
            maneuverIndex = m.index, status = LaneWideningStatus.WIDENS, targetLaneCount = 3,
            previousSectionCount = 2, wideningDistanceBeforeManeuverMeters = 45.0, addedSide = AddedLaneSide.LEFT
        )
        val scheduler = LaneVoiceCueScheduler()
        // Merge within 60 m of widening cue point (45 + 100 = 145 m -> at 190 m, diff = 45 m <= 60 m)
        val merged = scheduler.evaluateStep(
            LaneVoiceStepInput(
                routeId = route.id, maneuver = m, distanceToManeuverMeters = 190.0,
                speedMps = 14f, isHighway = false, decision = dec, assumedLane = AssumedLane.RIGHTMOST,
                language = AppLanguage.ENGLISH, spokenLaneEnabled = true,
                stagedAnnouncementStage = NavigationSessionController.STAGE_CITY_POST_SIGNAL_DIST,
                nowMs = 1_000L, sectionProfile = shortPocketProfile, distanceUnit = DistanceUnit.IMPERIAL
            )
        )
        assertNotNull(merged)
        assertEquals(ScheduledLaneCueKind.MERGE_WITH_ANNOUNCEMENT, merged!!.kind)
        assertTrue(merged.isWideningCue)

        // Short pocket (< 60 m): REMINDER must be skipped at 40 m
        val reminder = scheduler.evaluateStep(
            LaneVoiceStepInput(
                routeId = route.id, maneuver = m, distanceToManeuverMeters = 40.0,
                speedMps = 10f, isHighway = false, decision = dec, assumedLane = AssumedLane.RIGHTMOST,
                language = AppLanguage.ENGLISH, spokenLaneEnabled = true, nowMs = 20_000L,
                sectionProfile = shortPocketProfile, distanceUnit = DistanceUnit.IMPERIAL
            )
        )
        assertNull("Short turn pocket < 60 m must skip REMINDER", reminder)

        // Dedupe within 10 s
        assertTrue(scheduler.isDuplicateWithinWindow(merged.phrase, 5_000L))
        assertFalse(scheduler.isDuplicateWithinWindow(merged.phrase, 12_000L))

        // UNKNOWN_BEFORE caps city trigger at 200 m (even when speed would normally yield 250 m)
        val unknownProfile = LaneSectionProfile(m.index, LaneWideningStatus.UNKNOWN_BEFORE, 3)
        val unknownSched = LaneVoiceCueScheduler()
        assertNull(
            unknownSched.evaluateStep(
                LaneVoiceStepInput(
                    routeId = "r2", maneuver = m, distanceToManeuverMeters = 220.0,
                    speedMps = 25f, isHighway = false, decision = dec, assumedLane = AssumedLane.RIGHTMOST,
                    language = AppLanguage.ENGLISH, spokenLaneEnabled = true, nowMs = 1_000L,
                    sectionProfile = unknownProfile, unknownBeforeApproachDrawMeters = 200.0
                )
            )
        )
        assertNotNull(
            unknownSched.evaluateStep(
                LaneVoiceStepInput(
                    routeId = "r2", maneuver = m, distanceToManeuverMeters = 195.0,
                    speedMps = 25f, isHighway = false, decision = dec, assumedLane = AssumedLane.RIGHTMOST,
                    language = AppLanguage.ENGLISH, spokenLaneEnabled = true, nowMs = 2_000L,
                    sectionProfile = unknownProfile, unknownBeforeApproachDrawMeters = 200.0
                )
            )
        )
    }

    @Test
    fun turnFocusPreWideningSuppressionVisualLabelOverlayClampAndAuditExport() {
        val cityRoute = LaneWideningDemoScenarios.buildCityLeftPocketWideningRoute()
        val m = cityRoute.maneuvers[1]
        val profile = cityRoute.laneSectionProfilesByManeuverIndex[1]!!
        val dec = LaneGuidanceDecision.evaluate(m, edgeLaneCountBeforeManeuver = 3)
        val scheduler = LaneVoiceCueScheduler()

        // Turn Focus at 300 m (before 170 m widening cue): middle target -> null & does NOT consume MAIN
        val tfPre = LaneWideningVoiceHelper.resolveTurnFocusPostBeepPhrase(
            route = cityRoute, maneuver = m, distanceToManeuverMeters = 300.0, speedMps = 15f,
            isHighway = false, decision = dec, assumedLane = AssumedLane.RIGHTMOST,
            intermediateSignalDistances = emptyList(), scheduler = scheduler,
            unit = DistanceUnit.IMPERIAL, language = AppLanguage.ENGLISH
        )
        assertNull(tfPre.phrase)
        assertFalse(tfPre.consumesMainCue)
        assertFalse(scheduler.hasMainSpoken(m.index))

        // Turn Focus on highway added right exit at 1000 m (before ~632 m cue): side hint only, does NOT consume MAIN
        val hwRoute = LaneWideningDemoScenarios.buildHighwayAddedExitLaneRoute()
        val hwM = hwRoute.maneuvers[1]
        val hwDec = LaneGuidanceDecision.evaluate(hwM, edgeLaneCountBeforeManeuver = 3, hasAddedExitLaneWithin700m = true)
        val tfHwPre = LaneWideningVoiceHelper.resolveTurnFocusPostBeepPhrase(
            route = hwRoute, maneuver = hwM, distanceToManeuverMeters = 1000.0, speedMps = 29f,
            isHighway = true, decision = hwDec, assumedLane = AssumedLane.LEFTMOST,
            intermediateSignalDistances = emptyList(), scheduler = LaneVoiceCueScheduler(),
            unit = DistanceUnit.IMPERIAL, language = AppLanguage.ENGLISH
        )
        assertEquals("Keep right.", tfHwPre.phrase)
        assertFalse(tfHwPre.consumesMainCue)

        // Visual panel label (quantized every 10 m, null past widening)
        assertEquals("3 lanes in 300 ft", LaneWideningVoiceHelper.formatWideningPanelLabel(profile, 170.0, DistanceUnit.IMPERIAL, AppLanguage.ENGLISH))
        assertEquals("۳ خط در ۳۰۰ فوت جلوتر", LaneWideningVoiceHelper.formatWideningPanelLabel(profile, 170.0, DistanceUnit.IMPERIAL, AppLanguage.PERSIAN))
        assertEquals("3 lanes in 100 m", LaneWideningVoiceHelper.formatWideningPanelLabel(profile, 170.0, DistanceUnit.METRIC, AppLanguage.ENGLISH))
        assertNull(LaneWideningVoiceHelper.formatWideningPanelLabel(profile, 60.0, DistanceUnit.IMPERIAL, AppLanguage.ENGLISH))

        // Map overlay starts at widening point (~shape index 63), NOT 180 m earlier over the 2-lane section
        val overlay = LaneOverlayBuilder.build(
            route = cityRoute, currentManeuverIndex = 1, snappedShapeIndex = 45,
            distanceToNextManeuverMeters = 250.0, travelMode = TravelMode.DRIVE,
            isOffRoute = false, enabled = true, isFocusMode = true, focusManeuverIndex = 1
        )
        assertNotNull(overlay)
        assertTrue("Overlay must start near widening index 63, got ${overlay!!.overlayStartShapeIndex}",
            overlay.overlayStartShapeIndex >= 62)

        // Diagnostics & RouteAuditExporter include section status, sections list, widening dist, addedSide, spoken dist/speed
        val spokenEntry = LaneVoiceLogEntry(
            timestampMs = 1_700_000_000_000L, maneuverIndex = 1, distanceMeters = 170.0, speedMps = 15.2f,
            phrase = "In 300 feet the road becomes three lanes. Move to the middle lane.",
            confidence = dec.confidence, assumedLane = AssumedLane.RIGHTMOST, lanesToCross = 1,
            mode = LaneVoiceLogStore.MODE_SEPARATE_MAIN, isWideningCue = true,
            wideningStatus = LaneWideningStatus.WIDENS, wideningDistanceBeforeManeuverMeters = 70.0,
            addedSide = AddedLaneSide.LEFT
        )
        assertTrue(spokenEntry.formatCompact().contains("widening=YES(WIDENS,wDist=70m,added=LEFT)"))
        val audit = RouteAuditExporter.buildAuditText(
            route = cityRoute, osmData = null,
            appVersionName = "58.0", mapVersion = "test", extrasSchemaVersion = "v1",
            dateIso = "2026-12-04", laneVoiceLogs = listOf(spokenEntry)
        )
        assertTrue(audit.contains("wideningStatus=WIDENS"))
        assertTrue(audit.contains("addedSide=LEFT"))
        assertTrue(audit.contains("sections=["))
        assertTrue(audit.contains("wideningCueSpoken=dist:170m | speed:15.2m/s"))
    }
}

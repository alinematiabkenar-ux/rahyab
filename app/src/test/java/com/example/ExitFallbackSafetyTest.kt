package com.example

import android.content.Context
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import com.example.car.CarLanePanelBitmapRenderer
import com.example.car.CarManeuverMapper
import com.example.data.packs.AdvancedExitMatcher
import com.example.data.packs.AdvancedOsmExitNodeRecord
import com.example.data.packs.AdvancedRoadDataReader
import com.example.data.packs.AdvancedRoadExitRecord
import com.example.data.packs.OsmExitNodeRecord
import com.example.data.packs.RouteOsmLaneData
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.navigation.ActiveNavigationState
import com.example.navigation.AdvancedRoadRouteEnricher
import com.example.navigation.ApproachVoicePhraseFormatter
import com.example.navigation.ExitFieldSource
import com.example.navigation.ExitInfoSource
import com.example.navigation.ExitSignpostSafety
import com.example.navigation.HighwaySignpost
import com.example.navigation.JunctionSceneBuilder
import com.example.navigation.LaneDirection
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.NavigationSessionController
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteExtrasPipeline
import com.example.navigation.RouteManeuver
import com.example.navigation.RouteProgressBarPlanner
import com.example.navigation.SignpostProvenance
import com.example.navigation.SpeechPlaybackEvent
import com.example.navigation.SpeechPlaybackSink
import com.example.navigation.TravelMode
import com.example.navigation.VoiceGuidanceManager
import com.example.navigation.VoicePhraseBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Hand-constructed unit/Robolectric safety tests verifying that unverified proximity-only exit
 * lookups never leak into phone banners, junction scenes, Android Auto templates, cue builders,
 * progress bar labels, or English/Persian TTS utterances — plus boundary, provenance, and reroute
 * speech preemption guards.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExitFallbackSafetyTest {

    private fun twoLaneExit(): List<LaneInfo> = listOf(
        LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), isRecommended = false, isActive = false, level = LaneHighlightTier.INACTIVE),
        LaneInfo(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), isRecommended = true, isActive = true, level = LaneHighlightTier.ACTIVE)
    )

    private fun provisionalExitManeuver(
        type: ManeuverType = ManeuverType.EXIT_RIGHT,
        instructionEn: String = "Take exit 195A",
        streets: List<String> = emptyList()
    ): RouteManeuver = RouteManeuver(
        index = 1,
        type = type,
        instructionEn = instructionEn,
        streetNames = streets,
        lengthMeters = 300.0,
        timeSeconds = 12.0,
        beginShapeIndex = 1,
        endShapeIndex = 2,
        lat = 44.0803,
        lon = -123.0467,
        signpost = HighwaySignpost(
            exitNumbers = listOf("195A"),
            exitBranches = listOf("I-5 East"),
            exitTowards = listOf("Gateway Mall"),
            exitNames = listOf("Beltline East")
        ),
        lanes = twoLaneExit(),
        isHighwayExitOrSplit = true,
        isHighwayRoad = true,
        exitInfoSource = ExitInfoSource.OSM,
        osmExitNodeId = 838289902L,
        signpostProvenance = SignpostProvenance(
            numberSource = ExitFieldSource.OSM_CORE_PROVISIONAL,
            branchSource = ExitFieldSource.OSM_CORE_PROVISIONAL,
            towardsSource = ExitFieldSource.OSM_CORE_PROVISIONAL,
            nameSource = ExitFieldSource.OSM_CORE_PROVISIONAL
        )
    )

    @Test
    fun provisionalExitNeverLeaksAcrossAnyDisplayOrVoiceSurface_enAndFa() {
        val mRight = provisionalExitManeuver(ManeuverType.EXIT_RIGHT)
        val mLeft = provisionalExitManeuver(ManeuverType.EXIT_LEFT)
        val mUnknownSide = provisionalExitManeuver(ManeuverType.STAY_RIGHT, instructionEn = "Take exit 195A")

        // 1. VoicePhraseBuilder (EN & FA)
        val enVoiceRight = VoicePhraseBuilder.formatSpokenInstruction(
            mRight, 400.0, DistanceUnit.IMPERIAL, AppLanguage.ENGLISH, includeLaneGuidance = false,
            announcementStage = NavigationSessionController.STAGE_HW_500M
        )
        val faVoiceRight = VoicePhraseBuilder.formatSpokenInstruction(
            mRight, 400.0, DistanceUnit.IMPERIAL, AppLanguage.PERSIAN, includeLaneGuidance = false,
            announcementStage = NavigationSessionController.STAGE_HW_500M
        )
        val enVoiceNoStage = VoicePhraseBuilder.formatSpokenInstruction(
            mRight, 0.0, DistanceUnit.IMPERIAL, AppLanguage.ENGLISH, includeLaneGuidance = false,
            announcementStage = "generic_now"
        )
        val faVoiceNoStage = VoicePhraseBuilder.formatSpokenInstruction(
            mRight, 0.0, DistanceUnit.IMPERIAL, AppLanguage.PERSIAN, includeLaneGuidance = false,
            announcementStage = "generic_now"
        )
        val enVoiceLeft = VoicePhraseBuilder.formatSpokenInstruction(
            mLeft, 0.0, DistanceUnit.IMPERIAL, AppLanguage.ENGLISH, includeLaneGuidance = false,
            announcementStage = "generic_now"
        )
        val faVoiceLeft = VoicePhraseBuilder.formatSpokenInstruction(
            mLeft, 0.0, DistanceUnit.IMPERIAL, AppLanguage.PERSIAN, includeLaneGuidance = false,
            announcementStage = "generic_now"
        )
        listOf(enVoiceRight, faVoiceRight, enVoiceNoStage, faVoiceNoStage, enVoiceLeft, faVoiceLeft).forEach {
            assertFalse("Voice must not leak provisional 195A: $it", it.contains("195A"))
            assertFalse("Voice must not leak provisional Gateway Mall: $it", it.contains("Gateway Mall"))
        }
        assertTrue("EN right exit must mention right: $enVoiceNoStage", enVoiceNoStage.contains("on the right", ignoreCase = true))
        assertTrue("FA right exit must mention سمت راست: $faVoiceNoStage", faVoiceNoStage.contains("سمت راست"))
        assertTrue("EN left exit must mention left: $enVoiceLeft", enVoiceLeft.contains("on the left", ignoreCase = true))
        assertTrue("FA left exit must mention سمت چپ: $faVoiceLeft", faVoiceLeft.contains("سمت چپ"))

        // 2. ApproachVoicePhraseFormatter (2mi, 1mi, 500m, now)
        val stages = listOf(
            NavigationSessionController.STAGE_HW_2MI to 3200.0,
            NavigationSessionController.STAGE_HW_1MI to 1600.0,
            NavigationSessionController.STAGE_HW_500M to 500.0,
            NavigationSessionController.STAGE_HW_NOW to 20.0
        )
        for ((stage, dist) in stages) {
            val en = ApproachVoicePhraseFormatter.formatStagePhrase(mRight, dist, DistanceUnit.IMPERIAL, AppLanguage.ENGLISH, stage, null).orEmpty()
            val fa = ApproachVoicePhraseFormatter.formatStagePhrase(mRight, dist, DistanceUnit.IMPERIAL, AppLanguage.PERSIAN, stage, null).orEmpty()
            assertFalse("EN $stage leaked 195A: $en", en.contains("195A"))
            assertFalse("FA $stage leaked 195A: $fa", fa.contains("195A"))
            assertFalse("EN $stage leaked Gateway Mall: $en", en.contains("Gateway Mall"))
            assertFalse("FA $stage leaked Gateway Mall: $fa", fa.contains("Gateway Mall"))
        }

        // 3. Fallback cues from LaneGuidanceDecision
        val dec = LaneGuidanceDecision.evaluate(mRight)
        assertFalse(dec.fallbackManeuverCueEn.contains("195A"))
        assertFalse(dec.fallbackManeuverCueFa.contains("195A"))
        assertTrue(dec.fallbackManeuverCueEn.contains("right", ignoreCase = true))
        assertTrue(dec.fallbackManeuverCueFa.contains("سمت راست"))

        // 4. JunctionSceneBuilder
        val scene = JunctionSceneBuilder.build(mRight)
        assertNotNull(scene)
        assertNull("Junction scene must omit unverified exit number", scene!!.exitNumber)
        assertTrue("Junction scene must omit unverified shields", scene.shields.isEmpty())
        assertTrue("Junction scene must omit unverified destination lines", scene.destinationLines.isEmpty())

        // 5. Android Auto Step / fallback cues
        val carCueEn = CarManeuverMapper.formatCarStepCue(mRight, AppLanguage.ENGLISH)
        val carCueFa = CarManeuverMapper.formatCarStepCue(mRight, AppLanguage.PERSIAN)
        val carFallbackEn = CarManeuverMapper.formatFallbackStepCue(mRight, AppLanguage.ENGLISH)
        val carFallbackFa = CarManeuverMapper.formatFallbackStepCue(mRight, AppLanguage.PERSIAN)
        val carStepEn = CarManeuverMapper.buildStepOrFallback(mRight, AppLanguage.ENGLISH)
        listOf(carCueEn, carCueFa, carFallbackEn, carFallbackFa, carStepEn.cue.toString()).forEach {
            assertFalse("AA cue must not leak 195A: $it", it.contains("195A"))
        }
        assertTrue("AA EN fallback should mention right: $carCueEn", carCueEn.contains("right", ignoreCase = true))

        // 6. Android Auto Lane Panel Spec
        val route = OfflineRoute(
            id = "r_prov", summaryLabel = "I-5", distanceMeters = 1000.0, durationSeconds = 40.0,
            shape = listOf(LatLon(44.079, -123.047), LatLon(44.0803, -123.0467), LatLon(44.082, -123.046)),
            maneuvers = listOf(mRight)
        )
        val nav = ActiveNavigationState(
            isNavigating = true,
            route = route,
            currentManeuverIndex = 0,
            distanceToNextManeuverMeters = 300.0,
            laneDecision = dec
        )
        val panelSpec = CarLanePanelBitmapRenderer.buildPanelSpec(nav, DistanceUnit.IMPERIAL, AppLanguage.ENGLISH)
        assertNotNull(panelSpec)
        assertNull("AA lane panel badge must omit unverified exit number", panelSpec!!.exitBadgeText)
        assertFalse("AA lane panel street must omit 195A", panelSpec.streetLabel.orEmpty().contains("195A"))
        assertFalse("AA lane panel street must omit Gateway Mall", panelSpec.streetLabel.orEmpty().contains("Gateway Mall"))

        // 7. RouteProgressBarPlanner
        val events = RouteProgressBarPlanner.buildEvents(
            route = route,
            snappedShapeIndex = 0,
            remainingDistanceMeters = 1000.0,
            travelMode = TravelMode.DRIVE
        )
        assertTrue("Progress bar must not emit unverified Exit 195A", events.none { it.labelEn.contains("195A") })

        // 8. Side omitted when maneuver type is not a left/right exit
        assertEquals("", ExitSignpostSafety.exitSidePhraseEn(ManeuverType.STRAIGHT))
        assertEquals("", ExitSignpostSafety.exitSidePhraseFa(ManeuverType.STRAIGHT))
        assertFalse(ExitSignpostSafety.safeFallbackInstructionEn(mUnknownSide).contains("195A"))
    }

    @Test
    fun singleNearbyNumberedNodeWithoutBranchEvidenceIsRejected() {
        val node = AdvancedOsmExitNodeRecord(
            nodeId = 838289902L,
            sourcePubDate = "2026-12-18",
            lat = 44.0803127,
            lon = -123.0466685,
            ref = "195A",
            name = null,
            exitTo = null,
            destination = null,
            destinationRef = null,
            highwayRef = null,
            isAlphanumericRef = true,
            confidence = 0.85
        )
        val match = AdvancedExitMatcher.matchBestExit(
            maneuverLat = 44.0803127,
            maneuverLon = -123.0466685,
            maneuverType = ManeuverType.EXIT_RIGHT,
            approachBearingDeg = 8.0f,
            outgoingBearingDeg = 10.0f,
            routeRoadIdentifier = "I-5",
            destinationHint = null,
            exitRecords = emptyList(),
            osmExitNodes = listOf(node),
            coreOsmExitNodes = emptyList(),
            outgoingWayIds = emptySet(),
            incomingWayIds = emptySet()
        )
        assertNotNull(match)
        assertTrue("Single node with hasBranchEvidence=false must be marked ambiguous", match!!.isAmbiguous)
        assertFalse(match.hasBranchEvidence)
        assertNull("Must not return speculative exit number", match.exitNumber)
    }

    @Test
    fun independentProvenancePreservesTrustedValhallaAndDropsProvisionalDestination() {
        val m = RouteManeuver(
            index = 1, type = ManeuverType.EXIT_RIGHT, instructionEn = "Take exit 195B",
            streetNames = listOf("Beltline"), lengthMeters = 300.0, timeSeconds = 12.0,
            beginShapeIndex = 1, endShapeIndex = 2, lat = 44.0803, lon = -123.0467,
            signpost = HighwaySignpost(
                exitNumbers = listOf("195B"),
                exitNames = listOf("Gateway Mall")
            ),
            isHighwayExitOrSplit = true,
            isHighwayRoad = true,
            exitInfoSource = ExitInfoSource.BOTH,
            signpostProvenance = SignpostProvenance(
                numberSource = ExitFieldSource.VALHALLA,
                nameSource = ExitFieldSource.OSM_CORE_PROVISIONAL
            )
        )
        val visible = ExitSignpostSafety.userVisibleSignpost(m)
        assertNotNull(visible)
        assertEquals(listOf("195B"), visible!!.exitNumbers)
        assertTrue("Provisional Gateway Mall must not mix with trusted 195B", visible.exitNames.isEmpty())

        val stripped = ExitSignpostSafety.stripProvisionalSignpostFields(m)
        assertEquals(ExitFieldSource.VALHALLA, stripped.signpostProvenance.numberSource)
        assertEquals(ExitFieldSource.NONE, stripped.signpostProvenance.nameSource)
        assertEquals(ExitInfoSource.VALHALLA, stripped.exitInfoSource)
    }

    @Test
    fun collectOutgoingWayIdsStopsAtNextManeuverWithinThreeVerticesAndRejectsContradictingBearing() {
        // Two maneuvers only 2 vertices apart (m1: 1..3, m2: 3..5)
        val shape = listOf(
            LatLon(44.0800, -123.0460), // 0 approach
            LatLon(44.0805, -123.0460), // 1 m1 begin (heading north ~0°)
            LatLon(44.0810, -123.0460), // 2 still m1 (heading north ~0°)
            LatLon(44.0815, -123.0460), // 3 m2 begin (MUST NOT be borrowed by m1!)
            LatLon(44.0820, -123.0460)  // 4 m2 end
        )
        val m0 = RouteManeuver(0, ManeuverType.DEPART, "", emptyList(), 100.0, 5.0, 0, 1, shape[0].lat, shape[0].lon)
        val m1 = RouteManeuver(1, ManeuverType.EXIT_RIGHT, "", emptyList(), 100.0, 5.0, 1, 4, shape[1].lat, shape[1].lon, isHighwayExitOrSplit = true)
        val m2 = RouteManeuver(2, ManeuverType.EXIT_RIGHT, "", emptyList(), 100.0, 5.0, 3, 4, shape[3].lat, shape[3].lon, isHighwayExitOrSplit = true)
        val route = OfflineRoute(
            id = "close_decisions", summaryLabel = "", distanceMeters = 300.0, durationSeconds = 15.0,
            shape = shape, maneuvers = listOf(m0, m1, m2),
            edgeWayIdsByShapeIndex = mapOf(0 to 100L, 1 to 111L, 2 to 222L, 3 to 999L, 4 to 888L)
        )
        val waysM1 = AdvancedRoadRouteEnricher.collectOutgoingWayIds(route, m1)
        assertEquals(setOf(111L, 222L), waysM1)
        assertFalse("Must never borrow next maneuver's way ID 999", waysM1.contains(999L))

        // Sharp > 60° bearing reversal inside single maneuver rejects stale way ID after turn-back
        val bentShape = listOf(
            LatLon(44.0800, -123.0460), // 0
            LatLon(44.0805, -123.0460), // 1 north
            LatLon(44.0810, -123.0460), // 2 bends east (90° diff!)
            LatLon(44.0810, -123.0450)  // 3
        )
        val bentM = m1.copy(beginShapeIndex = 1, endShapeIndex = 3)
        val bentRoute = OfflineRoute(
            id = "bent", summaryLabel = "", distanceMeters = 300.0, durationSeconds = 15.0,
            shape = bentShape, maneuvers = listOf(m0, bentM),
            edgeWayIdsByShapeIndex = mapOf(1 to 111L, 2 to 777L)
        )
        assertEquals(setOf(111L), AdvancedRoadRouteEnricher.collectOutgoingWayIds(bentRoute, bentM))
    }

    @Test
    fun reroutingPreemptsAndSuppressesStaleQueuedExitSpeech() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val voice = VoiceGuidanceManager(context, clockMs = { 1_700_000_000_000L })
        voice.onInit(TextToSpeech.SUCCESS)
        voice.setLanguage(AppLanguage.ENGLISH)

        val started = mutableListOf<SpeechPlaybackEvent>()
        voice.setPlaybackSink(SpeechPlaybackSink { event -> started.add(event) })

        val m = provisionalExitManeuver(ManeuverType.EXIT_RIGHT)
        val spoken = voice.speakManeuver(
            maneuver = m,
            distanceMeters = 500.0,
            unit = DistanceUnit.IMPERIAL,
            language = AppLanguage.ENGLISH,
            announcementStage = NavigationSessionController.STAGE_HW_500M,
            includeLaneGuidance = false,
            routeId = "old_route"
        )
        assertFalse("Queued exit speech must not contain provisional 195A: $spoken", spoken.contains("195A"))

        var rerouted = false
        voice.speakAfterCurrentSpeech(
            text = "Take exit 195A",
            language = AppLanguage.ENGLISH,
            isStillValid = { !rerouted }
        )
        rerouted = true
        val rerouteText = voice.speakRerouting(AppLanguage.ENGLISH)
        assertTrue(rerouteText.contains("Rerouting", ignoreCase = true))
        assertTrue("Rerouting event must be dispatched", started.any { it.context.stage == "rerouting" })
        assertTrue("No stale queued exit 195A speech may start after reroute", started.none { it.text.contains("195A") })
    }

    @Test
    fun routeExtrasPipelinePreservesReliableUnnumberedOdotExit() {
        // Hand-constructed fixture: ODOT connection with bearing evidence and NO exit number
        val odot = AdvancedRoadExitRecord(
            id = 55L,
            datasetId = "odot_connections",
            sourcePubDate = "2026-12-18",
            lat = 44.0803,
            lon = -123.0467,
            roadIdentifier = "I-5",
            highwayName = "OR 569",
            highwayNumber = "OR 569",
            exitNumber = null,
            connectionName = "Beltline West",
            rampType = "off_ramp",
            milepoint = 195.0,
            travelDirection = "WB",
            bearingDeg = 10.0,
            confidence = 0.9,
            polyline = com.example.navigation.ValhallaPolylineAndGeo.encodePolyline6(
                listOf(LatLon(44.0803, -123.0467), LatLon(44.0809, -123.04655))
            ),
            attributesJson = null
        )
        val match = AdvancedExitMatcher.matchBestExit(
            maneuverLat = 44.0803, maneuverLon = -123.0467,
            maneuverType = ManeuverType.EXIT_RIGHT,
            approachBearingDeg = 0.0f, outgoingBearingDeg = 10.0f,
            routeRoadIdentifier = "I-5", destinationHint = null,
            exitRecords = listOf(odot), osmExitNodes = emptyList(),
            coreOsmExitNodes = emptyList(), outgoingWayIds = emptySet(), incomingWayIds = emptySet()
        )
        assertNotNull(match)
        assertFalse(match!!.isAmbiguous)
        assertTrue(match.hasBranchEvidence)
        assertNull(match.exitNumber)
        assertEquals("Beltline West", match.connectionName)
    }

    @Test
    fun routeExtrasPipelineWithNoPackKeepsCoreNodeInternalOnly() {
        val m0 = RouteManeuver(0, ManeuverType.DEPART, "", listOf("I-5"), 100.0, 5.0, 0, 1, 44.079, -123.047)
        val m1 = RouteManeuver(1, ManeuverType.EXIT_RIGHT, "Take exit 195A", emptyList(), 300.0, 12.0, 1, 2, 44.0803, -123.0467, isHighwayExitOrSplit = true, isHighwayRoad = true)
        val route = OfflineRoute(
            id = "no_pack", summaryLabel = "I-5", distanceMeters = 400.0, durationSeconds = 17.0,
            shape = listOf(LatLon(44.079, -123.047), LatLon(44.0803, -123.0467), LatLon(44.081, -123.046)),
            maneuvers = listOf(m0, m1)
        )
        val osmData = RouteOsmLaneData(
            routeId = route.id,
            exitNodesByManeuverIndex = mapOf(1 to OsmExitNodeRecord(838289902L, 44.0803, -123.0467, ref = "195A"))
        )
        val enriched = RouteExtrasPipeline.enrich(
            route,
            osmData,
            advancedRoadDataReader = AdvancedRoadDataReader(packProvider = { emptyList() }, sqliteDriver = RobolectricSqliteTestDriver())
        )
        val out = enriched.maneuvers[1]
        assertNull(out.signpost)
        assertNull(ExitSignpostSafety.userVisibleSignpost(out))
        assertEquals(838289902L, out.osmExitNodeId)
        assertFalse(ExitSignpostSafety.safeFallbackInstructionEn(out).contains("195A"))
    }
}

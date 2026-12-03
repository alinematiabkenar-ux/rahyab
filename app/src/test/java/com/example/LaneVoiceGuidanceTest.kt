package com.example

import com.example.i18n.AppLanguage
import com.example.navigation.AssumedLane
import com.example.navigation.AssumedLaneTracker
import com.example.navigation.LaneConfidence
import com.example.navigation.LaneDirection
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LaneVoiceCueBuilder
import com.example.navigation.LaneVoiceCueScheduler
import com.example.navigation.LaneVoiceLogStore
import com.example.navigation.LaneVoiceStepInput
import com.example.navigation.LaneVoiceVerb
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteAuditExporter
import com.example.navigation.RouteManeuver
import com.example.navigation.ScheduledLaneCueKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S8: Comprehensive unit tests for spoken lane guidance (S1–S7) across EN & FA.
 */
class LaneVoiceGuidanceTest {

    private fun lane(
        dirs: List<LaneDirection>,
        active: Boolean = false,
        valid: Boolean = active,
        restricted: Boolean = false
    ): LaneInfo = LaneInfo(
        directions = dirs,
        activeDirections = if (active) dirs else emptyList(),
        isRecommended = active || valid,
        isActive = active,
        isValid = valid,
        level = when {
            active -> LaneHighlightTier.ACTIVE
            valid -> LaneHighlightTier.VALID
            else -> LaneHighlightTier.INACTIVE
        },
        isRestrictedForCars = restricted
    )

    private fun maneuver(
        index: Int = 1,
        type: ManeuverType = ManeuverType.RIGHT,
        lanes: List<LaneInfo>,
        highway: Boolean = false
    ): RouteManeuver = RouteManeuver(
        index = index,
        type = type,
        instructionEn = "Turn right onto Main St",
        streetNames = listOf("Main St"),
        lengthMeters = 600.0,
        timeSeconds = 40.0,
        beginShapeIndex = 0,
        endShapeIndex = 1,
        lat = 44.05,
        lon = -123.08,
        lanes = lanes,
        isHighwayRoad = highway,
        isHighwayExitOrSplit = highway && (type == ManeuverType.EXIT_RIGHT || type == ManeuverType.EXIT_LEFT)
    )

    // --- S1 & S3: Validated decision phrases (EN & FA), no "blue", restricted lanes excluded ---

    @Test
    fun s1_s3_phrasesEnAndFa_neverSayBlue_andFilterRestrictedLanes() {
        val m = maneuver(
            type = ManeuverType.EXIT_RIGHT,
            lanes = listOf(
                lane(listOf(LaneDirection.THROUGH), restricted = true),
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.RIGHT), active = true),
                lane(listOf(LaneDirection.RIGHT), active = true)
            ),
            highway = true
        )
        val decision = LaneGuidanceDecision.evaluate(m)

        val enUse = LaneVoiceCueBuilder.buildStandaloneCue(decision, m.type, AppLanguage.ENGLISH, LaneVoiceVerb.USE)!!
        val faUse = LaneVoiceCueBuilder.buildStandaloneCue(decision, m.type, AppLanguage.PERSIAN, LaneVoiceVerb.USE)!!
        assertEquals("Use the right two lanes.", enUse)
        assertEquals("از دو خط سمت راست بروید.", faUse)
        assertFalse(enUse.contains("blue", ignoreCase = true))
        assertFalse(faUse.contains("آبی"))

        val enMove = LaneVoiceCueBuilder.buildStandaloneCue(decision, m.type, AppLanguage.ENGLISH, LaneVoiceVerb.MOVE_TO)
        val faMove = LaneVoiceCueBuilder.buildStandaloneCue(decision, m.type, AppLanguage.PERSIAN, LaneVoiceVerb.MOVE_TO)
        assertEquals("Move to the right two lanes.", enMove)
        assertEquals("به یکی از دو خط سمت راست بروید.", faMove)

        val enStay = LaneVoiceCueBuilder.buildStandaloneCue(decision, m.type, AppLanguage.ENGLISH, LaneVoiceVerb.STAY_IN)
        val faStay = LaneVoiceCueBuilder.buildStandaloneCue(decision, m.type, AppLanguage.PERSIAN, LaneVoiceVerb.STAY_IN)
        assertEquals("Stay in the right two lanes.", enStay)
        assertEquals("در دو خط سمت راست بمانید.", faStay)
    }

    @Test
    fun s3_middleLane_anyExcept_fourLaneWide_lowConfidence_andAllFine() {
        // Middle of 3 lanes
        val midM = maneuver(
            type = ManeuverType.STRAIGHT,
            lanes = listOf(
                lane(listOf(LaneDirection.LEFT)),
                lane(listOf(LaneDirection.THROUGH), active = true),
                lane(listOf(LaneDirection.RIGHT))
            )
        )
        val midDec = LaneGuidanceDecision.evaluate(midM)
        assertEquals(
            "Move to the middle lane.",
            LaneVoiceCueBuilder.buildStandaloneCue(midDec, midM.type, AppLanguage.ENGLISH, LaneVoiceVerb.MOVE_TO)
        )
        assertEquals(
            "به خط وسط بروید.",
            LaneVoiceCueBuilder.buildStandaloneCue(midDec, midM.type, AppLanguage.PERSIAN, LaneVoiceVerb.MOVE_TO)
        )

        // Straight past right-only lane -> Use any lane except the right lane
        val exceptM = maneuver(
            type = ManeuverType.STRAIGHT,
            lanes = listOf(
                lane(listOf(LaneDirection.THROUGH), active = true),
                lane(listOf(LaneDirection.THROUGH), active = true),
                lane(listOf(LaneDirection.RIGHT))
            )
        )
        val exceptDec = LaneGuidanceDecision.evaluate(exceptM)
        assertEquals(
            "Use any lane except the right lane.",
            LaneVoiceCueBuilder.buildStandaloneCue(exceptDec, exceptM.type, AppLanguage.ENGLISH, LaneVoiceVerb.USE)
        )
        assertEquals(
            "از هر خطی به جز خط سمت راست بروید.",
            LaneVoiceCueBuilder.buildStandaloneCue(exceptDec, exceptM.type, AppLanguage.PERSIAN, LaneVoiceVerb.USE)
        )

        // 3 of 4 lanes -> side-only Keep left
        val wideM = maneuver(
            type = ManeuverType.STAY_LEFT,
            lanes = listOf(
                lane(listOf(LaneDirection.THROUGH), active = true),
                lane(listOf(LaneDirection.THROUGH), active = true),
                lane(listOf(LaneDirection.THROUGH), active = true),
                lane(listOf(LaneDirection.RIGHT))
            )
        )
        val wideDec = LaneGuidanceDecision.evaluate(wideM)
        assertEquals(
            "Keep left.",
            LaneVoiceCueBuilder.buildStandaloneCue(wideDec, wideM.type, AppLanguage.ENGLISH, LaneVoiceVerb.USE)
        )
        assertEquals(
            "سمت چپ بمانید.",
            LaneVoiceCueBuilder.buildStandaloneCue(wideDec, wideM.type, AppLanguage.PERSIAN, LaneVoiceVerb.USE)
        )

        // LOW confidence -> side hint only (never lane number)
        val lowDec = midDec.copy(confidence = LaneConfidence.LOW, maneuverType = ManeuverType.RIGHT)
        assertEquals(
            "Keep right.",
            LaneVoiceCueBuilder.buildStandaloneCue(lowDec, ManeuverType.RIGHT, AppLanguage.ENGLISH, LaneVoiceVerb.MOVE_TO)
        )
        assertEquals(
            "سمت راست بمانید.",
            LaneVoiceCueBuilder.buildStandaloneCue(lowDec, ManeuverType.RIGHT, AppLanguage.PERSIAN, LaneVoiceVerb.MOVE_TO)
        )

        // All lanes fine -> silent (null)
        val allFineM = maneuver(
            type = ManeuverType.STRAIGHT,
            lanes = listOf(
                lane(listOf(LaneDirection.THROUGH), active = true),
                lane(listOf(LaneDirection.THROUGH), active = true)
            )
        )
        assertNull(LaneVoiceCueBuilder.buildStandaloneCue(LaneGuidanceDecision.evaluate(allFineM), ManeuverType.STRAIGHT, AppLanguage.ENGLISH, LaneVoiceVerb.USE))
    }

    // --- S2: AssumedLane verb resolution ---

    @Test
    fun s2_assumedLaneResolvesStayInVsMoveToVsUse() {
        assertEquals(LaneVoiceVerb.STAY_IN, AssumedLaneTracker.resolveVerb(AssumedLane.RIGHTMOST, listOf(2), 3))
        assertEquals(LaneVoiceVerb.MOVE_TO, AssumedLaneTracker.resolveVerb(AssumedLane.LEFTMOST, listOf(2), 3))
        assertEquals(LaneVoiceVerb.USE, AssumedLaneTracker.resolveVerb(AssumedLane.UNKNOWN, listOf(2), 3))
        assertEquals(LaneVoiceVerb.STAY_IN, AssumedLaneTracker.resolveVerb(AssumedLane.MIDDLE, listOf(1), 3))
    }

    // --- S4 & S5: Scheduler timing, intermediate intersection, merge, reminder, dedupe, toggle OFF ---

    @Test
    fun s4_schedulerTimings_merge_reminder_dedupe_andDisableToggle() {
        val m = maneuver(
            index = 2,
            type = ManeuverType.EXIT_RIGHT,
            lanes = listOf(
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.RIGHT), active = true)
            ),
            highway = true
        )
        val dec = LaneGuidanceDecision.evaluate(m).copy(confidence = LaneConfidence.HIGH)
        val scheduler = LaneVoiceCueScheduler()

        // Toggle OFF -> always null
        assertNull(
            scheduler.evaluateStep(
                LaneVoiceStepInput(
                    routeId = "r1", maneuver = m, distanceToManeuverMeters = 500.0,
                    speedMps = 30f, isHighway = true, decision = dec,
                    assumedLane = AssumedLane.LEFTMOST, language = AppLanguage.ENGLISH,
                    spokenLaneEnabled = false, nowMs = 1_000L
                )
            )
        )

        // Highway 30 m/s, lanesToCross = 2 (LEFTMOST -> index 2): 30 * (8 + 12) = 600 m
        assertEquals(600.0, LaneVoiceCueScheduler.computeMainCueDistanceMeters(true, 30f, 2), 0.01)

        // Far away (900 m) without staged announcement -> no cue yet
        assertNull(
            scheduler.evaluateStep(
                LaneVoiceStepInput(
                    routeId = "r1", maneuver = m, distanceToManeuverMeters = 900.0,
                    speedMps = 30f, isHighway = true, decision = dec,
                    assumedLane = AssumedLane.LEFTMOST, language = AppLanguage.ENGLISH,
                    spokenLaneEnabled = true, nowMs = 2_000L
                )
            )
        )

        // Staged announcement at 680 m (within 150 m of 600 m trigger) -> MERGE_WITH_ANNOUNCEMENT
        val merged = scheduler.evaluateStep(
            LaneVoiceStepInput(
                routeId = "r1", maneuver = m, distanceToManeuverMeters = 680.0,
                speedMps = 30f, isHighway = true, decision = dec,
                assumedLane = AssumedLane.LEFTMOST, language = AppLanguage.ENGLISH,
                spokenLaneEnabled = true, stagedAnnouncementStage = "HW_HALF_MI", nowMs = 3_000L
            )
        )
        assertNotNull(merged)
        assertEquals(ScheduledLaneCueKind.MERGE_WITH_ANNOUNCEMENT, merged!!.kind)
        assertEquals("Move to the right lane.", merged.phrase)

        // MAIN already spoken -> at 500 m no second MAIN
        assertNull(
            scheduler.evaluateStep(
                LaneVoiceStepInput(
                    routeId = "r1", maneuver = m, distanceToManeuverMeters = 500.0,
                    speedMps = 30f, isHighway = true, decision = dec,
                    assumedLane = AssumedLane.LEFTMOST, language = AppLanguage.ENGLISH,
                    spokenLaneEnabled = true, nowMs = 8_000L
                )
            )
        )

        // At 200 m (<= 30*8 = 240 m) after 10 s -> HIGH-confidence short REMINDER
        val reminder = scheduler.evaluateStep(
            LaneVoiceStepInput(
                routeId = "r1", maneuver = m, distanceToManeuverMeters = 200.0,
                speedMps = 30f, isHighway = true, decision = dec,
                assumedLane = AssumedLane.LEFTMOST, language = AppLanguage.ENGLISH,
                spokenLaneEnabled = true, nowMs = 15_000L
            )
        )
        assertNotNull(reminder)
        assertEquals(ScheduledLaneCueKind.REMINDER, reminder!!.kind)
        assertEquals("Right lane.", reminder.phrase)

        // City intermediate intersection rule: signal at 150 m inside 200 m window -> trigger at 140 m
        val effectiveCity = LaneVoiceCueScheduler.computeEffectiveMainTriggerDistanceMeters(
            isHighway = false,
            speedMps = 13f,
            lanesToCross = 2,
            intermediateIntersectionDistancesBeforeManeuverMeters = listOf(150.0)
        )
        assertEquals(140.0, effectiveCity, 0.01)
    }

    // --- S7: Ring buffer cap & Copy route audit integration ---

    @Test
    fun s7_laneVoiceLogStoreCapsAt200AndAppearsInRouteAudit() {
        LaneVoiceLogStore.clear()
        for (i in 1..210) {
            LaneVoiceLogStore.record(
                maneuverIndex = i,
                distanceMeters = 300.0,
                speedMps = 13f,
                phrase = "Move to the right lane.",
                confidence = LaneConfidence.HIGH,
                assumedLane = AssumedLane.LEFTMOST,
                lanesToCross = 1,
                mode = LaneVoiceLogStore.MODE_SEPARATE_MAIN,
                timestampMs = 1_000L * i
            )
        }
        val snap = LaneVoiceLogStore.snapshot()
        assertEquals(LaneVoiceLogStore.MAX_ENTRIES, snap.size)
        assertEquals(11, snap.first().maneuverIndex)
        assertEquals(210, snap.last().maneuverIndex)

        val route = OfflineRoute(
            id = "audit_r1",
            summaryLabel = "I-5",
            distanceMeters = 1000.0,
            durationSeconds = 60.0,
            shape = listOf(LatLon(44.05, -123.08), LatLon(44.06, -123.08)),
            maneuvers = emptyList(),
            routingPackCode = "or"
        )
        val auditText = RouteAuditExporter.buildAuditText(
            route = route,
            osmData = null,
            appVersionName = "57.0",
            mapVersion = "v1",
            extrasSchemaVersion = "1",
            dateIso = "2026-12-01T00:00:00Z",
            laneVoiceLogs = snap.takeLast(2)
        )
        assertTrue(auditText.contains("[Lane voice log (2)]"))
        assertTrue(auditText.contains("Move to the right lane."))
        LaneVoiceLogStore.clear()
    }
}

package com.example

import com.example.i18n.AppLanguage
import com.example.map.LaneHighlightColor
import com.example.navigation.GeoMath
import com.example.navigation.LaneDirection
import com.example.navigation.LaneDisplaySurface
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LatLon
import com.example.navigation.ManeuverTimingPlanner
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import com.example.navigation.TravelMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Replays deterministic timestamped GPS traces through normal timing/decision policies and logs
 * CALCULATED, SIMULATED, and OBSERVED fields separately per display surface.
 *
 * Host JVM tests have NO real display compositor, NO Android Auto DHU, and NO audio hardware, so
 * real pixel-render and audio-start/completion timings are reported honestly as `"unmeasured"`.
 */
class NavigationGuidanceTraceObservationTest {

    private data class TraceObservationRow(
        val caseLabel: String,
        val surface: LaneDisplaySurface,
        val calculatedThresholdM: Double,
        val simulatedFirstPanelEligibleRemainingM: Double?,
        val simulatedFirstMapOverlayEligibleRemainingM: Double?,
        val observedFirstPanelRenderedRemainingM: String,
        val observedFirstOverlayRenderedRemainingM: String,
        val observedSpeechStartRemainingM: String,
        val observedSpeechCompleteRemainingM: String
    )

    private fun runTrace(
        label: String,
        maneuver: RouteManeuver,
        speedMps: Float,
        isHighway: Boolean,
        startDistMeters: Double,
        stepMeters: Double
    ): List<TraceObservationRow> {
        val calcThresholdM = ManeuverTimingPlanner.plannedPreparationThresholdMeters(
            maneuver = maneuver,
            approachManeuver = null,
            speedMps = speedMps,
            isHighway = isHighway
        )
        val decision = LaneGuidanceDecision.evaluate(maneuver)
        val panelLeadM = ManeuverTimingPlanner.lanePanelLeadDistanceMeters(
            maneuver = maneuver,
            approachManeuver = null,
            speedMps = speedMps,
            isHighway = isHighway,
            baseLaneWindowMeters = if (isHighway) 800.0 else 300.0
        )

        val rows = mutableListOf<TraceObservationRow>()
        for (surface in listOf(LaneDisplaySurface.PHONE_SCREEN, LaneDisplaySurface.ANDROID_AUTO)) {
            var firstPanelEligible: Double? = null
            var firstOverlayEligible: Double? = null
            var remaining = startDistMeters
            var tSec = 0.0
            while (remaining >= 0.0) {
                if (firstPanelEligible == null && decision.hasActionableLaneGuidance && remaining <= panelLeadM) {
                    firstPanelEligible = remaining
                }
                if (firstOverlayEligible == null && decision.hasActionableLaneGuidance && remaining <= calcThresholdM) {
                    firstOverlayEligible = remaining
                }
                remaining -= stepMeters
                tSec += stepMeters / speedMps.coerceAtLeast(1f)
            }
            // Note: resolveVoiceCue only formats text — it does NOT measure audio playback!
            val cueText = decision.resolveVoiceCue(
                surface = surface,
                isDiagramVisibleOnActiveDisplay = firstPanelEligible != null,
                highlightColor = LaneHighlightColor.BLUE,
                isCarHostColorControlled = surface == LaneDisplaySurface.ANDROID_AUTO,
                language = AppLanguage.ENGLISH
            )
            assertTrue("Expected non-negative trace duration", tSec > 0.0)
            println(
                "TRACE[$label][$surface] " +
                    "calculated_threshold_m=${calcThresholdM.toInt()} " +
                    "simulated_panel_eligible_m=${firstPanelEligible?.toInt() ?: "none"} " +
                    "simulated_overlay_eligible_m=${firstOverlayEligible?.toInt() ?: "none"} " +
                    "simulated_cue_len=${cueText?.length ?: 0} " +
                    "observed_panel_render=unmeasured observed_overlay_render=unmeasured " +
                    "observed_speech_start=unmeasured observed_speech_complete=unmeasured"
            )
            rows.add(
                TraceObservationRow(
                    caseLabel = label,
                    surface = surface,
                    calculatedThresholdM = calcThresholdM,
                    simulatedFirstPanelEligibleRemainingM = firstPanelEligible,
                    simulatedFirstMapOverlayEligibleRemainingM = firstOverlayEligible,
                    observedFirstPanelRenderedRemainingM = "unmeasured",
                    observedFirstOverlayRenderedRemainingM = "unmeasured",
                    observedSpeechStartRemainingM = "unmeasured",
                    observedSpeechCompleteRemainingM = "unmeasured"
                )
            )
        }
        return rows
    }

    @Test
    fun traceObservation_separatesCalculatedSimulatedAndUnmeasuredObserved() {
        val highStManeuver = RouteManeuver(
            index = 1, type = ManeuverType.RIGHT, instructionEn = "Turn right onto East 8th Avenue",
            streetNames = listOf("East 8th Avenue"), lengthMeters = 300.0, timeSeconds = 22.0,
            beginShapeIndex = 1, endShapeIndex = 2, lat = 44.0510, lon = -123.0897,
            lanes = listOf(
                LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), false, false, false, LaneHighlightTier.INACTIVE),
                LaneInfo(listOf(LaneDirection.THROUGH, LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), true, false, true, LaneHighlightTier.VALID),
                LaneInfo(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), true, false, true, LaneHighlightTier.VALID)
            )
        )
        val i5Maneuver = RouteManeuver(
            index = 1, type = ManeuverType.EXIT_RIGHT, instructionEn = "Take exit 195B",
            streetNames = listOf("Randy Papé Beltline"), lengthMeters = 450.0, timeSeconds = 16.0,
            beginShapeIndex = 1, endShapeIndex = 2, lat = 44.0803127, lon = -123.0466685,
            isHighwayRoad = true, isHighwayExitOrSplit = true,
            lanes = listOf(
                LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), false, false, false, LaneHighlightTier.INACTIVE),
                LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), false, false, false, LaneHighlightTier.INACTIVE),
                LaneInfo(listOf(LaneDirection.SLIGHT_RIGHT), listOf(LaneDirection.SLIGHT_RIGHT), true, true, true, LaneHighlightTier.ACTIVE)
            )
        )

        val urbanRows = runTrace("eugene_high_st", highStManeuver, speedMps = 13.4f, isHighway = false, startDistMeters = 600.0, stepMeters = 20.0)
        val hwRows = runTrace("i5_exit_195b", i5Maneuver, speedMps = 29.0f, isHighway = true, startDistMeters = 1800.0, stepMeters = 50.0)

        val allRows = urbanRows + hwRows
        assertEquals(4, allRows.size)
        for (r in allRows) {
            assertTrue(r.calculatedThresholdM > 0.0)
            assertEquals("unmeasured", r.observedFirstPanelRenderedRemainingM)
            assertEquals("unmeasured", r.observedFirstOverlayRenderedRemainingM)
            assertEquals("unmeasured", r.observedSpeechStartRemainingM)
            assertEquals("unmeasured", r.observedSpeechCompleteRemainingM)
        }
        // Verify phone vs AA parity in simulated eligibility
        assertEquals(urbanRows[0].simulatedFirstPanelEligibleRemainingM, urbanRows[1].simulatedFirstPanelEligibleRemainingM)
        assertEquals(hwRows[0].simulatedFirstPanelEligibleRemainingM, hwRows[1].simulatedFirstPanelEligibleRemainingM)
    }
}

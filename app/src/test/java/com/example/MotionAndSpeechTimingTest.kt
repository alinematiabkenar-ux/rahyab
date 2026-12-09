package com.example

import com.example.navigation.GeoMath
import com.example.navigation.GpsFix
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.MotionState
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp

/**
 * G3 & G4 unit tests: MotionState smoothing / bearing / latency lookahead and SpeechTimingEstimator.
 */
class MotionAndSpeechTimingTest {

    private fun buildStraightNorthRoute(lengthMeters: Double, stepMeters: Double = 50.0): OfflineRoute {
        val steps = (lengthMeters / stepMeters).toInt().coerceAtLeast(2)
        val pts = ArrayList<LatLon>(steps + 1)
        var cur = LatLon(44.05, -123.08)
        pts.add(cur)
        repeat(steps) {
            cur = GeoMath.destinationPoint(cur, 0.0, stepMeters)
            pts.add(cur)
        }
        return OfflineRoute(
            id = "straight_north",
            summaryLabel = "Straight North",
            distanceMeters = lengthMeters,
            durationSeconds = lengthMeters / 20.0,
            shape = pts,
            maneuvers = listOf(
                RouteManeuver(
                    index = 0,
                    type = ManeuverType.DEPART,
                    instructionEn = "Head north",
                    streetNames = listOf("Main St"),
                    lengthMeters = lengthMeters,
                    timeSeconds = lengthMeters / 20.0,
                    beginShapeIndex = 0,
                    endShapeIndex = steps,
                    lat = pts.first().lat,
                    lon = pts.first().lon
                )
            )
        )
    }

    @Test
    fun g3_motionState_emaSpeedSmoothingGapResetAccuracyIgnoreAndBearing() {
        val route = buildStraightNorthRoute(2_000.0)
        val idx = route.geoIndex
        val motion = MotionState()

        // 1. Seed at t = 10_000 ms, speed = 10 m/s
        val f0 = GpsFix(44.05, -123.08, bearing = 90f, speedMps = 10f, accuracyMeters = 5f, timestampMs = 10_000L, hasBearing = true)
        val s0 = motion.update(f0, rawProgressMeters = 100.0, routeBearingDegrees = 0f, geoIndex = idx, nowMs = 10_000L)
        assertEquals(10.0f, s0.smoothedSpeedMps, 0.01f)
        // Speed >= 3 m/s with valid GPS bearing uses GPS bearing (90 deg)
        assertEquals(90.0f, s0.bearingDegrees, 0.1f)
        // Lookahead with fixAge=0 is v * 0.35 s = 3.5 m
        assertEquals(3.5, s0.lookaheadMeters, 0.05)
        assertEquals(103.5, s0.compensatedProgressMeters, 0.05)

        // 2. Step jump to 30 m/s after 1 s: EMA with tau = 2.5 s -> 10 + (1 - exp(-1/2.5)) * 20
        val expectedAfter1s = (10.0 + (1.0 - exp(-1.0 / 2.5)) * 20.0).toFloat()
        val f1 = GpsFix(44.05, -123.08, bearing = 12f, speedMps = 30f, accuracyMeters = 6f, timestampMs = 11_000L, hasBearing = true)
        val s1 = motion.update(f1, rawProgressMeters = 120.0, routeBearingDegrees = 0f, geoIndex = idx, nowMs = 11_000L)
        assertEquals(expectedAfter1s, s1.smoothedSpeedMps, 0.02f)

        // 3. Poor accuracy (> 50 m) fix must be ignored for speed smoothing
        val fBad = GpsFix(44.05, -123.08, bearing = 180f, speedMps = 60f, accuracyMeters = 55f, timestampMs = 12_000L, hasBearing = true)
        val sBad = motion.update(fBad, rawProgressMeters = 135.0, routeBearingDegrees = 5f, geoIndex = idx, nowMs = 12_000L)
        assertTrue(sBad.wasFixIgnoredForAccuracy)
        assertEquals(expectedAfter1s, sBad.smoothedSpeedMps, 0.02f)
        assertEquals(5.0f, sBad.bearingDegrees, 0.1f) // falls back to route bearing

        // 4. Gap > 5 s resets smoother directly to new speed (2 m/s) -> bearing switches to route bearing (< 3 m/s)
        val fAfterGap = GpsFix(44.05, -123.08, bearing = 210f, speedMps = 2.0f, accuracyMeters = 4f, timestampMs = 20_000L, hasBearing = true)
        val sAfterGap = motion.update(fAfterGap, rawProgressMeters = 200.0, routeBearingDegrees = 7f, geoIndex = idx, nowMs = 20_000L)
        assertFalse(sAfterGap.wasFixIgnoredForAccuracy)
        assertEquals(2.0f, sAfterGap.smoothedSpeedMps, 0.01f)
        assertEquals(7.0f, sAfterGap.bearingDegrees, 0.1f) // smoothed speed < 3 m/s -> route bearing

        // 5. Latency lookahead caps at 2.0 s: fixAge = 2.5 s + 0.35 s -> capped at 2.0 s * 30 m/s = 60 m
        val fFast = GpsFix(44.05, -123.08, bearing = 0f, speedMps = 30f, accuracyMeters = 4f, timestampMs = 30_000L, hasBearing = true)
        val sFast = motion.update(fFast, rawProgressMeters = 500.0, routeBearingDegrees = 0f, geoIndex = idx, nowMs = 32_500L)
        assertEquals(2.0, sFast.lookaheadSeconds, 0.001)
        assertEquals(60.0, sFast.lookaheadMeters, 0.1)
        assertEquals(560.0, sFast.compensatedProgressMeters, 0.1)
        assertEquals(1440.0, sFast.compensatedDistanceToVertex(idx, route.shape.lastIndex), 0.5)
    }

    @Test
    fun g4_speechTimingEstimator_emaStartDistRoundingAndWideningShortForm() {
        com.example.navigation.SpeechTimingEstimator.reset()
        com.example.navigation.LaneVoiceLogStore.clear()

        // Defaults: latency = 0.6 s, EN = 2.6 wps, FA = 2.2 wps
        assertEquals(0.6, com.example.navigation.SpeechTimingEstimator.getStartLatencySeconds(com.example.i18n.AppLanguage.ENGLISH), 1e-6)
        assertEquals(2.6, com.example.navigation.SpeechTimingEstimator.getWordsPerSecond(com.example.i18n.AppLanguage.ENGLISH), 1e-6)
        assertEquals(2.2, com.example.navigation.SpeechTimingEstimator.getWordsPerSecond(com.example.i18n.AppLanguage.PERSIAN), 1e-6)

        // Start distance formula at 13 m/s (city) and 30 m/s (highway)
        val finalCity13 = com.example.navigation.ManeuverTimingPlanner.computeFinalTurnDistanceMeters(13f, isHighway = false)
        val finalHwy30 = com.example.navigation.ManeuverTimingPlanner.computeFinalTurnDistanceMeters(30f, isHighway = true)
        // Old city 13 m/s = max(65, 71.5) = 71.5 m -> with 0.6 s latency = 79.3 m (>= action + v*(0.6+1.92+2.0) = 58.8 m)
        assertEquals(79.3, finalCity13, 0.5)
        // Old hwy 30 m/s = max(140, 195) = 195.0 m -> with 0.6 s latency = 213.0 m (>= action + v*(0.6+1.92+2.0) = 135.7 m)
        assertEquals(213.0, finalHwy30, 0.5)

        // When targetDist is small (e.g. 50 m) and phrase is long (10 words -> 3.85 s) at 30 m/s:
        // actionDist(0) + 30*(0.6 + 3.85 + 2.0) = 193.4 m dominates targetDist + 30*0.6 = 68 m
        val longStart = com.example.navigation.SpeechTimingEstimator.computeScheduledStartDistanceMeters(
            targetDistMeters = 50.0,
            actionDistMeters = 0.0,
            speedMps = 30f,
            phrase = "In three hundred feet use the middle lane to continue",
            language = com.example.i18n.AppLanguage.ENGLISH
        )
        assertTrue("Expected finish-before-action constraint (~193 m), got $longStart", longStart > 185.0 && longStart < 205.0)

        // EMA update for engine + language
        val lat1 = com.example.navigation.SpeechTimingEstimator.recordUtteranceStarted("com.google.android.tts", com.example.i18n.AppLanguage.ENGLISH, 1.0)
        assertEquals(0.7, lat1, 0.01) // 0.6*0.75 + 1.0*0.25
        val wps1 = com.example.navigation.SpeechTimingEstimator.recordUtteranceCompleted("com.google.android.tts", com.example.i18n.AppLanguage.PERSIAN, "به خط وسط بروید", 2.0)
        assertEquals(2.15, wps1, 0.02) // 4 words / 2.0 s = 2.0 wps -> 2.2*0.75 + 2.0*0.25 = 2.15

        // Nice spoken distance rounding (imperial & metric)
        assertEquals(300.0 * 0.3048, com.example.navigation.SpeechTimingEstimator.roundSpokenDistanceMeters(95.0, com.example.i18n.DistanceUnit.IMPERIAL), 0.1)
        assertEquals(500.0 * 0.3048, com.example.navigation.SpeechTimingEstimator.roundSpokenDistanceMeters(155.0, com.example.i18n.DistanceUnit.IMPERIAL), 0.1)
        assertEquals(0.25 * 1609.344, com.example.navigation.SpeechTimingEstimator.roundSpokenDistanceMeters(410.0, com.example.i18n.DistanceUnit.IMPERIAL), 0.5)
        assertEquals(100.0, com.example.navigation.SpeechTimingEstimator.roundSpokenDistanceMeters(110.0, com.example.i18n.DistanceUnit.METRIC), 0.1)
        assertEquals(200.0, com.example.navigation.SpeechTimingEstimator.roundSpokenDistanceMeters(195.0, com.example.i18n.DistanceUnit.METRIC), 0.1)

        // City widening cue: at 100 m + v*latency before widening (13 m/s) -> full phrase fits;
        // if late (only 35 m before widening at 13 m/s -> 2.7 s < 0.6 + ~4.6 s), uses short form first!
        com.example.navigation.SpeechTimingEstimator.reset()
        val middleManeuver = RouteManeuver(
            index = 2,
            type = ManeuverType.STRAIGHT,
            instructionEn = "Continue straight",
            streetNames = listOf("Main St"),
            lengthMeters = 300.0,
            timeSeconds = 20.0,
            beginShapeIndex = 10,
            endShapeIndex = 12,
            lat = 44.05,
            lon = -123.08,
            lanes = listOf(
                com.example.navigation.LaneInfo(
                    directions = listOf(com.example.navigation.LaneDirection.LEFT),
                    activeDirections = emptyList(), isValid = false, isActive = false, isRecommended = false
                ),
                com.example.navigation.LaneInfo(
                    directions = listOf(com.example.navigation.LaneDirection.THROUGH),
                    activeDirections = listOf(com.example.navigation.LaneDirection.THROUGH),
                    isValid = true, isActive = true, isRecommended = true
                ),
                com.example.navigation.LaneInfo(
                    directions = listOf(com.example.navigation.LaneDirection.RIGHT),
                    activeDirections = emptyList(), isValid = false, isActive = false, isRecommended = false
                )
            ),
            laneSource = com.example.navigation.LaneSource.DIRECT
        )
        val middleDecision = com.example.navigation.LaneGuidanceDecision.evaluate(middleManeuver)
        val profile = com.example.navigation.LaneSectionProfile(
            maneuverIndex = 2,
            status = com.example.navigation.LaneWideningStatus.WIDENS,
            targetLaneCount = 3,
            previousSectionCount = 2,
            wideningShapeIndex = 10,
            wideningDistanceBeforeManeuverMeters = 150.0,
            addedSide = com.example.navigation.AddedLaneSide.RIGHT
        )
        val fullCue = com.example.navigation.LaneWideningVoiceHelper.buildWideningCue(
            profile = profile,
            decision = middleDecision,
            maneuverType = ManeuverType.STRAIGHT,
            distanceToWideningMeters = 107.8, // 100 m + 13 * 0.6 s
            isHighway = false,
            hasAddedExitLane = false,
            unit = com.example.i18n.DistanceUnit.IMPERIAL,
            language = com.example.i18n.AppLanguage.ENGLISH,
            speedMps = 13f
        )
        assertEquals("In 300 feet the road becomes three lanes. Move to the middle lane.", fullCue)

        val shortFallbackEn = com.example.navigation.LaneWideningVoiceHelper.buildWideningCue(
            profile = profile,
            decision = middleDecision,
            maneuverType = ManeuverType.STRAIGHT,
            distanceToWideningMeters = 35.0,
            isHighway = false,
            hasAddedExitLane = false,
            unit = com.example.i18n.DistanceUnit.IMPERIAL,
            language = com.example.i18n.AppLanguage.ENGLISH,
            speedMps = 13f
        )
        assertEquals("Middle lane ahead.", shortFallbackEn)

        val shortFallbackFa = com.example.navigation.LaneWideningVoiceHelper.buildWideningCue(
            profile = profile,
            decision = middleDecision,
            maneuverType = ManeuverType.STRAIGHT,
            distanceToWideningMeters = 35.0,
            isHighway = false,
            hasAddedExitLane = false,
            unit = com.example.i18n.DistanceUnit.IMPERIAL,
            language = com.example.i18n.AppLanguage.PERSIAN,
            speedMps = 13f
        )
        assertEquals("خط وسط.", shortFallbackFa)

        // LaneVoiceLogStore records planned start, actual start, latency, and duration
        com.example.navigation.LaneVoiceLogStore.record(
            maneuverIndex = 2,
            distanceMeters = 257.8,
            speedMps = 13f,
            phrase = fullCue!!,
            confidence = com.example.navigation.LaneConfidence.HIGH,
            assumedLane = com.example.navigation.AssumedLane.RIGHTMOST,
            lanesToCross = 1,
            mode = com.example.navigation.LaneVoiceLogStore.MODE_SEPARATE_MAIN,
            plannedStartDistanceMeters = 257.8
        )
        com.example.navigation.LaneVoiceLogStore.updateLatestTimingForManeuver(
            maneuverIndex = 2,
            speechLatencySec = 0.6,
            speechDurationSec = 4.2
        )
        val entry = com.example.navigation.LaneVoiceLogStore.snapshot().single()
        assertEquals(257.8, entry.plannedStartDistanceMeters ?: 0.0, 0.1)
        assertEquals(250.0, entry.actualStartDistanceMeters ?: 0.0, 0.2)
        assertEquals(0.6, entry.speechLatencySec ?: 0.0, 0.01)
        assertEquals(4.2, entry.speechDurationSec ?: 0.0, 0.01)
        assertTrue(entry.formatCompact().contains("timing(plan=258m,actual=250m,lat=0.60s,dur=4.20s)"))
    }
}

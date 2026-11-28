package com.example

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.navigation.ActiveNavigationState
import com.example.navigation.CloseTurnVoicePolicy
import com.example.navigation.GpsFix
import com.example.navigation.LaneDirection
import com.example.navigation.LaneInfo
import com.example.navigation.LatLon
import com.example.navigation.ManeuverTimingPlanner
import com.example.navigation.ManeuverType
import com.example.navigation.NavigationSessionController
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import com.example.navigation.SpeechLifecycleState
import com.example.navigation.SpeechTraceRecord
import com.example.navigation.TtsEngineDriver
import com.example.navigation.TtsUtteranceCallbacks
import com.example.navigation.VoiceGuidanceManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.math.PI
import kotlin.math.cos

/**
 * Verifies short spoken directions for closely spaced left and right turns (connecting route
 * segment <= 100 m from the preceding turn):
 * 1. Persian route replay: Right onto Main Street -> Left after 60 m ("به چپ بپیچید") ->
 *    Right after 100 m ("به راست بپیچید") -> Left onto Oak Street after 101 m (complete Persian
 *    left-turn instruction containing "Oak Street"). Verifies every cue starts and finishes
 *    before its maneuver, with zero duplicates, while visual maneuver metadata remains intact.
 * 2. English route replay ("Turn left", "Turn right", full "Oak Street") and alternating turns.
 * 3. Long approach (> 100 m or no preceding turn) starting just 40 m before the turn still
 *    speaks full wording with street name (connecting segment governs wording, not live distance).
 * 4. Highway exits unchanged, stale/reroute cancellation, and Phone/Android Auto shared policy.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class CloseTurnShortVoiceGuidanceTest {

    // Exact Earth radius matching OfflinePlaceSearchEngine.haversineMeters (6_371_000.0 m)
    private val latDegPerMeter = 180.0 / (PI * 6_371_000.0)

    private fun lonDegPerMeter(latDeg: Double): Double =
        180.0 / (PI * 6_371_000.0 * cos(Math.toRadians(latDeg)))

    private data class ScheduledUtterance(
        val utteranceId: String,
        val text: String,
        val startAtMs: Long,
        val doneAtMs: Long,
        val callbacks: TtsUtteranceCallbacks,
        var started: Boolean = false
    )

    private class TimedSimulatedTtsDriver(
        private val nowMs: () -> Long
    ) : TtsEngineDriver {
        override var isReady: Boolean = true
        private var active: ScheduledUtterance? = null
        val deliveredSegments = mutableListOf<String>()

        override val isSpeaking: Boolean get() = active != null

        override fun speakSegment(
            text: String,
            isEnglish: Boolean,
            useFallbackEngine: Boolean,
            utteranceId: String,
            callbacks: TtsUtteranceCallbacks
        ): Boolean {
            val t = nowMs()
            val durationMs = (text.length * 35L).coerceIn(420L, 2_600L)
            active = ScheduledUtterance(
                utteranceId = utteranceId,
                text = text,
                startAtMs = t + 20L,
                doneAtMs = t + 20L + durationMs,
                callbacks = callbacks
            )
            return true
        }

        override fun stopAll() {
            val prev = active ?: return
            active = null
            prev.callbacks.onStop(prev.utteranceId, true)
        }

        fun advanceTo(targetMs: Long) {
            var guard = 0
            while (guard++ < 16) {
                val cur = active ?: break
                if (!cur.started && targetMs >= cur.startAtMs) {
                    cur.started = true
                    deliveredSegments.add(cur.text)
                    cur.callbacks.onStart(cur.utteranceId)
                }
                val stillCur = active ?: break
                if (stillCur === cur && cur.started && targetMs >= cur.doneAtMs) {
                    active = null
                    cur.callbacks.onDone(cur.utteranceId)
                } else {
                    break
                }
            }
        }
    }

    /**
     * Builds the exact multi-turn route requested:
     * - M0: DEPART north on Willamette Street (300 m)
     * - M1: RIGHT east onto Main Street (connecting distance to M2 = 60.0 m)
     * - M2: LEFT north onto Cedar Avenue (connecting distance to M3 = 100.0 m)
     * - M3: RIGHT east onto Pine Street (connecting distance to M4 = 101.0 m)
     * - M4: LEFT north onto Oak Street (260 m to arrival)
     * - M5: ARRIVE at Oak Street
     */
    private fun buildCloseTurnSequenceRoute(
        id: String,
        seg1To2Meters: Int = 60,
        seg2To3Meters: Int = 100,
        seg3To4Meters: Int = 101
    ): Pair<OfflineRoute, Map<Int, Double>> {
        val points = mutableListOf<LatLon>()
        var curLat = 44.0500
        var curLon = -123.0900
        points.add(LatLon(curLat, curLon))

        fun appendSegment(meters: Int, dNorth: Double, dEast: Double): Int {
            repeat(meters) {
                curLat += dNorth * latDegPerMeter
                curLon += dEast * lonDegPerMeter(curLat)
                points.add(LatLon(curLat, curLon))
            }
            return points.lastIndex
        }

        val m0Start = 0
        val m1Start = appendSegment(300, 1.0, 0.0)
        val m2Start = appendSegment(seg1To2Meters, 0.0, 1.0)
        val m3Start = appendSegment(seg2To3Meters, 1.0, 0.0)
        val m4Start = appendSegment(seg3To4Meters, 0.0, 1.0)
        val m5Start = appendSegment(260, 1.0, 0.0)

        val leftLanes = listOf(
            LaneInfo(directions = listOf(LaneDirection.LEFT), activeDirections = listOf(LaneDirection.LEFT), isRecommended = true),
            LaneInfo(directions = listOf(LaneDirection.THROUGH), activeDirections = emptyList(), isRecommended = false)
        )
        val rightLanes = listOf(
            LaneInfo(directions = listOf(LaneDirection.THROUGH), activeDirections = emptyList(), isRecommended = false),
            LaneInfo(directions = listOf(LaneDirection.RIGHT), activeDirections = listOf(LaneDirection.RIGHT), isRecommended = true)
        )

        val maneuvers = listOf(
            RouteManeuver(0, ManeuverType.DEPART, "Head north on Willamette Street", listOf("Willamette Street"), 300.0, 30.0, m0Start, m1Start, points[m0Start].lat, points[m0Start].lon),
            RouteManeuver(1, ManeuverType.RIGHT, "Turn right onto Main Street", listOf("Main Street"), seg1To2Meters.toDouble(), 6.0, m1Start, m2Start, points[m1Start].lat, points[m1Start].lon, lanes = rightLanes),
            RouteManeuver(2, ManeuverType.LEFT, "Turn left onto Cedar Avenue", listOf("Cedar Avenue"), seg2To3Meters.toDouble(), 10.0, m2Start, m3Start, points[m2Start].lat, points[m2Start].lon, lanes = leftLanes),
            RouteManeuver(3, ManeuverType.RIGHT, "Turn right onto Pine Street", listOf("Pine Street"), seg3To4Meters.toDouble(), 10.1, m3Start, m4Start, points[m3Start].lat, points[m3Start].lon, lanes = rightLanes),
            RouteManeuver(4, ManeuverType.LEFT, "Turn left onto Oak Street", listOf("Oak Street"), 260.0, 26.0, m4Start, m5Start, points[m4Start].lat, points[m4Start].lon, lanes = leftLanes),
            RouteManeuver(5, ManeuverType.ARRIVE, "Arrive at Oak Street", listOf("Oak Street"), 0.0, 0.0, m5Start, m5Start, points[m5Start].lat, points[m5Start].lon)
        )

        val totalMeters = 300.0 + seg1To2Meters + seg2To3Meters + seg3To4Meters + 260.0
        val route = OfflineRoute(
            id = id,
            summaryLabel = "Close Turn Replay Route",
            distanceMeters = totalMeters,
            durationSeconds = totalMeters / 10.0,
            shape = points,
            maneuvers = maneuvers
        )
        val maneuverCumMeters = mapOf(
            1 to 300.0,
            2 to 300.0 + seg1To2Meters,
            3 to 300.0 + seg1To2Meters + seg2To3Meters,
            4 to 300.0 + seg1To2Meters + seg2To3Meters + seg3To4Meters
        )
        return route to maneuverCumMeters
    }

    private data class ReplayResult(
        val spokenManeuverTraces: List<SpeechTraceRecord>,
        val maneuverReachedAtMs: Map<Int, Long>,
        val route: OfflineRoute
    )

    private fun replayRouteThroughProductionPipeline(
        route: OfflineRoute,
        maneuverCumMeters: Map<Int, Double>,
        language: AppLanguage,
        unit: DistanceUnit = DistanceUnit.METRIC,
        startProgressMeters: Double = 0.0,
        speedMps: Float = 8.0f
    ): ReplayResult {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var simTimeMs = 1_000L
        val driver = TimedSimulatedTtsDriver(nowMs = { simTimeMs })
        val voiceManager = VoiceGuidanceManager(context = context, clockMs = { simTimeMs })
        voiceManager.setTestEngineDriver(driver)
        voiceManager.setLanguage(language)

        val controller = NavigationSessionController()
        voiceManager.onStageNotConsumed = { routeId, maneuverIndex, stage ->
            controller.releaseUnspokenStage(routeId, maneuverIndex, stage)
        }

        val terminalTraces = mutableListOf<SpeechTraceRecord>()
        voiceManager.setTraceSink { rec ->
            if (rec.finalState.isTerminal && rec.maneuverIndex != null && rec.maneuverIndex in 1..4) {
                terminalTraces.add(rec)
            }
        }

        var navState = ActiveNavigationState(isNavigating = true, route = route, isSimulatingDrive = true)
        val maneuverReachedAtMs = mutableMapOf<Int, Long>()
        val maxIdx = route.shape.lastIndex
        var progress = startProgressMeters
        val tickMs = 250L
        val stepMeters = speedMps * (tickMs / 1000.0)

        while (progress <= maxIdx - 10) {
            val shapeIdx = progress.toInt().coerceIn(0, maxIdx)
            val pt = route.shape[shapeIdx]
            val nextPt = route.shape[(shapeIdx + 1).coerceAtMost(maxIdx)]
            val heading = when {
                nextPt.lat > pt.lat + 1e-9 -> 0f
                nextPt.lon > pt.lon + 1e-9 -> 90f
                nextPt.lat < pt.lat - 1e-9 -> 180f
                else -> 270f
            }

            maneuverCumMeters.forEach { (mIdx, mMeters) ->
                if (mIdx !in maneuverReachedAtMs && progress >= mMeters) {
                    maneuverReachedAtMs[mIdx] = simTimeMs
                }
            }

            val update = controller.processGpsFix(
                currentState = navState,
                fix = GpsFix(pt.lat, pt.lon, speedMps = speedMps, bearing = heading, accuracyMeters = 4f, timestampMs = simTimeMs),
                dbHazards = emptyList(),
                userReports = emptyList(),
                unit = unit,
                language = language,
                speedAudioEnabled = false,
                nowMs = simTimeMs
            )
            navState = update.state

            update.maneuverToSpeak?.let { (maneuver, stage) ->
                val activeRoute = navState.route
                val useShortCloseTurn = CloseTurnVoicePolicy.shouldUseShortTurnCue(
                    route = activeRoute,
                    maneuver = maneuver,
                    hintIdx = navState.currentManeuverIndex
                )
                val nextManeuver = CloseTurnVoicePolicy.filterSpokenFollowUpManeuver(
                    route = activeRoute,
                    currentManeuver = maneuver,
                    currentHintIdx = navState.currentManeuverIndex,
                    candidateFollowUp = ManeuverTimingPlanner.findBackToBackFollowUp(
                        route = activeRoute,
                        upcomingManeuverIdx = navState.currentManeuverIndex,
                        speedMps = speedMps
                    )
                )
                voiceManager.speakManeuver(
                    maneuver = maneuver,
                    distanceMeters = navState.distanceToNextManeuverMeters,
                    unit = unit,
                    language = language,
                    announcementStage = stage,
                    includeLaneGuidance = !useShortCloseTurn,
                    nextManeuver = nextManeuver,
                    laneDecision = if (useShortCloseTurn) null else navState.laneDecision,
                    routeId = activeRoute?.id,
                    useShortCloseTurn = useShortCloseTurn,
                    isStillValid = {
                        navState.isNavigating && navState.route?.id == activeRoute?.id && navState.currentManeuver?.index == maneuver.index
                    }
                )
            }

            // Advance simulated TTS playback in fine steps inside this GPS tick
            val nextTick = simTimeMs + tickMs
            var t = simTimeMs + 50L
            while (t <= nextTick) {
                simTimeMs = t
                driver.advanceTo(simTimeMs)
                shadowOf(Looper.getMainLooper()).idle()
                t += 50L
            }
            simTimeMs = nextTick
            driver.advanceTo(simTimeMs)
            progress += stepMeters
        }

        // Drain any remaining utterance callbacks
        repeat(60) {
            simTimeMs += 50L
            driver.advanceTo(simTimeMs)
            shadowOf(Looper.getMainLooper()).idle()
        }

        voiceManager.shutdown()
        return ReplayResult(terminalTraces, maneuverReachedAtMs, route)
    }

    @Test
    fun persianRouteReplay_60m_100m_101m_producesExactShortThenFullOakStreetAndCompletesBeforeEachManeuver() {
        val (route, maneuverMeters) = buildCloseTurnSequenceRoute(
            id = "close_turn_persian_replay",
            seg1To2Meters = 60,
            seg2To3Meters = 100,
            seg3To4Meters = 101
        )

        val distM2 = CloseTurnVoicePolicy.connectingSegmentLengthMeters(route, 2)!!
        val distM3 = CloseTurnVoicePolicy.connectingSegmentLengthMeters(route, 3)!!
        val distM4 = CloseTurnVoicePolicy.connectingSegmentLengthMeters(route, 4)!!
        assertEquals(60.0, distM2, 0.25)
        assertEquals(100.0, distM3, 0.25)
        assertEquals(101.0, distM4, 0.25)

        assertFalse("M1 has no preceding turn -> full cue", CloseTurnVoicePolicy.shouldUseShortTurnCue(route, 1))
        assertTrue("M2 (60 m <= 100 m) -> short cue", CloseTurnVoicePolicy.shouldUseShortTurnCue(route, 2))
        assertTrue("M3 (100 m <= 100 m) -> short cue", CloseTurnVoicePolicy.shouldUseShortTurnCue(route, 3))
        assertFalse("M4 (101 m > 100 m) -> full cue", CloseTurnVoicePolicy.shouldUseShortTurnCue(route, 4))

        // Follow-up policy must omit M2 from M1's speech because M2 qualifies for its own short cue
        assertNull(
            "findBackToBackFollowUp must omit 60 m close-turn follow-up M2",
            ManeuverTimingPlanner.findBackToBackFollowUp(route, 1, 8.0f)
        )
        assertNull(
            "filterSpokenFollowUpManeuver must omit M2 when M2 qualifies for a short cue",
            CloseTurnVoicePolicy.filterSpokenFollowUpManeuver(route, route.maneuvers[1], 1, route.maneuvers[2])
        )
        // Contrast: when follow-up is 130 m (> 100 m), follow-up preview remains allowed
        val (wideFollowUpRoute, _) = buildCloseTurnSequenceRoute("wide_followup_check", seg1To2Meters = 130)
        assertNotNull(
            "Follow-up > 100 m (130 m) may still be previewed",
            CloseTurnVoicePolicy.filterSpokenFollowUpManeuver(wideFollowUpRoute, wideFollowUpRoute.maneuvers[1], 1, wideFollowUpRoute.maneuvers[2])
        )

        val replay = replayRouteThroughProductionPipeline(
            route = route,
            maneuverCumMeters = maneuverMeters,
            language = AppLanguage.PERSIAN,
            unit = DistanceUnit.METRIC
        )

        val traces = replay.spokenManeuverTraces
        println("PERSIAN_CLOSE_TURN_REPLAY_TRACES:")
        traces.forEach { tr ->
            val reachedAt = replay.maneuverReachedAtMs[tr.maneuverIndex]
            println(
                "  M${tr.maneuverIndex} [${tr.stage}] state=${tr.finalState} " +
                    "startedAt=${tr.startedAtMs}ms finishedAt=${tr.finishedAtMs}ms " +
                    "reachedManeuverAt=${reachedAt}ms text=\"${tr.intendedText}\""
            )
        }

        // Assert PRECEDING maneuver (M1, Main Street): keeps full Main Street instruction across advance & final stages,
        // and NONE of its spoken stages mention Cedar Avenue or the following left turn.
        val m1Traces = traces.filter { it.maneuverIndex == 1 }
        assertTrue("M1 (Main Street) must emit advance and final instructions, got ${m1Traces.size}", m1Traces.size >= 2)
        m1Traces.forEach { tr ->
            assertEquals("M1 [${tr.stage}] must complete cleanly", SpeechLifecycleState.COMPLETED, tr.finalState)
            assertTrue("M1 [${tr.stage}] must keep Main Street, got: ${tr.intendedText}", tr.intendedText.contains("Main Street"))
            assertTrue("M1 [${tr.stage}] must keep right turn direction, got: ${tr.intendedText}", tr.intendedText.contains("راست"))
            assertFalse("M1 [${tr.stage}] must NOT mention Cedar Avenue: ${tr.intendedText}", tr.intendedText.contains("Cedar", ignoreCase = true))
            assertFalse("M1 [${tr.stage}] must NOT announce following left turn: ${tr.intendedText}", tr.intendedText.contains("چپ"))
            assertFalse("M1 [${tr.stage}] must NOT include back-to-back follow-up clause: ${tr.intendedText}", tr.intendedText.contains("سپس") || tr.intendedText.contains("بلافاصله"))
        }

        val m2Traces = traces.filter { it.maneuverIndex == 2 }
        val m3Traces = traces.filter { it.maneuverIndex == 3 }
        val m4Traces = traces.filter { it.maneuverIndex == 4 }
        assertEquals("M2 (60 m) must be spoken exactly once", 1, m2Traces.size)
        assertEquals("M3 (100 m) must be spoken exactly once", 1, m3Traces.size)
        assertEquals("M4 (101 m) must be spoken once with full Oak Street wording", 1, m4Traces.size)

        val lastThree = traces.takeLast(3)
        assertEquals("به چپ بپیچید", lastThree[0].intendedText)
        assertEquals("به راست بپیچید", lastThree[1].intendedText)
        assertTrue(
            "Third instruction (101 m -> Oak Street) must be full Persian left-turn containing Oak Street, got: ${lastThree[2].intendedText}",
            lastThree[2].intendedText.contains("Oak Street") && lastThree[2].intendedText.contains("به چپ بپیچید")
        )
        assertFalse("M2 short cue must omit street name", lastThree[0].intendedText.contains("Cedar"))
        assertFalse("M3 short cue must omit street name", lastThree[1].intendedText.contains("Pine"))

        // On-screen visual maneuver details remain preserved for M1, M2, M3, M4
        assertEquals(listOf("Main Street"), route.maneuvers[1].streetNames)
        assertEquals(listOf("Cedar Avenue"), route.maneuvers[2].streetNames)
        assertTrue(route.maneuvers[2].lanes.isNotEmpty())
        assertEquals(listOf("Pine Street"), route.maneuvers[3].streetNames)
        assertTrue(route.maneuvers[3].lanes.isNotEmpty())
        assertEquals(listOf("Oak Street"), route.maneuvers[4].streetNames)

        // Every one of M1..M4 cues started AND finished BEFORE the vehicle reached its maneuver
        traces.forEach { tr ->
            val reachedAt = replay.maneuverReachedAtMs[tr.maneuverIndex]
            assertNotNull("Expected passage time for M${tr.maneuverIndex}", reachedAt)
            val passageMs = reachedAt!!
            assertEquals("M${tr.maneuverIndex} must complete playback", SpeechLifecycleState.COMPLETED, tr.finalState)
            assertEquals("All segments must finish for M${tr.maneuverIndex}", tr.segmentCount, tr.completedSegments)
            assertTrue("M${tr.maneuverIndex} must start before maneuver", tr.startedAtMs > 0L && tr.startedAtMs < passageMs)
            assertTrue(
                "M${tr.maneuverIndex} must finish before maneuver (done=${tr.finishedAtMs}, reached=$passageMs)",
                tr.finishedAtMs > 0L && tr.finishedAtMs < passageMs
            )
        }
    }

    @Test
    fun englishShortCloseTurnsAndAlternatingSequence() {
        val (route, maneuverMeters) = buildCloseTurnSequenceRoute(
            id = "close_turn_english_replay",
            seg1To2Meters = 60,
            seg2To3Meters = 100,
            seg3To4Meters = 101
        )

        val replay = replayRouteThroughProductionPipeline(
            route = route,
            maneuverCumMeters = maneuverMeters,
            language = AppLanguage.ENGLISH,
            unit = DistanceUnit.METRIC
        )
        val traces = replay.spokenManeuverTraces
        println("ENGLISH_CLOSE_TURN_REPLAY_TRACES:")
        traces.forEach { tr ->
            val reachedAt = replay.maneuverReachedAtMs[tr.maneuverIndex]
            println(
                "  M${tr.maneuverIndex} [${tr.stage}] state=${tr.finalState} " +
                    "startedAt=${tr.startedAtMs}ms finishedAt=${tr.finishedAtMs}ms " +
                    "reachedManeuverAt=${reachedAt}ms text=\"${tr.intendedText}\""
            )
        }

        // Assert PRECEDING maneuver (M1, Main Street) in English omits Cedar Avenue and follow-up left turn
        val m1Traces = traces.filter { it.maneuverIndex == 1 }
        assertTrue("English M1 (Main Street) must emit advance and final instructions", m1Traces.size >= 2)
        m1Traces.forEach { tr ->
            assertEquals(SpeechLifecycleState.COMPLETED, tr.finalState)
            assertTrue("English M1 [${tr.stage}] must keep Main Street: ${tr.intendedText}", tr.intendedText.contains("Main Street"))
            assertTrue("English M1 [${tr.stage}] must keep right turn: ${tr.intendedText}", tr.intendedText.contains("right", ignoreCase = true))
            assertFalse("English M1 [${tr.stage}] must NOT mention Cedar Avenue: ${tr.intendedText}", tr.intendedText.contains("Cedar", ignoreCase = true))
            assertFalse("English M1 [${tr.stage}] must NOT announce following left turn: ${tr.intendedText}", tr.intendedText.contains("left", ignoreCase = true))
            assertFalse("English M1 [${tr.stage}] must NOT append back-to-back clause: ${tr.intendedText}", tr.intendedText.contains("then ", ignoreCase = true) || tr.intendedText.contains("immediately", ignoreCase = true))
        }

        assertEquals("English M2 (60 m) must be spoken exactly once", 1, traces.count { it.maneuverIndex == 2 })
        assertEquals("English M3 (100 m) must be spoken exactly once", 1, traces.count { it.maneuverIndex == 3 })
        assertEquals("English M4 (101 m) must be spoken once", 1, traces.count { it.maneuverIndex == 4 })

        val lastThree = traces.takeLast(3)
        assertEquals("Turn left", lastThree[0].intendedText)
        assertEquals("Turn right", lastThree[1].intendedText)
        assertTrue(
            "101 m turn onto Oak Street must be full English instruction, got: ${lastThree[2].intendedText}",
            lastThree[2].intendedText.contains("Oak Street") && lastThree[2].intendedText.contains("Turn left", ignoreCase = true)
        )
        traces.forEach { tr ->
            val passageMs = replay.maneuverReachedAtMs[tr.maneuverIndex]!!
            assertEquals(SpeechLifecycleState.COMPLETED, tr.finalState)
            assertTrue("English M${tr.maneuverIndex} must finish before maneuver", tr.finishedAtMs in 1L until passageMs)
        }

        // Alternating sequence: 50 m left -> 75 m right -> 90 m left (each evaluated independently)
        val (altRoute, _) = buildCloseTurnSequenceRoute(
            id = "close_turn_alternating",
            seg1To2Meters = 50,
            seg2To3Meters = 75,
            seg3To4Meters = 90
        )
        assertTrue(CloseTurnVoicePolicy.shouldUseShortTurnCue(altRoute, 2))
        assertTrue(CloseTurnVoicePolicy.shouldUseShortTurnCue(altRoute, 3))
        assertTrue(CloseTurnVoicePolicy.shouldUseShortTurnCue(altRoute, 4))
        assertEquals("Turn left", CloseTurnVoicePolicy.formatShortTurnPhrase(altRoute.maneuvers[2].type, AppLanguage.ENGLISH))
        assertEquals("Turn right", CloseTurnVoicePolicy.formatShortTurnPhrase(altRoute.maneuvers[3].type, AppLanguage.ENGLISH))
        assertEquals("Turn left", CloseTurnVoicePolicy.formatShortTurnPhrase(altRoute.maneuvers[4].type, AppLanguage.ENGLISH))
    }

    @Test
    fun longApproachStarting40mBeforeTurnStillUsesFullWordingWithStreetName() {
        // Case A: Preceding turn is 180 m earlier (> 100 m), navigation starts only 40 m before Oak Street
        val (routeWith180mApproach, maneuverMeters) = buildCloseTurnSequenceRoute(
            id = "long_approach_40m_start",
            seg1To2Meters = 60,
            seg2To3Meters = 100,
            seg3To4Meters = 180
        )
        val oakStreetStartMeters = maneuverMeters[4]!!
        assertFalse("180 m connecting segment must NOT shorten M4", CloseTurnVoicePolicy.shouldUseShortTurnCue(routeWith180mApproach, 4))

        val replay = replayRouteThroughProductionPipeline(
            route = routeWith180mApproach,
            maneuverCumMeters = maneuverMeters,
            language = AppLanguage.PERSIAN,
            unit = DistanceUnit.METRIC,
            startProgressMeters = oakStreetStartMeters - 40.0
        )

        val oakTraces = replay.spokenManeuverTraces.filter { it.maneuverIndex == 4 }
        assertTrue("Expected Oak Street cue when starting 40 m before turn", oakTraces.isNotEmpty())
        val oakPhrase = oakTraces.last().intendedText
        assertTrue("Must use FULL wording containing Oak Street (not shortened), got: $oakPhrase", oakPhrase.contains("Oak Street"))
        assertFalse("Must NOT be shortened to bare 'به چپ بپیچید'", oakPhrase == "به چپ بپیچید")

        // Case B: No preceding turn (only DEPART 200 m before Oak Street), live distance = 40 m
        val points = (0..300).map { idx -> LatLon(44.0500 + idx * latDegPerMeter, -123.0900) }
        val singleTurnRoute = OfflineRoute(
            id = "no_preceding_turn_40m",
            summaryLabel = "No Preceding Turn",
            distanceMeters = 300.0,
            durationSeconds = 30.0,
            shape = points,
            maneuvers = listOf(
                RouteManeuver(0, ManeuverType.DEPART, "Head north on Main Street", listOf("Main Street"), 200.0, 20.0, 0, 200, points[0].lat, points[0].lon),
                RouteManeuver(1, ManeuverType.LEFT, "Turn left onto Oak Street", listOf("Oak Street"), 100.0, 10.0, 200, 300, points[200].lat, points[200].lon),
                RouteManeuver(2, ManeuverType.ARRIVE, "Arrive", emptyList(), 0.0, 0.0, 300, 300, points[300].lat, points[300].lon)
            )
        )
        assertFalse("Turn with no preceding turn must NEVER be shortened", CloseTurnVoicePolicy.shouldUseShortTurnCue(singleTurnRoute, 1))
        val spokenNoPrev = VoiceGuidanceManager.formatSpokenInstruction(
            maneuver = singleTurnRoute.maneuvers[1],
            distanceMeters = 40.0,
            unit = DistanceUnit.METRIC,
            language = AppLanguage.PERSIAN,
            announcementStage = NavigationSessionController.STAGE_CITY_NOW,
            useShortCloseTurn = CloseTurnVoicePolicy.shouldUseShortTurnCue(singleTurnRoute, 1)
        )
        assertTrue("Expected full Oak Street instruction, got: $spokenNoPrev", spokenNoPrev.contains("Oak Street"))
    }

    @Test
    fun highwayExitsUnchangedAndStaleRerouteCancelledCleanly() {
        val (baseRoute, _) = buildCloseTurnSequenceRoute("hw_and_cancel_test")

        // Highway exits must NEVER be shortened even if <= 100 m after another maneuver
        val hwExitRoute = baseRoute.copy(
            id = "hw_exit_close_test",
            maneuvers = baseRoute.maneuvers.map { m ->
                if (m.index == 2) m.copy(type = ManeuverType.EXIT_RIGHT, isHighwayExitOrSplit = true, streetNames = listOf("I-5 Exit 194B"))
                else m
            }
        )
        assertFalse("Highway exits must preserve full exit wording", CloseTurnVoicePolicy.shouldUseShortTurnCue(hwExitRoute, 2))

        // Verify stale / reroute cancellation stops active speech cleanly
        val context = ApplicationProvider.getApplicationContext<Context>()
        var simTimeMs = 1_000L
        val driver = TimedSimulatedTtsDriver(nowMs = { simTimeMs })
        val voiceManager = VoiceGuidanceManager(context = context, clockMs = { simTimeMs })
        voiceManager.setTestEngineDriver(driver)
        voiceManager.setLanguage(AppLanguage.PERSIAN)

        voiceManager.speakManeuver(
            maneuver = baseRoute.maneuvers[2],
            distanceMeters = 35.0,
            unit = DistanceUnit.METRIC,
            language = AppLanguage.PERSIAN,
            announcementStage = NavigationSessionController.STAGE_CITY_NOW,
            routeId = baseRoute.id,
            useShortCloseTurn = true
        )
        simTimeMs += 50L
        driver.advanceTo(simTimeMs)
        assertTrue(voiceManager.isSpeakingOrQueued())

        voiceManager.speakRerouting(AppLanguage.PERSIAN)
        simTimeMs += 50L
        driver.advanceTo(simTimeMs)
        val canceledTrace = voiceManager.getRecentSpeechTraces().lastOrNull { it.maneuverIndex == 2 }
        assertNotNull(canceledTrace)
        assertTrue(
            "In-flight maneuver cue must be canceled on reroute, was ${canceledTrace!!.finalState}",
            canceledTrace.finalState == SpeechLifecycleState.CANCELED || canceledTrace.finalState == SpeechLifecycleState.STOPPED
        )

        voiceManager.shutdown()
    }
}

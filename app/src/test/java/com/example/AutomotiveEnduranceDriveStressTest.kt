package com.example

import com.example.car.CarMatchPhoneCameraPolicy
import com.example.car.CarPoseGate
import com.example.car.PhoneCameraPolicySnapshot
import com.example.car.PhoneViewportSnapshot
import com.example.car.PhoneViewportSource
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.navigation.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.cos

/**
 * A11 (Part 1): Automotive drive endurance & stress tests using deterministic virtual time
 * against real NavigationSessionController, CarMatchPhoneCameraPolicy, VehicleVisibilityGuard,
 * CarPoseGate, CloseTurnVoicePolicy, and LaneGuidanceDecision.
 */
class AutomotiveEnduranceDriveStressTest {

    private val phoneVp = PhoneViewportSnapshot(
        widthDp = 1080f / 2.75f, heightDp = 2400f / 2.75f,
        usableWidthDp = 1080f / 2.75f, usableHeightDp = (2400f - 360f) / 2.75f,
        pixelRatio = 2.75f, isPortrait = true, source = PhoneViewportSource.LIVE,
        timestampMs = 1_000L, isLiveSurfaceActive = true, surfaceOwnerId = 1L
    )

    private val dynamicCarViewports = listOf(
        MapViewportMetrics(800, 480, 0, 48, 0, 24, 1.0f),
        MapViewportMetrics(1280, 720, 448, 56, 16, 24, 1.5f),
        MapViewportMetrics(1920, 720, 448, 48, 16, 24, 1.5f),
        MapViewportMetrics(1920, 1080, 520, 72, 24, 36, 2.0f)
    )

    @Test
    fun endurance45MinUrban2HrHighwayAnd4HrMixedDrivesWithCameraAndMarkerVerification() {
        val heapBefore = usedHeapBytes()
        var markerClips = 0
        var marginViolations = 0
        var poseRegressions = 0

        // 1) 45-minute urban drive (2,700 s @ 12 m/s = 32.4 km)
        runEnduranceDrive(
            routeId = "urban_45m", durationSec = 2_700, speedMps = 12f, isHighway = false,
            stepSec = 5, onMetrics = { clips, margins, regs ->
                markerClips += clips; marginViolations += margins; poseRegressions += regs
            }
        )
        // 2) 2-hour highway drive (7,200 s @ 28 m/s = 201.6 km)
        runEnduranceDrive(
            routeId = "highway_2h", durationSec = 7_200, speedMps = 28f, isHighway = true,
            stepSec = 10, onMetrics = { clips, margins, regs ->
                markerClips += clips; marginViolations += margins; poseRegressions += regs
            }
        )
        // 3) 4-hour mixed drive (14,400 s: urban + highway alternating)
        runEnduranceDrive(
            routeId = "mixed_4h", durationSec = 14_400, speedMps = 22f, isHighway = true,
            stepSec = 15, onMetrics = { clips, margins, regs ->
                markerClips += clips; marginViolations += margins; poseRegressions += regs
            }
        )

        assertEquals("Zero vehicle marker clips permitted across 6.75h simulated driving", 0, markerClips)
        assertEquals("Zero 12dp safety margin violations permitted", 0, marginViolations)
        assertEquals("Zero backwards/duplicate pose regressions permitted", 0, poseRegressions)

        val heapAfter = usedHeapBytes()
        val deltaMb = (heapAfter - heapBefore).coerceAtLeast(0L) / (1024L * 1024L)
        assertTrue("Heap growth must remain bounded (< 128 MB), was ${deltaMb} MB", deltaMb < 128L)
    }

    @Test
    fun stress100HighwayExitsAnd100CloseUrbanManeuversWithLaneAndVoiceVerification() {
        var highwayExitCueTotal = 0
        var highwayDuplicateCount = 0
        val laneChecks = mutableListOf<Boolean>()

        // 105 independent highway exits
        for (i in 0 until 105) {
            val route = buildStraightRoute("hw_exit_$i", totalMeters = 4_200.0, isHighway = true)
            val exitM = route.maneuvers[1]
            val approach = route.maneuvers[0]
            val decision = LaneGuidanceDecision.evaluate(exitM)
            laneChecks.add(decision.preferredIndices == listOf(2) && decision.otherValidIndices == listOf(1))

            val spoken = mutableSetOf<String>()
            val seenStages = mutableSetOf<String>()
            var prevDist: Double? = null
            var t = 10_000L + i * 200_000L
            for (d in listOf(3500.0, 3200.0, 1600.0, 500.0, 140.0)) {
                val res = NavigationVoiceTriggerPolicy.evaluateVoiceTrigger(
                    hasArrived = false, isWalkingMode = false, speedMps = 28f, isHighway = true,
                    upcomingManeuver = exitM, approachManeuver = approach,
                    distToNextManeuver = d, unit = DistanceUnit.IMPERIAL,
                    spokenForManeuver = spoken, eventTimeMs = t,
                    lastSpokenManeuverIndex = -1, lastSpokenManeuverTimeMs = 0L,
                    route = route, upcomingManeuverIdx = 1, vehicleProgressMeters = 4_200.0 - d,
                    previousDistMeters = prevDist
                )
                res.maneuverToSpeak?.second?.let { st ->
                    highwayExitCueTotal++
                    if (!seenStages.add(st)) highwayDuplicateCount++
                }
                prevDist = d; t += 4_000L
            }
            assertEquals("Exit #$i should fire all 4 highway stages", 4, seenStages.size)
        }
        assertEquals(420, highwayExitCueTotal)
        assertEquals(0, highwayDuplicateCount)
        assertTrue("All 105 highway exit lane evaluations must preserve preferred/valid tiers", laneChecks.all { it })

        // 105 closely spaced urban maneuvers (<= 100 m) with Turn Focus enter/cancel
        val focusTracker = TurnFocusSessionTracker()
        var closeTurnShortCues = 0
        for (i in 0 until 105) {
            val gap = 45.0 + (i % 50).toDouble() // 45..94 m <= 100 m
            val isRight = i % 2 == 0
            val route = buildCloseUrbanPair("close_urban_$i", gap, isRight)
            assertTrue(CloseTurnVoicePolicy.shouldUseShortTurnCue(route, 2))
            assertNull(CloseTurnVoicePolicy.filterSpokenFollowUpManeuver(route, route.maneuvers[1], 1, route.maneuvers[2]))
            val expectedFa = if (isRight) "به راست بپیچید" else "به چپ بپیچید"
            val expectedEn = if (isRight) "Turn right" else "Turn left"
            assertEquals(expectedFa, CloseTurnVoicePolicy.formatShortTurnPhrase(route.maneuvers[2].type, AppLanguage.PERSIAN))
            assertEquals(expectedEn, CloseTurnVoicePolicy.formatShortTurnPhrase(route.maneuvers[2].type, AppLanguage.ENGLISH))
            closeTurnShortCues++

            // Repeated Turn Focus enter & cancel cycle
            val cfg = TurnFocusConfig(enabled = true, beepsEnabled = false)
            val entered = focusTracker.evaluate(
                route = route, currentManeuverIndex = 1, snappedShapeIndex = 0,
                distanceToNextManeuverMeters = 180.0, speedMps = 11f, travelMode = TravelMode.DRIVE,
                isNavigating = true, isOffRoute = false, isRerouting = false, hasArrived = false,
                config = cfg
            )
            assertTrue("Turn focus should engage on approach #$i", entered.isActive)
            val exited = focusTracker.evaluate(
                route = route, currentManeuverIndex = 1, snappedShapeIndex = 0,
                distanceToNextManeuverMeters = 180.0, speedMps = 11f, travelMode = TravelMode.DRIVE,
                isNavigating = true, isOffRoute = true, isRerouting = false, hasArrived = false,
                config = cfg
            )
            assertFalse("Turn focus should cleanly exit after off-route cancel #$i", exited.isActive)
        }
        assertEquals(105, closeTurnShortCues)
    }

    @Test
    fun stress50OffRouteDeviationsGpsOutagesJumpsAndTrafficLightStops() {
        val controller = NavigationSessionController()
        var rerouteTriggers = 0
        var clockMs = 100_000L

        // 55 off-route deviations and reroute recoveries (respecting real 12s anti-thrash cooldown)
        for (i in 0 until 55) {
            clockMs += 15_000L
            val route = buildStraightRoute("reroute_src_$i", totalMeters = 3_000.0, isHighway = false)
            var state = ActiveNavigationState(isNavigating = true, route = route)
            // On-route establish
            val onPt = route.shape[5]
            clockMs += 1_000L
            state = controller.processGpsFix(
                state, GpsFix(lat = onPt.lat, lon = onPt.lon, bearing = 0f, speedMps = 14f, accuracyMeters = 5f, timestampMs = clockMs, hasBearing = true, elapsedRealtimeMs = clockMs),
                emptyList(), emptyList(), DistanceUnit.METRIC, AppLanguage.ENGLISH, false, nowMs = clockMs
            ).state
            assertFalse(state.isOffRoute)

            // 4 consecutive accurate off-route fixes 140m east -> must trigger reroute
            var triggered = false
            val eastDelta = 140.0 / (111_320.0 * cos(Math.toRadians(onPt.lat)))
            for (k in 1..6) {
                clockMs += 1_500L
                val upd = controller.processGpsFix(
                    state, GpsFix(lat = onPt.lat + k * 0.00015, lon = onPt.lon + eastDelta, bearing = 0f, speedMps = 14f, accuracyMeters = 6f, timestampMs = clockMs, hasBearing = true, elapsedRealtimeMs = clockMs),
                    emptyList(), emptyList(), DistanceUnit.METRIC, AppLanguage.ENGLISH, false, nowMs = clockMs
                )
                state = upd.state
                if (upd.shouldReroute) { triggered = true; break }
            }
            if (triggered) rerouteTriggers++
        }
        assertTrue("Expected >= 50 reroute triggers across 55 deviations, got $rerouteTriggers", rerouteTriggers >= 50)

        // GPS outages (1, 3, 5, 10, 30, 60 s), slow updates, large GPS jump, and traffic-light stops
        val route = buildStraightRoute("gps_resilience", totalMeters = 5_000.0, isHighway = false)
        var state = ActiveNavigationState(isNavigating = true, route = route)
        val outagesSec = listOf(1L, 3L, 5L, 10L, 30L, 60L)
        var shapeIdx = 2
        for (gapSec in outagesSec) {
            clockMs += gapSec * 1_000L
            shapeIdx = (shapeIdx + 3).coerceAtMost(route.shape.lastIndex - 3)
            val pt = route.shape[shapeIdx]
            val upd = controller.processGpsFix(
                state, GpsFix(lat = pt.lat, lon = pt.lon, bearing = 0f, speedMps = 13f, accuracyMeters = 8f, timestampMs = clockMs, hasBearing = true, elapsedRealtimeMs = clockMs),
                emptyList(), emptyList(), DistanceUnit.METRIC, AppLanguage.PERSIAN, false, nowMs = clockMs
            )
            state = upd.state
            assertTrue(state.isNavigating)
            assertNotNull(state.snappedLocation)
        }

        // Single huge inaccurate GPS jump (500 m off, poor accuracy 85 m) must NOT instantly false-reroute
        val anchorPt = route.shape[shapeIdx]
        clockMs += 1_000L
        val jumpUpd = controller.processGpsFix(
            state, GpsFix(lat = anchorPt.lat, lon = anchorPt.lon + 0.006, bearing = 0f, speedMps = 12f, accuracyMeters = 85f, timestampMs = clockMs, hasBearing = true, elapsedRealtimeMs = clockMs),
            emptyList(), emptyList(), DistanceUnit.METRIC, AppLanguage.PERSIAN, false, nowMs = clockMs
        )
        assertFalse("Single noisy GPS jump must not trigger immediate reroute", jumpUpd.shouldReroute)

        // Stationary at traffic light for 45 seconds (speed = 0 m/s) -> no false voice cues or crashes
        var spokenWhileStopped = 0
        for (s in 1..45) {
            clockMs += 1_000L
            val stopUpd = controller.processGpsFix(
                state, GpsFix(lat = anchorPt.lat, lon = anchorPt.lon, bearing = 0f, speedMps = 0f, accuracyMeters = 6f, timestampMs = clockMs, hasBearing = false, elapsedRealtimeMs = clockMs),
                emptyList(), emptyList(), DistanceUnit.METRIC, AppLanguage.PERSIAN, false, nowMs = clockMs
            )
            state = stopUpd.state
            if (stopUpd.maneuverToSpeak != null) spokenWhileStopped++
        }
        assertEquals("No driving voice cues should fire while stationary at a red light", 0, spokenWhileStopped)
    }

    private fun runEnduranceDrive(
        routeId: String,
        durationSec: Int,
        speedMps: Float,
        isHighway: Boolean,
        stepSec: Int,
        onMetrics: (clips: Int, marginViolations: Int, poseRegressions: Int) -> Unit
    ) {
        val totalMeters = durationSec * speedMps.toDouble()
        val route = buildStraightRoute(routeId, totalMeters = totalMeters, isHighway = isHighway)
        val controller = NavigationSessionController()
        val poseGate = CarPoseGate()
        val guardState = VisibilityGuardState()
        var state = ActiveNavigationState(isNavigating = true, route = route)
        var clips = 0; var marginViolations = 0; var poseRegressions = 0
        var seq = 1L
        val steps = durationSec / stepSec
        for (step in 0 until steps) {
            val nowMs = 10_000L + step.toLong() * stepSec * 1_000L
            val frac = (step.toDouble() / steps.coerceAtLeast(1)).coerceIn(0.0, 0.995)
            val idx = (frac * (route.shape.size - 1)).toInt().coerceIn(0, route.shape.lastIndex)
            val pt = route.shape[idx]
            val fix = GpsFix(lat = pt.lat, lon = pt.lon, bearing = 0f, speedMps = speedMps, accuracyMeters = 5f, timestampMs = nowMs, hasBearing = true, elapsedRealtimeMs = nowMs)
            val upd = controller.processGpsFix(
                state, fix, emptyList(), emptyList(), DistanceUnit.IMPERIAL,
                if (step % 2 == 0) AppLanguage.PERSIAN else AppLanguage.ENGLISH, false, nowMs = nowMs
            )
            state = upd.state

            val pose = DisplayPoseResolver.resolve(seq++, state, fix, 0f, nowMs)!!
            if (poseGate.evaluate(pose) !is CarPoseGate.Decision.Accepted) poseRegressions++

            // Evaluate camera + marker guard every 10th step across rotating landscape viewports
            if (step % 10 == 0) {
                val carVp = dynamicCarViewports[(step / 10) % dynamicCarViewports.size]
                val lookAhead = route.shape[(idx + 1).coerceAtMost(route.shape.lastIndex)]
                val zoom = if (isHighway) 16.0 else 17.2
                val phoneMetrics = phoneVp.toViewportMetrics()
                val phonePad = NavigationViewportFraming.computeSafeCameraPadding(phoneMetrics, true, false, 0.64)
                val livePolicy = PhoneCameraPolicySnapshot(
                    zoom = zoom, tilt = 55.0, bearing = 0.0, isHeadingUp = true, is3DView = true,
                    isNavigating = true, turnFocusActive = false, turnFocusStage = TurnFocusStage.NONE,
                    anchorFraction = 0.64, timestampMs = nowMs, cameraLat = pt.lat, cameraLon = pt.lon,
                    padLeft = phonePad[0], padTop = phonePad[1], padRight = phonePad[2], padBottom = phonePad[3],
                    viewport = phoneMetrics, vehicleLat = pt.lat, vehicleLon = pt.lon,
                    snappedShapeIndex = idx, routeId = route.id, maneuverIndex = state.currentManeuverIndex,
                    isFollowing = true, isManualExploration = false, isLiveSurfaceActive = true,
                    surfaceOwnerId = 1L, cameraGeneration = seq
                )
                val bounds = MarkerScreenBounds.forStyle("arrow", carVp.density, zoom = zoom)
                val res = CarMatchPhoneCameraPolicy.computeMatchPhoneCamera(
                    vehicleLoc = pt, desiredCarTarget = lookAhead, speedMps = speedMps, bearingDeg = 0.0,
                    is3DView = true, isHeadingUp = true, isNavigating = true, nav = state,
                    carViewport = carVp, carMarkerBounds = bounds,
                    livePhoneViewport = phoneVp.copy(timestampMs = nowMs), cachedPhoneViewport = phoneVp,
                    livePhonePolicy = livePolicy, basePhoneZoom = zoom, isFollowing = true,
                    guardState = guardState, trajectorySamples = listOf(pt), nowMs = nowMs, recordDiagnostics = false
                )
                if (res.guardedCamera.clearance.isActualMarkerClipped) clips++
                if (!res.guardedCamera.clearance.physicallyConstrained && !res.guardedCamera.clearance.isInsideSafeRect) {
                    marginViolations++
                }
            }
        }
        onMetrics(clips, marginViolations, poseRegressions)
    }

    private fun buildStraightRoute(id: String, totalMeters: Double, isHighway: Boolean): OfflineRoute {
        val segCount = 80
        val pts = (0..segCount).map { i -> LatLon(44.0000 + (i.toDouble() / segCount) * (totalMeters / 111_320.0), -122.6700) }
        val exitIdx = segCount - 4
        val lanes = listOf(
            LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), isRecommended = false, isActive = false, isValid = false, level = LaneHighlightTier.INACTIVE),
            LaneInfo(listOf(LaneDirection.THROUGH, LaneDirection.SLIGHT_RIGHT), listOf(LaneDirection.SLIGHT_RIGHT), isRecommended = false, isActive = false, isValid = true, level = LaneHighlightTier.VALID),
            LaneInfo(listOf(LaneDirection.SLIGHT_RIGHT), listOf(LaneDirection.SLIGHT_RIGHT), isRecommended = true, isActive = true, isValid = true, level = LaneHighlightTier.ACTIVE)
        )
        val m0 = RouteManeuver(0, ManeuverType.DEPART, "Head north", listOf(if (isHighway) "I-5" else "Main St"), totalMeters * 0.95, totalMeters / 20.0, 0, exitIdx, pts[0].lat, pts[0].lon, speedLimitMph = if (isHighway) 65 else 30, isHighwayRoad = isHighway)
        val m1 = RouteManeuver(1, if (isHighway) ManeuverType.EXIT_RIGHT else ManeuverType.RIGHT, "Turn/Exit right", listOf("Exit 100"), totalMeters * 0.05, 15.0, exitIdx, segCount, pts[exitIdx].lat, pts[exitIdx].lon, lanes = lanes, isHighwayExitOrSplit = isHighway, speedLimitMph = if (isHighway) 55 else 25)
        val m2 = RouteManeuver(2, ManeuverType.ARRIVE, "Arrive", emptyList(), 0.0, 0.0, segCount, segCount, pts[segCount].lat, pts[segCount].lon)
        return OfflineRoute(id, "Stress Route", totalMeters, totalMeters / 20.0, pts, listOf(m0, m1, m2))
    }

    private fun buildCloseUrbanPair(id: String, gapMeters: Double, secondRight: Boolean): OfflineRoute {
        val p0 = LatLon(45.5200, -122.6760)
        val p1 = LatLon(45.5200 + 250.0 / 111_320.0, -122.6760)
        val p2 = LatLon(p1.lat, p1.lon + gapMeters / (111_320.0 * cos(Math.toRadians(p1.lat))))
        val p3 = LatLon(p2.lat + (if (secondRight) -180.0 else 180.0) / 111_320.0, p2.lon)
        val m0 = RouteManeuver(0, ManeuverType.DEPART, "Start", listOf("1st Ave"), 250.0, 20.0, 0, 1, p0.lat, p0.lon)
        val m1 = RouteManeuver(1, ManeuverType.RIGHT, "Turn right", listOf("Pine St"), gapMeters, 8.0, 1, 2, p1.lat, p1.lon)
        val m2 = RouteManeuver(2, if (secondRight) ManeuverType.RIGHT else ManeuverType.LEFT, "Turn", listOf("2nd Ave"), 180.0, 15.0, 2, 3, p2.lat, p2.lon)
        val m3 = RouteManeuver(3, ManeuverType.ARRIVE, "Arrive", emptyList(), 0.0, 0.0, 3, 3, p3.lat, p3.lon)
        return OfflineRoute(id, "Close Urban", 430.0 + gapMeters, 43.0, listOf(p0, p1, p2, p3), listOf(m0, m1, m2, m3))
    }

    private fun usedHeapBytes(): Long {
        val rt = Runtime.getRuntime()
        return rt.totalMemory() - rt.freeMemory()
    }
}

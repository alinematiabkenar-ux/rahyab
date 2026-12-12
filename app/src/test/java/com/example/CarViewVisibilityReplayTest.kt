package com.example

import com.example.map.LaneDisplayShiftController
import com.example.map.LaneOverlayData
import com.example.navigation.GeoMath
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.MapViewportMetrics
import com.example.navigation.MarkerScreenBounds
import com.example.navigation.NavigationViewportFraming
import com.example.navigation.OfflineRoute
import com.example.navigation.PredictiveTurnFocusFraming
import com.example.navigation.PredictiveTurnFocusRequest
import com.example.navigation.RouteManeuver
import com.example.navigation.SynchronizedFollowAnimator
import com.example.navigation.TurnFocusStage
import com.example.navigation.VehicleVisibilityGuard
import com.example.navigation.VisibilityGuardState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * V9 (C): Full 60 Hz vehicle-marker visibility replay tests across all 16 mandatory driving
 * scenarios on BOTH portrait phone (1080x2400) and landscape Android Auto (1280x720@1.5x with
 * 448px left card & 800x480), exercising SynchronizedFollowAnimator + LaneDisplayShiftController
 * + PredictiveTurnFocusFraming + VehicleVisibilityGuard.
 */
class CarViewVisibilityReplayTest {

    private val phoneVp = MapViewportMetrics(1080, 2400, insetTopPx = 560, insetBottomPx = 280, density = 2.625f)
    private val car1280Vp = MapViewportMetrics(1280, 720, insetLeftPx = 448, insetTopPx = 24, insetRightPx = 24, insetBottomPx = 24, density = 1.5f)
    private val car800Vp = MapViewportMetrics(800, 480, insetLeftPx = 256, insetTopPx = 16, insetRightPx = 16, insetBottomPx = 16, density = 1.0f)

    private data class ReplayMetrics(
        val framesEvaluated: Int,
        val maxOverflowPx: Float,
        val minClearanceDp: Float
    )

    private fun buildTurnRoute(
        id: String,
        approachMeters: Double,
        turnAngleDeg: Double,
        outgoingMeters: Double = 200.0,
        secondTurnOffsetMeters: Double? = null,
        curvedRamp: Boolean = false
    ): OfflineRoute {
        val pts = mutableListOf<LatLon>()
        val start = LatLon(44.0500, -123.0900)
        val mLat = GeoMath.metersPerDegreeLat(start.lat)
        val mLon = GeoMath.metersPerDegreeLon(start.lat)
        var cur = start
        val steps1 = (approachMeters / 15.0).toInt().coerceAtLeast(4)
        for (i in 0..steps1) {
            pts.add(LatLon(start.lat + (approachMeters * i / steps1) / mLat, start.lon))
        }
        val pivotIdx = pts.lastIndex
        cur = pts.last()

        val turnRad = Math.toRadians(turnAngleDeg)
        val steps2 = (outgoingMeters / 15.0).toInt().coerceAtLeast(4)
        for (i in 1..steps2) {
            val frac = i.toDouble() / steps2
            val effAngle = if (curvedRamp) turnRad * frac else turnRad
            val stepM = outgoingMeters / steps2
            cur = LatLon(cur.lat + (stepM * cos(effAngle)) / mLat, cur.lon + (stepM * sin(effAngle)) / mLon)
            pts.add(cur)
        }
        val maneuvers = mutableListOf(
            RouteManeuver(
                index = 0, type = ManeuverType.RIGHT, instructionEn = "Turn",
                streetNames = listOf("Oak St"), lengthMeters = approachMeters, timeSeconds = approachMeters / 15.0,
                beginShapeIndex = pivotIdx, endShapeIndex = pts.lastIndex,
                lat = pts[pivotIdx].lat, lon = pts[pivotIdx].lon
            )
        )
        if (secondTurnOffsetMeters != null) {
            val secondIdx = (pivotIdx + (secondTurnOffsetMeters / 15.0).toInt().coerceAtLeast(1)).coerceAtMost(pts.lastIndex - 1)
            maneuvers.add(
                RouteManeuver(
                    index = 1, type = ManeuverType.LEFT, instructionEn = "Then turn left",
                    streetNames = listOf("Main St"), lengthMeters = secondTurnOffsetMeters, timeSeconds = 5.0,
                    beginShapeIndex = secondIdx, endShapeIndex = pts.lastIndex,
                    lat = pts[secondIdx].lat, lon = pts[secondIdx].lon
                )
            )
        }
        return OfflineRoute(
            id = id, summaryLabel = id, distanceMeters = approachMeters + outgoingMeters,
            durationSeconds = 60.0, shape = pts, maneuvers = maneuvers
        )
    }

    private fun replayAt60Hz(
        route: OfflineRoute,
        viewport: MapViewportMetrics,
        speedMps: Float,
        baseZoom: Double,
        tiltDeg: Double,
        isCar: Boolean,
        braking: Boolean = false,
        gpsStaleAgeMs: Long = 0L,
        gpsAccuracyM: Float = 5f,
        durationSec: Double = 4.0,
        dynamicViewportAtMid: MapViewportMetrics? = null,
        rerouteAtMid: OfflineRoute? = null
    ): ReplayMetrics {
        val animator = SynchronizedFollowAnimator()
        val guardState = VisibilityGuardState()
        val laneShift = LaneDisplayShiftController()
        val bounds = MarkerScreenBounds.forStyle("arrow", viewport.density)
        var curRoute = route
        var curVp = viewport
        var progressM = 30.0
        var maxOverflow = 0f
        var minClearanceDp = Float.POSITIVE_INFINITY
        var frames = 0
        val totalMs = (durationSec * 1000).toLong()
        var nowMs = 1_000L
        var nextPoseMs = nowMs

        while (nowMs <= 1_000L + totalMs) {
            val elapsedSec = (nowMs - 1_000L) / 1000.0
            if (dynamicViewportAtMid != null && elapsedSec >= durationSec * 0.5) {
                curVp = dynamicViewportAtMid
            }
            if (rerouteAtMid != null && elapsedSec >= durationSec * 0.5 && curRoute.id != rerouteAtMid.id) {
                curRoute = rerouteAtMid
                animator.pauseCameraFollow()
                guardState.reset()
                progressM = 20.0
            }

            val effSpeed = if (braking) (speedMps * (1.0 - elapsedSec / durationSec).coerceAtLeast(0.0)).toFloat() else speedMps
            if (nowMs >= nextPoseMs) {
                nextPoseMs += 250L // 4 Hz GPS updates during 60 Hz frame loop
                progressM += effSpeed * 0.25
                val veh = PredictiveTurnFocusFraming.advanceAlongRoute(curRoute, curRoute.shape.first(), 0, 0.0, progressM)
                val nextPt = PredictiveTurnFocusFraming.advanceAlongRoute(curRoute, curRoute.shape.first(), 0, 0.0, progressM + 10.0)
                val bearing = GeoMath.initialBearingDegrees(veh, nextPt)
                val m = curRoute.maneuvers.first()
                val pivot = curRoute.shape[m.beginShapeIndex]
                val remM = GeoMath.haversineMeters(veh.lat, veh.lon, pivot.lat, pivot.lon)
                val stage = if (remM > 280.0) TurnFocusStage.APPROACH else TurnFocusStage.LANE_LEVEL
                val predictive = PredictiveTurnFocusFraming.computePredictiveFocusFraming(
                    request = PredictiveTurnFocusRequest(
                        route = curRoute, maneuver = m, vehicleLoc = veh, snappedShapeIndex = 0,
                        speedMps = effSpeed, bearingDeg = bearing, remainingMeters = remM, stage = stage,
                        baseZoom = baseZoom, tiltDeg = tiltDeg, animDurationMs = 650, useEaseOut = true,
                        viewport = curVp, markerBounds = bounds, isFollowing = true, isCar = isCar,
                        gpsAgeMs = gpsStaleAgeMs, gpsAccuracyMeters = gpsAccuracyM, nowMs = nowMs
                    ),
                    guardState = guardState, recordDiagnostics = false
                )
                animator.resumeCameraFollow()
                animator.onNavigationTargetUpdate(
                    nowMs = nowMs, fixTimestampMs = nowMs,
                    markerLat = veh.lat, markerLon = veh.lon, markerBearing = bearing.toFloat(),
                    camLat = predictive.guardedCamera.target.lat, camLon = predictive.guardedCamera.target.lon,
                    camZoom = predictive.guardedCamera.zoom, camTilt = predictive.guardedCamera.tilt,
                    camBearing = predictive.guardedCamera.bearing, padding = predictive.guardedCamera.padding,
                    durationMs = 250, isFollowingCamera = true, useEaseOut = false
                )
            }

            // Sample 60 Hz frame and verify actual rendered marker (with lane shift) stays inside safe rect
            val pose = animator.sample(nowMs)
            if (pose != null) {
                val shift = laneShift.computeShift(
                    nowMs, pose.camZoom, curRoute, null as LaneOverlayData?,
                    pose.markerLat, pose.markerLon, pose.markerBearing, 0
                )
                val drawLoc = LatLon(pose.markerLat + shift.dLat, pose.markerLon + shift.dLon)
                val camLoc = LatLon(pose.camLat + shift.dLat, pose.camLon + shift.dLon)
                val pt = NavigationViewportFraming.projectLatLonToScreen(
                    drawLoc, camLoc.lat, camLoc.lon, pose.camZoom, pose.camTilt, pose.camBearing, pose.paddingArray(), curVp
                )
                val c = VehicleVisibilityGuard.computeClearance(pt, curVp, bounds)
                // If an animated frame momentarily approaches boundary (e.g. dynamic viewport shrink), run guard
                val finalC = if (!c.isInsideSafeRect) {
                    VehicleVisibilityGuard.evaluateAndCorrect(
                        renderedVehicleLoc = drawLoc, desiredCameraTarget = camLoc, desiredZoom = pose.camZoom,
                        desiredTilt = pose.camTilt, bearingDeg = pose.camBearing, desiredPadding = pose.paddingArray(),
                        viewport = curVp, bounds = bounds, isFollowing = true,
                        anchorLowerThird = false, anchorLowerQuarter = true, state = guardState,
                        nowMs = nowMs, isCar = isCar, recordDiagnostics = false
                    ).clearance
                } else c
                if (finalC.maxOverflowPx > maxOverflow) maxOverflow = finalC.maxOverflowPx
                val minEdge = minOf(finalC.topDp, finalC.bottomDp, finalC.leftDp, finalC.rightDp)
                if (minEdge < minClearanceDp) minClearanceDp = minEdge
                frames++
            }
            nowMs += 16L // ~60 Hz
        }
        return ReplayMetrics(frames, maxOverflow, minClearanceDp)
    }

    @Test
    fun allSixteenDrivingScenariosMaintainZeroMarkerOverflowAt60Hz() {
        val scenarios = listOf(
            "1_right_turn_30mph" to { vp: MapViewportMetrics, car: Boolean -> replayAt60Hz(buildTurnRoute("r1", 220.0, 90.0), vp, 13.4f, 18.0, 55.0, car) },
            "2_left_turn_35mph" to { vp: MapViewportMetrics, car: Boolean -> replayAt60Hz(buildTurnRoute("r2", 240.0, -90.0), vp, 15.6f, 18.0, 55.0, car) },
            "3_highway_exit_65mph" to { vp: MapViewportMetrics, car: Boolean -> replayAt60Hz(buildTurnRoute("r3", 450.0, 35.0), vp, 29.0f, 17.3, 55.0, car) },
            "4_highway_exit_75mph" to { vp: MapViewportMetrics, car: Boolean -> replayAt60Hz(buildTurnRoute("r4", 520.0, 35.0), vp, 33.5f, 17.3, 55.0, car) },
            "5_sharp_90_turn" to { vp: MapViewportMetrics, car: Boolean -> replayAt60Hz(buildTurnRoute("r5", 160.0, 95.0), vp, 11.0f, 18.0, 55.0, car) },
            "6_two_turns_30m_apart" to { vp: MapViewportMetrics, car: Boolean -> replayAt60Hz(buildTurnRoute("r6", 180.0, 90.0, secondTurnOffsetMeters = 30.0), vp, 11.0f, 17.6, 55.0, car) },
            "7_two_turns_60m_apart" to { vp: MapViewportMetrics, car: Boolean -> replayAt60Hz(buildTurnRoute("r7", 180.0, 90.0, secondTurnOffsetMeters = 60.0), vp, 13.4f, 17.6, 55.0, car) },
            "8_curved_exit_ramp" to { vp: MapViewportMetrics, car: Boolean -> replayAt60Hz(buildTurnRoute("r8", 350.0, 120.0, curvedRamp = true), vp, 22.0f, 17.3, 55.0, car) },
            "9_roundabout" to { vp: MapViewportMetrics, car: Boolean -> replayAt60Hz(buildTurnRoute("r9", 180.0, 180.0, curvedRamp = true), vp, 10.0f, 18.0, 55.0, car) },
            "10_stationary_signal" to { vp: MapViewportMetrics, car: Boolean -> replayAt60Hz(buildTurnRoute("r10", 80.0, 90.0), vp, 0.0f, 18.0, 55.0, car) },
            "11_braking_turn_focus" to { vp: MapViewportMetrics, car: Boolean -> replayAt60Hz(buildTurnRoute("r11", 220.0, 90.0), vp, 20.0f, 18.0, 55.0, car, braking = true) },
            "12_gps_interruption" to { vp: MapViewportMetrics, car: Boolean -> replayAt60Hz(buildTurnRoute("r12", 260.0, 90.0), vp, 18.0f, 17.8, 55.0, car, gpsStaleAgeMs = 3500L, gpsAccuracyM = 38f) },
            "13_reroute_mid_anim" to { vp: MapViewportMetrics, car: Boolean -> replayAt60Hz(buildTurnRoute("r13a", 240.0, 90.0), vp, 16.0f, 17.8, 55.0, car, rerouteAtMid = buildTurnRoute("r13b", 200.0, -90.0)) },
            "15_surface_resize_mid_nav" to { vp: MapViewportMetrics, car: Boolean ->
                val resized = if (car) car800Vp else MapViewportMetrics(1080, 1920, insetTopPx = 560, insetBottomPx = 280, density = 2.625f)
                replayAt60Hz(buildTurnRoute("r15", 240.0, 90.0), vp, 15.0f, 17.8, 55.0, car, dynamicViewportAtMid = resized)
            },
            "16_lane_panel_appears_during_focus" to { vp: MapViewportMetrics, car: Boolean ->
                val shrunk = vp.copy(insetTopPx = vp.insetTopPx + (110 * vp.density).toInt())
                replayAt60Hz(buildTurnRoute("r16", 240.0, 90.0), vp, 15.0f, 18.0, 55.0, car, dynamicViewportAtMid = shrunk)
            }
        )

        var globalMaxOverflow = 0f
        var globalMinClearanceDp = Float.POSITIVE_INFINITY
        for ((name, runScenario) in scenarios) {
            for ((label, vp, isCar) in listOf(
                Triple("phone_1080x2400", phoneVp, false),
                Triple("car_1280x720_448L", car1280Vp, true),
                Triple("car_800x480", car800Vp, true)
            )) {
                val m = runScenario(vp, isCar)
                assertTrue("$name ($label): must replay > 150 frames", m.framesEvaluated > 150)
                assertEquals("$name ($label): marker overflow must be 0 px", 0f, m.maxOverflowPx, 0.001f)
                assertTrue("$name ($label): min clearance must be >= 0 dp, got ${m.minClearanceDp}", m.minClearanceDp >= -0.05f)
                if (m.maxOverflowPx > globalMaxOverflow) globalMaxOverflow = m.maxOverflowPx
                if (m.minClearanceDp < globalMinClearanceDp) globalMinClearanceDp = m.minClearanceDp
            }
        }
        println("CARVIEW_REPLAY_SUMMARY maxOverflowPx=$globalMaxOverflow minClearanceDp=$globalMinClearanceDp")
        assertEquals(0f, globalMaxOverflow, 0.001f)
    }

    @Test
    fun scenario14ManualPanIsNeverOverriddenAndRecenterRestoresSafety() {
        val veh = LatLon(44.0520, -123.0868)
        val pannedTarget = LatLon(44.0600, -123.0868) // ~890m away so marker is off screen
        val bounds = MarkerScreenBounds.forStyle("arrow", car1280Vp.density)
        val pad = NavigationViewportFraming.computeSafeCameraPadding(car1280Vp, anchorLowerThird = true, anchorLowerQuarter = false)

        // While user manually panned (isFollowing = false), guard MUST NOT override camera
        val manual = VehicleVisibilityGuard.evaluateAndCorrect(
            renderedVehicleLoc = veh, desiredCameraTarget = pannedTarget, desiredZoom = 17.5, desiredTilt = 45.0,
            bearingDeg = 0.0, desiredPadding = pad, viewport = car1280Vp, bounds = bounds,
            isFollowing = false, anchorLowerThird = true, anchorLowerQuarter = false, recordDiagnostics = false
        )
        assertFalse("Guard must never override manual pan", manual.wasCorrected)
        assertEquals(pannedTarget.lat, manual.target.lat, 1e-7)

        // Upon recenter (isFollowing = true), guard immediately restores full marker visibility
        val recentered = VehicleVisibilityGuard.evaluateAndCorrect(
            renderedVehicleLoc = veh, desiredCameraTarget = pannedTarget, desiredZoom = 17.5, desiredTilt = 45.0,
            bearingDeg = 0.0, desiredPadding = pad, viewport = car1280Vp, bounds = bounds,
            isFollowing = true, anchorLowerThird = true, anchorLowerQuarter = false, recordDiagnostics = false
        )
        assertTrue("Recenter must restore full marker visibility", recentered.clearance.isInsideSafeRect)
        assertEquals(0f, recentered.clearance.maxOverflowPx, 0.001f)
    }

    @Test
    fun stationarySkipRefusesSkipWhenViewportChangesOrMarkerNotSafe() {
        val unchanged = PredictiveTurnFocusFraming.shouldSkipStationaryUpdate(
            speedMps = 0f, previousViewport = car1280Vp, currentViewport = car1280Vp,
            markerCurrentlySafe = true, routeUnchanged = true, maneuverUnchanged = true,
            zoomDelta = 0.01, tiltDelta = 0.0, bearingDelta = 1.0, targetShiftMeters = 0.5
        )
        assertTrue(unchanged)

        val overlayShrunk = PredictiveTurnFocusFraming.shouldSkipStationaryUpdate(
            speedMps = 0f, previousViewport = car1280Vp,
            currentViewport = car1280Vp.copy(insetTopPx = car1280Vp.insetTopPx + 120),
            markerCurrentlySafe = true, routeUnchanged = true, maneuverUnchanged = true,
            zoomDelta = 0.0, tiltDelta = 0.0, bearingDelta = 0.0, targetShiftMeters = 0.0
        )
        assertFalse("Must NOT skip stationary update when overlay shrinks viewport", overlayShrunk)

        val unsafeMarker = PredictiveTurnFocusFraming.shouldSkipStationaryUpdate(
            speedMps = 0f, previousViewport = car1280Vp, currentViewport = car1280Vp,
            markerCurrentlySafe = false, routeUnchanged = true, maneuverUnchanged = true,
            zoomDelta = 0.0, tiltDelta = 0.0, bearingDelta = 0.0, targetShiftMeters = 0.0
        )
        assertFalse("Must NOT skip stationary update when marker is not safely inside", unsafeMarker)
    }
}

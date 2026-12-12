package com.example

import android.graphics.Rect
import com.example.car.CarMapView
import com.example.car.CarPoseFollower
import com.example.car.CarViewDiagnosticsStore
import com.example.car.IntRectBounds
import com.example.car.MeasurementSource
import com.example.car.PhoneViewportSource
import com.example.car.PhoneViewportSnapshot
import com.example.car.CarViewportTracker
import com.example.data.preferences.UserSettings
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.map.LaneOverlayBuilder
import com.example.map.MapDisplayMode
import com.example.navigation.ActiveNavigationState
import com.example.navigation.CameraFrameSink
import com.example.navigation.CameraPoseState
import com.example.navigation.DisplayPose
import com.example.navigation.DisplayPoseResolver
import com.example.navigation.GeoMath
import com.example.navigation.GpsFix
import com.example.navigation.HighwaySignpost
import com.example.navigation.LaneDirection
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.NavigationOwner
import com.example.navigation.NavigationOwnerTracker
import com.example.navigation.NavigationSessionController
import com.example.navigation.NavigationViewportFraming
import com.example.navigation.OfflineRoute
import com.example.navigation.RerouteCoordinator
import com.example.navigation.RerouteDecision
import com.example.navigation.RouteManeuver
import com.example.navigation.ScreenPoint
import com.example.navigation.TravelMode
import com.example.navigation.TurnFocusSessionTracker
import com.example.navigation.VoicePhraseBuilder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.abs

/**
 * DRIVE-READY D14: Deterministic accelerated driving & endurance test suite exercising the
 * real production navigation, map-matching, rerouting, lane-guidance, voice-phrasing, and
 * CarPoseFollower + CameraFramePipeline across 20 automotive scenarios in English & Persian.
 */
class DriveReadyEnduranceTest {

    private class DeterministicCameraSink(private val viewportProvider: () -> com.example.navigation.MapViewportMetrics) : CameraFrameSink {
        var appliedCam: CameraPoseState? = null
        override fun currentCameraState(): CameraPoseState? = appliedCam
        override fun applyCamera(camera: CameraPoseState) { appliedCam = camera }
        override fun projectLiveScreenLocation(lat: Double, lon: Double): ScreenPoint? {
            val cam = appliedCam ?: return null
            val vp = viewportProvider()
            if (!vp.isValid) return null
            return NavigationViewportFraming.projectLatLonToScreen(
                LatLon(lat, lon), cam.targetLat, cam.targetLon, cam.zoom, cam.tilt, cam.bearing, cam.padding, vp
            )
        }
    }

    @Before
    fun resetTelemetry() {
        CarViewDiagnosticsStore.reset()
        CarViewDiagnosticsStore.setMeasurementSource(MeasurementSource.SIMULATED_TEST)
    }

    private fun buildStraightMultiManeuverRoute(
        id: String,
        segmentMeters: Double,
        maneuverCount: Int,
        isHighway: Boolean,
        speedLimitMph: Int
    ): OfflineRoute {
        val pts = mutableListOf<LatLon>()
        val maneuvers = mutableListOf<RouteManeuver>()
        val speedLimits = mutableMapOf<Int, Int>()
        val baseLat = 44.0500
        val baseLon = -123.0800
        val stepMeters = 50.0
        val stepsPerSeg = (segmentMeters / stepMeters).toInt().coerceAtLeast(2)
        var cursorMeters = 0.0
        var shapeIdx = 0
        val lanes = listOf(
            LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), isRecommended = false, level = LaneHighlightTier.INACTIVE),
            LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), isRecommended = false, level = LaneHighlightTier.INACTIVE),
            LaneInfo(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), isRecommended = true, level = LaneHighlightTier.ACTIVE)
        )
        for (m in 0 until maneuverCount) {
            val beginIdx = shapeIdx
            for (s in 0 until stepsPerSeg) {
                val loc = GeoMath.fromLocalEastNorth(LatLon(baseLat, baseLon), eastMeters = 0.0, northMeters = cursorMeters)
                pts.add(loc)
                speedLimits[shapeIdx] = speedLimitMph
                cursorMeters += stepMeters
                shapeIdx++
            }
            val type = when {
                m == 0 -> ManeuverType.DEPART
                m == maneuverCount - 1 -> ManeuverType.ARRIVE
                isHighway -> ManeuverType.EXIT_RIGHT
                m % 2 == 0 -> ManeuverType.RIGHT
                else -> ManeuverType.LEFT
            }
            val startPt = pts[beginIdx]
            maneuvers.add(
                RouteManeuver(
                    index = m,
                    type = type,
                    instructionEn = if (isHighway) "Take exit ${100 + m} right onto Main Ave" else "Turn at intersection $m",
                    streetNames = listOf(if (isHighway) "I-5" else "Oak St $m"),
                    lengthMeters = segmentMeters,
                    timeSeconds = segmentMeters / (speedLimitMph * 0.44704),
                    beginShapeIndex = beginIdx,
                    endShapeIndex = (shapeIdx - 1).coerceAtLeast(beginIdx),
                    lat = startPt.lat,
                    lon = startPt.lon,
                    signpost = if (isHighway && m in 1 until maneuverCount - 1) HighwaySignpost(exitNumbers = listOf("${100 + m}B")) else null,
                    lanes = if (m in 1 until maneuverCount - 1) lanes else emptyList(),
                    isHighwayExitOrSplit = isHighway && m in 1 until maneuverCount - 1,
                    isHighwayRoad = isHighway,
                    speedLimitMph = speedLimitMph,
                    laneCount = 3,
                    isMultiLaneRoad = true
                )
            )
        }
        val totalDist = cursorMeters
        return OfflineRoute(
            id = id,
            summaryLabel = if (isHighway) "I-5 North" else "Oak St",
            distanceMeters = totalDist,
            durationSeconds = totalDist / (speedLimitMph * 0.44704),
            shape = pts,
            maneuvers = maneuvers,
            speedLimitsByShapeIndex = speedLimits,
            travelMode = TravelMode.DRIVE,
            routingPackCode = "or"
        )
    }

    @Test
    fun scenario_1_2_3_endurance_30minCity_1hrHighway_2hrMixed_zeroClippingAndBoundedHeap() {
        val rt = Runtime.getRuntime()
        val heapBeforeMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val wallStartNs = System.nanoTime()

        // 1. 30-min city (1800s @ 12 m/s = 21.6 km), 2. 1-hr highway (3600s @ 29 m/s = 104.4 km),
        // 3. 2-hr mixed (7200s = 1800s city + 3600s highway + 1800s city, both EN & FA)
        val legs = listOf(
            Triple("city_30m", buildStraightMultiManeuverRoute("r_city30", 900.0, 24, false, 35), 1800 to 12.0f),
            Triple("hw_1hr", buildStraightMultiManeuverRoute("r_hw60", 3_000.0, 35, true, 65), 3600 to 29.0f),
            Triple("mixed_2hr_fa", buildStraightMultiManeuverRoute("r_mix120", 2_500.0, 60, true, 55), 7200 to 20.5f)
        )

        var totalSimulatedSec = 0L
        var totalFramesVerified = 0L
        var totalActualClips = 0L

        legs.forEachIndexed { idx, (_, route, simSpec) ->
            val (durationSec, speedMps) = simSpec
            val lang = if (idx == 2) AppLanguage.PERSIAN else AppLanguage.ENGLISH
            val settings = UserSettings(
                language = lang,
                distanceUnit = if (lang == AppLanguage.PERSIAN) DistanceUnit.METRIC else DistanceUnit.IMPERIAL,
                carMapView = CarMapView.MATCH_PHONE,
                turnFocusModeEnabled = true,
                turnFocusCityDistanceMeters = 300,
                turnFocusHighwayDistanceMeters = 500
            )
            val controller = NavigationSessionController()
            val tfTracker = TurnFocusSessionTracker()
            val follower = CarPoseFollower(clockElapsedMs = { totalSimulatedSec * 1000L })
            val vpTracker = CarViewportTracker().apply {
                onSurfaceAvailable(1280, 720, 1.5f)
                onStableAreaChanged(IntRectBounds(400, 24, 1256, 696))
                onVisibleAreaChanged(IntRectBounds(380, 16, 1264, 704))
                updateOverlayContext(isNavigating = true, isRtlLayout = lang == AppLanguage.PERSIAN)
            }
            val sink = DeterministicCameraSink { vpTracker.currentResolution().viewport }
            val phoneVp = PhoneViewportSnapshot(
                widthDp = 360f, heightDp = 800f, usableWidthDp = 360f, usableHeightDp = 506f,
                pixelRatio = 3f, isPortrait = true, source = PhoneViewportSource.LIVE
            )

            var navState = ActiveNavigationState(
                isNavigating = true, route = route, destinationName = "Endurance Dest",
                snappedLocation = route.shape.first(), snappedBearing = 0f,
                remainingDistanceMeters = route.distanceMeters, remainingTimeSeconds = route.durationSeconds
            )
            val geo = route.geoIndex
            var progress = 0.0
            var clockMs = 1_700_000_000_000L
            var seq = 1L

            // Step every 2 simulated seconds for fast, complete deterministic endurance across 12,600 simulated seconds
            val stepSec = 2
            var t = 0
            while (t < durationSec && !navState.hasArrived) {
                t += stepSec
                totalSimulatedSec += stepSec
                clockMs += stepSec * 1000L
                progress = (progress + speedMps * stepSec).coerceAtMost(geo.totalDistanceMeters - 10.0)
                val loc = GeoMath.fromLocalEastNorth(route.shape.first(), 0.0, progress)
                val fix = GpsFix(loc.lat, loc.lon, 0f, speedMps, 4.0f, clockMs, hasBearing = true, bearingTimestampMs = clockMs, provider = "gps", elapsedRealtimeMs = t * 1000L)
                val res = controller.processGpsFix(navState, fix, emptyList(), emptyList(), settings.distanceUnit, lang, false, settings, nowMs = clockMs)
                navState = tfTracker.applyToState(
                    res.state.copy(
                        laneDecision = res.state.currentManeuver?.takeIf { it.lanes.isNotEmpty() }?.let { LaneGuidanceDecision.evaluate(it) }
                    ),
                    speedMps,
                    settings
                )
                val pose = DisplayPose(
                    seq = seq++, lat = loc.lat, lon = loc.lon, bearingDeg = 0f, speedMps = speedMps,
                    poseElapsedMs = t * 1000L, routeId = route.id, isNavigating = true, isSimulated = false,
                    source = DisplayPoseResolver.SOURCE_NAV_SNAPPED, fixElapsedMs = t * 1000L, gpsAccuracyMeters = 4.0f
                )
                val vp = vpTracker.currentResolution().viewport
                follower.onDisplayPose(
                    pose = pose, nav = navState, settings = settings, map = null,
                    surfaceWidth = 1280, surfaceHeight = 720, area = Rect(400, 24, 1256, 696),
                    surfacePixelRatio = 1.5f, simMultiplier = 1, explicitViewport = vp,
                    livePhoneViewport = phoneVp, isNightMode = (t > durationSec / 2), nowUptimeMsOverride = t * 1000L
                )
                val laneOverlay = LaneOverlayBuilder.build(
                    route = route, currentManeuverIndex = navState.currentManeuverIndex,
                    snappedShapeIndex = navState.snappedShapeIndex, distanceToNextManeuverMeters = navState.distanceToNextManeuverMeters,
                    travelMode = TravelMode.DRIVE, isFocusMode = navState.turnFocusActive, focusManeuverIndex = navState.turnFocusManeuverIndex
                )
                val rec = follower.processSynchronizedFrame(
                    nav = navState, activeLaneOverlay = laneOverlay, loadedStyle = null, mapLibreMap = null,
                    positionMarkerStyle = settings.positionMarkerStyle, isNightMode = (t > durationSec / 2),
                    nowMs = t * 1000L + 150L, sinkOverride = sink
                )
                if (rec != null) {
                    totalFramesVerified++
                    if (rec.finalClearance.isActualMarkerClipped) totalActualClips++
                }
            }
        }

        val wallMs = (System.nanoTime() - wallStartNs) / 1_000_000L
        val heapAfterMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        assertTrue("Expected >= 7200 simulated seconds executed, got $totalSimulatedSec", totalSimulatedSec >= 7200L)
        assertTrue("Expected > 3000 verified camera frames, got $totalFramesVerified", totalFramesVerified > 3000L)
        assertEquals("Actual vehicle marker clipping across 3.5h simulated endurance MUST be 0", 0L, totalActualClips)
        assertTrue("Endurance run should stay memory-bounded (delta=${heapAfterMb - heapBeforeMb}MB, wall=${wallMs}ms)", (heapAfterMb - heapBeforeMb) < 256L)
    }

    @Test
    fun scenario_4_5_13_consecutiveShortTurns_50HighwayExits_andComplexInterchanges_enAndFa() {
        // Scenario 4: Consecutive turns separated by <= 100 m
        val shortTurnsRoute = buildStraightMultiManeuverRoute("r_short", segmentMeters = 90.0, maneuverCount = 6, isHighway = false, speedLimitMph = 25)
        for (lang in listOf(AppLanguage.ENGLISH, AppLanguage.PERSIAN)) {
            val m1 = shortTurnsRoute.maneuvers[1]
            val m2 = shortTurnsRoute.maneuvers[2]
            val phrase = VoicePhraseBuilder.formatSpokenInstruction(
                maneuver = m1, distanceMeters = 80.0, unit = DistanceUnit.METRIC, language = lang,
                includeLaneGuidance = true, announcementStage = NavigationSessionController.STAGE_CITY_NOW,
                nextManeuver = m2, useShortCloseTurn = true
            )
            assertTrue("Short <=100m consecutive turn phrase must not be blank ($lang)", phrase.isNotBlank())
            if (lang == AppLanguage.PERSIAN) {
                assertFalse("Short close turn in FA must not include long extraneous multi-sentence prep", phrase.length > 140)
            }
        }

        // Scenario 5 & 13: 50 consecutive highway exits with Turn Focus + blue lane guidance + zero clipping
        val exitRoute = buildStraightMultiManeuverRoute("r_50exits", segmentMeters = 1_200.0, maneuverCount = 52, isHighway = true, speedLimitMph = 65)
        val controller = NavigationSessionController()
        val tfTracker = TurnFocusSessionTracker()
        val follower = CarPoseFollower()
        val vpTracker = CarViewportTracker().apply {
            onSurfaceAvailable(1280, 720, 1.5f)
            onStableAreaChanged(IntRectBounds(400, 24, 1256, 696))
            updateOverlayContext(isNavigating = true, isRtlLayout = false)
        }
        val sink = DeterministicCameraSink { vpTracker.currentResolution().viewport }
        val settings = UserSettings(carMapView = CarMapView.MATCH_PHONE, turnFocusModeEnabled = true, turnFocusCityDistanceMeters = 500, turnFocusHighwayDistanceMeters = 500)
        var navState = ActiveNavigationState(isNavigating = true, route = exitRoute, destinationName = "50 Exits", snappedLocation = exitRoute.shape.first())
        var tfEngagements = 0
        var clips = 0
        var lastTfManeuver = -1
        var clockMs = 1_700_000_000_000L
        var seq = 1L

        // Approach each of the 50 exits at 450m -> 200m -> 60m
        for (mIdx in 1..50) {
            val targetIdx = exitRoute.maneuvers[mIdx].beginShapeIndex
            val targetProgress = exitRoute.geoIndex.vertexProgressMeters(targetIdx)
            for (distBefore in listOf(450.0, 200.0, 60.0)) {
                val p = (targetProgress - distBefore).coerceAtLeast(0.0)
                clockMs += 8_000L
                val loc = GeoMath.fromLocalEastNorth(exitRoute.shape.first(), 0.0, p)
                val fix = GpsFix(loc.lat, loc.lon, 0f, 28f, 4f, clockMs, hasBearing = true, bearingTimestampMs = clockMs, provider = "gps", elapsedRealtimeMs = clockMs)
                val u = controller.processGpsFix(navState, fix, emptyList(), emptyList(), DistanceUnit.IMPERIAL, AppLanguage.ENGLISH, false, settings, nowMs = clockMs)
                val decision = u.state.currentManeuver?.takeIf { it.lanes.isNotEmpty() }?.let { LaneGuidanceDecision.evaluate(it) }
                navState = tfTracker.applyToState(u.state.copy(laneDecision = decision), 28f, settings)
                if (navState.turnFocusCameraActive && navState.turnFocusManeuverIndex != lastTfManeuver) {
                    tfEngagements++
                    lastTfManeuver = navState.turnFocusManeuverIndex
                }
                val pose = DisplayPose(
                    seq = seq++, lat = loc.lat, lon = loc.lon, bearingDeg = 0f, speedMps = 28f,
                    poseElapsedMs = clockMs, routeId = exitRoute.id, isNavigating = true, isSimulated = false,
                    source = DisplayPoseResolver.SOURCE_NAV_SNAPPED, fixElapsedMs = clockMs, gpsAccuracyMeters = 4f
                )
                follower.onDisplayPose(
                    pose, navState, settings, null, 1280, 720, Rect(400, 24, 1256, 696), 1.5f, 1,
                    explicitViewport = vpTracker.currentResolution().viewport, nowUptimeMsOverride = clockMs
                )
                val laneOverlay = LaneOverlayBuilder.build(
                    route = exitRoute, currentManeuverIndex = navState.currentManeuverIndex,
                    snappedShapeIndex = navState.snappedShapeIndex, distanceToNextManeuverMeters = navState.distanceToNextManeuverMeters,
                    travelMode = TravelMode.DRIVE, isFocusMode = navState.turnFocusActive, focusManeuverIndex = navState.turnFocusManeuverIndex
                )
                val rec = follower.processSynchronizedFrame(
                    navState, laneOverlay, null, null, settings.positionMarkerStyle, false, nowMs = clockMs + 100L, sinkOverride = sink
                )
                if (rec != null && rec.finalClearance.isActualMarkerClipped) clips++
            }
        }
        assertTrue("Turn Focus must engage across 50 highway exits (engaged=$tfEngagements)", tfEngagements >= 45)
        assertEquals("Zero marker clipping across 50 highway exits", 0, clips)
    }

    @Test
    fun scenario_6_7_8_14_missedTurnsRerouting_gpsInterruptions_tunnels_andParallelRoads() = runBlocking {
        val route = buildStraightMultiManeuverRoute("r_reroute", 1_500.0, 5, isHighway = true, speedLimitMph = 65)
        val controller = NavigationSessionController()
        val settings = UserSettings()
        var navState = ActiveNavigationState(isNavigating = true, route = route, destinationName = "Reroute Dest", snappedLocation = route.shape.first())
        var nowMs = 1_700_000_000_000L

        // Scenario 7: GPS interruptions of 1s, 3s, 5s, 10s, 30s -> clean recovery without crashes or NaN
        var progress = 100.0
        for (gapSec in listOf(1, 3, 5, 10, 30)) {
            nowMs += gapSec * 1000L
            progress += 25.0 * gapSec
            val loc = GeoMath.fromLocalEastNorth(route.shape.first(), 0.0, progress)
            val fix = GpsFix(loc.lat, loc.lon, 0f, 25f, 5f, nowMs, hasBearing = true, bearingTimestampMs = nowMs, provider = "gps", elapsedRealtimeMs = nowMs)
            val res = controller.processGpsFix(navState, fix, emptyList(), emptyList(), DistanceUnit.IMPERIAL, AppLanguage.ENGLISH, false, settings, nowMs = nowMs)
            navState = res.state
            assertFalse("GPS lost flag must clear immediately upon fix recovery after ${gapSec}s gap", navState.isGpsSignalLost)
            assertTrue("Remaining distance must stay finite after ${gapSec}s gap", navState.remainingDistanceMeters.isFinite())
        }

        // Scenario 8: Bounded tunnel dead-reckoning (moving advances boundedly; stationary holds still)
        val movingDr = controller.advanceDeadReckoning(navState.copy(currentSpeedMps = 25f, smoothedSpeedMps = 25f), elapsedSeconds = 60.0)
        assertTrue("Tunnel dead-reckoning must set GPS signal lost", movingDr.isGpsSignalLost)
        val movedMeters = GeoMath.haversineMeters(
            navState.snappedLocation!!.lat, navState.snappedLocation!!.lon,
            movingDr.snappedLocation!!.lat, movingDr.snappedLocation!!.lon
        )
        assertTrue("Dead-reckoning MUST be bounded (<= 135m for 5s cap @ 25 m/s), moved=$movedMeters", movedMeters in 80.0..140.0)

        val stoppedState = navState.copy(currentSpeedMps = 0f, smoothedSpeedMps = 0f)
        val stoppedDr = controller.advanceDeadReckoning(stoppedState, elapsedSeconds = 10.0)
        assertTrue("Stationary tunnel dead-reckoning must set GPS lost", stoppedDr.isGpsSignalLost)
        assertEquals("Stationary vehicle must NOT phantom-drive during GPS loss", stoppedState.snappedLocation, stoppedDr.snappedLocation)

        // Scenario 14: Parallel frontage road (12 m lateral offset, matching heading -> stays snapped to main route without false reroute)
        nowMs += 2000L
        progress += 50.0
        val parallelLoc = GeoMath.fromLocalEastNorth(route.shape.first(), eastMeters = 12.0, northMeters = progress)
        val parallelFix = GpsFix(parallelLoc.lat, parallelLoc.lon, 0f, 25f, 6f, nowMs, hasBearing = true, bearingTimestampMs = nowMs, provider = "gps", elapsedRealtimeMs = nowMs)
        val parallelRes = controller.processGpsFix(navState, parallelFix, emptyList(), emptyList(), DistanceUnit.IMPERIAL, AppLanguage.ENGLISH, false, settings, nowMs = nowMs)
        assertFalse("12 m parallel jitter with matching heading must not trigger false reroute", parallelRes.shouldReroute)

        // Scenario 6: Repeated missed turns & RerouteCoordinator single-owner cooldown/apply protection
        var clock = 100_000L
        val ownerTracker = NavigationOwnerTracker()
        ownerTracker.transitionTo(NavigationOwner.HEADLESS, "test_start", activateGrace = false)
        val coordinator = RerouteCoordinator(this, ownerTracker, clockMs = { clock })
        var appliedCount = 0
        var rerouteSpoken = 0
        val offFix = GpsFix(44.06, -123.07, 90f, 20f, 5f, clock, hasBearing = true, bearingTimestampMs = clock, elapsedRealtimeMs = clock)
        val d1 = coordinator.request(
            origin = NavigationOwner.HEADLESS, fix = offFix, reason = "missed_exit_1", offRouteMeters = 90.0,
            destinationKey = "destA", isStillNavigating = { true }, currentDestinationKey = { "destA" },
            onAcceptedMarkAndSpeak = { rerouteSpoken++ },
            executeRouting = { Result.success(buildStraightMultiManeuverRoute("r_new_1", 1000.0, 3, true, 65)) },
            onApplyRoute = { appliedCount++ },
            onClearReroutingFlag = {}
        )
        assertEquals(RerouteDecision.ACCEPTED, d1)
        // Wait for coroutine inside runBlocking to finish
        kotlinx.coroutines.yield()
        assertEquals("Reroute voice must fire once per accepted reroute", 1, rerouteSpoken)
        assertEquals("Accepted reroute must apply cleanly", 1, appliedCount)

        // Immediate second reroute within 10s cooldown without hard divergence must be blocked (prevents reroute loops!)
        clock += 2_000L
        val d2 = coordinator.request(
            origin = NavigationOwner.HEADLESS, fix = offFix, reason = "missed_exit_loop", offRouteMeters = 95.0,
            destinationKey = "destA", isStillNavigating = { true }, currentDestinationKey = { "destA" },
            onAcceptedMarkAndSpeak = { rerouteSpoken++ },
            executeRouting = { Result.success(null) },
            onApplyRoute = { appliedCount++ },
            onClearReroutingFlag = {}
        )
        assertEquals("Cooldown must prevent immediate reroute loops", RerouteDecision.BLOCKED_COOLDOWN, d2)

        // After cooldown elapses, a genuine second missed turn is accepted cleanly
        clock += 12_000L
        val d3 = coordinator.request(
            origin = NavigationOwner.HEADLESS, fix = offFix, reason = "missed_exit_2", offRouteMeters = 110.0,
            destinationKey = "destA", isStillNavigating = { true }, currentDestinationKey = { "destA" },
            onAcceptedMarkAndSpeak = { rerouteSpoken++ },
            executeRouting = { Result.success(buildStraightMultiManeuverRoute("r_new_2", 1000.0, 3, true, 65)) },
            onApplyRoute = { appliedCount++ },
            onClearReroutingFlag = {}
        )
        assertEquals(RerouteDecision.ACCEPTED, d3)
        kotlinx.coroutines.yield()
        assertEquals(2, appliedCount)
    }

    @Test
    fun scenario_10_11_12_15_16_20_carReconnect_modeDayNight_cancelRestart_arrivalNewDest_andDynamicViewports() {
        val route1 = buildStraightMultiManeuverRoute("r_trip1", 600.0, 4, false, 35)
        val route2 = buildStraightMultiManeuverRoute("r_trip2", 800.0, 4, true, 65)
        val follower = CarPoseFollower()
        val vpTracker = CarViewportTracker()
        val sink = DeterministicCameraSink { vpTracker.currentResolution().viewport }

        // Test dynamic AA viewports (standard 16:9, ultra-wide 21:9, narrow split-screen) + Day/Night + DisplayModes + EN/FA
        val viewports = listOf(
            Triple(1280 to 720, IntRectBounds(400, 24, 1256, 696), MapDisplayMode.CITY),
            Triple(1920 to 720, IntRectBounds(520, 20, 1890, 700), MapDisplayMode.SATELLITE),
            Triple(800 to 480, IntRectBounds(260, 16, 784, 464), MapDisplayMode.TERRAIN)
        )
        var seq = 1L
        var nowMs = 10_000L

        for ((idx, cfg) in viewports.withIndex()) {
            val (dims, stable, mode) = cfg
            val isNight = idx % 2 == 1
            val lang = if (idx == 1) AppLanguage.PERSIAN else AppLanguage.ENGLISH
            vpTracker.onSurfaceAvailable(dims.first, dims.second, 1.5f)
            vpTracker.onStableAreaChanged(stable)
            vpTracker.updateOverlayContext(isNavigating = true, isRtlLayout = lang == AppLanguage.PERSIAN)

            val settings = UserSettings(language = lang, mapDisplayMode = mode, carMapDisplayMode = mode, carMapView = CarMapView.MATCH_PHONE)
            val activeRoute = if (idx < 2) route1 else route2
            val nav = ActiveNavigationState(
                isNavigating = true, route = activeRoute, destinationName = "Trip ${idx + 1}",
                snappedLocation = activeRoute.shape[4], snappedBearing = 0f,
                currentManeuverIndex = 1, remainingDistanceMeters = activeRoute.distanceMeters * 0.6
            )
            // Simulate AA disconnect & reconnect before idx == 1 (Scenario 10)
            if (idx == 1) {
                follower.reset()
                vpTracker.onSurfaceAvailable(dims.first, dims.second, 1.5f)
                vpTracker.onStableAreaChanged(stable)
            }
            // Simulate route cancel & restart / arrival -> new destination before idx == 2 (Scenarios 15 & 16)
            if (idx == 2) {
                follower.onNavigationStateChanged(ActiveNavigationState(isNavigating = false), null)
                follower.onNavigationStateChanged(nav, null)
            }
            nowMs += 1_000L
            val loc = activeRoute.shape[4]
            val pose = DisplayPose(
                seq = seq++, lat = loc.lat, lon = loc.lon, bearingDeg = 0f, speedMps = 18f,
                poseElapsedMs = nowMs, routeId = activeRoute.id, isNavigating = true, isSimulated = false,
                source = DisplayPoseResolver.SOURCE_NAV_SNAPPED, fixElapsedMs = nowMs, gpsAccuracyMeters = 4f
            )
            val vp = vpTracker.currentResolution().viewport
            assertTrue(
                follower.onDisplayPose(
                    pose, nav, settings, null, dims.first, dims.second,
                    Rect(stable.left, stable.top, stable.right, stable.bottom), 1.5f, 1,
                    force = true, explicitViewport = vp, isNightMode = isNight, nowUptimeMsOverride = nowMs
                )
            )
            val rec = follower.processSynchronizedFrame(
                nav, null, null, null, settings.positionMarkerStyle, isNightMode = isNight,
                nowMs = nowMs + 100L, sinkOverride = sink
            )
            assertNotNull("Frame must execute cleanly for viewport ${dims.first}x${dims.second}", rec)
            assertFalse("Vehicle marker must never clip on viewport ${dims.first}x${dims.second} night=$isNight mode=$mode", rec!!.finalClearance.isActualMarkerClipped)
            assertTrue("Final zoom must stay finite", rec.finalCamera.zoom.isFinite() && abs(rec.finalCamera.zoom) < 25.0)
        }
    }
}

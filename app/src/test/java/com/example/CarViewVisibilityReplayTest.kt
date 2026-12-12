package com.example

import android.graphics.Rect
import com.example.car.CarMapView
import com.example.car.CarPoseFollower
import com.example.car.CarViewDiagnosticsStore
import com.example.car.MeasurementSource
import com.example.data.preferences.UserSettings
import com.example.map.LaneDisplayShiftController
import com.example.navigation.ActiveNavigationState
import com.example.navigation.CameraFollowController
import com.example.navigation.CameraFramePipeline
import com.example.navigation.CameraFrameSink
import com.example.navigation.CameraPoseState
import com.example.navigation.DisplayPose
import com.example.navigation.DisplayPoseResolver
import com.example.navigation.GeoMath
import com.example.navigation.GpsFix
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.MapViewportMetrics
import com.example.navigation.MarkerScreenBounds
import com.example.navigation.NavigationViewportFraming
import com.example.navigation.OfflineRoute
import com.example.navigation.PredictiveTurnFocusFraming
import com.example.navigation.PredictiveTurnFocusRequest
import com.example.navigation.RouteManeuver
import com.example.navigation.ScreenPoint
import com.example.navigation.SynchronizedFollowAnimator
import com.example.navigation.TurnFocusConfig
import com.example.navigation.TurnFocusSessionTracker
import com.example.navigation.TurnFocusStage
import com.example.navigation.VehicleVisibilityGuard
import com.example.navigation.VisibilityGuardState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/**
 * P1, P2, P3, P8: Production-path 60 Hz vehicle-marker visibility replay tests.
 *
 * - Drives the REAL production pipeline (`TurnFocusSessionTracker` -> `CarPoseFollower` /
 *   `CameraFollowController` + `PredictiveTurnFocusFraming` -> `CameraFramePipeline.processFrame`
 *   -> `SynchronizedFollowAnimator` + `LaneDisplayShiftController` + `VehicleVisibilityGuard`).
 * - NEVER repairs camera frames inside the test harness.
 * - Uses an independent Web Mercator + 3D perspective oracle (`IndependentProjectionOracle`) to
 *   supply live projection callbacks and independently cross-check every displayed frame.
 * - Uses route-progress-based maneuver lifecycle completion (normal nav -> Turn Focus enter ->
 *   approach -> lane-level tightening -> maneuver arrival -> turn rotation -> outgoing alignment ->
 *   Turn Focus completion -> return to normal follow -> >=150 m urban / >=300 m highway post-turn).
 */
class CarViewVisibilityReplayTest {

    private val phoneVp = MapViewportMetrics(1080, 2400, insetTopPx = 560, insetBottomPx = 280, density = 2.625f)
    private val car1280Vp = MapViewportMetrics(1280, 720, insetLeftPx = 448, insetTopPx = 24, insetRightPx = 24, insetBottomPx = 24, density = 1.5f)
    private val car800Vp = MapViewportMetrics(800, 480, insetLeftPx = 256, insetTopPx = 16, insetRightPx = 16, insetBottomPx = 16, density = 1.0f)

    /** Independent Web Mercator + 3D tilt oracle (no calls into NavigationViewportFraming). */
    private object IndependentProjectionOracle {
        private const val VERTICAL_FOV_DEG = 36.86989764584402

        fun project(
            lat: Double,
            lon: Double,
            cam: CameraPoseState,
            vp: MapViewportMetrics
        ): ScreenPoint {
            val world = 512.0 * 2.0.pow(cam.zoom) * vp.density.toDouble()
            fun mx(l: Double) = (l + 180.0) / 360.0
            fun my(phi: Double): Double {
                val c = phi.coerceIn(-85.05112878, 85.05112878)
                val s = sin(Math.toRadians(c))
                return 0.5 - ln((1.0 + s) / (1.0 - s)) / (4.0 * PI)
            }
            val east = (mx(lon) - mx(cam.targetLon)) * world
            val north = -(my(lat) - my(cam.targetLat)) * world
            val b = Math.toRadians(cam.bearing)
            val px = east * cos(b) - north * sin(b)
            val py = -(east * sin(b) + north * cos(b))
            val pad = cam.padding
            val ax = (vp.widthPx + pad[0] - pad[2]) * 0.5
            val ay = (vp.heightPx + pad[1] - pad[3]) * 0.5
            if (cam.tilt < 0.05) return ScreenPoint((ax + px).toFloat(), (ay + py).toFloat())
            val t = Math.toRadians(cam.tilt)
            val camDist = (vp.heightPx * 0.5) / tan(Math.toRadians(VERTICAL_FOV_DEG) * 0.5)
            val denom = (camDist - py * sin(t)).coerceAtLeast(1.0)
            val scale = camDist / denom
            return ScreenPoint((ax + px * scale).toFloat(), (ay + py * cos(t) * scale).toFloat())
        }
    }

    /** Camera sink backed by [IndependentProjectionOracle]; records applied camera without altering it. */
    private class OracleCameraFrameSink(var viewport: MapViewportMetrics) : CameraFrameSink {
        var appliedCamera: CameraPoseState? = null
        var applyCount: Int = 0
        override fun currentCameraState(): CameraPoseState? = appliedCamera
        override fun applyCamera(camera: CameraPoseState) {
            appliedCamera = camera
            applyCount++
        }
        override fun projectLiveScreenLocation(lat: Double, lon: Double): ScreenPoint? {
            val cam = appliedCamera ?: return null
            return IndependentProjectionOracle.project(lat, lon, cam, viewport)
        }
    }

    private data class ScenarioReport(
        val scenario: String,
        val display: String,
        val framesEvaluated: Int,
        val durationSec: Double,
        val sawNormalBefore: Boolean,
        val sawFocusEnter: Boolean,
        val sawLaneLevel: Boolean,
        val sawFocusComplete: Boolean,
        val postManeuverMeters: Double,
        val unsafeCandidateFrames: Int,
        val unsafeDisplayedFrames: Int,
        val correctionsApplied: Int,
        val emergencyCorrections: Int,
        val maxRawOverflowPx: Float,
        val maxFinalOverflowPx: Float,
        val maxActualMarkerOverflowPx: Float,
        val minClearanceDp: Float,
        val maxCorrectionDurationMs: Long,
        val oracleMaxDiffPx: Float
    )

    private fun buildTurnRoute(
        id: String,
        approachMeters: Double,
        turnAngleDeg: Double,
        outgoingMeters: Double = 280.0,
        isHighway: Boolean = false,
        maneuverType: ManeuverType = if (turnAngleDeg >= 0) ManeuverType.RIGHT else ManeuverType.LEFT,
        secondTurnOffsetMeters: Double? = null,
        secondTurnAngleDeg: Double = -90.0,
        curvedRamp: Boolean = false
    ): OfflineRoute {
        val pts = mutableListOf<LatLon>()
        val start = LatLon(44.0500, -123.0900)
        val mLat = GeoMath.metersPerDegreeLat(start.lat)
        val mLon = GeoMath.metersPerDegreeLon(start.lat)
        val steps1 = (approachMeters / 12.0).toInt().coerceAtLeast(8)
        for (i in 0..steps1) {
            pts.add(LatLon(start.lat + (approachMeters * i / steps1) / mLat, start.lon))
        }
        val pivotIdx = pts.lastIndex
        var cur = pts.last()

        val turnRad = Math.toRadians(turnAngleDeg)
        val leg2Meters = secondTurnOffsetMeters ?: outgoingMeters
        val steps2 = (leg2Meters / 10.0).toInt().coerceAtLeast(4)
        for (i in 1..steps2) {
            val frac = i.toDouble() / steps2
            val effAngle = if (curvedRamp) turnRad * frac else turnRad
            val stepM = leg2Meters / steps2
            cur = LatLon(cur.lat + (stepM * cos(effAngle)) / mLat, cur.lon + (stepM * sin(effAngle)) / mLon)
            pts.add(cur)
        }
        val secondPivotIdx = if (secondTurnOffsetMeters != null) pts.lastIndex else -1
        if (secondTurnOffsetMeters != null) {
            val secondRad = Math.toRadians(turnAngleDeg + secondTurnAngleDeg)
            val steps3 = (outgoingMeters / 12.0).toInt().coerceAtLeast(10)
            for (i in 1..steps3) {
                val stepM = outgoingMeters / steps3
                cur = LatLon(cur.lat + (stepM * cos(secondRad)) / mLat, cur.lon + (stepM * sin(secondRad)) / mLon)
                pts.add(cur)
            }
        }

        val maneuvers = mutableListOf(
            RouteManeuver(
                index = 0, type = ManeuverType.DEPART, instructionEn = "Start",
                streetNames = listOf(if (isHighway) "I-5" else "Main St"),
                lengthMeters = approachMeters, timeSeconds = approachMeters / 15.0,
                beginShapeIndex = 0, endShapeIndex = pivotIdx, lat = pts[0].lat, lon = pts[0].lon,
                isHighwayRoad = isHighway
            ),
            RouteManeuver(
                index = 1, type = maneuverType,
                instructionEn = if (isHighway) "Take exit" else "Turn",
                streetNames = listOf(if (isHighway) "Exit 194" else "Oak St"),
                lengthMeters = leg2Meters, timeSeconds = leg2Meters / 15.0,
                beginShapeIndex = pivotIdx,
                endShapeIndex = if (secondPivotIdx > 0) secondPivotIdx else pts.lastIndex,
                lat = pts[pivotIdx].lat, lon = pts[pivotIdx].lon,
                isHighwayRoad = isHighway
            )
        )
        if (secondTurnOffsetMeters != null && secondPivotIdx > 0) {
            maneuvers.add(
                RouteManeuver(
                    index = 2, type = ManeuverType.LEFT, instructionEn = "Then turn left",
                    streetNames = listOf("Pine St"), lengthMeters = outgoingMeters, timeSeconds = 12.0,
                    beginShapeIndex = secondPivotIdx, endShapeIndex = pts.lastIndex,
                    lat = pts[secondPivotIdx].lat, lon = pts[secondPivotIdx].lon
                )
            )
        }
        maneuvers.add(
            RouteManeuver(
                index = maneuvers.size, type = ManeuverType.ARRIVE, instructionEn = "Arrive",
                streetNames = emptyList(), lengthMeters = 0.0, timeSeconds = 0.0,
                beginShapeIndex = pts.lastIndex, endShapeIndex = pts.lastIndex,
                lat = pts.last().lat, lon = pts.last().lon
            )
        )
        val totalDist = approachMeters + leg2Meters + (if (secondTurnOffsetMeters != null) outgoingMeters else 0.0)
        return OfflineRoute(
            id = id, summaryLabel = id, distanceMeters = totalDist,
            durationSeconds = totalDist / 15.0, shape = pts, maneuvers = maneuvers
        )
    }

    /**
     * Drives the REAL production pipeline at 60 Hz until full maneuver lifecycle completes
     * (or bounded safety timeout fails). NEVER repairs camera frames in the test harness!
     */
    private fun runFullLifecycleReplay(
        scenarioName: String,
        displayLabel: String,
        route: OfflineRoute,
        initialVp: MapViewportMetrics,
        speedMps: Float,
        isCar: Boolean,
        isHighway: Boolean = false,
        braking: Boolean = false,
        stationaryThenGoSec: Double = 0.0,
        gpsOutageStartSec: Double? = null,
        gpsOutageDurationSec: Double = 0.0,
        gpsAccuracyM: Float = 4.0f,
        dynamicVpAtFocus: MapViewportMetrics? = null,
        rerouteAtFocus: OfflineRoute? = null,
        allowUnprotectedForNegativeControl: Boolean = false
    ): ScenarioReport {
        val requiredPostTurnM = if (isHighway) 300.0 else 150.0
        val maxSimSeconds = 75.0
        var curRoute = route
        var curVp = initialVp
        val settings = UserSettings(
            is3DView = true,
            carMapView = if (isCar) CarMapView.MATCH_PHONE else CarMapView.NORMAL,
            positionMarkerStyle = "arrow",
            turnFocusModeEnabled = true,
            turnFocusCityDistanceMeters = 320,
            turnFocusHighwayDistanceMeters = 900
        )

        var nowMs = 10_000L
        val sink = OracleCameraFrameSink(curVp)
        val focusTracker = TurnFocusSessionTracker()

        // Production Car pipeline vs production Phone pipeline
        val carFollower = CarPoseFollower(clockElapsedMs = { nowMs })
        val phoneFollowCtrl = CameraFollowController()
        val phoneAnimator = SynchronizedFollowAnimator()
        val phoneLaneShift = LaneDisplayShiftController()
        val phoneGuardState = VisibilityGuardState()
        var phoneAnchorLowerThird = true
        var phoneAnchorLowerQuarter = false
        var phoneWasFocus = false
        var phoneLastFocusStage = TurnFocusStage.NONE
        var phoneLastFocusIdx = -1

        var progressM = 10.0
        var seq = 0L
        var nextPoseMs = nowMs
        var lastFixElapsedMs = nowMs
        var lastFixLoc = curRoute.shape.first()
        var lastFixBearing = 0f
        var lastFixSpeed = if (stationaryThenGoSec > 0.0) 0f else speedMps

        var sawNormalBefore = false
        var sawFocusEnter = false
        var sawLaneLevel = false
        var sawFocusComplete = false
        var rerouteTriggered = false
        var dynamicVpApplied = false

        var frames = 0
        var unsafeCandidates = 0
        var unsafeDisplayed = 0
        var corrections = 0
        var emergencies = 0
        var maxRawOverflow = 0f
        var maxFinalOverflow = 0f
        var maxActualMarkerOverflow = 0f
        var minClearanceDp = Float.POSITIVE_INFINITY
        var maxCorrDurMs = 0L
        var maxOracleDiffPx = 0f

        var curNav = ActiveNavigationState(isNavigating = true, route = curRoute, currentManeuverIndex = 1)
        var lastRealManeuverEndProgress = 0.0

        while ((nowMs - 10_000L) <= (maxSimSeconds * 1000L).toLong()) {
            val elapsedSec = (nowMs - 10_000L) / 1000.0
            val turnManeuvers = curRoute.maneuvers.filter { it.type != ManeuverType.DEPART && it.type != ManeuverType.ARRIVE }
            val finalTurnM = turnManeuvers.last()
            lastRealManeuverEndProgress = curRoute.geoIndex.vertexProgressMeters(finalTurnM.beginShapeIndex)

            // Dynamic speed profile: stationary stop -> accelerate, or braking -> turn -> accelerate out
            val activeSpeed: Float = when {
                stationaryThenGoSec > 0.0 && elapsedSec < stationaryThenGoSec -> 0f
                stationaryThenGoSec > 0.0 -> {
                    val goSec = (elapsedSec - stationaryThenGoSec).coerceAtLeast(0.0)
                    (speedMps * (goSec / 2.0).coerceIn(0.15, 1.0)).toFloat()
                }
                braking -> {
                    val distToPivot = (lastRealManeuverEndProgress - progressM)
                    when {
                        distToPivot in 5.0..140.0 -> (speedMps * (distToPivot / 140.0).coerceIn(0.28, 1.0)).toFloat()
                        distToPivot < 5.0 -> (speedMps * 0.55f).coerceAtLeast(6.0f)
                        else -> speedMps
                    }
                }
                else -> speedMps
            }

            val inGpsOutage = gpsOutageStartSec != null &&
                elapsedSec >= gpsOutageStartSec &&
                elapsedSec < (gpsOutageStartSec + gpsOutageDurationSec)

            if (nowMs >= nextPoseMs) {
                nextPoseMs += 250L
                progressM = (progressM + activeSpeed * 0.25).coerceAtMost(curRoute.geoIndex.totalDistanceMeters - 1.0)
                val trueVeh = PredictiveTurnFocusFraming.advanceAlongRoute(curRoute, curRoute.shape.first(), 0, 0.0, progressM)
                val aheadPt = PredictiveTurnFocusFraming.advanceAlongRoute(curRoute, curRoute.shape.first(), 0, 0.0, (progressM + 10.0).coerceAtMost(curRoute.geoIndex.totalDistanceMeters))
                val trueBearing = GeoMath.initialBearingDegrees(trueVeh, aheadPt).toFloat()

                if (!inGpsOutage) {
                    lastFixElapsedMs = nowMs
                    lastFixLoc = trueVeh
                    lastFixBearing = trueBearing
                    lastFixSpeed = activeSpeed
                }

                // Resolve snapped vertex index & active maneuver from last reported fix
                val snappedIdx = findClosestVertex(curRoute.shape, lastFixLoc)
                val snappedProgress = curRoute.geoIndex.progressMeters(snappedIdx, lastFixLoc)
                var curMIdx = 1
                for (i in 1 until curRoute.maneuvers.lastIndex) {
                    val p = curRoute.geoIndex.vertexProgressMeters(curRoute.maneuvers[i].beginShapeIndex)
                    if (snappedProgress > p + 3.0) curMIdx = i + 1
                }
                curMIdx = curMIdx.coerceIn(1, curRoute.maneuvers.lastIndex)
                val curM = curRoute.maneuvers[curMIdx]
                val distToNext = (curRoute.geoIndex.vertexProgressMeters(curM.beginShapeIndex) - snappedProgress).coerceAtLeast(0.0)
                val gpsAgeMs = (nowMs - lastFixElapsedMs).coerceAtLeast(0L)

                val baseNav = ActiveNavigationState(
                    isNavigating = true,
                    route = curRoute,
                    currentManeuverIndex = curMIdx,
                    snappedShapeIndex = snappedIdx,
                    snappedLocation = lastFixLoc,
                    distanceToNextManeuverMeters = distToNext,
                    remainingDistanceMeters = (curRoute.geoIndex.totalDistanceMeters - snappedProgress).coerceAtLeast(0.0),
                    lastGpsFixAgeMs = gpsAgeMs,
                    timingBearingDegrees = lastFixBearing,
                    isSimulatingDrive = false
                )
                curNav = focusTracker.applyToState(baseNav, lastFixSpeed, settings)

                if (!curNav.turnFocusActive && !sawFocusEnter && snappedProgress < lastRealManeuverEndProgress - 10.0) {
                    sawNormalBefore = true
                }
                if (curNav.turnFocusActive) sawFocusEnter = true
                if (curNav.turnFocusStage == TurnFocusStage.LANE_LEVEL) sawLaneLevel = true
                if (sawFocusEnter && !curNav.turnFocusActive && snappedProgress > lastRealManeuverEndProgress + 5.0) {
                    sawFocusComplete = true
                }

                if (dynamicVpAtFocus != null && !dynamicVpApplied && curNav.turnFocusStage == TurnFocusStage.LANE_LEVEL) {
                    curVp = dynamicVpAtFocus
                    sink.viewport = curVp
                    dynamicVpApplied = true
                }
                if (rerouteAtFocus != null && !rerouteTriggered && curNav.turnFocusActive) {
                    rerouteTriggered = true
                    curRoute = rerouteAtFocus
                    progressM = 15.0
                    lastFixLoc = curRoute.shape.first()
                    lastFixElapsedMs = nowMs
                    focusTracker.reset()
                    if (isCar) carFollower.onNavigationStateChanged(curNav.copy(route = curRoute, isRerouting = true), null)
                    else {
                        phoneAnimator.pauseCameraFollow()
                        phoneGuardState.reset()
                    }
                    continue
                }

                seq++
                val pose = DisplayPose(
                    seq = seq, lat = lastFixLoc.lat, lon = lastFixLoc.lon, bearingDeg = lastFixBearing,
                    speedMps = lastFixSpeed, poseElapsedMs = nowMs, fixElapsedMs = lastFixElapsedMs,
                    gpsAccuracyMeters = gpsAccuracyM, hasRealGpsFix = true,
                    isNavigating = true, isSimulated = false, routeId = curRoute.id, source = DisplayPoseResolver.SOURCE_NAV_SNAPPED
                )

                if (isCar) {
                    carFollower.onNavigationStateChanged(curNav, null)
                    carFollower.onDisplayPose(
                        pose = pose, nav = curNav, settings = settings, map = null,
                        surfaceWidth = curVp.widthPx, surfaceHeight = curVp.heightPx,
                        area = Rect(curVp.insetLeftPx, curVp.insetTopPx, curVp.widthPx - curVp.insetRightPx, curVp.heightPx - curVp.insetBottomPx),
                        surfacePixelRatio = curVp.density, simMultiplier = 1,
                        explicitViewport = curVp, isHeadingUpMode = true, isNightMode = false,
                        nowUptimeMsOverride = nowMs
                    )
                } else {
                    // Phone production target calculation
                    val focusCam = curNav.turnFocusCameraActive
                    val entering = focusCam && (!phoneWasFocus || curNav.turnFocusManeuverIndex != phoneLastFocusIdx)
                    val tightening = focusCam && !entering && phoneLastFocusStage != TurnFocusStage.LANE_LEVEL && curNav.turnFocusStage == TurnFocusStage.LANE_LEVEL
                    val exiting = !focusCam && phoneWasFocus
                    phoneWasFocus = focusCam
                    phoneLastFocusIdx = if (focusCam) curNav.turnFocusManeuverIndex else -1
                    phoneLastFocusStage = if (focusCam) curNav.turnFocusStage else TurnFocusStage.NONE

                    if (focusCam) {
                        phoneAnchorLowerThird = false; phoneAnchorLowerQuarter = true
                        val fm = curRoute.maneuvers.firstOrNull { it.index == curNav.turnFocusManeuverIndex } ?: curM
                        val z = curNav.turnFocusTargetZoom.takeIf { it > 0.0 } ?: 17.8
                        val b = MarkerScreenBounds.forStyle("arrow", curVp.density, 0f, zoom = z, isNightMode = false)
                        val pred = PredictiveTurnFocusFraming.computePredictiveFocusFraming(
                            PredictiveTurnFocusRequest(
                                route = curRoute, maneuver = fm, vehicleLoc = lastFixLoc, snappedShapeIndex = snappedIdx,
                                speedMps = lastFixSpeed, bearingDeg = lastFixBearing.toDouble(),
                                remainingMeters = distToNext, stage = curNav.turnFocusStage,
                                baseZoom = z, tiltDeg = 55.0, animDurationMs = if (entering || tightening) 650 else 250,
                                useEaseOut = entering || tightening, viewport = curVp, markerBounds = b,
                                isFollowing = true, isCar = false, gpsAgeMs = gpsAgeMs,
                                gpsAccuracyMeters = gpsAccuracyM, nowMs = nowMs
                            ),
                            guardState = phoneGuardState, recordDiagnostics = false
                        )
                        phoneAnimator.resumeCameraFollow()
                        phoneAnimator.onNavigationTargetUpdate(
                            nowMs = nowMs, fixTimestampMs = nowMs,
                            markerLat = lastFixLoc.lat, markerLon = lastFixLoc.lon, markerBearing = lastFixBearing,
                            camLat = pred.guardedCamera.target.lat, camLon = pred.guardedCamera.target.lon,
                            camZoom = pred.guardedCamera.zoom, camTilt = pred.guardedCamera.tilt,
                            camBearing = pred.guardedCamera.bearing, padding = pred.guardedCamera.padding,
                            durationMs = if (entering || tightening) 650 else 250, isFollowingCamera = true,
                            useEaseOut = entering || tightening
                        )
                    } else {
                        phoneAnchorLowerThird = true; phoneAnchorLowerQuarter = false
                        val upd = phoneFollowCtrl.computeFollowCameraUpdate(
                            lat = lastFixLoc.lat, lon = lastFixLoc.lon, speedMps = lastFixSpeed,
                            headingDegrees = lastFixBearing, isHeadingUpMode = true, is3DView = true,
                            isNavigating = true, forceImmediate = exiting || seq == 1L
                        )
                        if (upd != null) {
                            val pad = NavigationViewportFraming.computeSafeCameraPadding(curVp, true, false)
                            val b = MarkerScreenBounds.forStyle("arrow", curVp.density, 0f, zoom = upd.zoom, isNightMode = false)
                            val g = VehicleVisibilityGuard.evaluateAndCorrect(
                                lastFixLoc, LatLon(upd.lat, upd.lon), upd.zoom, upd.tilt, upd.bearing, pad,
                                curVp, b, true, true, false, state = phoneGuardState, nowMs = nowMs, isCar = false, recordDiagnostics = false
                            )
                            phoneAnimator.resumeCameraFollow()
                            phoneAnimator.onNavigationTargetUpdate(
                                nowMs = nowMs, fixTimestampMs = nowMs,
                                markerLat = lastFixLoc.lat, markerLon = lastFixLoc.lon, markerBearing = lastFixBearing,
                                camLat = g.target.lat, camLon = g.target.lon, camZoom = g.zoom, camTilt = g.tilt,
                                camBearing = g.bearing, padding = g.padding, durationMs = if (exiting) 500 else 250,
                                isFollowingCamera = true, useEaseOut = exiting
                            )
                        }
                    }
                }
            }

            // 60 Hz frame step through the ACTUAL production CameraFramePipeline (ZERO test-harness repair!)
            val rec = if (isCar) {
                carFollower.processSynchronizedFrame(
                    nav = curNav, activeLaneOverlay = null, loadedStyle = null, mapLibreMap = null,
                    positionMarkerStyle = "arrow", isNightMode = false, nowMs = nowMs,
                    sinkOverride = sink, recordDiagnostics = false,
                    allowUnprotectedForNegativeControl = allowUnprotectedForNegativeControl
                )
            } else {
                CameraFramePipeline.processFrame(
                    nowMs = nowMs, animator = phoneAnimator, laneShiftController = phoneLaneShift,
                    guardState = phoneGuardState, route = curRoute, activeLaneOverlay = null,
                    snappedShapeIndex = curNav.snappedShapeIndex, laneMinZoom = 15.0,
                    viewport = curVp, markerStyle = "arrow", isNightMode = false,
                    isFollowing = true, isManualPanActive = false,
                    anchorLowerThird = phoneAnchorLowerThird, anchorLowerQuarter = phoneAnchorLowerQuarter,
                    isCar = false, sink = sink, onDrawMarker = { _, _, _ -> },
                    recordDiagnostics = false,
                    allowUnprotectedCandidateForNegativeControl = allowUnprotectedForNegativeControl
                )
            }

            if (rec != null) {
                frames++
                if (rec.rawPredictedOverflowPx > 0.001f) unsafeCandidates++
                if (rec.correctionApplied) corrections++
                if (rec.emergencyCorrection) emergencies++
                if (rec.rawPredictedOverflowPx > maxRawOverflow) maxRawOverflow = rec.rawPredictedOverflowPx
                if (rec.measuredCorrectionDurationMs > maxCorrDurMs) maxCorrDurMs = rec.measuredCorrectionDurationMs

                // Independent oracle verification of the ACTUAL applied camera & rendered marker!
                val oraclePt = IndependentProjectionOracle.project(rec.drawMarkerLat, rec.drawMarkerLon, rec.finalCamera, curVp)
                val diffPx = kotlin.math.hypot((oraclePt.x - rec.finalProjectedMarker.x).toDouble(), (oraclePt.y - rec.finalProjectedMarker.y).toDouble()).toFloat()
                if (diffPx > maxOracleDiffPx) maxOracleDiffPx = diffPx

                val relRot = com.example.navigation.CompassTracker.shortestAngleDelta(rec.finalCamera.bearing.toFloat(), rec.markerBearingDeg)
                val bounds = MarkerScreenBounds.forStyle("arrow", curVp.density, relRot, zoom = rec.finalCamera.zoom, isNightMode = false)
                val oracleClear = VehicleVisibilityGuard.computeClearance(oraclePt, curVp, bounds)
                if (!oracleClear.isInsideSafeRect) unsafeDisplayed++
                if (oracleClear.maxOverflowPx > maxFinalOverflow) maxFinalOverflow = oracleClear.maxOverflowPx
                if (oracleClear.actualMarkerOverflowPx > maxActualMarkerOverflow) maxActualMarkerOverflow = oracleClear.actualMarkerOverflowPx
                val minEdge = minOf(oracleClear.topDp, oracleClear.bottomDp, oracleClear.leftDp, oracleClear.rightDp)
                if (minEdge < minClearanceDp) minClearanceDp = minEdge
            }

            // Route-progress completion check (P1): complete only AFTER Turn Focus exits AND >= required post-turn distance driven!
            val postTurn = progressM - lastRealManeuverEndProgress
            if (sawFocusComplete && postTurn >= requiredPostTurnM) {
                break
            }
            nowMs += 16L
        }

        val postDist = (progressM - lastRealManeuverEndProgress).coerceAtLeast(0.0)
        val report = ScenarioReport(
            scenario = scenarioName, display = displayLabel, framesEvaluated = frames,
            durationSec = (nowMs - 10_000L) / 1000.0,
            sawNormalBefore = sawNormalBefore, sawFocusEnter = sawFocusEnter,
            sawLaneLevel = sawLaneLevel, sawFocusComplete = sawFocusComplete,
            postManeuverMeters = postDist,
            unsafeCandidateFrames = unsafeCandidates, unsafeDisplayedFrames = unsafeDisplayed,
            correctionsApplied = corrections, emergencyCorrections = emergencies,
            maxRawOverflowPx = maxRawOverflow, maxFinalOverflowPx = maxFinalOverflow,
            maxActualMarkerOverflowPx = maxActualMarkerOverflow, minClearanceDp = minClearanceDp,
            maxCorrectionDurationMs = maxCorrDurMs, oracleMaxDiffPx = maxOracleDiffPx
        )
        println(
            "CARVIEW2_SCENARIO_ROW|${report.scenario}|${report.display}|frames=${report.framesEvaluated}|" +
                "dur=${"%.1f".format(java.util.Locale.US, report.durationSec)}s|" +
                "phases=${report.sawNormalBefore}/${report.sawFocusEnter}/${report.sawLaneLevel}/${report.sawFocusComplete}|" +
                "postM=${report.postManeuverMeters.toInt()}|unsafeCand=${report.unsafeCandidateFrames}|" +
                "unsafeDisp=${report.unsafeDisplayedFrames}|corr=${report.correctionsApplied}|emerg=${report.emergencyCorrections}|" +
                "rawOvPx=${"%.1f".format(java.util.Locale.US, report.maxRawOverflowPx)}|" +
                "finOvPx=${"%.2f".format(java.util.Locale.US, report.maxFinalOverflowPx)}|" +
                "actOvPx=${"%.2f".format(java.util.Locale.US, report.maxActualMarkerOverflowPx)}|" +
                "minClrDp=${"%.1f".format(java.util.Locale.US, report.minClearanceDp)}|" +
                "maxCorrMs=${report.maxCorrectionDurationMs}|oracleDiffPx=${"%.2f".format(java.util.Locale.US, report.oracleMaxDiffPx)}"
        )
        return report
    }

    private fun findClosestVertex(shape: List<LatLon>, loc: LatLon): Int {
        var bestIdx = 0
        var bestDist = Double.POSITIVE_INFINITY
        for (i in shape.indices) {
            val d = GeoMath.haversineMeters(loc.lat, loc.lon, shape[i].lat, shape[i].lon)
            if (d < bestDist) {
                bestDist = d; bestIdx = i
            }
        }
        return bestIdx
    }

    @Test
    fun allFullLifecycleDrivingScenariosMaintainZeroDisplayedOverflowThroughProductionPipeline() {
        CarViewDiagnosticsStore.reset()
        CarViewDiagnosticsStore.setMeasurementSource(MeasurementSource.SIMULATED_TEST)
        val scenarios = listOf(
            "1_right_turn_30mph" to { vp: MapViewportMetrics, car: Boolean, lbl: String ->
                runFullLifecycleReplay("1_right_turn_30mph", lbl, buildTurnRoute("r1", 460.0, 90.0, 260.0), vp, 13.4f, car)
            },
            "2_left_turn_35mph" to { vp: MapViewportMetrics, car: Boolean, lbl: String ->
                runFullLifecycleReplay("2_left_turn_35mph", lbl, buildTurnRoute("r2", 480.0, -90.0, 260.0), vp, 15.6f, car)
            },
            "3_highway_exit_65mph" to { vp: MapViewportMetrics, car: Boolean, lbl: String ->
                runFullLifecycleReplay("3_highway_exit_65mph", lbl, buildTurnRoute("r3", 1150.0, 35.0, 460.0, isHighway = true, maneuverType = ManeuverType.EXIT_RIGHT), vp, 29.0f, car, isHighway = true)
            },
            "4_highway_exit_75mph" to { vp: MapViewportMetrics, car: Boolean, lbl: String ->
                runFullLifecycleReplay("4_highway_exit_75mph", lbl, buildTurnRoute("r4", 1250.0, 35.0, 480.0, isHighway = true, maneuverType = ManeuverType.EXIT_RIGHT), vp, 33.5f, car, isHighway = true)
            },
            "5_sharp_90_turn" to { vp: MapViewportMetrics, car: Boolean, lbl: String ->
                runFullLifecycleReplay("5_sharp_90_turn", lbl, buildTurnRoute("r5", 420.0, 95.0, 240.0), vp, 11.0f, car)
            },
            "6_two_turns_30m_apart" to { vp: MapViewportMetrics, car: Boolean, lbl: String ->
                runFullLifecycleReplay("6_two_turns_30m_apart", lbl, buildTurnRoute("r6", 440.0, 90.0, 260.0, secondTurnOffsetMeters = 30.0), vp, 11.0f, car)
            },
            "7_two_turns_60m_apart" to { vp: MapViewportMetrics, car: Boolean, lbl: String ->
                runFullLifecycleReplay("7_two_turns_60m_apart", lbl, buildTurnRoute("r7", 440.0, 90.0, 260.0, secondTurnOffsetMeters = 60.0), vp, 13.4f, car)
            },
            "8_curved_exit_ramp" to { vp: MapViewportMetrics, car: Boolean, lbl: String ->
                runFullLifecycleReplay("8_curved_exit_ramp", lbl, buildTurnRoute("r8", 1100.0, 120.0, 460.0, isHighway = true, maneuverType = ManeuverType.EXIT_RIGHT, curvedRamp = true), vp, 22.0f, car, isHighway = true)
            },
            "9_roundabout" to { vp: MapViewportMetrics, car: Boolean, lbl: String ->
                runFullLifecycleReplay("9_roundabout", lbl, buildTurnRoute("r9", 420.0, 180.0, 260.0, maneuverType = ManeuverType.ROUNDABOUT, curvedRamp = true), vp, 10.0f, car)
            },
            "10_stationary_signal_then_turn" to { vp: MapViewportMetrics, car: Boolean, lbl: String ->
                runFullLifecycleReplay("10_stationary_signal_then_turn", lbl, buildTurnRoute("r10", 400.0, 90.0, 240.0), vp, 11.0f, car, stationaryThenGoSec = 2.5)
            },
            "11_braking_turn_focus" to { vp: MapViewportMetrics, car: Boolean, lbl: String ->
                runFullLifecycleReplay("11_braking_turn_focus", lbl, buildTurnRoute("r11", 460.0, 90.0, 260.0), vp, 18.0f, car, braking = true)
            },
            "12_gps_outage_5s_during_focus" to { vp: MapViewportMetrics, car: Boolean, lbl: String ->
                runFullLifecycleReplay("12_gps_outage_5s_during_focus", lbl, buildTurnRoute("r12", 460.0, 90.0, 260.0), vp, 15.0f, car, gpsOutageStartSec = 10.0, gpsOutageDurationSec = 5.0, gpsAccuracyM = 35f)
            },
            "13_reroute_mid_anim" to { vp: MapViewportMetrics, car: Boolean, lbl: String ->
                runFullLifecycleReplay("13_reroute_mid_anim", lbl, buildTurnRoute("r13a", 460.0, 90.0, 260.0), vp, 15.0f, car, rerouteAtFocus = buildTurnRoute("r13b", 420.0, -90.0, 260.0))
            },
            "15_surface_resize_mid_nav" to { vp: MapViewportMetrics, car: Boolean, lbl: String ->
                val resized = if (car) car800Vp else MapViewportMetrics(1080, 1920, insetTopPx = 560, insetBottomPx = 280, density = 2.625f)
                runFullLifecycleReplay("15_surface_resize_mid_nav", lbl, buildTurnRoute("r15", 460.0, 90.0, 260.0), vp, 15.0f, car, dynamicVpAtFocus = resized)
            },
            "16_lane_panel_shrinks_focus" to { vp: MapViewportMetrics, car: Boolean, lbl: String ->
                val shrunk = vp.copy(insetTopPx = vp.insetTopPx + (110 * vp.density).toInt())
                runFullLifecycleReplay("16_lane_panel_shrinks_focus", lbl, buildTurnRoute("r16", 460.0, 90.0, 260.0), vp, 15.0f, car, dynamicVpAtFocus = shrunk)
            }
        )

        val displays = listOf(
            Triple("phone_1080x2400", phoneVp, false),
            Triple("car_1280x720_448L", car1280Vp, true),
            Triple("car_800x480", car800Vp, true)
        )
        for ((name, run) in scenarios) {
            for ((label, vp, isCar) in displays) {
                val r = run(vp, isCar, label)
                assertTrue("$name ($label): must start in normal nav before focus", r.sawNormalBefore)
                assertTrue("$name ($label): must enter Turn Focus", r.sawFocusEnter)
                assertTrue("$name ($label): must enter LANE_LEVEL tightening", r.sawLaneLevel)
                assertTrue("$name ($label): must complete Turn Focus and return to normal follow", r.sawFocusComplete)
                assertEquals("$name ($label): displayed unsafe frames must be 0", 0, r.unsafeDisplayedFrames)
                assertEquals("$name ($label): final marker overflow must be 0 px", 0f, r.maxFinalOverflowPx, 0.001f)
                assertEquals("$name ($label): actual marker clip overflow must be 0 px", 0f, r.maxActualMarkerOverflowPx, 0.001f)
                assertTrue("$name ($label): min clearance >= 0 dp, got ${r.minClearanceDp}", r.minClearanceDp >= -0.05f)
                assertTrue("$name ($label): independent oracle error < 0.1 px, got ${r.oracleMaxDiffPx}", r.oracleMaxDiffPx < 0.1f)
            }
        }
    }

    @Test
    fun negativeControlUnprotectedUnsafeTrajectoryIsCaughtByHarnessAndOracle() {
        // P2: Deliberately feed an aggressive off-screen camera target with guard bypassed (negative control).
        // Proves the test harness and IndependentProjectionOracle genuinely detect overflow instead of masking it.
        val vp = car1280Vp
        val sink = OracleCameraFrameSink(vp)
        val animator = SynchronizedFollowAnimator()
        val laneShift = LaneDisplayShiftController()
        val guardState = VisibilityGuardState()
        val veh = LatLon(44.0500, -123.0900)
        val aggressiveAhead = LatLon(44.0535, -123.0900) // ~390 m ahead at zoom 18.0 -> marker way off bottom edge!
        val pad = NavigationViewportFraming.computeSafeCameraPadding(vp, anchorLowerThird = false, anchorLowerQuarter = true)

        animator.onNavigationTargetUpdate(
            nowMs = 1_000L, fixTimestampMs = 1_000L,
            markerLat = veh.lat, markerLon = veh.lon, markerBearing = 0f,
            camLat = aggressiveAhead.lat, camLon = aggressiveAhead.lon, camZoom = 18.0, camTilt = 55.0,
            camBearing = 0.0, padding = pad, durationMs = 0, isFollowingCamera = true, forceSnap = true
        )
        val unprotected = CameraFramePipeline.processFrame(
            nowMs = 1_000L, animator = animator, laneShiftController = laneShift, guardState = guardState,
            route = null, activeLaneOverlay = null, snappedShapeIndex = 0, laneMinZoom = 15.0,
            viewport = vp, markerStyle = "arrow", isNightMode = false, isFollowing = true,
            isManualPanActive = false, anchorLowerThird = false, anchorLowerQuarter = true,
            isCar = true, sink = sink, onDrawMarker = { _, _, _ -> }, recordDiagnostics = false,
            allowUnprotectedCandidateForNegativeControl = true
        )!!
        assertTrue("Negative control MUST detect raw overflow > 50 px, got ${unprotected.rawPredictedOverflowPx}", unprotected.rawPredictedOverflowPx > 50f)
        assertTrue("Negative control MUST detect final displayed overflow > 50 px, got ${unprotected.finalClearance.maxOverflowPx}", unprotected.finalClearance.maxOverflowPx > 50f)
        assertTrue("Negative control MUST detect actual marker clipping", unprotected.finalClearance.isActualMarkerClipped)

        // With production protection enabled, the exact same unsafe target is corrected BEFORE display to 0 px overflow!
        val protectedRec = CameraFramePipeline.processFrame(
            nowMs = 1_016L, animator = animator, laneShiftController = laneShift, guardState = guardState,
            route = null, activeLaneOverlay = null, snappedShapeIndex = 0, laneMinZoom = 15.0,
            viewport = vp, markerStyle = "arrow", isNightMode = false, isFollowing = true,
            isManualPanActive = false, anchorLowerThird = false, anchorLowerQuarter = true,
            isCar = true, sink = sink, onDrawMarker = { _, _, _ -> }, recordDiagnostics = false,
            allowUnprotectedCandidateForNegativeControl = false
        )!!
        assertTrue("Production pipeline must apply correction", protectedRec.correctionApplied)
        assertEquals("Production pipeline must achieve 0 px final overflow", 0f, protectedRec.finalClearance.maxOverflowPx, 0.001f)
        assertFalse("Production pipeline must have zero actual marker clipping", protectedRec.finalClearance.isActualMarkerClipped)
    }

    @Test
    fun p3MarkerOnlyFollowUpdateIsProtectedAndFeedsBackIntoAnimatorWithoutOscillation() {
        val vp = car1280Vp
        val sink = OracleCameraFrameSink(vp)
        val animator = SynchronizedFollowAnimator()
        val laneShift = LaneDisplayShiftController()
        val guardState = VisibilityGuardState()
        val veh1 = LatLon(44.0500, -123.0900)
        val veh2 = LatLon(44.0480, -123.0900) // drifts off bottom edge during marker-only update
        val pad = NavigationViewportFraming.computeSafeCameraPadding(vp, true, false)

        animator.onNavigationTargetUpdate(
            nowMs = 1_000L, fixTimestampMs = 1_000L,
            markerLat = veh1.lat, markerLon = veh1.lon, markerBearing = 0f,
            camLat = veh1.lat, camLon = veh1.lon, camZoom = 18.0, camTilt = 55.0,
            camBearing = 0.0, padding = pad, durationMs = 0, isFollowingCamera = true, forceSnap = true
        )
        CameraFramePipeline.processFrame(
            nowMs = 1_000L, animator = animator, laneShiftController = laneShift, guardState = guardState,
            route = null, activeLaneOverlay = null, snappedShapeIndex = 0, laneMinZoom = 15.0,
            viewport = vp, markerStyle = "arrow", isNightMode = false, isFollowing = true,
            isManualPanActive = false, anchorLowerThird = true, anchorLowerQuarter = false,
            isCar = true, sink = sink, onDrawMarker = { _, _, _ -> }, recordDiagnostics = false
        )

        // Now send a marker-only update while follow is active (e.g. stationary skip or slow tick)
        animator.onMarkerOnlyUpdate(1_100L, 1_100L, veh2.lat, veh2.lon, 0f, durationMs = 100)
        val rec1 = CameraFramePipeline.processFrame(
            nowMs = 1_200L, animator = animator, laneShiftController = laneShift, guardState = guardState,
            route = null, activeLaneOverlay = null, snappedShapeIndex = 0, laneMinZoom = 15.0,
            viewport = vp, markerStyle = "arrow", isNightMode = false, isFollowing = true,
            isManualPanActive = false, anchorLowerThird = true, anchorLowerQuarter = false,
            isCar = true, sink = sink, onDrawMarker = { _, _, _ -> }, recordDiagnostics = false
        )!!
        assertTrue("Marker-only update while following must be protected", rec1.correctionApplied)
        assertEquals(0f, rec1.finalClearance.maxOverflowPx, 0.001f)

        // Next frame (16ms later): because corrective feedback was fed into animator, raw frame stays safe (no oscillation!)
        val rec2 = CameraFramePipeline.processFrame(
            nowMs = 1_216L, animator = animator, laneShiftController = laneShift, guardState = guardState,
            route = null, activeLaneOverlay = null, snappedShapeIndex = 0, laneMinZoom = 15.0,
            viewport = vp, markerStyle = "arrow", isNightMode = false, isFollowing = true,
            isManualPanActive = false, anchorLowerThird = true, anchorLowerQuarter = false,
            isCar = true, sink = sink, onDrawMarker = { _, _, _ -> }, recordDiagnostics = false
        )!!
        assertEquals("Feedback into animator must prevent frame-to-frame oscillation", 0f, rec2.rawPredictedOverflowPx, 0.01f)
        assertEquals(0f, rec2.finalClearance.maxOverflowPx, 0.001f)
    }

    @Test
    fun scenario14ManualPanIsNeverOverriddenAndRecenterRestoresSafety() {
        val vp = car1280Vp
        val sink = OracleCameraFrameSink(vp)
        val animator = SynchronizedFollowAnimator()
        val laneShift = LaneDisplayShiftController()
        val guardState = VisibilityGuardState()
        val veh = LatLon(44.0520, -123.0868)
        val pannedTarget = LatLon(44.0600, -123.0868)
        val pad = NavigationViewportFraming.computeSafeCameraPadding(vp, true, false)

        sink.applyCamera(CameraPoseState(pannedTarget.lat, pannedTarget.lon, 17.5, 45.0, 0.0, pad))
        animator.onMarkerOnlyUpdate(1_000L, 1_000L, veh.lat, veh.lon, 0f, durationMs = 0)

        // During manual pan (isManualPanActive = true), pipeline MUST NOT touch the user's camera
        val manualRec = CameraFramePipeline.processFrame(
            nowMs = 1_016L, animator = animator, laneShiftController = laneShift, guardState = guardState,
            route = null, activeLaneOverlay = null, snappedShapeIndex = 0, laneMinZoom = 15.0,
            viewport = vp, markerStyle = "arrow", isNightMode = false, isFollowing = false,
            isManualPanActive = true, anchorLowerThird = true, anchorLowerQuarter = false,
            isCar = true, sink = sink, onDrawMarker = { _, _, _ -> }, recordDiagnostics = false
        )!!
        assertFalse("Manual pan must NEVER be overridden", manualRec.correctionApplied)
        assertEquals(pannedTarget.lat, sink.appliedCamera!!.targetLat, 1e-7)

        // Upon recenter (isFollowing = true, isManualPanActive = false), pipeline immediately restores full visibility
        val recenterRec = CameraFramePipeline.processFrame(
            nowMs = 1_032L, animator = animator, laneShiftController = laneShift, guardState = guardState,
            route = null, activeLaneOverlay = null, snappedShapeIndex = 0, laneMinZoom = 15.0,
            viewport = vp, markerStyle = "arrow", isNightMode = false, isFollowing = true,
            isManualPanActive = false, anchorLowerThird = true, anchorLowerQuarter = false,
            isCar = true, sink = sink, onDrawMarker = { _, _, _ -> }, recordDiagnostics = false
        )!!
        assertTrue("Recenter must restore marker inside safe rect", recenterRec.finalClearance.isInsideSafeRect)
        assertEquals(0f, recenterRec.finalClearance.maxOverflowPx, 0.001f)
    }

    @Test
    fun p8RealGpsOutagesAccuracyAndRapidHeadingNeverExtrapolateBlindlyPastIntersection() {
        val route = buildTurnRoute("gps_test", 150.0, 90.0, 200.0)
        val loc = route.shape[10] // ~30 m before intersection pivot
        val pivot = route.shape[route.maneuvers[1].beginShapeIndex]
        val distToTurn = GeoMath.haversineMeters(loc.lat, loc.lon, pivot.lat, pivot.lon)

        // 1. DisplayPoseResolver propagates real fix age & accuracy (never defaulting unknown to 5 m or 0 ms)
        val freshFix = GpsFix(loc.lat, loc.lon, bearing = 0f, speedMps = 20f, accuracyMeters = 42f, timestampMs = 5_000L, elapsedRealtimeMs = 5_000L)
        val pose = DisplayPoseResolver.resolve(1L, ActiveNavigationState(isNavigating = true, route = route, snappedLocation = loc), freshFix, 0f, nowElapsedMs = 8_500L)!!
        assertEquals(5_000L, pose.fixElapsedMs)
        assertEquals(42f, pose.gpsAccuracyMeters, 0.01f)
        assertEquals(3_500L, PredictiveTurnFocusFraming.resolveGpsAgeMs(pose.fixElapsedMs, 8_500L, isSimulated = false))

        // Unknown fixElapsedMs=0 for real GPS resolves to Long.MAX_VALUE (NOT 0 ms!)
        assertEquals(Long.MAX_VALUE, PredictiveTurnFocusFraming.resolveGpsAgeMs(0L, 8_500L, isSimulated = false))

        // 2. Fresh vs 1 s vs 3 s vs 5 s outage vs 10 s outage vs weak accuracy / NaN accuracy
        val fresh = PredictiveTurnFocusFraming.predictPositionsAlongRoute(
            route, loc, 10, 20f, 0.0, 650, true, 1, gpsAgeMs = 100L, gpsAccuracyMeters = 5f, distanceToManeuverMeters = distToTurn
        )
        val age1s = PredictiveTurnFocusFraming.predictPositionsAlongRoute(
            route, loc, 10, 20f, 0.0, 650, true, 1, gpsAgeMs = 1_000L, gpsAccuracyMeters = 5f, distanceToManeuverMeters = distToTurn
        )
        val age3s = PredictiveTurnFocusFraming.predictPositionsAlongRoute(
            route, loc, 10, 20f, 0.0, 650, true, 1, gpsAgeMs = 3_000L, gpsAccuracyMeters = 5f, distanceToManeuverMeters = distToTurn
        )
        val outage5s = PredictiveTurnFocusFraming.predictPositionsAlongRoute(
            route, loc, 10, 20f, 0.0, 650, true, 1, gpsAgeMs = 5_000L, gpsAccuracyMeters = 5f, distanceToManeuverMeters = distToTurn
        )
        val outage10s = PredictiveTurnFocusFraming.predictPositionsAlongRoute(
            route, loc, 10, 20f, 0.0, 650, true, 1, gpsAgeMs = 10_000L, gpsAccuracyMeters = 5f, distanceToManeuverMeters = distToTurn
        )
        val weakAcc = PredictiveTurnFocusFraming.predictPositionsAlongRoute(
            route, loc, 10, 20f, 0.0, 650, true, 1, gpsAgeMs = 200L, gpsAccuracyMeters = 45f, distanceToManeuverMeters = distToTurn
        )
        val unknownAcc = PredictiveTurnFocusFraming.predictPositionsAlongRoute(
            route, loc, 10, 20f, 0.0, 650, true, 1, gpsAgeMs = 200L, gpsAccuracyMeters = Float.NaN, distanceToManeuverMeters = distToTurn
        )

        val dFresh = GeoMath.haversineMeters(loc.lat, loc.lon, fresh.last().lat, fresh.last().lon)
        val d1s = GeoMath.haversineMeters(loc.lat, loc.lon, age1s.last().lat, age1s.last().lon)
        val d3s = GeoMath.haversineMeters(loc.lat, loc.lon, age3s.last().lat, age3s.last().lon)
        val d5s = GeoMath.haversineMeters(loc.lat, loc.lon, outage5s.last().lat, outage5s.last().lon)
        val d10s = GeoMath.haversineMeters(loc.lat, loc.lon, outage10s.last().lat, outage10s.last().lon)
        val dWeak = GeoMath.haversineMeters(loc.lat, loc.lon, weakAcc.last().lat, weakAcc.last().lon)
        val dUnknown = GeoMath.haversineMeters(loc.lat, loc.lon, unknownAcc.last().lat, unknownAcc.last().lon)

        assertTrue("Fresh GPS predicts ahead: $dFresh m", dFresh > 5.0)
        assertTrue("1s stale predicts <= fresh ($d1s <= $dFresh)", d1s <= dFresh + 0.1)
        assertTrue("3s stale damps further ($d3s < $dFresh)", d3s < dFresh)
        assertEquals("5s GPS outage MUST stop extrapolating (0 m)", 0.0, d5s, 0.01)
        assertEquals("10s GPS outage MUST stop extrapolating (0 m)", 0.0, d10s, 0.01)
        assertTrue("Weak accuracy (45 m) must damp prediction ($dWeak < $dFresh)", dWeak < dFresh)
        assertTrue("Unknown accuracy (NaN) must be conservative, NEVER treated as 5 m ($dUnknown < $dFresh)", dUnknown < dFresh)

        // Never predicts past intersection on stale/weak GPS when close (10 m before pivot)
        val closeLoc = PredictiveTurnFocusFraming.advanceAlongRoute(route, route.shape.first(), 0, 0.0, 140.0)
        val closeStale = PredictiveTurnFocusFraming.predictPositionsAlongRoute(
            route, closeLoc, 11, 25f, 0.0, 800, true, 1, gpsAgeMs = 2_000L, gpsAccuracyMeters = 25f, distanceToManeuverMeters = 10.0
        )
        val dClose = GeoMath.haversineMeters(closeLoc.lat, closeLoc.lon, closeStale.last().lat, closeStale.last().lon)
        assertTrue("Stale/weak GPS near turn must clamp strictly before intersection ($dClose <= 5.5 m)", dClose <= 5.5)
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

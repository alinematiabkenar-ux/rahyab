package com.example.car

import android.graphics.Rect
import android.os.SystemClock
import com.example.data.preferences.UserSettings
import com.example.navigation.ActiveNavigationState
import com.example.navigation.CameraFollowController
import com.example.navigation.CarSyncDiagnosticsStore
import com.example.navigation.DisplayPose
import com.example.navigation.DisplayPoseResolver
import com.example.navigation.GeoMath
import com.example.navigation.LatLon
import com.example.navigation.SynchronizedFollowAnimator
import com.example.navigation.SynchronizedMapPose
import com.example.navigation.TurnFocusStage
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style

/**
 * Pure JVM pose gate ensuring Android Auto never restarts animation on duplicate `seq`
 * and never steps backwards on stale `poseElapsedMs`. Never calls `System.currentTimeMillis()`.
 */
class CarPoseGate {
    sealed class Decision {
        data class Accepted(val prevPoseElapsedMs: Long) : Decision()
        object DuplicateSeq : Decision()
        object StaleElapsedMs : Decision()
    }

    private var lastSeq: Long = -1L
    private var lastPoseElapsedMs: Long = -1L

    fun evaluate(pose: DisplayPose, force: Boolean = false): Decision {
        if (!force && pose.seq == lastSeq) {
            CarSyncDiagnosticsStore.recordCarDuplicateSeqDropped()
            return Decision.DuplicateSeq
        }
        if (!force && lastPoseElapsedMs > 0L && pose.poseElapsedMs > 0L && pose.poseElapsedMs < lastPoseElapsedMs) {
            return Decision.StaleElapsedMs
        }
        val prevElapsed = lastPoseElapsedMs
        lastSeq = pose.seq
        if (!pose.isHeadingOnly && pose.poseElapsedMs > 0L) {
            lastPoseElapsedMs = pose.poseElapsedMs
        }
        return Decision.Accepted(prevElapsed)
    }

    fun reset() { lastSeq = -1L; lastPoseElapsedMs = -1L }
}

/** S6: Throttles `reloadMapStyleIfNeeded()` calls from the camera path to at most once every 3 s or 300 m. */
class StyleReloadThrottle {
    private var lastCheckElapsedMs: Long = -1L
    private var lastLat: Double = Double.NaN
    private var lastLon: Double = Double.NaN

    fun shouldCheck(lat: Double, lon: Double, nowElapsedMs: Long, force: Boolean = false): Boolean {
        if (force || lastCheckElapsedMs < 0L || lastLat.isNaN()) { markChecked(lat, lon, nowElapsedMs); return true }
        val dt = nowElapsedMs - lastCheckElapsedMs
        val dist = GeoMath.haversineMeters(lastLat, lastLon, lat, lon)
        if (dt >= MIN_INTERVAL_MS || dist >= MIN_DISTANCE_METERS) { markChecked(lat, lon, nowElapsedMs); return true }
        return false
    }

    private fun markChecked(lat: Double, lon: Double, nowElapsedMs: Long) {
        lastCheckElapsedMs = nowElapsedMs; lastLat = lat; lastLon = lon
    }

    fun reset() { lastCheckElapsedMs = -1L; lastLat = Double.NaN; lastLon = Double.NaN }

    companion object {
        const val MIN_INTERVAL_MS = 3_000L
        const val MIN_DISTANCE_METERS = 300.0
    }
}

/** S6/F1: Drives Android Auto vehicle puck and map camera strictly from shared [DisplayPose]. */
class CarPoseFollower(
    private val clockElapsedMs: () -> Long = { CarSyncDiagnosticsStore.monotonicMs() }
) {
    val followController = CameraFollowController()
    val syncAnimator = SynchronizedFollowAnimator()
    val poseGate = CarPoseGate()
    val styleThrottle = StyleReloadThrottle()
    val laneShiftController = com.example.map.LaneDisplayShiftController()
    val visibilityGuardState = com.example.navigation.VisibilityGuardState()

    var isFollowing: Boolean = true
    var userPannedDuringFocus: Boolean = false
    var effectiveLaneMinZoom: Float = com.example.map.LaneVisibilityPolicy.DEFAULT_MIN_ZOOM
        private set

    private var wasFocusCameraActive: Boolean = false
    private var lastRouteId: String? = null
    private var wasRerouting: Boolean = false
    private var lastFocusManeuverIndex: Int = -1
    private var lastFocusStage: TurnFocusStage = TurnFocusStage.NONE
    private var lastFocusSnapshot: CarCameraSnapshot? = null
    private var lastValidPoseIntervalMs: Long = 0L
    private var lastViewport: com.example.navigation.MapViewportMetrics? = null
    private var lastJunctionPivot: LatLon? = null
    private var lastOutgoingPoint: LatLon? = null

    fun onNavigationStateChanged(nav: ActiveNavigationState, map: MapLibreMap?): Boolean {
        if (!nav.turnFocusActive && userPannedDuringFocus) userPannedDuringFocus = false
        val routeChanged = nav.route?.id != lastRouteId
        val rerouteChanged = nav.isRerouting != wasRerouting
        val focusChanged = nav.turnFocusCameraActive != wasFocusCameraActive ||
            (nav.turnFocusCameraActive && (nav.turnFocusManeuverIndex != lastFocusManeuverIndex || nav.turnFocusStage != lastFocusStage))
        if (nav.isRerouting || routeChanged) {
            if (routeChanged || (nav.isRerouting && !wasRerouting)) {
                syncAnimator.pauseCameraFollow()
                runCatching { map?.cancelTransitions() }
                visibilityGuardState.reset()
            }
            lastRouteId = nav.route?.id; wasFocusCameraActive = false; lastFocusManeuverIndex = -1
            lastFocusStage = TurnFocusStage.NONE; lastFocusSnapshot = null
        }
        wasRerouting = nav.isRerouting
        return routeChanged || rerouteChanged || focusChanged
    }

    fun pauseFollow(map: MapLibreMap?, turnFocusActive: Boolean) {
        isFollowing = false; syncAnimator.pauseCameraFollow(); runCatching { map?.cancelTransitions() }
        if (turnFocusActive) userPannedDuringFocus = true
        followController.recordUserMapGesture(clockElapsedMs())
    }

    fun resumeFollow() { userPannedDuringFocus = false; isFollowing = true }

    fun onDisplayPose(
        pose: DisplayPose, nav: ActiveNavigationState, settings: UserSettings, map: MapLibreMap?,
        surfaceWidth: Int, surfaceHeight: Int, area: Rect, surfacePixelRatio: Float, simMultiplier: Int,
        force: Boolean = false,
        explicitViewport: com.example.navigation.MapViewportMetrics? = null,
        livePhoneViewport: PhoneViewportSnapshot? = null,
        livePhonePolicy: PhoneCameraPolicySnapshot? = null,
        isHeadingUpMode: Boolean = true
    ): Boolean {
        val gate = poseGate.evaluate(pose, force = force)
        if (gate !is CarPoseGate.Decision.Accepted) return false
        val nowElapsedMs = clockElapsedMs()
        val nowUptimeMs = SystemClock.uptimeMillis()

        if (pose.isHeadingOnly && !force) {
            val rotateCam = isFollowing && map != null && !nav.isRerouting && !pose.isNavigating
            val camPos = if (rotateCam) map.cameraPosition else null
            return syncAnimator.onHeadingOnlyUpdate(
                nowMs = nowUptimeMs, markerBearing = pose.bearingDeg,
                camBearing = if (rotateCam) pose.bearingDeg.toDouble() else null,
                durationMs = com.example.navigation.FreeDriveHeadingPosePolicy.HEADING_ONLY_ANIM_MS,
                seedCamLat = camPos?.target?.latitude, seedCamLon = camPos?.target?.longitude,
                seedCamZoom = camPos?.zoom, seedCamTilt = camPos?.tilt, seedCamBearing = camPos?.bearing, seedPadding = camPos?.padding
            )
        }

        val lagMs = if (pose.poseElapsedMs > 0L) (nowElapsedMs - pose.poseElapsedMs).coerceAtLeast(0L) else 0L
        if (map == null || !isFollowing || nav.isRerouting) {
            val accepted = syncAnimator.onMarkerOnlyUpdate(
                nowMs = nowUptimeMs, fixTimestampMs = pose.poseElapsedMs,
                markerLat = pose.lat, markerLon = pose.lon, markerBearing = pose.bearingDeg, durationMs = 200
            )
            if (accepted) CarSyncDiagnosticsStore.recordCarPoseApplied(pose.seq, lagMs, restartedAnimation = false, nowElapsedMs = nowElapsedMs)
            return accepted
        }

        val loc = LatLon(pose.lat, pose.lon)
        val focusCamera = pose.isNavigating && !nav.isRerouting && nav.turnFocusCameraActive &&
            !userPannedDuringFocus && !nav.isWalkingMode
        val enteringFocus = focusCamera && (!wasFocusCameraActive || nav.turnFocusManeuverIndex != lastFocusManeuverIndex)
        val tightening = focusCamera && !enteringFocus && lastFocusStage != TurnFocusStage.LANE_LEVEL &&
            nav.turnFocusStage == TurnFocusStage.LANE_LEVEL
        val exitingFocus = !focusCamera && wasFocusCameraActive
        wasFocusCameraActive = focusCamera
        lastFocusManeuverIndex = if (focusCamera) nav.turnFocusManeuverIndex else -1
        lastFocusStage = if (focusCamera) nav.turnFocusStage else TurnFocusStage.NONE

        val viewport = explicitViewport ?: CarCameraProfile.toViewportMetrics(surfaceWidth, surfaceHeight, area, surfacePixelRatio)
        val viewportChanged = lastViewport != null && lastViewport != viewport
        lastViewport = viewport
        val resolvedPhoneVp = CarMatchPhoneCameraPolicy.resolvePhoneViewport(livePhoneViewport, settings.lastValidPhoneViewport)
        effectiveLaneMinZoom = com.example.map.LaneVisibilityPolicy.computeEffectiveMinZoom(
            isCar = true, carMapView = settings.carMapView,
            carUsableHeightDp = viewport.usableHeightDp, phoneUsableHeightDp = resolvedPhoneVp.usableHeightDp
        )
        val markerBounds = com.example.navigation.MarkerScreenBounds.forStyle(settings.positionMarkerStyle, viewport.density)
        val isMatchPhone = settings.carMapView == CarMapView.MATCH_PHONE

        val targetLat: Double; val targetLon: Double; val zoom: Double; val tilt: Double; val camBearing: Double
        val padding: DoubleArray; val animMs: Int; val isTransition: Boolean

        if (focusCamera) {
            val f = CarCameraProfile.computeFocusCameraUpdate(
                nav = nav, loc = loc, bearing = pose.bearingDeg, is3DView = settings.is3DView,
                enteringFocus = enteringFocus, tightening = tightening, viewport = viewport,
                carMapView = settings.carMapView, speedMps = pose.speedMps, simMultiplier = simMultiplier,
                markerStyle = settings.positionMarkerStyle, guardState = visibilityGuardState, nowMs = nowElapsedMs
            )
            lastJunctionPivot = f.junctionPivot; lastOutgoingPoint = f.outgoingRoadPoint
            val effectiveTarget = f.target
            val effectivePad = f.padding ?: CarCameraProfile.computeCameraPadding(surfaceWidth, surfaceHeight, area, false, true, surfacePixelRatio)
            val markerSafeNow = if (viewport.isValid && lastFocusSnapshot != null) {
                com.example.navigation.VehicleVisibilityGuard.isPointSafe(
                    loc, LatLon(lastFocusSnapshot!!.lat, lastFocusSnapshot!!.lon), lastFocusSnapshot!!.zoom,
                    lastFocusSnapshot!!.tilt, lastFocusSnapshot!!.bearing, effectivePad, viewport, markerBounds
                )
            } else false
            if (!force && !viewportChanged && !enteringFocus && !tightening && CarCameraProfile.shouldSkipStationaryFocusUpdate(
                    lastFocusSnapshot, effectiveTarget, f.zoom, f.tilt, f.bearing, pose.speedMps,
                    nav.route?.id, nav.turnFocusManeuverIndex, currentViewport = viewport, markerCurrentlySafe = markerSafeNow
                )
            ) {
                syncAnimator.onMarkerOnlyUpdate(nowUptimeMs, pose.poseElapsedMs, pose.lat, pose.lon, pose.bearingDeg, durationMs = 180)
                CarSyncDiagnosticsStore.recordCarPoseApplied(pose.seq, lagMs, restartedAnimation = false, nowElapsedMs = nowElapsedMs)
                return true
            }
            if (isMatchPhone && viewport.isValid) {
                val traj = com.example.navigation.PredictiveTurnFocusFraming.predictPositionsAlongRoute(
                    nav.route, loc, nav.snappedShapeIndex, pose.speedMps, pose.bearingDeg.toDouble(),
                    f.animMs, enteringFocus || tightening, simMultiplier
                )
                val mp = CarMatchPhoneCameraPolicy.computeMatchPhoneCamera(
                    vehicleLoc = loc, desiredCarTarget = effectiveTarget, speedMps = pose.speedMps,
                    bearingDeg = pose.bearingDeg.toDouble(), is3DView = settings.is3DView, isHeadingUp = isHeadingUpMode,
                    isNavigating = true, nav = nav, carViewport = viewport, carMarkerBounds = markerBounds,
                    livePhoneViewport = livePhoneViewport, cachedPhoneViewport = settings.lastValidPhoneViewport,
                    livePhonePolicy = livePhonePolicy, basePhoneZoom = f.zoom, isFollowing = true,
                    guardState = visibilityGuardState, trajectorySamples = traj, nowMs = nowElapsedMs
                )
                targetLat = mp.guardedCamera.target.lat; targetLon = mp.guardedCamera.target.lon
                zoom = mp.guardedCamera.zoom; tilt = mp.guardedCamera.tilt; camBearing = mp.guardedCamera.bearing
                padding = mp.guardedCamera.padding
            } else {
                targetLat = effectiveTarget.lat; targetLon = effectiveTarget.lon
                zoom = f.zoom; tilt = f.tilt; camBearing = f.bearing; padding = effectivePad
            }
            animMs = f.animMs; isTransition = enteringFocus || tightening || force || viewportChanged
        } else {
            lastJunctionPivot = null; lastOutgoingPoint = null
            val effectiveHeading = if (isMatchPhone) (livePhonePolicy?.isHeadingUp ?: isHeadingUpMode) else true
            val update = followController.computeFollowCameraUpdate(
                lat = pose.lat, lon = pose.lon, speedMps = pose.speedMps, headingDegrees = pose.bearingDeg,
                isHeadingUpMode = effectiveHeading, is3DView = settings.is3DView, isNavigating = pose.isNavigating,
                simulationSpeedMultiplier = if (pose.isSimulated) simMultiplier else 1,
                forceImmediate = force || exitingFocus || viewportChanged, isWalkingMode = nav.isWalkingMode
            )
            if (update == null) {
                syncAnimator.onMarkerOnlyUpdate(nowUptimeMs, pose.poseElapsedMs, pose.lat, pose.lon, pose.bearingDeg, durationMs = 200)
                CarSyncDiagnosticsStore.recordCarPoseApplied(pose.seq, lagMs, restartedAnimation = false, nowElapsedMs = nowElapsedMs)
                return true
            }
            val baseAnimMs = DisplayPoseResolver.computePoseAnimDurationMs(
                prevPoseElapsedMs = gate.prevPoseElapsedMs, currentPoseElapsedMs = pose.poseElapsedMs,
                isSimulated = pose.isSimulated, simMultiplier = simMultiplier,
                forceImmediate = force || exitingFocus || viewportChanged, lastValidIntervalMs = lastValidPoseIntervalMs
            )
            if (!pose.isSimulated) {
                lastValidPoseIntervalMs = DisplayPoseResolver.nextLastValidIntervalMs(gate.prevPoseElapsedMs, pose.poseElapsedMs, lastValidPoseIntervalMs)
            }
            animMs = CarCameraProfile.resolveCarCameraAnimMs(false, false, exitingFocus, nav.turnFocusEnterAnimMs, baseAnimMs)
            isTransition = exitingFocus || force || viewportChanged

            if (isMatchPhone && viewport.isValid) {
                val mp = CarMatchPhoneCameraPolicy.computeMatchPhoneCamera(
                    vehicleLoc = loc, desiredCarTarget = LatLon(update.lat, update.lon), speedMps = pose.speedMps,
                    bearingDeg = update.bearing, is3DView = settings.is3DView, isHeadingUp = effectiveHeading,
                    isNavigating = pose.isNavigating, nav = nav, carViewport = viewport, carMarkerBounds = markerBounds,
                    livePhoneViewport = livePhoneViewport, cachedPhoneViewport = settings.lastValidPhoneViewport,
                    livePhonePolicy = livePhonePolicy, basePhoneZoom = update.zoom, isFollowing = true,
                    guardState = visibilityGuardState, nowMs = nowElapsedMs
                )
                targetLat = mp.guardedCamera.target.lat; targetLon = mp.guardedCamera.target.lon
                zoom = mp.guardedCamera.zoom; tilt = mp.guardedCamera.tilt; camBearing = mp.guardedCamera.bearing
                padding = mp.guardedCamera.padding
            } else {
                val carTarget = CarCameraProfile.computeCarCameraTarget(
                    basePhoneZoom = update.zoom, carMapView = settings.carMapView, isNavigating = pose.isNavigating,
                    is3DView = settings.is3DView, focusCameraActive = false
                )
                val basePad = com.example.navigation.NavigationViewportFraming.computeSafeCameraPadding(
                    viewport = viewport, anchorLowerThird = update.anchorLowerThird, anchorLowerQuarter = false
                )
                val guarded = com.example.navigation.VehicleVisibilityGuard.evaluateAndCorrect(
                    renderedVehicleLoc = loc, desiredCameraTarget = LatLon(update.lat, update.lon),
                    desiredZoom = carTarget.zoom, desiredTilt = carTarget.tilt, bearingDeg = update.bearing,
                    desiredPadding = basePad, viewport = viewport, bounds = markerBounds, isFollowing = true,
                    anchorLowerThird = update.anchorLowerThird, anchorLowerQuarter = false,
                    state = visibilityGuardState, nowMs = nowElapsedMs, isCar = true
                )
                targetLat = guarded.target.lat; targetLon = guarded.target.lon
                zoom = guarded.zoom; tilt = guarded.tilt; camBearing = guarded.bearing; padding = guarded.padding
            }
        }

        lastFocusSnapshot = if (focusCamera) CarCameraSnapshot(targetLat, targetLon, zoom, tilt, camBearing, nav.route?.id, nav.turnFocusManeuverIndex, viewport) else null
        val visibleFwd = if (viewport.isValid) {
            com.example.navigation.NavigationViewportFraming.computeVisibleForwardDistanceMeters(
                loc, targetLat, targetLon, zoom, tilt, camBearing, padding, viewport,
                route = if (pose.isNavigating) nav.route else null, snappedShapeIndex = nav.snappedShapeIndex
            )
        } else Double.NaN
        CarViewDiagnosticsStore.updateCarCamera(
            selectedCarMapView = settings.carMapView, matchPhoneActive = isMatchPhone,
            phoneViewportSource = resolvedPhoneVp.source, zoom = zoom, tilt = tilt, bearing = camBearing,
            visibleForwardMeters = visibleFwd, turnFocusStage = nav.turnFocusStage.name,
            laneOverlayVisible = com.example.map.LaneVisibilityPolicy.isLaneOverlayVisibleAtZoom(zoom, effectiveLaneMinZoom),
            laneEffectiveMinZoom = effectiveLaneMinZoom
        )
        CarScreenDiagnosticsStore.onCameraUpdated(zoom, tilt)
        runCatching { map.cancelTransitions() }
        val snapFar = force && map.cameraPosition.target != null &&
            SynchronizedFollowAnimator.needsCameraSnapOnRecenter(map.cameraPosition.target!!.latitude, map.cameraPosition.target!!.longitude, targetLat, targetLon)
        syncAnimator.resumeCameraFollow()
        syncAnimator.onNavigationTargetUpdate(
            nowMs = nowUptimeMs, fixTimestampMs = pose.poseElapsedMs,
            markerLat = pose.lat, markerLon = pose.lon, markerBearing = pose.bearingDeg,
            camLat = targetLat, camLon = targetLon, camZoom = zoom, camTilt = tilt, camBearing = camBearing,
            padding = padding, durationMs = if (snapFar) 0 else animMs,
            isFollowingCamera = true, forceSnap = animMs <= 0 || snapFar, useEaseOut = isTransition
        )
        CarSyncDiagnosticsStore.recordCarPoseApplied(pose.seq, lagMs, restartedAnimation = true, nowElapsedMs = nowElapsedMs)
        return true
    }

    fun applySynchronizedPose(
        pose: SynchronizedMapPose,
        nav: ActiveNavigationState,
        activeLaneOverlay: com.example.map.LaneOverlayData?,
        loadedStyle: Style?,
        mapLibreMap: MapLibreMap?,
        positionMarkerStyle: String,
        nowMs: Long = SystemClock.uptimeMillis()
    ): Boolean {
        val liveZoom = if (pose.updateCamera && isFollowing) pose.camZoom else (mapLibreMap?.cameraPosition?.zoom ?: pose.camZoom)
        val shift = laneShiftController.computeShift(
            nowMs, liveZoom, nav.route, activeLaneOverlay, pose.markerLat, pose.markerLon,
            pose.markerBearing, nav.snappedShapeIndex, minVisibleZoom = effectiveLaneMinZoom.toDouble()
        )
        val drawLat = pose.markerLat + shift.dLat
        val drawLon = pose.markerLon + shift.dLon
        CarMapStyleHelper.updatePuckPose(loadedStyle, drawLat, drawLon, pose.markerBearing, positionMarkerStyle)
        CarSyncDiagnosticsStore.recordCarDrawnPose(drawLat, drawLon)
        if (pose.updateCamera && isFollowing) {
            val map = mapLibreMap ?: return shift.isAnimatingFade
            val camPos = CameraPosition.Builder().target(LatLng(pose.camLat + shift.dLat, pose.camLon + shift.dLon))
                .zoom(pose.camZoom).tilt(pose.camTilt).bearing(pose.camBearing).padding(pose.paddingArray()).build()
            runCatching { map.moveCamera(CameraUpdateFactory.newCameraPosition(camPos)) }
            val vp = lastViewport
            if (vp != null && vp.isValid) {
                val bounds = com.example.navigation.MarkerScreenBounds.forStyle(positionMarkerStyle, vp.density)
                com.example.navigation.VehicleVisibilityGuard.verifyLiveMapLibreProjection(
                    map = map, renderedLat = drawLat, renderedLon = drawLon, viewport = vp,
                    bounds = bounds, isFollowing = isFollowing, isCar = true, nowMs = nowMs
                )
                com.example.navigation.DebugProjectionVerifier.maybeVerify(
                    map = map, vehicleLoc = LatLon(drawLat, drawLon), bearingDeg = pose.markerBearing.toDouble(),
                    viewport = vp, isCar = true, nowMs = nowMs,
                    junctionPivot = lastJunctionPivot, outgoingRoadPoint = lastOutgoingPoint
                )
            }
        }
        return shift.isAnimatingFade
    }

    fun reset() {
        syncAnimator.reset()
        poseGate.reset()
        styleThrottle.reset()
        laneShiftController.reset()
        followController.reset()
        visibilityGuardState.reset()
        wasFocusCameraActive = false
        userPannedDuringFocus = false
        lastRouteId = null
        wasRerouting = false
        lastFocusManeuverIndex = -1; lastFocusStage = TurnFocusStage.NONE
        lastFocusSnapshot = null; lastValidPoseIntervalMs = 0L
        lastViewport = null; lastJunctionPivot = null; lastOutgoingPoint = null
    }
}

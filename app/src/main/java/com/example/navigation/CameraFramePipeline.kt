package com.example.navigation

import com.example.car.CarViewDiagnosticsStore
import com.example.map.LaneDisplayShiftController
import com.example.map.LaneOverlayData
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap

/** Snapshot of a camera state (requested or final applied). */
data class CameraPoseState(
    val targetLat: Double,
    val targetLon: Double,
    val zoom: Double,
    val tilt: Double,
    val bearing: Double,
    val padding: DoubleArray
)

/**
 * Full per-frame observation record emitted by the production [CameraFramePipeline].
 * Used by both runtime telemetry and production-path replay tests (never modified by test harnesses).
 */
data class CameraFrameExecutionRecord(
    val nowMs: Long,
    val drawMarkerLat: Double,
    val drawMarkerLon: Double,
    val markerBearingDeg: Float,
    val requestedCamera: CameraPoseState,
    val predictedMarkerBeforeCorrection: ScreenPoint,
    val rawPredictedOverflowPx: Float,
    val rawActualMarkerOverflowPx: Float,
    val correctionApplied: Boolean,
    val escalationLevel: VisibilityEscalationLevel,
    val emergencyCorrection: Boolean,
    val measuredCorrectionDurationMs: Long,
    val finalCamera: CameraPoseState,
    val finalProjectedMarker: ScreenPoint,
    val finalClearance: VisibilityClearance,
    val liveProjectionVerified: Boolean,
    val liveProjectionRecoveryApplied: Boolean,
    val cameraWasApplied: Boolean,
    val isAnimatingLaneFade: Boolean
)

/**
 * Pluggable camera & projection sink so the exact same production pipeline drives MapLibre on
 * Phone & Android Auto as well as deterministic JVM production-path replay tests.
 */
interface CameraFrameSink {
    fun currentCameraState(): CameraPoseState?
    fun applyCamera(camera: CameraPoseState)
    fun projectLiveScreenLocation(lat: Double, lon: Double): ScreenPoint?
}

/** Real MapLibre SDK adapter implementing [CameraFrameSink]. */
class MapLibreCameraFrameSink(private val map: MapLibreMap) : CameraFrameSink {
    override fun currentCameraState(): CameraPoseState? {
        val pos = runCatching { map.cameraPosition }.getOrNull() ?: return null
        val t = pos.target ?: return null
        return CameraPoseState(t.latitude, t.longitude, pos.zoom, pos.tilt, pos.bearing, pos.padding ?: doubleArrayOf(0.0, 0.0, 0.0, 0.0))
    }

    override fun applyCamera(camera: CameraPoseState) {
        val camPos = CameraPosition.Builder()
            .target(LatLng(camera.targetLat, camera.targetLon))
            .zoom(camera.zoom)
            .tilt(camera.tilt)
            .bearing(camera.bearing)
            .padding(camera.padding)
            .build()
        runCatching { map.moveCamera(CameraUpdateFactory.newCameraPosition(camPos)) }
    }

    override fun projectLiveScreenLocation(lat: Double, lon: Double): ScreenPoint? {
        val pt = runCatching { map.projection.toScreenLocation(LatLng(lat, lon)) }.getOrNull() ?: return null
        return ScreenPoint(pt.x, pt.y)
    }
}

/**
 * P3: Single automatic camera frame owner shared by Phone (`MapLibreMapContainer`),
 * Android Auto (`CarPoseFollower`), and production-path replay tests.
 *
 * Per-frame execution sequence:
 * 1. Sample synchronized pose from [SynchronizedFollowAnimator]
 * 2. Compute actual [LaneDisplayShiftController] lateral offset
 * 3. Resolve current unobstructed [MapViewportMetrics]
 * 4. Compute exact rotated [MarkerScreenBounds] for style, relative bearing, zoom, night mode
 * 5. Pre-frame validate candidate camera BEFORE applying (including marker-only updates while following)
 * 6. Correct unsafe candidate camera and measure real monotonic correction duration
 * 7. Feed corrective camera state back into [SynchronizedFollowAnimator] to prevent oscillation
 * 8. Apply the single approved camera via [CameraFrameSink]
 * 9. Verify resulting live projection and feed any residual SDK correction back into the animator
 */
object CameraFramePipeline {

    fun processFrame(
        nowMs: Long,
        animator: SynchronizedFollowAnimator,
        laneShiftController: LaneDisplayShiftController,
        guardState: VisibilityGuardState,
        route: OfflineRoute?,
        activeLaneOverlay: LaneOverlayData?,
        snappedShapeIndex: Int,
        laneMinZoom: Double,
        viewport: MapViewportMetrics?,
        markerStyle: String,
        isNightMode: Boolean,
        isFollowing: Boolean,
        isManualPanActive: Boolean,
        anchorLowerThird: Boolean,
        anchorLowerQuarter: Boolean,
        isCar: Boolean,
        sink: CameraFrameSink?,
        onDrawMarker: (lat: Double, lon: Double, bearingDeg: Float) -> Unit,
        preSampledPose: SynchronizedMapPose? = null,
        recordDiagnostics: Boolean = true,
        allowUnprotectedCandidateForNegativeControl: Boolean = false,
        displayVisible: Boolean = true
    ): CameraFrameExecutionRecord? {
        val pose = preSampledPose ?: animator.sample(nowMs) ?: return null
        val autoFollowActive = isFollowing && !isManualPanActive
        val liveCam = sink?.currentCameraState()
        val candidateBaseCam = if (pose.updateCamera && autoFollowActive) {
            CameraPoseState(
                pose.camLat, pose.camLon, pose.camZoom, pose.camTilt, pose.camBearing, pose.paddingArray()
            )
        } else if (liveCam != null) {
            liveCam
        } else {
            CameraPoseState(
                pose.camLat, pose.camLon, pose.camZoom, pose.camTilt, pose.camBearing, pose.paddingArray()
            )
        }

        // 2. Apply actual lane display shift
        val shift = laneShiftController.computeShift(
            nowMs = nowMs,
            zoom = candidateBaseCam.zoom,
            route = route,
            overlay = activeLaneOverlay,
            markerLat = pose.markerLat,
            markerLon = pose.markerLon,
            markerBearingDeg = pose.markerBearing,
            snappedShapeIndex = snappedShapeIndex,
            minVisibleZoom = laneMinZoom
        )
        val drawLat = pose.markerLat + shift.dLat
        val drawLon = pose.markerLon + shift.dLon
        val drawLoc = LatLon(drawLat, drawLon)
        onDrawMarker(drawLat, drawLon, pose.markerBearing)

        val requestedCam = if (pose.updateCamera && autoFollowActive) {
            candidateBaseCam.copy(
                targetLat = candidateBaseCam.targetLat + shift.dLat,
                targetLon = candidateBaseCam.targetLon + shift.dLon
            )
        } else {
            candidateBaseCam
        }

        // If viewport invalid, apply raw camera only when updating camera
        if (viewport == null || !viewport.isValid) {
            val shouldApply = pose.updateCamera && autoFollowActive && sink != null
            if (shouldApply) sink!!.applyCamera(requestedCam)
            val emptyPt = ScreenPoint(Float.NaN, Float.NaN)
            val emptyClear = VisibilityClearance(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 1f)
            return CameraFrameExecutionRecord(
                nowMs, drawLat, drawLon, pose.markerBearing, requestedCam, emptyPt, 0f, 0f,
                false, VisibilityEscalationLevel.NONE, false, 0L, requestedCam, emptyPt, emptyClear,
                false, false, shouldApply, shift.isAnimatingFade
            )
        }

        // 4. Actual rotated marker bounds at current zoom and relative bearing
        val relRot = CompassTracker.shortestAngleDelta(requestedCam.bearing.toFloat(), pose.markerBearing)
        val bounds = MarkerScreenBounds.forStyle(
            markerStyle = markerStyle,
            pixelRatio = viewport.density,
            relativeRotationDeg = relRot,
            zoom = requestedCam.zoom,
            isNightMode = isNightMode
        )

        // 5. Pre-frame validation BEFORE applying
        val rawPt = NavigationViewportFraming.projectLatLonToScreen(
            drawLoc, requestedCam.targetLat, requestedCam.targetLon, requestedCam.zoom,
            requestedCam.tilt, requestedCam.bearing, requestedCam.padding, viewport
        )
        val rawClearance = VehicleVisibilityGuard.computeClearance(rawPt, viewport, bounds)

        // 6. Pre-frame correction whenever autoFollowActive (covers BOTH active camera frames AND
        // marker-only updates while follow is expected, e.g., stationary/reroute holds; NEVER manual pan!)
        var finalCam = requestedCam
        var correctionApplied = false
        var escalation = VisibilityEscalationLevel.NONE
        var emergency = false
        var corrDurationMs = 0L
        var needsCameraApply = pose.updateCamera && autoFollowActive

        if (!allowUnprotectedCandidateForNegativeControl && autoFollowActive && !rawClearance.isInsideSafeRect) {
            val guarded = VehicleVisibilityGuard.evaluateAndCorrect(
                renderedVehicleLoc = drawLoc,
                desiredCameraTarget = LatLon(requestedCam.targetLat, requestedCam.targetLon),
                desiredZoom = requestedCam.zoom,
                desiredTilt = requestedCam.tilt,
                bearingDeg = requestedCam.bearing,
                desiredPadding = requestedCam.padding,
                viewport = viewport,
                bounds = bounds,
                isFollowing = true,
                anchorLowerThird = anchorLowerThird,
                anchorLowerQuarter = anchorLowerQuarter,
                state = guardState,
                nowMs = nowMs,
                isCar = isCar,
                recordDiagnostics = recordDiagnostics
            )
            finalCam = CameraPoseState(
                guarded.target.lat, guarded.target.lon, guarded.zoom, guarded.tilt, guarded.bearing, guarded.padding
            )
            correctionApplied = guarded.wasCorrected
            escalation = guarded.escalationLevel
            emergency = escalation == VisibilityEscalationLevel.EMERGENCY_CENTERED
            corrDurationMs = guarded.measuredCorrectionDurationMs
            needsCameraApply = true

            // 7. Feed corrective camera state back into animator (remove lane shift before storing base cam)
            animator.applyCorrectiveCameraFeedback(
                nowMs = nowMs,
                camLat = finalCam.targetLat - shift.dLat,
                camLon = finalCam.targetLon - shift.dLon,
                camZoom = finalCam.zoom,
                camTilt = finalCam.tilt,
                camBearing = finalCam.bearing,
                padding = finalCam.padding
            )
        } else if (recordDiagnostics && autoFollowActive) {
            CarViewDiagnosticsStore.recordPredictedPreFrame(
                isCar = isCar, unsafeCandidate = !rawClearance.isInsideSafeRect,
                prevented = false, isEmergency = false, physicallyConstrained = rawClearance.physicallyConstrained
            )
        }

        // 8. Single approved camera application
        val applied = needsCameraApply && sink != null
        if (applied) sink!!.applyCamera(finalCam)

        // 9. Post-apply live projection verification (feeds residual SDK mismatch back into animator)
        val livePt = sink?.projectLiveScreenLocation(drawLat, drawLon)
        var verifiedPt = livePt ?: NavigationViewportFraming.projectLatLonToScreen(
            drawLoc, finalCam.targetLat, finalCam.targetLon, finalCam.zoom,
            finalCam.tilt, finalCam.bearing, finalCam.padding, viewport
        )
        val finalRelRot = CompassTracker.shortestAngleDelta(finalCam.bearing.toFloat(), pose.markerBearing)
        val finalBounds = MarkerScreenBounds.forStyle(
            markerStyle, viewport.density, finalRelRot, zoom = finalCam.zoom, isNightMode = isNightMode
        )
        var finalClearance = VehicleVisibilityGuard.computeClearance(verifiedPt, viewport, finalBounds)
        var liveRecovery = false

        if (!allowUnprotectedCandidateForNegativeControl && livePt != null && autoFollowActive && !finalClearance.isInsideSafeRect && !finalClearance.physicallyConstrained) {
            if (guardState.activeCorrectionStartMs == 0L) guardState.activeCorrectionStartMs = nowMs
            guardState.lastThreatMs = nowMs
            val safePad = NavigationViewportFraming.computeSafeCameraPadding(
                viewport, anchorLowerThird = false, anchorLowerQuarter = false, anchorFractionOverride = 0.56
            )
            val safeZoom = (finalCam.zoom - VehicleVisibilityGuard.ZOOM_STEP).coerceAtLeast(VehicleVisibilityGuard.EMERGENCY_MIN_ZOOM)
            val safeTilt = (finalCam.tilt - VehicleVisibilityGuard.PITCH_STEP_DEG).coerceAtLeast(0.0)
            finalCam = CameraPoseState(drawLat, drawLon, safeZoom, safeTilt, finalCam.bearing, safePad)
            sink.applyCamera(finalCam)
            animator.applyCorrectiveCameraFeedback(
                nowMs, drawLat - shift.dLat, drawLon - shift.dLon, safeZoom, safeTilt, finalCam.bearing, safePad
            )
            val postRecoveryPt = sink.projectLiveScreenLocation(drawLat, drawLon)
            if (postRecoveryPt != null) {
                verifiedPt = postRecoveryPt
                finalClearance = VehicleVisibilityGuard.computeClearance(verifiedPt, viewport, finalBounds)
            }
            liveRecovery = true; correctionApplied = true; emergency = true
            escalation = VisibilityEscalationLevel.EMERGENCY_CENTERED
            corrDurationMs = (nowMs - guardState.activeCorrectionStartMs).coerceAtLeast(0L)
            if (recordDiagnostics) {
                CarViewDiagnosticsStore.recordVisibilityCorrection(isCar, corrDurationMs, isEmergency = true, nowMs = nowMs)
            }
        }

        if (recordDiagnostics) {
            val pctX = ((verifiedPt.x - viewport.usableLeft) / viewport.usableWidth) * 100f
            val pctY = ((verifiedPt.y - viewport.usableTop) / viewport.usableHeight) * 100f
            CarViewDiagnosticsStore.recordActualMarkerScreenState(
                isCar = isCar, screenX = verifiedPt.x, screenY = verifiedPt.y,
                usablePctX = pctX, usablePctY = pctY,
                topClearanceDp = finalClearance.topDp, bottomClearanceDp = finalClearance.bottomDp,
                leftClearanceDp = finalClearance.leftDp, rightClearanceDp = finalClearance.rightDp,
                actualMarkerTopDp = finalClearance.actualTopDp, actualMarkerBottomDp = finalClearance.actualBottomDp,
                actualMarkerLeftDp = finalClearance.actualLeftDp, actualMarkerRightDp = finalClearance.actualRightDp,
                safetyMarginViolated = finalClearance.isSafetyMarginViolated,
                actualMarkerClipped = finalClearance.isActualMarkerClipped,
                displayVisible = displayVisible
            )
        }

        return CameraFrameExecutionRecord(
            nowMs = nowMs,
            drawMarkerLat = drawLat,
            drawMarkerLon = drawLon,
            markerBearingDeg = pose.markerBearing,
            requestedCamera = requestedCam,
            predictedMarkerBeforeCorrection = rawPt,
            rawPredictedOverflowPx = rawClearance.maxOverflowPx,
            rawActualMarkerOverflowPx = rawClearance.actualMarkerOverflowPx,
            correctionApplied = correctionApplied,
            escalationLevel = escalation,
            emergencyCorrection = emergency,
            measuredCorrectionDurationMs = corrDurationMs,
            finalCamera = finalCam,
            finalProjectedMarker = verifiedPt,
            finalClearance = finalClearance,
            liveProjectionVerified = livePt != null,
            liveProjectionRecoveryApplied = liveRecovery,
            cameraWasApplied = applied || liveRecovery,
            isAnimatingLaneFade = shift.isAnimatingFade
        )
    }
}

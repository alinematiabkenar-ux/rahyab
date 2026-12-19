package com.example.ui

import com.example.car.CarCameraProfile
import com.example.data.search.OfflinePlaceSearchEngine
import com.example.map.LaneOverlayBuilder
import com.example.navigation.ActiveNavigationState
import com.example.navigation.ApproachSignalKind
import com.example.navigation.LatLon
import com.example.navigation.TravelMode
import com.example.navigation.TurnFocusConfig
import com.example.navigation.TurnFocusPlanner
import com.example.navigation.TurnFocusStage
import com.example.navigation.TurnFocusStageHelper
import com.example.navigation.ValhallaResponseParser

/**
 * F2 & F4: Orchestrates two-stage Turn Focus mode evaluation (1 km approach framing -> traffic-signal
 * or distance/time lane-level tightening -> completion-based release), independent optional audio cues,
 * suppression of speed zoom-out during focus, rock-steady red-light stop behavior, and user pan respect.
 */
internal fun RahYabViewModel.resetTurnFocusImpl() {
    voiceManager.cancelTurnFocusBeeps()
    turnFocusTracker.reset()
    turnFocusUserPannedDuringActive = false
    turnFocusPendingEnterAnim = false
    turnFocusPendingTightenAnim = false
    turnFocusPendingEnterAnimMs = TurnFocusPlanner.DEFAULT_ENTER_ANIM_MS
    turnFocusPendingExitAnim = false
    lastFocusCameraTarget = null
    val cur = _navigationState.value
    if (cur.turnFocusActive || cur.turnFocusCameraActive || cur.turnFocusStage != TurnFocusStage.NONE) {
        _navigationState.value = cur.copy(
            turnFocusActive = false,
            turnFocusCameraActive = false,
            turnFocusIsHighway = false,
            turnFocusManeuverIndex = -1,
            turnFocusTriggerDistanceMeters = 0.0,
            turnFocusEnterAnimMs = TurnFocusPlanner.DEFAULT_ENTER_ANIM_MS,
            turnFocusClosePair = false,
            turnFocusStage = TurnFocusStage.NONE,
            turnFocusTargetZoom = 0.0,
            turnFocusFinalSignalDistanceBeforeManeuverMeters = null,
            turnFocusPassedFinalSignal = false
        )
    }
}

internal fun RahYabViewModel.evaluateTurnFocusImpl(
    state: ActiveNavigationState,
    speedMps: Float
): ActiveNavigationState {
    val s = settings.value
    val config = TurnFocusConfig(
        enabled = s.turnFocusModeEnabled,
        beepsEnabled = s.turnFocusBeepsEnabled,
        cityDistanceMeters = s.turnFocusCityDistanceMeters.toDouble(),
        highwayDistanceMeters = s.turnFocusHighwayDistanceMeters.toDouble(),
        wideHighwayEarlierEnabled = s.turnFocusWideHighwayEarlierEnabled
    )
    val availableSignals = if (_visibleTrafficLights.value.isNotEmpty()) {
        _visibleTrafficLights.value + cachedDbHazards
    } else {
        cachedDbHazards
    }
    val timingSpeed = if (state.timingLookaheadMeters > 0.0) state.effectiveTimingSpeedMps else speedMps
    val decision = turnFocusTracker.evaluate(
        route = state.route,
        currentManeuverIndex = state.currentManeuverIndex,
        snappedShapeIndex = state.snappedShapeIndex,
        distanceToNextManeuverMeters = state.effectiveTimingDistanceToNextMeters,
        speedMps = timingSpeed,
        travelMode = state.effectiveTravelMode,
        isNavigating = state.isNavigating,
        isOffRoute = state.isOffRoute,
        isRerouting = state.isRerouting,
        hasArrived = state.hasArrived,
        config = config,
        snappedLocation = state.snappedLocation,
        gpsAgeMs = state.lastGpsFixAgeMs,
        snappedBearing = state.timingBearingDegrees,
        trafficSignals = availableSignals,
        timingProgressMeters = state.timingCompensatedProgressMeters.takeIf { state.timingLookaheadMeters > 0.0 }
    )

    if (decision.justEnded && !decision.isActive) {
        voiceManager.cancelTurnFocusBeeps()
        turnFocusUserPannedDuringActive = false
        turnFocusPendingEnterAnim = false
        turnFocusPendingTightenAnim = false
        turnFocusPendingEnterAnimMs = TurnFocusPlanner.DEFAULT_ENTER_ANIM_MS
        turnFocusPendingExitAnim = true
        lastFocusCameraTarget = null
        val endedState = state.copy(
            turnFocusActive = false,
            turnFocusCameraActive = false,
            turnFocusIsHighway = false,
            turnFocusManeuverIndex = -1,
            turnFocusTriggerDistanceMeters = 0.0,
            turnFocusEnterAnimMs = TurnFocusPlanner.DEFAULT_ENTER_ANIM_MS,
            turnFocusClosePair = false,
            turnFocusStage = TurnFocusStage.NONE,
            turnFocusTargetZoom = 0.0,
            turnFocusFinalSignalDistanceBeforeManeuverMeters = null,
            turnFocusPassedFinalSignal = false
        )
        _navigationState.value = endedState
        com.example.diagnostics.GuidanceTraceStore.record(com.example.diagnostics.GuidanceSurface.PHONE_SCREEN, com.example.diagnostics.GuidanceTraceEventType.FOCUS_DECISION, com.example.diagnostics.GuidanceTraceObservation.DECISION_ONLY, maneuverIndex = state.turnFocusManeuverIndex, alongRouteDistanceM = state.effectiveTimingDistanceToNextMeters, speedMps = state.effectiveTimingSpeedMps, gpsAgeMs = state.lastGpsFixAgeMs, detail = "ended")
        return endedState
    }

    val signalDist = if (decision.isActive && decision.matchedSignal.kind != ApproachSignalKind.NONE) {
        decision.matchedSignal.distanceBeforeManeuverMeters
    } else null

    if (decision.justEntered) {
        turnFocusUserPannedDuringActive = false
        turnFocusPendingExitAnim = false
        turnFocusPendingEnterAnim = true
        turnFocusPendingTightenAnim = false
        turnFocusPendingEnterAnimMs = decision.recommendedEnterAnimMs
        lastFocusCameraTarget = null
        val focusM = state.route?.maneuvers?.firstOrNull { it.index == decision.maneuverIndex } ?: state.currentManeuver
        val showPanelNow = state.showLaneStrip || com.example.navigation.LanePanelVisibilityPolicy.shouldForceLaneStripDuringFocus(
            turnFocusActive = true, maneuver = focusM, decision = state.laneDecision
        )
        val isClosePair = decision.closeFollowingTurnDistanceMeters != null
        // Visual guidance starts on THIS navigation update — never delayed by speech or optional beeps
        val enteredState = state.copy(
            showLaneStrip = showPanelNow,
            turnFocusActive = true,
            turnFocusCameraActive = true,
            turnFocusIsHighway = decision.isHighway,
            turnFocusManeuverIndex = decision.maneuverIndex,
            turnFocusTriggerDistanceMeters = decision.triggerDistanceMeters,
            turnFocusEnterAnimMs = decision.recommendedEnterAnimMs,
            turnFocusClosePair = isClosePair,
            turnFocusStage = decision.stage,
            turnFocusTargetZoom = decision.targetZoom,
            turnFocusFinalSignalDistanceBeforeManeuverMeters = signalDist,
            turnFocusPassedFinalSignal = decision.matchedSignal.hasPassedSignal
        )
        _navigationState.value = enteredState
        com.example.diagnostics.GuidanceTraceStore.record(com.example.diagnostics.GuidanceSurface.PHONE_SCREEN, com.example.diagnostics.GuidanceTraceEventType.FOCUS_DECISION, com.example.diagnostics.GuidanceTraceObservation.DECISION_ONLY, maneuverIndex = decision.maneuverIndex, alongRouteDistanceM = state.effectiveTimingDistanceToNextMeters, speedMps = state.effectiveTimingSpeedMps, gpsAgeMs = state.lastGpsFixAgeMs, settingsSummary = com.example.diagnostics.GuidanceTraceStore.summarizeSettings(s), dataAvailability = com.example.diagnostics.GuidanceTraceStore.summarizeDataAvailability(enteredState), detail = "entered stage=${decision.stage.name} hwy=${decision.isHighway} trigM=${decision.triggerDistanceMeters.toInt()} sig=${decision.matchedSignal.kind.name}")
        com.example.diagnostics.GuidanceTraceStore.record(com.example.diagnostics.GuidanceSurface.PHONE_SCREEN, com.example.diagnostics.GuidanceTraceEventType.CAMERA_COMMAND_SENT, com.example.diagnostics.GuidanceTraceObservation.MEASURED_APP, maneuverIndex = decision.maneuverIndex, alongRouteDistanceM = state.effectiveTimingDistanceToNextMeters, speedMps = state.effectiveTimingSpeedMps, detail = "pendingEnterAnimMs=${decision.recommendedEnterAnimMs} targetZ=${decision.targetZoom}")

        // Optional audio cues proceed completely independently of visual camera transition
        val expectedRouteId = enteredState.route?.id
        val expectedManeuverIndex = decision.maneuverIndex
        if (decision.shouldBeep) {
            val isStillValid: () -> Boolean = {
                val cur = _navigationState.value
                cur.isNavigating &&
                    !cur.isRerouting &&
                    !cur.isOffRoute &&
                    !cur.hasArrived &&
                    cur.route?.id == expectedRouteId &&
                    (cur.activeTurnFocusManeuver?.index ?: cur.currentManeuver?.index) == expectedManeuverIndex
            }
            val phraseProvider: () -> String? = {
                val cur = _navigationState.value
                val curSettings = settings.value
                val maneuver = cur.activeTurnFocusManeuver ?: cur.currentManeuver
                if (!curSettings.turnFocusShortPhraseEnabled || !isStillValid() || maneuver == null ||
                    com.example.navigation.CloseTurnVoicePolicy.shouldUseShortTurnCue(cur.route, maneuver, cur.currentManeuverIndex)
                ) {
                    null
                } else {
                    val activeDecision = cur.laneDecision
                        ?.takeIf { it.maneuverIndex == maneuver.index }
                        ?: com.example.navigation.LaneGuidanceDecision.evaluate(maneuver)
                    val curTimingSpeed = cur.effectiveTimingSpeedMps
                    val curTimingDist = cur.effectiveTimingDistanceToNextMeters
                    val isHwyNow = cur.turnFocusIsHighway || maneuver.isHighwayRoad || maneuver.isHighwayExitOrSplit || curTimingSpeed >= 20f
                    val interSignals = cur.turnFocusFinalSignalDistanceBeforeManeuverMeters
                        ?.takeIf { it > com.example.navigation.RouteTrafficSignalMatcher.AT_TARGET_INTERSECTION_RADIUS_METERS }
                        ?.let { listOf(it) }
                        .orEmpty()
                    val result = com.example.navigation.LaneWideningVoiceHelper.resolveTurnFocusPostBeepPhrase(
                        route = cur.route,
                        maneuver = maneuver,
                        distanceToManeuverMeters = curTimingDist,
                        speedMps = curTimingSpeed,
                        isHighway = isHwyNow,
                        decision = activeDecision,
                        assumedLane = currentAssumedLane,
                        intermediateSignalDistances = interSignals,
                        scheduler = laneVoiceCueScheduler,
                        unit = curSettings.distanceUnit,
                        language = curSettings.language
                    )
                    val phrase = result.phrase
                    if (!phrase.isNullOrBlank() && result.consumesMainCue) {
                        laneVoiceCueScheduler.markMainSpokenExternally(maneuver.index, phrase, System.currentTimeMillis())
                        val targets = com.example.navigation.LaneVoiceCueBuilder.resolveUsableTargetIndices(activeDecision)
                        val cross = com.example.navigation.LaneVoiceCueScheduler.computeLanesToCross(targets, activeDecision.slots.size, currentAssumedLane)
                        val prof = cur.route?.laneSectionProfilesByManeuverIndex?.get(maneuver.index)
                        com.example.navigation.LaneVoiceLogStore.record(
                            maneuverIndex = maneuver.index,
                            distanceMeters = cur.distanceToNextManeuverMeters,
                            speedMps = cur.currentSpeedMps,
                            phrase = phrase,
                            confidence = activeDecision.confidence,
                            assumedLane = currentAssumedLane,
                            lanesToCross = cross,
                            mode = com.example.navigation.LaneVoiceLogStore.MODE_TURN_FOCUS,
                            isWideningCue = result.isWideningCue,
                            wideningStatus = prof?.status,
                            wideningDistanceBeforeManeuverMeters = prof?.wideningDistanceBeforeManeuverMeters,
                            addedSide = prof?.addedSide
                        )
                    }
                    phrase
                }
            }
            voiceManager.playTurnFocusBeeps(
                language = s.language,
                speakShortPhrase = s.turnFocusShortPhraseEnabled,
                context = com.example.navigation.SpeechContextTag(
                    routeId = expectedRouteId,
                    maneuverIndex = expectedManeuverIndex,
                    stage = "turn_focus"
                ),
                isStillValid = isStillValid,
                phraseProvider = phraseProvider,
                onAllBeepsFinished = {}
            )
        }
        return enteredState
    }

    if (decision.justTightenedToLaneLevel) {
        turnFocusPendingTightenAnim = true
    }

    val focusM = if (decision.isActive) {
        state.route?.maneuvers?.firstOrNull { it.index == decision.maneuverIndex } ?: state.currentManeuver
    } else null
    val keepPanelVisible = state.showLaneStrip || com.example.navigation.LanePanelVisibilityPolicy.shouldForceLaneStripDuringFocus(
        turnFocusActive = decision.isActive, maneuver = focusM, decision = state.laneDecision
    )
    val updated = state.copy(
        showLaneStrip = keepPanelVisible,
        turnFocusActive = decision.isActive,
        turnFocusCameraActive = decision.isActive && state.turnFocusCameraActive,
        turnFocusIsHighway = if (decision.isActive) decision.isHighway else false,
        turnFocusManeuverIndex = if (decision.isActive) decision.maneuverIndex else -1,
        turnFocusTriggerDistanceMeters = if (decision.isActive) decision.triggerDistanceMeters else 0.0,
        turnFocusEnterAnimMs = if (decision.isActive) state.turnFocusEnterAnimMs else TurnFocusPlanner.DEFAULT_ENTER_ANIM_MS,
        turnFocusClosePair = decision.isActive && decision.closeFollowingTurnDistanceMeters != null,
        turnFocusStage = if (decision.isActive) decision.stage else TurnFocusStage.NONE,
        turnFocusTargetZoom = if (decision.isActive) decision.targetZoom else 0.0,
        turnFocusFinalSignalDistanceBeforeManeuverMeters = signalDist,
        turnFocusPassedFinalSignal = decision.isActive && decision.matchedSignal.hasPassedSignal
    )
    _navigationState.value = updated
    return updated
}

internal fun RahYabViewModel.computeFocusOrFollowCameraCommandImpl(
    state: ActiveNavigationState,
    targetLoc: LatLon,
    speedMps: Float,
    heading: Float,
    simMultiplier: Int,
    cameraAnimMs: Int,
    forceRecenterNow: Boolean,
    fixTimestampMs: Long = 0L
): CameraTargetCommand? {
    val s = settings.value
    val mode = state.effectiveTravelMode
    val activeRouteId = state.route?.id
    val currentGeneration = _cameraGeneration.value

    // F4: Active Turn Focus camera override — suppresses speed zoom-out, keeps car in lower quarter,
    // avoids restarting enter animation on steady GPS updates, and holds steady during red-light stops
    if (state.turnFocusCameraActive && !turnFocusUserPannedDuringActive && mode == TravelMode.DRIVE) {
        val enterAnim = turnFocusPendingEnterAnim
        turnFocusPendingEnterAnim = false
        val tightenAnim = turnFocusPendingTightenAnim
        turnFocusPendingTightenAnim = false

        val effectiveStage = if (state.turnFocusStage != TurnFocusStage.NONE) {
            state.turnFocusStage
        } else {
            TurnFocusStage.LANE_LEVEL
        }
        val focusZoom = if (state.turnFocusTargetZoom > 0.0) {
            state.turnFocusTargetZoom
        } else {
            TurnFocusStageHelper.computeTargetZoom(
                stage = effectiveStage,
                remainingMeters = state.displayedManeuverDistanceMeters,
                isHighway = state.turnFocusIsHighway,
                isClosePair = state.turnFocusClosePair
            )
        }
        val focusTilt = if (s.is3DView) TurnFocusPlanner.FOCUS_TILT_3D else 0.0
        val displayedManeuver = state.displayedManeuver
        val framedTarget = TurnFocusStageHelper.computeApproachCameraTarget(
            route = state.route,
            maneuver = displayedManeuver,
            vehicleLoc = targetLoc,
            remainingMeters = state.displayedManeuverDistanceMeters,
            stage = effectiveStage
        )
        val junctionPivot = state.route?.let { r ->
            displayedManeuver?.let { m ->
                r.shape.getOrNull(m.beginShapeIndex.coerceIn(0, r.shape.lastIndex.coerceAtLeast(0)))
            }
        }

        // Stationary red-light guard: keep camera rock-steady without re-triggering animations
        val prevFocus = lastFocusCameraTarget
        if (!enterAnim && !tightenAnim && !forceRecenterNow && speedMps < 0.5f && prevFocus != null &&
            prevFocus.routeId == activeRouteId &&
            prevFocus.maneuverIndex == state.turnFocusManeuverIndex &&
            kotlin.math.abs(prevFocus.zoom - focusZoom) < 0.05 &&
            kotlin.math.abs(prevFocus.tilt - focusTilt) < 0.5 &&
            ValhallaResponseParser.angleDiffDegrees(prevFocus.bearing, heading.toDouble()) < 4.0 &&
            OfflinePlaceSearchEngine.haversineMeters(prevFocus.lat, prevFocus.lon, framedTarget.lat, framedTarget.lon) < 2.5
        ) {
            return null
        }

        val animMs = when {
            enterAnim -> turnFocusPendingEnterAnimMs.coerceIn(
                TurnFocusPlanner.MIN_ENTER_ANIM_MS,
                CarCameraProfile.FOCUS_ENTER_ANIM_MS
            )
            tightenAnim -> TurnFocusStageHelper.TIGHTEN_ANIM_MS
            state.isSimulatingDrive -> cameraAnimMs
            else -> minOf(380, cameraAnimMs.coerceAtLeast(TurnFocusPlanner.MIN_ENTER_ANIM_MS))
        }
        val cmd = CameraTargetCommand(
            lat = framedTarget.lat,
            lon = framedTarget.lon,
            zoom = focusZoom,
            tilt = focusTilt,
            bearing = heading.toDouble(),
            animationDurationMs = animMs,
            anchorLowerThird = false,
            anchorLowerQuarter = true,
            routeId = activeRouteId,
            maneuverIndex = state.turnFocusManeuverIndex,
            generation = currentGeneration,
            isFocusCommand = true,
            vehicleLat = targetLoc.lat,
            vehicleLon = targetLoc.lon,
            vehicleBearing = heading.toDouble(),
            fixTimestampMs = fixTimestampMs,
            isRecenterOrSnap = forceRecenterNow,
            isTransitionAnim = enterAnim || tightenAnim || forceRecenterNow,
            junctionPivotLat = junctionPivot?.lat,
            junctionPivotLon = junctionPivot?.lon
        )
        lastFocusCameraTarget = cmd
        return cmd
    }

    lastFocusCameraTarget = null
    val exitAnim = turnFocusPendingExitAnim
    if (exitAnim) turnFocusPendingExitAnim = false

    val isLaneOverlayActive = !state.hasArrived &&
        LaneOverlayBuilder.build(
            route = state.route,
            currentManeuverIndex = state.currentManeuverIndex,
            snappedShapeIndex = state.snappedShapeIndex,
            distanceToNextManeuverMeters = state.distanceToNextManeuverMeters,
            travelMode = mode,
            isOffRoute = state.isOffRoute,
            enabled = s.laneHighlightOnMapEnabled,
            isFocusMode = state.turnFocusActive,
            focusManeuverIndex = state.turnFocusManeuverIndex,
            laneConfidence = state.laneConfidence,
            showVehicleInRecommendedLane = s.showVehicleInRecommendedLane
        ) != null

    val update = cameraFollowController.computeFollowCameraUpdate(
        lat = targetLoc.lat,
        lon = targetLoc.lon,
        speedMps = speedMps,
        headingDegrees = heading,
        isHeadingUpMode = _isHeadingUpMode.value,
        is3DView = s.is3DView,
        isNavigating = true,
        simulationSpeedMultiplier = simMultiplier,
        forceImmediate = forceRecenterNow || exitAnim,
        isWalkingMode = state.isWalkingMode,
        travelMode = mode,
        minZoomFloor = if (isLaneOverlayActive) 16.5 else null
    ) ?: return null

    val effectiveAnimMs = when {
        exitAnim -> CarCameraProfile.FOCUS_EXIT_ANIM_MS
        state.isSimulatingDrive -> cameraAnimMs
        else -> navigationHub.stateStore.phonePoseIntervalTracker.nextAnimDurationMs(fixTimestampMs, false, simMultiplier, forceRecenterNow)
    }
    return CameraTargetCommand(
        lat = update.lat,
        lon = update.lon,
        zoom = update.zoom,
        tilt = update.tilt,
        bearing = update.bearing,
        animationDurationMs = effectiveAnimMs,
        anchorLowerThird = update.anchorLowerThird,
        anchorLowerQuarter = false,
        routeId = activeRouteId,
        maneuverIndex = state.currentManeuver?.index ?: -1,
        generation = currentGeneration,
        isFocusCommand = false,
        vehicleLat = targetLoc.lat,
        vehicleLon = targetLoc.lon,
        vehicleBearing = heading.toDouble(),
        fixTimestampMs = fixTimestampMs,
        isRecenterOrSnap = forceRecenterNow,
        isTransitionAnim = exitAnim || forceRecenterNow
    )
}

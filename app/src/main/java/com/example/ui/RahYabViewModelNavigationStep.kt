package com.example.ui

import android.os.SystemClock
import androidx.lifecycle.viewModelScope
import com.example.i18n.BilingualFormatter
import com.example.navigation.ActiveNavigationState
import com.example.navigation.AheadAlert
import com.example.navigation.GpsFix
import com.example.navigation.LatLon
import com.example.navigation.LocationTracker
import com.example.navigation.ManeuverType
import com.example.navigation.RoadAlertKind
import com.example.navigation.RouteManeuver
import com.example.navigation.TravelMode
import com.example.service.NavigationForegroundService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun RahYabViewModel.handleNavigationGpsFixImpl(rawFix: GpsFix) {
    if (!navigationHub.ownerTracker.isCurrentOwner(com.example.navigation.NavigationOwner.PHONE)) return
    val fix = com.example.navigation.SharedFixPreprocessor.prepareFix(rawFix)
    val s = settings.value
    val availableHazards = if (_visibleTrafficLights.value.isNotEmpty()) cachedDbHazards + _visibleTrafficLights.value else cachedDbHazards
    val result = navController.processGpsFix(
        currentState = _navigationState.value, fix = fix, dbHazards = availableHazards,
        userReports = activeUserReports.value, unit = s.distanceUnit, language = s.language,
        speedAudioEnabled = s.speedWarningAudioEnabled, settings = s,
        fraCrossings = cachedFraCrossings, hpmsFallbackSpeedMph = hpmsFallbackCache.cachedSpeedMph
    )
    val offMeters = com.example.navigation.SharedFixPreprocessor.computeOffRouteMeters(result.state, fix)
    navigationHub.ownerTracker.handoffGrace.onFixProcessed(fix, offMeters, fix.elapsedRealtimeMs)
    applyNavigationStepResultImpl(
        state = result.state, shouldReroute = result.shouldReroute, maneuverToSpeak = result.maneuverToSpeak,
        alertToSpeak = result.alertToSpeak, triggerOverspeedChime = result.triggerOverspeedChime,
        fallbackLoc = LatLon(fix.lat, fix.lon), speedMps = fix.speedMps, cameraAnimMs = 450,
        rerouteSourceFix = fix, offRouteMeters = offMeters
    )
}

internal fun RahYabViewModel.applyNavigationStepResultImpl(
    state: ActiveNavigationState, shouldReroute: Boolean, maneuverToSpeak: Pair<RouteManeuver, String>?,
    alertToSpeak: AheadAlert?, triggerOverspeedChime: Boolean, fallbackLoc: LatLon?,
    speedMps: Float, cameraAnimMs: Int, rerouteSourceFix: GpsFix? = null, offRouteMeters: Double = 0.0
) {
    if (!navigationHub.ownerTracker.isCurrentOwner(com.example.navigation.NavigationOwner.PHONE)) return
    val s = settings.value
    val wasArrived = _navigationState.value.hasArrived
    val mode = state.effectiveTravelMode
    val isDriveMode = mode == TravelMode.DRIVE
    val speedDropAhead = if (isDriveMode && state.isNavigating && !state.hasArrived) {
        com.example.navigation.SpeedLimitChangeAhead.findNextDrop(
            route = state.route,
            snappedShapeIndex = state.snappedShapeIndex,
            currentSpeedLimitMph = state.currentSpeedLimitMph
        )
    } else null
    val visualDrop = speedDropAhead?.takeIf {
        it.distanceMeters <= com.example.navigation.SpeedLimitChangeAhead.VISUAL_SIGN_WINDOW_METERS
    }
    val prevNav = _navigationState.value
    val baseState = state.copy(
        upcomingSpeedLimitMph = visualDrop?.newLimitMph,
        upcomingSpeedLimitDistanceMeters = visualDrop?.distanceMeters,
        turnFocusActive = prevNav.turnFocusActive,
        turnFocusCameraActive = prevNav.turnFocusCameraActive,
        turnFocusIsHighway = prevNav.turnFocusIsHighway,
        turnFocusManeuverIndex = prevNav.turnFocusManeuverIndex,
        turnFocusTriggerDistanceMeters = prevNav.turnFocusTriggerDistanceMeters,
        turnFocusEnterAnimMs = prevNav.turnFocusEnterAnimMs,
        turnFocusClosePair = prevNav.turnFocusClosePair,
        turnFocusStage = prevNav.turnFocusStage,
        turnFocusTargetZoom = prevNav.turnFocusTargetZoom,
        turnFocusFinalSignalDistanceBeforeManeuverMeters = prevNav.turnFocusFinalSignalDistanceBeforeManeuverMeters,
        turnFocusPassedFinalSignal = prevNav.turnFocusPassedFinalSignal
    )
    val focusedState = evaluateTurnFocusImpl(baseState, speedMps)
    val validatedState = evaluateLaneConfidenceImpl(focusedState)
    val showLaneNow = validatedState.showLaneStrip ||
        com.example.navigation.LanePanelVisibilityPolicy.shouldForceLaneStripDuringFocus(
            validatedState.turnFocusActive, validatedState.activeTurnFocusManeuver ?: validatedState.currentManeuver, validatedState.laneDecision
        )
    val effectiveState = if (showLaneNow != validatedState.showLaneStrip) {
        validatedState.copy(showLaneStrip = showLaneNow)
    } else {
        validatedState
    }
    val curMForLane = effectiveState.currentManeuver
    val isHighwayNow = isDriveMode && (curMForLane?.isHighwayRoad == true || curMForLane?.isHighwayExitOrSplit == true || speedMps >= 20f)
    currentAssumedLane = if (isDriveMode) {
        assumedLaneTracker.updateFromNavigationStep(
            route = effectiveState.route,
            currentManeuverIndex = effectiveState.currentManeuverIndex,
            snappedShapeIndex = effectiveState.snappedShapeIndex,
            snappedLocation = effectiveState.snappedLocation,
            currentDecision = effectiveState.laneDecision,
            isHighway = isHighwayNow,
            isOffRoute = effectiveState.isOffRoute,
            isRerouting = effectiveState.isRerouting
        )
    } else {
        com.example.navigation.AssumedLane.UNKNOWN
    }
    val stateWithRef = applyManeuverReferenceImpl(effectiveState.copy(assumedLane = currentAssumedLane), cachedDbHazards + _visibleTrafficLights.value, speedMps)
    _navigationState.value = stateWithRef
    val publishedPose = navigationHub.stateStore.publishDisplayPose(stateWithRef, rerouteSourceFix, _userHeadingDegrees.value)
    if (prevNav.route?.id != effectiveState.route?.id ||
        prevNav.currentManeuverIndex != effectiveState.currentManeuverIndex ||
        (effectiveState.isOffRoute && !prevNav.isOffRoute)
    ) {
        voiceManager.cancelStaleForManeuverOrReroute(
            activeRouteId = effectiveState.route?.id,
            activeManeuverIndex = effectiveState.currentManeuver?.index
        )
        updatePlannedVoicePhrasesImpl(stateWithRef)
    }

    // Refresh nearby traffic lights & check visual-only ahead indicator (~300 ft, no voice)
    val navPos = state.snappedLocation ?: fallbackLoc
    if (isDriveMode && navPos != null && state.isNavigating && !state.hasArrived) {
        val heading = state.snappedBearing.takeIf { it.isFinite() }
        if (state.speedLimitSource != com.example.navigation.HpmsSpeedFallbackCache.SOURCE_OSM) {
            val roadIdent = state.currentManeuver?.streetNames?.firstOrNull()
            hpmsFallbackCache.maybeRefreshAsync(viewModelScope, System.currentTimeMillis(), navPos.lat, navPos.lon) {
                com.example.navigation.AdvancedRoadRouteEnricher.lookupFallbackSpeedMph(app.advancedRoadDataReader, app.extrasDbReader, navPos.lat, navPos.lon, heading, roadIdent)
            }
        }
        val curM = state.currentManeuver
        val isHwy = curM != null && (curM.isHighwayRoad || curM.isHighwayExitOrSplit)
        refreshHpmsThroughLanesImpl(navPos.lat, navPos.lon, heading, isHwy)
    }
    if (navPos != null && state.isNavigating && !state.hasArrived && s.showStopSignsOnMap) {
        refreshNearbyStopSignsImpl(navPos.lat, navPos.lon)
    }
    if (isDriveMode && navPos != null && (s.showTrafficLights || s.alertTrafficLightEnabled || s.turnFocusModeEnabled) && state.isNavigating && !state.hasArrived) {
        refreshNearbyTrafficLightsImpl(navPos.lat, navPos.lon)
        if (s.showTrafficLights) {
            val evalFix = GpsFix(
                lat = navPos.lat,
                lon = navPos.lon,
                bearing = state.snappedBearing,
                hasBearing = true,
                speedMps = speedMps,
                accuracyMeters = 5f,
                timestampMs = System.currentTimeMillis()
            )
            _aheadTrafficLightMeters.value = navController.findAheadTrafficLightMeters(
                evalFix,
                _visibleTrafficLights.value
            )
        } else {
            _aheadTrafficLightMeters.value = null
        }
    } else {
        _aheadTrafficLightMeters.value = null
    }

    // Overspeed & road alerts are gated via MinimalAlertsPolicy & AlertQuietWindowPolicy below.

    if (state.hasArrived && !wasArrived) {
        navigationHub.tripRecoveryCoordinator.onNavigationArrived()
        onNavigationArrivedForParkingImpl(isWalkingMode = !isDriveMode)
        val spoken = if (mode == TravelMode.WALK) {
            triggerWalkingArrivalVibrationImpl()
            if (_selectedPlace.value?.id == "parked_car") {
                voiceManager.speakCustomText(
                    com.example.i18n.stringsFor(s.language).parkedCarArrivedVoice,
                    s.language
                )
            } else {
                val arrivalManeuverType = state.route?.maneuvers?.lastOrNull()?.type ?: ManeuverType.ARRIVE
                voiceManager.speakArrival(arrivalManeuverType, state.destinationName, s.language)
            }
        } else {
            val arrivalManeuverType = state.route?.maneuvers?.lastOrNull()?.type ?: ManeuverType.ARRIVE
            voiceManager.speakArrival(arrivalManeuverType, state.destinationName, s.language)
        }
        _navigationState.value = _navigationState.value.copy(lastSpokenInstruction = spoken)
        if (isDriveMode && _originalFinalDestination.value != null) {
            onArrivedAtChosenParkingImpl()
        } else {
            if (isDriveMode) onArrivedForDestinationParkingImpl(state)
            arrivalEndJob?.cancel()
            arrivalEndJob = viewModelScope.launch {
                delay(6000L)
                if (_navigationState.value.hasArrived) stopNavigationImpl(preserveArrivalParkingCard = true)
            }
        }
    } else {
        navigationHub.tripRecoveryCoordinator.onNavigationProgress()
        val mergedWithLaneCue = if (isDriveMode) {
            evaluateLaneChangeCueImpl(effectiveState, speedMps, maneuverToSpeak)
        } else {
            false
        }
        val mergedLaneSentence = if (isDriveMode && !mergedWithLaneCue) {
            evaluateScheduledLaneVoiceImpl(effectiveState, speedMps, maneuverToSpeak)
        } else null
        if (!mergedWithLaneCue) {
            maneuverToSpeak?.let { (maneuver, stage) ->
                val useShortCloseTurn = com.example.navigation.CloseTurnVoicePolicy.shouldUseShortTurnCue(
                    route = effectiveState.route,
                    maneuver = maneuver,
                    hintIdx = effectiveState.currentManeuverIndex
                )
                val activeDecision = if (useShortCloseTurn) null else {
                    effectiveState.laneDecision?.takeIf { it.maneuverIndex == maneuver.index }
                }
                val backToBackNext = com.example.navigation.CloseTurnVoicePolicy.filterSpokenFollowUpManeuver(
                    route = effectiveState.route,
                    currentManeuver = maneuver,
                    currentHintIdx = effectiveState.currentManeuverIndex,
                    candidateFollowUp = com.example.navigation.ManeuverTimingPlanner.findBackToBackFollowUp(
                        route = effectiveState.route,
                        upcomingManeuverIdx = effectiveState.currentManeuverIndex,
                        speedMps = speedMps
                    )
                )
                val expectedRouteId = effectiveState.route?.id
                val mProfile = effectiveState.route?.laneSectionProfilesByManeuverIndex?.get(maneuver.index)
                val mIsHwy = maneuver.isHighwayRoad || maneuver.isHighwayExitOrSplit || speedMps >= 20f
                val mUnknownCap = if (mProfile?.status == com.example.navigation.LaneWideningStatus.UNKNOWN_BEFORE) {
                    com.example.navigation.LaneWideningVoiceHelper.computeUnknownBeforeCapMeters(effectiveState.route, maneuver, mIsHwy)
                } else null
                val spoken = voiceManager.speakManeuver(
                    maneuver = maneuver, distanceMeters = effectiveState.distanceToNextManeuverMeters, unit = s.distanceUnit,
                    language = s.language, announcementStage = stage,
                    includeLaneGuidance = !useShortCloseTurn && isDriveMode && s.turnFocusShortPhraseEnabled,
                    nextManeuver = backToBackNext, laneDecision = activeDecision, routeId = expectedRouteId,
                    useShortCloseTurn = useShortCloseTurn,
                    isStillValid = {
                        val cur = _navigationState.value
                        cur.isNavigating && !cur.isRerouting && !cur.hasArrived &&
                            cur.route?.id == expectedRouteId && cur.currentManeuver?.index == maneuver.index
                    },
                    mergedLaneSentence = mergedLaneSentence, sectionProfile = mProfile,
                    speedMps = speedMps, isHighway = mIsHwy, unknownBeforeApproachDrawMeters = mUnknownCap,
                    maneuverReference = stateWithRef.activeManeuverReference
                )
                _navigationState.value = _navigationState.value.copy(lastSpokenInstruction = spoken)
            }
        }
        dispatchNavigationAlertsImpl(
            state = stateWithRef,
            settings = s,
            mode = mode,
            isDriveMode = isDriveMode,
            speedMps = speedMps,
            alertToSpeak = alertToSpeak,
            speedDropAhead = speedDropAhead,
            fallbackLoc = fallbackLoc,
            navPos = navPos,
            maneuverToSpeakPresent = maneuverToSpeak != null
        )
    }

    // Update persistent foreground notification directly via NotificationManagerCompat.notify()
    val currentManeuver = effectiveState.displayedManeuver
    if (currentManeuver != null && effectiveState.isNavigating) {
        val distStr = BilingualFormatter.formatDistance(
            effectiveState.displayedManeuverDistanceMeters,
            s.distanceUnit,
            s.language
        )
        val etaStr = BilingualFormatter.formatDuration(effectiveState.remainingTimeSeconds, s.language)
        NavigationForegroundService.updateNotification(
            context = app,
            title = formatModeNotificationTitle(mode, distStr, etaStr, s.language),
            body = currentManeuver.streetNames.firstOrNull()?.ifBlank { currentManeuver.instructionEn }
                ?: currentManeuver.instructionEn
        )
    }

    // Follow driving camera unless user manually panned/zoomed away (or auto-recenter triggers after 10s > 10 mph)
    val nowElapsed = SystemClock.elapsedRealtime()
    var forceRecenterNow = false
    if (!(effectiveState.turnFocusActive && turnFocusUserPannedDuringActive) &&
        cameraFollowController.shouldAutoRecenter(
            isCameraFollowing = _isCameraFollowing.value,
            isPlaceOrPreviewOpen = false,
            speedMps = speedMps,
            nowMs = nowElapsed
        )
    ) {
        _isCameraFollowing.value = true
        forceRecenterNow = true
    }
    if (_isCameraFollowing.value && !shouldReroute && !effectiveState.isRerouting) {
        val targetLoc = effectiveState.snappedLocation ?: fallbackLoc
        if (targetLoc != null) {
            val heading = if (speedMps > LocationTracker.MIN_BEARING_SPEED_MPS || effectiveState.isSimulatingDrive) {
                effectiveState.snappedBearing
            } else {
                _userHeadingDegrees.value
            }
            val simMultiplier = if (effectiveState.isSimulatingDrive) _simulationSpeedMultiplier.value else 1
            val fixElapsedMs = publishedPose?.poseElapsedMs
                ?: rerouteSourceFix?.elapsedRealtimeMs?.takeIf { it > 0L }
                ?: SystemClock.elapsedRealtime()
            computeFocusOrFollowCameraCommandImpl(
                state = effectiveState, targetLoc = targetLoc, speedMps = speedMps, heading = heading,
                simMultiplier = simMultiplier, cameraAnimMs = cameraAnimMs, forceRecenterNow = forceRecenterNow,
                fixTimestampMs = fixElapsedMs
            )?.let { cmd -> _cameraCommand.value = cmd }
        }
    }

    if (shouldReroute) {
        val fixForReroute = rerouteSourceFix ?: state.snappedLocation?.let { loc ->
            GpsFix(
                lat = loc.lat, lon = loc.lon, bearing = state.snappedBearing, speedMps = speedMps,
                accuracyMeters = 5f, timestampMs = System.currentTimeMillis(), elapsedRealtimeMs = SystemClock.elapsedRealtime()
            )
        }
        if (fixForReroute != null) triggerAutomaticRerouteImpl(fixForReroute, offRouteMeters)
    }
}

internal fun RahYabViewModel.triggerAutomaticRerouteImpl(fix: GpsFix, offRouteMeters: Double = 0.0) {
    val dest = _selectedPlace.value ?: return
    val s = settings.value
    val activeMode = _navigationState.value.effectiveTravelMode
    val routingHeading = if (activeMode == TravelMode.DRIVE) LocationTracker.resolveRoutingHeadingDegrees(fix) else null
    val activePackCode = _navigationState.value.route?.routingPackCode
    val destKey = "${dest.id}:${dest.lat}:${dest.lon}"

    navigationHub.rerouteCoordinator.request(
        origin = com.example.navigation.NavigationOwner.PHONE,
        fix = fix,
        reason = "off_route",
        offRouteMeters = offRouteMeters,
        destinationKey = destKey,
        isStillNavigating = { _navigationState.value.isNavigating },
        currentDestinationKey = {
            val cur = _selectedPlace.value
            if (cur != null) "${cur.id}:${cur.lat}:${cur.lon}" else ""
        },
        onAcceptedMarkAndSpeak = {
            resetTurnFocusImpl()
            invalidatePendingCameraCommandsImpl()
            _navigationState.value = _navigationState.value.copy(
                isRerouting = true, showLaneStrip = false, showJunctionPreview = false,
                laneDecision = null, laneSideHint = null
            )
            voiceManager.speakRerouting(s.language)
        },
        executeRouting = {
            routingEngine.calculateRoutes(
                origin = LatLon(fix.lat, fix.lon), destination = LatLon(dest.lat, dest.lon),
                options = buildCurrentRouteOptionsImpl(s, activeMode), headingDegrees = routingHeading,
                allowDevOnlineFallback = s.devOnlineOregonMode, preferredPackCode = activePackCode, language = s.language
            ).map { it.firstOrNull() }
        },
        onApplyRoute = { newRoute ->
            navController.reset(); trafficLightVoiceEvaluator.reset()
            laneChangeCueTracker.reset(); laneVoiceCueScheduler.reset()
            assumedLaneTracker.onReroute(); currentAssumedLane = com.example.navigation.AssumedLane.UNKNOWN
            resetTurnFocusImpl(); invalidatePendingCameraCommandsImpl()
            speedLimitDropTracker.reset(); voiceManager.resetDeduplication()
            val spoken = voiceManager.speakStartInstruction(newRoute, s.language)
            if (spoken.isNotBlank()) navController.markExternalPromptSpoken()
            val updated = _navigationState.value.copy(
                route = newRoute, travelMode = activeMode, isWalkingMode = (activeMode == TravelMode.WALK),
                currentManeuverIndex = 0, snappedShapeIndex = 0, isOffRoute = false, isRerouting = false,
                remainingDistanceMeters = newRoute.distanceMeters, remainingTimeSeconds = newRoute.durationSeconds,
                dismissedJunctionManeuverIndex = -1,
                lastSpokenInstruction = spoken.ifBlank { _navigationState.value.lastSpokenInstruction }
            )
            _navigationState.value = updated
            navigationHub.stateStore.publishDisplayPose(updated, fix, _userHeadingDegrees.value)
            loadFraCrossingsForRouteImpl(newRoute, cachedDbHazards)
            RouteReferenceSessionCache.clear(); prefetchLandmarkPlacesForRouteImpl(newRoute)
            val firstManeuver = newRoute.maneuvers.firstOrNull()
            val etaStr = BilingualFormatter.formatDuration(newRoute.durationSeconds, s.language)
            NavigationForegroundService.updateNotification(
                context = app, title = formatModeNotificationTitle(activeMode, dest.name, etaStr, s.language),
                body = firstManeuver?.streetNames?.firstOrNull()?.ifBlank { firstManeuver.instructionEn }
                    ?: firstManeuver?.instructionEn ?: dest.name,
                force = true
            )
        },
        onClearReroutingFlag = {
            if (_navigationState.value.isRerouting) _navigationState.value = _navigationState.value.copy(isRerouting = false)
        }
    )
}

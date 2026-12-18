package com.example.ui

import android.os.SystemClock
import androidx.lifecycle.viewModelScope
import com.example.data.preferences.UserSettings
import com.example.data.search.OfflinePlaceSearchEngine
import com.example.data.search.RoadHazardPoint
import com.example.i18n.AppLanguage
import com.example.i18n.MapThemeMode
import com.example.navigation.CameraFollowController
import com.example.navigation.CompassTracker
import com.example.navigation.GpsFix
import com.example.navigation.LatLon
import com.example.navigation.LocationTracker
import com.example.navigation.SolarNightCalculator
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlin.math.abs

internal fun RahYabViewModel.invalidatePendingCameraCommandsImpl() {
    _cameraGeneration.value = _cameraGeneration.value + 1L
    _cameraCommand.value = null
}

internal fun RahYabViewModel.initializeViewModel() {
    packManager.isNavigationActiveProvider = { _navigationState.value.isNavigating }
    voiceManager.onStageNotConsumed = { routeId, maneuverIdx, stage ->
        navController.releaseUnspokenStage(routeId, maneuverIdx, stage)
    }
    packManager.onUpdatePostponed = {
        _snackbarMessage.value = com.example.i18n.stringsFor(settings.value.language).mapUpdatePostponedNotice
    }
    viewModelScope.launch {
        prefs.runOneTimeBuiltInVoiceMigrationIfNeeded()
        prefs.runOneTimeLaneColorMigrationIfNeeded()
        prefs.runOneTimeTurnFocusDistanceMigrationIfNeeded()
        prefs.runOneTimeSpokenLaneMigrationIfNeeded()
        packManager.applyPendingSwapsIfIdle()
        packManager.auditInstalledPacks()
    }
    initializeParkingSupportImpl()
    initializeOfflineVoicePacksImpl()

    // Track build version alignment across installed packs and refresh nearby cameras
    viewModelScope.launch {
        packsChangedTick.collect {
            _mismatchedBuildVersions.value = packManager.getMismatchedBuildVersions()
            val ref = getEffectiveReferenceLocation()
            refreshNearbyCamerasImpl(ref.lat, ref.lon, force = true)
            refreshNearbyTrafficLightsImpl(ref.lat, ref.lon, force = true)
            refreshNearbySpeedBumpsImpl(ref.lat, ref.lon, force = true)
            refreshNearbyStopSignsImpl(ref.lat, ref.lon, force = true)
        }
    }

    // Poll NWS severe driving weather alerts every 15 minutes when validated online and enabled
    viewModelScope.launch { while (true) { refreshWeatherAlertsIfEligibleImpl(); delay(15 * 60_000L) } }
    viewModelScope.launch {
        networkState.collect { net ->
            if (net.isValidated) {
                val g = com.example.data.online.ValidatedInternetGate
                val due = g.consumeDueRetriesOnValidated(setOf(g.KEY_WEATHER, g.KEY_MAP_UPDATES))
                if (g.KEY_WEATHER in due) refreshWeatherAlertsIfEligibleImpl()
                if (g.KEY_MAP_UPDATES in due) checkDailyMapUpdatesIfDueImpl()
                if (g.KEY_IMAGERY_MANIFEST in due) refreshImageryManifestImpl()
                if (g.KEY_ENHANCEMENT_MANIFEST in due) refreshAdvancedRoadManifestImpl()
                if (g.KEY_EXTRA_VOICES in due && net.isWifi) voicePackManager.extraManifestRepo.refreshAsync()
            }
        }
    }

    // Trigger one-time Persian TTS notice only for system TTS mode (voice config sync is owned by AppVoiceSettingsBinder)
    viewModelScope.launch {
        settings.collect { s ->
            if (s.language == AppLanguage.PERSIAN && !s.persianTtsNoticeShown &&
                !voiceManager.hasBuiltInPersianInstalled() &&
                s.persianVoiceMode == com.example.navigation.PersianVoiceMode.SYSTEM_TTS
            ) {
                val diag = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    voiceManager.awaitTtsReady(2_000L)
                    voiceManager.refreshTtsDiagnostics()
                }
                if (diag.isInitialized && !(diag.isPersianAvailable && diag.isPersianInstalled)) {
                    _showPersianTtsDialog.value = true
                }
            }
        }
    }

    // Auto-purge expired user driving reports every 60 seconds
    viewModelScope.launch {
        while (true) {
            val now = System.currentTimeMillis()
            _nowTick.value = now
            runCatching { userReportDao.purgeExpired(now) }
            delay(60_000L)
        }
    }

    // Start hardware compass sensor (automatically stops in background when not navigating)
    compassTracker.startIfActive()

    // Smoothly combine compass (< 3 mph) and GPS bearing (> 3 mph) for position arrow & heading-up map
    viewModelScope.launch {
        combine(
            currentGpsFix,
            compassTracker.headingDegrees,
            _navigationState
        ) { fix, compassHeading, nav ->
            when {
                nav.isNavigating && nav.isSimulatingDrive -> nav.snappedBearing
                fix != null && fix.speedMps > LocationTracker.MIN_BEARING_SPEED_MPS && fix.hasBearing -> {
                    if (nav.isNavigating && !nav.isOffRoute) nav.snappedBearing else fix.bearing
                }
                compassHeading != null -> compassHeading
                fix != null && fix.hasBearing -> fix.bearing
                else -> null
            }
        }.collect { targetHeading ->
            if (targetHeading != null) {
                val normalized = CompassTracker.normalizeAngle(targetHeading)
                val nowMs = SystemClock.elapsedRealtime()
                val nav = _navigationState.value
                val canPublishHeadingOnly = !nav.isNavigating && !nav.isSimulatingDrive &&
                    navigationHub.ownerTracker.isCurrentOwner(com.example.navigation.NavigationOwner.PHONE)
                if (!hasHeadingSample) {
                    hasHeadingSample = true; lastHeadingEmitElapsedMs = nowMs; _userHeadingDegrees.value = normalized
                    if (canPublishHeadingOnly) navigationHub.stateStore.publishHeadingOnlyDisplayPose(normalized, nav, nowMs)
                } else if (nowMs - lastHeadingEmitElapsedMs >= 100L) {
                    val blended = CompassTracker.lerpAngle(_userHeadingDegrees.value, normalized, 0.45f)
                    val delta = abs(CompassTracker.shortestAngleDelta(_userHeadingDegrees.value, blended))
                    if (delta >= 2.0f) {
                        lastHeadingEmitElapsedMs = nowMs; _userHeadingDegrees.value = blended
                        if (canPublishHeadingOnly) navigationHub.stateStore.publishHeadingOnlyDisplayPose(blended, nav, nowMs)
                    }
                }
            }
        }
    }

    // Process live GPS updates during active navigation AND free-drive (completely ignored while simulating)
    viewModelScope.launch {
        currentGpsFix.collect { fix ->
            if (_navigationState.value.isSimulatingDrive) return@collect
            if (fix != null) {
                compassTracker.updateLocationForDeclination(fix.lat, fix.lon)
            }
            if (fix != null && _navigationState.value.isNavigating) {
                lastGpsReceivedMs = System.currentTimeMillis()
                handleNavigationGpsFixImpl(fix)
            } else if (fix != null) {
                handleFreeDriveGpsFixImpl(fix)
            }
        }
    }
}

internal fun RahYabViewModel.refreshNearbyCamerasImpl(lat: Double, lon: Double, force: Boolean = false) {
    val last = lastCameraFetchLoc
    if (!force && last != null &&
        OfflinePlaceSearchEngine.haversineMeters(last.lat, last.lon, lat, lon) < 2_000.0
    ) {
        return
    }
    lastCameraFetchLoc = LatLon(lat, lon)
    cameraFetchJob?.cancel()
    cameraFetchJob = viewModelScope.launch {
        val nearby = offlineSearch.queryCamerasInBounds(
            minLat = lat - 0.12,
            maxLat = lat + 0.12,
            minLon = lon - 0.14,
            maxLon = lon + 0.14
        )
        val routeCams = if (_navigationState.value.isNavigating) {
            cachedDbHazards.filter {
                it.type.equals("speed_camera", ignoreCase = true) ||
                    it.type.equals("red_light_camera", ignoreCase = true)
            }
        } else {
            emptyList()
        }
        _visibleCameras.value = mergeUniqueCamerasImpl(nearby, routeCams)
    }
}

internal fun mergeUniqueCamerasImpl(
    primary: List<RoadHazardPoint>,
    secondary: List<RoadHazardPoint>
): List<RoadHazardPoint> {
    if (secondary.isEmpty()) return primary
    if (primary.isEmpty()) return secondary
    val seen = HashSet<String>(primary.size + secondary.size)
    val merged = ArrayList<RoadHazardPoint>(primary.size + secondary.size)
    for (cam in primary) {
        val key = cam.osmId?.takeIf { it.isNotBlank() } ?: "${cam.type}_${cam.lat}_${cam.lon}"
        if (seen.add(key)) merged.add(cam)
    }
    for (cam in secondary) {
        val key = cam.osmId?.takeIf { it.isNotBlank() } ?: "${cam.type}_${cam.lat}_${cam.lon}"
        if (seen.add(key)) merged.add(cam)
    }
    return merged
}

internal fun RahYabViewModel.refreshNearbyTrafficLightsImpl(lat: Double, lon: Double, force: Boolean = false) {
    val neededForTurnFocus = _navigationState.value.isNavigating && settings.value.turnFocusModeEnabled
    if (!settings.value.showTrafficLights && !settings.value.alertTrafficLightEnabled && !neededForTurnFocus) {
        if (_visibleTrafficLights.value.isNotEmpty()) _visibleTrafficLights.value = emptyList()
        _aheadTrafficLightMeters.value = null
        return
    }
    val last = lastTrafficLightFetchLoc
    if (!force && last != null &&
        OfflinePlaceSearchEngine.haversineMeters(last.lat, last.lon, lat, lon) < 1_200.0
    ) {
        return
    }
    lastTrafficLightFetchLoc = LatLon(lat, lon)
    trafficLightFetchJob?.cancel()
    trafficLightFetchJob = viewModelScope.launch {
        val lights = offlineSearch.queryTrafficSignalsInBounds(
            minLat = lat - 0.045,
            maxLat = lat + 0.045,
            minLon = lon - 0.055,
            maxLon = lon + 0.055
        )
        _visibleTrafficLights.value = lights
    }
}

internal fun RahYabViewModel.handleFreeDriveGpsFixImpl(rawFix: GpsFix) {
    if (!navigationHub.ownerTracker.isCurrentOwner(com.example.navigation.NavigationOwner.PHONE)) return
    val fix = com.example.navigation.SharedFixPreprocessor.prepareFix(rawFix)
    val s = settings.value
    refreshNearbyCamerasImpl(fix.lat, fix.lon)
    refreshNearbyTrafficLightsImpl(fix.lat, fix.lon)
    refreshNearbyStopSignsImpl(fix.lat, fix.lon)

    _aheadTrafficLightMeters.value = if (s.showTrafficLights) navController.findAheadTrafficLightMeters(fix, _visibleTrafficLights.value) else null

    val (freeDriveAlert, alertToSpeak) = navController.evaluateFreeDriveCameraAlert(fix = fix, cameras = _visibleCameras.value, settings = s)
    _freeDriveAheadAlert.value = freeDriveAlert
    if (alertToSpeak != null) {
        voiceManager.playCameraAlertSound()
        voiceManager.speakAlert(alertToSpeak, s.language, s.distanceUnit)
    }
    val heading = if (fix.speedMps > LocationTracker.MIN_BEARING_SPEED_MPS && fix.hasBearing) fix.bearing else _userHeadingDegrees.value
    evaluateSpeedBumpForFreeDriveImpl(fix); evaluateTrafficLightVoiceImpl(fix.lat, fix.lon, heading, true); checkArrivalParkingAutoHideImpl(fix.speedMps)
    val publishedPose = navigationHub.stateStore.publishDisplayPose(_navigationState.value, fix, heading)

    val isPlaceOrPreviewOpen = _selectedPlace.value != null || _candidateRoutes.value.isNotEmpty()
    val nowElapsed = SystemClock.elapsedRealtime()
    var forceImmediate = false
    if (cameraFollowController.shouldAutoRecenter(_isCameraFollowing.value, isPlaceOrPreviewOpen, fix.speedMps, nowElapsed)) {
        _isCameraFollowing.value = true
        forceImmediate = true
    }
    if (!_isCameraFollowing.value || isPlaceOrPreviewOpen) return

    val update = cameraFollowController.computeFollowCameraUpdate(
        lat = fix.lat, lon = fix.lon, speedMps = fix.speedMps, headingDegrees = heading,
        isHeadingUpMode = _isHeadingUpMode.value, is3DView = s.is3DView, isNavigating = false,
        simulationSpeedMultiplier = 1, forceImmediate = forceImmediate
    ) ?: return

    val poseElapsed = publishedPose?.poseElapsedMs ?: fix.elapsedRealtimeMs
    val animMs = navigationHub.stateStore.phonePoseIntervalTracker.nextAnimDurationMs(poseElapsed, false, 1, forceImmediate)
    _cameraCommand.value = CameraTargetCommand(
        lat = update.lat, lon = update.lon, zoom = update.zoom, tilt = update.tilt, bearing = update.bearing,
        animationDurationMs = animMs, anchorLowerThird = update.anchorLowerThird,
        vehicleLat = fix.lat, vehicleLon = fix.lon, vehicleBearing = heading.toDouble(), fixTimestampMs = poseElapsed
    )
}

internal fun resolveEffectiveNightModeImpl(s: UserSettings, fix: GpsFix?): Boolean {
    return when (s.themeMode) {
        MapThemeMode.DAY -> false
        MapThemeMode.NIGHT -> true
        MapThemeMode.AUTO -> {
            val lat = fix?.lat ?: RahYabViewModel.EUGENE_OR_LAT
            val lon = fix?.lon ?: RahYabViewModel.EUGENE_OR_LON
            SolarNightCalculator.isNightTime(lat, lon)
        }
    }
}

internal fun RahYabViewModel.getEffectiveReferenceLocationImpl(): LatLon {
    val fix = currentGpsFix.value
    if (fix != null) return LatLon(fix.lat, fix.lon)
    return LatLon(RahYabViewModel.EUGENE_OR_LAT, RahYabViewModel.EUGENE_OR_LON)
}

internal fun RahYabViewModel.pauseCameraFollowImpl() {
    _isCameraFollowing.value = false
    if (_navigationState.value.turnFocusActive) {
        turnFocusUserPannedDuringActive = true
    }
    invalidatePendingCameraCommandsImpl()
    val touchMs = SystemClock.elapsedRealtime()
    cameraFollowController.recordUserMapGesture(touchMs)
    scheduleAutoRecenterCheckImpl()
}

internal fun RahYabViewModel.scheduleAutoRecenterCheckImpl() {
    autoRecenterJob?.cancel()
    autoRecenterJob = viewModelScope.launch {
        delay(CameraFollowController.AUTO_RECENTER_DELAY_MS)
        val nav = _navigationState.value
        if (nav.turnFocusActive && turnFocusUserPannedDuringActive) return@launch
        val isPlaceOrPreviewOpen = !nav.isNavigating &&
            (_selectedPlace.value != null || _candidateRoutes.value.isNotEmpty())
        val speedMps = if (nav.isNavigating) nav.currentSpeedMps else (currentGpsFix.value?.speedMps ?: 0f)
        if (cameraFollowController.shouldAutoRecenter(
                isCameraFollowing = _isCameraFollowing.value,
                isPlaceOrPreviewOpen = isPlaceOrPreviewOpen,
                speedMps = speedMps,
                nowMs = SystemClock.elapsedRealtime()
            )
        ) {
            recenterCameraImpl()
        }
    }
}

internal fun RahYabViewModel.toggle3DViewImpl() {
    val next = !settings.value.is3DView
    viewModelScope.launch { prefs.set3DView(next) }
    emitImmediateFollowCameraImpl(is3DViewOverride = next)
}

internal fun RahYabViewModel.toggleCompassHeadingModeImpl() {
    val nextHeadingUp = !_isHeadingUpMode.value
    _isHeadingUpMode.value = nextHeadingUp
    if (nextHeadingUp) {
        autoRecenterJob?.cancel()
        _isCameraFollowing.value = true
    }
    emitImmediateFollowCameraImpl()
}

internal fun RahYabViewModel.recenterCameraImpl() {
    autoRecenterJob?.cancel()
    turnFocusUserPannedDuringActive = false
    _isCameraFollowing.value = true
    emitImmediateFollowCameraImpl()
}

internal fun RahYabViewModel.emitImmediateFollowCameraImpl(is3DViewOverride: Boolean? = null) {
    val nav = _navigationState.value
    val fix = currentGpsFix.value
    val ref = nav.snappedLocation ?: getEffectiveReferenceLocation()
    val s = settings.value
    val speedMps = if (nav.isNavigating) nav.currentSpeedMps else (fix?.speedMps ?: 0f)
    val heading = if (nav.isNavigating && (nav.isSimulatingDrive || speedMps > LocationTracker.MIN_BEARING_SPEED_MPS)) {
        nav.snappedBearing
    } else if (!nav.isNavigating && fix != null && fix.speedMps > LocationTracker.MIN_BEARING_SPEED_MPS && fix.hasBearing) {
        fix.bearing
    } else {
        _userHeadingDegrees.value
    }
    val effective3D = is3DViewOverride ?: s.is3DView
    if (nav.isNavigating && nav.turnFocusCameraActive && !turnFocusUserPannedDuringActive &&
        nav.effectiveTravelMode == com.example.navigation.TravelMode.DRIVE
    ) {
        val effectiveStage = if (nav.turnFocusStage != com.example.navigation.TurnFocusStage.NONE) nav.turnFocusStage else com.example.navigation.TurnFocusStage.LANE_LEVEL
        val focusZoom = if (nav.turnFocusTargetZoom > 0.0) {
            nav.turnFocusTargetZoom
        } else when {
            nav.turnFocusIsHighway -> com.example.navigation.TurnFocusPlanner.FOCUS_ZOOM_HIGHWAY
            nav.turnFocusClosePair -> com.example.navigation.TurnFocusPlanner.FOCUS_ZOOM_CLOSE_PAIR
            else -> com.example.navigation.TurnFocusPlanner.FOCUS_ZOOM_CITY
        }
        val framedTarget = com.example.navigation.TurnFocusStageHelper.computeApproachCameraTarget(
            route = nav.route, maneuver = nav.displayedManeuver, vehicleLoc = ref,
            remainingMeters = nav.displayedManeuverDistanceMeters, stage = effectiveStage
        )
        val pivot = nav.route?.let { r -> nav.displayedManeuver?.let { m -> r.shape.getOrNull(m.beginShapeIndex.coerceIn(0, r.shape.lastIndex.coerceAtLeast(0))) } }
        _cameraCommand.value = CameraTargetCommand(
            lat = framedTarget.lat, lon = framedTarget.lon, zoom = focusZoom,
            tilt = if (effective3D) com.example.navigation.TurnFocusPlanner.FOCUS_TILT_3D else 0.0,
            bearing = heading.toDouble(), animationDurationMs = 420, anchorLowerThird = false, anchorLowerQuarter = true,
            routeId = nav.route?.id, maneuverIndex = nav.turnFocusManeuverIndex, generation = _cameraGeneration.value,
            isFocusCommand = true, vehicleLat = ref.lat, vehicleLon = ref.lon, vehicleBearing = heading.toDouble(),
            fixTimestampMs = fix?.elapsedRealtimeMs?.takeIf { it > 0L } ?: SystemClock.elapsedRealtime(), isRecenterOrSnap = true, isTransitionAnim = true,
            junctionPivotLat = pivot?.lat, junctionPivotLon = pivot?.lon
        )
        return
    }
    val update = cameraFollowController.computeFollowCameraUpdate(
        lat = ref.lat, lon = ref.lon, speedMps = speedMps, headingDegrees = heading,
        isHeadingUpMode = _isHeadingUpMode.value, is3DView = effective3D, isNavigating = nav.isNavigating,
        simulationSpeedMultiplier = if (nav.isSimulatingDrive) _simulationSpeedMultiplier.value else 1, forceImmediate = true
    ) ?: return
    _cameraCommand.value = CameraTargetCommand(
        lat = update.lat, lon = update.lon, zoom = update.zoom, tilt = update.tilt, bearing = update.bearing,
        animationDurationMs = update.animationDurationMs, anchorLowerThird = update.anchorLowerThird,
        routeId = nav.route?.id, maneuverIndex = nav.currentManeuver?.index ?: -1, generation = _cameraGeneration.value,
        isFocusCommand = false, vehicleLat = ref.lat, vehicleLon = ref.lon, vehicleBearing = heading.toDouble(),
        fixTimestampMs = fix?.elapsedRealtimeMs?.takeIf { it > 0L } ?: SystemClock.elapsedRealtime(), isRecenterOrSnap = true, isTransitionAnim = true
    )
}

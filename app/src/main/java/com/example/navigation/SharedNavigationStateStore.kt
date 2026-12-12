package com.example.navigation

import com.example.data.model.UsStateInfo
import com.example.data.online.WeatherAlertItem
import com.example.data.search.PlaceSearchResult
import com.example.data.search.RoadHazardPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure JVM state holder for navigation state shared across Phone UI and Android Auto.
 * Kept separate from Android Context so unit tests can verify live state sync cleanly.
 */
class SharedNavigationStateStore {
    val _selectedPlace = MutableStateFlow<PlaceSearchResult?>(null); val selectedPlace: StateFlow<PlaceSearchResult?> = _selectedPlace.asStateFlow()
    val _candidateRoutes = MutableStateFlow<List<OfflineRoute>>(emptyList()); val candidateRoutes: StateFlow<List<OfflineRoute>> = _candidateRoutes.asStateFlow()
    val _selectedRouteIndex = MutableStateFlow(0); val selectedRouteIndex: StateFlow<Int> = _selectedRouteIndex.asStateFlow()
    val _isCalculatingRoute = MutableStateFlow(false); val isCalculatingRoute: StateFlow<Boolean> = _isCalculatingRoute.asStateFlow()
    val _isWaitingForGpsForRoute = MutableStateFlow(false); val isWaitingForGpsForRoute: StateFlow<Boolean> = _isWaitingForGpsForRoute.asStateFlow()
    val _routeError = MutableStateFlow<String?>(null); val routeError: StateFlow<String?> = _routeError.asStateFlow()
    val _missingStatesForRoute = MutableStateFlow<List<UsStateInfo>>(emptyList()); val missingStatesForRoute: StateFlow<List<UsStateInfo>> = _missingStatesForRoute.asStateFlow()
    val _navigationState = MutableStateFlow(ActiveNavigationState()); val navigationState: StateFlow<ActiveNavigationState> = _navigationState.asStateFlow()
    val _visibleCameras = MutableStateFlow<List<RoadHazardPoint>>(emptyList()); val visibleCameras: StateFlow<List<RoadHazardPoint>> = _visibleCameras.asStateFlow()

    val _visibleTrafficLights = MutableStateFlow<List<RoadHazardPoint>>(emptyList())
    val visibleTrafficLights: StateFlow<List<RoadHazardPoint>> = _visibleTrafficLights.asStateFlow()

    val _visibleSpeedBumps = MutableStateFlow<List<RoadHazardPoint>>(emptyList())
    val visibleSpeedBumps: StateFlow<List<RoadHazardPoint>> = _visibleSpeedBumps.asStateFlow()

    val _visibleStopSigns = MutableStateFlow<List<RoadHazardPoint>>(emptyList())
    val visibleStopSigns: StateFlow<List<RoadHazardPoint>> = _visibleStopSigns.asStateFlow()

    val _aheadTrafficLightMeters = MutableStateFlow<Double?>(null)
    val aheadTrafficLightMeters: StateFlow<Double?> = _aheadTrafficLightMeters.asStateFlow()

    val _freeDriveAheadAlert = MutableStateFlow<AheadAlert?>(null)
    val freeDriveAheadAlert: StateFlow<AheadAlert?> = _freeDriveAheadAlert.asStateFlow()

    val _userHeadingDegrees = MutableStateFlow(0f); val userHeadingDegrees: StateFlow<Float> = _userHeadingDegrees.asStateFlow()
    val _isHeadingUpMode = MutableStateFlow(true); val isHeadingUpMode: StateFlow<Boolean> = _isHeadingUpMode.asStateFlow()
    val _simulationSpeedMultiplier = MutableStateFlow(1); val simulationSpeedMultiplier: StateFlow<Int> = _simulationSpeedMultiplier.asStateFlow()
    val _cachedWeatherAlerts = MutableStateFlow<List<WeatherAlertItem>>(emptyList())
    val _dismissedWeatherAlertIds = MutableStateFlow<Set<String>>(emptySet())
    val _displayPose = MutableStateFlow<DisplayPose?>(null); val displayPose: StateFlow<DisplayPose?> = _displayPose.asStateFlow()
    val _phoneViewportSnapshot = MutableStateFlow<com.example.car.PhoneViewportSnapshot?>(null); val phoneViewportSnapshot: StateFlow<com.example.car.PhoneViewportSnapshot?> = _phoneViewportSnapshot.asStateFlow()
    val _phoneCameraPolicy = MutableStateFlow<com.example.car.PhoneCameraPolicySnapshot?>(null); val phoneCameraPolicy: StateFlow<com.example.car.PhoneCameraPolicySnapshot?> = _phoneCameraPolicy.asStateFlow()
    private val poseSeqCounter = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var lastPosePublishElapsedMs: Long = Long.MIN_VALUE
    @Volatile private var lastPublishedPoseElapsedMs: Long = 0L
    val phonePoseIntervalTracker = PoseIntervalTracker()

    fun updatePhoneViewportSnapshot(snapshot: com.example.car.PhoneViewportSnapshot?) { _phoneViewportSnapshot.value = snapshot }
    fun updatePhoneCameraPolicy(policy: com.example.car.PhoneCameraPolicySnapshot?) { _phoneCameraPolicy.value = policy }
    fun markPhoneSurfaceInactive(ownerId: Long = 0L) {
        val vp = _phoneViewportSnapshot.value
        if (vp != null && (ownerId == 0L || vp.surfaceOwnerId == 0L || vp.surfaceOwnerId == ownerId)) {
            _phoneViewportSnapshot.value = vp.copy(isLiveSurfaceActive = false, source = com.example.car.PhoneViewportSource.CACHED)
        }
        val pol = _phoneCameraPolicy.value
        if (pol != null && (ownerId == 0L || pol.surfaceOwnerId == 0L || pol.surfaceOwnerId == ownerId)) {
            _phoneCameraPolicy.value = pol.copy(isLiveSurfaceActive = false)
        }
    }
    fun markPhoneManualExploration(isManual: Boolean) {
        val pol = _phoneCameraPolicy.value ?: return
        _phoneCameraPolicy.value = pol.copy(isManualExploration = isManual, isFollowing = !isManual)
    }

    fun publishDisplayPose(
        navState: ActiveNavigationState = _navigationState.value, gpsFix: GpsFix? = null,
        userHeadingDegrees: Float = _userHeadingDegrees.value, nowElapsedMs: Long = CarSyncDiagnosticsStore.monotonicMs()
    ): DisplayPose? {
        val raw = DisplayPoseResolver.resolve(poseSeqCounter.incrementAndGet(), navState, gpsFix, userHeadingDegrees, nowElapsedMs) ?: return null
        val monoElapsed = maxOf(raw.poseElapsedMs, lastPublishedPoseElapsedMs)
        val pose = if (monoElapsed != raw.poseElapsedMs) raw.copy(poseElapsedMs = monoElapsed) else raw
        lastPublishedPoseElapsedMs = pose.poseElapsedMs; lastPosePublishElapsedMs = nowElapsedMs; _displayPose.value = pose
        CarSyncDiagnosticsStore.recordPosePublished(pose.seq, pose.source, pose.routeId, nowElapsedMs)
        return pose
    }

    fun publishHeadingOnlyDisplayPose(
        newBearingDeg: Float, navState: ActiveNavigationState = _navigationState.value, nowElapsedMs: Long = CarSyncDiagnosticsStore.monotonicMs()
    ): DisplayPose? {
        val last = _displayPose.value
        if (!FreeDriveHeadingPosePolicy.shouldPublishHeadingOnlyPose(last, lastPosePublishElapsedMs, navState.isNavigating, navState.isSimulatingDrive, newBearingDeg, nowElapsedMs)) return null
        val pose = FreeDriveHeadingPosePolicy.buildHeadingOnlyPose(poseSeqCounter.incrementAndGet(), last!!, newBearingDeg)
        _displayPose.value = pose; lastPosePublishElapsedMs = nowElapsedMs
        CarSyncDiagnosticsStore.recordHeadingOnlyPose(pose.seq, nowElapsedMs)
        return pose
    }

    fun startSessionSnapshot(
        route: OfflineRoute, destinationName: String, destinationAddress: String = "", isSimulating: Boolean = false
    ) {
        val first = route.maneuvers.firstOrNull()
        _navigationState.value = ActiveNavigationState(
            isNavigating = true, route = route, destinationName = destinationName, destinationAddress = destinationAddress,
            currentManeuverIndex = 0, distanceToNextManeuverMeters = first?.lengthMeters ?: route.distanceMeters,
            timeToNextManeuverSeconds = first?.timeSeconds ?: route.durationSeconds,
            remainingDistanceMeters = route.distanceMeters, remainingTimeSeconds = route.durationSeconds,
            snappedLocation = route.shape.firstOrNull(), isSimulatingDrive = isSimulating
        )
    }

    fun updateNavigationState(state: ActiveNavigationState) {
        val prevRouteId = _navigationState.value.route?.id
        val nextRouteId = state.route?.id
        _navigationState.value = state
        if (prevRouteId != nextRouteId || !state.isNavigating) {
            val pol = _phoneCameraPolicy.value
            if (pol != null && (pol.routeId != nextRouteId || !state.isNavigating)) {
                _phoneCameraPolicy.value = null
            }
        }
    }

    fun clearSession() {
        _navigationState.value = ActiveNavigationState()
        _phoneCameraPolicy.value = null
        _freeDriveAheadAlert.value = null
        _aheadTrafficLightMeters.value = null
        _isWaitingForGpsForRoute.value = false
    }
}

/**
 * Optional delegate implemented by the active Phone ViewModel so actions triggered from Android Auto
 * seamlessly run through the full phone pipeline whenever MainActivity is alive.
 */
interface PhoneNavigationDelegate {
    fun onCalculateRoutesForPlace(place: PlaceSearchResult, explicitOrigin: LatLon? = null)
    fun onSelectCandidateRoute(index: Int)
    fun onStartNavigation(forceSimulate: Boolean?)
    fun onStopNavigation()
    fun onToggleSimulationForAutoDrive()
    fun onReportRoadClosure(); fun onCancelPendingRouteCalculation() {}
}

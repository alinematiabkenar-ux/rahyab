package com.example.navigation

import com.example.RahYabApplication
import com.example.data.local.ReportType
import com.example.data.local.UserReportEntity
import com.example.data.model.UsStateInfo
import com.example.data.preferences.UserSettings
import com.example.data.search.PlaceSearchResult
import com.example.data.search.RoadHazardPoint
import com.example.i18n.BilingualFormatter
import com.example.service.NavigationForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Application-scoped navigation hub shared between [com.example.ui.RahYabViewModel] (phone UI)
 * and `com.example.car.*` (Android Auto session).
 *
 * Guarantees single-source-of-truth StateFlows so starting, updating, rerouting, or stopping
 * navigation on either screen immediately reflects on the other — and supports fully offline
 * cold-start operation on Android Auto even when MainActivity is not open and the phone is locked.
 */
class RahYabNavigationHub(private val app: RahYabApplication) {

    val stateStore = SharedNavigationStateStore()
    val hubScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val selectedPlace: StateFlow<PlaceSearchResult?> get() = stateStore.selectedPlace
    val candidateRoutes: StateFlow<List<OfflineRoute>> get() = stateStore.candidateRoutes
    val selectedRouteIndex: StateFlow<Int> get() = stateStore.selectedRouteIndex
    val isCalculatingRoute: StateFlow<Boolean> get() = stateStore.isCalculatingRoute
    val isWaitingForGpsForRoute: StateFlow<Boolean> get() = stateStore.isWaitingForGpsForRoute
    val routeError: StateFlow<String?> get() = stateStore.routeError
    val missingStatesForRoute: StateFlow<List<UsStateInfo>> get() = stateStore.missingStatesForRoute
    val navigationState: StateFlow<ActiveNavigationState> get() = stateStore.navigationState
    val visibleCameras: StateFlow<List<RoadHazardPoint>> get() = stateStore.visibleCameras
    val visibleTrafficLights: StateFlow<List<RoadHazardPoint>> get() = stateStore.visibleTrafficLights
    val visibleSpeedBumps: StateFlow<List<RoadHazardPoint>> get() = stateStore.visibleSpeedBumps
    val visibleStopSigns: StateFlow<List<RoadHazardPoint>> get() = stateStore.visibleStopSigns
    val freeDriveAheadAlert: StateFlow<AheadAlert?> get() = stateStore.freeDriveAheadAlert
    val userHeadingDegrees: StateFlow<Float> get() = stateStore.userHeadingDegrees
    val isHeadingUpMode: StateFlow<Boolean> get() = stateStore.isHeadingUpMode
    val displayPose: StateFlow<DisplayPose?> get() = stateStore.displayPose

    val sessionController = NavigationSessionController()
    val ownerTracker = NavigationOwnerTracker()
    val rerouteCoordinator = RerouteCoordinator(hubScope, ownerTracker)

    @Volatile private var phoneDelegate: PhoneNavigationDelegate? = null
    private val headlessLaneVoice = HeadlessLaneVoiceCoordinator()
    private val headlessAutoNavigator = HeadlessAutoNavigator(app, stateStore, hubScope)
    private var headlessGpsJob: Job? = null; private var headlessSimJob: Job? = null; private var headlessArrivalJob: Job? = null
    private var headlessCachedHazards: List<RoadHazardPoint> = emptyList()
    private var headlessCachedFraCrossings: List<com.example.data.packs.FraCrossingRecord> = emptyList()
    private val headlessHpmsFallbackCache = HpmsSpeedFallbackCache()
    val tripRecoveryStore = ActiveSessionRecoveryStore(app)
    val tripRecoveryCoordinator = ActiveTripRecoveryCoordinator(tripRecoveryStore)
    val pendingRecoverableTrip: StateFlow<RecoverableTripSnapshot?> get() = tripRecoveryCoordinator.pendingRecoverableTrip
    val latestSettings: StateFlow<UserSettings> = app.preferencesRepository.settingsFlow
        .stateIn(hubScope, SharingStarted.Eagerly, UserSettings())
    val voiceSettingsBinder: com.example.voice.AppVoiceSettingsBinder by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        com.example.voice.AppVoiceSettingsBinder(
            app.preferencesRepository.settingsFlow, com.example.voice.AppVoiceSettingsBinder.forVoiceManager(app.voiceGuidanceManager), hubScope
        ).also { it.start() }
    }
    @Volatile private var isCarSessionConnected: Boolean = false; @Volatile private var phoneUiInForeground: Boolean = false
    val isCarSessionActive: Boolean get() = isCarSessionConnected; val isPhoneUiInForeground: Boolean get() = phoneUiInForeground
    fun setPhoneUiInForeground(inForeground: Boolean) { phoneUiInForeground = inForeground }

    fun resolveActiveLaneDisplaySurface(isScreenInteractiveOverride: Boolean? = null): LaneDisplaySurface {
        if (isCarSessionConnected) return LaneDisplaySurface.ANDROID_AUTO
        val interactive = isScreenInteractiveOverride ?: runCatching {
            (app.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager)?.isInteractive ?: true
        }.getOrDefault(true)
        return if (phoneUiInForeground && interactive) LaneDisplaySurface.PHONE_SCREEN else LaneDisplaySurface.SCREEN_OFF
    }

    fun attachPhoneDelegate(delegate: PhoneNavigationDelegate) {
        val prevOwner = ownerTracker.currentOwner
        phoneDelegate = delegate
        headlessAutoNavigator.cancelPendingRoute()
        stopHeadlessLoops()
        val isHandoff = prevOwner == NavigationOwner.HEADLESS && navigationState.value.isNavigating
        ownerTracker.transitionTo(NavigationOwner.PHONE, "phone_attached", activateGrace = isHandoff)
        rerouteCoordinator.cancelActive("handoff_to_phone")
    }

    fun detachPhoneDelegate(delegate: PhoneNavigationDelegate) {
        if (phoneDelegate !== delegate) return
        phoneDelegate = null
        if (isCarSessionConnected) {
            val isHandoff = navigationState.value.isNavigating
            ownerTracker.transitionTo(NavigationOwner.HEADLESS, "phone_detached_car_active", activateGrace = isHandoff)
            rerouteCoordinator.cancelActive("handoff_to_headless")
            startHeadlessDriverIfNeeded()
        } else {
            ownerTracker.transitionTo(NavigationOwner.NONE, "phone_detached")
            rerouteCoordinator.cancelActive("phone_detached")
        }
    }

    fun setCarSessionConnected(connected: Boolean) {
        isCarSessionConnected = connected
        CarSyncDiagnosticsStore.setCarSessionConnected(connected)
        app.locationTracker.setForegroundHold(GpsForegroundHold.CAR_SESSION, connected)
        app.compassTracker.setCarSessionActive(connected)
        if (connected) {
            headlessAutoNavigator.triggerLocalPackBootstrapAsync()
            hubScope.launch(Dispatchers.IO) { voiceSettingsBinder.preloadForCarSession(); evaluateStartupRecovery() }
            app.locationTracker.startTracking()
            if (phoneDelegate == null) {
                ownerTracker.transitionTo(NavigationOwner.HEADLESS, "car_connected_headless", activateGrace = navigationState.value.isNavigating)
                startHeadlessDriverIfNeeded()
            }
        } else if (phoneDelegate == null && !navigationState.value.isNavigating) {
            headlessAutoNavigator.cancelPendingRoute(); rerouteCoordinator.cancelActive("car_disconnected")
            stopHeadlessLoops(); ownerTracker.transitionTo(NavigationOwner.NONE, "car_disconnected")
        }
    }

    fun evaluateStartupRecovery(nowMs: Long = System.currentTimeMillis()): RecoverableTripSnapshot? =
        tripRecoveryCoordinator.evaluatePendingRecoveryOnStartup(
            currentLoc = app.locationTracker.currentFix.value?.let { LatLon(it.lat, it.lon) },
            installedRoutingPackCodes = runCatching { app.packManager.getInstalledRoutingPackCodes() }.getOrDefault(emptySet()),
            isCurrentlyNavigating = navigationState.value.isNavigating,
            nowMs = nowMs
        )

    fun resumePendingRecoveredTrip(): Boolean {
        val snap = tripRecoveryCoordinator.consumeForResume() ?: return false
        calculateRoutesForPlace(snap.toPlaceSearchResult(getValidRouteOrigin()))
        return true
    }

    fun dismissPendingRecoveredTrip() = tripRecoveryCoordinator.dismissRecovery()

    suspend fun ensureLocalPacksReadyOffline() {
        headlessAutoNavigator.ensureLocalPacksReadyOffline()
    }

    /**
     * Visual map center & search proximity bias ONLY.
     * NEVER use this as a vehicle route origin — use [getValidRouteOrigin] instead.
     */
    fun getCurrentReferenceLocation(): LatLon {
        val nav = navigationState.value
        val installed = runCatching { app.packManager.getInstalledRoutingPackCodes() }.getOrDefault(emptySet())
        return NavigationOriginResolver.resolveVisualMapCenter(
            currentFix = app.locationTracker.currentFix.value,
            activeNavSnapped = if (nav.isNavigating) nav.snappedLocation else null,
            installedPackCodes = installed
        )
    }

    /**
     * Resolves a real route origin from [explicitOrigin], active navigation snapped position,
     * or a valid recent GPS fix. Returns `null` when GPS is not yet ready (never falls back to
     * hardcoded Eugene or visual map center).
     */
    fun getValidRouteOrigin(
        explicitOrigin: LatLon? = null,
        nowMs: Long = System.currentTimeMillis()
    ): LatLon? {
        val nav = navigationState.value
        return NavigationOriginResolver.resolveVehicleRouteOrigin(
            currentFix = app.locationTracker.currentFix.value,
            activeNavSnapped = nav.snappedLocation,
            isActivelyNavigating = nav.isNavigating,
            explicitOrigin = explicitOrigin,
            nowMs = nowMs
        )
    }

    fun cancelPendingRouteCalculation() {
        headlessAutoNavigator.cancelPendingRoute(); phoneDelegate?.onCancelPendingRouteCalculation()
    }

    fun calculateRoutesForPlace(place: PlaceSearchResult, explicitOrigin: LatLon? = null) {
        val delegate = phoneDelegate
        if (delegate != null) {
            delegate.onCalculateRoutesForPlace(place, explicitOrigin)
            return
        }
        headlessAutoNavigator.calculateRoutesOrWaitForGps(
            place = place,
            explicitOrigin = explicitOrigin,
            isDelegatedToPhone = { phoneDelegate != null }
        )
    }

    fun selectCandidateRoute(index: Int) {
        val delegate = phoneDelegate
        if (delegate != null) {
            delegate.onSelectCandidateRoute(index)
            return
        }
        val routes = stateStore._candidateRoutes.value
        if (routes.isEmpty()) return
        stateStore._selectedRouteIndex.value = index.coerceIn(0, routes.lastIndex)
    }

    fun startNavigation(forceSimulate: Boolean? = null) {
        val delegate = phoneDelegate
        if (delegate != null) {
            delegate.onStartNavigation(forceSimulate)
            return
        }
        val routes = stateStore._candidateRoutes.value
        val dest = stateStore._selectedPlace.value ?: return
        val route = routes.getOrNull(stateStore._selectedRouteIndex.value.coerceIn(0, routes.lastIndex.coerceAtLeast(0)))
            ?: return

        hubScope.launch {
            val s = voiceSettingsBinder.ensureAppliedNow()
            val shouldSim = forceSimulate ?: s.simulateDriveEnabled
            headlessAutoNavigator.cancelPendingRoute(); rerouteCoordinator.reset(); stopHeadlessLoops()
            ownerTracker.transitionTo(NavigationOwner.HEADLESS, "headless_start_nav", activateGrace = false)
            sessionController.reset(); headlessLaneVoice.reset(); headlessHpmsFallbackCache.reset()
            app.voiceGuidanceManager.resetDeduplication(); app.voiceGuidanceManager.setNavigating(true)
            app.locationTracker.setNavigationMode(true); app.locationTracker.startTracking()

            val firstManeuver = route.maneuvers.firstOrNull()
            val startLoc = route.shape.firstOrNull() ?: getValidRouteOrigin() ?: getCurrentReferenceLocation()
            val bearing = if (route.shape.size >= 2) ValhallaResponseParser.bearingDegrees(route.shape[0], route.shape[1]).toFloat() else 0f

            val initialState = ActiveNavigationState(
                isNavigating = true, route = route, destinationName = dest.name, destinationAddress = dest.formattedAddress,
                currentManeuverIndex = 0, distanceToNextManeuverMeters = firstManeuver?.lengthMeters ?: route.distanceMeters,
                timeToNextManeuverSeconds = firstManeuver?.timeSeconds ?: route.durationSeconds,
                remainingDistanceMeters = route.distanceMeters, remainingTimeSeconds = route.durationSeconds,
                snappedLocation = startLoc, snappedBearing = bearing,
                currentSpeedLimitMph = route.speedLimitsByShapeIndex[0] ?: firstManeuver?.speedLimitMph,
                isSimulatingDrive = shouldSim,
                showLaneStrip = firstManeuver?.lanes?.isNotEmpty() == true &&
                    (firstManeuver.lengthMeters <= NavigationSessionController.laneStripWindowMeters(s.distanceUnit))
            )
            stateStore._navigationState.value = initialState
            stateStore.publishDisplayPose(initialState, app.locationTracker.currentFix.value, bearing)

            headlessAutoNavigator.refreshRouteHazardsOffline(route) { hazards, fra ->
                headlessCachedHazards = hazards; headlessCachedFraCrossings = fra
            }
            tripRecoveryCoordinator.onNavigationStarted(dest, route)
            val etaText = BilingualFormatter.formatDuration(route.durationSeconds, s.language)
            NavigationForegroundService.startOrUpdate(
                context = app, title = "${dest.name} • $etaText", body = firstManeuver?.instructionEn ?: dest.name
            )
            val spoken = app.voiceGuidanceManager.speakStartInstruction(route, s.language)
            if (spoken.isNotBlank()) {
                sessionController.markExternalPromptSpoken()
                stateStore._navigationState.value = stateStore._navigationState.value.copy(lastSpokenInstruction = spoken)
            }
            startHeadlessDriverIfNeeded()
        }
    }

    fun stopNavigation() {
        headlessAutoNavigator.cancelPendingRoute()
        rerouteCoordinator.reset()
        stopHeadlessLoops()
        val delegate = phoneDelegate
        if (delegate != null) {
            delegate.onStopNavigation()
            return
        }
        app.locationTracker.setNavigationMode(false); app.voiceGuidanceManager.setNavigating(false)
        sessionController.reset(); headlessLaneVoice.reset(); tripRecoveryCoordinator.onNavigationStoppedIntentionally()
        stateStore.clearSession()
        NavigationForegroundService.stop(app)
        hubScope.launch { app.packManager.applyPendingSwapsIfIdle() }
        if (isCarSessionConnected) startHeadlessDriverIfNeeded()
    }

    fun triggerAutoDriveSimulation() {
        val delegate = phoneDelegate
        if (delegate != null) {
            delegate.onToggleSimulationForAutoDrive()
            return
        }
        if (navigationState.value.isNavigating) {
            stateStore._navigationState.value = navigationState.value.copy(isSimulatingDrive = true)
            startHeadlessDriverIfNeeded()
        } else if (candidateRoutes.value.isNotEmpty() && selectedPlace.value != null) {
            startNavigation(forceSimulate = true)
        }
    }

    fun toggleVoiceMuted() {
        hubScope.launch {
            val s = currentSettings()
            val next = !s.voiceGuidanceEnabled
            app.preferencesRepository.setVoiceGuidanceEnabled(next)
            app.voiceGuidanceManager.setVoiceEnabled(next)
        }
    }

    fun reportRoadClosureAtCurrentLocation() {
        val delegate = phoneDelegate
        if (delegate != null) {
            delegate.onReportRoadClosure()
            return
        }
        val loc = getValidRouteOrigin() ?: return
        hubScope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            app.database.userReportDao().insert(
                UserReportEntity(
                    type = ReportType.ROAD_CLOSURE.name,
                    lat = loc.lat,
                    lon = loc.lon,
                    bearing = navigationState.value.snappedBearing,
                    createdAt = now,
                    expiresAt = now + 24 * 60 * 60_000L,
                    note = ""
                )
            )
        }
    }

    private fun startHeadlessDriverIfNeeded() {
        if (!ownerTracker.isCurrentOwner(NavigationOwner.HEADLESS)) return
        stopHeadlessLoops()
        app.voiceGuidanceManager.onStageNotConsumed = { rId, mIdx, st -> sessionController.releaseUnspokenStage(rId, mIdx, st) }
        if (navigationState.value.isNavigating && navigationState.value.isSimulatingDrive) {
            headlessSimJob = hubScope.launch {
                var simClockMs = System.currentTimeMillis()
                while (ownerTracker.isCurrentOwner(NavigationOwner.HEADLESS) && navigationState.value.isNavigating &&
                    navigationState.value.isSimulatingDrive && !navigationState.value.hasArrived
                ) {
                    kotlinx.coroutines.delay(300L)
                    val s = latestSettings.value
                    val cur = navigationState.value
                    val batch = withContext(Dispatchers.Default) {
                        sessionController.advanceSimulationStep(
                            currentState = cur, totalSimulatedSeconds = 0.6, startingSimClockMs = simClockMs,
                            wrongTurnOffsetMeters = 0.0, dbHazards = headlessCachedHazards, userReports = emptyList(),
                            unit = s.distanceUnit, language = s.language, speedAudioEnabled = s.speedWarningAudioEnabled,
                            settings = s, fraCrossings = headlessCachedFraCrossings, hpmsFallbackSpeedMph = headlessHpmsFallbackCache.cachedSpeedMph
                        )
                    }
                    simClockMs = batch.finalSimClockMs
                    applyHeadlessStep(batch.state, batch.shouldReroute, null, batch.latestManeuverToSpeak, batch.latestAlertToSpeak, batch.triggerOverspeedChime, s)
                }
            }
        } else {
            app.compassTracker.startIfActive()
            headlessGpsJob = hubScope.launch {
                launch {
                    app.compassTracker.headingDegrees.collect { hdg ->
                        if (hdg == null || !ownerTracker.isCurrentOwner(NavigationOwner.HEADLESS)) return@collect
                        val cur = navigationState.value
                        if (cur.isNavigating || cur.isSimulatingDrive) return@collect
                        val fix = app.locationTracker.currentFix.value
                        if (fix != null && fix.speedMps > LocationTracker.MIN_BEARING_SPEED_MPS && fix.hasBearing) return@collect
                        val norm = CompassTracker.normalizeAngle(hdg)
                        stateStore._userHeadingDegrees.value = norm
                        stateStore.publishHeadingOnlyDisplayPose(norm, cur)
                    }
                }
                app.locationTracker.currentFix.collect { rawFix ->
                    if (rawFix == null || !ownerTracker.isCurrentOwner(NavigationOwner.HEADLESS)) return@collect
                    val fix = SharedFixPreprocessor.prepareFix(rawFix)
                    val cur = navigationState.value
                    if (!cur.isNavigating) {
                        val hdg = if (fix.hasBearing && fix.speedMps > LocationTracker.MIN_BEARING_SPEED_MPS) fix.bearing else userHeadingDegrees.value
                        stateStore._userHeadingDegrees.value = hdg
                        stateStore.publishDisplayPose(cur, fix, hdg)
                        return@collect
                    }
                    val s = latestSettings.value
                    val res = sessionController.processGpsFix(
                        currentState = cur, fix = fix, dbHazards = headlessCachedHazards, userReports = emptyList(),
                        unit = s.distanceUnit, language = s.language, speedAudioEnabled = s.speedWarningAudioEnabled,
                        settings = s, fraCrossings = headlessCachedFraCrossings, hpmsFallbackSpeedMph = headlessHpmsFallbackCache.cachedSpeedMph
                    )
                    val offMeters = SharedFixPreprocessor.computeOffRouteMeters(res.state, fix)
                    ownerTracker.handoffGrace.onFixProcessed(fix, offMeters, fix.elapsedRealtimeMs)
                    applyHeadlessStep(res.state, res.shouldReroute, fix, res.maneuverToSpeak, res.alertToSpeak, res.triggerOverspeedChime, s, offMeters)
                }
            }
        }
    }

    private fun applyHeadlessStep(
        state: ActiveNavigationState, shouldReroute: Boolean, sourceFix: GpsFix?,
        maneuverToSpeak: Pair<RouteManeuver, String>?, alertToSpeak: AheadAlert?, chime: Boolean, s: UserSettings, offRouteMeters: Double = 0.0
    ) {
        if (!ownerTracker.isCurrentOwner(NavigationOwner.HEADLESS)) return
        val prev = navigationState.value
        val wasArrived = prev.hasArrived
        val focusRes = headlessLaneVoice.evaluateFocusAndLanes(state, s, headlessCachedHazards)
        val enriched = focusRes.enrichedState
        if (prev.route?.id != enriched.route?.id || prev.currentManeuverIndex != enriched.currentManeuverIndex ||
            (enriched.isOffRoute && !prev.isOffRoute)
        ) {
            app.voiceGuidanceManager.cancelStaleForManeuverOrReroute(enriched.route?.id, enriched.currentManeuver?.index ?: enriched.currentManeuverIndex)
        }
        stateStore._navigationState.value = enriched
        stateStore.publishDisplayPose(enriched, sourceFix, userHeadingDegrees.value)
        val loc = enriched.snappedLocation
        if (loc != null && enriched.isNavigating && !enriched.hasArrived && enriched.speedLimitSource != HpmsSpeedFallbackCache.SOURCE_OSM) {
            headlessHpmsFallbackCache.maybeRefreshAsync(hubScope, System.currentTimeMillis(), loc.lat, loc.lon) {
                app.extrasDbReader.lookupHpmsSpeedLimitMph(loc.lat, loc.lon, enriched.snappedBearing)
            }
        }
        if (chime) app.voiceGuidanceManager.playOverspeedChime()
        if (enriched.hasArrived && !wasArrived) {
            tripRecoveryCoordinator.onNavigationArrived()
            val arrivalType = enriched.route?.maneuvers?.lastOrNull()?.type ?: ManeuverType.ARRIVE
            app.voiceGuidanceManager.speakArrival(arrivalType, enriched.destinationName, s.language)
            headlessArrivalJob?.cancel()
            headlessArrivalJob = hubScope.launch { kotlinx.coroutines.delay(6000L); if (navigationState.value.hasArrived) stopNavigation() }
        } else {
            tripRecoveryCoordinator.onNavigationProgress()
            val etaStr = BilingualFormatter.formatDuration(enriched.remainingTimeSeconds, s.language)
            val stepBody = enriched.displayedManeuver?.let { m -> m.streetNames.firstOrNull()?.takeIf { it.isNotBlank() } ?: m.instructionEn } ?: enriched.destinationName
            NavigationForegroundService.updateNotification(app, "${enriched.destinationName} • $etaStr", stepBody)
            headlessLaneVoice.dispatchVoiceForStep(
                enriched = enriched, tfDecision = focusRes.turnFocusDecision, maneuverToSpeak = maneuverToSpeak,
                settings = s, voiceManager = app.voiceGuidanceManager, currentStateProvider = { navigationState.value }
            )
            alertToSpeak?.let { alert ->
                if (alert.kind == RoadAlertKind.SPEED_CAMERA || alert.kind == RoadAlertKind.RED_LIGHT_CAMERA) app.voiceGuidanceManager.playCameraAlertSound()
                app.voiceGuidanceManager.speakAlert(alert, s.language, s.distanceUnit)
            }
            if (shouldReroute && sourceFix != null) {
                headlessAutoNavigator.requestHeadlessOfflineReroute(
                    coordinator = rerouteCoordinator, fix = sourceFix, offRouteMeters = offRouteMeters,
                    sessionController = sessionController, headlessLaneVoice = headlessLaneVoice,
                    headlessHpmsFallbackCache = headlessHpmsFallbackCache,
                    onHazardsLoaded = { hazards, fra -> headlessCachedHazards = hazards; headlessCachedFraCrossings = fra }
                )
            }
        }
    }

    private fun stopHeadlessLoops() {
        headlessGpsJob?.cancel(); headlessGpsJob = null
        headlessSimJob?.cancel(); headlessSimJob = null
        headlessArrivalJob?.cancel(); headlessArrivalJob = null
    }

    private fun currentSettings(): UserSettings = latestSettings.value
}

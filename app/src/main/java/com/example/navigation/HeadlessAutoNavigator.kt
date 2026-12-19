package com.example.navigation

import com.example.RahYabApplication
import com.example.data.local.ReportType
import com.example.data.packs.LocalPackHealthHelper
import com.example.data.preferences.UserSettings
import com.example.data.search.PlaceSearchResult
import com.example.data.search.RoadHazardPoint
import com.example.i18n.BilingualFormatter
import com.example.i18n.stringsFor
import com.example.service.NavigationForegroundService
import com.example.util.CrashLogManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Application-scoped headless coordinator supporting cold-start Android Auto offline startup,
 * pending GPS route waiting, and headless offline rerouting without depending on `RahYabViewModel`.
 */
internal class HeadlessAutoNavigator(
    private val app: RahYabApplication,
    private val stateStore: SharedNavigationStateStore,
    private val hubScope: CoroutineScope
) {
    private var localPackBootstrapJob: Job? = null
    private var pendingRouteJob: Job? = null

    @Volatile
    private var hasCompletedInitialLocalAudit: Boolean = false

    /**
     * Runs local-only pack discovery and pending local swap application on Dispatchers.IO so
     * Android Auto cold start has installed PMTiles, Places DB, and Valhalla packs ready without
     * opening MainActivity or touching any network/manifest/Firebase service.
     */
    fun triggerLocalPackBootstrapAsync() {
        if (localPackBootstrapJob?.isActive == true) return
        localPackBootstrapJob = hubScope.launch(Dispatchers.IO) {
            runLocalPackBootstrapNow()
        }
    }

    suspend fun ensureLocalPacksReadyOffline() {
        val active = localPackBootstrapJob
        if (active != null && active.isActive) {
            active.join()
            return
        }
        if (!hasCompletedInitialLocalAudit) {
            withContext(Dispatchers.IO) { runLocalPackBootstrapNow() }
        }
    }

    private suspend fun runLocalPackBootstrapNow() {
        runCatching {
            app.packManager.isNavigationActiveProvider = { stateStore.navigationState.value.isNavigating }
            app.packManager.applyPendingSwapsIfIdle()
            app.packManager.auditInstalledPacks()
            hasCompletedInitialLocalAudit = true
        }.onFailure { err ->
            CrashLogManager.logError(app, "OfflineBootstrap", "Local pack bootstrap failed", err)
        }
    }

    fun cancelPendingRoute() {
        pendingRouteJob?.cancel()
        pendingRouteJob = null
        stateStore._isWaitingForGpsForRoute.value = false
        stateStore._isCalculatingRoute.value = false
    }

    fun calculateRoutesOrWaitForGps(
        place: PlaceSearchResult,
        explicitOrigin: LatLon?,
        isDelegatedToPhone: () -> Boolean
    ) {
        cancelPendingRoute()
        stateStore._selectedPlace.value = place
        stateStore._candidateRoutes.value = emptyList()
        stateStore._selectedRouteIndex.value = 0
        stateStore._routeError.value = null
        stateStore._missingStatesForRoute.value = emptyList()

        pendingRouteJob = hubScope.launch {
            ensureLocalPacksReadyOffline()
            if (isDelegatedToPhone() || stateStore._selectedPlace.value?.id != place.id) return@launch
            val resolvedOrigin = RouteCalculationLifecycleHelper.awaitOriginOrNull(
                initialOrigin = resolveOrigin(explicitOrigin),
                gpsFixFlow = app.locationTracker.currentFix,
                onStartTracking = { app.locationTracker.startTracking() },
                setWaitingForGps = { stateStore._isWaitingForGpsForRoute.value = it },
                setCalculating = { stateStore._isCalculatingRoute.value = it }
            ) ?: return@launch
            if (isDelegatedToPhone() || stateStore._selectedPlace.value?.id != place.id) return@launch
            executeHeadlessRouteCalculation(place, resolvedOrigin, isDelegatedToPhone)
        }
    }

    private suspend fun executeHeadlessRouteCalculation(
        place: PlaceSearchResult,
        origin: LatLon,
        isDelegatedToPhone: () -> Boolean
    ) {
        val s = currentSettings()
        val heading = LocationTracker.resolveRoutingHeadingDegrees(app.locationTracker.currentFix.value)
        val result = RouteCalculationLifecycleHelper.runWithBusyAndTimeout(
            timeoutErrorMessage = stringsFor(s.language).carRouteTimeoutError,
            setCalculating = { stateStore._isCalculatingRoute.value = it }
        ) {
            app.routingEngine.calculateRoutes(
                origin = origin, destination = LatLon(place.lat, place.lon),
                options = buildHeadlessRouteOptions(s), headingDegrees = heading,
                allowDevOnlineFallback = s.devOnlineOregonMode, language = s.language
            )
        }
        if (isDelegatedToPhone() || stateStore._selectedPlace.value?.id != place.id) return

        result.onSuccess { routes ->
            stateStore._routeError.value = null
            stateStore._missingStatesForRoute.value = emptyList()
            stateStore._candidateRoutes.value = routes
            stateStore._selectedRouteIndex.value = 0
        }.onFailure { err ->
            if (err is MissingStatesException) stateStore._missingStatesForRoute.value = err.missingStates
            val specificMissing = LocalPackHealthHelper.describeMissingRoutingMessage(app.packManager, s.language)
            stateStore._routeError.value = err.message ?: specificMissing ?: stringsFor(s.language).missingRoutingTiles
        }
    }

    /** S4: Routes headless off-route reroutes through the single [RerouteCoordinator]. */
    fun requestHeadlessOfflineReroute(
        coordinator: RerouteCoordinator,
        fix: GpsFix,
        offRouteMeters: Double,
        sessionController: NavigationSessionController,
        headlessLaneVoice: HeadlessLaneVoiceCoordinator,
        headlessHpmsFallbackCache: HpmsSpeedFallbackCache,
        onHazardsLoaded: (List<RoadHazardPoint>, List<com.example.data.packs.FraCrossingRecord>) -> Unit
    ) {
        val activeNav = stateStore._navigationState.value
        val dest = stateStore._selectedPlace.value ?: run {
            val routeEnd = activeNav.route?.shape?.lastOrNull() ?: return
            PlaceSearchResult(
                id = "active_dest", name = activeNav.destinationName,
                brand = "", category = "", address = activeNav.destinationAddress,
                city = "", stateCode = "", postcode = "", lat = routeEnd.lat, lon = routeEnd.lon,
                distanceMeters = 0.0, relevanceScore = 0.0, source = "active_nav"
            )
        }
        val activePackCode = activeNav.route?.routingPackCode
        val heading = LocationTracker.resolveRoutingHeadingDegrees(fix)
        val destKey = "${dest.id}:${dest.lat}:${dest.lon}"

        coordinator.request(
            origin = NavigationOwner.HEADLESS,
            fix = fix,
            reason = "off_route",
            offRouteMeters = offRouteMeters,
            destinationKey = destKey,
            isStillNavigating = { stateStore._navigationState.value.isNavigating },
            currentDestinationKey = {
                val cur = stateStore._selectedPlace.value
                if (cur != null) "${cur.id}:${cur.lat}:${cur.lon}" else destKey
            },
            onAcceptedMarkAndSpeak = {
                val cur = stateStore._navigationState.value
                stateStore._navigationState.value = cur.copy(
                    isRerouting = true, showLaneStrip = false, showJunctionPreview = false,
                    laneDecision = null, laneSideHint = null
                )
                hubScope.launch {
                    app.voiceGuidanceManager.speakRerouting(currentSettings().language)
                }
            },
            executeRouting = {
                val s = currentSettings()
                app.routingEngine.calculateRoutes(
                    origin = LatLon(fix.lat, fix.lon), destination = LatLon(dest.lat, dest.lon),
                    options = buildHeadlessRouteOptions(s), headingDegrees = heading,
                    allowDevOnlineFallback = s.devOnlineOregonMode, preferredPackCode = activePackCode, language = s.language
                ).map { it.firstOrNull() }.onFailure { err ->
                    CrashLogManager.logError(app, "HeadlessReroute", "Offline AA reroute failed", err)
                }
            },
            onApplyRoute = { newRoute ->
                val s = currentSettings()
                sessionController.reset()
                headlessLaneVoice.reset()
                headlessHpmsFallbackCache.reset()
                app.voiceGuidanceManager.resetDeduplication()
                val spoken = app.voiceGuidanceManager.speakStartInstruction(newRoute, s.language)
                if (spoken.isNotBlank()) sessionController.markExternalPromptSpoken()
                val firstManeuver = newRoute.maneuvers.firstOrNull()
                val bearing = if (newRoute.shape.size >= 2) {
                    ValhallaResponseParser.bearingDegrees(newRoute.shape[0], newRoute.shape[1]).toFloat()
                } else fix.bearing
                val updated = stateStore._navigationState.value.copy(
                    route = newRoute, currentManeuverIndex = 0, snappedShapeIndex = 0,
                    snappedLocation = newRoute.shape.firstOrNull() ?: LatLon(fix.lat, fix.lon),
                    snappedBearing = bearing, isOffRoute = false, isRerouting = false,
                    distanceToNextManeuverMeters = firstManeuver?.lengthMeters ?: newRoute.distanceMeters,
                    timeToNextManeuverSeconds = firstManeuver?.timeSeconds ?: newRoute.durationSeconds,
                    remainingDistanceMeters = newRoute.distanceMeters, remainingTimeSeconds = newRoute.durationSeconds,
                    dismissedJunctionManeuverIndex = -1,
                    lastSpokenInstruction = spoken.ifBlank { stateStore._navigationState.value.lastSpokenInstruction }
                )
                stateStore._navigationState.value = updated
                stateStore.publishDisplayPose(updated, fix, bearing)
                val etaStr = BilingualFormatter.formatDuration(newRoute.durationSeconds, s.language)
                NavigationForegroundService.updateNotification(
                    context = app, title = "${dest.name} • $etaStr",
                    body = firstManeuver?.streetNames?.firstOrNull()?.ifBlank {
                        ExitSignpostSafety.safeFallbackInstructionEn(firstManeuver)
                    } ?: firstManeuver?.let { ExitSignpostSafety.safeFallbackInstructionEn(it).ifBlank { null } } ?: dest.name,
                    force = true
                )
                refreshRouteHazardsOffline(newRoute, onHazardsLoaded)
            },
            onClearReroutingFlag = {
                val cur = stateStore._navigationState.value
                if (cur.isRerouting) stateStore._navigationState.value = cur.copy(isRerouting = false)
            }
        )
    }

    suspend fun refreshRouteHazardsOffline(
        route: OfflineRoute,
        onHazardsLoaded: (List<RoadHazardPoint>, List<com.example.data.packs.FraCrossingRecord>) -> Unit
    ) {
        if (route.shape.isEmpty()) return
        val minLat = route.shape.minOf { it.lat } - 0.05
        val maxLat = route.shape.maxOf { it.lat } + 0.05
        val minLon = route.shape.minOf { it.lon } - 0.05
        val maxLon = route.shape.maxOf { it.lon } + 0.05
        val baseHazards = runCatching {
            app.offlineSearchEngine.queryRoadHazardsInBounds(minLat, maxLat, minLon, maxLon)
        }.getOrDefault(emptyList())
        val routeSignals = runCatching {
            app.offlineSearchEngine.queryTrafficSignalsInBounds(minLat, maxLat, minLon, maxLon)
        }.getOrDefault(emptyList())
        val advSignals = AdvancedRoadRouteEnricher.loadCorridorSignals(route, baseHazards + routeSignals, app.advancedRoadDataReader)
        val combinedHazards = baseHazards + routeSignals + advSignals
        val fraCrossings = withContext(Dispatchers.IO) {
            runCatching { app.extrasDbReader.queryFraCrossingsInBounds(minLat, maxLat, minLon, maxLon) }
                .getOrDefault(emptyList())
        }
        onHazardsLoaded(combinedHazards, fraCrossings)
        val fraOnly = com.example.data.packs.ExtrasMatchingHelper.buildFraOnlyRouteAlerts(
            route.shape, combinedHazards, fraCrossings
        )
        if (fraOnly.isNotEmpty()) {
            val curNav = stateStore._navigationState.value
            val curRoute = curNav.route
            if (curRoute != null && curRoute.id == route.id) {
                stateStore._navigationState.value = curNav.copy(
                    route = curRoute.copy(roadAlerts = curRoute.roadAlerts + fraOnly)
                )
            }
        }
    }

    private fun resolveOrigin(explicitOrigin: LatLon?): LatLon? {
        val nav = stateStore._navigationState.value
        return NavigationOriginResolver.resolveVehicleRouteOrigin(
            currentFix = app.locationTracker.currentFix.value,
            activeNavSnapped = nav.snappedLocation,
            isActivelyNavigating = nav.isNavigating,
            explicitOrigin = explicitOrigin
        )
    }

    private suspend fun currentSettings(): UserSettings =
        runCatching { app.preferencesRepository.settingsFlow.first() }.getOrDefault(UserSettings())

    private suspend fun buildHeadlessRouteOptions(s: UserSettings): RouteOptions {
        val now = System.currentTimeMillis()
        val closures = runCatching {
            app.database.userReportDao().observeActive(now).first()
                .filter { it.type == ReportType.ROAD_CLOSURE.name && it.expiresAt > now }
                .map { LatLon(it.lat, it.lon) }
        }.getOrDefault(emptyList())
        return RouteOptions(
            avoidTolls = s.avoidTolls,
            avoidHighways = s.avoidHighways,
            avoidFerries = s.avoidFerries,
            preferShortest = s.routePreference == RoutePreference.SHORTEST,
            avoidLocations = closures,
            travelMode = TravelMode.DRIVE,
            preferMainRoads = s.preferMainRoads,
            avoidUnpavedRoads = s.avoidUnpavedRoads,
            avoidUnprotectedLeftTurns = s.avoidUnprotectedLeftTurns
        )
    }
}

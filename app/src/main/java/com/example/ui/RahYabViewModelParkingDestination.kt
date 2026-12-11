package com.example.ui

import android.os.SystemClock
import androidx.lifecycle.viewModelScope
import com.example.data.local.ParkedCarEntity
import com.example.data.search.PlaceSearchResult
import com.example.i18n.stringsFor
import com.example.navigation.ActiveNavigationState
import com.example.navigation.ArrivalParkingCardController
import com.example.navigation.ArrivalParkingOutcome
import com.example.navigation.DestinationParkingOption
import com.example.navigation.LatLon
import com.example.navigation.LocationTracker
import com.example.navigation.ParkingNearDestinationFinder
import com.example.navigation.RouteOptions
import com.example.navigation.TravelMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * PK2/PK3 & P1: Silent background parking search (< 800 m in DRIVE), shown ONLY after arrival,
 * surviving post-arrival stopNavigation() until dismissed, selected, new route, drive-away, or 5 min.
 */
internal fun RahYabViewModel.maybeSearchParkingNearActiveDestinationImpl(state: ActiveNavigationState) {
    val route = state.route ?: return
    if (!arrivalParkingController.shouldStartBackgroundSearch(
            routeId = route.id, isNavigating = state.isNavigating, hasArrived = state.hasArrived,
            travelMode = state.effectiveTravelMode, remainingDistanceMeters = state.remainingDistanceMeters,
            hasOriginalFinalDestination = _originalFinalDestination.value != null
        )
    ) return
    val dest = _selectedPlace.value
    val destLat = dest?.lat ?: route.shape.lastOrNull()?.lat ?: return
    val destLon = dest?.lon ?: route.shape.lastOrNull()?.lon ?: return
    arrivalParkingController.markBackgroundSearchStarted(route.id)
    runDestinationParkingLookupImpl(destLat, destLon, routeId = route.id, showImmediately = false)
}

internal fun RahYabViewModel.onArrivedForDestinationParkingImpl(state: ActiveNavigationState) {
    val route = state.route ?: return
    val origDest = _selectedPlace.value ?: route.shape.lastOrNull()?.let { end ->
        PlaceSearchResult(
            id = "orig_dest_${System.currentTimeMillis()}", name = state.destinationName,
            brand = "", category = "", address = state.destinationAddress, city = "",
            stateCode = currentLocationStateCode.value.orEmpty(), postcode = "",
            lat = end.lat, lon = end.lon, distanceMeters = 0.0, relevanceScore = 100.0, source = "original_destination"
        )
    }
    when (val outcome = arrivalParkingController.onArrivedInDriveMode(
        routeId = route.id, nowMs = SystemClock.elapsedRealtime(), originalDestination = origDest,
        wasSimulating = state.isSimulatingDrive, routingPackCode = route.routingPackCode
    )) {
        is ArrivalParkingOutcome.ShowNow -> {
            _destinationParkingOptions.value = outcome.options
            _showDestinationParkingCard.value = true
            scheduleArrivalParkingTimeoutImpl()
        }
        ArrivalParkingOutcome.StartSearchNow -> {
            val destLat = origDest?.lat ?: route.shape.lastOrNull()?.lat ?: return
            val destLon = origDest?.lon ?: route.shape.lastOrNull()?.lon ?: return
            runDestinationParkingLookupImpl(destLat, destLon, routeId = route.id, showImmediately = false)
        }
        ArrivalParkingOutcome.WaitForInFlightSearch, ArrivalParkingOutcome.NoOptions -> Unit
    }
}

internal fun RahYabViewModel.checkArrivalParkingAutoHideImpl(speedMps: Float) {
    if (arrivalParkingController.shouldAutoHide(speedMps, SystemClock.elapsedRealtime())) {
        _showDestinationParkingCard.value = false; _destinationParkingOptions.value = emptyList()
    }
}

internal fun RahYabViewModel.dismissDestinationParkingCardImpl() {
    arrivalParkingController.clearAll(); _showDestinationParkingCard.value = false; _destinationParkingOptions.value = emptyList()
}

internal fun RahYabViewModel.clearArrivalParkingCardOnlyImpl() {
    destinationParkingJob?.cancel(); destinationParkingJob = null; arrivalParkingController.clearAll()
    _destinationParkingOptions.value = emptyList(); _showDestinationParkingCard.value = false
}

internal fun RahYabViewModel.searchParkingNearPreviewDestinationImpl() {
    val place = _selectedPlace.value ?: return
    arrivalParkingController.clearAll()
    runDestinationParkingLookupImpl(place.lat, place.lon, routeId = null, showImmediately = true)
}

private fun RahYabViewModel.scheduleArrivalParkingTimeoutImpl() {
    val shownAt = arrivalParkingController.shownAtMs
    viewModelScope.launch {
        delay(ArrivalParkingCardController.MAX_VISIBLE_DURATION_MS)
        if (arrivalParkingController.isArrivalCardVisible && arrivalParkingController.shownAtMs == shownAt) dismissDestinationParkingCardImpl()
    }
}

private fun RahYabViewModel.runDestinationParkingLookupImpl(
    destLat: Double, destLon: Double, routeId: String?, showImmediately: Boolean
) {
    destinationParkingJob?.cancel()
    destinationParkingJob = viewModelScope.launch {
        val options = ParkingNearDestinationFinder.findNearDestination(
            searchEngine = offlineSearch, routingEngine = routingEngine,
            destLat = destLat, destLon = destLon, allowDevOnlineFallback = settings.value.devOnlineOregonMode
        )
        if (routeId != null) {
            if (arrivalParkingController.onBackgroundSearchFinished(routeId, options, SystemClock.elapsedRealtime())) {
                _destinationParkingOptions.value = options; _showDestinationParkingCard.value = true; scheduleArrivalParkingTimeoutImpl()
            }
        } else if (options.isNotEmpty() && showImmediately) {
            _destinationParkingOptions.value = options; _showDestinationParkingCard.value = true
        } else {
            _destinationParkingOptions.value = emptyList(); _showDestinationParkingCard.value = false
        }
    }
}

internal fun RahYabViewModel.selectDestinationParkingImpl(option: DestinationParkingOption) {
    val s = settings.value; val str = stringsFor(s.language)
    val currentPlace = _selectedPlace.value; val activeNav = _navigationState.value
    val arrivalCtx = arrivalParkingController.consumeForSelectedParking()
    if (_originalFinalDestination.value == null) {
        _originalFinalDestination.value = arrivalCtx?.originalDestination ?: currentPlace ?: activeNav.route?.shape?.lastOrNull()?.let { end ->
            PlaceSearchResult(
                id = "orig_dest_${System.currentTimeMillis()}", name = activeNav.destinationName,
                brand = "", category = "", address = activeNav.destinationAddress, city = "",
                stateCode = currentLocationStateCode.value.orEmpty(), postcode = "",
                lat = end.lat, lon = end.lon, distanceMeters = 0.0, relevanceScore = 100.0, source = "original_destination"
            )
        }
    }
    _showDestinationParkingCard.value = false; _destinationParkingOptions.value = emptyList()
    _selectedPlace.value = PlaceSearchResult(
        id = option.id, name = option.name.ifBlank { str.parkingDefaultLotName },
        brand = "", category = "parking", address = "", city = "",
        stateCode = currentLocationStateCode.value.orEmpty(), postcode = "",
        lat = option.lat, lon = option.lon, distanceMeters = option.straightLineMeters,
        relevanceScore = 100.0, source = "destination_parking"
    )
    _selectedTravelMode.value = TravelMode.DRIVE
    if (activeNav.isNavigating || arrivalCtx != null) {
        val origin = activeNav.snappedLocation ?: getEffectiveReferenceLocation()
        val wasSimulating = if (activeNav.isNavigating) activeNav.isSimulatingDrive else (arrivalCtx?.wasSimulating == true)
        val heading = if (wasSimulating && activeNav.isNavigating) activeNav.snappedBearing else LocationTracker.resolveRoutingHeadingDegrees(currentGpsFix.value)
        val preferredPack = activeNav.route?.routingPackCode ?: arrivalCtx?.routingPackCode
        viewModelScope.launch {
            val res = routingEngine.calculateRoutes(
                origin = origin, destination = LatLon(option.lat, option.lon),
                options = buildCurrentRouteOptionsImpl(s, TravelMode.DRIVE), headingDegrees = heading,
                allowDevOnlineFallback = s.devOnlineOregonMode, preferredPackCode = preferredPack, language = s.language
            )
            res.onSuccess { routes ->
                if (routes.isNotEmpty()) { _candidateRoutes.value = routes; _selectedRouteIndex.value = 0; startNavigationImpl(forceSimulate = wasSimulating) }
            }
        }
    } else calculateAllTravelModePreviewsImpl()
}

internal fun RahYabViewModel.onArrivedAtChosenParkingImpl() {
    val nav = _navigationState.value
    val spotLoc = nav.snappedLocation ?: _selectedPlace.value?.let { LatLon(it.lat, it.lon) } ?: getEffectiveReferenceLocation()
    viewModelScope.launch(Dispatchers.IO) {
        parkedCarDao.upsert(
            ParkedCarEntity(
                id = 1, lat = spotLoc.lat, lon = spotLoc.lon,
                accuracyMeters = currentGpsFix.value?.accuracyMeters ?: 5f,
                parkedAtEpochMs = System.currentTimeMillis(), note = nav.destinationName.take(120), source = "destination_parking_arrival"
            )
        )
    }
    arrivalEndJob?.cancel(); arrivalEndJob = null; _showWalkToOriginalDestinationPrompt.value = true
}

internal fun RahYabViewModel.startWalkFromParkingToOriginalDestinationImpl() {
    val finalDest = _originalFinalDestination.value ?: return
    val s = settings.value; val str = stringsFor(s.language)
    val origin = _navigationState.value.snappedLocation ?: getEffectiveReferenceLocation()
    _showWalkToOriginalDestinationPrompt.value = false; _originalFinalDestination.value = null
    _selectedPlace.value = finalDest; _selectedTravelMode.value = TravelMode.WALK
    viewModelScope.launch {
        _isCalculatingRoute.value = true; _routeError.value = null
        val res = routingEngine.calculateRoutes(
            origin = origin, destination = LatLon(finalDest.lat, finalDest.lon),
            options = RouteOptions(travelMode = TravelMode.WALK, walkingSpeedKmh = s.walkingSpeedPreset.speedKmh),
            headingDegrees = null, allowDevOnlineFallback = s.devOnlineOregonMode,
            preferredPackCode = _navigationState.value.route?.routingPackCode, language = s.language
        )
        _isCalculatingRoute.value = false
        res.onSuccess { routes ->
            val walkRoute = routes.firstOrNull() ?: return@onSuccess
            _candidateRoutes.value = listOf(walkRoute); _selectedRouteIndex.value = 0
            startWalkingNavigationSessionImpl(walkRoute, finalDest)
        }.onFailure { err -> _snackbarMessage.value = err.message ?: str.missingRoutingTiles }
    }
}

internal fun RahYabViewModel.dismissWalkToOriginalDestinationPromptImpl() {
    _showWalkToOriginalDestinationPrompt.value = false; _originalFinalDestination.value = null
    if (_navigationState.value.hasArrived) stopNavigationImpl()
}

internal fun RahYabViewModel.clearDestinationParkingStateImpl() {
    clearArrivalParkingCardOnlyImpl(); _showWalkToOriginalDestinationPrompt.value = false; _originalFinalDestination.value = null
}

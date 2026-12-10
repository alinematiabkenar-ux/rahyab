package com.example.ui

import androidx.lifecycle.viewModelScope
import com.example.data.search.PlaceSearchResult
import com.example.data.search.RoadHazardPoint
import com.example.navigation.ActiveNavigationState
import com.example.navigation.LatLon
import com.example.navigation.ManeuverReferenceDiagnosticsStore
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteReferencePoints
import com.example.navigation.TravelMode
import kotlinx.coroutines.launch

/**
 * L1/L2/L4/L5: Manages per-route [RouteReferencePoints] and nearby city landmark places
 * so [RahYabViewModelNavigationStep] resolves traffic-light counts, stop signs, and landmarks
 * in O(log n) per GPS fix without growing `RahYabViewModelNavigationStep.kt`.
 */
internal object RouteReferenceSessionCache {
    @Volatile private var cachedRouteId: String? = null
    @Volatile private var cachedHazardsSize: Int = -1
    @Volatile private var cachedRefPoints: RouteReferencePoints? = null
    @Volatile private var cachedPlacesRouteId: String? = null
    @Volatile private var cachedPlaces: List<PlaceSearchResult> = emptyList()

    fun clear() {
        cachedRouteId = null
        cachedHazardsSize = -1
        cachedRefPoints = null
        cachedPlacesRouteId = null
        cachedPlaces = emptyList()
        ManeuverReferenceDiagnosticsStore.clear()
    }

    fun setPlacesForRoute(routeId: String, places: List<PlaceSearchResult>) {
        cachedPlacesRouteId = routeId
        cachedPlaces = places
    }

    fun getPlacesForRoute(routeId: String): List<PlaceSearchResult> =
        if (cachedPlacesRouteId == routeId) cachedPlaces else emptyList()

    fun getOrBuildReferencePoints(route: OfflineRoute, hazards: List<RoadHazardPoint>): RouteReferencePoints {
        val existing = cachedRefPoints
        if (existing != null && cachedRouteId == route.id && cachedHazardsSize == hazards.size) {
            return existing
        }
        val built = RouteReferencePoints.build(route, hazards)
        cachedRouteId = route.id
        cachedHazardsSize = hazards.size
        cachedRefPoints = built
        return built
    }
}

internal fun RahYabViewModel.prefetchLandmarkPlacesForRouteImpl(route: OfflineRoute) {
    val cityPoints = route.maneuvers
        .filter { !it.isHighwayRoad && !it.isHighwayExitOrSplit }
        .map { LatLon(it.lat, it.lon) }
    if (cityPoints.isEmpty()) return
    viewModelScope.launch {
        val places = runCatching {
            offlineSearch.queryPlacesNearPoints(cityPoints, radiusMeters = 140.0)
        }.getOrDefault(emptyList())
        RouteReferenceSessionCache.setPlacesForRoute(route.id, places)
    }
}

internal fun RahYabViewModel.applyManeuverReferenceImpl(
    state: ActiveNavigationState,
    hazards: List<RoadHazardPoint>,
    speedMps: Float
): ActiveNavigationState {
    val s = settings.value
    val route = state.route
    val maneuver = state.displayedManeuver
    if (!s.landmarksAndTrafficLightsInDirections ||
        !state.isNavigating ||
        state.hasArrived ||
        state.effectiveTravelMode != TravelMode.DRIVE ||
        route == null ||
        maneuver == null
    ) {
        return if (state.activeManeuverReference != null || state.countedTrafficSignals.isNotEmpty()) {
            state.copy(activeManeuverReference = null, countedTrafficSignals = emptyList())
        } else state
    }

    val isHighway = maneuver.isHighwayRoad || maneuver.isHighwayExitOrSplit || speedMps >= 20f
    val refPoints = RouteReferenceSessionCache.getOrBuildReferencePoints(route, hazards)
    val places = RouteReferenceSessionCache.getPlacesForRoute(route.id)
    val resolution = refPoints.resolveForManeuver(
        route = route,
        maneuver = maneuver,
        vehicleProgressMeters = state.snappedRouteProgressMeters,
        nearbyPlaces = places,
        speedMps = speedMps,
        isHighway = isHighway
    )
    ManeuverReferenceDiagnosticsStore.record(resolution.diagnostics)

    val withinVisualWindow = state.displayedManeuverDistanceMeters <= RouteReferencePoints.REFERENCE_CUE_MAX_DISTANCE_M
    return state.copy(
        activeManeuverReference = if (withinVisualWindow) resolution.reference else null,
        countedTrafficSignals = if (withinVisualWindow) resolution.countedSignals else emptyList()
    )
}

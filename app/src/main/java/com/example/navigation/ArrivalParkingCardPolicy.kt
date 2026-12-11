package com.example.navigation

import com.example.data.search.PlaceSearchResult

sealed class ArrivalParkingOutcome {
    data class ShowNow(val options: List<DestinationParkingOption>) : ArrivalParkingOutcome()
    data object WaitForInFlightSearch : ArrivalParkingOutcome()
    data object StartSearchNow : ArrivalParkingOutcome()
    data object NoOptions : ArrivalParkingOutcome()
}

data class ArrivalParkingSelectionContext(
    val originalDestination: PlaceSearchResult?,
    val wasSimulating: Boolean,
    val routingPackCode: String?
)

/**
 * P1: Pure-Kotlin state machine for destination parking suggestions.
 * - Searches silently in the background once remaining driving distance drops below 800 m.
 * - Never displays the card while driving.
 * - Shows the card only on arrival in DRIVE mode (including in Minimal Alerts mode, silently).
 * - Survives the automatic post-arrival stopNavigation() until dismissed, selected, a new route
 *   starts, 5 minutes elapse, or the driver drives faster than 15 km/h for 10 continuous seconds.
 */
class ArrivalParkingCardController {

    companion object {
        const val SEARCH_TRIGGER_DISTANCE_METERS = 800.0
        const val DRIVE_AWAY_SPEED_THRESHOLD_MPS = 15.0f / 3.6f // 15 km/h (~4.1667 m/s)
        const val DRIVE_AWAY_SUSTAINED_MS = 10_000L
        const val MAX_VISIBLE_DURATION_MS = 5 * 60_000L
    }

    var activeRouteId: String? = null
        private set
    var searchInFlight: Boolean = false
        private set
    var searchCompleted: Boolean = false
        private set
    var cachedOptions: List<DestinationParkingOption> = emptyList()
        private set
    var pendingShowOnArrival: Boolean = false
        private set
    var isArrivalCardVisible: Boolean = false
        private set
    var shownAtMs: Long = 0L
        private set
    private var highSpeedStartMs: Long = 0L
    private var arrivalOriginalDestination: PlaceSearchResult? = null
    private var arrivalWasSimulating: Boolean = false
    private var arrivalRoutingPackCode: String? = null

    fun shouldStartBackgroundSearch(
        routeId: String?,
        isNavigating: Boolean,
        hasArrived: Boolean,
        travelMode: TravelMode,
        remainingDistanceMeters: Double,
        hasOriginalFinalDestination: Boolean
    ): Boolean {
        if (routeId.isNullOrBlank()) return false
        if (!isNavigating || hasArrived || travelMode != TravelMode.DRIVE) return false
        if (remainingDistanceMeters <= 0.0 || remainingDistanceMeters >= SEARCH_TRIGGER_DISTANCE_METERS) return false
        if (hasOriginalFinalDestination) return false
        return activeRouteId != routeId
    }

    fun markBackgroundSearchStarted(routeId: String) {
        activeRouteId = routeId
        searchInFlight = true
        searchCompleted = false
        cachedOptions = emptyList()
        pendingShowOnArrival = false
        isArrivalCardVisible = false
        shownAtMs = 0L
        highSpeedStartMs = 0L
        arrivalOriginalDestination = null
        arrivalWasSimulating = false
        arrivalRoutingPackCode = null
    }

    /**
     * Records completed background search options. Returns true ONLY when arrival already happened
     * while the search was running and at least one parking option was found.
     */
    fun onBackgroundSearchFinished(
        routeId: String,
        options: List<DestinationParkingOption>,
        nowMs: Long
    ): Boolean {
        if (activeRouteId != routeId) return false
        searchInFlight = false
        searchCompleted = true
        cachedOptions = options
        if (pendingShowOnArrival) {
            pendingShowOnArrival = false
            if (options.isNotEmpty()) {
                isArrivalCardVisible = true
                shownAtMs = nowMs
                highSpeedStartMs = 0L
                return true
            }
        }
        return false
    }

    fun onArrivedInDriveMode(
        routeId: String,
        nowMs: Long,
        originalDestination: PlaceSearchResult?,
        wasSimulating: Boolean,
        routingPackCode: String?
    ): ArrivalParkingOutcome {
        arrivalOriginalDestination = originalDestination
        arrivalWasSimulating = wasSimulating
        arrivalRoutingPackCode = routingPackCode

        if (activeRouteId == routeId && searchCompleted) {
            return if (cachedOptions.isNotEmpty()) {
                isArrivalCardVisible = true
                shownAtMs = nowMs
                highSpeedStartMs = 0L
                ArrivalParkingOutcome.ShowNow(cachedOptions)
            } else {
                ArrivalParkingOutcome.NoOptions
            }
        }
        if (activeRouteId == routeId && searchInFlight) {
            pendingShowOnArrival = true
            return ArrivalParkingOutcome.WaitForInFlightSearch
        }
        markBackgroundSearchStarted(routeId)
        pendingShowOnArrival = true
        arrivalOriginalDestination = originalDestination
        arrivalWasSimulating = wasSimulating
        arrivalRoutingPackCode = routingPackCode
        return ArrivalParkingOutcome.StartSearchNow
    }

    fun isPreservingArrivalState(): Boolean = isArrivalCardVisible || pendingShowOnArrival

    fun shouldAutoHide(speedMps: Float, nowMs: Long): Boolean {
        if (!isArrivalCardVisible && !pendingShowOnArrival) return false
        if (isArrivalCardVisible && shownAtMs > 0L && (nowMs - shownAtMs) >= MAX_VISIBLE_DURATION_MS) {
            clearAll()
            return true
        }
        if (speedMps > DRIVE_AWAY_SPEED_THRESHOLD_MPS) {
            if (highSpeedStartMs == 0L) {
                highSpeedStartMs = nowMs
            } else if ((nowMs - highSpeedStartMs) >= DRIVE_AWAY_SUSTAINED_MS) {
                clearAll()
                return true
            }
        } else {
            highSpeedStartMs = 0L
        }
        return false
    }

    fun consumeForSelectedParking(): ArrivalParkingSelectionContext? {
        if (!isArrivalCardVisible && !pendingShowOnArrival) return null
        val ctx = ArrivalParkingSelectionContext(
            originalDestination = arrivalOriginalDestination,
            wasSimulating = arrivalWasSimulating,
            routingPackCode = arrivalRoutingPackCode
        )
        clearAll()
        return ctx
    }

    fun clearAll() {
        activeRouteId = null
        searchInFlight = false
        searchCompleted = false
        cachedOptions = emptyList()
        pendingShowOnArrival = false
        isArrivalCardVisible = false
        shownAtMs = 0L
        highSpeedStartMs = 0L
        arrivalOriginalDestination = null
        arrivalWasSimulating = false
        arrivalRoutingPackCode = null
    }
}

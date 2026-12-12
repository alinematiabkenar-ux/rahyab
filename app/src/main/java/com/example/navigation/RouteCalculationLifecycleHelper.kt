package com.example.navigation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Pure coroutine lifecycle helper for route preview calculation (STABILITY1 B2).
 * Guarantees busy/waiting flags are always cleared on cancellation, failure, or timeout,
 * enforces a 30-second route timeout, and automatically starts calculation when a valid
 * GPS fix arrives while waiting.
 */
object RouteCalculationLifecycleHelper {

    const val ROUTE_CALC_TIMEOUT_MS: Long = 30_000L

    suspend fun awaitOriginOrNull(
        initialOrigin: LatLon?,
        gpsFixFlow: StateFlow<GpsFix?>,
        onStartTracking: () -> Unit,
        setWaitingForGps: (Boolean) -> Unit,
        setCalculating: (Boolean) -> Unit
    ): LatLon? {
        if (initialOrigin != null) {
            setWaitingForGps(false)
            return initialOrigin
        }
        onStartTracking()
        setCalculating(false)
        setWaitingForGps(true)
        return try {
            val fix = gpsFixFlow.first { candidate ->
                NavigationOriginResolver.isValidRouteOriginFix(candidate)
            }
            if (fix != null) LatLon(fix.lat, fix.lon) else null
        } finally {
            setWaitingForGps(false)
        }
    }

    suspend fun <T> runWithBusyAndTimeout(
        timeoutMs: Long = ROUTE_CALC_TIMEOUT_MS,
        timeoutErrorMessage: String,
        setCalculating: (Boolean) -> Unit,
        block: suspend () -> Result<T>
    ): Result<T> {
        setCalculating(true)
        return try {
            val timed = withTimeoutOrNull(timeoutMs) { block() }
            timed ?: Result.failure(RouteCalculationTimeoutException(timeoutErrorMessage))
        } finally {
            setCalculating(false)
        }
    }

    /**
     * Standalone testable runner mirroring [HeadlessAutoNavigator] route preview lifecycle.
     */
    class Runner(
        private val scope: CoroutineScope,
        private val stateStore: SharedNavigationStateStore,
        private val gpsFixFlow: StateFlow<GpsFix?>,
        private val onStartTracking: () -> Unit,
        private val timeoutMs: Long = ROUTE_CALC_TIMEOUT_MS,
        private val timeoutErrorMessage: String = "Route calculation timed out.",
        private val calculateRoutes: suspend (LatLon) -> Result<List<OfflineRoute>>
    ) {
        private var job: Job? = null

        fun cancel() {
            job?.cancel()
            job = null
            stateStore._isWaitingForGpsForRoute.value = false
            stateStore._isCalculatingRoute.value = false
        }

        fun start(explicitOrigin: LatLon? = null) {
            cancel()
            stateStore._candidateRoutes.value = emptyList()
            stateStore._routeError.value = null
            job = scope.launch {
                val origin = awaitOriginOrNull(
                    initialOrigin = explicitOrigin ?: NavigationOriginResolver.resolveVehicleRouteOrigin(
                        currentFix = gpsFixFlow.value,
                        activeNavSnapped = stateStore._navigationState.value.snappedLocation,
                        isActivelyNavigating = stateStore._navigationState.value.isNavigating,
                        explicitOrigin = null
                    ),
                    gpsFixFlow = gpsFixFlow,
                    onStartTracking = onStartTracking,
                    setWaitingForGps = { stateStore._isWaitingForGpsForRoute.value = it },
                    setCalculating = { stateStore._isCalculatingRoute.value = it }
                ) ?: return@launch

                val result = runWithBusyAndTimeout(
                    timeoutMs = timeoutMs,
                    timeoutErrorMessage = timeoutErrorMessage,
                    setCalculating = { stateStore._isCalculatingRoute.value = it }
                ) {
                    calculateRoutes(origin)
                }
                result.onSuccess { routes ->
                    stateStore._routeError.value = null
                    stateStore._candidateRoutes.value = routes
                    stateStore._selectedRouteIndex.value = 0
                }.onFailure { err ->
                    stateStore._routeError.value = err.message ?: timeoutErrorMessage
                }
            }
        }
    }
}

class RouteCalculationTimeoutException(message: String) : Exception(message)

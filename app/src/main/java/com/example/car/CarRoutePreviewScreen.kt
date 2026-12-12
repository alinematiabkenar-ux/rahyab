package com.example.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Template
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.example.RahYabApplication
import com.example.data.preferences.UserSettings
import com.example.data.search.PlaceSearchResult
import com.example.i18n.stringsFor
import com.example.navigation.OfflineRoute
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Android Auto Route Preview screen showing up to 3 offline Valhalla routes.
 * Delegates template construction to [CarRoutePreviewTemplatePolicy] so every state
 * (waiting for GPS, calculating, error/empty, or routes ready) builds a valid template.
 */
class CarRoutePreviewScreen(
    carContext: CarContext,
    private val app: RahYabApplication,
    private val renderer: CarMapSurfaceRenderer,
    private val destination: PlaceSearchResult
) : Screen(carContext) {

    val destinationKey: String = CarScreenStackGuard.destinationKey(destination)

    private var scope: CoroutineScope? = null
    private var settings: UserSettings = UserSettings()
    private var routes: List<OfflineRoute> = emptyList()
    private var selectedIndex: Int = 0
    private var isCalculating: Boolean = true
    private var isWaitingForGps: Boolean = false
    private var routeError: String? = null

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onCreate(owner: LifecycleOwner) {
                app.navigationHub.calculateRoutesForPlace(destination)
            }

            override fun onStart(owner: LifecycleOwner) {
                scope?.cancel()
                val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                scope = s
                s.launch {
                    app.preferencesRepository.settingsFlow.collectLatest {
                        settings = it
                        invalidate()
                    }
                }
                s.launch {
                    val hub = app.navigationHub
                    combine(
                        hub.candidateRoutes,
                        hub.selectedRouteIndex,
                        hub.isCalculatingRoute,
                        hub.isWaitingForGpsForRoute,
                        hub.routeError
                    ) { r, idx, calc, waitingGps, err ->
                        PreviewState(r, idx, calc, waitingGps, err)
                    }.collectLatest { st ->
                        routes = st.routes.take(3)
                        selectedIndex = st.selectedIndex.coerceIn(0, routes.lastIndex.coerceAtLeast(0))
                        isCalculating = st.isCalculating
                        isWaitingForGps = st.isWaitingForGps
                        routeError = st.error
                        invalidate()
                    }
                }
            }

            override fun onStop(owner: LifecycleOwner) {
                scope?.cancel()
                scope = null
            }

            override fun onDestroy(owner: LifecycleOwner) {
                if (!app.navigationHub.navigationState.value.isNavigating) {
                    app.navigationHub.cancelPendingRouteCalculation()
                }
            }
        })
    }

    private data class PreviewState(
        val routes: List<OfflineRoute>,
        val selectedIndex: Int,
        val isCalculating: Boolean,
        val isWaitingForGps: Boolean,
        val error: String?
    )

    private fun startSelectedRoute() {
        app.navigationHub.startNavigation(forceSimulate = null)
        CarScreenStackGuard.pushNavigationIfNeeded(screenManager, carContext, app, renderer)
    }

    override fun onGetTemplate(): Template {
        val str = stringsFor(settings.language)
        val title = destination.name.ifBlank { str.carRoutePreviewTitle }
        return CarRoutePreviewTemplatePolicy.guardTemplateBuild(
            context = app,
            tag = "CarRoutePreviewScreen",
            title = title,
            fallbackMessage = str.carTemplateFallbackError
        ) {
            val mapStrip = if (carContext.carAppApiLevel >= 2) {
                CarMapActionsHelper.buildMapActionStrip(carContext, renderer)
            } else null
            val waitingLabel = if (isWaitingForGps) {
                com.example.navigation.LocationReadinessResolver.formatWaitingLabel(
                    app.locationTracker.refreshReadiness(), str
                )
            } else null
            CarRoutePreviewTemplatePolicy.buildRoutePreviewTemplate(
                carAppApiLevel = carContext.carAppApiLevel,
                title = title,
                isWaitingForGps = isWaitingForGps,
                isCalculating = isCalculating,
                routeError = routeError,
                routes = routes,
                selectedIndex = selectedIndex,
                distanceUnit = settings.distanceUnit,
                language = settings.language,
                mapActionStrip = mapStrip,
                onSelectRoute = { idx -> app.navigationHub.selectCandidateRoute(idx) },
                onStartRoute = { startSelectedRoute() },
                onRetry = { app.navigationHub.calculateRoutesForPlace(destination) },
                waitingGpsLabel = waitingLabel
            )
        }
    }
}

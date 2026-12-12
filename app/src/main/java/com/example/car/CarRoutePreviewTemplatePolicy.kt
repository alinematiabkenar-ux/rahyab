package com.example.car

import android.content.Context
import androidx.car.app.CarContext
import androidx.car.app.ScreenManager
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.ItemList
import androidx.car.app.model.ListTemplate
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Row
import androidx.car.app.model.Template
import androidx.car.app.navigation.model.MapController
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.car.app.navigation.model.RoutePreviewNavigationTemplate
import com.example.RahYabApplication
import com.example.data.search.PlaceSearchResult
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.i18n.DistanceUnit
import com.example.i18n.stringsFor
import com.example.navigation.OfflineRoute
import com.example.util.CrashLogManager

/**
 * Pure decision + safe template builders for Android Auto screens (STABILITY1 B1/B2).
 */
sealed class CarRoutePreviewMode {
    data object WaitingForGps : CarRoutePreviewMode()
    data object Calculating : CarRoutePreviewMode()
    data class ErrorOrNoRoutes(val message: String) : CarRoutePreviewMode()
    data object RoutesReadyApi7 : CarRoutePreviewMode()
    data object RoutesReadyLegacy : CarRoutePreviewMode()
}

object CarRoutePreviewTemplatePolicy {

    fun decideMode(
        carAppApiLevel: Int,
        isWaitingForGps: Boolean,
        isCalculating: Boolean,
        routeError: String?,
        routes: List<OfflineRoute>,
        missingRoutingFallback: String
    ): CarRoutePreviewMode = when {
        isWaitingForGps -> CarRoutePreviewMode.WaitingForGps
        isCalculating -> CarRoutePreviewMode.Calculating
        routes.isEmpty() -> CarRoutePreviewMode.ErrorOrNoRoutes(
            routeError?.takeIf { it.isNotBlank() } ?: missingRoutingFallback
        )
        carAppApiLevel >= 7 -> CarRoutePreviewMode.RoutesReadyApi7
        else -> CarRoutePreviewMode.RoutesReadyLegacy
    }

    fun buildRoutePreviewTemplate(
        carAppApiLevel: Int,
        title: String,
        isWaitingForGps: Boolean,
        isCalculating: Boolean,
        routeError: String?,
        routes: List<OfflineRoute>,
        selectedIndex: Int,
        distanceUnit: DistanceUnit,
        language: AppLanguage,
        mapActionStrip: ActionStrip?,
        onSelectRoute: (Int) -> Unit,
        onStartRoute: () -> Unit,
        onRetry: () -> Unit,
        waitingGpsLabel: String? = null
    ): Template {
        val str = stringsFor(language)
        val safeTitle = title.ifBlank { str.carRoutePreviewTitle }
        val mode = decideMode(
            carAppApiLevel = carAppApiLevel,
            isWaitingForGps = isWaitingForGps,
            isCalculating = isCalculating,
            routeError = routeError,
            routes = routes,
            missingRoutingFallback = str.missingRoutingTiles
        )
        return when (mode) {
            CarRoutePreviewMode.WaitingForGps -> buildLoadingRoutePreviewTemplate(
                carAppApiLevel = carAppApiLevel,
                title = waitingGpsLabel?.takeIf { it.isNotBlank() } ?: str.waitingForGps,
                mapActionStrip = mapActionStrip
            )
            CarRoutePreviewMode.Calculating -> buildLoadingRoutePreviewTemplate(
                carAppApiLevel = carAppApiLevel,
                title = safeTitle,
                mapActionStrip = mapActionStrip
            )
            is CarRoutePreviewMode.ErrorOrNoRoutes -> buildErrorMessageTemplate(
                title = safeTitle,
                message = mode.message,
                retryLabel = str.carActionRetry,
                onRetry = onRetry
            )
            CarRoutePreviewMode.RoutesReadyApi7 -> buildApi7MapWithContentTemplate(
                title = safeTitle,
                routes = routes,
                selectedIndex = selectedIndex,
                distanceUnit = distanceUnit,
                str = str,
                mapActionStrip = mapActionStrip,
                onSelectRoute = onSelectRoute,
                onStartRoute = onStartRoute
            )
            CarRoutePreviewMode.RoutesReadyLegacy -> buildLegacyRoutePreviewTemplate(
                carAppApiLevel = carAppApiLevel,
                title = safeTitle,
                routes = routes,
                selectedIndex = selectedIndex,
                distanceUnit = distanceUnit,
                str = str,
                mapActionStrip = mapActionStrip,
                onSelectRoute = onSelectRoute,
                onStartRoute = onStartRoute
            )
        }
    }

    private fun buildLoadingRoutePreviewTemplate(
        carAppApiLevel: Int,
        title: String,
        mapActionStrip: ActionStrip?
    ): Template {
        val builder = RoutePreviewNavigationTemplate.Builder()
            .setTitle(title)
            .setHeaderAction(Action.BACK)
            .setLoading(true)
        if (carAppApiLevel >= 2 && mapActionStrip != null) {
            builder.setMapActionStrip(mapActionStrip)
        }
        return builder.build()
    }

    private fun buildErrorMessageTemplate(
        title: String,
        message: String,
        retryLabel: String,
        onRetry: () -> Unit
    ): Template {
        return MessageTemplate.Builder(message.ifBlank { title })
            .setTitle(title)
            .setHeaderAction(Action.BACK)
            .addAction(
                Action.Builder()
                    .setTitle(retryLabel)
                    .setOnClickListener { onRetry() }
                    .build()
            )
            .build()
    }

    private fun buildApi7MapWithContentTemplate(
        title: String,
        routes: List<OfflineRoute>,
        selectedIndex: Int,
        distanceUnit: DistanceUnit,
        str: AppStrings,
        mapActionStrip: ActionStrip?,
        onSelectRoute: (Int) -> Unit,
        onStartRoute: () -> Unit
    ): Template {
        val safeSelected = selectedIndex.coerceIn(0, routes.lastIndex.coerceAtLeast(0))
        val listBuilder = ItemList.Builder()
        routes.forEachIndexed { idx, route ->
            val summary = CarMapActionsHelper.buildRouteSummarySpannable(
                durationSeconds = route.durationSeconds,
                distanceMeters = route.distanceMeters,
                unit = distanceUnit,
                suffixLabel = routeTag(route, str)
            )
            val isSelected = idx == safeSelected
            val rowText = if (isSelected) {
                "${str.carActionStart} · ${route.summaryLabel}"
            } else {
                route.summaryLabel
            }
            val row = Row.Builder()
                .setTitle(summary)
                .addText(rowText.ifBlank { str.carActionStart })
                .setOnClickListener {
                    if (safeSelected == idx) onStartRoute() else onSelectRoute(idx)
                }
                .build()
            listBuilder.addItem(row)
        }
        val contentTemplate = ListTemplate.Builder()
            .setTitle(title)
            .setHeaderAction(Action.BACK)
            .setSingleList(listBuilder.build())
            .build()
        val startStrip = ActionStrip.Builder()
            .addAction(
                Action.Builder()
                    .setTitle(str.carActionStart)
                    .setOnClickListener { onStartRoute() }
                    .build()
            )
            .build()
        val mapControllerBuilder = MapController.Builder()
        if (mapActionStrip != null) {
            mapControllerBuilder.setMapActionStrip(mapActionStrip)
        }
        return MapWithContentTemplate.Builder()
            .setContentTemplate(contentTemplate)
            .setActionStrip(startStrip)
            .setMapController(mapControllerBuilder.build())
            .build()
    }

    private fun buildLegacyRoutePreviewTemplate(
        carAppApiLevel: Int,
        title: String,
        routes: List<OfflineRoute>,
        selectedIndex: Int,
        distanceUnit: DistanceUnit,
        str: AppStrings,
        mapActionStrip: ActionStrip?,
        onSelectRoute: (Int) -> Unit,
        onStartRoute: () -> Unit
    ): Template {
        val safeSelected = selectedIndex.coerceIn(0, routes.lastIndex.coerceAtLeast(0))
        val listBuilder = ItemList.Builder()
            .setSelectedIndex(safeSelected)
            .setOnSelectedListener { idx -> onSelectRoute(idx) }
        routes.forEach { route ->
            val summary = CarMapActionsHelper.buildRouteSummarySpannable(
                durationSeconds = route.durationSeconds,
                distanceMeters = route.distanceMeters,
                unit = distanceUnit,
                suffixLabel = routeTag(route, str)
            )
            val rowBuilder = Row.Builder().setTitle(summary)
            if (route.summaryLabel.isNotBlank()) {
                rowBuilder.addText(route.summaryLabel)
            }
            listBuilder.addItem(rowBuilder.build())
        }
        val builder = RoutePreviewNavigationTemplate.Builder()
            .setTitle(title)
            .setHeaderAction(Action.BACK)
            .setItemList(listBuilder.build())
            .setNavigateAction(
                Action.Builder()
                    .setTitle(str.carActionStart)
                    .setOnClickListener { onStartRoute() }
                    .build()
            )
        if (carAppApiLevel >= 2 && mapActionStrip != null) {
            builder.setMapActionStrip(mapActionStrip)
        }
        return builder.build()
    }

    private fun routeTag(route: OfflineRoute, str: AppStrings): String = when {
        route.isFastestRoute -> str.carRouteFastestTag
        route.isShortestRoute -> str.carRouteShortestTag
        else -> ""
    }

    fun guardTemplateBuild(
        context: Context?,
        tag: String,
        title: String,
        fallbackMessage: String,
        includeBackHeader: Boolean = true,
        build: () -> Template
    ): Template {
        return try {
            build()
        } catch (t: Throwable) {
            if (context != null) {
                runCatching { CrashLogManager.logError(context, tag, "Template build failed", t) }
            }
            val msgBuilder = MessageTemplate.Builder(fallbackMessage.ifBlank { title.ifBlank { tag } })
                .setTitle(title.ifBlank { tag })
            if (includeBackHeader) {
                msgBuilder.setHeaderAction(Action.BACK)
            }
            msgBuilder.build()
        }
    }
}

/**
 * Prevents duplicate stacking of [CarRoutePreviewScreen] or [CarNavigationScreen] on rapid taps
 * or concurrent phone/car updates (STABILITY1 B2).
 */
object CarScreenStackGuard {

    fun destinationKey(place: PlaceSearchResult): String =
        "${place.id}:${"%.5f".format(java.util.Locale.US, place.lat)}:${"%.5f".format(java.util.Locale.US, place.lon)}"

    fun shouldPushRoutePreview(
        topIsRoutePreview: Boolean,
        topDestinationKey: String?,
        targetDestinationKey: String
    ): Boolean = !(topIsRoutePreview && topDestinationKey == targetDestinationKey)

    fun shouldPushNavigation(topIsNavigation: Boolean): Boolean = !topIsNavigation

    fun pushRoutePreviewIfNeeded(
        screenManager: ScreenManager,
        carContext: CarContext,
        app: RahYabApplication,
        renderer: CarMapSurfaceRenderer,
        place: PlaceSearchResult
    ): Boolean {
        val targetKey = destinationKey(place)
        val top = runCatching { screenManager.top }.getOrNull()
        val topPreview = top as? CarRoutePreviewScreen
        if (!shouldPushRoutePreview(topPreview != null, topPreview?.destinationKey, targetKey)) {
            return false
        }
        screenManager.push(CarRoutePreviewScreen(carContext, app, renderer, place))
        return true
    }

    fun pushNavigationIfNeeded(
        screenManager: ScreenManager,
        carContext: CarContext,
        app: RahYabApplication,
        renderer: CarMapSurfaceRenderer
    ): Boolean {
        val top = runCatching { screenManager.top }.getOrNull()
        if (!shouldPushNavigation(top is CarNavigationScreen)) {
            return false
        }
        screenManager.popToRoot()
        screenManager.push(CarNavigationScreen(carContext, app, renderer))
        return true
    }
}

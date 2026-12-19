package com.example.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.Choreographer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.core.content.ContextCompat
import com.example.R
import com.example.data.local.ReportType
import com.example.data.local.UserReportEntity
import com.example.data.search.OfflinePlaceSearchEngine
import com.example.data.search.PlaceSearchResult
import com.example.data.search.RoadHazardPoint
import com.example.i18n.AppLanguage
import com.example.map.MapStyleBuilder
import com.example.map.RouteGeoJsonCache
import com.example.navigation.CompassTracker
import com.example.navigation.GpsFix
import com.example.navigation.LatLon
import com.example.navigation.MapViewportMetrics
import com.example.navigation.NavigationViewportFraming
import com.example.navigation.OfflineRoute
import com.example.navigation.SynchronizedFollowAnimator
import com.example.navigation.SynchronizedMapPose
import com.example.ui.CameraTargetCommand
import com.example.ui.RahYabViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.gestures.MoveGestureDetector
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

private const val COMPASS_MAP_MIN_INTERVAL_MS = 100L // At most 10 updates per second
private const val COMPASS_MAP_MIN_DELTA_DEG = 2.0f   // Only update when heading changes > 2 degrees

/**
 * Lifecycle-safe Jetpack Compose host for MapLibre Native Android `MapView`.
 *
 * Features:
 * - Local per-state & regional PMTiles vector maps (`pmtiles://file://...`) with offline PBF glyphs
 * - Split independent LaunchedEffects for routes, destination pin, user reports, and GPS/compass
 * - Off-main-thread GeoJSON route conversion & caching (up to 4 distinct candidate routes)
 * - Throttled compass updates (<= 10 Hz, > 2° delta) so map rendering stays silky smooth
 * - Long-press anywhere on the map to drop a pin and request Directions
 * - Snapped road location rendering during active navigation
 */
@Composable
fun MapLibreMapContainer(
    installedPmtiles: List<Pair<String, File>>,
    isNightMode: Boolean,
    displayMode: com.example.map.MapDisplayMode = com.example.map.MapDisplayMode.CITY,
    installedImageryPacks: List<com.example.data.packs.InstalledImageryPack> = emptyList(),
    terrainSummits: List<com.example.data.packs.GnisSummitPoint> = emptyList(),
    language: AppLanguage,
    useDevOnlineBasemap: Boolean,
    packsChangedTick: Long,
    gpsFix: GpsFix?,
    snappedNavLocation: LatLon?,
    displayPose: com.example.navigation.DisplayPose? = null,
    userHeadingDegrees: Float,
    isHeadingUpMode: Boolean,
    isCameraFollowing: Boolean,
    candidateRoutes: List<OfflineRoute>,
    selectedRouteIndex: Int,
    activeNavRoute: OfflineRoute?,
    snappedShapeIndex: Int = 0,
    selectedPlace: PlaceSearchResult?,
    userReports: List<UserReportEntity>,
    cameras: List<RoadHazardPoint> = emptyList(),
    trafficLights: List<RoadHazardPoint> = emptyList(),
    speedBumps: List<RoadHazardPoint> = emptyList(),
    stopSigns: List<RoadHazardPoint> = emptyList(),
    parkedCarLocation: LatLon? = null,
    maneuverArrow: com.example.map.ManeuverArrowData? = null,
    enlargedManeuverArrow: Boolean = false,
    laneOverlay: com.example.map.LaneOverlayData? = null,
    laneHighlightEnabled: Boolean = true,
    laneHighlightColorHex: String = com.example.map.LaneHighlightColor.BLUE.hex,
    laneConfidence: com.example.navigation.LaneConfidence = com.example.navigation.LaneConfidence.HIGH,
    destinationParkingSpots: List<com.example.navigation.DestinationParkingOption> = emptyList(),
    show3DBuildings: Boolean = true,
    mapDetails: com.example.map.MapDetailsState = com.example.map.MapDetailsState.PHONE_DEFAULT,
    viewportRoadAlerts: List<RoadHazardPoint> = emptyList(),
    outdoorOverlayVisible: Boolean = false,
    outdoorOverlayFeatures: List<com.example.data.packs.OutdoorFeatureRecord> = emptyList(),
    topoDetailVisible: Boolean = false,
    topoDetailContours: List<com.example.data.packs.TopoContourRecord> = emptyList(),
    buildingsDetailVisible: Boolean = false,
    buildingsDetailRecords: List<com.example.data.packs.BuildingDetailRecord> = emptyList(),
    lowGpuFallback: Boolean = false,
    distanceUnit: com.example.i18n.DistanceUnit = com.example.i18n.DistanceUnit.IMPERIAL,
    positionMarkerStyle: String = "arrow",
    isGpsPoor: Boolean = false,
    hasArrived: Boolean = false,
    activeManeuverReference: com.example.navigation.ManeuverReference? = null,
    countedTrafficSignals: List<com.example.navigation.CountedTrafficSignal> = emptyList(),
    distanceToManeuverMeters: Double = Double.MAX_VALUE,
    cameraCommand: CameraTargetCommand?,
    cameraGeneration: Long = 0L,
    viewportTopInsetPx: Int = 0,
    viewportBottomInsetPx: Int = 0,
    viewportLeftInsetPx: Int = 0,
    viewportRightInsetPx: Int = 0,
    turnFocusStage: com.example.navigation.TurnFocusStage = com.example.navigation.TurnFocusStage.NONE,
    is3DView: Boolean = true,
    navVehicleBearing: Float? = null,
    onMapLongClick: (Double, Double) -> Unit,
    onRouteTapped: (Int) -> Unit,
    onUserMovedMap: () -> Unit,
    onMapTapped: () -> Unit = {},
    onMapBearingChanged: (Float) -> Unit,
    onMapViewportChanged: ((Double, Double, Double) -> Unit)? = null,
    onPhoneViewportMeasured: ((com.example.car.PhoneViewportSnapshot) -> Unit)? = null,
    onPhoneCameraPolicyUpdated: ((com.example.car.PhoneCameraPolicySnapshot) -> Unit)? = null,
    onPhoneSurfaceInactive: ((Long) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val currentCandidates by rememberUpdatedState(candidateRoutes)
    val currentActiveRoute by rememberUpdatedState(activeNavRoute)
    val currentIsCameraFollowing by rememberUpdatedState(isCameraFollowing)
    val currentPositionMarkerStyle by rememberUpdatedState(positionMarkerStyle)
    val currentIsNightMode by rememberUpdatedState(isNightMode)
    val currentIsGpsPoor by rememberUpdatedState(isGpsPoor)
    val currentOnMapLongClick by rememberUpdatedState(onMapLongClick)
    val currentOnRouteTapped by rememberUpdatedState(onRouteTapped)
    val currentOnUserMovedMap by rememberUpdatedState(onUserMovedMap)
    val currentOnMapTapped by rememberUpdatedState(onMapTapped)
    val currentOnMapBearingChanged by rememberUpdatedState(onMapBearingChanged)
    val currentOnMapViewportChanged by rememberUpdatedState(onMapViewportChanged)
    val currentOnPhoneViewportMeasured by rememberUpdatedState(onPhoneViewportMeasured)
    val currentOnPhoneCameraPolicyUpdated by rememberUpdatedState(onPhoneCameraPolicyUpdated)
    val currentOnPhoneSurfaceInactive by rememberUpdatedState(onPhoneSurfaceInactive)
    val currentLaneOverlay by rememberUpdatedState(laneOverlay)
    val currentLaneHighlightEnabled by rememberUpdatedState(laneHighlightEnabled)
    val currentSnappedShapeIndex by rememberUpdatedState(snappedShapeIndex)
    val phoneSurfaceOwnerId = remember { System.nanoTime().coerceAtLeast(1L) }
    val visibilityGuardState = remember { com.example.navigation.VisibilityGuardState() }
    var lastPhoneViewport by remember { mutableStateOf<MapViewportMetrics?>(null) }
    var lastPhoneAnchorLowerThird by remember { mutableStateOf(true) }
    var lastPhoneAnchorLowerQuarter by remember { mutableStateOf(false) }
    var lastPhoneJunctionPivot by remember { mutableStateOf<LatLon?>(null) }
    var lastPhoneOutgoingPoint by remember { mutableStateOf<LatLon?>(null) }
    var lastFrameNanos by remember { mutableLongStateOf(0L) }

    val routeGeoJsonCache = remember { RouteGeoJsonCache(maxEntries = 24) }

    val mapView = remember {
        MapView(context).apply {
            onCreate(null)
        }
    }

    var mapLibreMap by remember { mutableStateOf<MapLibreMap?>(null) }
    var loadedStyle by remember { mutableStateOf<Style?>(null) }
    var laneLayersReady by remember { mutableStateOf(false) }
    var lastAppliedHeadingBearing by remember { mutableFloatStateOf(Float.NaN) }
    var isMapTilted by remember { mutableStateOf(false) }
    var isAtLaneOverlayZoom by remember { mutableStateOf(false) }
    var perfDegradationLevel by remember { mutableStateOf(0) }

    // Throttled heading state for the map (at most 10 Hz and only when heading changes > 2 deg)
    var throttledHeadingDegrees by remember { mutableFloatStateOf(CompassTracker.normalizeAngle(userHeadingDegrees)) }
    var lastHeadingUpdateMs by remember { mutableLongStateOf(0L) }
    var hasAppliedInitialHeading by remember { mutableStateOf(false) }

    LaunchedEffect(userHeadingDegrees) {
        val normalized = CompassTracker.normalizeAngle(userHeadingDegrees)
        val nowMs = SystemClock.elapsedRealtime()
        val delta = abs(CompassTracker.shortestAngleDelta(throttledHeadingDegrees, normalized))
        if (!hasAppliedInitialHeading ||
            (nowMs - lastHeadingUpdateMs >= COMPASS_MAP_MIN_INTERVAL_MS && delta > COMPASS_MAP_MIN_DELTA_DEG)
        ) {
            hasAppliedInitialHeading = true
            lastHeadingUpdateMs = nowMs
            throttledHeadingDegrees = normalized
        }
    }

    var isPhoneMapVisible by remember { mutableStateOf(true) }

    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> mapView.onStart()
                Lifecycle.Event.ON_RESUME -> {
                    isPhoneMapVisible = true
                    com.example.car.CarViewDiagnosticsStore.setPhoneMapVisible(true)
                    mapView.onResume()
                }
                Lifecycle.Event.ON_PAUSE -> {
                    isPhoneMapVisible = false
                    com.example.car.CarViewDiagnosticsStore.setPhoneMapVisible(false)
                    currentOnPhoneSurfaceInactive?.invoke(phoneSurfaceOwnerId)
                    mapView.onPause()
                }
                Lifecycle.Event.ON_STOP -> {
                    isPhoneMapVisible = false
                    com.example.car.CarViewDiagnosticsStore.setPhoneMapVisible(false)
                    currentOnPhoneSurfaceInactive?.invoke(phoneSurfaceOwnerId)
                    mapView.onStop()
                }
                Lifecycle.Event.ON_DESTROY -> {
                    isPhoneMapVisible = false
                    com.example.car.CarViewDiagnosticsStore.setPhoneMapVisible(false)
                    currentOnPhoneSurfaceInactive?.invoke(phoneSurfaceOwnerId)
                    mapView.onDestroy()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            isPhoneMapVisible = false
            com.example.car.CarViewDiagnosticsStore.setPhoneMapVisible(false)
            currentOnPhoneSurfaceInactive?.invoke(phoneSurfaceOwnerId)
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView.onPause()
            mapView.onStop()
            mapView.onDestroy()
        }
    }

    val effectiveMapDetails = remember(mapDetails, show3DBuildings) {
        mapDetails.copy(buildings3d = mapDetails.buildings3d && show3DBuildings)
    }
    val styleReloadTracker = remember { com.example.map.MapStyleReloadTracker() }
    val effectiveOnlineBasemap = useDevOnlineBasemap && com.example.data.online.ValidatedInternetGate.hasValidatedInternet(context)
    val styleReloadKey = remember(installedPmtiles, installedImageryPacks, isNightMode, displayMode, effectiveOnlineBasemap, packsChangedTick, language) {
        styleReloadTracker.buildKey(
            effectiveMode = displayMode,
            isNightMode = isNightMode,
            languageCode = language.code,
            installedPmtiles = installedPmtiles,
            installedImageryPacks = installedImageryPacks,
            useDevOnlineBasemap = effectiveOnlineBasemap,
            extraTick = packsChangedTick
        )
    }
    val styleJson = remember(styleReloadKey) {
        MapStyleBuilder.buildOfflineStyleJson(
            installedPmtiles = installedPmtiles,
            isNightMode = isNightMode,
            useDevOnlineBasemap = effectiveOnlineBasemap,
            language = language,
            displayMode = displayMode,
            installedImageryPacks = installedImageryPacks
        )
    }

    LaunchedEffect(mapLibreMap, styleReloadKey) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (!styleReloadTracker.shouldReload(styleReloadKey)) return@LaunchedEffect
        val preservedCamera = map.cameraPosition
        loadedStyle = null
        laneLayersReady = false
        map.setStyle(Style.Builder().fromJson(styleJson)) { style ->
            val layersOk = runCatching {
                com.example.map.VehicleMarkerBitmapFactory.registerAllVehicleMarkers(style, isNightMode)
                style.addImage(MapStyleBuilder.IMAGE_ROUTE_CHEVRON, createRouteChevronBitmap())
                style.addImage(MapStyleBuilder.IMAGE_HIGHWAY_SHIELD, createHighwayShieldBitmap(isNightMode))
                com.example.map.MapBitmapIcons.registerShieldsAndPoiIcons(style, isNightMode)
                style.addImage(MapStyleBuilder.IMAGE_SPEED_CAMERA, createSpeedCameraBitmap())
                style.addImage(MapStyleBuilder.IMAGE_RED_LIGHT_CAMERA, createRedLightCameraBitmap())
                createVectorDrawableBitmap(context, R.drawable.ic_traffic_light_map, 36, 54)?.let {
                    style.addImage(MapStyleBuilder.IMAGE_TRAFFIC_LIGHT, it)
                }
                com.example.map.MapExtraLayersHelper.registerExtraOverlayLayers(context, style)
                com.example.map.LaneMapLayerHelper.areLaneOverlayLayersReady(style)
            }.getOrDefault(false)
            com.example.map.NavigationFramePerfStore.applyReductionsToStyle(
                style = style,
                degradationLevel = perfDegradationLevel,
                displayMode = displayMode,
                details = effectiveMapDetails,
                isMapTilted = isMapTilted
            )
            if (preservedCamera.target != null) {
                runCatching { map.moveCamera(CameraUpdateFactory.newCameraPosition(preservedCamera)) }
            }
            com.example.map.MapDisplayDiagnosticsStore.recordPhoneReload(displayMode)
            laneLayersReady = layersOk
            loadedStyle = style
            com.example.diagnostics.GuidanceTraceStore.record(com.example.diagnostics.GuidanceSurface.PHONE_SCREEN, com.example.diagnostics.GuidanceTraceEventType.MAP_LAYER_READY, com.example.diagnostics.GuidanceTraceObservation.MEASURED_APP, detail = "laneLayersReady=$layersOk mode=${displayMode.name}")
        }
    }

    // 0. S4 MAP DETAILS VISIBILITY-ONLY ENGINE + C4 PROGRESSIVE FRAME PERF REDUCTIONS (zero style reloads)
    LaunchedEffect(loadedStyle, displayMode, effectiveMapDetails, isMapTilted, perfDegradationLevel) {
        com.example.map.NavigationFramePerfStore.applyReductionsToStyle(
            style = loadedStyle,
            degradationLevel = perfDegradationLevel,
            displayMode = displayMode,
            details = effectiveMapDetails,
            isMapTilted = isMapTilted
        )
    }

    // C4: Measure Choreographer frame time while actively navigating; progressively degrade if p95 > 33 ms for 10 s and restore when stable
    val isActivelyNavigating = activeNavRoute != null
    DisposableEffect(isActivelyNavigating) {
        if (!isActivelyNavigating) {
            perfDegradationLevel = 0
            com.example.map.NavigationFramePerfStore.markIdle()
            onDispose { }
        } else {
            val perfChoreographer = Choreographer.getInstance()
            val tracker = com.example.map.NavigationFramePerfTracker()
            var lastFrameNs = 0L
            var lastPublishMs = 0L
            val perfCallback = object : Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (lastFrameNs != 0L) {
                        val deltaMs = (frameTimeNanos - lastFrameNs) / 1_000_000.0
                        val nowMs = SystemClock.elapsedRealtime()
                        val snap = tracker.recordFrameDuration(deltaMs, nowMs)
                        if (snap.degradationLevel != perfDegradationLevel) {
                            perfDegradationLevel = snap.degradationLevel
                        }
                        if (nowMs - lastPublishMs >= 1_000L) {
                            lastPublishMs = nowMs
                            com.example.map.NavigationFramePerfStore.update(snap)
                        }
                    }
                    lastFrameNs = frameTimeNanos
                    perfChoreographer.postFrameCallback(this)
                }
            }
            perfChoreographer.postFrameCallback(perfCallback)
            onDispose {
                perfChoreographer.removeFrameCallback(perfCallback)
                com.example.map.NavigationFramePerfStore.markIdle()
            }
        }
    }

    // 1. ROUTE LINES EFFECT — runs when route candidates, selected index, active nav route, or progress changes.
    // Splits active navigation route into driven (gray) and remaining (highlighted + chevrons) segments off-thread.
    val routeSplitBucket = if (activeNavRoute != null) snappedShapeIndex else 0
    LaunchedEffect(loadedStyle, candidateRoutes, selectedRouteIndex, activeNavRoute, routeSplitBucket, laneOverlay, laneHighlightEnabled, laneLayersReady) {
        val style = loadedStyle ?: return@LaunchedEffect
        if (!style.isFullyLoaded) return@LaunchedEffect

        val emptyFc = RouteGeoJsonCache.EMPTY_FEATURE_COLLECTION
        val routeSources = MapStyleBuilder.ALL_ROUTE_SOURCES
        val routeColors = MapStyleBuilder.ALL_ROUTE_COLORS

        if (activeNavRoute != null && activeNavRoute.shape.size >= 2) {
            val shape = activeNavRoute.shape
            val splitIdx = routeSplitBucket.coerceIn(0, shape.lastIndex)
            val effectiveOverlay = com.example.map.RouteOverlaySplitter.resolveEffectiveOverlayForSplit(
                route = activeNavRoute,
                overlay = laneOverlay,
                isNavigating = true,
                laneHighlightEnabled = laneHighlightEnabled,
                laneLayersReady = laneLayersReady && com.example.map.LaneMapLayerHelper.areLaneOverlayLayersReady(style)
            )
            val (drivenFc, remainingFc, gapFc) = if (splitIdx <= 0 && effectiveOverlay == null) {
                Triple(
                    emptyFc,
                    routeGeoJsonCache.getOrBuildFeatureCollection(
                        route = activeNavRoute,
                        colorHex = MapStyleBuilder.ROUTE_COLOR_0
                    ),
                    emptyFc
                )
            } else {
                withContext(Dispatchers.Default) {
                    val driven = if (splitIdx >= 1) {
                        val drivenPts = ArrayList<Point>(splitIdx + 1)
                        for (i in 0..splitIdx) {
                            drivenPts.add(Point.fromLngLat(shape[i].lon, shape[i].lat))
                        }
                        FeatureCollection.fromFeature(Feature.fromGeometry(LineString.fromLngLats(drivenPts)))
                    } else {
                        emptyFc
                    }
                    val remainingSegments = com.example.map.RouteOverlaySplitter.splitRemainingRouteExcludingOverlay(
                        shape = shape,
                        snappedShapeIndex = splitIdx,
                        overlay = effectiveOverlay
                    )
                    val remFeatures = remainingSegments.mapNotNull { seg ->
                        if (seg.size < 2) return@mapNotNull null
                        val pts = seg.map { Point.fromLngLat(it.lon, it.lat) }
                        Feature.fromGeometry(LineString.fromLngLats(pts)).apply {
                            addStringProperty("mode", activeNavRoute.travelMode.code)
                            addStringProperty("color", MapStyleBuilder.ROUTE_COLOR_0)
                        }
                    }
                    val rem = if (remFeatures.isNotEmpty()) {
                        FeatureCollection.fromFeatures(remFeatures)
                    } else {
                        emptyFc
                    }
                    val gapPoints = com.example.map.RouteOverlaySplitter.extractOverlayGap(
                        shape = shape,
                        snappedShapeIndex = splitIdx,
                        overlay = effectiveOverlay
                    )
                    val gap = if (gapPoints.size >= 2) {
                        val pts = gapPoints.map { Point.fromLngLat(it.lon, it.lat) }
                        FeatureCollection.fromFeature(
                            Feature.fromGeometry(LineString.fromLngLats(pts)).apply {
                                addStringProperty("mode", activeNavRoute.travelMode.code)
                                addStringProperty("color", MapStyleBuilder.ROUTE_COLOR_0)
                            }
                        )
                    } else {
                        emptyFc
                    }
                    Triple(driven, rem, gap)
                }
            }
            if (!style.isFullyLoaded) return@LaunchedEffect
            runCatching {
                routeSources.forEach { src -> style.getSourceAs<GeoJsonSource>(src)?.setGeoJson(emptyFc) }
                style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_DRIVEN_ROUTE)?.setGeoJson(drivenFc)
                style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_PRIMARY_ROUTE)?.setGeoJson(remainingFc)
                style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_ROUTE_OVERLAY_GAP)?.setGeoJson(gapFc)
            }
        } else if (candidateRoutes.isNotEmpty()) {
            val safeSelectedIdx = selectedRouteIndex.coerceIn(0, candidateRoutes.lastIndex)

            // Pre-compute / fetch cached GeoJSON off the main thread for all up to 4 routes
            val unselectedFcs = ArrayList<FeatureCollection>(routeSources.size)
            for (idx in routeSources.indices) {
                val route = candidateRoutes.getOrNull(idx)
                val fc = if (route != null && idx != safeSelectedIdx && route.shape.size >= 2) {
                    routeGeoJsonCache.getOrBuildFeatureCollection(route = route, colorHex = null)
                } else {
                    emptyFc
                }
                unselectedFcs.add(fc)
            }

            val selectedRoute = candidateRoutes.getOrNull(safeSelectedIdx)
            val primaryFc = if (selectedRoute != null && selectedRoute.shape.size >= 2) {
                val selectedColor = routeColors.getOrElse(safeSelectedIdx) { MapStyleBuilder.ROUTE_COLOR_0 }
                routeGeoJsonCache.getOrBuildFeatureCollection(route = selectedRoute, colorHex = selectedColor)
            } else {
                emptyFc
            }

            if (!style.isFullyLoaded) return@LaunchedEffect
            runCatching {
                routeSources.forEachIndexed { idx, srcId ->
                    style.getSourceAs<GeoJsonSource>(srcId)?.setGeoJson(unselectedFcs[idx])
                }
                style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_DRIVEN_ROUTE)?.setGeoJson(emptyFc)
                style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_PRIMARY_ROUTE)?.setGeoJson(primaryFc)
                style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_ROUTE_OVERLAY_GAP)?.setGeoJson(emptyFc)
            }
        } else {
            runCatching {
                routeSources.forEach { src -> style.getSourceAs<GeoJsonSource>(src)?.setGeoJson(emptyFc) }
                style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_DRIVEN_ROUTE)?.setGeoJson(emptyFc)
                style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_PRIMARY_ROUTE)?.setGeoJson(emptyFc)
                style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_ROUTE_OVERLAY_GAP)?.setGeoJson(emptyFc)
            }
        }
    }

    // 2. DESTINATION PIN EFFECT — runs ONLY when selectedPlace changes
    LaunchedEffect(loadedStyle, selectedPlace) {
        val style = loadedStyle ?: return@LaunchedEffect
        if (!style.isFullyLoaded) return@LaunchedEffect

        val destFc = if (selectedPlace != null) {
            FeatureCollection.fromFeature(
                Feature.fromGeometry(Point.fromLngLat(selectedPlace.lon, selectedPlace.lat))
            )
        } else {
            RouteGeoJsonCache.EMPTY_FEATURE_COLLECTION
        }
        runCatching {
            style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_DESTINATION)?.setGeoJson(destFc)
        }
    }

    // 2b. ARRIVAL DESTINATION PULSE — 60 fps layer paint animation with zero style reloads
    LaunchedEffect(loadedStyle, hasArrived) {
        val style = loadedStyle ?: return@LaunchedEffect
        if (!style.isFullyLoaded) return@LaunchedEffect
        val pulseLayer = style.getLayer(MapStyleBuilder.LAYER_DESTINATION_PULSE) ?: return@LaunchedEffect
        if (!hasArrived) {
            runCatching {
                pulseLayer.setProperties(
                    PropertyFactory.circleRadius(0f),
                    PropertyFactory.circleOpacity(0f),
                    PropertyFactory.circleStrokeOpacity(0f)
                )
            }
            return@LaunchedEffect
        }
        repeat(3) {
            androidx.compose.animation.core.animate(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = androidx.compose.animation.core.tween(
                    durationMillis = 850,
                    easing = androidx.compose.animation.core.FastOutSlowInEasing
                )
            ) { t, _ ->
                if (!style.isFullyLoaded) return@animate
                val radius = 11f + 26f * t
                val alpha = (0.78f * (1f - t)).coerceIn(0f, 1f)
                runCatching {
                    pulseLayer.setProperties(
                        PropertyFactory.circleRadius(radius),
                        PropertyFactory.circleOpacity(alpha * 0.45f),
                        PropertyFactory.circleStrokeOpacity(alpha)
                    )
                }
            }
        }
        runCatching {
            pulseLayer.setProperties(
                PropertyFactory.circleRadius(0f),
                PropertyFactory.circleOpacity(0f),
                PropertyFactory.circleStrokeOpacity(0f)
            )
        }
    }

    // 3. USER REPORTS EFFECT — runs ONLY when userReports changes
    LaunchedEffect(loadedStyle, userReports) {
        val style = loadedStyle ?: return@LaunchedEffect
        if (!style.isFullyLoaded) return@LaunchedEffect

        val reportsFc = withContext(Dispatchers.Default) {
            FeatureCollection.fromFeatures(
                userReports.map { r ->
                    val rType = runCatching { ReportType.valueOf(r.type) }.getOrNull()
                    val colorHex = when (rType) {
                        ReportType.POLICE, ReportType.SPEED_TRAP -> "#2563EB"
                        ReportType.CRASH, ReportType.ROAD_CLOSURE -> "#E53935"
                        ReportType.CONSTRUCTION -> "#F97316"
                        else -> "#F59E0B"
                    }
                    Feature.fromGeometry(Point.fromLngLat(r.lon, r.lat)).apply {
                        addStringProperty("color", colorHex)
                        addStringProperty("type", r.type)
                    }
                }
            )
        }
        if (!style.isFullyLoaded) return@LaunchedEffect
        runCatching {
            style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_USER_REPORTS)?.setGeoJson(reportsFc)
        }
    }

    // 3B. SPEED CAMERAS & RED LIGHT CAMERAS EFFECT (rendered from zoom 13)
    LaunchedEffect(loadedStyle, cameras) {
        val style = loadedStyle ?: return@LaunchedEffect
        if (!style.isFullyLoaded) return@LaunchedEffect

        val camerasFc = withContext(Dispatchers.Default) {
            FeatureCollection.fromFeatures(
                cameras.map { cam ->
                    val iconName = if (cam.type.equals("red_light_camera", ignoreCase = true)) {
                        MapStyleBuilder.IMAGE_RED_LIGHT_CAMERA
                    } else {
                        MapStyleBuilder.IMAGE_SPEED_CAMERA
                    }
                    Feature.fromGeometry(Point.fromLngLat(cam.lon, cam.lat)).apply {
                        addStringProperty("icon", iconName)
                        addStringProperty("type", cam.type)
                    }
                }
            )
        }
        if (!style.isFullyLoaded) return@LaunchedEffect
        runCatching {
            style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_CAMERAS)?.setGeoJson(camerasFc)
        }
    }

    // 3C. TRAFFIC LIGHTS EFFECT (offline vector icon from zoom 15, merged within 15m)
    LaunchedEffect(loadedStyle, trafficLights) {
        val style = loadedStyle ?: return@LaunchedEffect
        if (!style.isFullyLoaded) return@LaunchedEffect

        val lightsFc = withContext(Dispatchers.Default) {
            if (trafficLights.isEmpty()) {
                RouteGeoJsonCache.EMPTY_FEATURE_COLLECTION
            } else {
                FeatureCollection.fromFeatures(
                    trafficLights.map { sig ->
                        Feature.fromGeometry(Point.fromLngLat(sig.lon, sig.lat))
                    }
                )
            }
        }
        if (!style.isFullyLoaded) return@LaunchedEffect
        runCatching {
            style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_TRAFFIC_LIGHTS)?.setGeoJson(lightsFc)
        }
    }

    // 3D. SPEED BUMPS (zoom 15+), STOP SIGNS (zoom 16+) & PARKED CAR BLUE "P" MARKER
    LaunchedEffect(loadedStyle, speedBumps) {
        val style = loadedStyle ?: return@LaunchedEffect
        com.example.map.MapExtraLayersHelper.updateSpeedBumps(style, speedBumps)
    }
    LaunchedEffect(loadedStyle, stopSigns) {
        val style = loadedStyle ?: return@LaunchedEffect
        com.example.map.MapExtraLayersHelper.updateStopSigns(style, stopSigns)
    }
    LaunchedEffect(loadedStyle, parkedCarLocation) {
        val style = loadedStyle ?: return@LaunchedEffect
        com.example.map.MapExtraLayersHelper.updateParkedCar(style, parkedCarLocation)
    }
    LaunchedEffect(loadedStyle, maneuverArrow, enlargedManeuverArrow, isAtLaneOverlayZoom, laneHighlightEnabled, laneOverlay) {
        val style = loadedStyle ?: return@LaunchedEffect
        val laneAligned = maneuverArrow?.laneAlignedVariant
        val arrowToDraw = if (isAtLaneOverlayZoom && laneHighlightEnabled && laneOverlay != null && laneAligned != null) laneAligned else maneuverArrow
        com.example.map.MapExtraLayersHelper.updateManeuverArrow(style, arrowToDraw, enlargedManeuverArrow)
    }
    LaunchedEffect(loadedStyle, laneOverlay, laneHighlightEnabled, laneHighlightColorHex, laneConfidence, isNightMode) {
        val style = loadedStyle ?: return@LaunchedEffect
        val overlayToDraw = if (laneHighlightEnabled && activeNavRoute != null) laneOverlay else null
        com.example.map.LaneMapLayerHelper.updateLaneOverlay(style, overlayToDraw, laneHighlightColorHex, laneConfidence, isNightMode)
    }
    LaunchedEffect(loadedStyle, destinationParkingSpots) {
        val style = loadedStyle ?: return@LaunchedEffect
        com.example.map.ParkingOverlayLayerHelper.updateDestinationParkingIcons(style, destinationParkingSpots)
    }
    LaunchedEffect(loadedStyle, viewportRoadAlerts) {
        com.example.map.MapDetailsLayerController.updateRoadAlertsOverlay(loadedStyle, viewportRoadAlerts)
    }
    LaunchedEffect(loadedStyle, outdoorOverlayVisible, outdoorOverlayFeatures, activeNavRoute) {
        val style = loadedStyle ?: return@LaunchedEffect
        val show = com.example.map.OutdoorOverlayLayerHelper.shouldShowOverlay(
            overlayEnabled = outdoorOverlayVisible,
            isActiveGuidance = activeNavRoute != null,
            hasInstalledPack = outdoorOverlayFeatures.isNotEmpty()
        )
        com.example.map.OutdoorOverlayLayerHelper.updateOutdoorOverlay(style, show, outdoorOverlayFeatures)
    }
    LaunchedEffect(loadedStyle, topoDetailVisible, topoDetailContours, isNightMode, distanceUnit) {
        val style = loadedStyle ?: return@LaunchedEffect
        val show = com.example.map.TopoOverlayLayerHelper.shouldShowTopo(
            topoEnabled = topoDetailVisible,
            hasInstalledPack = topoDetailContours.isNotEmpty(),
            coversViewport = topoDetailContours.isNotEmpty()
        )
        com.example.map.TopoOverlayLayerHelper.updateTopoOverlay(style, show, topoDetailContours, isNightMode, distanceUnit)
    }
    LaunchedEffect(loadedStyle, buildingsDetailVisible, buildingsDetailRecords, activeNavRoute, isNightMode, lowGpuFallback) {
        val style = loadedStyle ?: return@LaunchedEffect
        val mode = com.example.map.BuildingsDetailOverlayLayerHelper.resolveRenderMode(
            enabled = buildingsDetailVisible,
            hasPack = buildingsDetailRecords.isNotEmpty(),
            coversViewport = buildingsDetailRecords.isNotEmpty(),
            isActiveGuidance = activeNavRoute != null,
            lowGpuFallback = lowGpuFallback
        )
        com.example.map.BuildingsDetailOverlayLayerHelper.updateBuildingsDetailOverlay(style, mode, buildingsDetailRecords, isNightMode)
    }
    LaunchedEffect(loadedStyle, activeManeuverReference, countedTrafficSignals, distanceToManeuverMeters, activeNavRoute) {
        val style = loadedStyle ?: return@LaunchedEffect
        com.example.map.RouteReferenceMapLayerHelper.updateReferenceOverlays(
            style = style,
            distanceToManeuverMeters = if (activeNavRoute != null) distanceToManeuverMeters else Double.MAX_VALUE,
            reference = if (activeNavRoute != null) activeManeuverReference else null,
            countedSignals = if (activeNavRoute != null) countedTrafficSignals else emptyList()
        )
    }
    LaunchedEffect(loadedStyle, displayMode, terrainSummits) {
        val style = loadedStyle ?: return@LaunchedEffect
        if (!style.isFullyLoaded || displayMode != com.example.map.MapDisplayMode.TERRAIN) return@LaunchedEffect
        val fc = withContext(Dispatchers.Default) {
            if (terrainSummits.isEmpty()) RouteGeoJsonCache.EMPTY_FEATURE_COLLECTION
            else FeatureCollection.fromFeatures(terrainSummits.map { s ->
                Feature.fromGeometry(Point.fromLngLat(s.lon, s.lat)).apply { addStringProperty("name", s.name) }
            })
        }
        runCatching { style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_TERRAIN_SUMMITS)?.setGeoJson(fc) }
    }

    val displayLoc = displayPose?.let { LatLon(it.lat, it.lon) } ?: snappedNavLocation ?: gpsFix?.let { LatLon(it.lat, it.lon) }
    val accuracyMeters = gpsFix?.accuracyMeters?.toDouble() ?: 0.0

    LaunchedEffect(loadedStyle, displayLoc, accuracyMeters) {
        val style = loadedStyle ?: return@LaunchedEffect
        if (!style.isFullyLoaded) return@LaunchedEffect

        val accuracyFc = if (displayLoc != null && accuracyMeters > 0.0) {
            val circle = buildAccuracyCirclePolygon(
                centerLat = displayLoc.lat,
                centerLon = displayLoc.lon,
                radiusMeters = accuracyMeters.coerceIn(5.0, 1000.0)
            )
            FeatureCollection.fromFeature(Feature.fromGeometry(circle))
        } else {
            RouteGeoJsonCache.EMPTY_FEATURE_COLLECTION
        }
        runCatching {
            style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_GPS_ACCURACY)?.setGeoJson(accuracyFc)
        }
    }

    val syncAnimator = remember { SynchronizedFollowAnimator() }
    val laneShiftController = remember { com.example.map.LaneDisplayShiftController() }
    val choreographer = remember { Choreographer.getInstance() }
    var isFrameLoopPosted by remember { mutableStateOf(false) }

    fun applyPuckPose(style: Style?, lat: Double, lon: Double, bearingDeg: Float) {
        if (style == null || !style.isFullyLoaded) return
        val iconId = com.example.map.VehicleMarkerBitmapFactory.resolveIconId(
            style = currentPositionMarkerStyle,
            isPoorGps = currentIsGpsPoor
        )
        val haloHex = if (currentIsGpsPoor) "#94A3B8" else "#38BDF8"
        val feat = Feature.fromGeometry(Point.fromLngLat(lon, lat)).apply {
            addNumberProperty("bearing", bearingDeg)
            addStringProperty("icon", iconId)
            addStringProperty("haloColor", haloHex)
        }
        runCatching {
            style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_GPS_PUCK)?.setGeoJson(FeatureCollection.fromFeature(feat))
        }
        com.example.navigation.CarSyncDiagnosticsStore.recordPhoneDrawnPose(lat, lon)
    }

    fun applySynchronizedPose(pose: SynchronizedMapPose, nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        val activeOverlay = if (currentLaneHighlightEnabled && currentActiveRoute != null) currentLaneOverlay else null
        val sink = mapLibreMap?.let { com.example.navigation.MapLibreCameraFrameSink(it) }
        val mapVisibleNow = isPhoneMapVisible && mapView.isShown && mapView.width > 0 && mapView.height > 0
        val rec = com.example.navigation.CameraFramePipeline.processFrame(
            nowMs = nowMs,
            animator = syncAnimator,
            laneShiftController = laneShiftController,
            guardState = visibilityGuardState,
            route = currentActiveRoute,
            activeLaneOverlay = activeOverlay,
            snappedShapeIndex = currentSnappedShapeIndex,
            laneMinZoom = com.example.map.LaneDisplayShiftController.MIN_VISIBLE_ZOOM,
            viewport = lastPhoneViewport,
            markerStyle = currentPositionMarkerStyle,
            isNightMode = currentIsNightMode,
            isFollowing = currentIsCameraFollowing,
            isManualPanActive = !currentIsCameraFollowing,
            anchorLowerThird = lastPhoneAnchorLowerThird,
            anchorLowerQuarter = lastPhoneAnchorLowerQuarter,
            isCar = false,
            sink = sink,
            onDrawMarker = { lat, lon, brg -> applyPuckPose(loadedStyle, lat, lon, brg) },
            preSampledPose = pose,
            recordDiagnostics = mapVisibleNow,
            displayVisible = mapVisibleNow
        ) ?: return false
        val overlayZoomNow = rec.finalCamera.zoom >= com.example.map.LaneDisplayShiftController.MIN_VISIBLE_ZOOM
        if (overlayZoomNow != isAtLaneOverlayZoom) isAtLaneOverlayZoom = overlayZoomNow
        val map = mapLibreMap
        val vp = lastPhoneViewport
        if (map != null && vp != null && vp.isValid && rec.cameraWasApplied) {
            com.example.navigation.DebugProjectionVerifier.maybeVerify(
                map = map, vehicleLoc = LatLon(rec.drawMarkerLat, rec.drawMarkerLon),
                bearingDeg = rec.markerBearingDeg.toDouble(), viewport = vp, isCar = false, nowMs = nowMs,
                junctionPivot = lastPhoneJunctionPivot, outgoingRoadPoint = lastPhoneOutgoingPoint
            )
        }
        return rec.isAnimatingLaneFade
    }

    val frameCallback = remember {
        object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                isFrameLoopPosted = false
                if (lastFrameNanos > 0L) {
                    val intervalMs = (frameTimeNanos - lastFrameNanos) / 1_000_000f
                    com.example.car.CarViewDiagnosticsStore.recordFrameTiming(isCar = false, frameIntervalMs = intervalMs)
                }
                lastFrameNanos = frameTimeNanos
                val nowMs = SystemClock.uptimeMillis()
                val pose = syncAnimator.sample(nowMs) ?: return
                val fadeActive = applySynchronizedPose(pose, nowMs)
                if (!syncAnimator.isAnimationFinishedAt(nowMs) || fadeActive) {
                    isFrameLoopPosted = true
                    choreographer.postFrameCallback(this)
                } else {
                    lastFrameNanos = 0L
                }
            }
        }
    }

    fun ensureSyncFrameLoopRunning() {
        val nowMs = SystemClock.uptimeMillis()
        val fadeActive = syncAnimator.sample(nowMs)?.let { applySynchronizedPose(it, nowMs) } ?: false
        if ((!syncAnimator.isAnimationFinishedAt(nowMs) || fadeActive) && !isFrameLoopPosted) {
            isFrameLoopPosted = true
            choreographer.postFrameCallback(frameCallback)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            choreographer.removeFrameCallback(frameCallback)
            isFrameLoopPosted = false
            lastFrameNanos = 0L
            syncAnimator.reset()
            laneShiftController.reset()
            visibilityGuardState.reset()
        }
    }

    LaunchedEffect(loadedStyle, laneOverlay, laneHighlightEnabled, activeNavRoute) {
        if (syncAnimator.hasPose()) {
            ensureSyncFrameLoopRunning()
        }
    }

    val effectiveMarkerBearing = displayPose?.bearingDeg ?: navVehicleBearing ?: throttledHeadingDegrees
    LaunchedEffect(loadedStyle, displayLoc, effectiveMarkerBearing, positionMarkerStyle, isGpsPoor, isCameraFollowing, activeNavRoute, cameraCommand) {
        val style = loadedStyle ?: return@LaunchedEffect
        if (!style.isFullyLoaded) return@LaunchedEffect
        if (displayLoc == null) {
            runCatching { style.getSourceAs<GeoJsonSource>(MapStyleBuilder.SOURCE_GPS_PUCK)?.setGeoJson(RouteGeoJsonCache.EMPTY_FEATURE_COLLECTION) }
            return@LaunchedEffect
        }
        if (displayPose?.isHeadingOnly == true && activeNavRoute == null && syncAnimator.hasPose()) return@LaunchedEffect
        val cmdMatchesMarker = cameraCommand != null &&
            kotlin.math.abs(cameraCommand.vehicleLat - displayLoc.lat) < 1e-6 &&
            kotlin.math.abs(cameraCommand.vehicleLon - displayLoc.lon) < 1e-6 &&
            abs(CompassTracker.shortestAngleDelta(cameraCommand.vehicleBearing.toFloat(), effectiveMarkerBearing)) < 1.5f
        if (activeNavRoute == null || !isCameraFollowing || !syncAnimator.hasPose() || !cmdMatchesMarker) {
            val fixTs = displayPose?.poseElapsedMs ?: gpsFix?.elapsedRealtimeMs ?: 0L
            syncAnimator.onMarkerOnlyUpdate(
                nowMs = SystemClock.uptimeMillis(), fixTimestampMs = fixTs,
                markerLat = displayLoc.lat, markerLon = displayLoc.lon, markerBearing = effectiveMarkerBearing,
                durationMs = if (activeNavRoute != null) 180 else 0, forceSnap = activeNavRoute == null
            )
            ensureSyncFrameLoopRunning()
        }
    }

    var lastCanceledGeneration by remember { mutableStateOf(cameraGeneration) }
    LaunchedEffect(mapLibreMap, isCameraFollowing) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (!isCameraFollowing) {
            syncAnimator.pauseCameraFollow()
            runCatching { map.cancelTransitions() }
        }
    }
    LaunchedEffect(mapLibreMap, cameraGeneration) {
        val map = mapLibreMap ?: return@LaunchedEffect
        if (cameraGeneration > lastCanceledGeneration) {
            lastCanceledGeneration = cameraGeneration
            syncAnimator.pauseCameraFollow()
            runCatching { map.cancelTransitions() }
        }
    }

    LaunchedEffect(mapLibreMap, cameraCommand, viewportTopInsetPx, viewportBottomInsetPx, viewportLeftInsetPx, viewportRightInsetPx) {
        val map = mapLibreMap ?: return@LaunchedEffect
        val cmd = cameraCommand ?: return@LaunchedEffect
        if (cmd.cancelPendingAnimation) {
            syncAnimator.pauseCameraFollow()
            visibilityGuardState.reset()
            runCatching { map.cancelTransitions() }
            return@LaunchedEffect
        }
        if (!cmd.isValidFor(
                activeRouteId = activeNavRoute?.id,
                isCameraFollowing = isCameraFollowing,
                minValidGeneration = cameraGeneration
            )
        ) {
            return@LaunchedEffect
        }
        runCatching { map.cancelTransitions() }
        lastAppliedHeadingBearing = cmd.bearing.toFloat()

        val pixelRatio = mapView.pixelRatio.takeIf { it > 0f }
            ?: context.resources.displayMetrics.density.coerceAtLeast(1f)
        val viewport = MapViewportMetrics(
            widthPx = mapView.width,
            heightPx = mapView.height,
            insetLeftPx = viewportLeftInsetPx,
            insetTopPx = viewportTopInsetPx,
            insetRightPx = viewportRightInsetPx,
            insetBottomPx = viewportBottomInsetPx,
            density = pixelRatio
        )
        val nowElapsedMs = SystemClock.elapsedRealtime()
        if (viewport.isValid && viewport != lastPhoneViewport) {
            lastPhoneViewport = viewport
            com.example.car.CarViewDiagnosticsStore.updatePhoneViewport(
                widthPx = viewport.widthPx, heightPx = viewport.heightPx,
                usableWidthPx = viewport.usableWidth.toInt(), usableHeightPx = viewport.usableHeight.toInt(),
                pixelRatio = viewport.density
            )
            com.example.navigation.PhoneViewportMetricsHelper.toPhoneViewportSnapshot(viewport, nowElapsedMs)?.let { snap ->
                currentOnPhoneViewportMeasured?.invoke(
                    snap.copy(isLiveSurfaceActive = true, surfaceOwnerId = phoneSurfaceOwnerId)
                )
            }
        }
        val vehicleLoc = LatLon(cmd.vehicleLat, cmd.vehicleLon)
        val desiredTarget = LatLon(cmd.lat, cmd.lon)
        val junctionPivot = if (cmd.junctionPivotLat != null && cmd.junctionPivotLon != null) {
            LatLon(cmd.junctionPivotLat, cmd.junctionPivotLon)
        } else null
        lastPhoneJunctionPivot = junctionPivot
        lastPhoneAnchorLowerThird = cmd.anchorLowerThird
        lastPhoneAnchorLowerQuarter = cmd.anchorLowerQuarter
        val relRotDeg = CompassTracker.shortestAngleDelta(cmd.bearing.toFloat(), cmd.vehicleBearing.toFloat())
        val markerBounds = com.example.navigation.MarkerScreenBounds.forStyle(
            markerStyle = currentPositionMarkerStyle,
            pixelRatio = viewport.density,
            relativeRotationDeg = relRotDeg,
            zoom = cmd.zoom,
            isNightMode = isNightMode
        )
        val realFixElapsedMs = displayPose?.fixElapsedMs?.takeIf { it > 0L } ?: gpsFix?.elapsedRealtimeMs ?: 0L
        val realGpsAgeMs = com.example.navigation.PredictiveTurnFocusFraming.resolveGpsAgeMs(
            fixElapsedMs = realFixElapsedMs, nowElapsedMs = nowElapsedMs, isSimulated = displayPose?.isSimulated == true
        )
        val realGpsAccuracyM = displayPose?.gpsAccuracyMeters?.takeIf { it.isFinite() && it > 0f }
            ?: gpsFix?.accuracyMeters?.takeIf { it.isFinite() && it > 0f }
            ?: Float.NaN

        val finalTarget: LatLon
        val finalZoom: Double
        val finalTilt: Double
        val finalPadding: DoubleArray
        if (cmd.isFocusCommand && viewport.isValid) {
            val activeManeuver = activeNavRoute?.maneuvers?.firstOrNull { it.index == cmd.maneuverIndex }
            val predictive = com.example.navigation.PredictiveTurnFocusFraming.computePredictiveFocusFraming(
                request = com.example.navigation.PredictiveTurnFocusRequest(
                    route = activeNavRoute,
                    maneuver = activeManeuver,
                    vehicleLoc = vehicleLoc,
                    snappedShapeIndex = snappedShapeIndex,
                    speedMps = displayPose?.speedMps ?: gpsFix?.speedMps ?: 0f,
                    bearingDeg = cmd.bearing,
                    remainingMeters = distanceToManeuverMeters,
                    stage = if (turnFocusStage != com.example.navigation.TurnFocusStage.NONE) turnFocusStage else com.example.navigation.TurnFocusStage.LANE_LEVEL,
                    baseZoom = cmd.zoom,
                    tiltDeg = cmd.tilt,
                    animDurationMs = cmd.animationDurationMs,
                    useEaseOut = cmd.isTransitionAnim,
                    viewport = viewport,
                    markerBounds = markerBounds,
                    isFollowing = true,
                    isCar = false,
                    gpsAgeMs = realGpsAgeMs,
                    gpsAccuracyMeters = realGpsAccuracyM,
                    nowMs = nowElapsedMs
                ),
                guardState = visibilityGuardState,
                recordDiagnostics = true
            )
            lastPhoneOutgoingPoint = predictive.outgoingRoadPoint
            finalTarget = predictive.guardedCamera.target
            finalZoom = predictive.guardedCamera.zoom
            finalTilt = predictive.guardedCamera.tilt
            finalPadding = predictive.guardedCamera.padding
        } else if (viewport.isValid) {
            lastPhoneOutgoingPoint = null
            val basePad = NavigationViewportFraming.computeSafeCameraPadding(
                viewport = viewport,
                anchorLowerThird = cmd.anchorLowerThird,
                anchorLowerQuarter = cmd.anchorLowerQuarter
            )
            val guarded = com.example.navigation.VehicleVisibilityGuard.evaluateAndCorrect(
                renderedVehicleLoc = vehicleLoc,
                desiredCameraTarget = desiredTarget,
                desiredZoom = cmd.zoom,
                desiredTilt = cmd.tilt,
                bearingDeg = cmd.bearing,
                desiredPadding = basePad,
                viewport = viewport,
                bounds = markerBounds,
                isFollowing = true,
                anchorLowerThird = cmd.anchorLowerThird,
                anchorLowerQuarter = cmd.anchorLowerQuarter,
                state = visibilityGuardState,
                nowMs = nowElapsedMs,
                isCar = false,
                recordDiagnostics = true
            )
            finalTarget = guarded.target
            finalZoom = guarded.zoom
            finalTilt = guarded.tilt
            finalPadding = guarded.padding
        } else {
            lastPhoneOutgoingPoint = null
            val fallbackTop = when {
                cmd.anchorLowerQuarter && mapView.height > 0 -> mapView.height * 0.36
                cmd.anchorLowerThird && mapView.height > 0 -> mapView.height * 0.28
                else -> 0.0
            }
            finalTarget = desiredTarget
            finalZoom = cmd.zoom
            finalTilt = cmd.tilt
            finalPadding = doubleArrayOf(0.0, fallbackTop, 0.0, 0.0)
        }

        val visibleFwd = if (viewport.isValid) {
            NavigationViewportFraming.computeVisibleForwardDistanceMeters(
                vehicleLoc, finalTarget.lat, finalTarget.lon, finalZoom, finalTilt, cmd.bearing,
                finalPadding, viewport, route = activeNavRoute, snappedShapeIndex = snappedShapeIndex
            )
        } else Double.NaN
        val anchorFrac = when {
            cmd.anchorLowerQuarter -> 0.70
            cmd.anchorLowerThird -> 0.64
            else -> 0.50
        }
        com.example.car.CarViewDiagnosticsStore.updatePhoneCamera(
            zoom = finalZoom, tilt = finalTilt, bearing = cmd.bearing,
            visibleForwardMeters = visibleFwd, turnFocusStage = turnFocusStage.name,
            laneOverlayVisible = com.example.map.LaneVisibilityPolicy.isLaneOverlayVisibleAtZoom(finalZoom, com.example.map.LaneVisibilityPolicy.DEFAULT_MIN_ZOOM),
            laneEffectiveMinZoom = com.example.map.LaneVisibilityPolicy.DEFAULT_MIN_ZOOM
        )
        currentOnPhoneCameraPolicyUpdated?.invoke(
            com.example.car.PhoneCameraPolicySnapshot(
                zoom = finalZoom, tilt = finalTilt, bearing = cmd.bearing,
                isHeadingUp = isHeadingUpMode, is3DView = is3DView, isNavigating = activeNavRoute != null,
                turnFocusActive = cmd.isFocusCommand, turnFocusStage = turnFocusStage,
                anchorFraction = anchorFrac, visibleForwardMeters = visibleFwd, timestampMs = nowElapsedMs,
                cameraLat = finalTarget.lat, cameraLon = finalTarget.lon,
                padLeft = finalPadding.getOrElse(0) { 0.0 }, padTop = finalPadding.getOrElse(1) { 0.0 },
                padRight = finalPadding.getOrElse(2) { 0.0 }, padBottom = finalPadding.getOrElse(3) { 0.0 },
                viewport = if (viewport.isValid) viewport else null,
                vehicleLat = vehicleLoc.lat, vehicleLon = vehicleLoc.lon,
                snappedShapeIndex = snappedShapeIndex, routeId = activeNavRoute?.id,
                maneuverIndex = cmd.maneuverIndex, isFollowing = isCameraFollowing,
                isManualExploration = !isCameraFollowing, isLiveSurfaceActive = true,
                surfaceOwnerId = phoneSurfaceOwnerId, cameraGeneration = cameraGeneration
            )
        )

        val currentCam = map.cameraPosition
        val snapFar = cmd.isRecenterOrSnap && currentCam.target != null &&
            SynchronizedFollowAnimator.needsCameraSnapOnRecenter(
                currentCam.target!!.latitude, currentCam.target!!.longitude, finalTarget.lat, finalTarget.lon
            )
        syncAnimator.resumeCameraFollow()
        syncAnimator.onNavigationTargetUpdate(
            nowMs = SystemClock.uptimeMillis(),
            fixTimestampMs = cmd.fixTimestampMs,
            markerLat = vehicleLoc.lat,
            markerLon = vehicleLoc.lon,
            markerBearing = cmd.vehicleBearing.toFloat(),
            camLat = finalTarget.lat,
            camLon = finalTarget.lon,
            camZoom = finalZoom,
            camTilt = finalTilt,
            camBearing = cmd.bearing,
            padding = finalPadding,
            durationMs = if (snapFar) 0 else cmd.animationDurationMs,
            isFollowingCamera = true,
            forceSnap = cmd.animationDurationMs <= 0 || snapFar,
            useEaseOut = cmd.isTransitionAnim
        )
        ensureSyncFrameLoopRunning()
    }

    // F1: Free-drive heading-only DisplayPose rotates marker (and camera if heading-up) together over 150 ms.
    LaunchedEffect(mapLibreMap, loadedStyle, displayPose?.seq, isHeadingUpMode, isCameraFollowing, activeNavRoute, selectedPlace) {
        val pose = displayPose ?: return@LaunchedEffect
        if (!pose.isHeadingOnly || activeNavRoute != null) return@LaunchedEffect
        val map = mapLibreMap
        val rotateCam = map != null && isHeadingUpMode && isCameraFollowing && selectedPlace == null
        val camPos = if (rotateCam) map.cameraPosition else null
        if (rotateCam) { runCatching { map.cancelTransitions() }; syncAnimator.resumeCameraFollow(); lastAppliedHeadingBearing = pose.bearingDeg }
        if (syncAnimator.onHeadingOnlyUpdate(
                nowMs = SystemClock.uptimeMillis(), markerBearing = pose.bearingDeg,
                camBearing = if (rotateCam) pose.bearingDeg.toDouble() else null,
                durationMs = com.example.navigation.FreeDriveHeadingPosePolicy.HEADING_ONLY_ANIM_MS,
                seedCamLat = camPos?.target?.latitude, seedCamLon = camPos?.target?.longitude,
                seedCamZoom = camPos?.zoom, seedCamTilt = camPos?.tilt, seedCamBearing = camPos?.bearing, seedPadding = camPos?.padding
            )
        ) {
            ensureSyncFrameLoopRunning()
        }
    }

    AndroidView(
        factory = {
            mapView.apply {
                getMapAsync { map ->
                    map.uiSettings.isAttributionEnabled = false
                    map.uiSettings.isLogoEnabled = false
                    // Disable built-in compass so our custom Compose Compass Button handles North-Up / Heading-Up
                    map.uiSettings.isCompassEnabled = false
                    map.cameraPosition = CameraPosition.Builder()
                        .target(LatLng(RahYabViewModel.EUGENE_OR_LAT, RahYabViewModel.EUGENE_OR_LON))
                        .zoom(11.5)
                        .build()
                    map.addOnCameraMoveListener {
                        val cam = map.cameraPosition
                        currentOnMapBearingChanged(cam.bearing.toFloat())
                        cam.target?.let { t -> currentOnMapViewportChanged?.invoke(t.latitude, t.longitude, cam.zoom) }
                        val tiltedNow = cam.tilt > 5.0
                        if (tiltedNow != isMapTilted) {
                            isMapTilted = tiltedNow
                        }
                        val overlayZoomNow = cam.zoom >= com.example.map.LaneDisplayShiftController.MIN_VISIBLE_ZOOM
                        if (overlayZoomNow != isAtLaneOverlayZoom) {
                            isAtLaneOverlayZoom = overlayZoomNow
                        }
                        val hasOverlay = currentLaneHighlightEnabled && currentActiveRoute != null && currentLaneOverlay != null
                        if (laneShiftController.onZoomObserved(cam.zoom, hasOverlay) && syncAnimator.hasPose()) {
                            ensureSyncFrameLoopRunning()
                        }
                    }

                    // Long press anywhere on the map to drop a pin -> Directions
                    map.addOnMapLongClickListener { latLng ->
                        if (currentActiveRoute == null) {
                            currentOnMapLongClick(latLng.latitude, latLng.longitude)
                            true
                        } else {
                            false
                        }
                    }

                    // Tap a candidate route line directly on the map to select it, or reveal decluttered buttons
                    map.addOnMapClickListener { latLng ->
                        currentOnMapTapped()
                        val routes = currentCandidates
                        if (currentActiveRoute == null && routes.size > 1) {
                            var bestRouteIdx = -1
                            var bestDistMeters = 900.0
                            routes.take(MapStyleBuilder.ALL_ROUTE_SOURCES.size).forEachIndexed { idx, route ->
                                if (route.shape.isEmpty()) return@forEachIndexed
                                val step = (route.shape.size / 120).coerceAtLeast(1)
                                for (i in route.shape.indices step step) {
                                    val pt = route.shape[i]
                                    val d = OfflinePlaceSearchEngine.haversineMeters(
                                        latLng.latitude, latLng.longitude, pt.lat, pt.lon
                                    )
                                    if (d < bestDistMeters) {
                                        bestDistMeters = d
                                        bestRouteIdx = idx
                                    }
                                }
                            }
                            if (bestRouteIdx in routes.indices) {
                                currentOnRouteTapped(bestRouteIdx)
                                return@addOnMapClickListener true
                            }
                        }
                        false
                    }

                    // Detect ANY user finger pan, pinch-zoom, rotate, or tilt in any mode -> cancel transition & pause follow
                    map.addOnCameraMoveStartedListener { reason ->
                        if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                            syncAnimator.pauseCameraFollow()
                            runCatching { map.cancelTransitions() }
                            currentOnUserMovedMap()
                        }
                    }
                    map.addOnMoveListener(object : MapLibreMap.OnMoveListener {
                        override fun onMoveBegin(detector: MoveGestureDetector) {
                            syncAnimator.pauseCameraFollow()
                            runCatching { map.cancelTransitions() }
                            currentOnUserMovedMap()
                        }
                        override fun onMove(detector: MoveGestureDetector) {}
                        override fun onMoveEnd(detector: MoveGestureDetector) {}
                    })

                    mapLibreMap = map
                }
            }
        },
        modifier = modifier
    )
}

private fun buildAccuracyCirclePolygon(
    centerLat: Double,
    centerLon: Double,
    radiusMeters: Double,
    steps: Int = 48
): Polygon {
    val earthRadiusMeters = com.example.navigation.GeoMath.EARTH_RADIUS_METERS
    val latRad = Math.toRadians(centerLat)
    val dLatDeg = Math.toDegrees(radiusMeters / earthRadiusMeters)
    val cosLat = cos(latRad).coerceAtLeast(0.01)
    val dLonDeg = dLatDeg / cosLat

    val ring = ArrayList<Point>(steps + 1)
    for (i in 0..steps) {
        val angle = 2.0 * PI * i / steps
        val ptLat = (centerLat + dLatDeg * sin(angle)).coerceIn(-85.0, 85.0)
        val ptLon = centerLon + dLonDeg * cos(angle)
        ring.add(Point.fromLngLat(ptLon, ptLat))
    }
    return Polygon.fromLngLats(listOf(ring))
}

private fun createUserArrowBitmap(isPoorGps: Boolean = false): Bitmap {
    val size = 112
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    val cx = size / 2f
    val cy = size / 2f

    // 1. Soft multi-ring drop shadow beneath the 3D navigation arrow
    val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = AndroidColor.argb(65, 15, 23, 42)
    }
    val shadowPath = Path().apply {
        moveTo(cx, 16f)
        lineTo(cx + 31f, size - 16f)
        lineTo(cx, cy + 19f)
        lineTo(cx - 31f, size - 16f)
        close()
    }
    canvas.drawPath(shadowPath, shadowPaint)

    val outerShadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = AndroidColor.argb(30, 15, 23, 42)
    }
    canvas.drawCircle(cx, cy + 6f, 34f, outerShadow)

    // 2. Left bright facet and right deeper shaded facet for a modern 3D-beveled arrow look
    val leftWingColor = if (isPoorGps) AndroidColor.parseColor("#94A3B8") else AndroidColor.parseColor("#38BDF8")
    val rightWingColor = if (isPoorGps) AndroidColor.parseColor("#64748B") else AndroidColor.parseColor("#0284C7")
    val outlineColor = if (isPoorGps) AndroidColor.parseColor("#E2E8F0") else AndroidColor.WHITE

    val leftFacet = Path().apply {
        moveTo(cx, 10f)
        lineTo(cx, cy + 14f)
        lineTo(cx - 29f, size - 21f)
        close()
    }
    val rightFacet = Path().apply {
        moveTo(cx, 10f)
        lineTo(cx + 29f, size - 21f)
        lineTo(cx, cy + 14f)
        close()
    }
    val fullArrow = Path().apply {
        moveTo(cx, 10f)
        lineTo(cx + 29f, size - 21f)
        lineTo(cx, cy + 14f)
        lineTo(cx - 29f, size - 21f)
        close()
    }

    canvas.drawPath(leftFacet, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = leftWingColor
    })
    canvas.drawPath(rightFacet, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = rightWingColor
    })
    // Subtle center spine highlight
    canvas.drawLine(cx, 14f, cx, cy + 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2.2f
        color = AndroidColor.argb(140, 255, 255, 255)
    })
    // Crisp white 3D rim border
    canvas.drawPath(fullArrow, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5.5f
        strokeJoin = Paint.Join.ROUND
        color = outlineColor
    })
    return bmp
}

private fun createUserCarBitmap(isPoorGps: Boolean = false): Bitmap {
    val size = 112
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    val cx = size / 2f
    val cy = size / 2f

    // Soft drop shadow
    canvas.drawRoundRect(
        RectF(cx - 25f, 16f, cx + 25f, size - 10f),
        20f, 20f,
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.argb(72, 15, 23, 42) }
    )

    val bodyMain = if (isPoorGps) AndroidColor.parseColor("#64748B") else AndroidColor.parseColor("#0284C7")
    val bodyRoof = if (isPoorGps) AndroidColor.parseColor("#94A3B8") else AndroidColor.parseColor("#38BDF8")
    val glassColor = AndroidColor.parseColor("#0F172A")

    // Main car body (top-down facing north)
    val bodyRect = RectF(cx - 22f, 12f, cx + 22f, size - 16f)
    canvas.drawRoundRect(bodyRect, 16f, 16f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bodyMain })
    canvas.drawRoundRect(bodyRect, 16f, 16f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = AndroidColor.WHITE
    })

    // Front windshield
    val frontGlass = Path().apply {
        moveTo(cx - 14f, 34f)
        lineTo(cx + 14f, 34f)
        lineTo(cx + 16f, 48f)
        lineTo(cx - 16f, 48f)
        close()
    }
    canvas.drawPath(frontGlass, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = glassColor })

    // Roof panel
    canvas.drawRoundRect(
        RectF(cx - 14f, 49f, cx + 14f, 74f),
        6f, 6f,
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bodyRoof }
    )

    // Rear window
    canvas.drawRoundRect(
        RectF(cx - 12f, 75f, cx + 12f, 84f),
        4f, 4f,
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = glassColor }
    )

    // Headlights (warm white) & taillights (red)
    val headlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.parseColor("#FEF08A") }
    canvas.drawRoundRect(RectF(cx - 17f, 14f, cx - 7f, 20f), 3f, 3f, headlightPaint)
    canvas.drawRoundRect(RectF(cx + 7f, 14f, cx + 17f, 20f), 3f, 3f, headlightPaint)

    val taillightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.parseColor("#EF4444") }
    canvas.drawRoundRect(RectF(cx - 16f, size - 22f, cx - 7f, size - 17f), 2.5f, 2.5f, taillightPaint)
    canvas.drawRoundRect(RectF(cx + 7f, size - 22f, cx + 16f, size - 17f), 2.5f, 2.5f, taillightPaint)

    return bmp
}

private fun createRouteChevronBitmap(): Bitmap {
    // Points right (+X) so MapLibre's symbol-placement: "line" aligns it with travel direction
    val size = 28
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    val path = Path().apply {
        moveTo(8f, 6f)
        lineTo(20f, size / 2f)
        lineTo(8f, size - 6f)
    }
    canvas.drawPath(
        path,
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4.2f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = AndroidColor.argb(225, 255, 255, 255)
        }
    )
    return bmp
}

private fun createHighwayShieldBitmap(isNightMode: Boolean): Bitmap {
    val width = 64
    val height = 36
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    val rect = RectF(2f, 2f, width - 2f, height - 2f)

    val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = if (isNightMode) AndroidColor.parseColor("#1D4ED8") else AndroidColor.parseColor("#1E40AF")
    }
    val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = AndroidColor.WHITE
    }

    canvas.drawRoundRect(rect, 9f, 9f, fillPaint)
    canvas.drawRoundRect(rect, 9f, 9f, borderPaint)
    return bmp
}

private fun createSpeedCameraBitmap(): Bitmap {
    val size = 64
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    val cx = size / 2f
    val cy = size / 2f

    // Red circular badge with crisp white border
    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = AndroidColor.parseColor("#DC2626")
    }
    val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = AndroidColor.WHITE
    }
    canvas.drawCircle(cx, cy, 26f, bgPaint)
    canvas.drawCircle(cx, cy, 26f, borderPaint)

    // Camera silhouette in white
    val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = AndroidColor.WHITE
    }
    canvas.drawRoundRect(RectF(17f, 23f, 47f, 44f), 5f, 5f, whitePaint)
    canvas.drawRoundRect(RectF(24f, 18f, 36f, 24f), 3f, 3f, whitePaint)

    // Camera lens ring
    val lensPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = AndroidColor.parseColor("#DC2626")
    }
    canvas.drawCircle(cx, 33.5f, 7.5f, lensPaint)
    canvas.drawCircle(cx, 33.5f, 3.8f, whitePaint)
    return bmp
}

private fun createRedLightCameraBitmap(): Bitmap {
    val size = 64
    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    val cx = size / 2f
    val cy = size / 2f

    // Dark slate circular badge with amber-red border
    val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = AndroidColor.parseColor("#1E293B")
    }
    val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = AndroidColor.parseColor("#EF4444")
    }
    canvas.drawCircle(cx, cy, 26f, bgPaint)
    canvas.drawCircle(cx, cy, 26f, borderPaint)

    // Traffic signal housing
    val housingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = AndroidColor.parseColor("#0F172A")
    }
    canvas.drawRoundRect(RectF(23f, 12f, 41f, 52f), 5f, 5f, housingPaint)

    val redLight = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.parseColor("#EF4444") }
    val amberLight = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.parseColor("#F59E0B") }
    val greenLight = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = AndroidColor.parseColor("#22C55E") }
    canvas.drawCircle(cx, 20f, 5.2f, redLight)
    canvas.drawCircle(cx, 32f, 4.6f, amberLight)
    canvas.drawCircle(cx, 44f, 4.6f, greenLight)
    return bmp
}

private fun createVectorDrawableBitmap(
    context: android.content.Context,
    drawableResId: Int,
    widthPx: Int,
    heightPx: Int
): Bitmap? {
    val drawable = ContextCompat.getDrawable(context, drawableResId) ?: return null
    val bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    drawable.setBounds(0, 0, widthPx, heightPx)
    drawable.draw(canvas)
    return bmp
}

package com.example.car

import android.app.Presentation
import android.content.Context
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.car.app.AppManager
import androidx.car.app.CarContext
import androidx.car.app.SurfaceCallback
import androidx.car.app.SurfaceContainer
import com.example.RahYabApplication
import com.example.data.preferences.UserSettings
import com.example.i18n.stringsFor
import com.example.map.MapStyleBuilder
import com.example.navigation.CameraFollowController
import com.example.navigation.DisplayPose
import com.example.navigation.LatLon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import kotlin.math.ln

/**
 * AA3 / S6: Renders RahYab's offline MapLibre PMTiles vector map onto the Android Auto navigation
 * surface via a VirtualDisplay + Presentation hosting a MapLibre [MapView].
 *
 * Delegates vehicle puck & camera following strictly to [CarPoseFollower], driven solely by
 * `hub.stateStore.displayPose` (`distinctUntilChanged` by `seq`).
 */
class CarMapSurfaceRenderer(
    private val carContext: CarContext,
    private val app: RahYabApplication,
    private val sessionGen: Long = 0L,
    private val onFirstMapFrame: (() -> Unit)? = null
) : SurfaceCallback {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val poseFollower = CarPoseFollower()
    private var choreographer: Choreographer? = null
    private var isFrameLoopPosted: Boolean = false
    private var scope: CoroutineScope? = null

    private var virtualDisplay: VirtualDisplay? = null; private var presentation: Presentation? = null
    private var mapView: MapView? = null; private var mapLibreMap: MapLibreMap? = null
    private var loadedStyle: Style? = null; private var speedOverlay: CarSpeedOverlayView? = null
    private var activeSurface: android.view.Surface? = null; private var pendingSurfaceContainer: SurfaceContainer? = null
    @Volatile private var released: Boolean = false; @Volatile private var firstTemplateRendered: Boolean = false
    private var activeSurfaceGen: Long = 0L; private var firstFrameNotified: Boolean = false

    private var surfaceWidth: Int = 0; private var surfaceHeight: Int = 0; private var surfacePixelRatio: Float = 1f
    private val viewportTracker = CarViewportTracker()
    private var lastFrameNanos: Long = 0L; private var loadedStyleGeneration: Long = 0L
    private var lastAppliedLaneStyleGen: Long = -1L; private var lastAppliedLaneMinZoom: Float = Float.NaN
    private var isDarkMode: Boolean = carContext.isDarkMode
    private var currentSettings: UserSettings = UserSettings()
    private val carModeHelper = CarMapModeHelper(); private val detailsVisibility = CarMapDetailsVisibilityHelper()
    private var packOverlayCacheInitialized = false
    private val packOverlayCache by lazy(LazyThreadSafetyMode.NONE) { packOverlayCacheInitialized = true; CarPackOverlayCache.forPackManager(app.packManager) }
    private var lastCarEffectiveMode: com.example.map.MapDisplayMode = com.example.map.MapDisplayMode.CITY; private var activeLaneOverlay: com.example.map.LaneOverlayData? = null
    private var lastOverlayZoomVisible: Boolean = false; private var laneLayersReady: Boolean = false

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            isFrameLoopPosted = false
            if (lastFrameNanos > 0L) {
                val intervalMs = (frameTimeNanos - lastFrameNanos) / 1_000_000f
                CarViewDiagnosticsStore.recordFrameTiming(isCar = true, frameIntervalMs = intervalMs)
                detailsVisibility.onFrameIntervalMs(intervalMs.toDouble(), SystemClock.uptimeMillis(), loadedStyle, lastCarEffectiveMode, currentSettings.effectiveCarMapDetails, mapLibreMap?.cameraPosition?.tilt ?: 0.0, loadedStyleGeneration)
            }
            lastFrameNanos = frameTimeNanos
            val nowMs = SystemClock.uptimeMillis()
            val pose = poseFollower.syncAnimator.sample(nowMs) ?: return
            val fadeActive = poseFollower.applySynchronizedPose(
                pose, app.navigationHub.navigationState.value, activeLaneOverlay,
                loadedStyle, mapLibreMap, currentSettings.positionMarkerStyle, nowMs, isNightMode = isDarkMode
            )
            if (!poseFollower.syncAnimator.isAnimationFinishedAt(nowMs) || fadeActive) {
                isFrameLoopPosted = true
                choreographer?.postFrameCallback(this)
            } else {
                lastFrameNanos = 0L
            }
        }
    }

    private val autoRecenterRunnable = Runnable {
        if (app.navigationHub.navigationState.value.turnFocusActive && poseFollower.userPannedDuringFocus) return@Runnable
        poseFollower.isFollowing = true
        applyLatestPose(forceImmediate = true)
    }

    fun attachToHost() {
        if (released) return
        firstTemplateRendered = true
        runCatching { carContext.getCarService(AppManager::class.java).setSurfaceCallback(this) }
        pendingSurfaceContainer?.let { pending -> pendingSurfaceContainer = null; enqueueBuildSurface(pending) }
    }

    fun onDarkModeChanged(darkMode: Boolean) { if (isDarkMode != darkMode) { isDarkMode = darkMode; mainHandler.post { reloadMapStyleIfNeeded(force = true); refreshSpeedOverlay() } } }
    fun zoomIn() = mainHandler.post { pauseFollowWithTimer(); mapLibreMap?.let { it.animateCamera(CameraUpdateFactory.zoomTo((it.cameraPosition.zoom + 1.0).coerceAtMost(19.0)), 250) } }
    fun zoomOut() = mainHandler.post { pauseFollowWithTimer(); mapLibreMap?.let { it.animateCamera(CameraUpdateFactory.zoomTo((it.cameraPosition.zoom - 1.0).coerceAtLeast(4.0)), 250) } }
    fun recenter() = mainHandler.post { mainHandler.removeCallbacks(autoRecenterRunnable); poseFollower.resumeFollow(); applyLatestPose(forceImmediate = true); com.example.diagnostics.GuidanceTraceStore.record(com.example.diagnostics.GuidanceSurface.ANDROID_AUTO_APP_SURFACE, com.example.diagnostics.GuidanceTraceEventType.CAMERA_MOTION, com.example.diagnostics.GuidanceTraceObservation.MEASURED_APP, detail = "recenter") }

    override fun onSurfaceAvailable(surfaceContainer: SurfaceContainer) {
        val surface = surfaceContainer.surface ?: return
        val w = surfaceContainer.width; val h = surfaceContainer.height; val dpi = surfaceContainer.dpi.coerceAtLeast(120)
        if (w <= 0 || h <= 0 || released) return
        CarSessionAttemptLog.recordSurfaceAvailable(app, w, h, dpi)
        if (!firstTemplateRendered) { pendingSurfaceContainer = surfaceContainer; return }
        enqueueBuildSurface(surfaceContainer)
    }

    private fun enqueueBuildSurface(surfaceContainer: SurfaceContainer) {
        val gen = CarSessionLifecycleGuard.beginSurface()
        activeSurfaceGen = gen; pendingSurfaceContainer = surfaceContainer
        mainHandler.post {
            if (!isGenValid(gen)) return@post
            CarSessionLifecycleGuard.awaitVirtualDisplayClearThenRun(
                isStillValid = { isGenValid(gen) },
                onReadyOnMain = { buildSurfaceInternal(surfaceContainer, gen) }
            )
        }
    }

    private fun isGenValid(gen: Long): Boolean = !released && CarSessionLifecycleGuard.isSurfaceValid(gen, sessionGen)

    private fun buildSurfaceInternal(surfaceContainer: SurfaceContainer, gen: Long) {
        if (!isGenValid(gen)) return
        val surface = surfaceContainer.surface ?: return
        val w = surfaceContainer.width; val h = surfaceContainer.height; val dpi = surfaceContainer.dpi.coerceAtLeast(120)
        if (w <= 0 || h <= 0) return
        pendingSurfaceContainer = null; firstFrameNotified = false
        tearDownSurface()
        if (!isGenValid(gen)) return
        app.ensureMapLibreInitialized()
        surfaceWidth = w; surfaceHeight = h; surfacePixelRatio = maxOf(1.0f, surfaceContainer.dpi.toFloat() / 160f)
        viewportTracker.onSurfaceAvailable(w, h, surfacePixelRatio)
        viewportTracker.updateOverlayContext(isNavigating = app.navigationHub.navigationState.value.isNavigating, isRtlLayout = currentSettings.language == com.example.i18n.AppLanguage.PERSIAN)
        publishCarViewportDiagnostics()
        choreographer = Choreographer.getInstance()
        val dm = carContext.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val vd = dm.createVirtualDisplay("RahYabCarMap", w, h, dpi, surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)
        activeSurface = surface; virtualDisplay = vd
        CarSessionLifecycleGuard.onSurfaceAcquired(surface); CarSessionLifecycleGuard.onVirtualDisplayAcquired(vd)
        CarSessionLifecycleGuard.registerActiveDisplayReleaser { if (Looper.myLooper() == Looper.getMainLooper()) tearDownSurface() else mainHandler.post { tearDownSurface() } }
        val pres = Presentation(carContext, vd.display); val root = FrameLayout(carContext)
        CarScreenDiagnosticsStore.onSurfaceAvailable(w, h, dpi, surfacePixelRatio)
        val mv = MapView(pres.context, MapLibreMapOptions.createFromAttributes(pres.context).textureMode(true).pixelRatio(surfacePixelRatio)).apply { onCreate(null); onStart(); onResume() }
        val overlay = CarSpeedOverlayView(carContext)
        root.addView(mv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        pres.setContentView(root); pres.show()
        presentation = pres; mapView = mv; speedOverlay = overlay
        CarSessionLifecycleGuard.onPresentationAcquired(pres); CarSessionLifecycleGuard.onMapViewAcquired(mv)
        mv.getMapAsync { map ->
            if (!isGenValid(gen)) return@getMapAsync
            mapLibreMap = map; map.uiSettings.isAttributionEnabled = false; map.uiSettings.isLogoEnabled = false; map.uiSettings.isCompassEnabled = false
            val ref = app.navigationHub.getCurrentReferenceLocation()
            map.cameraPosition = CameraPosition.Builder().target(LatLng(ref.lat, ref.lon)).zoom(14.5).build()
            map.addOnCameraMoveListener {
                val z = map.cameraPosition.zoom; detailsVisibility.applyIfNeeded(loadedStyle, lastCarEffectiveMode, currentSettings.effectiveCarMapDetails, map.cameraPosition.tilt, loadedStyleGeneration)
                val laneMin = poseFollower.effectiveLaneMinZoom.toDouble(); val zVis = z >= laneMin
                if (zVis != lastOverlayZoomVisible) { lastOverlayZoomVisible = zVis; updatePositionAndRoutes(updatePuck = false); com.example.diagnostics.GuidanceTraceStore.record(com.example.diagnostics.GuidanceSurface.ANDROID_AUTO_APP_SURFACE, com.example.diagnostics.GuidanceTraceEventType.PROJECTED_LANE_VISIBILITY, com.example.diagnostics.GuidanceTraceObservation.MEASURED_APP, detail = "visible=$zVis zoom=${String.format(java.util.Locale.US, "%.2f", z)} minZ=${String.format(java.util.Locale.US, "%.2f", laneMin)}") }
                if (poseFollower.laneShiftController.onZoomObserved(z, activeLaneOverlay != null, laneMin) && poseFollower.syncAnimator.hasPose()) ensureFrameLoopRunning()
            }
            mv.addOnDidFinishRenderingFrameListener(object : MapView.OnDidFinishRenderingFrameListener {
                override fun onDidFinishRenderingFrame(fully: Boolean, frameEncodingTime: Double, frameRenderingTime: Double) {
                    if (!isGenValid(gen)) { runCatching { mv.removeOnDidFinishRenderingFrameListener(this) }; return }
                    if (!firstFrameNotified) {
                        firstFrameNotified = true; runCatching { mv.removeOnDidFinishRenderingFrameListener(this) }
                        CarSessionAttemptLog.recordFirstMapFrame(app); onFirstMapFrame?.invoke(); com.example.diagnostics.GuidanceTraceStore.record(com.example.diagnostics.GuidanceSurface.ANDROID_AUTO_APP_SURFACE, com.example.diagnostics.GuidanceTraceEventType.FIRST_RENDERED_FRAME, com.example.diagnostics.GuidanceTraceObservation.MEASURED_APP, detail = "frameEncodedMs=${String.format(java.util.Locale.US, "%.1f", frameEncodingTime)} frameRenderMs=${String.format(java.util.Locale.US, "%.1f", frameRenderingTime)} compositor=unmeasured")
                    }
                }
            })
            reloadMapStyleIfNeeded(force = true); startObservers()
        }
    }

    override fun onVisibleAreaChanged(visibleArea: Rect) { mainHandler.post { val c = viewportTracker.onVisibleAreaChanged(IntRectBounds(visibleArea.left, visibleArea.top, visibleArea.right, visibleArea.bottom)); CarScreenDiagnosticsStore.onVisibleAreaChanged(Rect(visibleArea)); speedOverlay?.updateVisibleArea(Rect(visibleArea)); publishCarViewportDiagnostics(); if (c && poseFollower.isFollowing) applyLatestPose(forceImmediate = true) } }
    override fun onStableAreaChanged(stableArea: Rect) { mainHandler.post { val c = viewportTracker.onStableAreaChanged(IntRectBounds(stableArea.left, stableArea.top, stableArea.right, stableArea.bottom)); CarScreenDiagnosticsStore.onStableAreaChanged(Rect(stableArea)); publishCarViewportDiagnostics(); if (c && poseFollower.isFollowing) applyLatestPose(forceImmediate = true) } }
    override fun onScroll(distanceX: Float, distanceY: Float) { mainHandler.post { pauseFollowWithTimer(); mapLibreMap?.scrollBy(-distanceX, -distanceY, 0L) } }
    override fun onFling(velocityX: Float, velocityY: Float) { mainHandler.post { pauseFollowWithTimer(); mapLibreMap?.scrollBy((velocityX * 0.12f).coerceIn(-260f, 260f), (velocityY * 0.12f).coerceIn(-260f, 260f), 260L) } }
    override fun onScale(focusX: Float, focusY: Float, scaleFactor: Float) {
        if (scaleFactor <= 0f || !scaleFactor.isFinite()) return
        mainHandler.post { pauseFollowWithTimer(); val map = mapLibreMap ?: return@post; map.moveCamera(CameraUpdateFactory.zoomTo((map.cameraPosition.zoom + ln(scaleFactor.toDouble()) / ln(2.0)).coerceIn(4.0, 19.0))) }
    }

    override fun onSurfaceDestroyed(surfaceContainer: SurfaceContainer) {
        pendingSurfaceContainer = null; CarSessionLifecycleGuard.invalidateSurfaces()
        if (Looper.myLooper() == Looper.getMainLooper()) tearDownSurface() else mainHandler.post { tearDownSurface() }
    }
    fun release() {
        released = true; pendingSurfaceContainer = null; CarSessionLifecycleGuard.invalidateSurfaces()
        if (Looper.myLooper() == Looper.getMainLooper()) tearDownSurface() else mainHandler.post { tearDownSurface() }
    }

    private fun pauseFollowWithTimer() {
        poseFollower.pauseFollow(mapLibreMap, app.navigationHub.navigationState.value.turnFocusActive)
        mainHandler.removeCallbacks(autoRecenterRunnable)
        mainHandler.postDelayed(autoRecenterRunnable, CameraFollowController.AUTO_RECENTER_DELAY_MS)
        com.example.diagnostics.GuidanceTraceStore.record(com.example.diagnostics.GuidanceSurface.ANDROID_AUTO_APP_SURFACE, com.example.diagnostics.GuidanceTraceEventType.CAMERA_MOTION, com.example.diagnostics.GuidanceTraceObservation.MEASURED_APP, detail = "manual_pan_follow_paused")
    }

    private fun ensureFrameLoopRunning() {
        val nowMs = SystemClock.uptimeMillis()
        val fadeActive = poseFollower.syncAnimator.sample(nowMs)?.let {
            poseFollower.applySynchronizedPose(
                it, app.navigationHub.navigationState.value, activeLaneOverlay,
                loadedStyle, mapLibreMap, currentSettings.positionMarkerStyle, nowMs, isNightMode = isDarkMode
            )
        } ?: false
        if ((!poseFollower.syncAnimator.isAnimationFinishedAt(nowMs) || fadeActive) && !isFrameLoopPosted) {
            isFrameLoopPosted = true
            choreographer?.postFrameCallback(frameCallback)
        }
    }

    private fun startObservers() {
        scope?.cancel()
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = s
        val hub = app.navigationHub

        s.launch {
            app.preferencesRepository.settingsFlow.collectLatest { settings ->
                val cameraChanged = settings.carMapView != currentSettings.carMapView || settings.is3DView != currentSettings.is3DView
                currentSettings = settings
                viewportTracker.updateOverlayContext(isRtlLayout = settings.language == com.example.i18n.AppLanguage.PERSIAN)
                reloadMapStyleIfNeeded(force = false)
                detailsVisibility.applyIfNeeded(loadedStyle, lastCarEffectiveMode, settings.effectiveCarMapDetails, mapLibreMap?.cameraPosition?.tilt ?: 0.0, loadedStyleGeneration, force = true)
                syncLaneLayerMinZoom()
                updatePositionAndRoutes(updatePuck = false); updateExtraLayers(); refreshSpeedOverlay()
                if (cameraChanged && poseFollower.isFollowing) applyLatestPose(forceImmediate = true)
            }
        }
        s.launch {
            combine(app.packManager.packsChangedTick, app.imageryPackManager.imageryChangedTick, app.preferencesRepository.settingsFlow) { p, i, set ->
                CarPackOverlayKey(p, i, set.language, set.devOnlineOregonMode)
            }.distinctUntilChanged().collectLatest { key ->
                if (packOverlayCache.refreshIfNeeded(key)) {
                    reloadMapStyleIfNeeded(force = false)
                    refreshSpeedOverlay()
                }
            }
        }
        s.launch {
            combine(app.packManager.packsChangedTick, app.imageryPackManager.imageryChangedTick) { a, b -> a to b }
                .collectLatest { reloadMapStyleIfNeeded(force = true) }
        }
        s.launch {
            combine(hub.stateStore.phoneViewportSnapshot, hub.stateStore.isHeadingUpMode) { vp, hu -> vp to hu }
                .distinctUntilChanged().collectLatest {
                    if (currentSettings.carMapView == CarMapView.MATCH_PHONE) {
                        syncLaneLayerMinZoom()
                        if (poseFollower.isFollowing) applyLatestPose(forceImmediate = true)
                    }
                }
        }
        // S6/B3: Car camera & puck follow ONLY shared `displayPose`; heading-only poses skip speed overlay refresh.
        s.launch {
            hub.stateStore.displayPose
                .distinctUntilChanged { a, b -> a?.seq == b?.seq }
                .collect { pose ->
                    if (pose == null) return@collect
                    val reqMode = currentSettings.effectiveCarMapDisplayMode
                    if ((reqMode == com.example.map.MapDisplayMode.SATELLITE || reqMode == com.example.map.MapDisplayMode.TERRAIN) &&
                        poseFollower.styleThrottle.shouldCheck(pose.lat, pose.lon, SystemClock.elapsedRealtime())
                    ) {
                        reloadMapStyleIfNeeded(force = false, explicitCenter = LatLon(pose.lat, pose.lon))
                    }
                    applyDisplayPose(pose, forceImmediate = false)
                    if (packOverlayCache.shouldRefreshOverlayForPose(pose)) refreshSpeedOverlay()
                }
        }
        // S6: Navigation state updates routes, lanes, overlay, and triggers 1 camera refresh on route/reroute/focus transitions.
        s.launch {
            hub.navigationState.collectLatest { nav ->
                val vpChanged = viewportTracker.updateOverlayContext(isNavigating = nav.isNavigating)
                if (vpChanged) publishCarViewportDiagnostics()
                val needsOneCameraUpdate = poseFollower.onNavigationStateChanged(nav, mapLibreMap)
                updatePositionAndRoutes(updatePuck = false)
                refreshSpeedOverlay()
                if ((needsOneCameraUpdate || vpChanged) && poseFollower.isFollowing && !nav.isRerouting) {
                    applyLatestPose(forceImmediate = true)
                }
            }
        }
        s.launch { combine(hub.candidateRoutes, hub.selectedRouteIndex, hub.selectedPlace) { _, _, _ -> Unit }.collectLatest { updatePositionAndRoutes(updatePuck = !poseFollower.syncAnimator.hasPose()) } }
        s.launch { combine(hub.visibleCameras, hub.visibleTrafficLights, hub.visibleSpeedBumps, hub.visibleStopSigns) { _, _, _, _ -> Unit }.collectLatest { updateExtraLayers() } }
    }

    private fun publishCarViewportDiagnostics() {
        val res = viewportTracker.currentResolution()
        CarViewDiagnosticsStore.updateCarViewport(
            widthPx = res.viewport.widthPx, heightPx = res.viewport.heightPx,
            usableWidthPx = res.viewport.usableWidth.toInt(), usableHeightPx = res.viewport.usableHeight.toInt(),
            pixelRatio = res.viewport.density, stableArea = res.stableSummary,
            visibleArea = res.visibleSummary, fallbackSource = res.fallbackSource
        )
    }

    private fun syncLaneLayerMinZoom() {
        val style = loadedStyle ?: return
        val res = viewportTracker.currentResolution()
        val phoneVp = CarMatchPhoneCameraPolicy.resolvePhoneViewport(
            app.navigationHub.stateStore.phoneViewportSnapshot.value,
            currentSettings.lastValidPhoneViewport,
            SystemClock.elapsedRealtime()
        )
        val nextMin = com.example.map.LaneVisibilityPolicy.computeEffectiveMinZoom(
            isCar = true, carMapView = currentSettings.carMapView,
            carUsableHeightDp = res.viewport.usableHeightDp, phoneUsableHeightDp = phoneVp.usableHeightDp
        )
        val thresholdChanged = !lastAppliedLaneMinZoom.isFinite() || kotlin.math.abs(nextMin - lastAppliedLaneMinZoom) > 0.01f
        val styleChanged = loadedStyleGeneration != lastAppliedLaneStyleGen
        if (thresholdChanged || styleChanged) {
            lastAppliedLaneMinZoom = nextMin
            lastAppliedLaneStyleGen = loadedStyleGeneration
            com.example.map.LaneVisibilityPolicy.applyEffectiveMinZoomToStyle(style, nextMin, currentSettings.carMapView, res.viewport.usableHeightDp, phoneVp.usableHeightDp, surfacePixelRatio)
        }
    }

    private fun applyLatestPose(forceImmediate: Boolean) {
        val pose = app.navigationHub.stateStore.displayPose.value ?: return
        applyDisplayPose(pose, forceImmediate)
    }

    private fun applyDisplayPose(pose: DisplayPose, forceImmediate: Boolean) {
        val res = viewportTracker.currentResolution()
        val area = Rect(
            res.viewport.usableLeft.toInt(), res.viewport.usableTop.toInt(),
            res.viewport.usableRight.toInt(), res.viewport.usableBottom.toInt()
        )
        val hubStore = app.navigationHub.stateStore
        val accepted = poseFollower.onDisplayPose(
            pose = pose, nav = app.navigationHub.navigationState.value, settings = currentSettings,
            map = mapLibreMap, surfaceWidth = surfaceWidth, surfaceHeight = surfaceHeight,
            area = area, surfacePixelRatio = surfacePixelRatio,
            simMultiplier = hubStore.simulationSpeedMultiplier.value, force = forceImmediate,
            explicitViewport = res.viewport, livePhoneViewport = hubStore.phoneViewportSnapshot.value,
            livePhonePolicy = hubStore.phoneCameraPolicy.value, isHeadingUpMode = hubStore.isHeadingUpMode.value,
            isNightMode = isDarkMode
        )
        syncLaneLayerMinZoom()
        if (accepted) ensureFrameLoopRunning()
    }

    private fun reloadMapStyleIfNeeded(force: Boolean, explicitCenter: LatLon? = null) {
        val map = mapLibreMap ?: return
        val center = explicitCenter ?: map.cameraPosition.target?.let { LatLon(it.latitude, it.longitude) } ?: app.navigationHub.getCurrentReferenceLocation()
        val cachedPacks = packOverlayCache.current
        // P9: Never run synchronous pack disk scans on the main thread; rely on off-thread CarPackOverlayCache
        val pmtiles = cachedPacks.installedPmtiles
        val imagery = app.imageryPackManager.installedImageryPacks.value
        val resolved = carModeHelper.evaluate(currentSettings, center.lat, center.lon, imagery)
        lastCarEffectiveMode = resolved.effectiveMode; carModeHelper.maybeShowToast(carContext, resolved, currentSettings.language)
        val useOnlineBasemap = currentSettings.devOnlineOregonMode && com.example.data.online.ValidatedInternetGate.hasValidatedInternet(app)
        if (!carModeHelper.shouldReloadStyle(resolved.effectiveMode, isDarkMode, currentSettings.language.code, pmtiles, imagery, useOnlineBasemap, force)) return
        val styleJson = MapStyleBuilder.buildOfflineStyleJson(
            installedPmtiles = pmtiles, isNightMode = isDarkMode, useDevOnlineBasemap = useOnlineBasemap,
            language = currentSettings.language, styleProfile = MapStyleBuilder.StyleProfile.CAR, displayMode = resolved.effectiveMode, installedImageryPacks = imagery
        )
        loadedStyle = null; laneLayersReady = false
        val styleGen = activeSurfaceGen
        map.setStyle(Style.Builder().fromJson(styleJson)) { style ->
            if (!isGenValid(styleGen)) return@setStyle
            laneLayersReady = CarMapStyleHelper.registerAllCarStyleImages(carContext, style, isDarkMode)
            loadedStyleGeneration++; loadedStyle = style; syncLaneLayerMinZoom()
            detailsVisibility.applyIfNeeded(style, resolved.effectiveMode, currentSettings.effectiveCarMapDetails, map.cameraPosition.tilt, loadedStyleGeneration, force = true)
            com.example.map.MapDisplayDiagnosticsStore.recordCarReload(resolved.effectiveMode)
            com.example.diagnostics.GuidanceTraceStore.record(com.example.diagnostics.GuidanceSurface.ANDROID_AUTO_APP_SURFACE, com.example.diagnostics.GuidanceTraceEventType.MAP_LAYER_READY, com.example.diagnostics.GuidanceTraceObservation.MEASURED_APP, detail = "laneLayersReady=$laneLayersReady styleGen=$loadedStyleGeneration mode=${resolved.effectiveMode.name}")
            updatePositionAndRoutes(updatePuck = true); updateExtraLayers(); applyLatestPose(forceImmediate = true); ensureFrameLoopRunning()
        }
    }

    private fun updatePositionAndRoutes(updatePuck: Boolean = true) {
        activeLaneOverlay = CarMapStyleHelper.updatePositionAndRoutes(
            app, loadedStyle, currentSettings.laneHighlightOnMapEnabled, currentSettings.laneHighlightColor.hex,
            updatePuck = updatePuck, isNightMode = isDarkMode, laneLayersReady = laneLayersReady,
            currentZoom = mapLibreMap?.cameraPosition?.zoom ?: 0.0, positionMarkerStyle = currentSettings.positionMarkerStyle,
            laneMinZoom = poseFollower.effectiveLaneMinZoom.toDouble(), showVehicleInRecommendedLane = currentSettings.showVehicleInRecommendedLane
        )
    }

    private fun updateExtraLayers() = CarMapStyleHelper.updateExtraLayers(app, loadedStyle, currentSettings.showTrafficLights, currentSettings.showStopSignsOnMap)

    private fun refreshSpeedOverlay() {
        val overlay = speedOverlay ?: return
        com.example.navigation.CarSyncDiagnosticsStore.recordSpeedOverlayRefresh()
        val packState = packOverlayCache.current
        val nav = app.navigationHub.navigationState.value; val pose = app.navigationHub.stateStore.displayPose.value
        val speedMps = pose?.speedMps ?: if (nav.isNavigating) nav.currentSpeedMps else (app.locationTracker.currentFix.value?.speedMps ?: 0f)
        overlay.updateState(
            noPackMsg = packState.noPackMsg, showSpeed = packState.hasPacks && (nav.isNavigating || pose != null || app.locationTracker.currentFix.value != null),
            currentSpeedMps = speedMps, currentLimitMph = nav.currentSpeedLimitMph, overspeed = nav.isOverspeed,
            unit = currentSettings.distanceUnit, lang = currentSettings.language, darkMode = isDarkMode,
            toleranceMph = currentSettings.speedWarningThresholdMph, limitSource = nav.speedLimitSource,
            upcomingLimitMph = nav.upcomingSpeedLimitMph, upcomingLimitDistMeters = nav.upcomingSpeedLimitDistanceMeters
        )
    }

    private fun tearDownSurface() {
        mainHandler.removeCallbacks(autoRecenterRunnable)
        choreographer?.removeFrameCallback(frameCallback)
        choreographer = null; isFrameLoopPosted = false; lastFrameNanos = 0L; poseFollower.reset(); viewportTracker.reset()
        if (packOverlayCacheInitialized) packOverlayCache.reset()
        detailsVisibility.reset(); activeLaneOverlay = null
        CarViewDiagnosticsStore.onCarDisconnected()
        scope?.cancel(); scope = null; loadedStyle = null; mapLibreMap = null; carModeHelper.reset(); speedOverlay = null
        val mv = mapView; mapView = null; runCatching { mv?.onPause(); mv?.onStop(); mv?.onDestroy() }; CarSessionLifecycleGuard.onMapViewReleased(mv)
        val pres = presentation; presentation = null; runCatching { pres?.dismiss() }; CarSessionLifecycleGuard.onPresentationReleased(pres)
        val vd = virtualDisplay; virtualDisplay = null; runCatching { vd?.release() }; CarSessionLifecycleGuard.onVirtualDisplayReleased(vd)
        val surf = activeSurface; activeSurface = null; CarSessionLifecycleGuard.onSurfaceReleased(surf)
        CarSessionLifecycleGuard.registerActiveDisplayReleaser(null)
    }
}

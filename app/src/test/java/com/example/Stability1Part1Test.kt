package com.example

import androidx.car.app.model.MessageTemplate
import androidx.car.app.navigation.model.MapWithContentTemplate
import androidx.car.app.navigation.model.RoutePreviewNavigationTemplate
import com.example.car.CarPackOverlayCache
import com.example.car.CarPackOverlayKey
import com.example.car.CarPackOverlayState
import com.example.car.CarRoutePreviewTemplatePolicy
import com.example.car.CarScreenStackGuard
import com.example.data.preferences.UserSettings
import com.example.data.preferences.VoiceEngineMode
import com.example.data.preferences.VoicePreferencesConfig
import com.example.data.search.PlaceSearchResult
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.navigation.DisplayPose
import com.example.navigation.DisplayPoseResolver
import com.example.navigation.GpsFix
import com.example.navigation.LatLon
import com.example.navigation.OfflineRoute
import com.example.navigation.PersianVoiceMode
import com.example.navigation.RouteCalculationLifecycleHelper
import com.example.navigation.SharedNavigationStateStore
import com.example.voice.AppVoiceSettingsBinder
import com.example.voice.VoiceSettingsTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * STABILITY1 B8 (Part 1): Unit tests covering B1 (car route preview templates),
 * B2 (duplicate screens + route calculation busy/timeout/cancel lifecycle),
 * B3 (car speed overlay cache — zero per-pose file I/O), and
 * B4 (headless Android Auto voice settings binder).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Stability1Part1Test {

    private fun sampleRoute(id: String = "r1"): OfflineRoute = OfflineRoute(
        id = id,
        summaryLabel = "I-5 South",
        distanceMeters = 12_400.0,
        durationSeconds = 720.0,
        shape = listOf(LatLon(44.0521, -123.0868), LatLon(44.1000, -123.0900)),
        maneuvers = emptyList(),
        isFastestRoute = true
    )

    private fun samplePlace(id: String = "p1", lat: Double = 44.06, lon: Double = -123.09): PlaceSearchResult =
        PlaceSearchResult(
            id = id, name = "Valley River Center", brand = "", category = "shopping",
            address = "293 Valley River Ctr", city = "Eugene", stateCode = "or", postcode = "97401",
            lat = lat, lon = lon, distanceMeters = 1200.0, relevanceScore = 1.0, source = "local"
        )

    private fun samplePose(seq: Long, headingOnly: Boolean): DisplayPose = DisplayPose(
        seq = seq, lat = 44.0521, lon = -123.0868, bearingDeg = 90f, speedMps = 12f,
        poseElapsedMs = 1_000L + seq, routeId = null, isNavigating = false, isSimulated = false,
        source = DisplayPoseResolver.SOURCE_FREE_DRIVE, isHeadingOnly = headingOnly
    )

    // --- B1: Car route preview templates ---

    @Test
    fun b1_waitingForGpsAndCalculatingBuildValidLoadingTemplate() {
        for (api in listOf(5, 7)) {
            val waiting = CarRoutePreviewTemplatePolicy.buildRoutePreviewTemplate(
                carAppApiLevel = api, title = "Destination", isWaitingForGps = true, isCalculating = false,
                routeError = null, routes = emptyList(), selectedIndex = 0, distanceUnit = DistanceUnit.IMPERIAL,
                language = AppLanguage.ENGLISH, mapActionStrip = null,
                onSelectRoute = {}, onStartRoute = {}, onRetry = {}, waitingGpsLabel = "Location is off"
            )
            assertTrue("API $api waiting should build loading template", waiting is RoutePreviewNavigationTemplate)
            val loadingTpl = waiting as RoutePreviewNavigationTemplate
            assertTrue(loadingTpl.isLoading)
            assertEquals("Location is off", loadingTpl.title?.toString())

            val calculating = CarRoutePreviewTemplatePolicy.buildRoutePreviewTemplate(
                carAppApiLevel = api, title = "Destination", isWaitingForGps = false, isCalculating = true,
                routeError = null, routes = emptyList(), selectedIndex = 0, distanceUnit = DistanceUnit.IMPERIAL,
                language = AppLanguage.ENGLISH, mapActionStrip = null,
                onSelectRoute = {}, onStartRoute = {}, onRetry = {}
            )
            assertTrue("API $api calculating should build loading template", calculating is RoutePreviewNavigationTemplate)
            assertTrue((calculating as RoutePreviewNavigationTemplate).isLoading)
        }
    }

    @Test
    fun b1_errorAndEmptyRoutesBuildValidMessageTemplateWithRetry() {
        val errorTemplate = CarRoutePreviewTemplatePolicy.buildRoutePreviewTemplate(
            carAppApiLevel = 7, title = "Airport", isWaitingForGps = false, isCalculating = false,
            routeError = "No road nearby", routes = emptyList(), selectedIndex = 0,
            distanceUnit = DistanceUnit.IMPERIAL, language = AppLanguage.ENGLISH, mapActionStrip = null,
            onSelectRoute = {}, onStartRoute = {}, onRetry = {}
        )
        assertTrue(errorTemplate is MessageTemplate)
        val errMsg = errorTemplate as MessageTemplate
        assertEquals("No road nearby", errMsg.message.toString())
        assertTrue(errMsg.actions.isNotEmpty())
        assertEquals("Retry", errMsg.actions.first().title.toString())

        val emptyTemplate = CarRoutePreviewTemplatePolicy.buildRoutePreviewTemplate(
            carAppApiLevel = 5, title = "Airport", isWaitingForGps = false, isCalculating = false,
            routeError = null, routes = emptyList(), selectedIndex = 0,
            distanceUnit = DistanceUnit.IMPERIAL, language = AppLanguage.ENGLISH, mapActionStrip = null,
            onSelectRoute = {}, onStartRoute = {}, onRetry = {}
        )
        assertTrue(emptyTemplate is MessageTemplate)
        assertTrue((emptyTemplate as MessageTemplate).actions.isNotEmpty())
    }

    @Test
    fun b1_routesReadyBuildsLegacyAndApi7TemplatesAndGuardCatchesExceptions() {
        val routes = listOf(sampleRoute())
        val legacy = CarRoutePreviewTemplatePolicy.buildRoutePreviewTemplate(
            carAppApiLevel = 6, title = "Home", isWaitingForGps = false, isCalculating = false,
            routeError = null, routes = routes, selectedIndex = 0,
            distanceUnit = DistanceUnit.IMPERIAL, language = AppLanguage.ENGLISH, mapActionStrip = null,
            onSelectRoute = {}, onStartRoute = {}, onRetry = {}
        )
        assertTrue(legacy is RoutePreviewNavigationTemplate)
        val legacyTpl = legacy as RoutePreviewNavigationTemplate
        assertFalse(legacyTpl.isLoading)
        assertNotNull(legacyTpl.navigateAction)

        val api7 = CarRoutePreviewTemplatePolicy.buildRoutePreviewTemplate(
            carAppApiLevel = 7, title = "Home", isWaitingForGps = false, isCalculating = false,
            routeError = null, routes = routes, selectedIndex = 0,
            distanceUnit = DistanceUnit.IMPERIAL, language = AppLanguage.ENGLISH, mapActionStrip = null,
            onSelectRoute = {}, onStartRoute = {}, onRetry = {}
        )
        assertTrue(api7 is MapWithContentTemplate)

        val fallback = CarRoutePreviewTemplatePolicy.guardTemplateBuild(
            context = null, tag = "TestCarScreen", title = "Home",
            fallbackMessage = "Unable to display this screen."
        ) {
            throw IllegalStateException("Simulated template error")
        }
        assertTrue(fallback is MessageTemplate)
        assertEquals("Unable to display this screen.", (fallback as MessageTemplate).message.toString())
    }

    // --- B2: No duplicate screens and no endless busy state ---

    @Test
    fun b2_canceledCalculationClearsBusyAndWaitingFlags() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = SharedNavigationStateStore()
            val gpsFlow = MutableStateFlow<GpsFix?>(null)
            val runner = RouteCalculationLifecycleHelper.Runner(
                scope = scope, stateStore = store, gpsFixFlow = gpsFlow,
                onStartTracking = {}, timeoutMs = 5_000L,
                calculateRoutes = { delay(5_000L); Result.success(listOf(sampleRoute())) }
            )
            // Start while waiting for GPS, then cancel
            runner.start()
            delay(50L)
            assertTrue(store.isWaitingForGpsForRoute.value)
            runner.cancel()
            assertFalse(store.isWaitingForGpsForRoute.value)
            assertFalse(store.isCalculatingRoute.value)

            // Start with explicit origin while calculating, then cancel
            runner.start(explicitOrigin = LatLon(44.0521, -123.0868))
            delay(50L)
            assertTrue(store.isCalculatingRoute.value)
            runner.cancel()
            assertFalse(store.isCalculatingRoute.value)
            assertFalse(store.isWaitingForGpsForRoute.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun b2_timeoutSetsErrorAndClearsCalculatingAndGpsFixTriggersAutoCalc() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val store = SharedNavigationStateStore()
            val gpsFlow = MutableStateFlow<GpsFix?>(null)
            val slowRunner = RouteCalculationLifecycleHelper.Runner(
                scope = scope, stateStore = store, gpsFixFlow = gpsFlow,
                onStartTracking = {}, timeoutMs = 80L,
                timeoutErrorMessage = "Route calculation timed out.",
                calculateRoutes = { delay(2_000L); Result.success(listOf(sampleRoute())) }
            )
            slowRunner.start(explicitOrigin = LatLon(44.0521, -123.0868))
            delay(250L)
            assertFalse(store.isCalculatingRoute.value)
            assertEquals("Route calculation timed out.", store.routeError.value)

            // Waiting for GPS -> fix arrives -> auto-calculates routes
            val store2 = SharedNavigationStateStore()
            val gpsFlow2 = MutableStateFlow<GpsFix?>(null)
            val trackingCalls = AtomicInteger(0)
            val fastRunner = RouteCalculationLifecycleHelper.Runner(
                scope = scope, stateStore = store2, gpsFixFlow = gpsFlow2,
                onStartTracking = { trackingCalls.incrementAndGet() }, timeoutMs = 2_000L,
                calculateRoutes = { Result.success(listOf(sampleRoute("auto_r1"))) }
            )
            fastRunner.start()
            delay(50L)
            assertTrue(store2.isWaitingForGpsForRoute.value)
            assertEquals(1, trackingCalls.get())

            gpsFlow2.value = GpsFix(
                lat = 44.0521, lon = -123.0868, bearing = 0f, speedMps = 0f,
                accuracyMeters = 8f, timestampMs = System.currentTimeMillis()
            )
            delay(150L)
            assertFalse(store2.isWaitingForGpsForRoute.value)
            assertFalse(store2.isCalculatingRoute.value)
            assertNull(store2.routeError.value)
            assertEquals(1, store2.candidateRoutes.value.size)
            assertEquals("auto_r1", store2.candidateRoutes.value.first().id)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun b2_screenStackGuardPreventsDuplicatePreviewAndNavigationPushes() {
        val keyA = CarScreenStackGuard.destinationKey(samplePlace("a", 44.06, -123.09))
        val keyB = CarScreenStackGuard.destinationKey(samplePlace("b", 44.08, -123.11))

        assertFalse(CarScreenStackGuard.shouldPushRoutePreview(topIsRoutePreview = true, topDestinationKey = keyA, targetDestinationKey = keyA))
        assertTrue(CarScreenStackGuard.shouldPushRoutePreview(topIsRoutePreview = true, topDestinationKey = keyA, targetDestinationKey = keyB))
        assertTrue(CarScreenStackGuard.shouldPushRoutePreview(topIsRoutePreview = false, topDestinationKey = null, targetDestinationKey = keyA))
        assertFalse(CarScreenStackGuard.shouldPushNavigation(topIsNavigation = true))
        assertTrue(CarScreenStackGuard.shouldPushNavigation(topIsNavigation = false))
    }

    // --- B3: Car speed overlay cache — no file I/O per pose ---

    @Test
    fun b3_overlayCacheSkipsHeadingOnlyAndZeroFileChecksAcross100Poses() = runBlocking {
        val packChecks = AtomicInteger(0)
        val cache = CarPackOverlayCache { _, _ ->
            packChecks.incrementAndGet()
            CarPackOverlayState(hasPacks = true, noPackMsg = null)
        }

        assertFalse(cache.shouldRefreshOverlayForPose(samplePose(1L, headingOnly = true)))
        assertTrue(cache.shouldRefreshOverlayForPose(samplePose(2L, headingOnly = false)))

        val key1 = CarPackOverlayKey(packsTick = 1L, imageryTick = 0L, language = AppLanguage.ENGLISH, devOnlineOregonMode = false)
        assertTrue(cache.refreshIfNeeded(key1, Dispatchers.Unconfined))
        assertEquals(1, packChecks.get())

        repeat(100) { idx ->
            val pose = samplePose(idx.toLong(), headingOnly = idx % 2 == 0)
            if (cache.shouldRefreshOverlayForPose(pose)) {
                assertFalse(cache.refreshIfNeeded(key1, Dispatchers.Unconfined))
            }
        }
        assertEquals(1, packChecks.get())

        assertTrue(cache.refreshIfNeeded(key1.copy(packsTick = 2L), Dispatchers.Unconfined))
        assertEquals(2, packChecks.get())
    }

    // --- B4: Headless Android Auto voice settings binder ---

    @Test
    fun b4_headlessBinderDeliversSettingsAndAppliesBeforeFirstInstruction() = runBlocking {
        val events = mutableListOf<String>()
        var lastConfig: VoicePreferencesConfig? = null
        var lastLang: AppLanguage? = null
        var lastMode: PersianVoiceMode? = null
        var lastEnabled: Boolean? = null

        val target = object : VoiceSettingsTarget {
            override fun setPersianVoiceMode(mode: PersianVoiceMode) { lastMode = mode; events.add("mode:$mode") }
            override fun updateOfflineVoiceConfig(config: VoicePreferencesConfig) { lastConfig = config; events.add("cfg:${config.selectedPersianVoiceId}") }
            override fun setLanguage(language: AppLanguage) { lastLang = language; events.add("lang:$language") }
            override fun setVoiceEnabled(enabled: Boolean) { lastEnabled = enabled; events.add("enabled:$enabled") }
            override fun preloadSelectedVoiceAndDictionary() { events.add("preload") }
        }

        val initialSettings = UserSettings(
            language = AppLanguage.PERSIAN,
            voiceGuidanceEnabled = true,
            persianVoiceMode = PersianVoiceMode.SYSTEM_TTS,
            voiceConfig = VoicePreferencesConfig(engineMode = VoiceEngineMode.BUILT_IN, selectedPersianVoiceId = "fa_amir")
        )
        val settingsFlow = MutableStateFlow(initialSettings)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val binder = AppVoiceSettingsBinder(settingsFlow, target, scope)
        try {
            binder.preloadForCarSession()
            events.add("first_instruction")

            assertEquals("fa_amir", lastConfig?.selectedPersianVoiceId)
            assertEquals(VoiceEngineMode.BUILT_IN, lastConfig?.engineMode)
            assertEquals(AppLanguage.PERSIAN, lastLang)
            assertEquals(PersianVoiceMode.SYSTEM_TTS, lastMode)
            assertEquals(true, lastEnabled)
            assertTrue(events.indexOf("cfg:fa_amir") < events.indexOf("first_instruction"))
            assertTrue(events.indexOf("preload") < events.indexOf("first_instruction"))

            binder.start()
            settingsFlow.value = initialSettings.copy(
                voiceConfig = VoicePreferencesConfig(engineMode = VoiceEngineMode.BUILT_IN, selectedPersianVoiceId = "fa_gyro")
            )
            assertEquals("fa_gyro", lastConfig?.selectedPersianVoiceId)
        } finally {
            binder.stop()
            scope.cancel()
        }
    }
}

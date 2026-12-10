package com.example

import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.example.car.CarMapModeHelper
import com.example.car.CarMapTypeCycler
import com.example.data.packs.ImageryBbox
import com.example.data.packs.ImageryCoverageResolver
import com.example.data.packs.ImageryPackEntry
import com.example.data.packs.ImageryPackKind
import com.example.data.packs.InstalledImageryPack
import com.example.data.preferences.UserPreferencesRepository
import com.example.data.preferences.UserSettings
import com.example.i18n.AppLanguage
import com.example.i18n.EnglishStrings
import com.example.i18n.PersianStrings
import com.example.map.MapDetailsPreferencesHelper
import com.example.map.MapDisplayDiagnosticsStore
import com.example.map.MapDisplayMode
import com.example.map.MapEffectiveModeResolver
import com.example.map.MapStyleBuilder
import com.example.map.MapStyleReloadTracker
import com.example.ui.screens.formatMapDisplayDiagnosticsSection
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * T4 & T6: Comprehensive unit & Robolectric tests for RahYab Map Type settings,
 * car-follows-phone + migration, single style reload preserving navigation overlays,
 * coverage-based effective mode (no silent fallback + auto-switch on entering covered area),
 * distinct CITY night vs DRIVE_SIMPLE night styles, Diagnostics "Map display" section,
 * and pure Latin-free Persian labels.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MapTypeFixTest {

    @Before
    fun setUp() {
        MapDisplayDiagnosticsStore.resetForTesting()
    }

    private fun fakeVectorPack(code: String = "or"): Pair<String, File> {
        val file = File.createTempFile("vec_$code", ".pmtiles").apply {
            writeBytes("PMTiles0000000000000000".toByteArray())
            deleteOnExit()
        }
        return code to file
    }

    private fun fakeImageryPack(
        kind: ImageryPackKind,
        id: String,
        bbox: ImageryBbox = ImageryBbox(-124.6, 41.9, -116.4, 46.3)
    ): InstalledImageryPack {
        val file = File.createTempFile(id, ".pmtiles").apply {
            writeBytes(ByteArray(64) { 1 })
            deleteOnExit()
        }
        return InstalledImageryPack(
            entry = ImageryPackEntry(
                id = id,
                kind = kind,
                state = "or",
                nameEn = id,
                nameFa = id,
                bbox = bbox,
                minzoom = 0,
                maxzoom = 12,
                sizeBytes = 64_000_000L,
                sha256 = "",
                url = "",
                version = "v1",
                attribution = "USGS"
            ),
            file = file
        )
    }

    @Test
    fun settingsRowsUpdatePhoneAndCarIndependently_andFollowSwitchWorks() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<RahYabApplication>()
        val repo = UserPreferencesRepository(app)

        // Default: car follows phone = ON
        repo.setCarFollowsPhoneMapDisplayMode(true)
        repo.setMapDisplayMode(MapDisplayMode.SATELLITE)
        val synced = repo.settingsFlow.first()
        assertTrue(synced.carFollowsPhoneMapDisplayMode)
        assertEquals(MapDisplayMode.SATELLITE, synced.mapDisplayMode)
        assertEquals(MapDisplayMode.SATELLITE, synced.effectiveCarMapDisplayMode)

        // Turn OFF follow switch: car uses its own setting independently
        repo.setCarFollowsPhoneMapDisplayMode(false)
        repo.setCarMapDisplayMode(MapDisplayMode.DRIVE_SIMPLE)
        repo.setMapDisplayMode(MapDisplayMode.TERRAIN)
        val split = repo.settingsFlow.first()
        assertFalse(split.carFollowsPhoneMapDisplayMode)
        assertEquals(MapDisplayMode.TERRAIN, split.mapDisplayMode)
        assertEquals(MapDisplayMode.DRIVE_SIMPLE, split.carMapDisplayMode)
        assertEquals(MapDisplayMode.DRIVE_SIMPLE, split.effectiveCarMapDisplayMode)

        // Turn follow switch back ON: car immediately follows phone again
        repo.setCarFollowsPhoneMapDisplayMode(true)
        val reSynced = repo.settingsFlow.first()
        assertTrue(reSynced.carFollowsPhoneMapDisplayMode)
        assertEquals(MapDisplayMode.TERRAIN, reSynced.effectiveCarMapDisplayMode)
    }

    @Test
    fun migrationRule_freshUserGetsFollowOn_legacyCustomCarModeGetsFollowOff() {
        val legacyCarKey = stringPreferencesKey("car_map_display_mode")

        // 1. Fresh user (no keys stored): default ON
        val freshPrefs = mutablePreferencesOf()
        assertTrue(
            "Fresh user must default to car-follows-phone ON",
            MapDetailsPreferencesHelper.resolveCarFollowsPhoneMapMode(freshPrefs, legacyCarKey)
        )

        // 2. Existing user who previously customized car_map_display_mode before T1: default OFF
        val legacyCustomPrefs = mutablePreferencesOf(legacyCarKey to MapDisplayMode.DRIVE_SIMPLE.code)
        assertFalse(
            "Existing user with explicit car_map_display_mode must preserve OFF until toggled",
            MapDetailsPreferencesHelper.resolveCarFollowsPhoneMapMode(legacyCustomPrefs, legacyCarKey)
        )

        // 3. Explicit stored value always wins
        val explicitOn = mutablePreferencesOf(
            legacyCarKey to MapDisplayMode.DRIVE_SIMPLE.code,
            MapDetailsPreferencesHelper.KEY_CAR_FOLLOWS_PHONE_MAP_MODE to true
        )
        assertTrue(MapDetailsPreferencesHelper.resolveCarFollowsPhoneMapMode(explicitOn, legacyCarKey))

        val explicitOff = mutablePreferencesOf(
            MapDetailsPreferencesHelper.KEY_CAR_FOLLOWS_PHONE_MAP_MODE to false
        )
        assertFalse(MapDetailsPreferencesHelper.resolveCarFollowsPhoneMapMode(explicitOff, legacyCarKey))
    }

    @Test
    fun modeChangeDuringNavigation_triggersExactlyOneStyleReloadAndPreservesRouteLayers() {
        val vec = listOf(fakeVectorPack("or"))
        val sat = listOf(fakeImageryPack(ImageryPackKind.SAT_BASE, "or_sat_base"))

        // Phone tracker
        val phoneTracker = MapStyleReloadTracker()
        val keyCity = phoneTracker.buildKey(MapDisplayMode.CITY, false, "en", vec, sat, false)
        assertTrue(phoneTracker.shouldReload(keyCity))
        assertEquals(1, phoneTracker.reloadCount)
        // Duplicate emission during navigation ticks must NOT reload again
        assertFalse(phoneTracker.shouldReload(keyCity))
        assertEquals(1, phoneTracker.reloadCount)

        // Switching to DRIVE_SIMPLE during navigation triggers exactly 1 reload
        val keySimple = phoneTracker.buildKey(MapDisplayMode.DRIVE_SIMPLE, false, "en", vec, sat, false)
        assertTrue(phoneTracker.shouldReload(keySimple))
        assertEquals(2, phoneTracker.reloadCount)
        assertFalse(phoneTracker.shouldReload(keySimple))
        assertEquals(2, phoneTracker.reloadCount)

        // Car helper tracker
        val carHelper = CarMapModeHelper()
        val settingsCity = UserSettings(mapDisplayMode = MapDisplayMode.CITY, carFollowsPhoneMapDisplayMode = true)
        val res1 = carHelper.evaluate(settingsCity, 44.05, -123.08, sat)
        assertTrue(carHelper.shouldReloadStyle(res1.effectiveMode, true, "en", vec, sat, false, force = false))
        assertFalse(carHelper.shouldReloadStyle(res1.effectiveMode, true, "en", vec, sat, false, force = false))
        assertEquals(1, carHelper.reloadTracker.reloadCount)

        val settingsSat = settingsCity.copy(mapDisplayMode = MapDisplayMode.SATELLITE)
        val res2 = carHelper.evaluate(settingsSat, 44.05, -123.08, sat)
        assertEquals(MapDisplayMode.SATELLITE, res2.effectiveMode)
        assertTrue(carHelper.shouldReloadStyle(res2.effectiveMode, true, "en", vec, sat, false, force = false))
        assertFalse(carHelper.shouldReloadStyle(res2.effectiveMode, true, "en", vec, sat, false, force = false))
        assertEquals(2, carHelper.reloadTracker.reloadCount)

        // Verify both Phone & Car styles preserve route, driven, overlay gap, chevrons, and puck layers
        for (profile in MapStyleBuilder.StyleProfile.entries) {
            for (mode in listOf(MapDisplayMode.CITY, MapDisplayMode.DRIVE_SIMPLE, MapDisplayMode.SATELLITE)) {
                val json = MapStyleBuilder.buildOfflineStyleJson(
                    installedPmtiles = vec,
                    isNightMode = true,
                    language = AppLanguage.ENGLISH,
                    styleProfile = profile,
                    displayMode = mode,
                    installedImageryPacks = sat
                )
                val layers = JSONObject(json).getJSONArray("layers")
                val ids = (0 until layers.length()).map { layers.getJSONObject(it).getString("id") }
                assertTrue("$profile $mode keeps primary route", MapStyleBuilder.LAYER_PRIMARY_ROUTE in ids)
                assertTrue("$profile $mode keeps driven route", MapStyleBuilder.LAYER_DRIVEN_ROUTE in ids)
                assertTrue("$profile $mode keeps route gap", MapStyleBuilder.LAYER_ROUTE_OVERLAY_GAP in ids)
                assertTrue("$profile $mode keeps chevrons", MapStyleBuilder.LAYER_ROUTE_CHEVRONS in ids)
                assertTrue("$profile $mode keeps GPS arrow", MapStyleBuilder.LAYER_GPS_ARROW in ids)
            }
        }
    }

    @Test
    fun uncoveredSatelliteShowsBannerAndCarToast_andAutoSwitchesWhenEnteringCoveredArea() {
        val oregonBbox = ImageryBbox(-124.6, 41.9, -116.4, 46.3)
        val oregonSat = fakeImageryPack(ImageryPackKind.SAT_BASE, "or_sat_base", oregonBbox)
        val installed = listOf(oregonSat)
        val vec = listOf(fakeVectorPack("or"))

        // Outside Oregon (Seattle, WA: 47.6062, -122.3321) — installed pack does NOT cover current center
        val uncoveredLat = 47.6062
        val uncoveredLon = -122.3321
        val resolvedUncovered = MapEffectiveModeResolver.resolve(
            requestedMode = MapDisplayMode.SATELLITE,
            centerLat = uncoveredLat,
            centerLon = uncoveredLon,
            installedImageryPacks = installed
        )
        assertTrue("Uncovered area must flag fallback (never silent)", resolvedUncovered.isUncoveredFallback)
        assertEquals(MapDisplayMode.CITY, resolvedUncovered.effectiveMode)
        assertFalse(resolvedUncovered.hasCoveringSatellite)
        assertTrue(resolvedUncovered.coveringPackIds.isEmpty())

        // Phone banner status flags missing satellite coverage at current center
        val phoneBannerStatus = ImageryCoverageResolver.resolveForViewport(
            displayMode = MapDisplayMode.SATELLITE,
            viewLat = uncoveredLat,
            viewLon = uncoveredLon,
            viewZoom = 14.0,
            installedPacks = installed,
            catalogPacks = emptyList()
        )
        assertTrue("Phone must show satellite fallback banner", phoneBannerStatus.needsSatelliteFallbackBanner)

        // Car helper shows explicit CarToast when uncovered (and does not repeat identically)
        val carHelper = CarMapModeHelper()
        val satSettings = UserSettings(mapDisplayMode = MapDisplayMode.SATELLITE, carFollowsPhoneMapDisplayMode = true)
        val carUncovered = carHelper.evaluate(satSettings, uncoveredLat, uncoveredLon, installed)
        val uncoveredToastEn = carHelper.consumeNotificationToast(carUncovered, AppLanguage.ENGLISH)
        assertEquals(EnglishStrings.carToastSatelliteNotDownloaded, uncoveredToastEn)
        assertNull("Repeated uncovered tick must not spam CarToast", carHelper.consumeNotificationToast(carUncovered, AppLanguage.ENGLISH))
        assertTrue(carHelper.shouldReloadStyle(carUncovered.effectiveMode, false, "en", vec, installed, false, false))
        assertEquals(1, carHelper.reloadTracker.reloadCount)

        // Drive across the border INTO Oregon (Eugene: 44.0521, -123.0868): auto-switches to real SATELLITE!
        val coveredLat = 44.0521
        val coveredLon = -123.0868
        val carCovered = carHelper.evaluate(satSettings, coveredLat, coveredLon, installed)
        assertFalse(carCovered.isUncoveredFallback)
        assertEquals(MapDisplayMode.SATELLITE, carCovered.effectiveMode)
        assertTrue(carCovered.hasCoveringSatellite)
        assertEquals(listOf("or_sat_base"), carCovered.coveringPackIds)
        assertTrue("Entering covered bbox must trigger exactly 1 style reload", carHelper.shouldReloadStyle(carCovered.effectiveMode, false, "en", vec, installed, false, false))
        assertEquals(2, carHelper.reloadTracker.reloadCount)
        val switchToast = carHelper.consumeNotificationToast(carCovered, AppLanguage.ENGLISH)
        assertEquals("Map type: Satellite", switchToast)
    }

    @Test
    fun cityNightAndDriveSimpleNightAreClearlyDistinctOnPhoneAndCar() {
        val vec = listOf(fakeVectorPack("or"))

        for (profile in MapStyleBuilder.StyleProfile.entries) {
            val cityNightJson = MapStyleBuilder.buildOfflineStyleJson(
                installedPmtiles = vec,
                isNightMode = true,
                language = AppLanguage.ENGLISH,
                styleProfile = profile,
                displayMode = MapDisplayMode.CITY
            )
            val simpleNightJson = MapStyleBuilder.buildOfflineStyleJson(
                installedPmtiles = vec,
                isNightMode = true,
                language = AppLanguage.ENGLISH,
                styleProfile = profile,
                displayMode = MapDisplayMode.DRIVE_SIMPLE
            )

            val cityLayers = JSONObject(cityNightJson).getJSONArray("layers")
            val simpleLayers = JSONObject(simpleNightJson).getJSONArray("layers")
            val cityLayerList = (0 until cityLayers.length()).map { cityLayers.getJSONObject(it) }
            val simpleLayerList = (0 until simpleLayers.length()).map { simpleLayers.getJSONObject(it) }
            val cityIds = cityLayerList.map { it.getString("id") }
            val simpleIds = simpleLayerList.map { it.getString("id") }

            // 1. Landuse layers: CITY night has >= 10, DRIVE_SIMPLE night has 0
            val cityLanduseCount = cityIds.count { it.contains("_landuse_") }
            val simpleLanduseCount = simpleIds.count { it.contains("_landuse_") }
            assertTrue("$profile CITY night must include rich landuse tints (got $cityLanduseCount)", cityLanduseCount >= 10)
            assertEquals("$profile DRIVE_SIMPLE night must have zero landuse layers", 0, simpleLanduseCount)

            // 2. Buildings: CITY night has 2D + 3D buildings, DRIVE_SIMPLE night has none
            assertTrue("$profile CITY night must include 2D buildings", cityIds.any { it.endsWith("_buildings") })
            assertTrue("$profile CITY night must include 3D buildings", cityIds.any { it.endsWith(MapStyleBuilder.LAYER_BUILDINGS_3D_SUFFIX) })
            assertFalse("$profile DRIVE_SIMPLE night must omit 2D buildings", simpleIds.any { it.endsWith("_buildings") })
            assertFalse("$profile DRIVE_SIMPLE night must omit 3D buildings", simpleIds.any { it.endsWith(MapStyleBuilder.LAYER_BUILDINGS_3D_SUFFIX) })

            // 3. Water outline: CITY night has it, DRIVE_SIMPLE night omits it
            assertTrue("$profile CITY night must include water outline", cityIds.any { it.endsWith("_water_outline") })
            assertFalse("$profile DRIVE_SIMPLE night must omit water outline", simpleIds.any { it.endsWith("_water_outline") })

            // 4. Background color differs (DRIVE_SIMPLE night is darker plain canvas)
            val cityBg = cityLayerList.first { it.getString("id") == "background" }.getJSONObject("paint").getString("background-color")
            val simpleBg = simpleLayerList.first { it.getString("id") == "background" }.getJSONObject("paint").getString("background-color")
            assertNotEquals("$profile background colors must differ between CITY night and DRIVE_SIMPLE night", cityBg, simpleBg)

            // 5. POI filter differs: DRIVE_SIMPLE night strictly fuel/charging_station/parking only
            val cityPoiFilter = cityLayerList.first { it.getString("id").endsWith("_label_pois") }.getJSONArray("filter").toString()
            val simplePoiFilter = simpleLayerList.first { it.getString("id").endsWith("_label_pois") }.getJSONArray("filter").toString()
            assertNotEquals("$profile POI filters must differ between CITY night and DRIVE_SIMPLE night", cityPoiFilter, simplePoiFilter)
            assertTrue(cityPoiFilter.contains("restaurant") && cityPoiFilter.contains("hospital") && cityPoiFilter.contains("school"))
            assertTrue(simplePoiFilter.contains("fuel") && simplePoiFilter.contains("charging_station") && simplePoiFilter.contains("parking"))
            assertFalse("$profile DRIVE_SIMPLE night must exclude hospital POIs", simplePoiFilter.contains("hospital"))
            assertFalse("$profile DRIVE_SIMPLE night must exclude restaurant POIs", simplePoiFilter.contains("restaurant"))
        }
    }

    @Test
    fun diagnosticsMapDisplaySectionFormatsAllRequiredFields() {
        val settings = UserSettings(
            mapDisplayMode = MapDisplayMode.SATELLITE,
            carMapDisplayMode = MapDisplayMode.DRIVE_SIMPLE,
            carFollowsPhoneMapDisplayMode = true
        )
        MapDisplayDiagnosticsStore.recordPhoneReload(MapDisplayMode.CITY, nowEpochMs = 1_700_000_000_000L)
        MapDisplayDiagnosticsStore.recordCarReload(MapDisplayMode.CITY, nowEpochMs = 1_700_000_010_000L)
        val reportEn = formatMapDisplayDiagnosticsSection(
            settings = settings,
            diag = MapDisplayDiagnosticsStore.state.value,
            strings = EnglishStrings,
            language = AppLanguage.ENGLISH
        )
        assertTrue(reportEn.contains("[Map display]"))
        assertTrue(reportEn.contains("Phone mode: Satellite"))
        assertTrue(reportEn.contains("Car mode: Simple"))
        assertTrue(reportEn.contains("Car follows phone: Yes"))
        assertTrue(reportEn.contains("Effective phone mode: Default"))
        assertTrue(reportEn.contains("Effective car mode: Default"))
        assertTrue(reportEn.contains("Covering packs here: None"))
        assertTrue(reportEn.contains("Last phone style reload:"))
        assertTrue(reportEn.contains("Last car style reload:"))

        val reportFa = formatMapDisplayDiagnosticsSection(
            settings = settings,
            diag = MapDisplayDiagnosticsStore.state.value,
            strings = PersianStrings,
            language = AppLanguage.PERSIAN
        )
        assertTrue(reportFa.contains("[نمایش نقشه]"))
        assertTrue(reportFa.contains(PersianStrings.diagMapCarFollowsPhone))
        assertTrue(reportFa.contains(PersianStrings.diagMapNone))
    }

    @Test
    fun persianMapTypeLabelsContainZeroLatinCharacters() {
        val latinRegex = Regex("[A-Za-z]")
        val fa = PersianStrings
        val labelsToCheck = listOf(
            "carMapDisplayModeLabel" to fa.carMapDisplayModeLabel,
            "settingsMapTypeSectionTitle" to fa.settingsMapTypeSectionTitle,
            "settingsMapTypePhoneLabel" to fa.settingsMapTypePhoneLabel,
            "settingsMapTypeCarLabel" to fa.settingsMapTypeCarLabel,
            "settingsCarFollowsPhoneMapType" to fa.settingsCarFollowsPhoneMapType,
            "carToastSatelliteNotDownloaded" to fa.carToastSatelliteNotDownloaded,
            "carToastTerrainNotDownloaded" to fa.carToastTerrainNotDownloaded,
            "carToastMapTypeFormat(formatted)" to fa.carToastMapTypeFormat.format(fa.mapTypeSatelliteLabel),
            "mapTypeDefaultLabel" to fa.mapTypeDefaultLabel,
            "mapTypeSatelliteLabel" to fa.mapTypeSatelliteLabel,
            "mapTypeTerrainLabel" to fa.mapTypeTerrainLabel,
            "mapTypeSimpleLabel" to fa.mapTypeSimpleLabel,
            "diagSectionMapDisplay" to fa.diagSectionMapDisplay,
            "diagMapPhoneMode" to fa.diagMapPhoneMode,
            "diagMapCarMode" to fa.diagMapCarMode,
            "diagMapCarFollowsPhone" to fa.diagMapCarFollowsPhone,
            "diagMapEffectivePhone" to fa.diagMapEffectivePhone,
            "diagMapEffectiveCar" to fa.diagMapEffectiveCar,
            "diagMapCoveringPacks" to fa.diagMapCoveringPacks,
            "diagMapLastPhoneReload" to fa.diagMapLastPhoneReload,
            "diagMapLastCarReload" to fa.diagMapLastCarReload,
            "diagMapNone" to fa.diagMapNone
        )
        labelsToCheck.forEach { (name, value) ->
            assertTrue("Persian label '$name' must not be blank", value.isNotBlank())
            assertFalse(
                "Persian label '$name' ('$value') must contain zero Latin letters",
                latinRegex.containsMatchIn(value)
            )
        }
        assertNotNull(CarMapModeHelper.buildUncoveredToastText(MapDisplayMode.TERRAIN, AppLanguage.PERSIAN))
    }

    @Test
    fun laneMapLayerZoomExpressionsUseSingleTopLevelInterpolate() {
        val roadBaseExpr = com.example.map.LaneMapLayerHelper.buildRoadBaseWidthExpr().toString()
        val arrowSizeExpr = com.example.map.LaneMapLayerHelper.buildScaledArrowSizeExpr().toString()

        listOf("roadBaseWidthExpr" to roadBaseExpr, "scaledArrowSizeExpr" to arrowSizeExpr).forEach { (name, jsonText) ->
            val arr = org.json.JSONArray(jsonText)
            assertEquals("$name top-level operator must be interpolate", "interpolate", arr.getString(0))
            assertEquals("$name input must be [\"zoom\"]", "zoom", arr.getJSONArray(2).getString(0))
            // Ensure zoom and interpolate appear ONLY once (top-level only, never nested)
            val zoomMatches = Regex("\"zoom\"").findAll(jsonText).count()
            val interpMatches = Regex("\"interpolate\"").findAll(jsonText).count()
            assertEquals("$name must contain exactly 1 zoom expression", 1, zoomMatches)
            assertEquals("$name must contain exactly 1 interpolate expression", 1, interpMatches)
        }
    }
}

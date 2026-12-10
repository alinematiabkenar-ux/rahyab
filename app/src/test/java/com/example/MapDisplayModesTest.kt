package com.example

import com.example.data.packs.ImageryBbox
import com.example.data.packs.ImageryBuiltInCatalog
import com.example.data.packs.ImageryCoverageResolver
import com.example.data.packs.ImageryManifestParser
import com.example.data.packs.ImageryPackEntry
import com.example.data.packs.ImageryPackKind
import com.example.data.packs.InstalledImageryPack
import com.example.data.preferences.UserSettings
import com.example.i18n.AppLanguage
import com.example.i18n.MapThemeMode
import com.example.map.MapDisplayMode
import com.example.map.MapStyleBuilder
import com.example.map.VehicleMarkerBitmapFactory
import com.example.navigation.NoaaSolarCalculator
import com.example.navigation.SolarNightCalculator
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs

/**
 * M10: Comprehensive unit tests covering M1–M9:
 * - Style JSON structure per display mode (CITY, DRIVE_SIMPLE, SATELLITE, TERRAIN) x theme (day/night)
 * - Route, lane-gap, destination pulse, and GPS puck layers always on top of basemap layers
 * - SATELLITE & TERRAIN fallback behavior and viewport banners
 * - Metro coverage bbox + zoom selection
 * - Imagery manifest JSON parsing
 * - Offline NOAA sunrise/sunset accuracy for Eugene, OR (Jun 21 & Dec 21 within 3 minutes)
 * - Independent Android Auto vs phone map display mode defaults & vehicle marker styles
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MapDisplayModesTest {

    @get:Rule
    val tmpDir = TemporaryFolder()

    private fun createDummyFile(name: String): File =
        tmpDir.newFile(name).apply { writeBytes("PMTilesdummycontent".toByteArray()) }

    private fun parseLayers(styleJson: String): List<JSONObject> {
        val arr = JSONObject(styleJson).getJSONArray("layers")
        return (0 until arr.length()).map { arr.getJSONObject(it) }
    }

    private fun assertTopOverlayStack(styleJson: String, modeLabel: String) {
        val layers = parseLayers(styleJson)
        val ids = layers.map { it.getString("id") }

        val drivenIdx = ids.indexOf(MapStyleBuilder.LAYER_DRIVEN_ROUTE)
        val primaryCasingIdx = ids.indexOf(MapStyleBuilder.LAYER_PRIMARY_ROUTE_CASING)
        val gapCasingIdx = ids.indexOf(MapStyleBuilder.LAYER_ROUTE_OVERLAY_GAP_CASING)
        val primaryIdx = ids.indexOf(MapStyleBuilder.LAYER_PRIMARY_ROUTE)
        val gapIdx = ids.indexOf(MapStyleBuilder.LAYER_ROUTE_OVERLAY_GAP)
        val pulseIdx = ids.indexOf(MapStyleBuilder.LAYER_DESTINATION_PULSE)
        val destIdx = ids.indexOf(MapStyleBuilder.LAYER_DESTINATION_CIRCLE)
        val puckIdx = ids.indexOf(MapStyleBuilder.LAYER_GPS_PUCK)
        val arrowIdx = ids.indexOf(MapStyleBuilder.LAYER_GPS_ARROW)

        assertTrue("$modeLabel: driven route missing", drivenIdx >= 0)
        assertEquals("$modeLabel: gap casing must sit right after primary casing", primaryCasingIdx + 1, gapCasingIdx)
        assertEquals("$modeLabel: gap fill must sit right after primary fill", primaryIdx + 1, gapIdx)
        assertTrue("$modeLabel: pulse must sit right beneath destination circle", pulseIdx >= 0 && pulseIdx < destIdx)
        assertTrue("$modeLabel: GPS puck & arrow must be topmost layers", puckIdx > destIdx && arrowIdx == ids.lastIndex)

        // All basemap/raster layers must sit strictly below the driven & primary route layers
        val basemapLastIdx = ids.indexOfLast {
            it.startsWith("or_") || it.startsWith("sat_") || it.startsWith("relief_") || it == MapStyleBuilder.LAYER_TERRAIN_SUMMITS
        }
        assertTrue(
            "$modeLabel: basemap layer ($basemapLastIdx) must be below route overlay ($drivenIdx)",
            basemapLastIdx < drivenIdx
        )

        // Vehicle marker icon-size must use smooth zoom interpolation
        val arrowLayer = layers[arrowIdx]
        val iconSize = arrowLayer.getJSONObject("layout").get("icon-size")
        assertTrue("$modeLabel: GPS arrow icon-size should be zoom interpolate expression", iconSize is JSONArray)
        assertEquals("interpolate", (iconSize as JSONArray).getString(0))
    }

    @Test
    fun cityModeDayAndNightContainRichLanduseRoadsBuildingsPoisAndTopOverlays() {
        val orPm = createDummyFile("or.pmtiles")
        for (night in listOf(false, true)) {
            val json = MapStyleBuilder.buildOfflineStyleJson(
                installedPmtiles = listOf("or" to orPm),
                isNightMode = night,
                useDevOnlineBasemap = false,
                language = AppLanguage.ENGLISH,
                displayMode = MapDisplayMode.CITY
            )
            assertTopOverlayStack(json, "CITY night=$night")
            val layers = parseLayers(json)
            val ids = layers.map { it.getString("id") }.toSet()

            assertTrue("CITY has rich landuse kinds", ids.any { it.contains("landuse_commercial") } && ids.any { it.contains("landuse_forest") } && ids.any { it.contains("landuse_farmland") })
            assertTrue("CITY has road casings & bridges & tunnels", ids.any { it.contains("roads_major_casing") } && ids.any { it.contains("bridge") } && ids.any { it.contains("tunnel") })
            assertTrue("CITY has railways & one-way arrows", ids.any { it.contains("railway") } && ids.any { it.contains("oneway") })
            assertTrue("CITY has 2D & 3D buildings", ids.any { it.endsWith("_buildings") } && ids.any { it.endsWith(MapStyleBuilder.LAYER_BUILDINGS_3D_SUFFIX) })
            assertTrue("CITY has landmarks & house numbers", ids.any { it.contains("landmarks") } && ids.any { it.contains("housenumbers") })
            assertTrue("CITY has vector POI icons", json.contains(MapStyleBuilder.IMAGE_POI_GAS) && json.contains(MapStyleBuilder.IMAGE_POI_CAFE))
        }
    }

    @Test
    fun driveSimpleModeLimitsLanduseAndPoisAndEnlargesRoadLabels() {
        val orPm = createDummyFile("or_simple.pmtiles")
        val cityJson = MapStyleBuilder.buildOfflineStyleJson(
            installedPmtiles = listOf("or" to orPm),
            isNightMode = false,
            useDevOnlineBasemap = false,
            language = AppLanguage.ENGLISH,
            displayMode = MapDisplayMode.CITY
        )
        for (night in listOf(false, true)) {
            val simpleJson = MapStyleBuilder.buildOfflineStyleJson(
                installedPmtiles = listOf("or" to orPm),
                isNightMode = night,
                useDevOnlineBasemap = false,
                language = AppLanguage.ENGLISH,
                displayMode = MapDisplayMode.DRIVE_SIMPLE
            )
            assertTopOverlayStack(simpleJson, "DRIVE_SIMPLE night=$night")
            val layers = parseLayers(simpleJson)
            val ids = layers.map { it.getString("id") }

            if (night) {
                assertTrue("DRIVE_SIMPLE night keeps water", ids.any { it.contains("water") })
                assertFalse("DRIVE_SIMPLE night omits water outline", ids.any { it.endsWith("_water_outline") })
                assertFalse("DRIVE_SIMPLE night omits all landuse layers", ids.any { it.contains("_landuse_") })
            } else {
                assertTrue("DRIVE_SIMPLE day keeps water & parks", ids.any { it.contains("water") } && ids.any { it.contains("landuse_park") })
            }
            assertFalse("DRIVE_SIMPLE omits residential/commercial landuse clutter", ids.any { it.contains("landuse_residential") || it.contains("landuse_commercial") })
            assertFalse("DRIVE_SIMPLE omits house numbers", ids.any { it.contains("housenumbers") })
            val poiLayer = layers.first { it.getString("id").endsWith("_label_pois") }
            val poiFilterText = poiLayer.getJSONArray("filter").toString()
            assertTrue("DRIVE_SIMPLE keeps essential fuel/EV/parking POIs",
                poiFilterText.contains("fuel") &&
                    poiFilterText.contains("charging_station") &&
                    poiFilterText.contains("parking")
            )
            if (night) {
                assertFalse("DRIVE_SIMPLE night excludes hospital POIs", poiFilterText.contains("hospital"))
            } else {
                assertTrue("DRIVE_SIMPLE day keeps hospital POIs", poiFilterText.contains("hospital"))
            }
            assertFalse("DRIVE_SIMPLE excludes restaurant/cafe/hotel/mall from POI filter",
                poiFilterText.contains("restaurant") || poiFilterText.contains("cafe") || poiFilterText.contains("hotel")
            )
        }

        // Verify DRIVE_SIMPLE road labels are larger than CITY
        val cityRoadLabel = parseLayers(cityJson).first { it.getString("id").endsWith("_label_roads_major") }
        val simpleJsonDay = MapStyleBuilder.buildOfflineStyleJson(
            installedPmtiles = listOf("or" to orPm),
            isNightMode = false,
            useDevOnlineBasemap = false,
            language = AppLanguage.ENGLISH,
            displayMode = MapDisplayMode.DRIVE_SIMPLE
        )
        val simpleRoadLabel = parseLayers(simpleJsonDay).first { it.getString("id").endsWith("_label_roads_major") }
        val cityMaxSize = cityRoadLabel.getJSONObject("layout").getJSONArray("text-size").let { it.getDouble(it.length() - 1) }
        val simpleMaxSize = simpleRoadLabel.getJSONObject("layout").getJSONArray("text-size").let { it.getDouble(it.length() - 1) }
        assertTrue("DRIVE_SIMPLE road labels ($simpleMaxSize) must be larger than CITY ($cityMaxSize)", simpleMaxSize > cityMaxSize)
    }

    @Test
    fun satelliteModeWithPacksRendersHybridRasterAndNightDimmingAndFallbackWithoutPacks() {
        val orPm = createDummyFile("or_sat_vec.pmtiles")
        val satBaseFile = createDummyFile("or_sat_base.pmtiles")
        val satMetroFile = createDummyFile("eugene-springfield_sat.pmtiles")

        val baseEntry = ImageryBuiltInCatalog.defaultStatePackEntries(
            "or", "Oregon", "اورگن", ImageryBbox(-124.6, 41.9, -116.4, 46.3)
        ).first { it.kind == ImageryPackKind.SAT_BASE }
        val metroEntry = ImageryBuiltInCatalog.defaultMetros().first { it.id == "eugene-springfield" }
        val installed = listOf(
            InstalledImageryPack(baseEntry, satBaseFile),
            InstalledImageryPack(metroEntry, satMetroFile)
        )

        // Day & Night with installed imagery packs
        for (night in listOf(false, true)) {
            val json = MapStyleBuilder.buildOfflineStyleJson(
                installedPmtiles = listOf("or" to orPm),
                isNightMode = night,
                useDevOnlineBasemap = false,
                language = AppLanguage.ENGLISH,
                displayMode = MapDisplayMode.SATELLITE,
                installedImageryPacks = installed
            )
            assertTopOverlayStack(json, "SATELLITE night=$night")
            val root = JSONObject(json)
            val sources = root.getJSONObject("sources")
            assertTrue("Has sat base raster source", sources.has("sat_base_or_sat_base"))
            assertTrue("Has sat metro raster source", sources.has("sat_metro_eugene_springfield"))

            val layers = parseLayers(json)
            val rasterLayers = layers.filter { it.getString("type") == "raster" }
            assertEquals("Two raster layers (base + metro)", 2, rasterLayers.size)

            if (night) {
                val paint = rasterLayers.first().getJSONObject("paint")
                assertEquals(0.55, paint.getDouble("raster-brightness-max"), 1e-6)
                assertEquals(-0.2, paint.getDouble("raster-saturation"), 1e-6)
            }

            // Hybrid semi-transparent road overlay
            val majorSat = layers.first { it.getString("id").endsWith("_roads_major") }
            val minorSat = layers.first { it.getString("id").endsWith("_roads_minor") }
            assertEquals("#FDE047", majorSat.getJSONObject("paint").getString("line-color"))
            assertEquals(0.55, majorSat.getJSONObject("paint").getDouble("line-opacity"), 1e-6)
            assertEquals("#FFFFFF", minorSat.getJSONObject("paint").getString("line-color"))
            assertEquals(0.35, minorSat.getJSONObject("paint").getDouble("line-opacity"), 1e-6)
        }

        // Fallback when NO satellite imagery packs are installed: must render CITY vector style
        val fallbackJson = MapStyleBuilder.buildOfflineStyleJson(
            installedPmtiles = listOf("or" to orPm),
            isNightMode = false,
            useDevOnlineBasemap = false,
            language = AppLanguage.ENGLISH,
            displayMode = MapDisplayMode.SATELLITE,
            installedImageryPacks = emptyList()
        )
        assertTopOverlayStack(fallbackJson, "SATELLITE fallback")
        val fallbackLayers = parseLayers(fallbackJson)
        assertTrue("Fallback has zero raster layers", fallbackLayers.none { it.getString("type") == "raster" })
        assertTrue("Fallback renders CITY vector landuse", fallbackLayers.any { it.getString("id").contains("landuse_commercial") })
    }

    @Test
    fun terrainModePlacesHillshadeUnderRoadsAndIncludesTrailsAndSummits() {
        val orPm = createDummyFile("or_terrain_vec.pmtiles")
        val reliefFile = createDummyFile("or_relief.pmtiles")
        val reliefEntry = ImageryBuiltInCatalog.defaultStatePackEntries(
            "or", "Oregon", "اورگن", ImageryBbox(-124.6, 41.9, -116.4, 46.3)
        ).first { it.kind == ImageryPackKind.RELIEF }

        for (night in listOf(false, true)) {
            val json = MapStyleBuilder.buildOfflineStyleJson(
                installedPmtiles = listOf("or" to orPm),
                isNightMode = night,
                useDevOnlineBasemap = false,
                language = AppLanguage.ENGLISH,
                displayMode = MapDisplayMode.TERRAIN,
                installedImageryPacks = listOf(InstalledImageryPack(reliefEntry, reliefFile))
            )
            assertTopOverlayStack(json, "TERRAIN night=$night")
            val layers = parseLayers(json)
            val reliefIdx = layers.indexOfFirst { it.getString("id").startsWith("relief_") }
            val firstRoadIdx = layers.indexOfFirst { it.getString("id").contains("_roads_") }
            val trailIdx = layers.indexOfFirst { it.getString("id").contains("_terrain_trails") }
            val gnisSummitIdx = layers.indexOfFirst { it.getString("id") == MapStyleBuilder.LAYER_TERRAIN_SUMMITS }

            assertTrue("Relief raster layer present", reliefIdx >= 0)
            assertTrue("Relief raster sits BELOW roads ($reliefIdx < $firstRoadIdx)", reliefIdx < firstRoadIdx)
            assertTrue("Dashed brown trails present", trailIdx >= 0)
            assertTrue("GNIS summits layer present", gnisSummitIdx >= 0)

            val opacity = layers[reliefIdx].getJSONObject("paint").getDouble("raster-opacity")
            assertEquals(if (night) 0.30 else 0.45, opacity, 1e-6)
        }
    }

    @Test
    fun metroCoverageAndFallbackBannersRespondToBboxAndZoom() {
        val satBaseEntry = ImageryBuiltInCatalog.defaultStatePackEntries(
            "or", "Oregon", "اورگن", ImageryBbox(-124.6, 41.9, -116.4, 46.3)
        ).first { it.kind == ImageryPackKind.SAT_BASE }
        val reliefEntry = ImageryBuiltInCatalog.defaultStatePackEntries(
            "or", "Oregon", "اورگن", ImageryBbox(-124.6, 41.9, -116.4, 46.3)
        ).first { it.kind == ImageryPackKind.RELIEF }
        val eugeneMetro = ImageryBuiltInCatalog.defaultMetros().first { it.id == "eugene-springfield" }
        val catalog = listOf(satBaseEntry, reliefEntry) + ImageryBuiltInCatalog.defaultMetros()
        val dummyFile = createDummyFile("dummy_cov.pmtiles")

        // 1. No imagery installed in SATELLITE -> fallback banner
        val noSat = ImageryCoverageResolver.resolveForViewport(
            MapDisplayMode.SATELLITE, 44.0521, -123.0868, 14.0, emptyList(), catalog
        )
        assertTrue(noSat.needsSatelliteFallbackBanner)
        assertNull(noSat.offeredMetroPack)

        // 2. No relief installed in TERRAIN -> terrain fallback banner
        val noRelief = ImageryCoverageResolver.resolveForViewport(
            MapDisplayMode.TERRAIN, 44.0521, -123.0868, 12.0, emptyList(), catalog
        )
        assertTrue(noRelief.needsTerrainFallbackBanner)

        // 3. State base installed, Eugene zoom <= 12 -> no metro prompt yet
        val baseOnly = listOf(InstalledImageryPack(satBaseEntry, dummyFile))
        val z11 = ImageryCoverageResolver.resolveForViewport(
            MapDisplayMode.SATELLITE, 44.0521, -123.0868, 11.5, baseOnly, catalog
        )
        assertFalse(z11.needsSatelliteFallbackBanner)
        assertNull(z11.offeredMetroPack)

        // 4. State base installed, Eugene zoom > 12 -> offers eugene-springfield metro
        val z14 = ImageryCoverageResolver.resolveForViewport(
            MapDisplayMode.SATELLITE, 44.0521, -123.0868, 14.0, baseOnly, catalog
        )
        assertFalse(z14.needsSatelliteFallbackBanner)
        assertEquals("eugene-springfield", z14.offeredMetroPack?.id)

        // 5. State base + Eugene metro installed, Eugene zoom 15 -> no banner, covered by metro
        val baseAndMetro = baseOnly + InstalledImageryPack(eugeneMetro, dummyFile)
        val z15Covered = ImageryCoverageResolver.resolveForViewport(
            MapDisplayMode.SATELLITE, 44.0521, -123.0868, 15.0, baseAndMetro, catalog
        )
        assertTrue(z15Covered.hasCoveringSatMetro)
        assertNull(z15Covered.offeredMetroPack)
        assertFalse(z15Covered.needsSatelliteFallbackBanner)

        // 6. Rural Oregon outside any metro bbox at zoom 14 -> no metro prompt
        val rural = ImageryCoverageResolver.resolveForViewport(
            MapDisplayMode.SATELLITE, 43.20, -119.10, 14.5, baseOnly, catalog
        )
        assertNull(rural.offeredMetroPack)
    }

    @Test
    fun imageryManifestParserParsesValidEntriesAndIgnoresMalformed() {
        val sampleJson = """
        {
          "schemaVersion": 1,
          "version": "2026.06.01",
          "packs": [
            {
              "id": "or_sat_base",
              "kind": "sat_base",
              "state": "or",
              "name": {"en": "Oregon Satellite Base", "fa": "پایه ماهواره‌ای اورگن"},
              "bbox": [-124.66, 41.89, -116.36, 46.39],
              "minzoom": 0,
              "maxzoom": 12,
              "sizeBytes": 64123456,
              "sha256": "ABCDEF0123456789",
              "url": "https://example.com/or_sat_base.pmtiles",
              "version": "2026.06.01",
              "attribution": "Imagery: USDA NAIP / USGS The National Map"
            },
            {
              "id": "eugene-springfield",
              "kind": "sat_metro",
              "state": "or",
              "name": {"en": "Eugene - Springfield", "fa": "یوجین - اسپرینگفیلد"},
              "bbox": [-123.22, 43.98, -122.90, 44.14],
              "minzoom": 13,
              "maxzoom": 16,
              "sizeBytes": 88500000,
              "sha256": "11223344",
              "url": "https://example.com/eugene-springfield_sat.pmtiles",
              "version": "2026.06.01",
              "attribution": "Imagery: USDA NAIP / USGS The National Map"
            },
            {
              "id": "or_relief",
              "kind": "relief",
              "state": "or",
              "name": {"en": "Oregon Shaded Relief", "fa": "پستی‌وبلندی اورگن"},
              "bbox": [-124.66, 41.89, -116.36, 46.39],
              "minzoom": 0,
              "maxzoom": 12,
              "sizeBytes": 41000000,
              "sha256": "99887766",
              "url": "https://example.com/or_relief.pmtiles",
              "version": "2026.06.01",
              "attribution": "Relief: USGS 3DEP"
            },
            {
              "id": "bad_entry_missing_bbox",
              "kind": "sat_base",
              "state": "or"
            }
          ]
        }
        """.trimIndent()

        val parsed = ImageryManifestParser.parseManifestJson(sampleJson)
        assertEquals(3, parsed.size)
        val satBase = parsed.first { it.id == "or_sat_base" }
        assertEquals(ImageryPackKind.SAT_BASE, satBase.kind)
        assertEquals("or_sat_base.pmtiles", satBase.fileName)
        assertEquals("abcdef0123456789", satBase.sha256)
        assertEquals(64123456L, satBase.sizeBytes)

        val metro = parsed.first { it.id == "eugene-springfield" }
        assertEquals(ImageryPackKind.SAT_METRO, metro.kind)
        assertEquals("eugene-springfield_sat.pmtiles", metro.fileName)
        assertEquals(13, metro.minzoom)
        assertEquals(16, metro.maxzoom)

        val relief = parsed.first { it.id == "or_relief" }
        assertEquals(ImageryPackKind.RELIEF, relief.kind)
        assertEquals("Relief: USGS 3DEP", relief.attribution)
    }

    @Test
    fun noaaSolarCalculatorMatchesEugeneOregonJun21AndDec21WithinThreeMinutes() {
        val eugeneLat = 44.0521
        val eugeneLon = -123.0868

        // June 21, 2026 (PDT = UTC-7): NOAA sunrise ~05:27 PDT (12:27 UTC = 747 min),
        // sunset ~21:00 PDT (04:00 UTC next day = 1680 min)
        val jun21 = NoaaSolarCalculator.computeSunriseSunsetUtcMinutes(eugeneLat, eugeneLon, 2026, 6, 21)
        assertTrue(
            "Jun 21 Eugene sunrise expected ~747 UTC min, got ${jun21.sunriseUtcMinutes}",
            abs(jun21.sunriseUtcMinutes - 747.0) <= 3.0
        )
        assertTrue(
            "Jun 21 Eugene sunset expected ~1680 UTC min, got ${jun21.sunsetUtcMinutes}",
            abs(jun21.sunsetUtcMinutes - 1680.0) <= 3.0
        )

        // December 21, 2026 (PST = UTC-8): NOAA sunrise ~07:45 PST (15:45 UTC = 945 min),
        // sunset ~16:37 PST (00:37 UTC next day = 1477 min)
        val dec21 = NoaaSolarCalculator.computeSunriseSunsetUtcMinutes(eugeneLat, eugeneLon, 2026, 12, 21)
        assertTrue(
            "Dec 21 Eugene sunrise expected ~945 UTC min, got ${dec21.sunriseUtcMinutes}",
            abs(dec21.sunriseUtcMinutes - 945.0) <= 3.0
        )
        assertTrue(
            "Dec 21 Eugene sunset expected ~1477 UTC min, got ${dec21.sunsetUtcMinutes}",
            abs(dec21.sunsetUtcMinutes - 1477.0) <= 3.0
        )

        // Verify SolarNightCalculator + twilight smooth factor at midday vs midnight in Eugene
        val noonUtc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear(); set(2026, Calendar.JUNE, 21, 20, 0, 0) // 13:00 PDT
        }.timeInMillis
        val midnightUtc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear(); set(2026, Calendar.JUNE, 21, 8, 0, 0) // 01:00 PDT
        }.timeInMillis
        assertFalse(SolarNightCalculator.isNightTime(eugeneLat, eugeneLon, noonUtc))
        assertTrue(SolarNightCalculator.isNightTime(eugeneLat, eugeneLon, midnightUtc))
        assertEquals(0f, NoaaSolarCalculator.computeTwilightNightFactor(eugeneLat, eugeneLon, noonUtc), 1e-4f)
        assertEquals(1f, NoaaSolarCalculator.computeTwilightNightFactor(eugeneLat, eugeneLon, midnightUtc), 1e-4f)
    }

    @Test
    fun androidAutoModeIsIndependentFromPhoneModeAndVehicleMarkersResolveCleanly() {
        val defaults = UserSettings()
        assertEquals(MapDisplayMode.CITY, defaults.mapDisplayMode)
        assertEquals(MapDisplayMode.DRIVE_SIMPLE, defaults.carMapDisplayMode)
        assertEquals(MapThemeMode.AUTO, defaults.themeMode)

        val custom = defaults.copy(
            mapDisplayMode = MapDisplayMode.SATELLITE,
            carMapDisplayMode = MapDisplayMode.TERRAIN,
            themeMode = MapThemeMode.NIGHT
        )
        assertEquals(MapDisplayMode.SATELLITE, custom.mapDisplayMode)
        assertEquals(MapDisplayMode.TERRAIN, custom.carMapDisplayMode)
        assertEquals(MapThemeMode.NIGHT, custom.themeMode)

        assertEquals(MapDisplayMode.CITY, MapDisplayMode.fromCode("unknown"))
        assertEquals(MapDisplayMode.DRIVE_SIMPLE, MapDisplayMode.fromCode("drive_simple"))
        assertEquals(MapDisplayMode.SATELLITE, MapDisplayMode.fromCode("satellite"))
        assertEquals(MapDisplayMode.TERRAIN, MapDisplayMode.fromCode("terrain"))

        assertEquals(MapStyleBuilder.IMAGE_USER_ARROW, VehicleMarkerBitmapFactory.resolveIconId("arrow", false))
        assertEquals(MapStyleBuilder.IMAGE_USER_ARROW_GRAY, VehicleMarkerBitmapFactory.resolveIconId("arrow", true))
        assertEquals(MapStyleBuilder.IMAGE_USER_CAR, VehicleMarkerBitmapFactory.resolveIconId("car", false))
        assertEquals(MapStyleBuilder.IMAGE_USER_CAR, VehicleMarkerBitmapFactory.resolveIconId("sedan", false))
        assertEquals(MapStyleBuilder.IMAGE_USER_CAR_GRAY, VehicleMarkerBitmapFactory.resolveIconId("sedan", true))
        assertEquals(MapStyleBuilder.IMAGE_USER_SUV, VehicleMarkerBitmapFactory.resolveIconId("suv", false))
        assertEquals(MapStyleBuilder.IMAGE_USER_SUV_GRAY, VehicleMarkerBitmapFactory.resolveIconId("suv", true))
        assertEquals(MapStyleBuilder.IMAGE_USER_MOTO, VehicleMarkerBitmapFactory.resolveIconId("motorcycle", false))
        assertEquals(MapStyleBuilder.IMAGE_USER_MOTO_GRAY, VehicleMarkerBitmapFactory.resolveIconId("motorcycle", true))
    }
}

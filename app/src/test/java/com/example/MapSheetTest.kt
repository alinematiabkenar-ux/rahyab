package com.example

import androidx.test.core.app.ApplicationProvider
import com.example.car.CarMapTypeCycler
import com.example.data.packs.ImageryBbox
import com.example.data.packs.ImageryPackEntry
import com.example.data.packs.ImageryPackKind
import com.example.data.packs.InstalledImageryPack
import com.example.data.preferences.UserPreferencesRepository
import com.example.data.preferences.UserSettings
import com.example.i18n.AppLanguage
import com.example.i18n.EnglishStrings
import com.example.i18n.PersianStrings
import com.example.i18n.stringsFor
import com.example.map.MapDetailToggle
import com.example.map.MapDetailsLayerController
import com.example.map.MapDetailsState
import com.example.map.MapDisplayMode
import com.example.map.MapExtraLayersHelper
import com.example.map.MapModePackBadge
import com.example.map.MapStyleBuilder
import com.example.map.MapTypeThumbnailGenerator
import com.example.map.ParkingOverlayLayerHelper
import com.example.ui.components.mapDetailLabel
import com.example.ui.components.mapTypeShortLabel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * S8: Comprehensive unit & Robolectric tests for the redesigned Map Type / Map Details sheet,
 * offline thumbnail cache, visibility-only MapLibre detail toggling, independent phone/car
 * DataStore persistence, Android Auto map type cycling, and EN/FA RTL localization.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MapSheetTest {

    private fun fakeImageryPack(kind: ImageryPackKind, id: String, version: String = "v1"): InstalledImageryPack {
        val file = File.createTempFile(id, ".pmtiles").apply {
            writeBytes(ByteArray(32) { 1 })
            deleteOnExit()
        }
        return InstalledImageryPack(
            entry = ImageryPackEntry(
                id = id,
                kind = kind,
                state = "or",
                nameEn = id,
                nameFa = id,
                bbox = ImageryBbox(-124.6, 41.9, -116.4, 46.3),
                minzoom = 0,
                maxzoom = 12,
                sizeBytes = 64_000_000L,
                sha256 = "",
                url = "",
                version = version,
                attribution = "USGS"
            ),
            file = file
        )
    }

    private fun fakeVectorPmtiles(code: String = "or"): Pair<String, File> {
        val f = File.createTempFile("vec_$code", ".pmtiles").apply {
            writeBytes("PMTiles0000000000000000".toByteArray())
            deleteOnExit()
        }
        return code to f
    }

    @Test
    fun mapTypesAndDetailsCounts_andPhoneVsCarDefaultsAndPersistence() = runBlocking {
        assertEquals(4, MapDisplayMode.entries.size)
        assertEquals(8, MapDetailToggle.entries.size)

        // Phone defaults vs Android Auto defaults
        val phoneDef = MapDetailsState.PHONE_DEFAULT
        val carDef = MapDetailsState.CAR_DEFAULT
        assertTrue(phoneDef.buildings3d)
        assertTrue(phoneDef.places)
        assertTrue(phoneDef.roadAlerts)
        assertFalse(phoneDef.transit)
        assertFalse(phoneDef.biking)
        assertTrue(phoneDef.parking)
        assertFalse(phoneDef.reliefShading)
        assertTrue(phoneDef.labels)

        assertFalse("Android Auto default Places must be OFF", carDef.places)
        assertTrue("Android Auto default Road alerts must be ON", carDef.roadAlerts)
        assertFalse("Android Auto default 3D buildings must be OFF", carDef.buildings3d)

        // Independent DataStore persistence for phone vs car
        val app = ApplicationProvider.getApplicationContext<RahYabApplication>()
        val repo = UserPreferencesRepository(app)
        repo.setMapDetail(MapDetailToggle.BIKING, true)
        repo.setMapDetail(MapDetailToggle.PLACES, false)
        repo.setCarMapDetail(MapDetailToggle.PLACES, true)
        repo.setCarMapDetail(MapDetailToggle.ROAD_ALERTS, false)
        repo.setCarMapDisplayMode(MapDisplayMode.DRIVE_SIMPLE)

        val saved: UserSettings = repo.settingsFlow.first()
        assertTrue(saved.mapDetails.biking)
        assertFalse(saved.mapDetails.places)
        assertTrue("Phone roadAlerts unaffected by car toggle", saved.mapDetails.roadAlerts)
        assertTrue("Car places persisted independently", saved.carMapDetails.places)
        assertFalse("Car roadAlerts persisted independently", saved.carMapDetails.roadAlerts)
        assertFalse("Car biking unaffected by phone toggle", saved.carMapDetails.biking)
        assertEquals(MapDisplayMode.DRIVE_SIMPLE, saved.carMapDisplayMode)
    }

    @Test
    fun selectingMapType_preservesRouteAndPuckLayersOfflineWithZeroStyleReloadOnDetailToggle() {
        val vectorPack = listOf(fakeVectorPmtiles("or"))
        val satPack = fakeImageryPack(ImageryPackKind.SAT_BASE, "or_sat_base")
        val reliefPack = fakeImageryPack(ImageryPackKind.RELIEF, "or_relief")
        val allImagery = listOf(satPack, reliefPack)

        for (mode in MapDisplayMode.entries) {
            val styleJson = MapStyleBuilder.buildOfflineStyleJson(
                installedPmtiles = vectorPack,
                isNightMode = false,
                useDevOnlineBasemap = false,
                language = AppLanguage.ENGLISH,
                displayMode = mode,
                installedImageryPacks = allImagery
            )
            val layers = JSONObject(styleJson).getJSONArray("layers")
            val layerIds = (0 until layers.length()).map { layers.getJSONObject(it).getString("id") }

            assertTrue("Mode $mode must preserve driven route layer", MapStyleBuilder.LAYER_DRIVEN_ROUTE in layerIds)
            assertTrue("Mode $mode must preserve primary route layer", MapStyleBuilder.LAYER_PRIMARY_ROUTE in layerIds)
            assertTrue("Mode $mode must preserve GPS arrow layer", MapStyleBuilder.LAYER_GPS_ARROW in layerIds)
            assertFalse("Offline style for $mode must never contain http://", styleJson.contains("http://"))
            assertFalse("Offline style for $mode must never contain https://", styleJson.contains("https://"))

            // Detail layers exist in CITY & SATELLITE so toggling them only flips visibility (no style reload)
            if (mode == MapDisplayMode.CITY || mode == MapDisplayMode.SATELLITE) {
                assertTrue("Mode $mode must include biking cycleways layer", layerIds.any { it.endsWith(MapDetailsLayerController.SUFFIX_BIKING_CYCLEWAYS) })
                assertTrue("Mode $mode must include biking shared paths layer", layerIds.any { it.endsWith(MapDetailsLayerController.SUFFIX_BIKING_SHARED_PATHS) })
                assertTrue("Mode $mode must include transit stations layer", layerIds.any { it.endsWith(MapDetailsLayerController.SUFFIX_TRANSIT_STATIONS) })
                assertTrue("Mode $mode must include parking POIs layer", layerIds.any { it.endsWith(MapDetailsLayerController.SUFFIX_DETAIL_PARKING_POIS) })
                assertTrue("Mode $mode must include hillshade layer for zero-reload Relief shading", layerIds.any { it.startsWith("relief_") && it.endsWith("_hillshade") })
            }
        }
    }

    @Test
    fun missingPackBadge_formatsDownloadSizeInEnglishAndPersian() {
        val badge = MapModePackBadge(
            needsDownload = true,
            estimatedSizeLabel = "65 MB",
            packId = "or_sat_base"
        )
        assertTrue(badge.needsDownload)
        assertEquals("Download 65 MB", EnglishStrings.mapTypeDownloadSizeFormat.format(badge.estimatedSizeLabel))
        assertEquals("دانلود 65 MB", PersianStrings.mapTypeDownloadSizeFormat.format(badge.estimatedSizeLabel))
    }

    @Test
    fun detailToggles_changeOnlyLayerVisibilityAndRespectSimpleModeRules() {
        // Simple mode hides Places & 3D buildings
        assertTrue(MapDetailToggle.BUILDINGS_3D.isHiddenInSimpleMode())
        assertTrue(MapDetailToggle.PLACES.isHiddenInSimpleMode())
        assertFalse(MapDetailToggle.TRANSIT.isHiddenInSimpleMode())
        assertFalse(MapDetailToggle.BIKING.isHiddenInSimpleMode())
        assertFalse(MapDetailToggle.ROAD_ALERTS.isHiddenInSimpleMode())
        assertFalse(MapDetailToggle.PARKING.isHiddenInSimpleMode())
        assertFalse(MapDetailToggle.RELIEF_SHADING.isHiddenInSimpleMode())
        assertFalse(MapDetailToggle.LABELS.isHiddenInSimpleMode())

        val allOn = MapDetailsState(
            buildings3d = true, places = true, transit = true, biking = true,
            roadAlerts = true, parking = true, reliefShading = true, labels = true
        )
        val allOff = MapDetailsState(
            buildings3d = false, places = false, transit = false, biking = false,
            roadAlerts = false, parking = false, reliefShading = false, labels = false
        )

        // 1. 3D buildings
        assertEquals(true, MapDetailsLayerController.resolveLayerVisibility("or_buildings_3d", MapDisplayMode.CITY, allOn, isMapTilted = true))
        assertEquals(false, MapDetailsLayerController.resolveLayerVisibility("or_buildings_3d", MapDisplayMode.CITY, allOff, isMapTilted = true))
        assertEquals(false, MapDetailsLayerController.resolveLayerVisibility("or_buildings_3d", MapDisplayMode.DRIVE_SIMPLE, allOn, isMapTilted = true))

        // 2. Places OFF hides POIs while keeping Landmarks visible (in non-Simple mode when Labels ON)
        val placesOffLabelsOn = allOn.withToggle(MapDetailToggle.PLACES, false)
        assertEquals(false, MapDetailsLayerController.resolveLayerVisibility("or_label_pois", MapDisplayMode.CITY, placesOffLabelsOn))
        assertEquals(true, MapDetailsLayerController.resolveLayerVisibility("or_label_landmarks", MapDisplayMode.CITY, placesOffLabelsOn))
        assertEquals(false, MapDetailsLayerController.resolveLayerVisibility("or_label_landmarks", MapDisplayMode.DRIVE_SIMPLE, allOn))

        // 3. Transit
        assertEquals(true, MapDetailsLayerController.resolveLayerVisibility("or_railways", MapDisplayMode.CITY, allOn))
        assertEquals(false, MapDetailsLayerController.resolveLayerVisibility("or_railways", MapDisplayMode.CITY, allOff))
        assertEquals(true, MapDetailsLayerController.resolveLayerVisibility("or_transit_stations", MapDisplayMode.CITY, allOn))
        assertEquals(false, MapDetailsLayerController.resolveLayerVisibility("or_transit_stations", MapDisplayMode.CITY, allOff))

        // 4. Biking
        assertEquals(true, MapDetailsLayerController.resolveLayerVisibility("or_biking_cycleways", MapDisplayMode.CITY, allOn))
        assertEquals(false, MapDetailsLayerController.resolveLayerVisibility("or_biking_shared_paths", MapDisplayMode.CITY, allOff))

        // 5. Road alerts
        assertEquals(true, MapDetailsLayerController.resolveLayerVisibility(MapDetailsLayerController.LAYER_MAP_DETAIL_ROAD_ALERTS, MapDisplayMode.CITY, allOn))
        assertEquals(false, MapDetailsLayerController.resolveLayerVisibility(MapDetailsLayerController.LAYER_MAP_DETAIL_ROAD_ALERTS, MapDisplayMode.CITY, allOff))
        assertEquals(false, MapDetailsLayerController.resolveLayerVisibility(MapStyleBuilder.LAYER_CAMERAS_SYMBOL, MapDisplayMode.CITY, allOff))
        assertEquals(false, MapDetailsLayerController.resolveLayerVisibility(MapExtraLayersHelper.LAYER_STOP_SIGNS_SYMBOL, MapDisplayMode.CITY, allOff))

        // 6. Parking
        assertEquals(true, MapDetailsLayerController.resolveLayerVisibility("or_detail_parking_pois", MapDisplayMode.CITY, allOn))
        assertEquals(false, MapDetailsLayerController.resolveLayerVisibility(ParkingOverlayLayerHelper.LAYER_DEST_PARKING_ICON, MapDisplayMode.CITY, allOff))

        // 7. Relief shading (on in Terrain even if toggle OFF; toggles freely in Default & Satellite)
        assertEquals(true, MapDetailsLayerController.resolveLayerVisibility("relief_or_hillshade", MapDisplayMode.CITY, allOn))
        assertEquals(false, MapDetailsLayerController.resolveLayerVisibility("relief_or_hillshade", MapDisplayMode.CITY, allOff))
        assertEquals(true, MapDetailsLayerController.resolveLayerVisibility("relief_or_hillshade", MapDisplayMode.TERRAIN, allOff))

        // 8. Labels
        assertEquals(true, MapDetailsLayerController.resolveLayerVisibility("or_label_roads", MapDisplayMode.CITY, allOn))
        assertEquals(false, MapDetailsLayerController.resolveLayerVisibility("or_label_roads", MapDisplayMode.CITY, allOff))
        assertEquals(false, MapDetailsLayerController.resolveLayerVisibility("or_label_places_city", MapDisplayMode.CITY, allOff))

        // Route & GPS puck layers are NEVER touched by MapDetailsLayerController
        assertNull(MapDetailsLayerController.resolveLayerVisibility(MapStyleBuilder.LAYER_PRIMARY_ROUTE, MapDisplayMode.CITY, allOff))
        assertNull(MapDetailsLayerController.resolveLayerVisibility(MapStyleBuilder.LAYER_GPS_ARROW, MapDisplayMode.CITY, allOff))
    }

    @Test
    fun thumbnailCacheKey_roundingDefaultsZoomAndFallbackOnMissingPacks() = runBlocking {
        assertEquals(252, MapTypeThumbnailGenerator.THUMBNAIL_PX)
        assertEquals(15.0, MapTypeThumbnailGenerator.zoomForMode(MapDisplayMode.CITY), 0.001)
        assertEquals(15.0, MapTypeThumbnailGenerator.zoomForMode(MapDisplayMode.SATELLITE), 0.001)
        assertEquals(12.0, MapTypeThumbnailGenerator.zoomForMode(MapDisplayMode.TERRAIN), 0.001)
        assertEquals(15.0, MapTypeThumbnailGenerator.zoomForMode(MapDisplayMode.DRIVE_SIMPLE), 0.001)

        // Default center falls back to Eugene, OR
        assertEquals(44.0521 to -123.0868, MapTypeThumbnailGenerator.normalizeCenter(null, null))
        assertEquals(44.0521 to -123.0868, MapTypeThumbnailGenerator.normalizeCenter(0.0, 0.0))

        // Cache key changes on theme, pack version, mode, or 0.01 deg center move; stable under tiny jitter
        val keyBase = MapTypeThumbnailGenerator.buildCacheKey(MapDisplayMode.CITY, false, "or:100:1|", 44.0521, -123.0868)
        val keyTinyJitter = MapTypeThumbnailGenerator.buildCacheKey(MapDisplayMode.CITY, false, "or:100:1|", 44.0539, -123.0881)
        val keyNight = MapTypeThumbnailGenerator.buildCacheKey(MapDisplayMode.CITY, true, "or:100:1|", 44.0521, -123.0868)
        val keyNewPack = MapTypeThumbnailGenerator.buildCacheKey(MapDisplayMode.CITY, false, "or:200:2|sat:v2", 44.0521, -123.0868)
        val keyMoved = MapTypeThumbnailGenerator.buildCacheKey(MapDisplayMode.CITY, false, "or:100:1|", 44.0821, -123.0868)
        val keyOtherMode = MapTypeThumbnailGenerator.buildCacheKey(MapDisplayMode.TERRAIN, false, "or:100:1|", 44.0521, -123.0868)

        assertEquals("Sub-0.01 deg jitter must reuse cached thumbnail", keyBase, keyTinyJitter)
        assertNotEquals("Night theme must invalidate cache key", keyBase, keyNight)
        assertNotEquals("Pack version change must invalidate cache key", keyBase, keyNewPack)
        assertNotEquals("Center move >= 0.01 deg must invalidate cache key", keyBase, keyMoved)
        assertNotEquals("Different mode must use distinct cache key", keyBase, keyOtherMode)

        // Fallback when imagery pack is missing or no vector packs are installed
        val vec = listOf(fakeVectorPmtiles("or"))
        assertTrue(MapTypeThumbnailGenerator.shouldUseFallbackInsteadOfSnapshot(MapDisplayMode.SATELLITE, vec, false, missingImageryPack = true))
        assertFalse(MapTypeThumbnailGenerator.shouldUseFallbackInsteadOfSnapshot(MapDisplayMode.CITY, vec, false, missingImageryPack = false))
        assertTrue(MapTypeThumbnailGenerator.shouldUseFallbackInsteadOfSnapshot(MapDisplayMode.CITY, emptyList(), false, missingImageryPack = false))

        val app = ApplicationProvider.getApplicationContext<RahYabApplication>()
        val fallbackRes = MapTypeThumbnailGenerator.getOrRenderThumbnail(
            context = app,
            mode = MapDisplayMode.SATELLITE,
            isNightMode = false,
            language = AppLanguage.ENGLISH,
            installedPmtiles = vec,
            installedImageryPacks = emptyList(),
            useDevOnlineBasemap = false,
            centerLat = 44.0521,
            centerLon = -123.0868,
            missingImageryPack = true
        )
        assertEquals(MapTypeThumbnailGenerator.ThumbnailStatus.FALLBACK, fallbackRes.status)
        assertNull(fallbackRes.bitmap)
    }

    @Test
    fun androidAutoMapTypeCycler_skipsMissingPacksAndFormatsToast() {
        val sat = fakeImageryPack(ImageryPackKind.SAT_BASE, "or_sat_base")
        val relief = fakeImageryPack(ImageryPackKind.RELIEF, "or_relief")

        // All packs installed: Default -> Satellite -> Terrain -> Simple -> Default
        val all = listOf(sat, relief)
        assertEquals(MapDisplayMode.SATELLITE, CarMapTypeCycler.nextAvailableMode(MapDisplayMode.CITY, all))
        assertEquals(MapDisplayMode.TERRAIN, CarMapTypeCycler.nextAvailableMode(MapDisplayMode.SATELLITE, all))
        assertEquals(MapDisplayMode.DRIVE_SIMPLE, CarMapTypeCycler.nextAvailableMode(MapDisplayMode.TERRAIN, all))
        assertEquals(MapDisplayMode.CITY, CarMapTypeCycler.nextAvailableMode(MapDisplayMode.DRIVE_SIMPLE, all))

        // Only relief installed: skips Satellite
        assertEquals(MapDisplayMode.TERRAIN, CarMapTypeCycler.nextAvailableMode(MapDisplayMode.CITY, listOf(relief)))
        assertEquals(MapDisplayMode.DRIVE_SIMPLE, CarMapTypeCycler.nextAvailableMode(MapDisplayMode.TERRAIN, listOf(relief)))

        // Only satellite installed: skips Terrain
        assertEquals(MapDisplayMode.SATELLITE, CarMapTypeCycler.nextAvailableMode(MapDisplayMode.CITY, listOf(sat)))
        assertEquals(MapDisplayMode.DRIVE_SIMPLE, CarMapTypeCycler.nextAvailableMode(MapDisplayMode.SATELLITE, listOf(sat)))

        // No imagery packs installed: alternates Default <-> Simple
        assertEquals(MapDisplayMode.DRIVE_SIMPLE, CarMapTypeCycler.nextAvailableMode(MapDisplayMode.CITY, emptyList()))
        assertEquals(MapDisplayMode.CITY, CarMapTypeCycler.nextAvailableMode(MapDisplayMode.DRIVE_SIMPLE, emptyList()))

        // CarToast text localized in EN & FA
        val toastEn = CarMapTypeCycler.formatModeToastText(MapDisplayMode.TERRAIN, AppLanguage.ENGLISH)
        val toastFa = CarMapTypeCycler.formatModeToastText(MapDisplayMode.TERRAIN, AppLanguage.PERSIAN)
        assertTrue(toastEn.contains("Terrain"))
        assertTrue(toastFa.contains("پستی‌وبلندی"))
    }

    @Test
    fun persianStringsAndRtl_allMapSheetLabelsAreLocalizedInPersian() {
        val fa = stringsFor(AppLanguage.PERSIAN)
        val en = stringsFor(AppLanguage.ENGLISH)
        val persianRegex = Regex("[\\u0600-\\u06FF]")

        assertEquals(true, AppLanguage.PERSIAN.isRtl)
        assertEquals(false, AppLanguage.ENGLISH.isRtl)

        assertEquals("نوع نقشه", fa.mapSheetSectionType)
        assertEquals("جزئیات نقشه", fa.mapSheetSectionDetails)
        assertEquals("پیش‌فرض", fa.mapTypeDefaultLabel)
        assertEquals("ماهواره‌ای", fa.mapTypeSatelliteLabel)
        assertEquals("پستی‌وبلندی", fa.mapTypeTerrainLabel)
        assertEquals("ساده", fa.mapTypeSimpleLabel)
        assertEquals("نوع نقشه", fa.carActionMapType)

        val allFaLabels = buildList {
            add(fa.mapSheetSectionType)
            add(fa.mapSheetSectionDetails)
            add(fa.mapDetailHiddenInSimpleMode)
            MapDisplayMode.entries.forEach { add(mapTypeShortLabel(it, fa)) }
            MapDetailToggle.entries.forEach { add(mapDetailLabel(it, fa)) }
        }
        allFaLabels.forEach { label ->
            assertTrue("Expected Persian characters in '$label'", persianRegex.containsMatchIn(label))
        }

        // All 8 detail labels distinct in both EN and FA
        assertEquals(8, MapDetailToggle.entries.map { mapDetailLabel(it, en) }.toSet().size)
        assertEquals(8, MapDetailToggle.entries.map { mapDetailLabel(it, fa) }.toSet().size)
    }
}

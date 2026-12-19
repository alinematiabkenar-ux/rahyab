package com.example

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.example.data.packs.BuildingDetailRecord
import com.example.data.packs.BuildingHeightSource
import com.example.data.packs.BuildingsQueryOutcome
import com.example.map.OutdoorOverlayLayerHelper
import com.example.data.packs.TopoBuildingsPackManager
import com.example.data.packs.TopoBuildingsPackReader
import com.example.data.packs.TopoQueryOutcome
import com.example.data.preferences.UserSettings
import com.example.i18n.DistanceUnit
import com.example.i18n.EnglishStrings
import com.example.i18n.PersianStrings
import com.example.map.BuildingsDetailOverlayLayerHelper
import com.example.map.TopoOverlayLayerHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
class TopoBuildingsTask06Test {

    private fun locateDistFile(relative: String): File? {
        val candidates = listOf(
            File(relative),
            File("../$relative"),
            File("/app/$relative")
        )
        return candidates.firstOrNull { it.isFile && it.length() > 1024L }
    }

    @Test
    fun realOregonTopoPilotDbLoadsFiltersZoomAndConvertsUnitsCleanly() {
        val topoFile = locateDistFile("enhancement-pipeline/dist/topo_candidates/or_topo_eugene_pilot.db")
        assertNotNull("Expected dry-run or_topo_eugene_pilot.db on disk", topoFile)

        val reader = TopoBuildingsPackReader(BundledSQLiteDriver())
        val pack = reader.validateAndReadTopoMeta(topoFile!!, TopoBuildingsPackManager.OREGON_TOPO_PACK_ID)
        assertNotNull("Topo pilot DB failed validation", pack)
        assertTrue(pack!!.isSample)
        assertEquals("NAVD88", pack.verticalDatum)
        assertEquals(750, pack.contourCount)
        assertEquals(146, pack.indexContourCount)
        assertTrue(pack.validationSamples.isNotEmpty())

        // Zoom 11 returns index contours only; zoom 15 returns index + intermediate
        val z11 = reader.queryContoursInBounds(pack, 43.96, 44.04, -123.16, -123.02, maxZoom = 11.5)
        assertTrue(z11 is TopoQueryOutcome.Contours)
        val z11Items = (z11 as TopoQueryOutcome.Contours).items
        assertTrue(z11Items.isNotEmpty())
        assertTrue(z11Items.all { it.isIndex })

        val z15 = reader.queryContoursInBounds(pack, 43.96, 44.04, -123.16, -123.02, maxZoom = 15.0)
        assertTrue(z15 is TopoQueryOutcome.Contours)
        val z15Items = (z15 as TopoQueryOutcome.Contours).items
        assertTrue(z15Items.any { !it.isIndex })
        assertTrue(z15Items.all { TopoBuildingsPackReader.isExactFeetToMetersMatch(it.elevationFt, it.elevationM) })

        // Elevation labels respect imperial vs metric setting
        val first = z11Items.first()
        assertTrue(TopoOverlayLayerHelper.formatElevationLabel(first, DistanceUnit.IMPERIAL).endsWith("ft"))
        assertTrue(TopoOverlayLayerHelper.formatElevationLabel(first, DistanceUnit.METRIC).endsWith("m"))

        // Outside sample area returns OutsideSampleArea cleanly (no fake contours)
        val outside = reader.queryContoursInBounds(pack, 45.4, 45.6, -122.8, -122.5, maxZoom = 15.0)
        assertTrue(outside is TopoQueryOutcome.OutsideSampleArea)
    }

    @Test
    fun realOregonBuildingsPilotDbSeparatesEstimatedAndMissingAndNeverExtrudesMissing() {
        val bldgFile = locateDistFile("enhancement-pipeline/dist/buildings_candidates/or_buildings_eugene_pilot.db")
        assertNotNull("Expected dry-run or_buildings_eugene_pilot.db on disk", bldgFile)

        val reader = TopoBuildingsPackReader(BundledSQLiteDriver())
        val pack = reader.validateAndReadBuildingsMeta(bldgFile!!, TopoBuildingsPackManager.OREGON_BUILDINGS_PACK_ID)
        assertNotNull("Buildings pilot DB failed validation", pack)
        assertTrue(pack!!.isSample)
        assertEquals(0, pack.measuredCount) // Eugene PDD GIS provides FloorNo only — honestly labeled!
        assertTrue(pack.estimatedCount > 1000)
        assertTrue(pack.missingCount > 500)

        val res = reader.queryBuildingsInBounds(pack, 44.038, 44.056, -123.102, -123.062)
        assertTrue(res is BuildingsQueryOutcome.Buildings)
        val items = (res as BuildingsQueryOutcome.Buildings).items
        assertTrue(items.isNotEmpty())
        items.filter { it.heightSource == BuildingHeightSource.MISSING }.forEach {
            assertNull("Missing height must stay NULL", it.heightM)
            assertFalse("Missing height must never extrude", it.canExtrude3d())
        }
        items.filter { it.heightSource == BuildingHeightSource.ESTIMATED_FROM_FLOORS }.forEach {
            assertTrue("Estimated height must be flagged estimated", it.isEstimated)
            assertTrue(it.canExtrude3d())
        }

        // Outside Downtown Eugene/UO sample leaves ordinary base buildings untouched
        val outside = reader.queryBuildingsInBounds(pack, 45.4, 45.6, -122.8, -122.5)
        assertTrue(outside is BuildingsQueryOutcome.OutsideSampleArea)
    }

    @Test
    fun parentWithChildPartsDeduplicatesAndRenderModeHandlesGuidanceAndLowGpu() {
        val parent = BuildingDetailRecord(
            id = 1L, sourceId = "overture", sourceFeatureId = "p1", parentBuildingId = "",
            isPart = false, hasParts = true, name = "Hall", buildingClass = "university",
            ownerGroup = "", floors = 4, heightM = 18.0, minHeightM = 0.0,
            heightSource = BuildingHeightSource.MEASURED_METERS, isEstimated = false,
            sourceDate = "2026-12-16", geomType = "Polygon", geometryJson = "[]",
            minLat = 44.04, minLon = -123.08, maxLat = 44.041, maxLon = -123.079
        )
        val child = parent.copy(
            id = 2L, sourceFeatureId = "c1", parentBuildingId = "p1",
            isPart = true, hasParts = false, heightM = 24.0, minHeightM = 6.0,
            heightSource = BuildingHeightSource.MEASURED_PART_METERS
        )
        val missing = parent.copy(
            id = 3L, sourceFeatureId = "m1", hasParts = false,
            heightM = null, heightSource = BuildingHeightSource.MISSING, isEstimated = false
        )

        val extrudable = BuildingsDetailOverlayLayerHelper.selectExtrudableRecords(listOf(parent, child, missing))
        assertEquals(listOf(2L), extrudable.map { it.id })

        // Free-drive healthy GPU inside coverage -> 3D+2D detail replaces base 3D
        val detailMode = BuildingsDetailOverlayLayerHelper.resolveRenderMode(
            enabled = true, hasPack = true, coversViewport = true,
            isActiveGuidance = false, lowGpuFallback = false
        )
        assertEquals(BuildingsDetailOverlayLayerHelper.RenderMode.DETAIL_3D_AND_2D, detailMode)
        assertTrue(BuildingsDetailOverlayLayerHelper.shouldSuppressBaseBuildings3d(detailMode))

        // Active driving guidance OR low-GPU fallback -> 2D only (never occludes driver/lanes/exit/route)
        val guidanceMode = BuildingsDetailOverlayLayerHelper.resolveRenderMode(
            enabled = true, hasPack = true, coversViewport = true,
            isActiveGuidance = true, lowGpuFallback = false
        )
        assertEquals(BuildingsDetailOverlayLayerHelper.RenderMode.FLAT_2D_ONLY, guidanceMode)
        assertFalse(BuildingsDetailOverlayLayerHelper.shouldSuppressBaseBuildings3d(guidanceMode))

        val lowGpuMode = BuildingsDetailOverlayLayerHelper.resolveRenderMode(
            enabled = true, hasPack = true, coversViewport = true,
            isActiveGuidance = false, lowGpuFallback = true
        )
        assertEquals(BuildingsDetailOverlayLayerHelper.RenderMode.FLAT_2D_ONLY, lowGpuMode)

        // Outside coverage or disabled -> HIDDEN (ordinary base buildings preserved)
        assertEquals(
            BuildingsDetailOverlayLayerHelper.RenderMode.HIDDEN,
            BuildingsDetailOverlayLayerHelper.resolveRenderMode(true, true, false, false, false)
        )
    }

    @Test
    fun managerHandlesImportCorruptRollbackRecoveryAndDeleteIndependently() {
        val topoFile = locateDistFile("enhancement-pipeline/dist/topo_candidates/or_topo_eugene_pilot.db")!!
        val bldgFile = locateDistFile("enhancement-pipeline/dist/buildings_candidates/or_buildings_eugene_pilot.db")!!
        val topoDir = Files.createTempDirectory("rahyab_topo_test").toFile()
        val bldgDir = Files.createTempDirectory("rahyab_bldg_test").toFile()
        try {
            val mgr = TopoBuildingsPackManager(
                context = null,
                reader = TopoBuildingsPackReader(BundledSQLiteDriver()),
                topoDirOverride = topoDir,
                buildingsDirOverride = bldgDir,
                availableBytesProvider = { 500L * 1024L * 1024L }
            )
            // Import topo alone
            assertTrue(topoFile.inputStream().use { mgr.importTopoStream(it, incomingSizeBytes = topoFile.length()) }.isSuccess)
            assertNotNull(mgr.installedTopoPack.value)
            assertNull(mgr.installedBuildingsPack.value)

            // Corrupt update rejected; existing topo pack stays intact
            val badBytes = ByteArray(2048) { 0x42 }
            assertTrue(badBytes.inputStream().use { mgr.importTopoStream(it, incomingSizeBytes = badBytes.size.toLong()) }.isFailure)
            assertNotNull(mgr.installedTopoPack.value)

            // Import buildings independently
            assertTrue(bldgFile.inputStream().use { mgr.importBuildingsStream(it, incomingSizeBytes = bldgFile.length()) }.isSuccess)
            assertNotNull(mgr.installedBuildingsPack.value)

            // Deleting topo does not touch buildings
            assertTrue(mgr.deleteTopoPack())
            assertNull(mgr.installedTopoPack.value)
            assertNotNull(mgr.installedBuildingsPack.value)

            // Simulate leftover .bak crash recovery on buildings
            val target = File(bldgDir, "${TopoBuildingsPackManager.OREGON_BUILDINGS_PACK_ID}.db")
            val bak = File(bldgDir, "${target.name}.bak")
            target.renameTo(bak)
            mgr.recoverAndScan()
            assertTrue(target.exists())
            assertNotNull(mgr.installedBuildingsPack.value)

            // Clean delete
            assertTrue(mgr.deleteBuildingsPack())
            assertNull(mgr.installedBuildingsPack.value)
        } finally {
            topoDir.deleteRecursively()
            bldgDir.deleteRecursively()
        }
    }

    @Test
    fun togglesDefaultOffAvoidDoubleShadingUseRestrainedNightPaletteAndLocalizeEnFa() {
        val defaults = UserSettings()
        assertFalse(defaults.outdoorOverlayEnabled)
        assertFalse(defaults.topoDetailEnabled)
        assertFalse(defaults.buildingsDetailEnabled)

        // Avoid double hillshade shading whenever regional relief PMTiles already cover viewport
        assertTrue(TopoOverlayLayerHelper.shouldSuppressExtraHillshade(hasCoveringRelief = true))
        assertFalse(TopoOverlayLayerHelper.shouldSuppressExtraHillshade(hasCoveringRelief = false))

        // Restrained night palette differs from day palette and stays softer
        val day = TopoOverlayLayerHelper.paletteFor(isNightMode = false)
        val night = TopoOverlayLayerHelper.paletteFor(isNightMode = true)
        assertNotEquals(day.indexColor, night.indexColor)
        assertTrue(night.indexOpacity < day.indexOpacity)

        // Outdoor, Topo, and Buildings work independently and together
        val combinations = listOf(
            Triple(false, false, false),
            Triple(true, false, false),
            Triple(false, true, false),
            Triple(false, false, true),
            Triple(true, true, true)
        )
        for ((outOn, topoOn, bldgOn) in combinations) {
            assertEquals(outOn, OutdoorOverlayLayerHelper.shouldShowOverlay(outOn, isActiveGuidance = false, hasInstalledPack = true))
            assertEquals(topoOn, TopoOverlayLayerHelper.shouldShowTopo(topoOn, hasInstalledPack = true, coversViewport = true))
            val expectedBldg = if (bldgOn) BuildingsDetailOverlayLayerHelper.RenderMode.DETAIL_3D_AND_2D else BuildingsDetailOverlayLayerHelper.RenderMode.HIDDEN
            assertEquals(expectedBldg, BuildingsDetailOverlayLayerHelper.resolveRenderMode(bldgOn, true, true, false, false))
        }

        // EN and FA strings populated and distinct
        val pairs = listOf(
            EnglishStrings.topoSectionTitle to PersianStrings.topoSectionTitle,
            EnglishStrings.topoToggleLabel to PersianStrings.topoToggleLabel,
            EnglishStrings.buildingsSectionTitle to PersianStrings.buildingsSectionTitle,
            EnglishStrings.buildingsToggleLabel to PersianStrings.buildingsToggleLabel,
            EnglishStrings.buildingsEstimatedLabel to PersianStrings.buildingsEstimatedLabel,
            EnglishStrings.buildingsMissingLabel to PersianStrings.buildingsMissingLabel
        )
        pairs.forEach { (en, fa) ->
            assertTrue(en.isNotBlank())
            assertTrue(fa.isNotBlank())
            assertNotEquals(en, fa)
        }
    }
}

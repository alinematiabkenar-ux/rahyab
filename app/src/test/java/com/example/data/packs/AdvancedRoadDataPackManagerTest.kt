package com.example.data.packs

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.RobolectricSqliteTestDriver
import com.example.data.online.ValidatedInternetGate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AdvancedRoadDataPackManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private val testDriver = RobolectricSqliteTestDriver()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ValidatedInternetGate.clearForTest()
        File(context.filesDir, "enhancement_packs").deleteRecursively()
    }

    @After
    fun tearDown() {
        ValidatedInternetGate.clearForTest()
        File(context.filesDir, "enhancement_packs").deleteRecursively()
    }

    @Test
    fun `parses enhancement manifest with split parts and metadata accurately`() {
        val manifestJson = """
            {
              "schema_version": "1",
              "pack_format": "rahyab_advanced_roads_v1",
              "packs": [
                {
                  "id": "or_advanced_roads",
                  "region_id": "or",
                  "name_en": "Oregon Advanced Road Data",
                  "name_fa": "داده‌های پیشرفته جاده‌های اورگن",
                  "filename": "or_advanced_roads.db",
                  "version": "2026.12.18",
                  "schema_version": "1",
                  "pack_format": "rahyab_advanced_roads_v1",
                  "built_at_utc": "2026-12-18T00:00:00Z",
                  "size_bytes": 30371840,
                  "sha256": "abc123",
                  "download_url": "https://example.invalid/or_advanced_roads.db",
                  "counts": {
                    "road_segments": 69232,
                    "traffic_signals": 2362,
                    "highway_exits": 2937,
                    "road_restrictions": 46
                  },
                  "parts": [
                    { "part_index": 1, "filename": "or_advanced_roads.db.part001", "size_bytes": 1000, "sha256": "p1", "download_url": "https://example.invalid/p1" },
                    { "part_index": 0, "filename": "or_advanced_roads.db.part000", "size_bytes": 2000, "sha256": "p0", "download_url": "https://example.invalid/p0" }
                  ],
                  "datasets": [
                    {
                      "dataset_id": "odot_signals",
                      "source_agency": "ODOT",
                      "dataset_name": "ODOT Signals",
                      "source_pub_date": "2026-01-01",
                      "license": "Public Domain",
                      "attribution": "ODOT",
                      "records_downloaded": 1458,
                      "records_accepted": 1447,
                      "records_rejected": 11
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val parsed = AdvancedRoadManifestParser.parseManifestJson(manifestJson)
        assertEquals(1, parsed.size)
        val entry = parsed[0]
        assertEquals("or", entry.regionId)
        assertEquals(69232, entry.counts.roadSegments)
        assertEquals(2362, entry.counts.trafficSignals)
        assertEquals(2, entry.parts.size)
        assertEquals(0, entry.parts[0].partIndex)
        assertEquals(1, entry.parts[1].partIndex)
        assertEquals(1, entry.datasets.size)
        assertEquals(11, entry.datasets[0].recordsRejected)
    }

    @Test
    fun `manifest refresh performs zero HTTP requests when offline and defers retry key`() = runBlocking {
        ValidatedInternetGate.testValidatedOverride = false
        val mgr = AdvancedRoadDataPackManager(context, testDriver)
        val result = mgr.refreshManifest("invalid-owner", "invalid-repo")
        assertTrue(result.isSuccess)
        assertEquals(0, result.getOrNull())
        assertTrue(ValidatedInternetGate.KEY_ENHANCEMENT_MANIFEST in ValidatedInternetGate.pendingKeysSnapshot())
    }

    @Test
    fun `imports valid pack DB via SAF URI, detects version updates, rejects corrupt or mismatched region, and deletes cleanly`() = runBlocking {
        val mgr = AdvancedRoadDataPackManager(context, testDriver)
        val validOrFile = createMinimalPackDb(tempFolder.newFile("sample_or.db"), regionId = "or", version = "2026.01.01")
        val importResult = mgr.importLocalPack("or", Uri.fromFile(validOrFile))
        assertTrue(importResult.isSuccess)
        val installed = importResult.getOrNull()!!
        assertEquals("or", installed.entry.regionId)
        assertEquals("2026.01.01", installed.installedVersion)
        assertEquals(1, mgr.installedPacks.value.size)

        val newerEntry = installed.entry.copy(version = "2026.12.18", sha256 = "deadbeef")
        assertTrue(mgr.hasUpdateAvailable(newerEntry))
        assertFalse(mgr.hasUpdateAvailable(newerEntry.copy(version = "2026.01.01")))

        val waFile = createMinimalPackDb(tempFolder.newFile("sample_wa.db"), regionId = "wa", version = "2026.01.01")
        val wrongRegion = mgr.importLocalPack("or", Uri.fromFile(waFile))
        assertTrue(wrongRegion.isFailure)

        val badFile = tempFolder.newFile("corrupt.db").apply { writeText("corrupt-bytes") }
        val corruptRes = mgr.importLocalPack("or", Uri.fromFile(badFile))
        assertTrue(corruptRes.isFailure)

        mgr.deletePack(installed.entry)
        assertTrue(mgr.installedPacks.value.isEmpty())
        assertFalse(File(mgr.enhancementDir, "or_advanced_roads.db").exists())
        assertNotNull(mgr.reader)
    }

    private fun createMinimalPackDb(file: File, regionId: String, version: String): File {
        if (file.exists()) file.delete()
        val conn = testDriver.open(file.absolutePath)
        try {
            listOf(
                "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
                "CREATE TABLE datasets (dataset_id TEXT PRIMARY KEY, source_agency TEXT NOT NULL, dataset_name TEXT NOT NULL, source_pub_date TEXT, license TEXT NOT NULL, attribution TEXT NOT NULL, records_downloaded INTEGER NOT NULL, records_accepted INTEGER NOT NULL, records_rejected INTEGER NOT NULL)",
                "CREATE TABLE road_segments (id INTEGER PRIMARY KEY, dataset_id TEXT NOT NULL, source_record_id TEXT, source_pub_date TEXT, road_name TEXT, route_ref TEXT, road_identifier TEXT, functional_class TEXT, highway_type TEXT, is_ramp INTEGER NOT NULL DEFAULT 0, oneway TEXT, travel_direction TEXT, bearing_deg REAL, z_level_start INTEGER, z_level_end INTEGER, speed_limit_mph INTEGER, through_lanes INTEGER, turn_lanes TEXT, polyline TEXT NOT NULL, min_lat REAL NOT NULL, min_lon REAL NOT NULL, max_lat REAL NOT NULL, max_lon REAL NOT NULL, confidence REAL NOT NULL DEFAULT 0.8)",
                "CREATE VIRTUAL TABLE road_segments_rtree USING rtree(id, min_lon, max_lon, min_lat, max_lat)",
                "CREATE TABLE traffic_signals (id INTEGER PRIMARY KEY, dataset_id TEXT NOT NULL, source_record_id TEXT, source_pub_date TEXT, lat REAL NOT NULL, lon REAL NOT NULL, location_desc TEXT, road_identifier TEXT, signal_type TEXT, control_type TEXT, travel_direction TEXT, direction_deg REAL, is_ramp_terminal INTEGER NOT NULL DEFAULT 0, is_verified_active INTEGER NOT NULL DEFAULT 1, confidence REAL NOT NULL DEFAULT 0.9)",
                "CREATE VIRTUAL TABLE traffic_signals_rtree USING rtree(id, min_lon, max_lon, min_lat, max_lat)",
                "CREATE TABLE highway_exits (id INTEGER PRIMARY KEY, dataset_id TEXT NOT NULL, source_record_id TEXT, source_pub_date TEXT, lat REAL NOT NULL, lon REAL NOT NULL, road_identifier TEXT, highway_name TEXT, highway_number TEXT, exit_number TEXT, connection_name TEXT, ramp_type TEXT, milepoint REAL, travel_direction TEXT, bearing_deg REAL, confidence REAL NOT NULL DEFAULT 0.85)",
                "CREATE VIRTUAL TABLE highway_exits_rtree USING rtree(id, min_lon, max_lon, min_lat, max_lat)",
                "CREATE TABLE road_restrictions (id INTEGER PRIMARY KEY, dataset_id TEXT NOT NULL, source_record_id TEXT, source_pub_date TEXT, lat REAL NOT NULL, lon REAL NOT NULL, road_identifier TEXT, category TEXT, max_height_meters REAL, max_weight_tons REAL, max_width_meters REAL, is_one_lane INTEGER NOT NULL DEFAULT 0, description TEXT, confidence REAL NOT NULL DEFAULT 0.85)",
                "CREATE VIRTUAL TABLE road_restrictions_rtree USING rtree(id, min_lon, max_lon, min_lat, max_lat)",
                "INSERT INTO meta VALUES ('pack_format', '${AdvancedRoadManifestParser.PACK_FORMAT_V1}'), ('schema_version', '1'), ('region_id', '$regionId'), ('build_version', '$version'), ('built_at_utc', '2026-12-18T00:00:00Z')"
            ).forEach { sql ->
                val stmt = conn.prepare(sql)
                try { stmt.step() } finally { stmt.close() }
            }
        } finally {
            conn.close()
        }
        return file
    }
}

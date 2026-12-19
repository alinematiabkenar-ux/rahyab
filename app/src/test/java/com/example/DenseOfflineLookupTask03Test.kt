package com.example

import com.example.data.packs.AdvancedRoadCounts
import com.example.data.packs.AdvancedRoadDataMatcher
import com.example.data.packs.AdvancedRoadDataReader
import com.example.data.packs.AdvancedRoadManifestParser
import com.example.data.packs.AdvancedRoadPackEntry
import com.example.data.packs.AdvancedRoadSignalRecord
import com.example.data.packs.InstalledAdvancedRoadPack
import com.example.navigation.AdvancedRoadCorridorEnricher
import com.example.navigation.LatLon
import com.example.navigation.OfflineRoute
import com.example.navigation.ValhallaPolylineAndGeo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DenseOfflineLookupTask03Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun findsIntendedSpeedAfter2600DistractorsAcrossRandomInsertionOrders() {
        val targetLat = 44.0520
        val targetLon = -123.0880
        val targetPoly = encodeLine(LatLon(targetLat, targetLon - 0.0005), LatLon(targetLat, targetLon + 0.0005))

        for (seed in listOf(7, 42, 999)) {
            val dbFile = tempFolder.newFile("dense_$seed.db")
            val rng = Random(seed)
            val rows = mutableListOf<SegRow>()
            // 1,600 null-speed distractors + 1,000 speed-bearing off-route distractors
            for (i in 0 until 1600) {
                val lat = targetLat + rng.nextDouble(-0.005, 0.005)
                val lon = targetLon + rng.nextDouble(-0.005, 0.005)
                rows.add(
                    SegRow(
                        datasetId = "null_distractor", sourceId = "n$i", name = "Alley $i",
                        isRamp = false, oneway = "BOTH", bearing = 90.0, zLevel = 0,
                        speedMph = null,
                        poly = encodeLine(LatLon(lat, lon), LatLon(lat, lon + 0.0004)),
                        minLat = lat, maxLat = lat, minLon = lon, maxLon = lon + 0.0004
                    )
                )
            }
            for (i in 0 until 1000) {
                val lat = targetLat + 0.001 + rng.nextDouble(0.0, 0.004)
                val lon = targetLon + rng.nextDouble(-0.005, 0.005)
                rows.add(
                    SegRow(
                        datasetId = "speed_distractor", sourceId = "s$i", name = "Side $i",
                        isRamp = false, oneway = "BOTH", bearing = 90.0, zLevel = 0,
                        speedMph = 25,
                        poly = encodeLine(LatLon(lat, lon), LatLon(lat, lon + 0.0004)),
                        minLat = lat, maxLat = lat, minLon = lon, maxLon = lon + 0.0004
                    )
                )
            }
            val target = SegRow(
                datasetId = "odot_speed", sourceId = "target_main", name = "Franklin Blvd",
                isRamp = false, oneway = "FT", bearing = 90.0, zLevel = 0,
                speedMph = 45, poly = targetPoly,
                minLat = targetLat, maxLat = targetLat,
                minLon = targetLon - 0.0005, maxLon = targetLon + 0.0005
            )
            // Force target after > 2,500 rows in seed 7, shuffled in others
            if (seed == 7) rows.add(target) else {
                rows.add(target)
                rows.shuffle(rng)
            }

            createTestPack(dbFile, regionId = "or", segments = rows, signals = emptyList())
            val reader = readerFor(listOf(dbFile to "or"))
            val route = OfflineRoute(
                id = "dense_test_$seed",
                summaryLabel = "Franklin Blvd",
                shape = listOf(LatLon(targetLat, targetLon - 0.0003), LatLon(targetLat, targetLon + 0.0003)),
                distanceMeters = 50.0,
                durationSeconds = 4.0,
                maneuvers = emptyList(),
                speedLimitsByShapeIndex = emptyMap()
            )
            val filled = AdvancedRoadCorridorEnricher.fillMissingSpeedLimits(route, reader)
            assertEquals("seed=$seed must find 45 mph target without truncation", 45, filled[0])

            // Compare directly against exhaustive brute-force match over all rows
            val allSpeedSegs = reader.querySpeedSegmentsInBoundsPaged(
                targetLat - 0.01, targetLat + 0.01, targetLon - 0.01, targetLon + 0.01, pageSize = 200
            ).items
            val exhaustive = AdvancedRoadDataMatcher.matchSpeedLimitMph(
                lat = targetLat, lon = targetLon, bearingDeg = 90f, candidates = allSpeedSegs
            )?.speedLimitMph
            assertEquals(exhaustive, filled[0])
        }
    }

    @Test
    fun isolatesPackLocalNumericIdsAcrossMultipleRegionalPacksAndDeduplicatesOverlapSignals() {
        val dbOr = tempFolder.newFile("or_pack.db")
        val dbWa = tempFolder.newFile("wa_pack.db")
        val segOr = SegRow(
            datasetId = "fhwa_hpms_lanes", sourceId = "or_100", name = "I-5 OR",
            isRamp = false, oneway = "FT", bearing = 0.0, zLevel = 0, speedMph = 65,
            poly = encodeLine(LatLon(45.55, -122.68), LatLon(45.56, -122.68)),
            minLat = 45.55, maxLat = 45.56, minLon = -122.68, maxLon = -122.68
        )
        val segWa = SegRow(
            datasetId = "fhwa_hpms_lanes", sourceId = "wa_200", name = "I-5 WA",
            isRamp = false, oneway = "FT", bearing = 0.0, zLevel = 0, speedMph = 60,
            poly = encodeLine(LatLon(45.55, -122.67), LatLon(45.56, -122.67)),
            minLat = 45.55, maxLat = 45.56, minLon = -122.67, maxLon = -122.67
        )
        // Both packs will assign row id = 1 to their first segment and first signal!
        val sigOr = SigRow("dot_sig", "or_s1", 45.555, -122.680, "OR Bridge North")
        val sigWaDistinct = SigRow("dot_sig", "wa_s1", 45.555, -122.670, "WA Distinct")
        val sigWaOverlap = SigRow("dot_sig", "wa_overlap", 45.55505, -122.68005, "Overlap Duplicate")

        createTestPack(dbOr, regionId = "or", segments = listOf(segOr), signals = listOf(sigOr))
        createTestPack(dbWa, regionId = "wa", segments = listOf(segWa), signals = listOf(sigWaDistinct, sigWaOverlap))

        val reader = readerFor(listOf(dbOr to "or", dbWa to "wa"))
        val segs = reader.querySpeedSegmentsInBoundsPaged(45.54, 45.57, -122.69, -122.66).items
        assertEquals("Both pack segments with numeric id=1 must survive", 2, segs.size)
        assertNotEquals(segs[0].stableIdentityKey(), segs[1].stableIdentityKey())

        val sigs = reader.queryTrafficSignalsInBoundsPaged(45.54, 45.57, -122.69, -122.66).items
        assertEquals(3, sigs.size)
        val hazards = AdvancedRoadDataMatcher.toDeduplicatedSignalHazards(sigs, emptyList())
        assertEquals("Overlap duplicate within 25m must merge, distinct WA kept", 2, hazards.size)
        assertNotEquals("Distinct signals with row id=1 must have distinct hazard IDs", hazards[0].id, hazards[1].id)
    }

    @Test
    fun respectsParallelRoadBridgeRampAndUnknownSpeedGuards() {
        val lat = 44.0500
        val lon = -123.0900
        val dbFile = tempFolder.newFile("guards.db")
        val rows = listOf(
            // Fast parallel road ~30 m north (must NOT match target)
            SegRow(
                "odot_speed", "parallel_65", "I-5 Parallel", false, "FT", 90.0, 0, 65,
                encodeLine(LatLon(lat + 0.00030, lon - 0.001), LatLon(lat + 0.00030, lon + 0.001)),
                lat + 0.00030, lat + 0.00030, lon - 0.001, lon + 0.001
            ),
            // Overpass bridge at zLevel=2 (must NOT match ground road zLevel=0)
            SegRow(
                "odot_speed", "bridge_55", "Overpass", false, "FT", 90.0, 2, 55,
                encodeLine(LatLon(lat, lon - 0.001), LatLon(lat, lon + 0.001)),
                lat, lat, lon - 0.001, lon + 0.001
            ),
            // Ramp at same coords (must NOT match mainline isRouteRamp=false)
            SegRow(
                "odot_speed", "ramp_35", "Off-Ramp", true, "FT", 90.0, 0, 35,
                encodeLine(LatLon(lat, lon - 0.001), LatLon(lat, lon + 0.001)),
                lat, lat, lon - 0.001, lon + 0.001
            )
        )
        createTestPack(dbFile, regionId = "or", segments = rows, signals = emptyList())
        val reader = readerFor(listOf(dbFile to "or"))
        val cands = reader.querySpeedSegmentsInBoundsPaged(lat - 0.001, lat + 0.001, lon - 0.002, lon + 0.002).items
        val match = AdvancedRoadDataMatcher.matchSpeedLimitMph(
            lat = lat, lon = lon, bearingDeg = 90f, isRouteRamp = false, zLevelHint = 0, candidates = cands
        )
        assertNull("Unknown mainline must stay null when only parallel/bridge/ramp exist", match)
    }

    @Test
    fun supportsCancellationBetweenKeysetPages() {
        val dbFile = tempFolder.newFile("cancel.db")
        val rows = (0 until 500).map { i ->
            val lat = 44.0 + (i * 0.00001)
            SegRow(
                "d", "id$i", "S$i", false, "BOTH", 90.0, 0, 35,
                encodeLine(LatLon(lat, -123.0), LatLon(lat, -122.999)),
                lat, lat, -123.0, -122.999
            )
        }
        createTestPack(dbFile, "or", rows, emptyList())
        val reader = readerFor(listOf(dbFile to "or"))
        var checks = 0
        val res = reader.querySpeedSegmentsInBoundsPaged(
            43.9, 44.1, -123.1, -122.9, pageSize = 100, isCancelled = { checks++ >= 2 }
        )
        assertTrue(res.cancelled)
        assertTrue(res.items.size < 500)
    }

    @Test
    fun realOregonPackDenseEugeneBboxReturnsAllSpeedBearingSegmentsWithoutTruncation() {
        val propPath = System.getProperty("rahyab.oregonPackPath")
            ?: "enhancement-pipeline/dist/published/or_advanced_roads.db"
        val packFile = File(propPath)
        val required = System.getProperty("rahyab.requireRealPack").equals("true", ignoreCase = true)
        if (!required) assumeTrue("Real Oregon pack not present at $propPath", packFile.exists())
        assertTrue("Required Oregon pack missing: $propPath", packFile.exists())

        val mirroredDb = tempFolder.newFile("or_eugene_mirror.db")
        val py = """
            import sqlite3, sys
            src, dst = sys.argv[1], sys.argv[2]
            sc = sqlite3.connect(src)
            dc = sqlite3.connect(dst)
            sc_count = sc.execute('''
                SELECT COUNT(*) FROM road_segments s JOIN road_segments_rtree r ON r.id = s.id
                WHERE s.speed_limit_mph IS NOT NULL AND s.speed_limit_mph > 0
                  AND r.min_lon <= -123.03 AND r.max_lon >= -123.13
                  AND r.min_lat <= 44.10 AND r.max_lat >= 44.03
            ''').fetchone()[0]
            dc.execute('CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)')
            dc.executemany('INSERT INTO meta VALUES (?,?)', sc.execute('SELECT key, value FROM meta').fetchall())
            dc.execute('CREATE TABLE datasets (dataset_id TEXT PRIMARY KEY, source_agency TEXT, dataset_name TEXT, source_url TEXT, source_pub_date TEXT, license TEXT, attribution TEXT, records_downloaded INTEGER, records_accepted INTEGER, records_rejected INTEGER, rejection_reasons_json TEXT)')
            dc.executemany('INSERT INTO datasets VALUES (?,?,?,?,?,?,?,?,?,?,?)', sc.execute('SELECT dataset_id, source_agency, dataset_name, source_url, source_pub_date, license, attribution, records_downloaded, records_accepted, records_rejected, rejection_reasons_json FROM datasets').fetchall())
            # Copy ALL Eugene dense-bbox rows (both speed-bearing and null-speed!) to reproduce the old LIMIT 2500 bug
            seg_info = sc.execute('PRAGMA table_info(road_segments)').fetchall()
            seg_cols = [r[1] for r in seg_info]
            seg_defs = [f"{r[1]} {r[2]}" + (" PRIMARY KEY" if r[5] == 1 else "") for r in seg_info]
            dc.execute(f"CREATE TABLE road_segments ({', '.join(seg_defs)})")
            dc.execute('CREATE TABLE road_segments_rtree (id INTEGER PRIMARY KEY, min_lon REAL, max_lon REAL, min_lat REAL, max_lat REAL)')
            rows = sc.execute(f'''
                SELECT {', '.join('s.' + c for c in seg_cols)}, r.min_lon, r.max_lon, r.min_lat, r.max_lat
                FROM road_segments s JOIN road_segments_rtree r ON r.id = s.id
                WHERE r.min_lon <= -123.03 AND r.max_lon >= -123.13
                  AND r.min_lat <= 44.10 AND r.max_lat >= 44.03
            ''').fetchall()
            ncols = len(seg_cols)
            dc.executemany(f"INSERT INTO road_segments VALUES ({','.join('?'*ncols)})", [row[:ncols] for row in rows])
            dc.executemany('INSERT INTO road_segments_rtree VALUES (?,?,?,?,?)', [(row[0], row[ncols], row[ncols+1], row[ncols+2], row[ncols+3]) for row in rows])
            for tbl, rt in [('traffic_signals', 'traffic_signals_rtree'), ('highway_exits', 'highway_exits_rtree'), ('road_restrictions', 'road_restrictions_rtree')]:
                dc.execute(f'CREATE TABLE {tbl} (id INTEGER PRIMARY KEY)')
                dc.execute(f'CREATE TABLE {rt} (id INTEGER PRIMARY KEY, min_lon REAL, max_lon REAL, min_lat REAL, max_lat REAL)')
            dc.commit(); dc.close(); sc.close()
            print(f'EXPECT_SPEED:{sc_count}')
        """.trimIndent()
        val proc = ProcessBuilder("python3", "-c", py, packFile.absolutePath, mirroredDb.absolutePath)
            .redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals("Mirror script failed: $out", 0, proc.waitFor())
        val expectedSpeedCount = out.lineSequence()
            .first { it.startsWith("EXPECT_SPEED:") }
            .removePrefix("EXPECT_SPEED:")
            .trim()
            .toInt()

        val reader = readerFor(listOf(mirroredDb to "or"))
        val paged = reader.querySpeedSegmentsInBoundsPaged(
            minLat = 44.03, maxLat = 44.10, minLon = -123.13, maxLon = -123.03, pageSize = 1000
        )
        assertTrue("Eugene bbox should have > 10,000 speed segments", expectedSpeedCount > 10_000)
        assertEquals("Paged query must return ALL speed-bearing segments (no 2,098 truncation)", expectedSpeedCount, paged.items.size)
        assertEquals(false, paged.truncated)
        assertTrue("Expected multi-page fetch", paged.pagesFetched > 1)
    }

    private data class SegRow(
        val datasetId: String, val sourceId: String, val name: String,
        val isRamp: Boolean, val oneway: String, val bearing: Double, val zLevel: Int,
        val speedMph: Int?, val poly: String,
        val minLat: Double, val maxLat: Double, val minLon: Double, val maxLon: Double
    )

    private data class SigRow(
        val datasetId: String, val sourceId: String, val lat: Double, val lon: Double, val desc: String
    )

    private fun encodeLine(a: LatLon, b: LatLon): String =
        ValhallaPolylineAndGeo.encodePolyline6(listOf(a, b))

    private fun readerFor(packs: List<Pair<File, String>>): AdvancedRoadDataReader =
        AdvancedRoadDataReader(
            sqliteDriver = RobolectricSqliteTestDriver(),
            packProvider = {
                packs.map { (file, region) ->
                    InstalledAdvancedRoadPack(
                        entry = AdvancedRoadPackEntry(
                            id = "${region}_advanced_roads", regionId = region,
                            nameEn = region, nameFa = region, filename = file.name,
                            version = "test", schemaVersion = "1",
                            packFormat = AdvancedRoadManifestParser.PACK_FORMAT_V1,
                            builtAtUtc = "2026-12-18T00:00:00Z", sizeBytes = file.length(),
                            sha256 = "0", downloadUrl = ""
                        ),
                        file = file, installedVersion = "test", schemaVersion = "1",
                        builtAtUtc = "2026-12-18T00:00:00Z", counts = AdvancedRoadCounts(),
                        datasets = emptyList()
                    )
                }
            }
        )

    private fun createTestPack(file: File, regionId: String, segments: List<SegRow>, signals: List<SigRow>) {
        if (file.exists()) file.delete()
        val driver = RobolectricSqliteTestDriver()
        val conn = driver.open(file.absolutePath)
        try {
            val ddl = listOf(
                "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
                "CREATE TABLE datasets (dataset_id TEXT PRIMARY KEY, source_agency TEXT NOT NULL, dataset_name TEXT NOT NULL, source_url TEXT NOT NULL, source_pub_date TEXT, license TEXT NOT NULL, attribution TEXT NOT NULL, records_downloaded INTEGER NOT NULL DEFAULT 0, records_accepted INTEGER NOT NULL DEFAULT 0, records_rejected INTEGER NOT NULL DEFAULT 0, rejection_reasons_json TEXT)",
                "CREATE TABLE road_segments (id INTEGER PRIMARY KEY AUTOINCREMENT, dataset_id TEXT NOT NULL, source_record_id TEXT NOT NULL, source_pub_date TEXT, road_name TEXT, route_ref TEXT, road_identifier TEXT, functional_class TEXT, highway_type TEXT, is_ramp INTEGER NOT NULL DEFAULT 0, is_divided INTEGER, oneway TEXT, travel_direction TEXT, bearing_deg REAL, z_level_start INTEGER, z_level_end INTEGER, speed_limit_mph INTEGER, through_lanes INTEGER, turn_lanes TEXT, surface TEXT, aadt INTEGER, restrictions_json TEXT, polyline TEXT NOT NULL, min_lat REAL NOT NULL, min_lon REAL NOT NULL, max_lat REAL NOT NULL, max_lon REAL NOT NULL, confidence REAL NOT NULL DEFAULT 0.8, attributes_json TEXT)",
                "CREATE VIRTUAL TABLE road_segments_rtree USING rtree(id, min_lon, max_lon, min_lat, max_lat)",
                "CREATE TABLE traffic_signals (id INTEGER PRIMARY KEY AUTOINCREMENT, dataset_id TEXT NOT NULL, source_record_id TEXT NOT NULL, source_pub_date TEXT, lat REAL NOT NULL, lon REAL NOT NULL, location_desc TEXT, road_identifier TEXT, signal_type TEXT, control_type TEXT, travel_direction TEXT, direction_deg REAL, is_ramp_terminal INTEGER NOT NULL DEFAULT 0, is_verified_active INTEGER NOT NULL DEFAULT 1, confidence REAL NOT NULL DEFAULT 0.85, attributes_json TEXT)",
                "CREATE VIRTUAL TABLE traffic_signals_rtree USING rtree(id, min_lon, max_lon, min_lat, max_lat)",
                "CREATE TABLE highway_exits (id INTEGER PRIMARY KEY AUTOINCREMENT, dataset_id TEXT NOT NULL, source_record_id TEXT NOT NULL, source_pub_date TEXT, lat REAL NOT NULL, lon REAL NOT NULL, road_identifier TEXT, highway_name TEXT, highway_number TEXT, exit_number TEXT, connection_name TEXT, ramp_type TEXT, milepoint REAL, travel_direction TEXT, bearing_deg REAL, polyline TEXT, confidence REAL NOT NULL DEFAULT 0.8, attributes_json TEXT)",
                "CREATE VIRTUAL TABLE highway_exits_rtree USING rtree(id, min_lon, max_lon, min_lat, max_lat)",
                "CREATE TABLE road_restrictions (id INTEGER PRIMARY KEY AUTOINCREMENT, dataset_id TEXT NOT NULL, source_record_id TEXT NOT NULL, source_pub_date TEXT, lat REAL NOT NULL, lon REAL NOT NULL, road_identifier TEXT, category TEXT, max_height_meters REAL, max_weight_tons REAL, max_width_meters REAL, is_one_lane INTEGER NOT NULL DEFAULT 0, description TEXT, confidence REAL NOT NULL DEFAULT 0.85, attributes_json TEXT)",
                "CREATE VIRTUAL TABLE road_restrictions_rtree USING rtree(id, min_lon, max_lon, min_lat, max_lat)"
            )
            ddl.forEach { sql -> conn.prepare(sql).use { it.step() } }
            mapOf(
                "schema_version" to "1",
                "pack_format" to AdvancedRoadManifestParser.PACK_FORMAT_V1,
                "region_id" to regionId,
                "build_version" to "test"
            ).forEach { (k, v) ->
                conn.prepare("INSERT INTO meta(key, value) VALUES (?, ?)").use {
                    it.bindText(1, k); it.bindText(2, v); it.step()
                }
            }
            conn.prepare("BEGIN").use { it.step() }
            segments.forEach { s ->
                conn.prepare(
                    "INSERT INTO road_segments(dataset_id, source_record_id, source_pub_date, road_name, is_ramp, oneway, bearing_deg, z_level_start, z_level_end, speed_limit_mph, polyline, min_lat, min_lon, max_lat, max_lon, confidence) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
                ).use { st ->
                    st.bindText(1, s.datasetId); st.bindText(2, s.sourceId); st.bindText(3, "2025-01-01")
                    st.bindText(4, s.name); st.bindLong(5, if (s.isRamp) 1L else 0L); st.bindText(6, s.oneway)
                    st.bindDouble(7, s.bearing); st.bindLong(8, s.zLevel.toLong()); st.bindLong(9, s.zLevel.toLong())
                    if (s.speedMph == null) st.bindNull(10) else st.bindLong(10, s.speedMph.toLong())
                    st.bindText(11, s.poly); st.bindDouble(12, s.minLat); st.bindDouble(13, s.minLon)
                    st.bindDouble(14, s.maxLat); st.bindDouble(15, s.maxLon); st.bindDouble(16, 0.9)
                    st.step()
                }
            }
            signals.forEach { sig ->
                conn.prepare(
                    "INSERT INTO traffic_signals(dataset_id, source_record_id, source_pub_date, lat, lon, location_desc, is_verified_active, confidence) VALUES (?,?,?,?,?,?,1,0.9)"
                ).use { st ->
                    st.bindText(1, sig.datasetId); st.bindText(2, sig.sourceId); st.bindText(3, "2025-01-01")
                    st.bindDouble(4, sig.lat); st.bindDouble(5, sig.lon); st.bindText(6, sig.desc)
                    st.step()
                }
            }
            conn.prepare("INSERT INTO road_segments_rtree(id, min_lon, max_lon, min_lat, max_lat) SELECT id, min_lon, max_lon, min_lat, max_lat FROM road_segments").use { it.step() }
            conn.prepare("INSERT INTO traffic_signals_rtree(id, min_lon, max_lon, min_lat, max_lat) SELECT id, lon, lon, lat, lat FROM traffic_signals").use { it.step() }
            conn.prepare("COMMIT").use { it.step() }
        } finally {
            conn.close()
        }
    }

    private inline fun <R> androidx.sqlite.SQLiteStatement.use(block: (androidx.sqlite.SQLiteStatement) -> R): R =
        try { block(this) } finally { close() }
}

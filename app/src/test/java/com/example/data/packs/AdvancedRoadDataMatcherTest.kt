package com.example.data.packs

import androidx.sqlite.SQLiteConnection
import com.example.RobolectricSqliteTestDriver
import com.example.data.search.RoadHazardPoint
import com.example.navigation.AdvancedRoadRouteEnricher
import com.example.navigation.ApproachSignalKind
import com.example.navigation.HighwaySignpost
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import com.example.navigation.RouteTrafficSignalMatcher
import com.example.navigation.TravelMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.roundToLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AdvancedRoadDataMatcherTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testDriver = RobolectricSqliteTestDriver()

    @Test
    fun `rejects opposite one-way, frontage road, overpass z-level, and ramp mismatch`() {
        val poly = encodePolyline6(listOf(LatLon(44.0500, -123.0900), LatLon(44.0520, -123.0900))) // North ~0 deg
        val frontagePoly = encodePolyline6(listOf(LatLon(44.0500, -123.0904), LatLon(44.0520, -123.0904))) // ~32m West
        val candidates = listOf(
            // Opposite one-way northbound vs southbound vehicle
            sampleSegment(id = 1L, speedMph = 65, oneway = "FT", bearingDeg = 0.0, polyline = poly, roadId = "I-5"),
            // Parallel frontage road 32m away (>18m) with different road name
            sampleSegment(id = 2L, speedMph = 35, oneway = "BOTH", bearingDeg = 0.0, polyline = frontagePoly, roadId = "FRANKLIN BLVD"),
            // Overpass crossing above (+2 z-level)
            sampleSegment(id = 3L, speedMph = 45, oneway = "BOTH", bearingDeg = 0.0, polyline = poly, roadId = "I-5", zLevel = 2),
            // Ramp segment when vehicle is on mainline (isRouteRamp = false)
            sampleSegment(id = 4L, speedMph = 35, oneway = "FT", bearingDeg = 0.0, polyline = poly, roadId = "I-5", isRamp = true),
            // Matching valid mainline
            sampleSegment(id = 5L, speedMph = 55, oneway = "FT", bearingDeg = 0.0, polyline = poly, roadId = "I-5", isRamp = false, zLevel = 0)
        )

        val noSouthboundMatch = AdvancedRoadDataMatcher.matchSpeedLimitMph(
            lat = 44.0510, lon = -123.0900, bearingDeg = 180f,
            routeRoadIdentifier = "I-5", isRouteRamp = false, zLevelHint = 0,
            candidates = candidates
        )
        assertNull(noSouthboundMatch)

        val northMatch = AdvancedRoadDataMatcher.matchSpeedLimitMph(
            lat = 44.0510, lon = -123.0900, bearingDeg = 2f,
            routeRoadIdentifier = "I-5", isRouteRamp = false, zLevelHint = 0,
            candidates = candidates.filterNot { it.id == 1L }
        )
        assertNotNull(northMatch)
        assertEquals(55, northMatch!!.speedLimitMph)
    }

    @Test
    fun `prefers higher confidence and newer source and discards low-confidence ties`() {
        val poly = encodePolyline6(listOf(LatLon(44.0500, -123.0900), LatLon(44.0520, -123.0900)))
        val clearWinner = AdvancedRoadDataMatcher.matchSpeedLimitMph(
            lat = 44.0510, lon = -123.0900, bearingDeg = 0f,
            routeRoadIdentifier = "COBURG RD", isRouteRamp = false,
            candidates = listOf(
                sampleSegment(id = 1L, datasetId = "overture_road", pubDate = "2024-01-01", speedMph = 35, confidence = 0.65, polyline = poly, roadId = "COBURG RD"),
                sampleSegment(id = 2L, datasetId = "odot_speed_limits", pubDate = "2025-11-01", speedMph = 40, confidence = 0.92, polyline = poly, roadId = "COBURG RD")
            )
        )
        assertNotNull(clearWinner)
        assertEquals(40, clearWinner!!.speedLimitMph)
        assertEquals("odot_speed_limits", clearWinner.datasetId)

        val ambiguous = AdvancedRoadDataMatcher.matchSpeedLimitMph(
            lat = 44.0510, lon = -123.0900, bearingDeg = 0f,
            routeRoadIdentifier = "COBURG RD", isRouteRamp = false,
            candidates = listOf(
                sampleSegment(id = 10L, datasetId = "src_a", pubDate = "2024-01-01", speedMph = 30, confidence = 0.70, polyline = poly, roadId = "COBURG RD"),
                sampleSegment(id = 11L, datasetId = "src_b", pubDate = "2024-01-01", speedMph = 45, confidence = 0.70, polyline = poly, roadId = "COBURG RD")
            )
        )
        assertNull(ambiguous)
    }

    @Test
    fun `deduplicates verified signals and powers RouteTrafficSignalMatcher without fabricating lane arrows`() {
        val dbFile = createSamplePackDb(tempFolder.newFile("or_advanced_roads.db"), regionId = "or")
        val reader = AdvancedRoadDataReader(
            packProvider = { listOf(InstalledAdvancedRoadPack(AdvancedRoadBuiltInCatalog.byRegion("or")!!, dbFile, "v1", "1", "2026-01-01", AdvancedRoadCounts(), emptyList())) },
            sqliteDriver = testDriver
        )
        assertTrue(reader.hasAnyValidPack())

        val shape = listOf(
            LatLon(44.0500, -123.0900),
            LatLon(44.0518, -123.0900),
            LatLon(44.0527, -123.0900),
            LatLon(44.0527, -123.0885)
        )
        val maneuvers = listOf(
            RouteManeuver(0, ManeuverType.DEPART, "Go north", listOf("WILLAMETTE ST"), 300.0, 25.0, 0, 2, shape[0].lat, shape[0].lon),
            RouteManeuver(1, ManeuverType.EXIT_RIGHT, "Exit right", listOf("I-5"), 120.0, 10.0, 2, 3, shape[2].lat, shape[2].lon, signpost = null)
        )
        val baseRoute = OfflineRoute(
            id = "test_route", summaryLabel = "Test", distanceMeters = 420.0, durationSeconds = 35.0,
            shape = shape, maneuvers = maneuvers, travelMode = TravelMode.DRIVE,
            edgeUseByShapeIndex = mapOf(0 to "road", 1 to "road", 2 to "ramp")
        )

        val enriched = AdvancedRoadRouteEnricher.enrichRouteExitsAndSpeedLimits(baseRoute, reader)
        assertEquals(35, enriched.speedLimitsByShapeIndex[0])
        assertTrue(enriched.maneuvers[1].lanes.isEmpty())
        assertEquals(listOf("I-5"), enriched.maneuvers[1].signpost?.exitBranches)
        assertEquals(listOf("194A"), enriched.maneuvers[1].signpost?.exitNumbers)

        val existingOsm = listOf(RoadHazardPoint(id = 1L, type = "traffic_signals", lat = 44.0510, lon = -123.0900, label = "OSM"))
        val extraSignals = AdvancedRoadRouteEnricher.loadCorridorSignals(enriched, existingOsm, reader)
        assertEquals(1, extraSignals.size)
        assertEquals("Willamette St & 13th Ave", extraSignals[0].label)

        val matchedSignal = RouteTrafficSignalMatcher.findFinalSignalBeforeManeuver(
            route = enriched,
            maneuver = enriched.maneuvers[1],
            previousManeuver = enriched.maneuvers[0],
            vehicleProgressMeters = 100.0,
            approachWindowMeters = 220.0,
            signals = existingOsm + extraSignals
        )
        assertEquals(ApproachSignalKind.BEFORE_TARGET_IN_WINDOW, matchedSignal.kind)
        assertTrue(matchedSignal.distanceBeforeManeuverMeters > 50.0)
    }

    @Test
    fun `missing corrupt or non-matching SQLite files fail gracefully and never break offline mode`() {
        val corruptFile = tempFolder.newFile("bad_advanced_roads.db").apply {
            writeText("not a sqlite file at all")
        }
        val missingFile = File(tempFolder.root, "does_not_exist.db")
        val reader = AdvancedRoadDataReader(
            packProvider = {
                listOf(missingFile, corruptFile).map {
                    InstalledAdvancedRoadPack(AdvancedRoadBuiltInCatalog.byRegion("or")!!, it, "v1", "1", "", AdvancedRoadCounts(), emptyList())
                }
            },
            sqliteDriver = testDriver
        )
        assertNull(reader.validatePackFile(corruptFile))
        assertTrue(reader.queryTrafficSignalsInBounds(43.0, 45.0, -124.0, -122.0).isEmpty())
        assertTrue(reader.queryRoadSegmentsNear(44.05, -123.09).isEmpty())

        val route = OfflineRoute(
            id = "offline", summaryLabel = "Offline", distanceMeters = 200.0, durationSeconds = 20.0,
            shape = listOf(LatLon(44.05, -123.09), LatLon(44.0518, -123.09)),
            maneuvers = listOf(
                RouteManeuver(0, ManeuverType.DEPART, "Go", listOf("Test St"), 200.0, 20.0, 0, 1, 44.05, -123.09, signpost = HighwaySignpost())
            )
        )
        assertEquals(route, AdvancedRoadRouteEnricher.enrichRouteExitsAndSpeedLimits(route, reader))
    }

    private fun createSamplePackDb(file: File, regionId: String): File {
        if (file.exists()) file.delete()
        val conn: SQLiteConnection = testDriver.open(file.absolutePath)
        try {
            val ddl = listOf(
                "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
                "CREATE TABLE datasets (dataset_id TEXT PRIMARY KEY, source_agency TEXT NOT NULL, dataset_name TEXT NOT NULL, source_pub_date TEXT, license TEXT NOT NULL, attribution TEXT NOT NULL, records_downloaded INTEGER NOT NULL, records_accepted INTEGER NOT NULL, records_rejected INTEGER NOT NULL)",
                "CREATE TABLE road_segments (id INTEGER PRIMARY KEY, dataset_id TEXT NOT NULL, source_record_id TEXT, source_pub_date TEXT, road_name TEXT, route_ref TEXT, road_identifier TEXT, functional_class TEXT, highway_type TEXT, is_ramp INTEGER NOT NULL DEFAULT 0, oneway TEXT, travel_direction TEXT, bearing_deg REAL, z_level_start INTEGER, z_level_end INTEGER, speed_limit_mph INTEGER, through_lanes INTEGER, turn_lanes TEXT, polyline TEXT NOT NULL, min_lat REAL NOT NULL, min_lon REAL NOT NULL, max_lat REAL NOT NULL, max_lon REAL NOT NULL, confidence REAL NOT NULL DEFAULT 0.8)",
                "CREATE VIRTUAL TABLE road_segments_rtree USING rtree(id, min_lon, max_lon, min_lat, max_lat)",
                "CREATE TABLE traffic_signals (id INTEGER PRIMARY KEY, dataset_id TEXT NOT NULL, source_record_id TEXT, source_pub_date TEXT, lat REAL NOT NULL, lon REAL NOT NULL, location_desc TEXT, road_identifier TEXT, signal_type TEXT, control_type TEXT, travel_direction TEXT, direction_deg REAL, is_ramp_terminal INTEGER NOT NULL DEFAULT 0, is_verified_active INTEGER NOT NULL DEFAULT 1, confidence REAL NOT NULL DEFAULT 0.9)",
                "CREATE VIRTUAL TABLE traffic_signals_rtree USING rtree(id, min_lon, max_lon, min_lat, max_lat)",
                "CREATE TABLE highway_exits (id INTEGER PRIMARY KEY, dataset_id TEXT NOT NULL, source_record_id TEXT, source_pub_date TEXT, lat REAL NOT NULL, lon REAL NOT NULL, road_identifier TEXT, highway_name TEXT, highway_number TEXT, exit_number TEXT, connection_name TEXT, ramp_type TEXT, milepoint REAL, travel_direction TEXT, bearing_deg REAL, polyline TEXT, confidence REAL NOT NULL DEFAULT 0.85)",
                "CREATE VIRTUAL TABLE highway_exits_rtree USING rtree(id, min_lon, max_lon, min_lat, max_lat)",
                "CREATE TABLE road_restrictions (id INTEGER PRIMARY KEY, dataset_id TEXT NOT NULL, source_record_id TEXT, source_pub_date TEXT, lat REAL NOT NULL, lon REAL NOT NULL, road_identifier TEXT, category TEXT, max_height_meters REAL, max_weight_tons REAL, max_width_meters REAL, is_one_lane INTEGER NOT NULL DEFAULT 0, description TEXT, confidence REAL NOT NULL DEFAULT 0.85)",
                "CREATE VIRTUAL TABLE road_restrictions_rtree USING rtree(id, min_lon, max_lon, min_lat, max_lat)"
            )
            ddl.forEach { exec(conn, it) }

            exec(conn, "INSERT INTO meta(key, value) VALUES ('pack_format', '${AdvancedRoadManifestParser.PACK_FORMAT_V1}'), ('schema_version', '1'), ('region_id', '$regionId'), ('build_version', 'test-v1'), ('built_at_utc', '2026-12-18T00:00:00Z')")
            exec(conn, "INSERT INTO datasets VALUES ('eugene_signals', 'City of Eugene', 'EugTrafficSignals', '2026-01-01', 'Public', 'City of Eugene', 2, 2, 0)")

            val segPoly = encodePolyline6(listOf(LatLon(44.0500, -123.0900), LatLon(44.0527, -123.0900)))
            exec(conn, "INSERT INTO road_segments(id, dataset_id, source_pub_date, road_name, route_ref, road_identifier, is_ramp, oneway, bearing_deg, speed_limit_mph, through_lanes, polyline, min_lat, min_lon, max_lat, max_lon, confidence) VALUES (1, 'eugene_speeds', '2026-01-01', 'WILLAMETTE ST', NULL, 'WILLAMETTE ST', 0, 'BOTH', 0.0, 35, 2, '$segPoly', 44.0500, -123.0900, 44.0527, -123.0900, 0.92)")
            exec(conn, "INSERT INTO road_segments_rtree VALUES (1, -123.0900, -123.0900, 44.0500, 44.0527)")

            exec(conn, "INSERT INTO traffic_signals(id, dataset_id, source_pub_date, lat, lon, location_desc, is_verified_active, confidence) VALUES (1, 'eugene_signals', '2026-01-01', 44.0510, -123.0900, 'Dup Signal', 1, 0.95)")
            exec(conn, "INSERT INTO traffic_signals_rtree VALUES (1, -123.0900, -123.0900, 44.0510, 44.0510)")
            exec(conn, "INSERT INTO traffic_signals(id, dataset_id, source_pub_date, lat, lon, location_desc, is_verified_active, confidence) VALUES (2, 'eugene_signals', '2026-01-01', 44.0518, -123.0900, 'Willamette St & 13th Ave', 1, 0.95)")
            exec(conn, "INSERT INTO traffic_signals_rtree VALUES (2, -123.0900, -123.0900, 44.0518, 44.0518)")
            exec(conn, "INSERT INTO traffic_signals(id, dataset_id, source_pub_date, lat, lon, location_desc, is_verified_active, confidence) VALUES (3, 'odot_signals', '2026-01-01', 44.0520, -123.0900, 'Not Yet Built', 0, 0.95)")
            exec(conn, "INSERT INTO traffic_signals_rtree VALUES (3, -123.0900, -123.0900, 44.0520, 44.0520)")

            val exitPoly = encodePolyline6(listOf(LatLon(44.0527, -123.0900), LatLon(44.0527, -123.0885)))
            exec(conn, "INSERT INTO highway_exits(id, dataset_id, source_pub_date, lat, lon, road_identifier, highway_name, highway_number, exit_number, connection_name, travel_direction, bearing_deg, polyline, confidence) VALUES (1, 'odot_exits', '2026-01-01', 44.0527, -123.0900, 'WILLAMETTE ST', 'Pacific Hwy', 'I-5', '194A', 'Springfield', 'NB', 0.0, '$exitPoly', 0.9)")
            exec(conn, "INSERT INTO highway_exits_rtree VALUES (1, -123.0900, -123.0900, 44.0527, 44.0527)")
        } finally {
            conn.close()
        }
        return file
    }

    private fun exec(conn: SQLiteConnection, sql: String) {
        val stmt = conn.prepare(sql)
        try { stmt.step() } finally { stmt.close() }
    }

    private fun sampleSegment(
        id: Long,
        datasetId: String = "odot",
        pubDate: String = "2026-01-01",
        speedMph: Int,
        oneway: String = "BOTH",
        bearingDeg: Double = 0.0,
        polyline: String,
        roadId: String = "I-5",
        isRamp: Boolean = false,
        zLevel: Int? = 0,
        confidence: Double = 0.9
    ) = AdvancedRoadSegmentRecord(
        id = id, datasetId = datasetId, sourcePubDate = pubDate, roadName = roadId,
        routeRef = roadId, roadIdentifier = roadId, functionalClass = "Principal Arterial",
        highwayType = "highway", isRamp = isRamp, oneway = oneway, travelDirection = "NB",
        bearingDeg = bearingDeg, zLevelStart = zLevel, zLevelEnd = zLevel,
        speedLimitMph = speedMph, throughLanes = 2, turnLanes = null, polyline = polyline,
        minLat = 44.049, minLon = -123.092, maxLat = 44.053, maxLon = -123.089, confidence = confidence
    )

    private fun encodePolyline6(pts: List<LatLon>): String {
        val sb = StringBuilder()
        var lastLat = 0L
        var lastLon = 0L
        fun encodeVal(v: Long) {
            var s = if (v < 0) (v shl 1).inv() else (v shl 1)
            while (s >= 0x20L) {
                sb.append(((0x20L or (s and 0x1fL)) + 63L).toInt().toChar())
                s = s shr 5
            }
            sb.append((s + 63L).toInt().toChar())
        }
        for (p in pts) {
            val latE6 = (p.lat * 1e6).roundToLong()
            val lonE6 = (p.lon * 1e6).roundToLong()
            encodeVal(latE6 - lastLat)
            encodeVal(lonE6 - lastLon)
            lastLat = latE6
            lastLon = lonE6
        }
        return sb.toString()
    }
}

package com.example

import com.example.data.packs.AdvancedRoadCounts
import com.example.data.packs.AdvancedRoadDataReader
import com.example.data.packs.AdvancedRoadPackEntry
import com.example.data.packs.InstalledAdvancedRoadPack
import com.example.i18n.AppLanguage
import com.example.map.LaneHighlightColor
import com.example.navigation.AdvancedRoadRouteEnricher
import com.example.navigation.LaneDisplaySurface
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LatLon
import com.example.navigation.ManeuverTimingPlanner
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import com.example.navigation.TravelMode
import com.example.navigation.ValhallaPolylineAndGeo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Replays real Oregon approaches directly against real rows extracted from the freshly built
 * `enhancement-pipeline/dist/or_advanced_roads_v2.db` (comparing pack-disabled vs pack-enabled
 * with identical core route inputs).
 *
 * Note: Production Android uses `BundledSQLiteDriver` (with native R*Tree). Robolectric's host
 * JVM SQLite omits `module: rtree`, so this test copies the exact unmodified Eugene/Springfield/
 * Beltline/I-5 rows from the real pack into a temp DB with plain `*_rtree` mirror tables.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OregonRealPackReplayTest {

    private fun locatePackFile(): File {
        val candidates = listOf(
            File("enhancement-pipeline/dist/or_advanced_roads_v2.db"),
            File("../enhancement-pipeline/dist/or_advanced_roads_v2.db")
        )
        return candidates.firstOrNull { it.isFile && it.length() > 10_000_000L } ?: candidates.first()
    }

    private fun copyRealBboxIntoRobolectricDb(srcDb: File, dstDb: File) {
        val py = """
import sqlite3, sys
src, dst = sys.argv[1], sys.argv[2]
sc = sqlite3.connect(src)
dc = sqlite3.connect(dst)
for tbl in ['meta', 'datasets', 'road_segments', 'traffic_signals', 'highway_exits', 'road_restrictions', 'osm_lane_ways', 'osm_exit_nodes']:
    sql = sc.execute("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", (tbl,)).fetchone()[0]
    dc.execute(sql)
for rt in ['road_segments_rtree', 'traffic_signals_rtree', 'highway_exits_rtree', 'road_restrictions_rtree', 'osm_lane_ways_rtree', 'osm_exit_nodes_rtree']:
    dc.execute(f"CREATE TABLE {rt} (id INTEGER PRIMARY KEY, min_lon REAL, max_lon REAL, min_lat REAL, max_lat REAL)")

dc.executemany("INSERT INTO meta VALUES (?,?)", sc.execute("SELECT * FROM meta").fetchall())
dc.executemany("INSERT INTO datasets VALUES (" + ",".join("?"*11) + ")", sc.execute("SELECT * FROM datasets").fetchall())

lat_min, lat_max, lon_min, lon_max = 44.00, 44.13, -123.18, -122.95

def copy_tbl(tbl, id_col, has_box=True):
    rows = sc.execute(f"SELECT t.* FROM {tbl} t JOIN {tbl}_rtree r ON r.id=t.{id_col} WHERE r.min_lat<=? AND r.max_lat>=? AND r.min_lon<=? AND r.max_lon>=?", (lat_max, lat_min, lon_max, lon_min)).fetchall()
    if rows:
        dc.executemany(f"INSERT OR IGNORE INTO {tbl} VALUES (" + ",".join("?"*len(rows[0])) + ")", rows)
    rrows = sc.execute(f"SELECT id, min_lon, max_lon, min_lat, max_lat FROM {tbl}_rtree WHERE min_lat<=? AND max_lat>=? AND min_lon<=? AND max_lon>=?", (lat_max, lat_min, lon_max, lon_min)).fetchall()
    if rrows:
        dc.executemany(f"INSERT OR IGNORE INTO {tbl}_rtree VALUES (?,?,?,?,?)", rrows)
    return len(rows)

counts = (
    copy_tbl('road_segments', 'id'),
    copy_tbl('traffic_signals', 'id'),
    copy_tbl('highway_exits', 'id'),
    copy_tbl('road_restrictions', 'id'),
    copy_tbl('osm_lane_ways', 'way_id'),
    copy_tbl('osm_exit_nodes', 'node_id'),
)
dc.commit()
sc.close()
dc.close()
print("COPIED_COUNTS:", counts)
        """.trimIndent()
        val proc = ProcessBuilder("python3", "-c", py, srcDb.absolutePath, dstDb.absolutePath)
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        val exitCode = proc.waitFor()
        assertEquals("Failed to mirror real bbox from pack: $out", 0, exitCode)
        println(out.trim())
    }

    private fun openRealReader(dbFile: File): AdvancedRoadDataReader {
        val entry = AdvancedRoadPackEntry(
            id = "or_advanced_roads",
            regionId = "or",
            nameEn = "Oregon",
            nameFa = "اورگن",
            filename = dbFile.name,
            version = "2026.12.18.1828",
            schemaVersion = "1",
            packFormat = "rahyab_advanced_roads_v1",
            builtAtUtc = "2026-12-18T18:28:34Z",
            sizeBytes = dbFile.length(),
            sha256 = "28c71417479f46de85b2208b08f2b60d6c8f0b9360d75d5b68eefed983baa91f",
            downloadUrl = ""
        )
        val installed = InstalledAdvancedRoadPack(
            entry = entry,
            file = dbFile,
            installedVersion = "2026.12.18.1828",
            schemaVersion = "1",
            builtAtUtc = "2026-12-18T18:28:34Z",
            counts = AdvancedRoadCounts(259438, 2362, 3957, 46),
            datasets = emptyList()
        )
        return AdvancedRoadDataReader(packProvider = { listOf(installed) }, sqliteDriver = RobolectricSqliteTestDriver())
    }

    private fun replayCase(
        label: String,
        reader: AdvancedRoadDataReader,
        approachPolyline: String,
        maneuverType: ManeuverType,
        streetName: String,
        instructionEn: String,
        outgoingBearingLatLon: LatLon? = null,
        isHighway: Boolean = false,
        isExit: Boolean = false
    ): Pair<RouteManeuver, RouteManeuver> {
        val pts = ValhallaPolylineAndGeo.decodePolyline6(approachPolyline)
        require(pts.size >= 2) { "Need >=2 points for $label" }
        val shape = if (outgoingBearingLatLon != null) pts + outgoingBearingLatLon else pts
        val beginIdx = pts.lastIndex
        val endIdx = shape.lastIndex.coerceAtLeast(beginIdx)
        val m = RouteManeuver(
            index = 0,
            type = maneuverType,
            instructionEn = instructionEn,
            streetNames = listOf(streetName),
            lengthMeters = 300.0,
            timeSeconds = if (isHighway) 12.0 else 25.0,
            beginShapeIndex = beginIdx,
            endShapeIndex = endIdx,
            lat = pts.last().lat,
            lon = pts.last().lon,
            isHighwayRoad = isHighway,
            isHighwayExitOrSplit = isExit
        )
        val baseRoute = OfflineRoute(
            id = label,
            summaryLabel = label,
            distanceMeters = 600.0,
            durationSeconds = if (isHighway) 24.0 else 50.0,
            shape = shape,
            maneuvers = listOf(m),
            travelMode = TravelMode.DRIVE
        )

        val disabled = AdvancedRoadRouteEnricher.enrichRouteExitsAndSpeedLimits(baseRoute, null).maneuvers[0]
        val enabled = AdvancedRoadRouteEnricher.enrichRouteExitsAndSpeedLimits(baseRoute, reader).maneuvers[0]

        val dOff = LaneGuidanceDecision.evaluate(disabled)
        val dOn = LaneGuidanceDecision.evaluate(enabled)
        val phoneCueEn = dOn.resolveVoiceCue(LaneDisplaySurface.PHONE_SCREEN, true, LaneHighlightColor.BLUE, false, AppLanguage.ENGLISH)
        val carCueEn = dOn.resolveVoiceCue(LaneDisplaySurface.ANDROID_AUTO, true, LaneHighlightColor.BLUE, false, AppLanguage.ENGLISH)
        val phoneCueFa = dOn.resolveVoiceCue(LaneDisplaySurface.PHONE_SCREEN, true, LaneHighlightColor.BLUE, false, AppLanguage.PERSIAN)
        val firstDisplayM = ManeuverTimingPlanner.computePreparationDistanceMeters(
            maneuver = enabled,
            approachManeuver = null,
            speedMps = if (isHighway) 29.0f else 13.4f,
            isHighway = isHighway
        )

        println("REPLAY [$label]")
        println("  OFF: lanes=${disabled.lanes.size} pref=${dOff.preferredIndices} exit=${disabled.signpost?.exitNumbers} branch=${disabled.signpost?.exitBranches}")
        println("  ON : lanes=${enabled.lanes.size} dirs=${enabled.lanes.map { it.directions }} restricted=${enabled.lanes.map { it.isRestrictedForCars }} primary=${dOn.primaryTargetIndices} pref=${dOn.preferredIndices} exit=${enabled.signpost?.exitNumbers} towards=${enabled.signpost?.exitTowards} src=${enabled.exitInfoSource}")
        println("  TIMING: firstDisplay=${firstDisplayM.toInt()}m phoneCueEn=$phoneCueEn carCueEn=$carCueEn phoneCueFa=$phoneCueFa")

        // Phone vs AA decision parity (never diverge)
        assertEquals("Phone vs AA EN voice cue parity for $label", phoneCueEn, carCueEn)
        if (phoneCueFa != null) {
            assertFalse("Persian voice must never say آبی for $label", phoneCueFa.contains("آبی"))
        }
        return disabled to enabled
    }

    @Test
    fun replayRealOregonApproaches_disabledVsEnabled() {
        val srcDb = locatePackFile()
        assumeTrue("Real Oregon pack not present at ${srcDb.path}", srcDb.isFile)
        val mirror = Files.createTempFile("or_replay_bbox_", ".db").toFile()
        try {
            copyRealBboxIntoRobolectricDb(srcDb, mirror)
            val reader = openRealReader(mirror)
            assertTrue("Real mirrored Oregon pack failed validation", reader.hasAnyValidPack())

            // 1. Eugene urban: High Street (way_id 498988295: through|through;right|right)
            val (eugOff, eugOn) = replayCase(
                label = "eugene_high_st_right",
                reader = reader,
                approachPolyline = "qav_sAdpuwiFeAHsCF",
                maneuverType = ManeuverType.RIGHT,
                streetName = "High Street",
                instructionEn = "Turn right onto East 8th Avenue"
            )
            assertEquals(0, eugOff.lanes.size)
            assertEquals(3, eugOn.lanes.size)
            assertTrue("Eugene High St should produce actionable lane guidance when pack enabled", LaneGuidanceDecision.evaluate(eugOn).hasActionableLaneGuidance)

            // 2. Eugene urban restricted EmX bus lane: East 11th Ave (way_id 498988289: left;through|through|through + bus right lane)
            val (emxOff, emxOn) = replayCase(
                label = "eugene_e11th_emx_bus_lane",
                reader = reader,
                approachPolyline = "cum_sAvawwiFAbPAlUBpG",
                maneuverType = ManeuverType.STRAIGHT,
                streetName = "East 11th Avenue",
                instructionEn = "Continue straight on East 11th Avenue"
            )
            assertEquals(0, emxOff.lanes.size)
            assertEquals(3, emxOn.lanes.size)
            assertTrue("Rightmost EmX bus lane must be marked restricted for cars", emxOn.lanes[2].isRestrictedForCars)
            assertFalse("Restricted bus lane must not be recommended", LaneGuidanceDecision.evaluate(emxOn).primaryTargetIndices.contains(2))

            // 3. Springfield urban: Main Street (way_id 87663417 / OR 126 Business: left;through|through)
            val (sprOff, sprOn) = replayCase(
                label = "springfield_main_st_left",
                reader = reader,
                approachPolyline = "o{g_sAzactiFlAtE`AhERrBL~A?f@ElAErAGx@I`A[lD",
                maneuverType = ManeuverType.LEFT,
                streetName = "Main Street",
                instructionEn = "Turn left"
            )
            assertEquals(0, sprOff.lanes.size)
            assertEquals(2, sprOn.lanes.size)
            assertEquals(listOf(0), LaneGuidanceDecision.evaluate(sprOn).primaryTargetIndices)

            // 4. Beltline Hwy (OR 569) interchange approach (matches real 4-lane Randy Papé Beltline `|||slight_right` at junction endpoint)
            val (beltOff, beltOn) = replayCase(
                label = "beltline_or569_right",
                reader = reader,
                approachPolyline = "{ttasA|n~tiF?wiA",
                maneuverType = ManeuverType.RIGHT,
                streetName = "Randy Papé Beltline",
                instructionEn = "Turn right",
                isHighway = true
            )
            assertEquals(0, beltOff.lanes.size)
            assertTrue("Expected >= 4 lanes on Beltline OR 569", beltOn.lanes.size >= 4)
            assertEquals(listOf(beltOn.lanes.lastIndex), LaneGuidanceDecision.evaluate(beltOn).primaryTargetIndices)

            // 5. I-5 Exit 195A (Beltline Road East; Springfield; Gateway Mall)
            val exit195APoly = ValhallaPolylineAndGeo.encodePolyline6(
                listOf(LatLon(44.0793, -123.0469), LatLon(44.080313, -123.046669))
            )
            val (i5aOff, i5aOn) = replayCase(
                label = "i5_exit_195a_beltline_east",
                reader = reader,
                approachPolyline = exit195APoly,
                maneuverType = ManeuverType.EXIT_RIGHT,
                streetName = "I-5",
                instructionEn = "Take the exit toward Beltline Road East Springfield",
                outgoingBearingLatLon = LatLon(44.0815, -123.0459),
                isHighway = true,
                isExit = true
            )
            assertEquals(emptyList<String>(), i5aOff.signpost?.exitNumbers.orEmpty())
            assertNotNull("Expected matched exit number for I-5 Exit 195A", i5aOn.signpost?.exitNumbers?.firstOrNull())

            // 6. I-5 Exit 194A (Springfield)
            val exit194APoly = ValhallaPolylineAndGeo.encodePolyline6(
                listOf(LatLon(44.0612, -123.0512), LatLon(44.062199, -123.050998))
            )
            val (i5bOff, i5bOn) = replayCase(
                label = "i5_exit_194a_springfield",
                reader = reader,
                approachPolyline = exit194APoly,
                maneuverType = ManeuverType.EXIT_RIGHT,
                streetName = "I-5",
                instructionEn = "Take the exit toward Springfield",
                outgoingBearingLatLon = LatLon(44.0625, -123.0497),
                isHighway = true,
                isExit = true
            )
            assertEquals(emptyList<String>(), i5bOff.signpost?.exitNumbers.orEmpty())
            assertEquals(listOf("194A"), i5bOn.signpost?.exitNumbers)
        } finally {
            mirror.delete()
        }
    }
}

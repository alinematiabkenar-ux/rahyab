package com.example

import com.example.data.packs.AdvancedRoadCounts
import com.example.data.packs.AdvancedRoadDataReader
import com.example.data.packs.AdvancedRoadPackEntry
import com.example.data.packs.InstalledAdvancedRoadPack
import com.example.data.packs.OsmExitNodeRecord
import com.example.data.packs.RouteOsmLaneData
import com.example.i18n.AppLanguage
import com.example.map.LaneHighlightColor
import com.example.navigation.ExitFieldSource
import com.example.navigation.HighwaySignpost
import com.example.navigation.LaneDirection
import com.example.navigation.LaneDisplaySurface
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LatLon
import com.example.navigation.ManeuverTimingPlanner
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteExtrasPipeline
import com.example.navigation.RouteManeuver
import com.example.navigation.TravelMode
import com.example.navigation.ValhallaPolylineAndGeo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Required/optional real-pack integration test replaying real published Oregon rows through
 * [RouteExtrasPipeline.enrich] (no hardcoded version, SHA-256, or table counts).
 *
 * Modes:
 * - Required CI mode: pass `-Drahyab.oregonPackPath=<path> -Drahyab.requireRealPack=true`.
 *   Missing, unreadable, corrupt, or parity-failing packs FAIL loudly instead of skipping.
 * - Optional local mode (default): checks `-Drahyab.oregonPackPath` or
 *   `enhancement-pipeline/dist/published/or_advanced_roads.db` and skips via `assumeTrue` only
 *   when absent.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OregonRealPackReplayTest {

    private data class PackMeta(
        val buildVersion: String,
        val schemaVersion: String,
        val packFormat: String,
        val builtAtUtc: String,
        val regionId: String,
        val sha256: String,
        val counts: AdvancedRoadCounts,
        val rtreeParityOk: Boolean,
        val integrityOk: Boolean
    )

    private fun isRequiredMode(): Boolean =
        System.getProperty("rahyab.requireRealPack")?.equals("true", ignoreCase = true) == true

    private fun locatePackFile(): File {
        val explicit = System.getProperty("rahyab.oregonPackPath")?.trim().orEmpty()
        if (explicit.isNotEmpty()) {
            val f = File(explicit)
            return if (f.isAbsolute || f.exists()) f else File("..", explicit)
        }
        val candidates = listOf(
            File("enhancement-pipeline/dist/published/or_advanced_roads.db"),
            File("../enhancement-pipeline/dist/published/or_advanced_roads.db")
        )
        return candidates.firstOrNull { it.isFile && it.length() > 1_000_000L } ?: candidates.first()
    }

    private fun mirrorAndInspectPack(srcDb: File, dstDb: File, swap195AB: Boolean = false): PackMeta {
        val py = """
import hashlib, json, sqlite3, sys
src, dst, swap_flag = sys.argv[1], sys.argv[2], sys.argv[3] == "true"
h = hashlib.sha256()
with open(src, "rb") as f:
    for chunk in iter(lambda: f.read(1 << 20), b""):
        h.update(chunk)
sha = h.hexdigest()

sc = sqlite3.connect(src)
integ = sc.execute("PRAGMA integrity_check").fetchone()[0]
meta = dict(sc.execute("SELECT key, value FROM meta").fetchall())
parity_ok = True
for tbl, pk, rt in [
    ("road_segments", "id", "road_segments_rtree"),
    ("traffic_signals", "id", "traffic_signals_rtree"),
    ("highway_exits", "id", "highway_exits_rtree"),
    ("road_restrictions", "id", "road_restrictions_rtree"),
    ("osm_lane_ways", "way_id", "osm_lane_ways_rtree"),
    ("osm_exit_nodes", "node_id", "osm_exit_nodes_rtree"),
]:
    t_ids = {r[0] for r in sc.execute(f"SELECT {pk} FROM {tbl}")}
    r_ids = {r[0] for r in sc.execute(f"SELECT id FROM {rt}")}
    if t_ids != r_ids:
        parity_ok = False
        print(f"PARITY_FAIL {tbl}: table={len(t_ids)} rtree={len(r_ids)} missing={len(t_ids-r_ids)} extra={len(r_ids-t_ids)}")

counts = [
    sc.execute("SELECT COUNT(*) FROM road_segments").fetchone()[0],
    sc.execute("SELECT COUNT(*) FROM traffic_signals").fetchone()[0],
    sc.execute("SELECT COUNT(*) FROM highway_exits").fetchone()[0],
    sc.execute("SELECT COUNT(*) FROM road_restrictions").fetchone()[0],
]

dc = sqlite3.connect(dst)
for tbl in ['meta', 'datasets', 'road_segments', 'traffic_signals', 'highway_exits', 'road_restrictions', 'osm_lane_ways', 'osm_exit_nodes']:
    sql = sc.execute("SELECT sql FROM sqlite_master WHERE type='table' AND name=?", (tbl,)).fetchone()[0]
    dc.execute(sql)
for rt in ['road_segments_rtree', 'traffic_signals_rtree', 'highway_exits_rtree', 'road_restrictions_rtree', 'osm_lane_ways_rtree', 'osm_exit_nodes_rtree']:
    dc.execute(f"CREATE TABLE {rt} (id INTEGER PRIMARY KEY, min_lon REAL, max_lon REAL, min_lat REAL, max_lat REAL)")

dc.executemany("INSERT INTO meta VALUES (?,?)", sc.execute("SELECT * FROM meta").fetchall())
d_cols = len(sc.execute("PRAGMA table_info(datasets)").fetchall())
dc.executemany("INSERT INTO datasets VALUES (" + ",".join("?"*d_cols) + ")", sc.execute("SELECT * FROM datasets").fetchall())

lat_min, lat_max, lon_min, lon_max = 44.00, 44.13, -123.18, -122.95
def copy_tbl(tbl, id_col):
    rows = sc.execute(f"SELECT t.* FROM {tbl} t JOIN {tbl}_rtree r ON r.id=t.{id_col} WHERE r.min_lat<=? AND r.max_lat>=? AND r.min_lon<=? AND r.max_lon>=?", (lat_max, lat_min, lon_max, lon_min)).fetchall()
    if rows:
        dc.executemany(f"INSERT OR IGNORE INTO {tbl} VALUES (" + ",".join("?"*len(rows[0])) + ")", rows)
    rrows = sc.execute(f"SELECT id, min_lon, max_lon, min_lat, max_lat FROM {tbl}_rtree WHERE min_lat<=? AND max_lat>=? AND min_lon<=? AND max_lon>=?", (lat_max, lat_min, lon_max, lon_min)).fetchall()
    if rrows:
        dc.executemany(f"INSERT OR IGNORE INTO {tbl}_rtree VALUES (?,?,?,?,?)", rrows)

for t, pk in [('road_segments','id'),('traffic_signals','id'),('highway_exits','id'),('road_restrictions','id'),('osm_lane_ways','way_id'),('osm_exit_nodes','node_id')]:
    copy_tbl(t, pk)

if swap_flag:
    dc.execute("UPDATE highway_exits SET exit_number='TEMP_SWAP' WHERE exit_number='195A'")
    dc.execute("UPDATE highway_exits SET exit_number='195A' WHERE exit_number='195B'")
    dc.execute("UPDATE highway_exits SET exit_number='195B' WHERE exit_number='TEMP_SWAP'")
    dc.execute("UPDATE osm_exit_nodes SET ref='195B' WHERE ref='195A'")

dc.commit()
sc.close()
dc.close()
print("META_JSON:" + json.dumps({
    "build_version": meta.get("build_version", ""),
    "schema_version": meta.get("schema_version", ""),
    "pack_format": meta.get("pack_format", ""),
    "built_at_utc": meta.get("built_at_utc", ""),
    "region_id": meta.get("region_id", ""),
    "sha256": sha,
    "counts": counts,
    "rtree_parity_ok": parity_ok,
    "integrity_ok": integ == "ok",
}))
        """.trimIndent()
        val proc = ProcessBuilder("python3", "-c", py, srcDb.absolutePath, dstDb.absolutePath, swap195AB.toString())
            .redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        assertEquals("Failed to inspect/mirror real pack: $out", 0, code)
        val line = out.lineSequence().firstOrNull { it.startsWith("META_JSON:") }
            ?: error("Missing META_JSON in python output: $out")
        val json = org.json.JSONObject(line.removePrefix("META_JSON:"))
        val cArr = json.getJSONArray("counts")
        return PackMeta(
            buildVersion = json.getString("build_version"),
            schemaVersion = json.getString("schema_version"),
            packFormat = json.getString("pack_format"),
            builtAtUtc = json.getString("built_at_utc"),
            regionId = json.getString("region_id"),
            sha256 = json.getString("sha256"),
            counts = AdvancedRoadCounts(cArr.getInt(0), cArr.getInt(1), cArr.getInt(2), cArr.getInt(3)),
            rtreeParityOk = json.getBoolean("rtree_parity_ok"),
            integrityOk = json.getBoolean("integrity_ok")
        )
    }

    private fun openRealReader(dbFile: File, meta: PackMeta): AdvancedRoadDataReader {
        val entry = AdvancedRoadPackEntry(
            id = "${meta.regionId}_advanced_roads",
            regionId = meta.regionId,
            nameEn = "Oregon",
            nameFa = "اورگن",
            filename = dbFile.name,
            version = meta.buildVersion,
            schemaVersion = meta.schemaVersion,
            packFormat = meta.packFormat,
            builtAtUtc = meta.builtAtUtc,
            sizeBytes = dbFile.length(),
            sha256 = meta.sha256,
            downloadUrl = ""
        )
        val installed = InstalledAdvancedRoadPack(
            entry = entry,
            file = dbFile,
            installedVersion = meta.buildVersion,
            schemaVersion = meta.schemaVersion,
            builtAtUtc = meta.builtAtUtc,
            counts = meta.counts,
            datasets = emptyList()
        )
        return AdvancedRoadDataReader(packProvider = { listOf(installed) }, sqliteDriver = RobolectricSqliteTestDriver())
    }

    private fun buildTurnRoute(
        id: String,
        approachPolyline: String,
        incomingStreet: String,
        outgoingStreet: String,
        outgoingPt: LatLon,
        maneuverType: ManeuverType,
        instructionEn: String,
        incomingWayId: Long? = null,
        outgoingWayId: Long? = null,
        isHighway: Boolean = false,
        isExit: Boolean = false,
        existingLanes: List<LaneInfo> = emptyList(),
        existingSignpost: HighwaySignpost? = null
    ): OfflineRoute {
        val pts = ValhallaPolylineAndGeo.decodePolyline6(approachPolyline)
        require(pts.size >= 2) { "Need >=2 points for $id" }
        val shape = pts + outgoingPt
        val pivot = pts.lastIndex
        val wayIds = LinkedHashMap<Int, Long>()
        if (incomingWayId != null) {
            for (i in 0 until pivot) wayIds[i] = incomingWayId
        }
        if (outgoingWayId != null) {
            wayIds[pivot] = outgoingWayId
        }
        val mPrev = RouteManeuver(
            index = 0, type = ManeuverType.DEPART, instructionEn = "Start on $incomingStreet",
            streetNames = listOf(incomingStreet), lengthMeters = 200.0, timeSeconds = 15.0,
            beginShapeIndex = 0, endShapeIndex = pivot, lat = pts.first().lat, lon = pts.first().lon,
            isHighwayRoad = isHighway
        )
        val mTurn = RouteManeuver(
            index = 1, type = maneuverType, instructionEn = instructionEn,
            streetNames = listOf(outgoingStreet), lengthMeters = 300.0,
            timeSeconds = if (isHighway) 12.0 else 25.0,
            beginShapeIndex = pivot, endShapeIndex = shape.lastIndex,
            lat = pts.last().lat, lon = pts.last().lon,
            signpost = existingSignpost, lanes = existingLanes,
            isHighwayRoad = isHighway, isHighwayExitOrSplit = isExit
        )
        return OfflineRoute(
            id = id, summaryLabel = id, distanceMeters = 500.0, durationSeconds = 40.0,
            shape = shape, maneuvers = listOf(mPrev, mTurn), travelMode = TravelMode.DRIVE,
            edgeWayIdsByShapeIndex = wayIds
        )
    }

    private fun coreNode838289902(): OsmExitNodeRecord = OsmExitNodeRecord(
        nodeId = 838289902L, lat = 44.0803127, lon = -123.0466685, ref = "195A"
    )

    @Test
    fun replayRealOregonApproaches_requiredOrOptional() {
        val srcDb = locatePackFile()
        if (!srcDb.isFile || srcDb.length() < 1_000_000L) {
            if (isRequiredMode()) {
                fail("REQUIRED real Oregon pack missing or invalid at ${srcDb.absolutePath}")
            } else {
                assumeTrue("Optional real Oregon pack not present at ${srcDb.path}", false)
            }
        }
        val mirror = Files.createTempFile("or_replay_pub_", ".db").toFile()
        val swappedMirror = Files.createTempFile("or_replay_swapped_", ".db").toFile()
        try {
            val meta = mirrorAndInspectPack(srcDb, mirror, swap195AB = false)
            println("REAL_PACK version=${meta.buildVersion} sha256=${meta.sha256} counts=${meta.counts} integrity=${meta.integrityOk} rtreeParity=${meta.rtreeParityOk}")
            assertTrue("PRAGMA integrity_check failed on ${srcDb.name}", meta.integrityOk)
            assertTrue("R*Tree ID-set parity failed on ${srcDb.name}", meta.rtreeParityOk)
            assertEquals("rahyab_advanced_roads_v1", meta.packFormat)

            val reader = openRealReader(mirror, meta)
            assertTrue("Mirrored Oregon pack failed validation", reader.hasAnyValidPack())

            // 1. I-5 Exit 195B at 44.0803127,-123.0466685 WITH core node 838289902 (195A) & ZERO destination text
            val route195B = buildTurnRoute(
                id = "i5_195b_no_dest",
                approachPolyline = ValhallaPolylineAndGeo.encodePolyline6(
                    listOf(LatLon(44.0794, -123.04685), LatLon(44.0803127, -123.0466685))
                ),
                incomingStreet = "I-5",
                outgoingStreet = "Randy Papé Beltline",
                outgoingPt = LatLon(44.0809117, -123.0465392),
                maneuverType = ManeuverType.EXIT_RIGHT,
                instructionEn = "Take the exit",
                outgoingWayId = 303113580L,
                isHighway = true,
                isExit = true
            )
            val core195BOsm = RouteOsmLaneData(
                routeId = route195B.id,
                exitNodesByManeuverIndex = mapOf(1 to coreNode838289902()),
                exitCandidatesByManeuverIndex = mapOf(1 to listOf(coreNode838289902()))
            )
            val legacyWrong = RouteExtrasPipeline.enrich(route195B, core195BOsm, advancedRoadDataReader = reader, legacyNearestNodeFirst = true).maneuvers[1]
            val fixed195B = RouteExtrasPipeline.enrich(route195B, core195BOsm, advancedRoadDataReader = reader, legacyNearestNodeFirst = false).maneuvers[1]
            val noPack195B = RouteExtrasPipeline.enrich(route195B, core195BOsm, advancedRoadDataReader = null).maneuvers[1]
            println("EXIT_195B noPack=${noPack195B.signpost} legacy=${legacyWrong.signpost} fixed=${fixed195B.signpost} prov=${fixed195B.signpostProvenance}")
            assertEquals(listOf("195A"), noPack195B.signpost?.exitNumbers)
            assertEquals(ExitFieldSource.OSM_CORE_PROVISIONAL, noPack195B.signpostProvenance.numberSource)
            assertEquals(listOf("195B"), fixed195B.signpost?.exitNumbers)
            assertEquals(ExitFieldSource.OSM_BRANCH_VERIFIED, fixed195B.signpostProvenance.numberSource)
            assertFalse("195B must never inherit 195A destination", fixed195B.signpost?.exitNames.orEmpty().any { it.contains("Gateway", ignoreCase = true) })
            assertTrue("195B must keep its own Beltline/Airport/Florence destination", fixed195B.signpost?.exitNames.orEmpty().any { it.contains("Airport", ignoreCase = true) })

            // 2. I-5 Exit 195A at exact same coordinate 44.0803127,-123.0466685
            val route195A = buildTurnRoute(
                id = "i5_195a",
                approachPolyline = ValhallaPolylineAndGeo.encodePolyline6(
                    listOf(LatLon(44.0794, -123.04685), LatLon(44.0803127, -123.0466685))
                ),
                incomingStreet = "I-5",
                outgoingStreet = "Beltline Road East",
                outgoingPt = LatLon(44.08057, -123.046548),
                maneuverType = ManeuverType.EXIT_RIGHT,
                instructionEn = "Take the exit",
                outgoingWayId = 1124885805L,
                isHighway = true,
                isExit = true
            )
            val fixed195A = RouteExtrasPipeline.enrich(route195A, core195BOsm, advancedRoadDataReader = reader).maneuvers[1]
            println("EXIT_195A fixed=${fixed195A.signpost} prov=${fixed195A.signpostProvenance}")
            assertEquals(listOf("195A"), fixed195A.signpost?.exitNumbers)
            assertTrue("195A must keep its own Gateway/Springfield destination", fixed195A.signpost?.exitNames.orEmpty().any { it.contains("Gateway", ignoreCase = true) })
            assertFalse("195A must never mix 195B Airport destination", fixed195A.signpost?.exitNames.orEmpty().any { it.contains("Airport", ignoreCase = true) })

            // 3. Negative control: swap 195A <-> 195B in DB -> assertions MUST flip!
            val swappedMeta = mirrorAndInspectPack(srcDb, swappedMirror, swap195AB = true)
            val swappedReader = openRealReader(swappedMirror, swappedMeta)
            val swapped195B = RouteExtrasPipeline.enrich(route195B, core195BOsm, advancedRoadDataReader = swappedReader).maneuvers[1]
            val swapped195A = RouteExtrasPipeline.enrich(route195A, core195BOsm, advancedRoadDataReader = swappedReader).maneuvers[1]
            assertEquals("Negative control: swapped DB must surface wrong ref on 195B branch", listOf("195A"), swapped195B.signpost?.exitNumbers)
            assertEquals("Negative control: swapped DB must surface wrong ref on 195A branch", listOf("195B"), swapped195A.signpost?.exitNumbers)

            // 4. I-5 Exit 194A retained
            val route194A = buildTurnRoute(
                id = "i5_194a",
                approachPolyline = ValhallaPolylineAndGeo.encodePolyline6(
                    listOf(LatLon(44.0612, -123.0512), LatLon(44.062199, -123.050998))
                ),
                incomingStreet = "I-5",
                outgoingStreet = "OR 126",
                outgoingPt = LatLon(44.0625, -123.0497),
                maneuverType = ManeuverType.EXIT_RIGHT,
                instructionEn = "Take the exit",
                isHighway = true,
                isExit = true
            )
            val fixed194A = RouteExtrasPipeline.enrich(route194A, null, advancedRoadDataReader = reader).maneuvers[1]
            assertEquals(listOf("194A"), fixed194A.signpost?.exitNumbers)

            // 5. Real way 498988295 (High St turning right onto DIFFERENT street East 8th Ave)
            val highStRoute = buildTurnRoute(
                id = "eugene_high_st_498988295",
                approachPolyline = "qav_sAdpuwiFeAHsCF",
                incomingStreet = "High Street",
                outgoingStreet = "East 8th Avenue",
                outgoingPt = LatLon(44.0515, -123.0890),
                maneuverType = ManeuverType.RIGHT,
                instructionEn = "Turn right onto East 8th Avenue",
                incomingWayId = 498988295L
            )
            val highOff = RouteExtrasPipeline.enrich(highStRoute, null, advancedRoadDataReader = null).maneuvers[1]
            val highOn = RouteExtrasPipeline.enrich(highStRoute, null, advancedRoadDataReader = reader).maneuvers[1]
            assertEquals(0, highOff.lanes.size)
            assertEquals(3, highOn.lanes.size)
            assertTrue(LaneGuidanceDecision.evaluate(highOn).hasActionableLaneGuidance)

            // 6. Real way 498988289 (East 11th Ave EmX bus lane WITH turn:lanes)
            val e11Route = buildTurnRoute(
                id = "eugene_e11_498988289",
                approachPolyline = "cum_sAvawwiFAbPAlUBpG",
                incomingStreet = "East 11th Avenue",
                outgoingStreet = "East 11th Avenue",
                outgoingPt = LatLon(44.04771, -123.0920),
                maneuverType = ManeuverType.STRAIGHT,
                instructionEn = "Continue straight on East 11th Avenue",
                incomingWayId = 498988289L
            )
            val e11On = RouteExtrasPipeline.enrich(e11Route, null, advancedRoadDataReader = reader).maneuvers[1]
            assertEquals(3, e11On.lanes.size)
            assertTrue("Rightmost EmX bus lane must be restricted", e11On.lanes[2].isRestrictedForCars)
            assertFalse(LaneGuidanceDecision.evaluate(e11On).primaryTargetIndices.contains(2))

            // 7. Real way 87663417 (Main St / OR 126 Business turning left onto DIFFERENT cross street)
            val mainStRoute = buildTurnRoute(
                id = "springfield_main_87663417",
                approachPolyline = "o{g_sAzactiFlAtE`AhERrBL~A?f@ElAErAGx@I`A[lD",
                incomingStreet = "Main Street",
                outgoingStreet = "South A Street",
                outgoingPt = LatLon(44.0450, -122.9990),
                maneuverType = ManeuverType.LEFT,
                instructionEn = "Turn left onto South A Street",
                incomingWayId = 87663417L
            )
            val mainOn = RouteExtrasPipeline.enrich(mainStRoute, null, advancedRoadDataReader = reader).maneuvers[1]
            assertEquals(2, mainOn.lanes.size)
            assertEquals(listOf(0), LaneGuidanceDecision.evaluate(mainOn).primaryTargetIndices)

            // 8. Real restriction-only row w5499695 (Kincaid St, turn_lanes=NULL, access=yes|no, bus=yes|designated)
            val valhalla2Lanes = listOf(
                LaneInfo(listOf(LaneDirection.THROUGH), listOf(LaneDirection.THROUGH), isRecommended = true, isActive = true, level = LaneHighlightTier.ACTIVE),
                LaneInfo(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), isRecommended = true, isActive = true, level = LaneHighlightTier.ACTIVE)
            )
            val kincaidRoute = buildTurnRoute(
                id = "eugene_kincaid_5499695_restriction_only",
                approachPolyline = "yki_sAf_cwiFkCAq\\B",
                incomingStreet = "Kincaid Street",
                outgoingStreet = "East 13th Avenue",
                outgoingPt = LatLon(44.0462, -123.0780),
                maneuverType = ManeuverType.RIGHT,
                instructionEn = "Turn right onto East 13th Avenue",
                incomingWayId = 5499695L,
                existingLanes = valhalla2Lanes
            )
            val kincaidOn = RouteExtrasPipeline.enrich(kincaidRoute, null, advancedRoadDataReader = reader).maneuvers[1]
            assertTrue("Restriction-only OSM way must restrict slot 1 even when turn:lanes is null", kincaidOn.lanes[1].isRestrictedForCars)
            assertFalse(kincaidOn.lanes[1].isActive)
            assertFalse(kincaidOn.lanes[1].isValid)

            // 9. Beltline OR 569 interchange check
            val beltRoute = buildTurnRoute(
                id = "beltline_or569",
                approachPolyline = "{ttasA|n~tiF?wiA",
                incomingStreet = "Randy Papé Beltline",
                outgoingStreet = "Delta Highway",
                outgoingPt = LatLon(44.0850, -123.1120),
                maneuverType = ManeuverType.RIGHT,
                instructionEn = "Turn right",
                incomingWayId = 1124584842L,
                isHighway = true
            )
            val beltOn = RouteExtrasPipeline.enrich(beltRoute, null, advancedRoadDataReader = reader).maneuvers[1]
            assertTrue("Expected >= 4 lanes on Beltline OR 569", beltOn.lanes.size >= 4)

            // Phone vs AA voice parity + planned threshold check
            val d195B = LaneGuidanceDecision.evaluate(fixed195B)
            val phoneCue = d195B.resolveVoiceCue(LaneDisplaySurface.PHONE_SCREEN, true, LaneHighlightColor.BLUE, false, AppLanguage.ENGLISH)
            val carCue = d195B.resolveVoiceCue(LaneDisplaySurface.ANDROID_AUTO, true, LaneHighlightColor.BLUE, false, AppLanguage.ENGLISH)
            assertEquals(phoneCue, carCue)
            val plannedM = ManeuverTimingPlanner.plannedPreparationThresholdMeters(highOn, null, 13.4f, false)
            assertTrue(plannedM > 100.0)
            assertNull(fixed195B.signpost?.exitNumbers?.firstOrNull { it.contains(";") })
            assertNotNull(fixed195B.signpostProvenance.matchedDatasetId)
        } finally {
            mirror.delete()
            swappedMirror.delete()
        }
    }
}

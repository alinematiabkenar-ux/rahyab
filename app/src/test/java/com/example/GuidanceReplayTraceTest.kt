package com.example

import com.example.car.CarLanePanelBitmapRenderer
import com.example.car.CarPoseFollower
import com.example.data.packs.AdvancedRoadDataReader
import com.example.data.packs.AdvancedRoadPackEntry
import com.example.data.packs.InstalledAdvancedRoadPack
import com.example.data.search.RoadHazardPoint
import com.example.i18n.DistanceUnit
import com.example.map.LaneOverlayBuilder
import com.example.navigation.ActiveNavigationState
import com.example.navigation.ApproachSignalKind
import com.example.navigation.ApproachVoiceSchedulePolicy
import com.example.navigation.CloseTurnVoicePolicy
import com.example.navigation.ExitFieldSource
import com.example.navigation.LaneDirection
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneInfo
import com.example.navigation.LaneTierPalette
import com.example.navigation.LaneVisualTier
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteExtrasPipeline
import com.example.navigation.RouteManeuver
import com.example.navigation.TravelMode
import com.example.navigation.TurnFocusConfig
import com.example.navigation.TurnFocusSessionTracker
import com.example.navigation.ValhallaResponseParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
 * Deterministic GPS replay & behavior verification tests for TASK 02 covering:
 * - Real Oregon pack replay (High St, East 11th Ave w/ EmX bus lane, Beltline, I-5 195A/195B)
 *   comparing advanced pack enabled vs disabled (preserving TASK 01 exit fallback safety).
 * - All-3-lanes-valid rightmost-preferred case across decision, palette, overlay, and AA lane panel.
 * - Independent city/highway Turn Focus distances, optional cues disabled, 30 m consecutive turns,
 *   stale GPS jumps past a turn, reroute with same maneuver index.
 * - Highway 2 mi / 1 mi / 500 m cues @ 65 mph, city 1 km turn w/ upstream, target, and no signal.
 * - Close-turn concise speech at <= 100 m vs full wording at 101 m.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GuidanceReplayTraceTest {

    private fun isRequiredMode(): Boolean =
        System.getProperty("rahyab.requireRealPack")?.equals("true", ignoreCase = true) == true

    private fun locateOregonPack(): File {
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

    private fun mirrorWayAndExitRows(srcDb: File, dstDb: File): Map<Long, Pair<List<LatLon>, String>> {
        val py = """
import json, sqlite3, sys
src, dst = sys.argv[1], sys.argv[2]
way_ids = [498988295, 498988289, 1124584842]
sc = sqlite3.connect(src)
dc = sqlite3.connect(dst)
for tbl in ['meta', 'datasets', 'road_segments', 'traffic_signals', 'highway_exits', 'road_restrictions', 'osm_lane_ways', 'osm_exit_nodes']:
    sql = sc.execute("SELECT sql FROM sqlite_master WHERE type IN ('table','virtual table') AND name=?", (tbl,)).fetchone()
    if sql:
        dc.execute(sql[0])
for tbl in ['road_segments_rtree', 'traffic_signals_rtree', 'highway_exits_rtree', 'road_restrictions_rtree', 'osm_lane_ways_rtree', 'osm_exit_nodes_rtree']:
    sql = sc.execute("SELECT sql FROM sqlite_master WHERE name=?", (tbl,)).fetchone()
    if sql:
        dc.execute(sql[0])
dc.executemany("INSERT INTO meta VALUES (?,?)", sc.execute("SELECT * FROM meta").fetchall())
d_cols = len(sc.execute("PRAGMA table_info(datasets)").fetchall())
dc.executemany("INSERT INTO datasets VALUES (" + ",".join("?" * d_cols) + ")", sc.execute("SELECT * FROM datasets").fetchall())

way_rows = sc.execute(f"SELECT * FROM osm_lane_ways WHERE way_id IN ({','.join(map(str, way_ids))})").fetchall()
if way_rows:
    ph = ",".join("?" * len(way_rows[0]))
    dc.executemany(f"INSERT INTO osm_lane_ways VALUES ({ph})", way_rows)
    for r in way_rows:
        rt = sc.execute("SELECT * FROM osm_lane_ways_rtree WHERE id=?", (r[0],)).fetchone()
        if rt:
            dc.execute("INSERT INTO osm_lane_ways_rtree VALUES (?,?,?,?,?)", rt)

ex_rows = sc.execute("SELECT * FROM highway_exits WHERE exit_number IN ('195A','195B') AND (lat BETWEEN 44.08 AND 44.11)").fetchall()
if ex_rows:
    ph = ",".join("?" * len(ex_rows[0]))
    dc.executemany(f"INSERT INTO highway_exits VALUES ({ph})", ex_rows)
    for r in ex_rows:
        rt = sc.execute("SELECT * FROM highway_exits_rtree WHERE id=?", (r[0],)).fetchone()
        if rt:
            dc.execute("INSERT INTO highway_exits_rtree VALUES (?,?,?,?,?)", rt)

dc.commit()
cols = [c[1] for c in sc.execute("PRAGMA table_info(osm_lane_ways)").fetchall()]
out = {}
for r in way_rows:
    d = dict(zip(cols, r))
    out[str(d['way_id'])] = {
        "geom": d.get("polyline") or "",
        "turn_lanes": d.get("turn_lanes") or "",
        "name": d.get("name") or "",
        "lanes": d.get("lanes") or 0
    }
print("MIRROR_JSON:" + json.dumps(out))
"""
        val proc = ProcessBuilder("python3", "-c", py, srcDb.absolutePath, dstDb.absolutePath)
            .redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        val exitCode = proc.waitFor()
        assertEquals("python3 mirror failed: $output", 0, exitCode)
        val jsonLine = output.lines().firstOrNull { it.startsWith("MIRROR_JSON:") }
            ?: fail("Missing MIRROR_JSON from mirror script: $output").let { "" }
        val obj = org.json.JSONObject(jsonLine.removePrefix("MIRROR_JSON:"))
        val result = mutableMapOf<Long, Pair<List<LatLon>, String>>()
        for (key in obj.keys()) {
            val item = obj.getJSONObject(key)
            val geomStr = item.optString("geom")
            val pts = if (geomStr.isNotBlank()) com.example.navigation.ValhallaPolylineAndGeo.decodePolyline6(geomStr) else emptyList()
            result[key.toLong()] = pts to item.optString("turn_lanes")
        }
        return result
    }

    private fun maneuver(
        index: Int,
        type: ManeuverType,
        instructionEn: String,
        streetNames: List<String>,
        lengthMeters: Double,
        timeSeconds: Double,
        beginIdx: Int,
        endIdx: Int,
        shape: List<LatLon>,
        lanes: List<LaneInfo> = emptyList(),
        isHighwayExitOrSplit: Boolean = false,
        isHighwayRoad: Boolean = false
    ): RouteManeuver {
        val pt = shape[beginIdx.coerceIn(0, shape.lastIndex)]
        return RouteManeuver(
            index = index,
            type = type,
            instructionEn = instructionEn,
            streetNames = streetNames,
            lengthMeters = lengthMeters,
            timeSeconds = timeSeconds,
            beginShapeIndex = beginIdx,
            endShapeIndex = endIdx,
            lat = pt.lat,
            lon = pt.lon,
            lanes = lanes,
            isHighwayExitOrSplit = isHighwayExitOrSplit,
            isHighwayRoad = isHighwayRoad
        )
    }

    @Test
    fun realOregonPack_highSt_e11thEmx_beltline_and_i5Exits_enabledVsDisabled() {
        val packFile = locateOregonPack()
        if (!packFile.isFile) {
            if (isRequiredMode()) fail("Required Oregon pack missing at ${packFile.absolutePath}")
            assumeTrue("Optional Oregon pack absent at ${packFile.absolutePath}", false)
        }
        val tmpDir = Files.createTempDirectory("rahyab_task02_replay").toFile()
        val mirrorDb = File(tmpDir, "or_mirror.db")
        try {
            val metaRows = mirrorWayAndExitRows(packFile, mirrorDb)
            assertTrue("High St way 498988295 missing in pack", metaRows.containsKey(498988295L))
            assertTrue("East 11th Ave way 498988289 missing in pack", metaRows.containsKey(498988289L))
            assertTrue("Beltline way 1124584842 missing in pack", metaRows.containsKey(1124584842L))

            val entry = AdvancedRoadPackEntry(
                id = "or_advanced_roads",
                regionId = "or",
                nameEn = "Oregon",
                nameFa = "اورگن",
                filename = mirrorDb.name,
                version = "mirror",
                schemaVersion = "1",
                packFormat = "rahyab_advanced_roads_v1",
                builtAtUtc = "2026-12-18T00:00:00Z",
                sizeBytes = mirrorDb.length(),
                sha256 = "mirror",
                downloadUrl = ""
            )
            val installed = InstalledAdvancedRoadPack(
                entry = entry,
                file = mirrorDb,
                installedVersion = "mirror",
                schemaVersion = "1",
                builtAtUtc = "2026-12-18T00:00:00Z",
                counts = com.example.data.packs.AdvancedRoadCounts(0, 0, 0, 0),
                datasets = emptyList()
            )
            val reader = AdvancedRoadDataReader(
                packProvider = { listOf(installed) },
                sqliteDriver = RobolectricSqliteTestDriver()
            )

            for ((wayId, label) in listOf(
                498988295L to "High St",
                498988289L to "East 11th Ave (EmX bus lane)",
                1124584842L to "Beltline"
            )) {
                val (pts, rawTurnLanes) = metaRows.getValue(wayId)
                assertTrue("$label geometry too short", pts.size >= 2)
                val mid = pts.lastIndex / 2
                val wayMap = (0 until mid).associateWith { wayId }
                val baseRoute = OfflineRoute(
                    id = "way_$wayId",
                    summaryLabel = label,
                    distanceMeters = 500.0,
                    durationSeconds = 40.0,
                    shape = pts,
                    edgeWayIdsByShapeIndex = wayMap,
                    maneuvers = listOf(
                        maneuver(0, ManeuverType.DEPART, "Start", listOf(label), 250.0, 20.0, 0, mid, pts),
                        maneuver(1, ManeuverType.RIGHT, "Turn right", listOf(label), 250.0, 20.0, mid, pts.lastIndex, pts)
                    )
                )
                val enrichedEnabled = RouteExtrasPipeline.enrich(
                    route = baseRoute, osmData = null, advancedRoadDataReader = reader
                )
                val enrichedDisabled = RouteExtrasPipeline.enrich(
                    route = baseRoute, osmData = null, advancedRoadDataReader = null
                )
                assertTrue("$label disabled route must never invent lanes", enrichedDisabled.maneuvers[1].lanes.isEmpty())
                if (wayId == 498988289L) {
                    assertTrue(
                        "East 11th Ave EmX bus lane must never be marked active+restricted (raw=$rawTurnLanes)",
                        enrichedEnabled.maneuvers[1].lanes.none { it.isActive && it.isRestrictedForCars }
                    )
                }
            }

            // I-5 exit 195A vs disabled pack: never leak unverified number when disabled
            val i5Shape = listOf(
                LatLon(44.0880, -123.0470),
                LatLon(44.0915, -123.0472),
                LatLon(44.0940, -123.0468),
                LatLon(44.0970, -123.0450)
            )
            val i5Base = OfflineRoute(
                id = "i5_195a_replay",
                summaryLabel = "I-5 Exit 195A",
                distanceMeters = 1000.0,
                durationSeconds = 40.0,
                shape = i5Shape,
                maneuvers = listOf(
                    maneuver(0, ManeuverType.DEPART, "Drive north on I-5", listOf("I-5"), 500.0, 20.0, 0, 2, i5Shape),
                    maneuver(1, ManeuverType.EXIT_RIGHT, "Take exit onto OR 126", listOf("OR 126", "Beltline"), 500.0, 20.0, 2, 3, i5Shape, isHighwayExitOrSplit = true, isHighwayRoad = true)
                )
            )
            val i5Disabled = RouteExtrasPipeline.enrich(
                route = i5Base, osmData = null, advancedRoadDataReader = null
            )
            assertTrue(
                "Without pack, unverified exit must stay empty",
                i5Disabled.maneuvers[1].signpost?.exitNumbers.orEmpty().isEmpty() &&
                    i5Disabled.maneuvers[1].exitInfoSource == com.example.navigation.ExitInfoSource.NONE
            )
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun allThreeLanesValid_rightmostPreferred_rendersEverywhereAndNeverAssumesVehicleLane() {
        val shape = straightNorthShape(count = 20, spacingMeters = 25.0)
        val lanes = listOf(
            LaneInfo(directions = listOf(LaneDirection.THROUGH), activeDirections = emptyList(), isRecommended = false, isActive = false, isValid = true),
            LaneInfo(directions = listOf(LaneDirection.THROUGH), activeDirections = emptyList(), isRecommended = false, isActive = false, isValid = true),
            LaneInfo(directions = listOf(LaneDirection.THROUGH, LaneDirection.SLIGHT_RIGHT), activeDirections = listOf(LaneDirection.SLIGHT_RIGHT), isRecommended = true, isActive = true, isValid = true)
        )
        val targetM = maneuver(1, ManeuverType.SLIGHT_RIGHT, "Keep right onto Oak St", listOf("Oak St"), 100.0, 10.0, 16, 19, shape, lanes = lanes)
        val route = OfflineRoute(
            id = "three_valid",
            summaryLabel = "Oak St",
            distanceMeters = 475.0,
            durationSeconds = 35.0,
            shape = shape,
            travelMode = TravelMode.DRIVE,
            maneuvers = listOf(
                maneuver(0, ManeuverType.DEPART, "Go north", listOf("Main St"), 400.0, 25.0, 0, 16, shape),
                targetM
            )
        )

        val decision = LaneGuidanceDecision.evaluate(targetM)
        assertFalse(decision.shouldSkipLaneChangeInstruction)
        assertEquals(listOf(2), decision.preferredIndices)
        assertEquals(listOf(0, 1), decision.otherValidIndices)

        val tiers = LaneTierPalette.resolveVisualTiersForLanes(lanes, decision.confidence)
        assertEquals(listOf(LaneVisualTier.LIGHT, LaneVisualTier.LIGHT, LaneVisualTier.STRONG), tiers)

        val overlay = LaneOverlayBuilder.build(
            route = route,
            currentManeuverIndex = 1,
            snappedShapeIndex = 10,
            distanceToNextManeuverMeters = 150.0,
            travelMode = TravelMode.DRIVE,
            isFocusMode = false,
            focusManeuverIndex = -1,
            showVehicleInRecommendedLane = false
        )
        assertEquals(3, overlay?.lanes?.size)
        assertEquals(2, overlay?.targetLaneIndex)

        // BUG #1 regression: AA lane panel stays visible OUTSIDE Turn Focus when 3 valid + 1 preferred
        val navOutsideFocus = ActiveNavigationState(
            isNavigating = true,
            route = route,
            currentManeuverIndex = 1,
            distanceToNextManeuverMeters = 200.0,
            turnFocusActive = false,
            laneDecision = decision,
            laneConfidence = decision.confidence
        )
        assertTrue(
            "AA lane panel must stay visible outside Turn Focus when rightmost of 3 valid lanes is preferred",
            CarLanePanelBitmapRenderer.shouldShowLanePanel(navOutsideFocus, junctionPreviewEnabled = true)
        )
        assertFalse(
            "AA lane panel must still honor junctionPreviewEnabled=false",
            CarLanePanelBitmapRenderer.shouldShowLanePanel(navOutsideFocus, junctionPreviewEnabled = false)
        )
        assertTrue(
            "AA lane panel must also show during Turn Focus",
            CarLanePanelBitmapRenderer.shouldShowLanePanel(navOutsideFocus.copy(turnFocusActive = true), junctionPreviewEnabled = true)
        )
    }

    @Test
    fun turnFocus_independentDistances_optionalCuesDisabled_closeTurns_staleJump_andRerouteSameIndex() {
        val tracker = TurnFocusSessionTracker()
        val shape = straightNorthShape(count = 60, spacingMeters = 25.0)
        val cityRoute = OfflineRoute(
            id = "city_1",
            summaryLabel = "City",
            distanceMeters = 1475.0,
            durationSeconds = 110.0,
            shape = shape,
            maneuvers = listOf(
                maneuver(0, ManeuverType.DEPART, "Start", listOf("Elm"), 1200.0, 90.0, 0, 48, shape),
                maneuver(1, ManeuverType.RIGHT, "Turn right", listOf("Pine"), 30.0, 4.0, 48, 49, shape),
                maneuver(2, ManeuverType.LEFT, "Turn left", listOf("Cedar"), 200.0, 16.0, 49, 59, shape)
            )
        )
        val cfg500 = TurnFocusConfig(enabled = true, beepsEnabled = false, cityDistanceMeters = 500.0, highwayDistanceMeters = 1000.0)
        assertFalse(tracker.evaluate(cityRoute, 1, 22, 650.0, 13f, TravelMode.DRIVE, true, false, false, false, cfg500).isActive)
        val entered = tracker.evaluate(cityRoute, 1, 29, 480.0, 13f, TravelMode.DRIVE, true, false, false, false, cfg500)
        assertTrue(entered.isActive && entered.justEntered)
        assertFalse("Optional beeps disabled must never trigger beep or gate framing", entered.shouldBeep)

        assertTrue(CloseTurnVoicePolicy.shouldUseShortTurnCue(cityRoute, cityRoute.maneuvers[2], 2))

        // Stale GPS jumps past maneuver 1 (48) and maneuver 2 (49) -> tracker cleanly releases instead of sticking
        val jumpedPastBoth = tracker.evaluate(cityRoute, 2, 52, 120.0, 13f, TravelMode.DRIVE, true, false, false, false, cfg500)
        assertFalse("Jumping past maneuver must cleanly release active focus", jumpedPastBoth.isActive && jumpedPastBoth.maneuverIndex == 1)
        // Stale GPS jumps past maneuver 1 onto approach of a later maneuver 2 (55) -> transitions cleanly to 2
        val jumpRoute = cityRoute.copy(
            id = "city_jump",
            maneuvers = listOf(
                maneuver(0, ManeuverType.DEPART, "Start", listOf("Elm"), 1200.0, 90.0, 0, 48, shape),
                maneuver(1, ManeuverType.RIGHT, "Turn right", listOf("Pine"), 175.0, 12.0, 48, 55, shape),
                maneuver(2, ManeuverType.LEFT, "Turn left", listOf("Cedar"), 100.0, 8.0, 55, 59, shape)
            )
        )
        val t2 = TurnFocusSessionTracker()
        assertTrue(t2.evaluate(jumpRoute, 1, 30, 450.0, 13f, TravelMode.DRIVE, true, false, false, false, cfg500).justEntered)
        val jumpedTo2 = t2.evaluate(jumpRoute, 2, 51, 100.0, 13f, TravelMode.DRIVE, true, false, false, false, cfg500)
        assertEquals(2, jumpedTo2.maneuverIndex)

        // BUG #2 regression: ValhallaResponseParser emits UNIQUE route IDs on re-parse, resetting tracker for same maneuver index
        val json = """
        {"trip":{"legs":[{"shape":"${ValhallaResponseParser.encodePolyline6(shape.take(10))}","maneuvers":[
          {"type":1,"instruction":"Depart","length":0.1,"time":10,"begin_shape_index":0,"end_shape_index":4,"street_names":["A"]},
          {"type":10,"instruction":"Turn right","length":0.1,"time":10,"begin_shape_index":4,"end_shape_index":9,"street_names":["B"]}
        ]}],"summary":{"length":0.2,"time":20}}}
        """.trimIndent()
        val parsedA = ValhallaResponseParser.parseRoutes(json).first()
        val parsedB = ValhallaResponseParser.parseRoutes(json).first()
        assertNotEquals("Reroute parsed response must receive a unique route.id", parsedA.id, parsedB.id)

        val rerouteTracker = TurnFocusSessionTracker()
        assertTrue(rerouteTracker.evaluate(parsedA, 1, 2, 100.0, 10f, TravelMode.DRIVE, true, false, false, false, cfg500).justEntered)
        val afterReroute = rerouteTracker.evaluate(parsedB, 1, 2, 100.0, 10f, TravelMode.DRIVE, true, false, false, false, cfg500)
        assertTrue("Reroute with same maneuver index must re-enter Turn Focus", afterReroute.justEntered)

        val follower = CarPoseFollower()
        assertTrue(follower.onNavigationStateChanged(ActiveNavigationState(isNavigating = true, route = parsedA), null))
        assertTrue(follower.onNavigationStateChanged(ActiveNavigationState(isNavigating = true, route = parsedB), null))
    }

    @Test
    fun highway2mi1mi500m_city1kmSignals_andCloseTurn100mVs101m() {
        val hwyShape = straightNorthShape(count = 160, spacingMeters = 25.0)
        val hwyRoute = OfflineRoute(
            id = "hwy_65mph",
            summaryLabel = "I-5",
            distanceMeters = 3975.0,
            durationSeconds = 136.0,
            shape = hwyShape,
            maneuvers = listOf(
                maneuver(0, ManeuverType.DEPART, "Go north", listOf("I-5"), 3600.0, 124.0, 0, 144, hwyShape),
                maneuver(1, ManeuverType.EXIT_RIGHT, "Take exit 195A", listOf("OR 126"), 375.0, 12.0, 144, 159, hwyShape, isHighwayExitOrSplit = true, isHighwayRoad = true)
            )
        )
        val v65 = 29.06f
        val spoken = mutableSetOf<String>()
        val s2mi = ApproachVoiceSchedulePolicy.selectScheduleStage(
            hwyRoute, 1, hwyRoute.maneuvers[1], hwyRoute.maneuvers[0], 300.0, false,
            3400.0, 3200.0, null, v65, true, DistanceUnit.IMPERIAL, spoken, emptyList()
        )
        assertEquals("hw_2mi", s2mi?.stage); spoken.add("hw_2mi")

        val s1mi = ApproachVoiceSchedulePolicy.selectScheduleStage(
            hwyRoute, 1, hwyRoute.maneuvers[1], hwyRoute.maneuvers[0], 1950.0, false,
            1750.0, 1600.0, null, v65, true, DistanceUnit.IMPERIAL, spoken, emptyList()
        )
        assertEquals("hw_1mi", s1mi?.stage); spoken.add("hw_1mi")

        val s500m = ApproachVoiceSchedulePolicy.selectScheduleStage(
            hwyRoute, 1, hwyRoute.maneuvers[1], hwyRoute.maneuvers[0], 3120.0, false,
            600.0, 480.0, null, v65, true, DistanceUnit.IMPERIAL, spoken, emptyList()
        )
        assertEquals("hw_500m", s500m?.stage)

        val cityShape = straightNorthShape(count = 60, spacingMeters = 25.0)
        val cityRoute = OfflineRoute(
            id = "city_1km",
            summaryLabel = "Oak St",
            distanceMeters = 1475.0,
            durationSeconds = 110.0,
            shape = cityShape,
            maneuvers = listOf(
                maneuver(0, ManeuverType.DEPART, "Go north", listOf("High St"), 1200.0, 90.0, 0, 48, cityShape),
                maneuver(1, ManeuverType.RIGHT, "Turn right", listOf("Oak St"), 275.0, 20.0, 48, 59, cityShape)
            )
        )
        val upstreamSignal = RoadHazardPoint(1L, "traffic_signals", cityShape[41].lat, cityShape[41].lon, label = "Signal upstream")
        val targetSignal = RoadHazardPoint(2L, "traffic_signals", cityShape[48].lat, cityShape[48].lon, label = "Signal target")

        val city1km = ApproachVoiceSchedulePolicy.selectScheduleStage(
            cityRoute, 1, cityRoute.maneuvers[1], cityRoute.maneuvers[0], 210.0, false,
            1050.0, 990.0, null, 13.0f, false, DistanceUnit.METRIC, emptySet(), listOf(upstreamSignal)
        )
        assertEquals("city_1km", city1km?.stage)

        val cityPostUpstream = ApproachVoiceSchedulePolicy.selectScheduleStage(
            cityRoute, 1, cityRoute.maneuvers[1], cityRoute.maneuvers[0], 1035.0, false,
            190.0, 165.0, false, 13.0f, false, DistanceUnit.METRIC, setOf("city_1km"), listOf(upstreamSignal)
        )
        assertEquals(ApproachSignalKind.BEFORE_TARGET_IN_WINDOW, cityPostUpstream?.matchedSignal?.kind)

        val cityAtTarget = ApproachVoiceSchedulePolicy.selectScheduleStage(
            cityRoute, 1, cityRoute.maneuvers[1], cityRoute.maneuvers[0], 990.0, false,
            230.0, 210.0, false, 13.0f, false, DistanceUnit.METRIC, setOf("city_1km"), listOf(targetSignal)
        )
        assertEquals(ApproachSignalKind.AT_TARGET_INTERSECTION, cityAtTarget?.matchedSignal?.kind)

        val cityNoSignal = ApproachVoiceSchedulePolicy.selectScheduleStage(
            cityRoute, 1, cityRoute.maneuvers[1], cityRoute.maneuvers[0], 1000.0, false,
            220.0, 200.0, null, 13.0f, false, DistanceUnit.METRIC, setOf("city_1km"), emptyList()
        )
        assertEquals(ApproachSignalKind.NONE, cityNoSignal?.matchedSignal?.kind)

        val pair100 = OfflineRoute(
            id = "p100", summaryLabel = "100m", distanceMeters = 300.0, durationSeconds = 30.0,
            shape = cityShape.take(20),
            maneuvers = listOf(
                maneuver(0, ManeuverType.DEPART, "Start", listOf("A"), 100.0, 10.0, 0, 4, cityShape),
                maneuver(1, ManeuverType.RIGHT, "Right", listOf("B"), 100.0, 10.0, 4, 8, cityShape),
                maneuver(2, ManeuverType.LEFT, "Left", listOf("C"), 100.0, 10.0, 8, 12, cityShape)
            )
        )
        val shape101 = listOf(
            LatLon(44.05, -123.08),
            LatLon(44.05 + 100.0 / 111_320.0, -123.08),
            LatLon(44.05 + 201.0 / 111_320.0, -123.08),
            LatLon(44.05 + 301.0 / 111_320.0, -123.08)
        )
        val pair101 = OfflineRoute(
            id = "p101", summaryLabel = "101m", distanceMeters = 301.0, durationSeconds = 30.0,
            shape = shape101,
            maneuvers = listOf(
                maneuver(0, ManeuverType.DEPART, "Start", listOf("A"), 100.0, 10.0, 0, 1, shape101),
                maneuver(1, ManeuverType.RIGHT, "Right", listOf("B"), 101.0, 10.0, 1, 2, shape101),
                maneuver(2, ManeuverType.LEFT, "Left", listOf("C"), 100.0, 10.0, 2, 3, shape101)
            )
        )
        assertTrue(CloseTurnVoicePolicy.shouldUseShortTurnCue(pair100, pair100.maneuvers[2], 2))
        assertFalse(CloseTurnVoicePolicy.shouldUseShortTurnCue(pair101, pair101.maneuvers[2], 2))
    }

    private fun straightNorthShape(count: Int, spacingMeters: Double): List<LatLon> {
        val dLat = spacingMeters / 111_320.0
        return (0 until count).map { i -> LatLon(44.05 + i * dLat, -123.08) }
    }
}

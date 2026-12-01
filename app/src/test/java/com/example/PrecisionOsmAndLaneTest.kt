package com.example

import androidx.sqlite.driver.AndroidSQLiteDriver
import com.example.data.packs.ExtrasDbReader
import com.example.data.packs.OsmLaneRepository
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PrecisionOsmAndLaneTest {

    private fun createV3ExtrasDb(): File {
        val dir = Files.createTempDirectory("rahyab_osm_v3_").toFile()
        val dbFile = File(dir, "or_extras.db")
        val driver = AndroidSQLiteDriver()
        val conn = driver.open(dbFile.absolutePath)
        try {
            listOf(
                "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
                "INSERT INTO meta (key, value) VALUES ('schema_version', '3')",
                """
                CREATE TABLE osm_lane_ways (
                    way_id INTEGER PRIMARY KEY, highway TEXT, ref TEXT, name TEXT, oneway TEXT,
                    lanes INTEGER, lanes_fwd INTEGER, lanes_bwd INTEGER,
                    turn_lanes TEXT, turn_lanes_fwd TEXT, turn_lanes_bwd TEXT,
                    destination_lanes TEXT, restricted_lanes TEXT, change_lanes TEXT,
                    first_lat REAL, first_lon REAL, last_lat REAL, last_lon REAL
                )
                """.trimIndent(),
                """
                INSERT INTO osm_lane_ways VALUES (
                    1001, 'motorway', 'I 5', 'Pacific Hwy', 'yes',
                    4, NULL, NULL,
                    'through|through|through|slight_right', NULL, NULL,
                    '|||Eugene', '{"hov:lanes":"designated|||"}', NULL,
                    44.0400, -123.0200, 44.0500, -123.0200
                )
                """.trimIndent(),
                """
                CREATE TABLE osm_exit_nodes (
                    node_id INTEGER PRIMARY KEY, lat REAL NOT NULL, lon REAL NOT NULL,
                    ref TEXT, name TEXT, exit_to TEXT, destination TEXT, destination_ref TEXT
                )
                """.trimIndent(),
                "CREATE INDEX idx_osm_exit_nodes_lat_lon ON osm_exit_nodes(lat, lon)",
                """
                INSERT INTO osm_exit_nodes VALUES (
                    9001, 44.0502, -123.0200, '194B', 'Beltline West', 'Eugene Airport', 'Eugene;Junction City', 'OR 569'
                )
                """.trimIndent(),
                """
                INSERT INTO osm_exit_nodes VALUES (
                    9002, 44.0600, -123.0200, '195', 'Far Away', NULL, 'Coburg', NULL
                )
                """.trimIndent()
            ).forEach { sql ->
                val stmt = conn.prepare(sql)
                try {
                    stmt.step()
                } finally {
                    stmt.close()
                }
            }
        } finally {
            conn.close()
        }
        return dbFile
    }

    private fun createLegacyV2ExtrasDb(): File {
        val dir = Files.createTempDirectory("rahyab_osm_v2_").toFile()
        val dbFile = File(dir, "or_v2_extras.db")
        val driver = AndroidSQLiteDriver()
        val conn = driver.open(dbFile.absolutePath)
        try {
            listOf(
                "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
                "INSERT INTO meta (key, value) VALUES ('schema_version', '2')"
            ).forEach { sql ->
                val stmt = conn.prepare(sql)
                try {
                    stmt.step()
                } finally {
                    stmt.close()
                }
            }
        } finally {
            conn.close()
        }
        return dbFile
    }

    @Test
    fun a1_osmLaneRepositoryLoadsWaysExitNodesAndCachesPerRoute() {
        val db = createV3ExtrasDb()
        val reader = ExtrasDbReader(sqliteDriver = AndroidSQLiteDriver())
        assertTrue(reader.isSchemaSupported(db))

        val repo = OsmLaneRepository(sqliteDriver = AndroidSQLiteDriver())
        val route = OfflineRoute(
            id = "route_i5_194b",
            summaryLabel = "I-5",
            distanceMeters = 1500.0,
            durationSeconds = 60.0,
            shape = listOf(LatLon(44.0400, -123.0200), LatLon(44.0500, -123.0200)),
            maneuvers = listOf(
                RouteManeuver(
                    index = 0, type = ManeuverType.DEPART, instructionEn = "Drive north on I-5",
                    streetNames = listOf("I 5"), lengthMeters = 1100.0, timeSeconds = 40.0,
                    beginShapeIndex = 0, endShapeIndex = 1, lat = 44.0400, lon = -123.0200
                ),
                RouteManeuver(
                    index = 1, type = ManeuverType.EXIT_RIGHT, instructionEn = "Take exit right",
                    streetNames = listOf("Beltline Rd"), lengthMeters = 400.0, timeSeconds = 20.0,
                    beginShapeIndex = 1, endShapeIndex = 1, lat = 44.0500, lon = -123.0200,
                    isHighwayExitOrSplit = true
                )
            ),
            edgeWayIdsByShapeIndex = mapOf(0 to 1001L, 1 to 1001L)
        )

        val files = listOf("or" to db)
        val loaded = repo.loadForRoute(route, files)
        assertEquals("3", loaded.extrasSchemaVersion)
        val way = loaded.waysById[1001L]
        assertNotNull(way)
        assertEquals(4, way!!.lanes)
        assertEquals("through|through|through|slight_right", way.turnLanes)
        assertEquals("""{"hov:lanes":"designated|||"}""", way.restrictedLanes)

        val exit = loaded.exitNodesByManeuverIndex[1]
        assertNotNull(exit)
        assertEquals(9001L, exit!!.nodeId)
        assertEquals("194B", exit.ref)
        assertEquals("OR 569", exit.destinationRef)
        assertNull(loaded.exitNodesByManeuverIndex[0])

        // Cached instance returned even if file list is empty on second call
        val cached = repo.loadForRoute(route, emptyList())
        assertEquals(loaded, cached)
    }

    @Test
    fun a1_osmLaneRepositoryToleratesOldV2ExtrasDbWithoutNewTables() {
        val db = createLegacyV2ExtrasDb()
        val reader = ExtrasDbReader(sqliteDriver = AndroidSQLiteDriver())
        assertTrue(reader.isSchemaSupported(db))

        val repo = OsmLaneRepository(sqliteDriver = AndroidSQLiteDriver())
        val files = listOf("or" to db)
        assertTrue(repo.queryWaysByIds(listOf(1001L, 1002L), files).isEmpty())
        assertNull(repo.findNearestExitNode(44.0500, -123.0200, 150.0, files))
        assertEquals("2", repo.readExtrasSchemaVersion(files))
    }

    @Test
    fun a2_restrictedHovAndBusLanesRemovedByBearingAndValidator() {
        val northWay = com.example.data.packs.OsmLaneWayRecord(
            wayId = 2001L, highway = "primary", oneway = "no", lanesFwd = 3, lanesBwd = 2,
            restrictedLanes = """{"bus:lanes:forward":"||designated","hov:lanes:backward":"designated|"}""",
            firstLat = 44.0400, firstLon = -123.0200, lastLat = 44.0500, lastLon = -123.0200
        )

        // Driving north (0 deg) matches way forward direction -> right lane (index 2) is bus lane
        val fwdLanes = listOf(
            com.example.navigation.LaneInfo(listOf(com.example.navigation.LaneDirection.THROUGH), emptyList(), false),
            com.example.navigation.LaneInfo(listOf(com.example.navigation.LaneDirection.THROUGH, com.example.navigation.LaneDirection.RIGHT), listOf(com.example.navigation.LaneDirection.RIGHT), true),
            com.example.navigation.LaneInfo(listOf(com.example.navigation.LaneDirection.RIGHT), listOf(com.example.navigation.LaneDirection.RIGHT), true)
        )
        val filteredFwd = com.example.navigation.OsmLaneTagParser.applyOsmRestrictions(fwdLanes, northWay, 5.0)
        assertTrue(filteredFwd[2].isRestrictedForCars)
        assertEquals(com.example.navigation.LaneHighlightTier.INACTIVE, filteredFwd[2].highlightTier)
        assertEquals(false, filteredFwd[2].isActive)
        assertEquals(false, filteredFwd[1].isRestrictedForCars)

        val validation = com.example.navigation.LaneGuidanceValidator.validate(
            maneuverType = ManeuverType.RIGHT, lanes = filteredFwd, laneSource = com.example.navigation.LaneSource.DIRECT
        )
        assertEquals(listOf(1), validation.targetIndices)
        assertEquals(com.example.navigation.LaneConfidence.HIGH, validation.confidence)
        assertTrue("restricted_lane_removed" in validation.reasons)

        // Driving south (180 deg) matches way backward direction -> left lane (index 0) is HOV lane
        val bwdLanes = listOf(
            com.example.navigation.LaneInfo(listOf(com.example.navigation.LaneDirection.LEFT), listOf(com.example.navigation.LaneDirection.LEFT), true),
            com.example.navigation.LaneInfo(listOf(com.example.navigation.LaneDirection.LEFT), listOf(com.example.navigation.LaneDirection.LEFT), true)
        )
        val filteredBwd = com.example.navigation.OsmLaneTagParser.applyOsmRestrictions(bwdLanes, northWay, 178.0)
        assertTrue(filteredBwd[0].isRestrictedForCars)
        assertEquals(false, filteredBwd[1].isRestrictedForCars)
        val bwdValidation = com.example.navigation.LaneGuidanceValidator.validate(
            maneuverType = ManeuverType.LEFT, lanes = filteredBwd, laneSource = com.example.navigation.LaneSource.DIRECT
        )
        assertEquals(listOf(1), bwdValidation.targetIndices)
        assertTrue("restricted_lane_removed" in bwdValidation.reasons)
    }

    @Test
    fun a3_addedExitLaneUnmarkedOuterAndOsmCrossChecks() {
        // 1. Added exit-only lane within 700 m gives HIGH confidence without exit_target_is_through
        val shape = (0..10).map { i -> LatLon(44.0400 + i * 0.0008, -123.0200) } // ~89m per step
        val edgeCounts = (0..6).associateWith { 3 } + (7..9).associateWith { 4 }
        val exitManeuver = RouteManeuver(
            index = 1, type = ManeuverType.EXIT_RIGHT, instructionEn = "Exit right",
            streetNames = listOf("Beltline Rd"), lengthMeters = 300.0, timeSeconds = 15.0,
            beginShapeIndex = 10, endShapeIndex = 10, lat = shape.last().lat, lon = shape.last().lon,
            isHighwayExitOrSplit = true,
            lanes = listOf(
                com.example.navigation.LaneInfo(listOf(com.example.navigation.LaneDirection.THROUGH), emptyList(), false),
                com.example.navigation.LaneInfo(listOf(com.example.navigation.LaneDirection.THROUGH), emptyList(), false),
                com.example.navigation.LaneInfo(listOf(com.example.navigation.LaneDirection.THROUGH), emptyList(), false),
                com.example.navigation.LaneInfo(listOf(com.example.navigation.LaneDirection.THROUGH), listOf(com.example.navigation.LaneDirection.THROUGH), true)
            )
        )
        val route = OfflineRoute(
            id = "route_exit_only",
            summaryLabel = "I-5",
            distanceMeters = 900.0,
            durationSeconds = 40.0,
            shape = shape,
            maneuvers = listOf(exitManeuver),
            edgeLaneCountsByShapeIndex = edgeCounts
        )
        assertTrue(com.example.navigation.LaneGuidancePrecisionHelper.detectAddedExitLaneWithin700m(route, exitManeuver))
        val addedRes = com.example.navigation.LaneGuidanceValidator.validate(
            maneuverType = ManeuverType.EXIT_RIGHT,
            lanes = exitManeuver.lanes,
            laneSource = com.example.navigation.LaneSource.DIRECT,
            hasAddedExitLaneWithin700m = true
        )
        assertEquals(com.example.navigation.LaneConfidence.HIGH, addedRes.confidence)
        assertTrue("exit_target_is_through" !in addedRes.reasons)

        // Without added exit lane, through-only exit target downgrades with exit_target_is_through
        val throughOnlyRes = com.example.navigation.LaneGuidanceValidator.validate(
            maneuverType = ManeuverType.EXIT_RIGHT,
            lanes = exitManeuver.lanes,
            laneSource = com.example.navigation.LaneSource.DIRECT,
            hasAddedExitLaneWithin700m = false
        )
        assertEquals(com.example.navigation.LaneConfidence.MEDIUM, throughOnlyRes.confidence)
        assertTrue("exit_target_is_through" in throughOnlyRes.reasons)

        // 2. Unmarked outer right lane fallback -> VALID, MEDIUM, unmarked_outer_lane
        val unmarkedRightLanes = listOf(
            com.example.navigation.LaneInfo(listOf(com.example.navigation.LaneDirection.THROUGH), emptyList(), false),
            com.example.navigation.LaneInfo(emptyList(), emptyList(), false, isUnmarkedSlot = true)
        )
        val unmarkedRes = com.example.navigation.LaneGuidanceValidator.validate(
            maneuverType = ManeuverType.RIGHT,
            lanes = unmarkedRightLanes,
            laneSource = com.example.navigation.LaneSource.DIRECT
        )
        assertEquals(listOf(1), unmarkedRes.targetIndices)
        assertEquals(com.example.navigation.LaneConfidence.MEDIUM, unmarkedRes.confidence)
        assertTrue("unmarked_outer_lane" in unmarkedRes.reasons)

        // 3. OSM lane count & turn:lanes mismatch lower confidence
        val osmMismatchWay = com.example.data.packs.OsmLaneWayRecord(
            wayId = 3001L,
            highway = "primary",
            oneway = "yes",
            lanes = 4, // differs from 3 Valhalla lanes
            turnLanes = null
        )
        val mismatchLanes = listOf(
            com.example.navigation.LaneInfo(listOf(com.example.navigation.LaneDirection.LEFT), emptyList(), false),
            com.example.navigation.LaneInfo(listOf(com.example.navigation.LaneDirection.THROUGH), emptyList(), false),
            com.example.navigation.LaneInfo(listOf(com.example.navigation.LaneDirection.RIGHT), listOf(com.example.navigation.LaneDirection.RIGHT), true)
        )
        val osmCountRes = com.example.navigation.LaneGuidanceValidator.validate(
            maneuverType = ManeuverType.RIGHT,
            lanes = mismatchLanes,
            laneSource = com.example.navigation.LaneSource.DIRECT,
            osmApproachWay = osmMismatchWay
        )
        assertEquals(com.example.navigation.LaneConfidence.MEDIUM, osmCountRes.confidence)
        assertTrue("osm_lane_count_mismatch" in osmCountRes.reasons)

        val osmTurnMismatchWay = osmMismatchWay.copy(lanes = 3, turnLanes = "left|through|through")
        val osmTurnRes = com.example.navigation.LaneGuidanceValidator.validate(
            maneuverType = ManeuverType.RIGHT,
            lanes = mismatchLanes,
            laneSource = com.example.navigation.LaneSource.DIRECT,
            osmApproachWay = osmTurnMismatchWay
        )
        assertEquals(com.example.navigation.LaneConfidence.MEDIUM, osmTurnRes.confidence)
        assertTrue("osm_turn_lanes_mismatch" in osmTurnRes.reasons)
    }

    private fun simpleLanes(count: Int, targetIndex: Int = count - 1): List<com.example.navigation.LaneInfo> =
        (0 until count).map { i ->
            val isTarget = i == targetIndex
            val dir = if (isTarget) com.example.navigation.LaneDirection.RIGHT else com.example.navigation.LaneDirection.THROUGH
            com.example.navigation.LaneInfo(listOf(dir), if (isTarget) listOf(dir) else emptyList(), isTarget)
        }

    private fun wayWithRestrictions(
        json: String,
        highway: String = "primary",
        oneway: String = "yes"
    ) = com.example.data.packs.OsmLaneWayRecord(
        wayId = 4001L, highway = highway, oneway = oneway, restrictedLanes = json,
        firstLat = 44.0400, firstLon = -123.0200, lastLat = 44.0500, lastLon = -123.0200
    )

    @Test
    fun f1_restrictedLaneTokenRulesHgvIgnoredEmptySlotsAndSemicolonTokens() {
        val parser = com.example.navigation.OsmLaneTagParser
        // bus:lanes=yes|yes|designated -> only lane 3 (index 2) restricted
        assertEquals(listOf(false, false, true), parser.applyOsmRestrictions(simpleLanes(3), wayWithRestrictions("""{"bus:lanes":"yes|yes|designated"}"""), 0.0).map { it.isRestrictedForCars })
        // bus:lanes=yes|yes|yes -> none restricted
        assertEquals(listOf(false, false, false), parser.applyOsmRestrictions(simpleLanes(3), wayWithRestrictions("""{"bus:lanes":"yes|yes|yes"}"""), 0.0).map { it.isRestrictedForCars })
        // hgv:lanes=yes|yes|no -> none restricted; access:lanes=hgv|yes|yes -> none restricted
        assertEquals(listOf(false, false, false), parser.applyOsmRestrictions(simpleLanes(3), wayWithRestrictions("""{"hgv:lanes":"yes|yes|no"}"""), 0.0).map { it.isRestrictedForCars })
        assertEquals(listOf(false, false, false), parser.applyOsmRestrictions(simpleLanes(3), wayWithRestrictions("""{"access:lanes":"hgv|yes|yes"}"""), 0.0).map { it.isRestrictedForCars })
        // hov:lanes=|designated -> only lane 2 restricted; 3-lane ||designated -> only lane 3 restricted
        assertEquals(listOf(false, true), parser.applyOsmRestrictions(simpleLanes(2), wayWithRestrictions("""{"hov:lanes":"|designated"}"""), 0.0).map { it.isRestrictedForCars })
        assertEquals(listOf(false, false, true), parser.applyOsmRestrictions(simpleLanes(3), wayWithRestrictions("""{"hov:lanes":"||designated"}"""), 0.0).map { it.isRestrictedForCars })
        // access:lanes=yes|yes|no -> only lane 3 restricted
        assertEquals(listOf(false, false, true), parser.applyOsmRestrictions(simpleLanes(3), wayWithRestrictions("""{"access:lanes":"yes|yes|no"}"""), 0.0).map { it.isRestrictedForCars })
        // taxi:lanes=designated|| -> only lane 1 restricted
        assertEquals(listOf(true, false, false), parser.applyOsmRestrictions(simpleLanes(3), wayWithRestrictions("""{"taxi:lanes":"designated||"}"""), 0.0).map { it.isRestrictedForCars })
        // Multi-token ";" restricted ONLY if EVERY token is restricted
        assertEquals(listOf(false, false, false), parser.applyOsmRestrictions(simpleLanes(3), wayWithRestrictions("""{"bus:lanes":"yes;designated||"}"""), 0.0).map { it.isRestrictedForCars })
        assertEquals(listOf(true, false, false), parser.applyOsmRestrictions(simpleLanes(3), wayWithRestrictions("""{"access:lanes":"no;private|yes;no|yes"}"""), 0.0).map { it.isRestrictedForCars })
    }

    @Test
    fun f2_allSlotsRestrictedIgnoredWithImplausibleReasonAndSoleTargetStillRemoved() {
        val parser = com.example.navigation.OsmLaneTagParser
        val original = simpleLanes(3, targetIndex = 2)
        val allBadWay = wayWithRestrictions("""{"bus:lanes":"designated|designated|designated"}""")

        // All slots restricted -> lanes completely unchanged + restriction_data_implausible reason
        val result = parser.applyOsmRestrictionsWithStatus(original, allBadWay, 0.0)
        assertTrue(result.isImplausible)
        assertEquals(original, result.lanes)
        assertTrue(result.lanes.none { it.isRestrictedForCars })
        val validation = com.example.navigation.LaneGuidanceValidator.validate(
            maneuverType = ManeuverType.RIGHT, lanes = result.lanes,
            laneSource = com.example.navigation.LaneSource.DIRECT,
            osmApproachWay = allBadWay, approachBearingDeg = 0.0
        )
        assertTrue("restriction_data_implausible" in validation.reasons)
        assertEquals(listOf(2), validation.targetIndices)

        // Sole target lane restricted (not all lanes) -> still removed (existing behavior)
        val soleTargetRestricted = parser.applyOsmRestrictions(original, wayWithRestrictions("""{"bus:lanes":"yes|yes|designated"}"""), 0.0)
        assertTrue(soleTargetRestricted[2].isRestrictedForCars)
        assertEquals(false, soleTargetRestricted[2].isActive)
        val soleVal = com.example.navigation.LaneGuidanceValidator.validate(
            maneuverType = ManeuverType.RIGHT, lanes = soleTargetRestricted,
            laneSource = com.example.navigation.LaneSource.DIRECT
        )
        assertTrue("restricted_lane_removed" in soleVal.reasons)
        assertTrue("no_target_lanes" in soleVal.reasons)
        assertEquals(com.example.navigation.LaneConfidence.LOW, soleVal.confidence)
    }

    @Test
    fun f3_motorwayOnewayDirectionalHovLanesPicksByRouteBearing() {
        val parser = com.example.navigation.OsmLaneTagParser
        val motorway = wayWithRestrictions(
            json = """{"hov:lanes:forward":"designated||","hov:lanes:backward":"||designated"}""",
            highway = "motorway", oneway = "yes"
        )
        val northFlags = parser.applyOsmRestrictions(simpleLanes(3), motorway, routeBearingDeg = 0.0).map { it.isRestrictedForCars }
        val southFlags = parser.applyOsmRestrictions(simpleLanes(3), motorway, routeBearingDeg = 180.0).map { it.isRestrictedForCars }
        assertEquals(listOf(true, false, false), northFlags)
        assertEquals(listOf(false, false, true), southFlags)
    }
}

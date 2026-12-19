package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.RahYabDatabase
import com.example.data.local.WrongExitReportEntity
import com.example.navigation.ManeuverType
import com.example.navigation.WrongExitSuppressionHelper
import com.example.navigation.WrongExitSuppressionRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PrecisionWrongExitMigrationTest {

    @Test
    fun a8_migration6To7PreservesExistingTablesAndSupportsWrongExitReports() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "test_migration_6_7_${System.nanoTime()}.db"
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        // Build a real version-6 SQLite database matching RahYabDatabase v6 schema
        val raw = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            raw.execSQL(
                """
                CREATE TABLE saved_places (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    type TEXT NOT NULL,
                    name TEXT NOT NULL,
                    address TEXT NOT NULL,
                    category TEXT NOT NULL,
                    lat REAL NOT NULL,
                    lon REAL NOT NULL,
                    stateCode TEXT NOT NULL,
                    updatedAt INTEGER NOT NULL
                )
                """.trimIndent()
            )
            raw.execSQL(
                """
                CREATE TABLE user_reports (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    uuid TEXT NOT NULL,
                    type TEXT NOT NULL,
                    lat REAL NOT NULL,
                    lon REAL NOT NULL,
                    bearing REAL NOT NULL,
                    roadName TEXT NOT NULL,
                    note TEXT NOT NULL,
                    createdAt INTEGER NOT NULL,
                    expiresAt INTEGER NOT NULL,
                    confirmations INTEGER NOT NULL,
                    syncStatus TEXT NOT NULL,
                    remoteUpdatedAt INTEGER NOT NULL
                )
                """.trimIndent()
            )
            raw.execSQL(
                """
                CREATE TABLE installed_packs (
                    stateCode TEXT NOT NULL PRIMARY KEY,
                    status TEXT NOT NULL,
                    installedVersion TEXT NOT NULL,
                    buildVersion TEXT NOT NULL,
                    availableVersion TEXT NOT NULL,
                    parentStateCode TEXT,
                    totalBytes INTEGER NOT NULL,
                    downloadedBytes INTEGER NOT NULL,
                    hasPmtiles INTEGER NOT NULL,
                    hasValhalla INTEGER NOT NULL,
                    hasPlacesDb INTEGER NOT NULL,
                    placesSource TEXT NOT NULL,
                    pmtilesSha256 TEXT NOT NULL,
                    valhallaSha256 TEXT NOT NULL,
                    placesSha256 TEXT NOT NULL,
                    errorMessage TEXT,
                    updatedAt INTEGER NOT NULL
                )
                """.trimIndent()
            )
            raw.execSQL(
                """
                CREATE TABLE parked_car (
                    id INTEGER NOT NULL PRIMARY KEY,
                    lat REAL NOT NULL,
                    lon REAL NOT NULL,
                    accuracyMeters REAL NOT NULL,
                    parkedAtEpochMs INTEGER NOT NULL,
                    note TEXT NOT NULL,
                    source TEXT NOT NULL
                )
                """.trimIndent()
            )
            raw.execSQL(
                """
                CREATE TABLE wrong_lane_reports (
                    id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    timestampMs INTEGER NOT NULL,
                    lat REAL NOT NULL,
                    lon REAL NOT NULL,
                    bearingDegrees REAL NOT NULL,
                    mapVersion TEXT NOT NULL,
                    maneuverType TEXT NOT NULL,
                    instructionText TEXT NOT NULL,
                    roadNames TEXT NOT NULL,
                    laneSource TEXT NOT NULL,
                    confidence TEXT NOT NULL,
                    confidenceReasons TEXT NOT NULL,
                    rawLaneJson TEXT NOT NULL,
                    computedTargets TEXT NOT NULL,
                    edgeLaneCount INTEGER NOT NULL,
                    approachWayId INTEGER NOT NULL
                )
                """.trimIndent()
            )
            raw.execSQL(
                """
                INSERT INTO wrong_lane_reports (
                    timestampMs, lat, lon, bearingDegrees, mapVersion, maneuverType,
                    instructionText, roadNames, laneSource, confidence, confidenceReasons,
                    rawLaneJson, computedTargets, edgeLaneCount, approachWayId
                ) VALUES (
                    1700000000000, 44.0521, -123.0868, 90.0, '2026-04-01', 'RIGHT',
                    'Turn right', 'Franklin Blvd', 'DIRECT', 'HIGH', '', '[]', '1', 2, 12345
                )
                """.trimIndent()
            )
            raw.version = 6
        } finally {
            raw.close()
        }

        // Open with Room at version 7 using MIGRATION_6_7 (no destructive fallback!)
        val roomDb = Room.databaseBuilder(context, RahYabDatabase::class.java, dbName)
            .addMigrations(
                RahYabDatabase.MIGRATION_2_3,
                RahYabDatabase.MIGRATION_3_4,
                RahYabDatabase.MIGRATION_4_5,
                RahYabDatabase.MIGRATION_5_6,
                RahYabDatabase.MIGRATION_6_7
            )
            .allowMainThreadQueries()
            .build()

        try {
            // Existing v6 row survived intact
            val preservedLaneReports = roomDb.wrongLaneReportDao().getAllOnce()
            assertEquals(1, preservedLaneReports.size)
            assertEquals("Franklin Blvd", preservedLaneReports[0].roadNames)

            // New v7 table supports insert, read, and clear
            val insertedId = roomDb.wrongExitReportDao().insert(
                WrongExitReportEntity(
                    timestampMs = 1700000005000L,
                    lat = 44.0912,
                    lon = -123.0255,
                    bearingDegrees = 5f,
                    mapVersion = "2026-04-01",
                    maneuverType = "EXIT_RIGHT",
                    street = "Beltline Rd",
                    exitInfo = "Exit 194B • Beltline West",
                    exitInfoSource = "BOTH",
                    osmJunctionNodeId = 987654321L,
                    signpostText = "num=194B; tw=Eugene"
                )
            )
            assertTrue(insertedId > 0L)

            val savedExits = roomDb.wrongExitReportDao().getAllOnce()
            assertEquals(1, savedExits.size)
            assertEquals("Beltline Rd", savedExits[0].street)
            assertEquals("BOTH", savedExits[0].exitInfoSource)
            assertEquals(987654321L, savedExits[0].osmJunctionNodeId)

            roomDb.wrongExitReportDao().clearAll()
            assertTrue(roomDb.wrongExitReportDao().getAllOnce().isEmpty())
        } finally {
            roomDb.close()
            dbFile.delete()
        }
    }

    @Test
    fun a8_suppressionMatchesWithin40mAnd30DegUntilMapVersionChanges() {
        val reports = listOf(
            WrongExitSuppressionRecord(
                lat = 44.09120,
                lon = -123.02550,
                bearingDegrees = 10f,
                mapVersion = "2026-04-01"
            )
        )
        // Within ~20 m and 20° bearing, same map version -> suppressed
        assertTrue(
            WrongExitSuppressionHelper.matchesWrongExitSuppression(
                lat = 44.09138,
                lon = -123.02550,
                bearingDegrees = 350f, // 20° wrap-around from 10°
                currentMapVersion = "2026-04-01",
                reports = reports
            )
        )
        // Bearing diff 45° (> 30°) -> NOT suppressed
        assertFalse(
            WrongExitSuppressionHelper.matchesWrongExitSuppression(
                lat = 44.09120,
                lon = -123.02550,
                bearingDegrees = 55f,
                currentMapVersion = "2026-04-01",
                reports = reports
            )
        )
        // Distance ~70 m (> 40 m) -> NOT suppressed
        assertFalse(
            WrongExitSuppressionHelper.matchesWrongExitSuppression(
                lat = 44.09185,
                lon = -123.02550,
                bearingDegrees = 10f,
                currentMapVersion = "2026-04-01",
                reports = reports
            )
        )
        // Newer map version -> NOT suppressed
        assertFalse(
            WrongExitSuppressionHelper.matchesWrongExitSuppression(
                lat = 44.09120,
                lon = -123.02550,
                bearingDegrees = 10f,
                currentMapVersion = "2026-05-01",
                reports = reports
            )
        )
        assertTrue(WrongExitSuppressionHelper.isExitForkOrRampManeuver(ManeuverType.EXIT_RIGHT))
        assertTrue(WrongExitSuppressionHelper.isExitForkOrRampManeuver(ManeuverType.RAMP_LEFT))
        assertTrue(WrongExitSuppressionHelper.isExitForkOrRampManeuver(ManeuverType.STAY_LEFT))
        assertFalse(WrongExitSuppressionHelper.isExitForkOrRampManeuver(ManeuverType.RIGHT))
    }

    @Test
    fun a4_exitInfoCrossCheckFillsMissingWithoutOverwritingValhalla() {
        val exitOnlyFromOsm = com.example.navigation.RouteManeuver(
            index = 1, type = ManeuverType.EXIT_RIGHT, instructionEn = "Exit right",
            streetNames = listOf("Beltline Rd"), lengthMeters = 400.0, timeSeconds = 20.0,
            beginShapeIndex = 1, endShapeIndex = 1, lat = 44.0500, lon = -123.0200,
            signpost = null, isHighwayExitOrSplit = true
        )
        val exitPartialValhalla = exitOnlyFromOsm.copy(
            index = 2,
            signpost = com.example.navigation.HighwaySignpost(exitNumbers = listOf("194A"))
        )
        val exitValhallaOnly = exitOnlyFromOsm.copy(
            index = 3,
            signpost = com.example.navigation.HighwaySignpost(exitNumbers = listOf("192"))
        )
        val exitNone = exitOnlyFromOsm.copy(index = 4, signpost = null)
        val route = com.example.navigation.OfflineRoute(
            id = "route_exits", summaryLabel = "I-5", distanceMeters = 2000.0, durationSeconds = 90.0,
            shape = listOf(com.example.navigation.LatLon(44.04, -123.02), com.example.navigation.LatLon(44.05, -123.02)),
            maneuvers = listOf(exitOnlyFromOsm, exitPartialValhalla, exitValhallaOnly, exitNone)
        )
        val osmData = com.example.data.packs.RouteOsmLaneData(
            routeId = route.id,
            exitNodesByManeuverIndex = mapOf(
                1 to com.example.data.packs.OsmExitNodeRecord(
                    nodeId = 9001L, lat = 44.0501, lon = -123.0200, ref = "194B",
                    name = "Beltline West", exitTo = "Airport",
                    destination = "Eugene;Junction City", destinationRef = "OR 569"
                ),
                2 to com.example.data.packs.OsmExitNodeRecord(
                    nodeId = 9002L, lat = 44.0502, lon = -123.0200,
                    ref = "999_SHOULD_NOT_OVERWRITE", destination = "Springfield"
                )
            )
        )
        val enriched = com.example.navigation.OsmLaneTagParser.enrichRouteWithOsmExits(route, osmData)
        val m1 = enriched.maneuvers[0]
        assertEquals(com.example.navigation.ExitInfoSource.OSM, m1.exitInfoSource)
        assertEquals(9001L, m1.osmExitNodeId)
        assertEquals(com.example.navigation.ExitFieldSource.OSM_CORE_PROVISIONAL, m1.signpostProvenance.numberSource)
        assertEquals("194B", m1.signpost?.primaryExitNumber)
        assertEquals(listOf("OR 569"), m1.signpost?.exitBranches)
        assertEquals(listOf("Eugene", "Junction City"), m1.signpost?.exitTowards)
        // Unverified proximity-only provisional fields MUST NOT leak into spoken fallback cues
        val decision = com.example.navigation.LaneGuidanceDecision.evaluate(m1)
        assertFalse("Provisional 194B must not leak to EN cue", decision.fallbackManeuverCueEn.contains("194B"))
        assertFalse("Provisional 194B must not leak to FA cue", decision.fallbackManeuverCueFa.contains("194B"))
        assertTrue(decision.fallbackManeuverCueEn.contains("right", ignoreCase = true))
        assertTrue(decision.fallbackManeuverCueFa.contains("سمت راست"))

        // Internal-only recorder leaves user-visible signpost empty while keeping node linkage
        val internalOnly = com.example.navigation.OsmLaneTagParser.recordCoreOsmExitsInternalOnly(route, osmData)
        assertNull(internalOnly.maneuvers[0].signpost)
        assertEquals(9001L, internalOnly.maneuvers[0].osmExitNodeId)

        val m2 = enriched.maneuvers[1]
        assertEquals(com.example.navigation.ExitInfoSource.BOTH, m2.exitInfoSource)
        assertEquals(com.example.navigation.ExitFieldSource.VALHALLA, m2.signpostProvenance.numberSource)
        assertEquals("194A", m2.signpost?.primaryExitNumber)
        assertEquals(com.example.navigation.ExitFieldSource.OSM_CORE_PROVISIONAL, m2.signpostProvenance.towardsSource)
        assertNull(com.example.navigation.ExitSignpostSafety.userVisibleSignpost(m2)?.exitTowards?.firstOrNull())

        assertEquals(com.example.navigation.ExitInfoSource.VALHALLA, enriched.maneuvers[2].exitInfoSource)
        assertNull(enriched.maneuvers[2].osmExitNodeId)
        assertEquals(com.example.navigation.ExitInfoSource.NONE, enriched.maneuvers[3].exitInfoSource)
        assertNull(enriched.maneuvers[3].signpost)
    }

    @Test
    fun a7_traceAttributesParsesRampEdgeAsGoreShapeIndex() {
        val shape = (0..12).map { i -> com.example.navigation.LatLon(44.0400 + i * 0.0009, -123.0200) }
        val route = com.example.navigation.OfflineRoute(
            id = "route_gore_trace", summaryLabel = "I-5 Exit 194B",
            distanceMeters = 1200.0, durationSeconds = 45.0, shape = shape,
            maneuvers = listOf(
                com.example.navigation.RouteManeuver(
                    index = 0, type = ManeuverType.DEPART, instructionEn = "Head north",
                    streetNames = listOf("I 5"), lengthMeters = 800.0, timeSeconds = 30.0,
                    beginShapeIndex = 0, endShapeIndex = 8, lat = shape[0].lat, lon = shape[0].lon,
                    isHighwayRoad = true
                ),
                com.example.navigation.RouteManeuver(
                    index = 1, type = ManeuverType.EXIT_RIGHT, instructionEn = "Take exit 194B",
                    streetNames = listOf("Beltline Rd"), lengthMeters = 400.0, timeSeconds = 15.0,
                    beginShapeIndex = 8, endShapeIndex = 12, lat = shape[8].lat, lon = shape[8].lon,
                    isHighwayExitOrSplit = true, isHighwayRoad = true
                )
            )
        )
        val traceJson = """
            {"edges": [
              {"begin_shape_index": 0, "end_shape_index": 9, "use": "road", "lane_count": 3},
              {"begin_shape_index": 9, "end_shape_index": 12, "use": "ramp", "lane_count": 1}
            ]}
        """.trimIndent()
        val enriched = com.example.navigation.ValhallaResponseParser.enrichRouteWithTraceAttributes(route, traceJson)
        assertEquals(9, enriched.maneuvers[1].goreShapeIndex)
    }
}

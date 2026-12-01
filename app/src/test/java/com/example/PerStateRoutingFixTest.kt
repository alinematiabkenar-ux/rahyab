package com.example

import com.example.data.packs.ValhallaPerStateStorage
import com.example.i18n.AppLanguage
import com.example.i18n.stringsFor
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import com.example.navigation.RoutingPackSelector
import com.example.navigation.RoutingPackSelfTest
import com.example.navigation.RoutingSanityGuard
import com.example.navigation.TravelMode
import com.example.navigation.ValhallaEnginePool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * R6: Unit tests verifying isolated per-state routing graphs, pack selection, tar extraction
 * isolation, LRU engine pool eviction/invalidation, one-time unified folder cleanup, sanity
 * guard, and self-test analysis.
 */
class PerStateRoutingFixTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // --- 1. RoutingPackSelector tests ---

    @Test
    fun selectPack_eugeneToSalem_withOrWaCaNorth_selectsOregon() {
        val eugene = LatLon(44.0521, -123.0868)
        val salem = LatLon(44.9429, -123.0351)
        val res = RoutingPackSelector.selectPack(
            origin = eugene,
            destination = salem,
            installedPackCodes = setOf("or", "wa", "ca-north")
        )
        assertTrue(res is RoutingPackSelector.SelectionResult.Selected)
        assertEquals("or", (res as RoutingPackSelector.SelectionResult.Selected).pack.code)
    }

    @Test
    fun selectPack_portlandToVancouverWa_worksFromOrAndFromWaBuffer() {
        val portland = LatLon(45.5152, -122.6784)
        val vancouverWa = LatLon(45.6387, -122.6615)

        // With both installed, origin is unbuffered in OR -> selects OR
        val both = RoutingPackSelector.selectPack(
            origin = portland,
            destination = vancouverWa,
            installedPackCodes = setOf("or", "wa")
        )
        assertTrue(both is RoutingPackSelector.SelectionResult.Selected)
        assertEquals("or", (both as RoutingPackSelector.SelectionResult.Selected).pack.code)

        // With OR only, Vancouver WA is inside OR's +0.45 deg north buffer -> selects OR
        val orOnly = RoutingPackSelector.selectPack(
            origin = portland,
            destination = vancouverWa,
            installedPackCodes = setOf("or")
        )
        assertTrue(orOnly is RoutingPackSelector.SelectionResult.Selected)
        assertEquals("or", (orOnly as RoutingPackSelector.SelectionResult.Selected).pack.code)

        // With WA only, Portland is inside WA's +0.45 deg south buffer -> selects WA
        val waOnly = RoutingPackSelector.selectPack(
            origin = portland,
            destination = vancouverWa,
            installedPackCodes = setOf("wa")
        )
        assertTrue(waOnly is RoutingPackSelector.SelectionResult.Selected)
        assertEquals("wa", (waOnly as RoutingPackSelector.SelectionResult.Selected).pack.code)

        // Reroute pinning keeps the route's pack ("wa") when both packs cover the trip
        val pinned = RoutingPackSelector.selectPack(
            origin = portland,
            destination = vancouverWa,
            installedPackCodes = setOf("or", "wa"),
            preferredPackCode = "wa"
        )
        assertTrue(pinned is RoutingPackSelector.SelectionResult.Selected)
        assertEquals("wa", (pinned as RoutingPackSelector.SelectionResult.Selected).pack.code)
    }

    @Test
    fun selectPack_eugeneToSeattle_withOrAndWa_returnsCrossStateTooLong() {
        val eugene = LatLon(44.0521, -123.0868)
        val seattle = LatLon(47.6062, -122.3321)
        val res = RoutingPackSelector.selectPack(
            origin = eugene,
            destination = seattle,
            installedPackCodes = setOf("or", "wa")
        )
        assertTrue(
            "Expected CrossStateTooLong for Eugene->Seattle, got $res",
            res is RoutingPackSelector.SelectionResult.CrossStateTooLong
        )
        val cross = res as RoutingPackSelector.SelectionResult.CrossStateTooLong
        assertEquals("or", cross.originPack?.code)
        assertEquals("wa", cross.destinationPack?.code)

        // Verify EN and FA strings exist and match clear guidance
        val en = stringsFor(AppLanguage.ENGLISH).routingCrossStateTooLong
        val fa = stringsFor(AppLanguage.PERSIAN).routingCrossStateTooLong
        assertTrue(en.contains("too long to cross between state maps offline"))
        assertTrue(fa.contains("نقشهٔ ایالتی"))
    }

    @Test
    fun selectPack_eugeneToSeattle_missingWa_returnsMissingStates() {
        val eugene = LatLon(44.0521, -123.0868)
        val seattle = LatLon(47.6062, -122.3321)
        val res = RoutingPackSelector.selectPack(
            origin = eugene,
            destination = seattle,
            installedPackCodes = setOf("or")
        )
        assertTrue(res is RoutingPackSelector.SelectionResult.MissingStates)
        val missingCodes = (res as RoutingPackSelector.SelectionResult.MissingStates)
            .missingStates.map { it.code }
        assertTrue("Expected WA in missing states, got $missingCodes", "wa" in missingCodes)
    }

    @Test
    fun selectPack_sfToSacramento_andCaNorthSouthOverlap_selectsDeterministically() {
        val sf = LatLon(37.7749, -122.4194)
        val sacramento = LatLon(38.5816, -121.4944)
        val sfRes = RoutingPackSelector.selectPack(
            origin = sf,
            destination = sacramento,
            installedPackCodes = setOf("ca-north", "ca-south")
        )
        assertTrue(sfRes is RoutingPackSelector.SelectionResult.Selected)
        assertEquals("ca-north", (sfRes as RoutingPackSelector.SelectionResult.Selected).pack.code)

        // Both points in CA north/south overlap (lat 36.8..37.2): smallest bbox wins -> ca-north
        val madera = LatLon(36.9613, -120.0607)
        val chowchilla = LatLon(37.1230, -120.2602)
        val overlapRes = RoutingPackSelector.selectPack(
            origin = madera,
            destination = chowchilla,
            installedPackCodes = setOf("ca-north", "ca-south")
        )
        assertTrue(overlapRes is RoutingPackSelector.SelectionResult.Selected)
        assertEquals("ca-north", (overlapRes as RoutingPackSelector.SelectionResult.Selected).pack.code)

        // Origin in ca-south unbuffered only (Fresno), dest in overlap (Madera): origin unbuffered -> ca-south
        val fresno = LatLon(36.7378, -119.7871)
        val fresnoRes = RoutingPackSelector.selectPack(
            origin = fresno,
            destination = madera,
            installedPackCodes = setOf("ca-north", "ca-south")
        )
        assertTrue(fresnoRes is RoutingPackSelector.SelectionResult.Selected)
        assertEquals("ca-south", (fresnoRes as RoutingPackSelector.SelectionResult.Selected).pack.code)
    }

    // --- 2. Per-state tar extraction isolation ---

    @Test
    fun extractStateTarToOwnDir_conflictingTileNamesLandInSeparateStateFolders() {
        val filesDir = tempFolder.newFolder("files")
        val orTar = File(tempFolder.root, "or_valhalla.tar")
        val waTar = File(tempFolder.root, "wa_valhalla.tar")

        val sharedTilePath = "0/000/001.gph"
        val orContent = "OREGON_LEVEL0_TILE_DATA".toByteArray(StandardCharsets.UTF_8)
        val waContent = "WASHINGTON_LEVEL0_TILE_DATA".toByteArray(StandardCharsets.UTF_8)

        writeSingleFileTar(orTar, sharedTilePath, orContent)
        writeSingleFileTar(waTar, sharedTilePath, waContent)

        val orDir = ValhallaPerStateStorage.extractStateTarToOwnDir(filesDir, "or", orTar)
        val waDir = ValhallaPerStateStorage.extractStateTarToOwnDir(filesDir, "wa", waTar)

        assertTrue(orDir.absolutePath != waDir.absolutePath)
        val orTile = File(orDir, sharedTilePath)
        val waTile = File(waDir, sharedTilePath)
        val legacyRootTile = File(ValhallaPerStateStorage.valhallaTilesRootDir(filesDir), sharedTilePath)

        assertTrue("OR extracted tile missing", orTile.exists())
        assertTrue("WA extracted tile missing", waTile.exists())
        assertFalse("Must never write into shared valhalla_tiles root", legacyRootTile.exists())
        assertEquals("OREGON_LEVEL0_TILE_DATA", orTile.readText(StandardCharsets.UTF_8))
        assertEquals("WASHINGTON_LEVEL0_TILE_DATA", waTile.readText(StandardCharsets.UTF_8))
    }

    // --- 3. LRU engine pool eviction & invalidation ---

    private class FakeValhallaEngine(val id: String) {
        var closed: Boolean = false
    }

    @Test
    fun enginePool_evictsAndClosesLruWhenCapacityExceeded_andInvalidatesOnTickOrVersion() {
        val closedIds = mutableListOf<String>()
        val pool = ValhallaEnginePool<FakeValhallaEngine>(
            maxOpenEngines = 2,
            closeEngine = {
                it.closed = true
                closedIds += it.id
            }
        )
        var seq = 0
        fun make(code: String) = FakeValhallaEngine("${code}_${++seq}")

        val or1 = pool.getOrCreate("or", packsChangedTick = 1L, packVersion = "v1") { make("or") }!!
        val wa1 = pool.getOrCreate("wa", packsChangedTick = 1L, packVersion = "v1") { make("wa") }!!
        assertEquals(2, pool.size())

        // Touch OR so WA becomes least recently used
        val orHit = pool.getOrCreate("or", packsChangedTick = 1L, packVersion = "v1") { make("or") }!!
        assertSame(or1, orHit)

        // Opening CA-north must evict & close WA (not OR)
        val ca1 = pool.getOrCreate("ca-north", packsChangedTick = 1L, packVersion = "v1") { make("ca-north") }!!
        assertEquals(2, pool.size())
        assertTrue("Expected WA engine to be closed on eviction", wa1.closed)
        assertFalse("Expected OR engine to remain open", or1.closed)
        assertFalse("Expected CA-north engine to remain open", ca1.closed)
        assertEquals(listOf(wa1.id), closedIds)

        // Updating OR packVersion recreates only OR
        val or2 = pool.getOrCreate("or", packsChangedTick = 1L, packVersion = "v2") { make("or") }!!
        assertNotSame(or1, or2)
        assertTrue(or1.closed)
        assertFalse(ca1.closed)

        // Bumping packsChangedTick invalidates and closes all previously open engines
        val or3 = pool.getOrCreate("or", packsChangedTick = 2L, packVersion = "v2") { make("or") }!!
        assertNotSame(or2, or3)
        assertTrue(or2.closed)
        assertTrue(ca1.closed)
        assertEquals(1, pool.size())
    }

    // --- 4. One-time unified folder migration cleanup ---

    @Test
    fun migrateLegacyUnifiedTileDirOnce_deletesLegacyOnceAndPreservesLaterPerStateDirs() {
        val filesDir = tempFolder.newFolder("migration_files")
        val legacyTile = File(filesDir, "valhalla_tiles/0/000/001.gph").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(2048) { 7 })
        }
        assertTrue(legacyTile.exists())

        val logs = mutableListOf<String>()
        val first = ValhallaPerStateStorage.migrateLegacyUnifiedTileDirOnce(filesDir) { logs += it }
        assertTrue(first.ran)
        assertTrue(first.deleted)
        assertTrue(first.freedBytes >= 2048L)
        assertFalse(File(filesDir, "valhalla_tiles").exists())
        assertEquals(1, logs.size)

        // Subsequent per-state fallback folder must NOT be touched on later startups
        val perStateTile = File(filesDir, "valhalla_tiles/or/0/000/001.gph").apply {
            parentFile?.mkdirs()
            writeText("SAFE_OR_TILE")
        }
        val second = ValhallaPerStateStorage.migrateLegacyUnifiedTileDirOnce(filesDir) { logs += it }
        assertFalse(second.ran)
        assertFalse(second.deleted)
        assertEquals(0L, second.freedBytes)
        assertTrue(perStateTile.exists())
        assertEquals("SAFE_OR_TILE", perStateTile.readText())
    }

    // --- 5. Sanity guard & self-test analyzer ---

    @Test
    fun routingSanityGuard_flagsLongLowClassDriveRouteOnlyWhenMajorRoadsExistNearBothEnds() {
        val origin = LatLon(44.0462, -123.0236)
        val dest = LatLon(44.1000, -123.0236) // ~6 km north
        val shape = listOf(origin, LatLon(44.0730, -123.0236), dest)
        val residentialRoute = OfflineRoute(
            id = "r1",
            summaryLabel = "Fastest",
            distanceMeters = 6200.0,
            durationSeconds = 600.0,
            shape = shape,
            maneuvers = emptyList(),
            travelMode = TravelMode.DRIVE,
            routingPackCode = "or",
            roadClassByShapeIndex = mapOf(0 to "residential", 1 to "residential")
        )

        val flagged = RoutingSanityGuard.evaluateDriveRoute(
            origin = origin,
            destination = dest,
            route = residentialRoute,
            majorRoadsNearOrigin = true,
            majorRoadsNearDestination = true
        )
        assertTrue(flagged.shouldWarn)
        val msg = RoutingSanityGuard.formatWarningLogMessage("or", "v2026-04", flagged)
        assertTrue(msg.contains(RoutingSanityGuard.WARNING_CODE))
        assertTrue(msg.contains("pack=or"))
        assertTrue(msg.contains("version=v2026-04"))

        // If route uses motorway -> must NOT warn
        val highwayRoute = residentialRoute.copy(
            roadClassByShapeIndex = mapOf(0 to "motorway", 1 to "motorway")
        )
        assertFalse(
            RoutingSanityGuard.evaluateDriveRoute(origin, dest, highwayRoute, true, true).shouldWarn
        )

        // Walking mode -> must NOT warn
        val walkRoute = residentialRoute.copy(travelMode = TravelMode.WALK)
        assertFalse(
            RoutingSanityGuard.evaluateDriveRoute(origin, dest, walkRoute, true, true).shouldWarn
        )
    }

    @Test
    fun routingPackSelfTest_detectsI5AndMotorwayUsage() {
        val trip = RoutingPackSelfTest.tripForState("or")
        assertNotNull(trip)
        val route = OfflineRoute(
            id = "or_test",
            summaryLabel = "Fastest",
            distanceMeters = 104_000.0,
            durationSeconds = 3_600.0,
            shape = listOf(trip!!.origin, trip.destination),
            maneuvers = listOf(
                RouteManeuver(
                    index = 0,
                    type = ManeuverType.MERGE,
                    instructionEn = "Merge onto I-5 North toward Salem",
                    streetNames = listOf("I 5 North"),
                    lengthMeters = 95_000.0,
                    timeSeconds = 3_200.0,
                    beginShapeIndex = 0,
                    endShapeIndex = 1,
                    lat = trip.origin.lat,
                    lon = trip.origin.lon,
                    isHighwayRoad = true
                )
            ),
            routingPackCode = "or",
            roadClassByShapeIndex = mapOf(0 to "motorway")
        )
        val result = RoutingPackSelfTest.analyzeRoute("or", route)
        assertEquals(true, result.routeSucceeded)
        assertTrue(result.usesI5)
        assertTrue(result.usesMotorway)
        assertEquals("I 5 North", result.highwaySummary)
    }

    // Minimal valid POSIX tar writer for isolated extraction tests
    private fun writeSingleFileTar(target: File, entryName: String, content: ByteArray) {
        val out = ByteArrayOutputStream()
        val header = ByteArray(512)
        val nameBytes = entryName.toByteArray(StandardCharsets.UTF_8)
        System.arraycopy(nameBytes, 0, header, 0, nameBytes.size)
        writeAscii(header, 100, "0000644\u0000")
        writeAscii(header, 108, "0000000\u0000")
        writeAscii(header, 116, "0000000\u0000")
        writeAscii(header, 124, String.format("%011o\u0000", content.size))
        writeAscii(header, 136, "00000000000\u0000")
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = '0'.code.toByte()
        writeAscii(header, 257, "ustar\u000000")
        val checksum = header.sumOf { it.toInt() and 0xFF }
        writeAscii(header, 148, String.format("%06o\u0000 ", checksum))
        out.write(header)
        out.write(content)
        val rem = content.size % 512
        if (rem != 0) out.write(ByteArray(512 - rem))
        out.write(ByteArray(1024)) // End-of-archive two zero blocks
        target.writeBytes(out.toByteArray())
    }

    private fun writeAscii(buf: ByteArray, offset: Int, text: String) {
        val bytes = text.toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(bytes, 0, buf, offset, bytes.size)
    }
}

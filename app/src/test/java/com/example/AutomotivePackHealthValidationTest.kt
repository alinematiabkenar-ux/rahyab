package com.example

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.InstalledPackEntity
import com.example.data.local.PackInstallStatus
import com.example.data.local.RahYabDatabase
import com.example.data.packs.StatePackManager
import com.example.diagnostics.PerStatePackHealthValidator
import com.example.diagnostics.PreDriveCheckStatus
import com.example.navigation.LatLon
import com.example.navigation.RoutingPackSelfTestResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutomotivePackHealthValidationTest {

    private lateinit var context: Context
    private lateinit var db: RahYabDatabase
    private lateinit var packManager: StatePackManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "packs").deleteRecursively()
        File(context.filesDir, "valhalla_tiles").deleteRecursively()
        db = Room.inMemoryDatabaseBuilder(context, RahYabDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        packManager = StatePackManager(context, db.installedPackDao())
    }

    @After
    fun tearDown() {
        db.close()
        File(context.filesDir, "packs").deleteRecursively()
        File(context.filesDir, "valhalla_tiles").deleteRecursively()
    }

    private fun writeValidPmtiles(file: File) {
        file.parentFile?.mkdirs()
        val bytes = ByteArray(256)
        "PMTiles".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        file.writeBytes(bytes)
    }

    private fun writeValidTar(file: File) {
        file.parentFile?.mkdirs()
        val bytes = ByteArray(1024)
        "2/000/000/001.gph".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        bytes[156] = '0'.code.toByte()
        file.writeBytes(bytes)
    }

    private fun writeValidPlacesDb(file: File, placeNames: List<String>) {
        file.parentFile?.mkdirs()
        if (file.exists()) file.delete()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { sqlite ->
            sqlite.execSQL("CREATE TABLE places (id INTEGER PRIMARY KEY, name TEXT, lat REAL, lon REAL)")
            sqlite.execSQL("CREATE VIRTUAL TABLE places_fts USING fts4(name)")
            placeNames.forEachIndexed { idx, name ->
                sqlite.execSQL("INSERT INTO places(id, name, lat, lon) VALUES (?, ?, 44.05, -123.08)", arrayOf<Any>(idx + 1, name))
                sqlite.execSQL("INSERT INTO places_fts(docid, name) VALUES (?, ?)", arrayOf<Any>(idx + 1, name))
            }
        }
    }

    private fun writeValidExtrasDb(file: File) {
        file.parentFile?.mkdirs()
        if (file.exists()) file.delete()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { sqlite ->
            sqlite.execSQL("CREATE TABLE meta (k TEXT PRIMARY KEY, v TEXT)")
            sqlite.execSQL("INSERT INTO meta(k, v) VALUES ('schema', '1')")
        }
    }

    private fun installCompleteStatePack(code: String, placeName: String, includeExtras: Boolean = true) {
        writeValidPmtiles(packManager.pmtilesFile(code))
        writeValidTar(packManager.valhallaTarFile(code))
        writeValidPlacesDb(packManager.placesDbFile(code), listOf(placeName))
        if (includeExtras) writeValidExtrasDb(packManager.extrasDbFile(code))
    }

    private fun okRouting(code: String): RoutingPackSelfTestResult = RoutingPackSelfTestResult(
        stateCode = code, openedOk = true, routeSucceeded = true, distanceMeters = 95_000.0, durationSeconds = 3600.0
    )

    @Test
    fun a5_orMapWithoutOrRouting_failsOrExplicitly() = runBlocking {
        writeValidPmtiles(packManager.pmtilesFile("or"))
        writeValidPlacesDb(packManager.placesDbFile("or"), listOf("Eugene Station"))
        writeValidExtrasDb(packManager.extrasDbFile("or"))

        val audit = PerStatePackHealthValidator.auditAllPacks(
            context, packManager, LatLon(44.05, -123.08)
        ) { okRouting(it) }

        val orRes = audit.perState.single { it.stateCode == "or" }
        assertEquals(PreDriveCheckStatus.FAIL, orRes.status)
        assertFalse(orRes.routingReadable)
        assertTrue(orRes.issuesEn.any { it.contains("OR") && it.contains("routing", ignoreCase = true) })
        assertEquals(PreDriveCheckStatus.FAIL, audit.overallCheck.status)
    }

    @Test
    fun a5_mixedComponents_orRoutingPlusWaSearchDb_neverReportsPass() = runBlocking {
        // OR has PMTiles + Routing (NO Places DB); WA has ONLY Places DB
        writeValidPmtiles(packManager.pmtilesFile("or"))
        writeValidTar(packManager.valhallaTarFile("or"))
        writeValidPlacesDb(packManager.placesDbFile("wa"), listOf("Seattle Center"))

        val audit = PerStatePackHealthValidator.auditAllPacks(
            context, packManager, LatLon(44.05, -123.08)
        ) { okRouting(it) }

        assertEquals(2, audit.perState.size)
        val orRes = audit.perState.first { it.stateCode == "or" }
        val waRes = audit.perState.first { it.stateCode == "wa" }
        assertEquals("OR missing Places DB must FAIL", PreDriveCheckStatus.FAIL, orRes.status)
        assertEquals("WA missing PMTiles & Routing must FAIL", PreDriveCheckStatus.FAIL, waRes.status)
        assertEquals("Mixed components across states must never PASS", PreDriveCheckStatus.FAIL, audit.overallCheck.status)
    }

    @Test
    fun a5_validOrPlusCorruptedWa_reportsOrPassAndWaFail() = runBlocking {
        installCompleteStatePack("or", "Portland Airport")
        installCompleteStatePack("wa", "Tacoma Dome")
        // Corrupt WA places DB & tar
        packManager.placesDbFile("wa").writeBytes(ByteArray(8192) { 0x5A.toByte() })
        packManager.valhallaTarFile("wa").writeBytes(ByteArray(100)) // truncated

        val audit = PerStatePackHealthValidator.auditAllPacks(
            context, packManager, LatLon(44.05, -123.08)
        ) { code -> okRouting(code) }

        val orRes = audit.perState.first { it.stateCode == "or" }
        val waRes = audit.perState.first { it.stateCode == "wa" }
        assertEquals(PreDriveCheckStatus.PASS, orRes.status)
        assertEquals(PreDriveCheckStatus.FAIL, waRes.status)
        assertFalse(waRes.placesDbOk)
        assertFalse(waRes.routingReadable)
        assertEquals(PreDriveCheckStatus.FAIL, audit.overallCheck.status)
    }

    @Test
    fun a5_validCaNorthAndUninstalledCaSouth_passesCaNorthWithoutFalseFailure() = runBlocking {
        installCompleteStatePack("ca-north", "Sacramento Capitol")

        val audit = PerStatePackHealthValidator.auditAllPacks(
            context, packManager, LatLon(37.77, -122.41)
        ) { okRouting(it) }

        assertEquals(1, audit.perState.size)
        assertEquals("ca-north", audit.perState.first().stateCode)
        assertEquals(PreDriveCheckStatus.PASS, audit.perState.first().status)
        assertEquals(PreDriveCheckStatus.PASS, audit.overallCheck.status)
    }

    @Test
    fun a5_emptyPlacesDb_failsInsteadOfPassing() = runBlocking {
        writeValidPmtiles(packManager.pmtilesFile("or"))
        writeValidTar(packManager.valhallaTarFile("or"))
        writeValidPlacesDb(packManager.placesDbFile("or"), emptyList()) // 0 rows!
        writeValidExtrasDb(packManager.extrasDbFile("or"))

        val audit = PerStatePackHealthValidator.auditAllPacks(
            context, packManager, LatLon(44.05, -123.08)
        ) { okRouting(it) }

        val orRes = audit.perState.single()
        assertEquals(PreDriveCheckStatus.FAIL, orRes.status)
        assertEquals(0, orRes.placesRowCount)
        assertFalse(orRes.placesSearchVerified)
        assertEquals(PreDriveCheckStatus.FAIL, audit.searchSummaryCheck.status)
    }

    @Test
    fun a5_corruptedSqliteAndExtrasAndIncompletePartFile_failCleanlyWithoutCrash() = runBlocking {
        installCompleteStatePack("ca-south", "Los Angeles Union Station")
        // Corrupt extras DB + drop leftover .part artifact
        packManager.extrasDbFile("ca-south").writeBytes(ByteArray(6000) { 0xFF.toByte() })
        File(packManager.stateDir("ca-south"), "ca-south_valhalla.tar.part").writeText("partial")

        val audit = PerStatePackHealthValidator.auditAllPacks(
            context, packManager, LatLon(34.05, -118.24)
        ) { okRouting(it) }

        val res = audit.perState.single()
        assertEquals(PreDriveCheckStatus.FAIL, res.status)
        assertEquals(PreDriveCheckStatus.FAIL, res.extrasStatus)
        assertTrue(res.hasIncompleteDownload)
    }

    @Test
    fun a5_missingOptionalExtras_reportsWarningNotHardFail() = runBlocking {
        installCompleteStatePack("or", "Bend Riverwalk", includeExtras = false)

        val audit = PerStatePackHealthValidator.auditAllPacks(
            context, packManager, LatLon(44.05, -123.08)
        ) { okRouting(it) }

        val res = audit.perState.single()
        assertEquals(PreDriveCheckStatus.WARNING, res.status)
        assertEquals(PreDriveCheckStatus.NOT_TESTED, res.extrasStatus)
        assertTrue(res.pmtilesOk && res.placesDbOk && res.placesSearchVerified && res.routingReadable)
        assertEquals(PreDriveCheckStatus.WARNING, audit.overallCheck.status)
    }

    @Test
    fun a5_mismatchedBuildVersionsAcrossStates_reportsWarningDynamically() = runBlocking {
        installCompleteStatePack("or", "Salem Park")
        installCompleteStatePack("wa", "Spokane Falls")
        db.installedPackDao().upsert(
            InstalledPackEntity("or", PackInstallStatus.INSTALLED.name, installedVersion = "2026.03", buildVersion = "2026.03")
        )
        db.installedPackDao().upsert(
            InstalledPackEntity("wa", PackInstallStatus.INSTALLED.name, installedVersion = "2026.04", buildVersion = "2026.04")
        )

        val audit = PerStatePackHealthValidator.auditAllPacks(
            context, packManager, LatLon(44.05, -123.08)
        ) { okRouting(it) }

        assertEquals(2, audit.mismatchedBuildVersions.size)
        assertEquals(PreDriveCheckStatus.WARNING, audit.overallCheck.status)
        assertTrue(audit.overallCheck.detailEn.contains("2026.03"))
        assertTrue(audit.overallCheck.detailEn.contains("2026.04"))
    }

    @Test
    fun a5_multipleValidPacks_allPrioritizedAndPassIndependently() = runBlocking {
        installCompleteStatePack("or", "Eugene Public Library")
        installCompleteStatePack("wa", "Seattle Ferry Terminal")
        installCompleteStatePack("ca-north", "San Francisco Pier")
        installCompleteStatePack("ca-south", "San Diego Balboa")
        val testedPacks = mutableListOf<String>()

        val audit = PerStatePackHealthValidator.auditAllPacks(
            context = context,
            packManager = packManager,
            referenceLocation = LatLon(47.6062, -122.3321), // Seattle -> WA prioritized first!
            activeDestination = LatLon(44.0521, -123.0868)   // Eugene -> OR prioritized second!
        ) { code ->
            testedPacks += code
            okRouting(code)
        }

        assertEquals(listOf("wa", "or", "ca-north", "ca-south"), audit.perState.map { it.stateCode })
        assertEquals(listOf("wa", "or", "ca-north", "ca-south"), testedPacks)
        assertTrue(audit.perState.all { it.status == PreDriveCheckStatus.PASS })
        assertEquals(PreDriveCheckStatus.PASS, audit.overallCheck.status)
        assertEquals(PreDriveCheckStatus.PASS, audit.searchSummaryCheck.status)
        assertEquals(PreDriveCheckStatus.PASS, audit.routingSummaryCheck.status)
    }

    @Test
    fun a5_activeNavigationInProgress_defersRoutingSelfTestWithoutMutatingActiveRoute() = runBlocking {
        installCompleteStatePack("or", "Corvallis Campus")
        val routingCalls = AtomicInteger(0)

        val audit = PerStatePackHealthValidator.auditAllPacks(
            context = context,
            packManager = packManager,
            referenceLocation = LatLon(44.56, -123.26),
            isNavigationActive = true
        ) { code ->
            routingCalls.incrementAndGet()
            okRouting(code)
        }

        assertEquals("Must not run routing self-test while active navigation is running", 0, routingCalls.get())
        val orRes = audit.perState.single()
        assertEquals(PreDriveCheckStatus.NOT_TESTED, orRes.routingTestStatus)
        assertEquals(PreDriveCheckStatus.WARNING, orRes.status)
        assertEquals(PreDriveCheckStatus.NOT_TESTED, audit.routingSummaryCheck.status)
    }
}

package com.example

import android.database.sqlite.SQLiteDatabase
import com.example.data.local.PackInstallStatus
import com.example.data.packs.SafePackImportHelper
import com.example.data.packs.StatePackUiItem
import com.example.data.packs.ValhallaTarReadabilityCache
import com.example.i18n.AppLanguage
import com.example.i18n.EnglishStrings
import com.example.i18n.PersianStrings
import com.example.navigation.GpsFix
import com.example.navigation.LocationReadinessResolver
import com.example.navigation.LocationReadinessState
import com.example.navigation.LocationRequestSpec
import com.example.navigation.LocationSubscriptionController
import com.google.android.gms.location.Priority
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/**
 * STABILITY1 B8 (Part 2): Robolectric + JVM tests covering B5 (safe manual import),
 * B6 (routing readiness uses a readable tar + self-test failure badge), and
 * B7 (location tracking state after failed request + duplicate-free retries + readiness labels).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Stability1Part2Test {

    private lateinit var tempRoot: File

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("stability1_p2_").toFile()
        ValhallaTarReadabilityCache.clearForTest()
    }

    @After
    fun tearDown() {
        ValhallaTarReadabilityCache.clearForTest()
        tempRoot.deleteRecursively()
    }

    private fun createPlacesSqliteFile(file: File, markerName: String): File {
        file.parentFile?.mkdirs()
        if (file.exists()) file.delete()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE places (id TEXT PRIMARY KEY, name TEXT, lat REAL, lon REAL)")
            db.execSQL("CREATE TABLE places_fts (name TEXT)")
            db.execSQL("INSERT INTO places VALUES ('1', '$markerName', 44.05, -123.08)")
            db.execSQL("INSERT INTO places_fts VALUES ('$markerName')")
        }
        return file
    }

    private fun createExtrasSqliteFile(file: File): File {
        file.parentFile?.mkdirs()
        if (file.exists()) file.delete()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT)")
            db.execSQL("INSERT INTO meta VALUES ('schema_version', '1')")
        }
        return file
    }

    private fun buildValidPosixTarBytes(entryName: String = "0/003/123.gph"): ByteArray {
        val header = ByteArray(512)
        val nameBytes = entryName.toByteArray(Charsets.US_ASCII)
        System.arraycopy(nameBytes, 0, header, 0, nameBytes.size)
        // Mode, uid, gid, size=0, mtime
        "0000644\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 100)
        "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 108)
        "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 116)
        "00000000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 124)
        "00000000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 136)
        // Checksum field filled with spaces for checksum calculation
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        header[156] = '0'.code.toByte() // regular file
        "ustar\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 257)
        "00".toByteArray(Charsets.US_ASCII).copyInto(header, 263)
        val sum = header.sumOf { it.toInt() and 0xFF }
        val chk = String.format("%06o\u0000 ", sum).toByteArray(Charsets.US_ASCII)
        chk.copyInto(header, 148)
        // Header + two 512-byte EOF blocks
        return header + ByteArray(1024)
    }

    private fun makeTargets(stateDir: File): SafePackImportHelper.ImportTargets =
        SafePackImportHelper.ImportTargets(
            stateDir = stateDir,
            pmtilesFile = File(stateDir, "or_map.pmtiles"),
            valhallaTarFile = File(stateDir, "or_valhalla.tar"),
            placesDbFile = File(stateDir, "or_places.db"),
            extrasDbFile = File(stateDir, "or_extras.db")
        )

    // --- B5: Safe manual import ---

    @Test
    fun b5_importingExtrasDbRoutesToExtrasAndNeverTouchesPlacesDb() {
        val stateDir = File(tempRoot, "or").apply { mkdirs() }
        val targets = makeTargets(stateDir)
        createPlacesSqliteFile(targets.placesDbFile, "OriginalOregonPlace")
        val originalPlacesBytes = targets.placesDbFile.readBytes()

        val incomingExtras = createExtrasSqliteFile(File(tempRoot, "incoming_or_extras.db"))
        val result = SafePackImportHelper.importStreamForState(
            stateCode = "or",
            displayName = "or_extras.db",
            stream = incomingExtras.inputStream(),
            targets = targets,
            incomingSizeBytes = incomingExtras.length(),
            availableBytesProvider = { Long.MAX_VALUE },
            extrasValidator = { true }
        )

        assertTrue("Extras import should succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertTrue(targets.extrasDbFile.exists())
        assertArrayEquals("Existing places DB must be completely untouched", originalPlacesBytes, targets.placesDbFile.readBytes())
        assertFalse(File(stateDir, "or_extras.db.bak").exists())
        assertFalse(File(stateDir, "or_extras.db.import.tmp").exists())
    }

    @Test
    fun b5_importingCorruptPlacesDbLeavesExistingIntactAndCleansTemp() {
        val stateDir = File(tempRoot, "or_corrupt_db").apply { mkdirs() }
        val targets = makeTargets(stateDir)
        createPlacesSqliteFile(targets.placesDbFile, "ValidPlaces")
        val originalBytes = targets.placesDbFile.readBytes()

        val corruptBytes = "NOT_A_VALID_SQLITE_FILE".repeat(40).toByteArray()
        val result = SafePackImportHelper.importStreamForState(
            stateCode = "or",
            displayName = "or_places.db",
            stream = ByteArrayInputStream(corruptBytes),
            targets = targets,
            incomingSizeBytes = corruptBytes.size.toLong(),
            availableBytesProvider = { Long.MAX_VALUE }
        )

        assertTrue("Corrupt places DB must fail", result.isFailure)
        assertArrayEquals(originalBytes, targets.placesDbFile.readBytes())
        assertTrue(stateDir.listFiles()?.none { it.name.endsWith(".import.tmp") || it.name.endsWith(".bak") } == true)
    }

    @Test
    fun b5_importingCorruptTarLeavesExistingTarIntactAndValidTarReplacesCleanly() {
        val stateDir = File(tempRoot, "or_tar").apply { mkdirs() }
        val targets = makeTargets(stateDir)
        val validTar1 = buildValidPosixTarBytes("0/003/111.gph")
        targets.valhallaTarFile.writeBytes(validTar1)

        // Corrupt tar (all zeros, > 512 bytes) must be rejected and leave original intact
        val corruptTar = ByteArray(1024)
        val failResult = SafePackImportHelper.importStreamForState(
            stateCode = "or",
            displayName = "or_valhalla.tar",
            stream = ByteArrayInputStream(corruptTar),
            targets = targets,
            incomingSizeBytes = corruptTar.size.toLong(),
            availableBytesProvider = { Long.MAX_VALUE }
        )
        assertTrue(failResult.isFailure)
        assertArrayEquals(validTar1, targets.valhallaTarFile.readBytes())

        // Valid new tar replaces old one cleanly with no leftover .bak or .import.tmp
        val validTar2 = buildValidPosixTarBytes("0/003/222.gph")
        var tarReplacedCalled = false
        val okResult = SafePackImportHelper.importStreamForState(
            stateCode = "or",
            displayName = "or_valhalla.tar",
            stream = ByteArrayInputStream(validTar2),
            targets = targets.copy(onTarReplaced = { tarReplacedCalled = true }),
            incomingSizeBytes = validTar2.size.toLong(),
            availableBytesProvider = { Long.MAX_VALUE }
        )
        assertTrue("Valid tar should succeed: ${okResult.exceptionOrNull()}", okResult.isSuccess)
        assertTrue(tarReplacedCalled)
        assertArrayEquals(validTar2, targets.valhallaTarFile.readBytes())
        assertTrue(stateDir.listFiles()?.none { it.name.endsWith(".import.tmp") || it.name.endsWith(".bak") } == true)
    }

    @Test
    fun b5_startupRecoveryRestoresLeftoverBakAndDeletesTempAndChecksMismatchAndStorage() {
        val stateDir = File(tempRoot, "recovery_or").apply { mkdirs() }
        val bakFile = File(stateDir, "or_valhalla.tar.bak").apply { writeBytes(buildValidPosixTarBytes()) }
        val tmpFile = File(stateDir, "or_places.db.import.tmp").apply { writeBytes(ByteArray(32)) }

        val report = SafePackImportHelper.cleanupAndRecoverOnStartup(tempRoot)
        assertEquals(1, report.deletedTempFiles)
        assertEquals(1, report.restoredBackupFiles)
        assertFalse(tmpFile.exists())
        assertFalse(bakFile.exists())
        assertTrue(File(stateDir, "or_valhalla.tar").exists())

        // Wrong-state mismatch check
        val targets = makeTargets(stateDir)
        val mismatchResult = SafePackImportHelper.importStreamForState(
            stateCode = "or",
            displayName = "ca_valhalla.tar",
            stream = ByteArrayInputStream(buildValidPosixTarBytes()),
            targets = targets,
            availableBytesProvider = { Long.MAX_VALUE }
        )
        assertTrue(mismatchResult.isFailure)
        assertTrue(mismatchResult.exceptionOrNull()?.message?.contains("CA") == true)

        // Insufficient storage check
        val lowStorageResult = SafePackImportHelper.importStreamForState(
            stateCode = "or",
            displayName = "or_valhalla.tar",
            stream = ByteArrayInputStream(buildValidPosixTarBytes()),
            targets = targets,
            incomingSizeBytes = 50_000_000L,
            availableBytesProvider = { 10_000_000L }
        )
        assertTrue(lowStorageResult.isFailure)
    }

    // --- B6: Routing readiness uses a readable tar ---

    @Test
    fun b6_zeroedTarIsNotReadableValidTarIsReadableAndSelfTestFailureTracksMtime() {
        val zeroedTar = File(tempRoot, "zeroed_valhalla.tar").apply { writeBytes(ByteArray(2048)) }
        val validTar = File(tempRoot, "valid_valhalla.tar").apply { writeBytes(buildValidPosixTarBytes()) }
        val mtime1 = validTar.lastModified()

        // Off-main-thread checks read tar headers accurately and populate cache
        val (zeroedReadable, validReadable) = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
            ValhallaTarReadabilityCache.isReadable(zeroedTar) to ValhallaTarReadabilityCache.isReadable(validTar)
        }
        assertFalse("Zeroed tar > 512 bytes must NOT be readable", zeroedReadable)
        assertTrue("Valid POSIX tar must be readable", validReadable)
        // Cached hit succeeds immediately even when called on Android main thread
        assertTrue("Cached valid tar must remain readable on main thread", ValhallaTarReadabilityCache.isReadable(validTar))

        // Record failed routing self-test -> marks state as failed until tar is replaced (mtime changes)
        ValhallaTarReadabilityCache.recordSelfTestResult("or", mtime1, passed = false)
        assertTrue(ValhallaTarReadabilityCache.hasFailedRoutingSelfTestSinceModified("or", mtime1))

        val itemFailed = StatePackUiItem(
            stateCode = "or", abbr = "OR", nameEn = "Oregon", nameFa = "اورگن",
            status = PackInstallStatus.INSTALLED, installedVersion = "1", availableVersion = "1",
            totalSizeBytes = 100L, downloadedBytes = 100L, installedBytesOnDisk = 100L,
            hasPmtiles = true, hasValhalla = true, hasPlacesDb = true, hasUsableRoutingTiles = true,
            hasManifestEntry = true, routingSelfTestFailed = true
        )
        assertFalse("Pack with failed routing self-test must not report offline ready", itemFailed.isOfflineReady)

        // Updating tar mtime clears the stale failure flag
        val mtime2 = mtime1 + 5_000L
        assertFalse(ValhallaTarReadabilityCache.hasFailedRoutingSelfTestSinceModified("or", mtime2))
        assertTrue(itemFailed.copy(routingSelfTestFailed = false).isOfflineReady)
    }

    // --- B7: Location tracking state after failed request ---

    @Test
    fun b7_failedFirstRequestLeavesTrackingFalseAndLaterRetrySucceedsWithoutDuplicates() {
        var permissionGranted = false
        var locationEnabled = true
        var failFused = true
        val activeFusedCount = AtomicInteger(0)
        val activeGpsCount = AtomicInteger(0)
        val recordedFailures = mutableListOf<String>()

        val controller = LocationSubscriptionController(
            hasLocationPermission = { permissionGranted },
            isLocationEnabled = { locationEnabled },
            requestFused = {
                if (failFused) Result.failure(SecurityException("missing_location_permission"))
                else { activeFusedCount.incrementAndGet(); Result.success(Unit) }
            },
            removeFused = { activeFusedCount.decrementAndGet() },
            requestGpsFallback = {
                if (failFused) Result.failure(SecurityException("gps_denied"))
                else { activeGpsCount.incrementAndGet(); Result.success(Unit) }
            },
            removeGpsFallback = { activeGpsCount.decrementAndGet() },
            onFailureRecorded = { recordedFailures.add(it) }
        )

        val navSpec = LocationRequestSpec(
            priority = Priority.PRIORITY_HIGH_ACCURACY,
            intervalMs = 1_000L,
            minIntervalMs = 500L,
            minDistanceMeters = 0f,
            enableFallbackWatchdog = true,
            label = "ACTIVE_NAV"
        )

        // 1. Permission missing -> start fails, isTracking stays false, failure recorded
        assertFalse(controller.startOrApply(navSpec, forceRefresh = false))
        assertFalse(controller.isTracking)
        assertNotNull(controller.lastFailureReason)
        assertEquals(0, activeFusedCount.get())

        // 2. Permission granted, but fused & gps throw -> still false
        permissionGranted = true
        assertFalse(controller.startOrApply(navSpec, forceRefresh = false))
        assertFalse(controller.isTracking)
        assertEquals(0, activeFusedCount.get())
        assertTrue(recordedFailures.size >= 2)

        // 3. Subsequent retry succeeds -> transitions to true, active count == 1
        failFused = false
        assertTrue(controller.startOrApply(navSpec, forceRefresh = false))
        assertTrue(controller.isTracking)
        assertEquals(1, activeFusedCount.get())

        // 4. Repeated startOrApply (non-refresh and refresh) never adds duplicate subscriptions
        repeat(5) { assertTrue(controller.startOrApply(navSpec, forceRefresh = false)) }
        assertEquals(1, activeFusedCount.get())
        repeat(5) { assertTrue(controller.startOrApply(navSpec, forceRefresh = true)) }
        assertEquals(1, activeFusedCount.get())

        // 5. Fallback activates once without duplicates, and stopTracking tears down cleanly
        assertTrue(controller.activateFallbackIfNeeded(navSpec))
        assertFalse(controller.activateFallbackIfNeeded(navSpec))
        assertEquals(1, activeGpsCount.get())
        controller.stopTracking()
        assertFalse(controller.isTracking)
        assertEquals(0, activeFusedCount.get())
        assertEquals(0, activeGpsCount.get())
    }

    @Test
    fun b7_readinessResolverDistinguishesPermissionOffWaitingAndReady() {
        val now = 1_700_000_000_000L
        val validFix = GpsFix(44.0521, -123.0868, 0f, 0f, 10f, now - 1_000L)

        assertEquals(
            LocationReadinessState.PERMISSION_NEEDED,
            LocationReadinessResolver.resolve(hasPermission = false, isLocationEnabled = true, currentFix = validFix, nowMs = now)
        )
        assertEquals(
            LocationReadinessState.LOCATION_OFF,
            LocationReadinessResolver.resolve(hasPermission = true, isLocationEnabled = false, currentFix = validFix, nowMs = now)
        )
        assertEquals(
            LocationReadinessState.WAITING_FOR_GPS,
            LocationReadinessResolver.resolve(hasPermission = true, isLocationEnabled = true, currentFix = null, nowMs = now)
        )
        assertEquals(
            LocationReadinessState.READY,
            LocationReadinessResolver.resolve(hasPermission = true, isLocationEnabled = true, currentFix = validFix, nowMs = now)
        )

        assertEquals(EnglishStrings.locationPermissionNeeded, LocationReadinessResolver.formatWaitingLabel(LocationReadinessState.PERMISSION_NEEDED, EnglishStrings))
        assertEquals(EnglishStrings.locationServicesOff, LocationReadinessResolver.formatWaitingLabel(LocationReadinessState.LOCATION_OFF, EnglishStrings))
        assertEquals(PersianStrings.locationServicesOff, LocationReadinessResolver.formatWaitingLabel(LocationReadinessState.LOCATION_OFF, PersianStrings))
    }
}

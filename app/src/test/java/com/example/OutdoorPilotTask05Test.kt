package com.example

import android.database.sqlite.SQLiteDatabase
import com.example.data.packs.OutdoorAccessStatus
import com.example.data.packs.OutdoorFeatureKind
import com.example.data.packs.OutdoorPackManager
import com.example.data.packs.OutdoorPackReader
import com.example.data.packs.OutdoorQueryOutcome
import com.example.data.packs.SafePackImportHelper
import com.example.data.preferences.UserSettings
import com.example.i18n.EnglishStrings
import com.example.i18n.PersianStrings
import com.example.map.OutdoorOverlayLayerHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OutdoorPilotTask05Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun mirrorRtreeForRobolectric(srcDb: File, dstDb: File) {
        // Robolectric stock SQLite lacks rtree module; mirror *_rtree virtual table into a regular indexed table.
        val python = """
            import sqlite3, sys
            src, dst = sys.argv[1], sys.argv[2]
            sc = sqlite3.connect(f"file:{src}?mode=ro", uri=True)
            dc = sqlite3.connect(dst)
            for (name, sql) in sc.execute("SELECT name, sql FROM sqlite_master WHERE type='table' AND sql IS NOT NULL").fetchall():
                if name.startswith("sqlite_"): continue
                if name == "outdoor_features_rtree": continue
                if "_rtree_" in name: continue
                dc.execute(sql)
            dc.execute("CREATE TABLE outdoor_features_rtree(id INTEGER PRIMARY KEY, min_lon REAL, max_lon REAL, min_lat REAL, max_lat REAL)")
            for tbl in ("meta", "sources", "sample_areas", "outdoor_features", "outdoor_features_rtree"):
                rows = sc.execute(f"SELECT * FROM {tbl}").fetchall()
                if rows:
                    ph = ",".join(["?"] * len(rows[0]))
                    dc.executemany(f"INSERT INTO {tbl} VALUES ({ph})", rows)
            for (sql,) in sc.execute("SELECT sql FROM sqlite_master WHERE type='index' AND sql IS NOT NULL").fetchall():
                dc.execute(sql)
            dc.commit(); dc.close(); sc.close()
        """.trimIndent()
        val proc = ProcessBuilder("python3", "-c", python, srcDb.absolutePath, dstDb.absolutePath)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader().readText()
        assertEquals("mirrorRtree failed: $output", 0, proc.waitFor())
    }

    private fun createSyntheticOutdoorDb(
        target: File,
        packId: String = OutdoorPackManager.OREGON_PILOT_PACK_ID,
        expiresAtUtc: String = "2027-06-17T00:00:00Z",
        isSample: Boolean = true
    ) {
        if (target.exists()) target.delete()
        SQLiteDatabase.openOrCreateDatabase(target, null).use { db ->
            db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            db.execSQL(
                "CREATE TABLE sources (source_id TEXT PRIMARY KEY, agency TEXT NOT NULL, service_url TEXT NOT NULL, " +
                    "layer_id INTEGER, layer_name TEXT NOT NULL, license TEXT NOT NULL, terms_url TEXT NOT NULL, " +
                    "attribution TEXT NOT NULL, retrieved_at_utc TEXT NOT NULL, source_date TEXT NOT NULL, " +
                    "records_downloaded INTEGER NOT NULL, records_accepted INTEGER NOT NULL, records_rejected INTEGER NOT NULL, " +
                    "status TEXT NOT NULL, exclusion_reason TEXT NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE sample_areas (zone_id TEXT PRIMARY KEY, label_en TEXT NOT NULL, label_fa TEXT NOT NULL, " +
                    "min_lon REAL NOT NULL, min_lat REAL NOT NULL, max_lon REAL NOT NULL, max_lat REAL NOT NULL, is_sample INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE outdoor_features (id INTEGER PRIMARY KEY, source_id TEXT NOT NULL, source_feature_id TEXT NOT NULL, " +
                    "global_id TEXT NOT NULL, feature_kind TEXT NOT NULL, name TEXT NOT NULL, route_ref TEXT NOT NULL, " +
                    "access_status TEXT NOT NULL, is_motor_designated INTEGER, vehicle_classes_json TEXT NOT NULL, " +
                    "seasonal_rule TEXT NOT NULL, surface_type TEXT NOT NULL, maint_level TEXT NOT NULL, owner_agency TEXT NOT NULL, " +
                    "district_name TEXT NOT NULL, restrictions_text TEXT NOT NULL, source_date TEXT NOT NULL, source_scale TEXT NOT NULL, " +
                    "is_ambiguous INTEGER NOT NULL, geom_type TEXT NOT NULL, geometry_json TEXT NOT NULL, " +
                    "min_lat REAL NOT NULL, min_lon REAL NOT NULL, max_lat REAL NOT NULL, max_lon REAL NOT NULL, attribution TEXT NOT NULL)"
            )
            db.execSQL("CREATE TABLE outdoor_features_rtree (id INTEGER PRIMARY KEY, min_lon REAL, max_lon REAL, min_lat REAL, max_lat REAL)")

            val meta = mapOf(
                "schema_name" to OutdoorPackReader.EXPECTED_SCHEMA_NAME,
                "schema_version" to OutdoorPackReader.EXPECTED_SCHEMA_VERSION,
                "region_id" to "or",
                "pack_id" to packId,
                "is_sample" to isSample.toString(),
                "sample_label_en" to "Synthetic Sample Zone",
                "sample_label_fa" to "محدوده نمونه آزمایشی",
                "build_version" to "2026.12.19.test",
                "built_at_utc" to "2026-12-19T00:00:00Z",
                "expires_at_utc" to expiresAtUtc,
                "disclaimer_en" to "Advisory only",
                "disclaimer_fa" to "صرفاً اطلاع‌رسان"
            )
            meta.forEach { (k, v) -> db.execSQL("INSERT INTO meta VALUES (?, ?)", arrayOf(k, v)) }
            db.execSQL(
                "INSERT INTO sources VALUES ('usfs_mvum_roads','USFS','https://apps.fs.usda.gov',1,'MVUM Roads','Public Domain','https://usa.gov','USFS','2026-12-19T00:00:00Z','2026-12-01',1,1,0,'included','')"
            )
            db.execSQL(
                "INSERT INTO sample_areas VALUES ('willamette','Willamette Sample','ویلامت',-122.70,43.65,-122.05,44.25,1)"
            )

            // 1: yearlong passenger road
            db.execSQL(
                "INSERT INTO outdoor_features VALUES (1,'usfs_mvum_roads','r1','g1','forest_road','NF-1901','1901','motor_designated_yearlong',1,'{\"passenger_vehicle\":\"open\",\"atv\":\"open\"}','','gravel','3','USFS','McKenzie','Yearlong','2026-12-01','24000',0,'LineString','[[-122.40,44.00],[-122.39,44.01]]',44.00,-122.40,44.01,-122.39,'USFS')"
            )
            db.execSQL("INSERT INTO outdoor_features_rtree VALUES (1,-122.40,-122.39,44.00,44.01)")
            // 2: seasonal road
            db.execSQL(
                "INSERT INTO outdoor_features VALUES (2,'usfs_mvum_roads','r2','g2','forest_road','NF-1902','1902','motor_designated_seasonal',1,'{\"high_clearance\":\"open\"}','high_clearance:05/01-11/30','native','2','USFS','McKenzie','Seasonal','2026-12-01','24000',0,'LineString','[[-122.41,44.00],[-122.40,44.01]]',44.00,-122.41,44.01,-122.40,'USFS')"
            )
            db.execSQL("INSERT INTO outdoor_features_rtree VALUES (2,-122.41,-122.40,44.00,44.01)")
            // 3: non-motorized trail
            db.execSQL(
                "INSERT INTO outdoor_features VALUES (3,'usfs_nfs_trails','t1','g3','nfs_trail','Foot Trail','T1','non_motorized',0,'{\"hiker\":\"yes\"}','','native','2','USFS','','','2026-12-01','24000',0,'LineString','[[-122.42,44.00],[-122.41,44.01]]',44.00,-122.42,44.01,-122.41,'USFS')"
            )
            db.execSQL("INSERT INTO outdoor_features_rtree VALUES (3,-122.42,-122.41,44.00,44.01)")
            // 4: ambiguous / unknown access
            db.execSQL(
                "INSERT INTO outdoor_features VALUES (4,'blm_gtlf_l7','b1','g4','blm_trail','Unassessed Spur','','unknown_access',NULL,'{}','','','','BLM','OR','','2026-12-01','24000',1,'LineString','[[-122.43,44.00],[-122.42,44.01]]',44.00,-122.43,44.01,-122.42,'BLM')"
            )
            db.execSQL("INSERT INTO outdoor_features_rtree VALUES (4,-122.43,-122.42,44.00,44.01)")
            // 5: admin boundary (never grants access!)
            db.execSQL(
                "INSERT INTO outdoor_features VALUES (5,'usfs_admin_boundaries','a1','g5','admin_boundary','Willamette NF','0618','unknown_access',NULL,'{}','','','','USFS','','Admin only','2026-12-01','100000',0,'Polygon','[[[-122.50,43.90],[-122.30,43.90],[-122.30,44.10],[-122.50,44.10],[-122.50,43.90]]]',43.90,-122.50,44.10,-122.30,'USFS')"
            )
            db.execSQL("INSERT INTO outdoor_features_rtree VALUES (5,-122.50,-122.30,43.90,44.10)")
        }
    }

    @Test
    fun accessStatusesVehicleClassExpiryAndSampleBoundsWorkCorrectly() {
        val dbFile = tempFolder.newFile("synthetic_outdoor.db")
        createSyntheticOutdoorDb(dbFile, expiresAtUtc = "2027-01-01T00:00:00Z")
        val reader = OutdoorPackReader(RobolectricSqliteTestDriver())
        val pack = reader.validateAndReadMeta(dbFile)
        assertNotNull(pack)
        assertTrue(pack!!.isSample)

        // Expiry check before & after expiry instant
        assertFalse(pack.isExpired(Instant.parse("2026-12-20T00:00:00Z").toEpochMilli()))
        assertTrue(pack.isExpired(Instant.parse("2027-01-02T00:00:00Z").toEpochMilli()))

        // Outside sample area (Portland) must explicitly return OutsideSampleArea
        val outside = reader.queryFeaturesInBounds(pack, 45.45, 45.60, -122.75, -122.55)
        assertTrue(outside is OutdoorQueryOutcome.OutsideSampleArea)

        // Inside sample area
        val inside = reader.queryFeaturesInBounds(
            pack, 43.95, 44.05, -122.45, -122.35,
            nowEpochMs = Instant.parse("2027-02-01T00:00:00Z").toEpochMilli()
        )
        assertTrue(inside is OutdoorQueryOutcome.Features)
        val featResult = inside as OutdoorQueryOutcome.Features
        assertTrue(featResult.isExpired)
        assertEquals(5, featResult.items.size)

        val byId = featResult.items.associateBy { it.id }
        assertEquals(OutdoorAccessStatus.MOTOR_DESIGNATED_YEARLONG, byId[1]!!.evaluateAccessForVehicle("passenger_vehicle"))
        assertEquals(OutdoorAccessStatus.UNKNOWN_ACCESS, byId[1]!!.evaluateAccessForVehicle("snowmobile_unsupported"))
        assertEquals(OutdoorAccessStatus.MOTOR_DESIGNATED_SEASONAL, byId[2]!!.evaluateAccessForVehicle("high_clearance"))
        assertEquals(OutdoorAccessStatus.UNKNOWN_ACCESS, byId[2]!!.evaluateAccessForVehicle("passenger_vehicle"))
        assertEquals(OutdoorAccessStatus.NON_MOTORIZED, byId[3]!!.evaluateAccessForVehicle("atv"))
        assertEquals(OutdoorAccessStatus.UNKNOWN_ACCESS, byId[4]!!.evaluateAccessForVehicle("passenger_vehicle"))
        // Admin boundary never grants motor access even for passenger vehicle
        assertEquals(OutdoorAccessStatus.UNKNOWN_ACCESS, byId[5]!!.evaluateAccessForVehicle("passenger_vehicle"))
    }

    @Test
    fun realOregonOutdoorPilotDbLoadsAndDistinguishesAllStatuses() {
        val realCandidate = File("enhancement-pipeline/dist/outdoor_candidates/or_outdoor_pilot.db")
            .takeIf { it.isFile }
            ?: File("../enhancement-pipeline/dist/outdoor_candidates/or_outdoor_pilot.db")
        assumeTrue("Real Oregon outdoor pilot candidate DB not present", realCandidate.isFile)

        val mirrored = tempFolder.newFile("or_outdoor_pilot_mirrored.db")
        mirrorRtreeForRobolectric(realCandidate, mirrored)

        val reader = OutdoorPackReader(RobolectricSqliteTestDriver())
        val pack = reader.validateAndReadMeta(mirrored, OutdoorPackManager.OREGON_PILOT_PACK_ID)
        assertNotNull(pack)
        assertTrue(pack!!.isSample)
        assertEquals(3, pack.sampleAreas.size)
        assertTrue(pack.featureCount > 4000)
        assertTrue(pack.includedSources().isNotEmpty())
        assertTrue(pack.sources.any { it.status == "excluded" })

        // Bend BLM area (motorized + limited + non-motorized + non-mechanized)
        val bend = reader.queryFeaturesInBounds(pack, 43.90, 44.40, -121.50, -120.80, maxFeatures = 1200)
        assertTrue(bend is OutdoorQueryOutcome.Features)
        val bendItems = (bend as OutdoorQueryOutcome.Features).items
        assertTrue(bendItems.isNotEmpty())

        // Lakeview BLM area (L0 Open + L1 Limited by Season)
        val lakeview = reader.queryFeaturesInBounds(pack, 43.05, 43.50, -121.20, -120.60, maxFeatures = 1200)
        assertTrue(lakeview is OutdoorQueryOutcome.Features)
        val lakeviewStatuses = (lakeview as OutdoorQueryOutcome.Features).items.map { it.accessStatus }.toSet()
        assertTrue(OutdoorAccessStatus.MOTOR_DESIGNATED_YEARLONG in lakeviewStatuses)
        assertTrue(OutdoorAccessStatus.MOTOR_DESIGNATED_SEASONAL in lakeviewStatuses)

        // Eugene city center is outside all 3 forest/BLM sample zones
        val eugeneCity = reader.queryFeaturesInBounds(pack, 44.04, 44.06, -123.10, -123.08)
        assertTrue(eugeneCity is OutdoorQueryOutcome.OutsideSampleArea)

        // Willamette NF sample contains forest roads, trails, rec sites, and admin boundaries (which never grant access)
        val willamette = reader.queryFeaturesInBounds(pack, 43.80, 44.10, -122.55, -122.15, maxFeatures = 1200)
        assertTrue(willamette is OutdoorQueryOutcome.Features)
        val wItems = (willamette as OutdoorQueryOutcome.Features).items
        val admins = wItems.filter { it.featureKind == OutdoorFeatureKind.ADMIN_BOUNDARY }
        assertTrue(admins.isNotEmpty())
        assertTrue(admins.all { it.accessStatus == OutdoorAccessStatus.UNKNOWN_ACCESS && it.isMotorDesignated == null })
    }

    @Test
    fun managerHandlesImportCorruptRollbackRecoveryAndDeleteCleanly() {
        val dir = tempFolder.newFolder("outdoor_packs_mgr")
        val validDb = tempFolder.newFile("valid_pilot.db")
        createSyntheticOutdoorDb(validDb)
        val corruptDb = tempFolder.newFile("corrupt.db").apply { writeText("not a sqlite db at all") }

        val manager = OutdoorPackManager(
            context = null,
            reader = OutdoorPackReader(RobolectricSqliteTestDriver()),
            packsDirOverride = dir,
            availableBytesProvider = { 500L * 1024L * 1024L }
        )

        // Import valid pack
        val res1 = validDb.inputStream().use { manager.importFromStream(it) }
        assertTrue(res1.isSuccess)
        assertNotNull(manager.getInstalledPack())

        // Attempt corrupt update -> MUST fail and preserve existing valid pack!
        val resBad = corruptDb.inputStream().use { manager.importFromStream(it) }
        assertTrue(resBad.isFailure)
        assertNotNull(manager.getInstalledPack())
        assertEquals(5, manager.getInstalledPack()!!.featureCount)

        // Simulate interrupted update: leftover .import.tmp + orphaned .bak + deleted target
        val target = File(dir, "${OutdoorPackManager.OREGON_PILOT_PACK_ID}.db")
        val bak = File(dir, "${target.name}${SafePackImportHelper.BACKUP_SUFFIX}")
        val tmp = File(dir, "${target.name}${SafePackImportHelper.IMPORT_TMP_SUFFIX}")
        assertTrue(target.renameTo(bak))
        tmp.writeText("partial")

        val recovery = manager.recoverAndScan()
        assertEquals(1, recovery.deletedTempFiles)
        assertEquals(1, recovery.restoredBackupFiles)
        assertTrue(target.exists())
        assertFalse(tmp.exists())
        assertNotNull(manager.getInstalledPack())

        // Clean removal resets state
        assertTrue(manager.deletePack())
        assertNull(manager.getInstalledPack())
        assertTrue(manager.installedPacks.value.isEmpty())
        assertFalse(target.exists())
    }

    @Test
    fun overlayIsOffByDefaultHiddenDuringActiveGuidanceAndStringsAreBilingual() {
        assertFalse(UserSettings().outdoorOverlayEnabled)
        assertFalse(OutdoorOverlayLayerHelper.shouldShowOverlay(overlayEnabled = false, isActiveGuidance = false, hasInstalledPack = true))
        assertFalse(OutdoorOverlayLayerHelper.shouldShowOverlay(overlayEnabled = true, isActiveGuidance = true, hasInstalledPack = true))
        assertFalse(OutdoorOverlayLayerHelper.shouldShowOverlay(overlayEnabled = true, isActiveGuidance = false, hasInstalledPack = false))
        assertTrue(OutdoorOverlayLayerHelper.shouldShowOverlay(overlayEnabled = true, isActiveGuidance = false, hasInstalledPack = true))

        assertTrue(EnglishStrings.outdoorAdvisoryDisclaimer.isNotBlank())
        assertTrue(PersianStrings.outdoorAdvisoryDisclaimer.isNotBlank())
        assertNotEquals(EnglishStrings.outdoorSectionTitle, PersianStrings.outdoorSectionTitle)
        assertNotEquals(EnglishStrings.outdoorStatusUnknown, PersianStrings.outdoorStatusUnknown)
        assertNotEquals(EnglishStrings.outdoorExpiredBadge, PersianStrings.outdoorExpiredBadge)
        assertNotEquals(EnglishStrings.outdoorOutsideSampleArea, PersianStrings.outdoorOutsideSampleArea)
    }
}

package com.example.data.packs

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Read-only SQLite + R*Tree reader for optional offline Outdoor & Forest pilot packs.
 * Advisory only: NEVER wired into ValhallaRoutingEngine or VoiceGuidanceManager.
 */
class OutdoorPackReader(
    private val sqliteDriver: SQLiteDriver = BundledSQLiteDriver()
) {
    private val metaCache = ConcurrentHashMap<String, Pair<Long, InstalledOutdoorPack>>()

    fun clearCaches() {
        metaCache.clear()
    }

    fun validateAndReadMeta(file: File, expectedPackId: String? = null): InstalledOutdoorPack? {
        if (!file.exists() || !file.isFile || file.length() < 1024L) return null
        val path = file.absolutePath
        val mtime = file.lastModified()
        metaCache[path]?.let { (cachedMtime, cachedPack) ->
            if (cachedMtime == mtime && (expectedPackId == null || cachedPack.packId == expectedPackId)) {
                return cachedPack
            }
        }
        val parsed = runCatching {
            val conn = sqliteDriver.open(path)
            try {
                readValidatedPackInternal(conn, file)
            } finally {
                conn.close()
            }
        }.getOrNull() ?: return null

        if (expectedPackId != null && parsed.packId != expectedPackId) return null
        metaCache[path] = mtime to parsed
        return parsed
    }

    fun queryFeaturesInBounds(
        pack: InstalledOutdoorPack?,
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        maxFeatures: Int = DEFAULT_VIEWPORT_FEATURE_LIMIT,
        nowEpochMs: Long = System.currentTimeMillis()
    ): OutdoorQueryOutcome {
        if (pack == null || !pack.file.exists()) return OutdoorQueryOutcome.NoPackInstalled
        if (!pack.intersectsBounds(minLat, maxLat, minLon, maxLon)) {
            return OutdoorQueryOutcome.OutsideSampleArea
        }
        val limit = maxFeatures.coerceIn(1, MAX_ALLOWED_FEATURES)
        val rows = runCatching {
            val conn = sqliteDriver.open(pack.file.absolutePath)
            try {
                val stmt = conn.prepare(
                    """
                    SELECT
                        f.id, f.source_id, f.source_feature_id, f.global_id, f.feature_kind,
                        f.name, f.route_ref, f.access_status, f.is_motor_designated,
                        f.vehicle_classes_json, f.seasonal_rule, f.surface_type, f.maint_level,
                        f.owner_agency, f.district_name, f.restrictions_text,
                        f.source_date, f.source_scale, f.is_ambiguous,
                        f.geom_type, f.geometry_json,
                        f.min_lat, f.min_lon, f.max_lat, f.max_lon, f.attribution
                    FROM outdoor_features_rtree r
                    INNER JOIN outdoor_features f ON f.id = r.id
                    WHERE r.max_lon >= ? AND r.min_lon <= ? AND r.max_lat >= ? AND r.min_lat <= ?
                    ORDER BY
                        CASE f.feature_kind
                            WHEN 'admin_boundary' THEN 0
                            WHEN 'forest_road' THEN 1
                            WHEN 'blm_road' THEN 1
                            WHEN 'mvum_trail' THEN 2
                            WHEN 'blm_trail' THEN 2
                            WHEN 'nfs_trail' THEN 3
                            WHEN 'trailhead' THEN 4
                            ELSE 5
                        END,
                        f.id ASC
                    LIMIT ?
                    """.trimIndent()
                )
                try {
                    stmt.bindDouble(1, minLon)
                    stmt.bindDouble(2, maxLon)
                    stmt.bindDouble(3, minLat)
                    stmt.bindDouble(4, maxLat)
                    stmt.bindLong(5, (limit + 1).toLong())
                    val out = ArrayList<OutdoorFeatureRecord>()
                    while (stmt.step()) {
                        readFeatureRow(stmt)?.let(out::add)
                    }
                    out
                } finally {
                    stmt.close()
                }
            } finally {
                conn.close()
            }
        }.getOrDefault(emptyList())

        val wasCapped = rows.size > limit
        val items = if (wasCapped) rows.subList(0, limit) else rows
        return OutdoorQueryOutcome.Features(
            pack = pack,
            items = items,
            isExpired = pack.isExpired(nowEpochMs),
            wasCapped = wasCapped
        )
    }

    private fun readValidatedPackInternal(conn: SQLiteConnection, file: File): InstalledOutdoorPack? {
        val integrity = scalarText(conn, "PRAGMA integrity_check")
        if (!integrity.equals("ok", ignoreCase = true)) return null

        val tables = readTableNames(conn)
        if (!REQUIRED_TABLES.all { it in tables }) return null

        val meta = readMetaMap(conn)
        if (meta["schema_name"] != EXPECTED_SCHEMA_NAME) return null
        val schemaVersion = meta["schema_version"] ?: return null
        if (schemaVersion != EXPECTED_SCHEMA_VERSION) return null
        val isSample = meta["is_sample"].equals("true", ignoreCase = true)

        val featCount = scalarLong(conn, "SELECT COUNT(*) FROM outdoor_features") ?: return null
        val rtreeCount = scalarLong(conn, "SELECT COUNT(*) FROM outdoor_features_rtree") ?: return null
        if (featCount != rtreeCount) return null

        val zones = readSampleAreas(conn)
        if (zones.isEmpty()) return null
        val sources = readSources(conn)

        return InstalledOutdoorPack(
            packId = meta["pack_id"].orEmpty().ifBlank { file.nameWithoutExtension },
            regionId = meta["region_id"].orEmpty().lowercase(),
            file = file,
            schemaVersion = schemaVersion,
            buildVersion = meta["build_version"].orEmpty(),
            builtAtUtc = meta["built_at_utc"].orEmpty(),
            expiresAtUtc = meta["expires_at_utc"].orEmpty(),
            isSample = isSample,
            sampleLabelEn = meta["sample_label_en"].orEmpty(),
            sampleLabelFa = meta["sample_label_fa"].orEmpty(),
            disclaimerEn = meta["disclaimer_en"].orEmpty(),
            disclaimerFa = meta["disclaimer_fa"].orEmpty(),
            sizeBytes = file.length(),
            featureCount = featCount.toInt(),
            sampleAreas = zones,
            sources = sources
        )
    }

    private fun readFeatureRow(stmt: SQLiteStatement): OutdoorFeatureRecord? {
        val kind = OutdoorFeatureKind.fromDbValue(stmt.getText(4)) ?: return null
        val motorDesignated = if (stmt.isNull(8)) null else stmt.getLong(8) != 0L
        return OutdoorFeatureRecord(
            id = stmt.getLong(0),
            sourceId = stmt.getText(1),
            sourceFeatureId = stmt.getText(2),
            globalId = stmt.getText(3),
            featureKind = kind,
            name = stmt.getText(5),
            routeRef = stmt.getText(6),
            accessStatus = OutdoorAccessStatus.fromDbValue(stmt.getText(7)),
            isMotorDesignated = motorDesignated,
            vehicleClasses = parseVehicleClassesJson(stmt.getText(9)),
            seasonalRule = stmt.getText(10),
            surfaceType = stmt.getText(11),
            maintLevel = stmt.getText(12),
            ownerAgency = stmt.getText(13),
            districtName = stmt.getText(14),
            restrictionsText = stmt.getText(15),
            sourceDate = stmt.getText(16),
            sourceScale = stmt.getText(17),
            isAmbiguous = stmt.getLong(18) != 0L,
            geomType = stmt.getText(19),
            geometryJson = stmt.getText(20),
            minLat = stmt.getDouble(21),
            minLon = stmt.getDouble(22),
            maxLat = stmt.getDouble(23),
            maxLon = stmt.getDouble(24),
            attribution = stmt.getText(25)
        )
    }

    private fun parseVehicleClassesJson(raw: String): Map<String, String> {
        if (raw.isBlank() || raw == "{}") return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val out = LinkedHashMap<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                out[k.lowercase()] = obj.optString(k, "")
            }
            out
        }.getOrDefault(emptyMap())
    }

    private fun readSampleAreas(conn: SQLiteConnection): List<OutdoorSampleArea> {
        val stmt = conn.prepare(
            "SELECT zone_id, label_en, label_fa, min_lon, min_lat, max_lon, max_lat, is_sample FROM sample_areas ORDER BY zone_id"
        )
        return try {
            val out = ArrayList<OutdoorSampleArea>()
            while (stmt.step()) {
                out.add(
                    OutdoorSampleArea(
                        zoneId = stmt.getText(0),
                        labelEn = stmt.getText(1),
                        labelFa = stmt.getText(2),
                        minLon = stmt.getDouble(3),
                        minLat = stmt.getDouble(4),
                        maxLon = stmt.getDouble(5),
                        maxLat = stmt.getDouble(6),
                        isSample = stmt.getLong(7) != 0L
                    )
                )
            }
            out
        } finally {
            stmt.close()
        }
    }

    private fun readSources(conn: SQLiteConnection): List<OutdoorSourceInfo> {
        val stmt = conn.prepare(
            """
            SELECT source_id, agency, service_url, layer_id, layer_name, license, terms_url,
                   attribution, retrieved_at_utc, source_date, records_downloaded,
                   records_accepted, records_rejected, status, exclusion_reason
            FROM sources ORDER BY status DESC, source_id ASC
            """.trimIndent()
        )
        return try {
            val out = ArrayList<OutdoorSourceInfo>()
            while (stmt.step()) {
                out.add(
                    OutdoorSourceInfo(
                        sourceId = stmt.getText(0),
                        agency = stmt.getText(1),
                        serviceUrl = stmt.getText(2),
                        layerId = if (stmt.isNull(3)) null else stmt.getLong(3).toInt(),
                        layerName = stmt.getText(4),
                        license = stmt.getText(5),
                        termsUrl = stmt.getText(6),
                        attribution = stmt.getText(7),
                        retrievedAtUtc = stmt.getText(8),
                        sourceDate = stmt.getText(9),
                        recordsDownloaded = stmt.getLong(10).toInt(),
                        recordsAccepted = stmt.getLong(11).toInt(),
                        recordsRejected = stmt.getLong(12).toInt(),
                        status = stmt.getText(13),
                        exclusionReason = stmt.getText(14)
                    )
                )
            }
            out
        } finally {
            stmt.close()
        }
    }

    private fun readTableNames(conn: SQLiteConnection): Set<String> {
        val stmt = conn.prepare("SELECT name FROM sqlite_master WHERE type='table'")
        return try {
            val out = HashSet<String>()
            while (stmt.step()) out.add(stmt.getText(0).lowercase())
            out
        } finally {
            stmt.close()
        }
    }

    private fun readMetaMap(conn: SQLiteConnection): Map<String, String> {
        val stmt = conn.prepare("SELECT key, value FROM meta")
        return try {
            val out = HashMap<String, String>()
            while (stmt.step()) out[stmt.getText(0)] = stmt.getText(1)
            out
        } finally {
            stmt.close()
        }
    }

    private fun scalarText(conn: SQLiteConnection, sql: String): String? {
        val stmt = conn.prepare(sql)
        return try {
            if (stmt.step() && !stmt.isNull(0)) stmt.getText(0) else null
        } finally {
            stmt.close()
        }
    }

    private fun scalarLong(conn: SQLiteConnection, sql: String): Long? {
        val stmt = conn.prepare(sql)
        return try {
            if (stmt.step() && !stmt.isNull(0)) stmt.getLong(0) else null
        } finally {
            stmt.close()
        }
    }

    companion object {
        const val EXPECTED_SCHEMA_NAME = "rahyab_outdoor_pilot_v1"
        const val EXPECTED_SCHEMA_VERSION = "1"
        const val DEFAULT_VIEWPORT_FEATURE_LIMIT = 500
        const val MAX_ALLOWED_FEATURES = 1200
        private val REQUIRED_TABLES = setOf(
            "meta", "sources", "sample_areas", "outdoor_features", "outdoor_features_rtree"
        )
    }
}

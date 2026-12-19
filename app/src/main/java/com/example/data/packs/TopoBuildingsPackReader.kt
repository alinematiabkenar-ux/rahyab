package com.example.data.packs

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Read-only SQLite + R*Tree reader for optional offline Oregon Topography and Building Detail packs.
 * Visual display only: NEVER wired into ValhallaRoutingEngine or VoiceGuidanceManager.
 */
class TopoBuildingsPackReader(
    private val sqliteDriver: SQLiteDriver = BundledSQLiteDriver()
) {
    private val topoMetaCache = ConcurrentHashMap<String, Pair<Long, InstalledTopoPack>>()
    private val buildingsMetaCache = ConcurrentHashMap<String, Pair<Long, InstalledBuildingsPack>>()

    fun clearCaches() {
        topoMetaCache.clear()
        buildingsMetaCache.clear()
    }

    fun validateAndReadTopoMeta(file: File, expectedPackId: String? = null): InstalledTopoPack? {
        if (!file.exists() || !file.isFile || file.length() < 1024L) return null
        val path = file.absolutePath
        val mtime = file.lastModified()
        topoMetaCache[path]?.let { (cachedMtime, cached) ->
            if (cachedMtime == mtime && (expectedPackId == null || cached.packId == expectedPackId)) {
                return cached
            }
        }
        val parsed = runCatching {
            val conn = sqliteDriver.open(path)
            try {
                readValidatedTopoInternal(conn, file)
            } finally {
                conn.close()
            }
        }.getOrNull() ?: return null
        if (expectedPackId != null && parsed.packId != expectedPackId) return null
        topoMetaCache[path] = mtime to parsed
        return parsed
    }

    fun validateAndReadBuildingsMeta(file: File, expectedPackId: String? = null): InstalledBuildingsPack? {
        if (!file.exists() || !file.isFile || file.length() < 1024L) return null
        val path = file.absolutePath
        val mtime = file.lastModified()
        buildingsMetaCache[path]?.let { (cachedMtime, cached) ->
            if (cachedMtime == mtime && (expectedPackId == null || cached.packId == expectedPackId)) {
                return cached
            }
        }
        val parsed = runCatching {
            val conn = sqliteDriver.open(path)
            try {
                readValidatedBuildingsInternal(conn, file)
            } finally {
                conn.close()
            }
        }.getOrNull() ?: return null
        if (expectedPackId != null && parsed.packId != expectedPackId) return null
        buildingsMetaCache[path] = mtime to parsed
        return parsed
    }

    fun queryContoursInBounds(
        pack: InstalledTopoPack?,
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        maxZoom: Double,
        limit: Int = DEFAULT_TOPO_LIMIT
    ): TopoQueryOutcome {
        if (pack == null || !pack.file.exists()) return TopoQueryOutcome.NoPackInstalled
        if (!pack.intersectsBounds(minLat, maxLat, minLon, maxLon)) return TopoQueryOutcome.OutsideSampleArea
        val cap = limit.coerceIn(1, MAX_TOPO_LIMIT)
        val rows = runCatching {
            val conn = sqliteDriver.open(pack.file.absolutePath)
            try {
                val stmt = conn.prepare(
                    """
                    SELECT c.id, c.source_id, c.source_feature_id, c.elevation_ft, c.elevation_m,
                           c.is_index, c.is_depression, c.interval_ft, c.min_zoom, c.ned_resolution_m,
                           c.geom_type, c.geometry_json, c.min_lat, c.min_lon, c.max_lat, c.max_lon
                    FROM contours_rtree r
                    INNER JOIN contours c ON c.id = r.id
                    WHERE r.max_lon >= ? AND r.min_lon <= ? AND r.max_lat >= ? AND r.min_lat <= ?
                      AND c.min_zoom <= ?
                    ORDER BY c.is_index DESC, c.id ASC
                    LIMIT ?
                    """.trimIndent()
                )
                try {
                    stmt.bindDouble(1, minLon)
                    stmt.bindDouble(2, maxLon)
                    stmt.bindDouble(3, minLat)
                    stmt.bindDouble(4, maxLat)
                    stmt.bindDouble(5, maxZoom)
                    stmt.bindLong(6, (cap + 1).toLong())
                    val out = ArrayList<TopoContourRecord>()
                    while (stmt.step()) {
                        out.add(
                            TopoContourRecord(
                                id = stmt.getLong(0),
                                sourceId = stmt.getText(1),
                                sourceFeatureId = stmt.getText(2),
                                elevationFt = stmt.getDouble(3),
                                elevationM = stmt.getDouble(4),
                                isIndex = stmt.getLong(5) != 0L,
                                isDepression = stmt.getLong(6) != 0L,
                                intervalFt = stmt.getLong(7).toInt(),
                                minZoom = stmt.getDouble(8),
                                nedResolutionM = if (stmt.isNull(9)) null else stmt.getDouble(9),
                                geomType = stmt.getText(10),
                                geometryJson = stmt.getText(11),
                                minLat = stmt.getDouble(12),
                                minLon = stmt.getDouble(13),
                                maxLat = stmt.getDouble(14),
                                maxLon = stmt.getDouble(15)
                            )
                        )
                    }
                    out
                } finally {
                    stmt.close()
                }
            } finally {
                conn.close()
            }
        }.getOrDefault(emptyList())
        val wasCapped = rows.size > cap
        return TopoQueryOutcome.Contours(pack, if (wasCapped) rows.subList(0, cap) else rows, wasCapped)
    }

    fun queryBuildingsInBounds(
        pack: InstalledBuildingsPack?,
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        limit: Int = DEFAULT_BUILDINGS_LIMIT
    ): BuildingsQueryOutcome {
        if (pack == null || !pack.file.exists()) return BuildingsQueryOutcome.NoPackInstalled
        if (!pack.intersectsBounds(minLat, maxLat, minLon, maxLon)) return BuildingsQueryOutcome.OutsideSampleArea
        val cap = limit.coerceIn(1, MAX_BUILDINGS_LIMIT)
        val rows = runCatching {
            val conn = sqliteDriver.open(pack.file.absolutePath)
            try {
                val stmt = conn.prepare(
                    """
                    SELECT b.id, b.source_id, b.source_feature_id, b.parent_building_id, b.is_part, b.has_parts,
                           b.name, b.building_class, b.owner_group, b.floors, b.height_m, b.min_height_m,
                           b.height_source, b.is_estimated, b.source_date, b.geom_type, b.geometry_json,
                           b.min_lat, b.min_lon, b.max_lat, b.max_lon
                    FROM buildings_rtree r
                    INNER JOIN buildings b ON b.id = r.id
                    WHERE r.max_lon >= ? AND r.min_lon <= ? AND r.max_lat >= ? AND r.min_lat <= ?
                    ORDER BY b.is_part DESC, CASE b.height_source
                        WHEN 'measured_part_meters' THEN 0
                        WHEN 'measured_meters' THEN 1
                        WHEN 'estimated_from_floors' THEN 2
                        ELSE 3
                    END, b.id ASC
                    LIMIT ?
                    """.trimIndent()
                )
                try {
                    stmt.bindDouble(1, minLon)
                    stmt.bindDouble(2, maxLon)
                    stmt.bindDouble(3, minLat)
                    stmt.bindDouble(4, maxLat)
                    stmt.bindLong(5, (cap + 1).toLong())
                    val out = ArrayList<BuildingDetailRecord>()
                    while (stmt.step()) {
                        out.add(
                            BuildingDetailRecord(
                                id = stmt.getLong(0),
                                sourceId = stmt.getText(1),
                                sourceFeatureId = stmt.getText(2),
                                parentBuildingId = stmt.getText(3),
                                isPart = stmt.getLong(4) != 0L,
                                hasParts = stmt.getLong(5) != 0L,
                                name = stmt.getText(6),
                                buildingClass = stmt.getText(7),
                                ownerGroup = stmt.getText(8),
                                floors = if (stmt.isNull(9)) null else stmt.getLong(9).toInt(),
                                heightM = if (stmt.isNull(10)) null else stmt.getDouble(10),
                                minHeightM = stmt.getDouble(11),
                                heightSource = BuildingHeightSource.fromDbValue(stmt.getText(12)),
                                isEstimated = stmt.getLong(13) != 0L,
                                sourceDate = stmt.getText(14),
                                geomType = stmt.getText(15),
                                geometryJson = stmt.getText(16),
                                minLat = stmt.getDouble(17),
                                minLon = stmt.getDouble(18),
                                maxLat = stmt.getDouble(19),
                                maxLon = stmt.getDouble(20)
                            )
                        )
                    }
                    out
                } finally {
                    stmt.close()
                }
            } finally {
                conn.close()
            }
        }.getOrDefault(emptyList())
        val wasCapped = rows.size > cap
        return BuildingsQueryOutcome.Buildings(pack, if (wasCapped) rows.subList(0, cap) else rows, wasCapped)
    }

    private fun readValidatedTopoInternal(conn: SQLiteConnection, file: File): InstalledTopoPack? {
        if (!scalarText(conn, "PRAGMA integrity_check").equals("ok", ignoreCase = true)) return null
        val tables = readTableNames(conn)
        if (!TOPO_TABLES.all { it in tables }) return null
        val meta = readMetaMap(conn)
        if (meta["schema_name"] != TOPO_SCHEMA_NAME || meta["schema_version"] != EXPECTED_SCHEMA_VERSION) return null
        val cCount = scalarLong(conn, "SELECT COUNT(*) FROM contours") ?: return null
        val rCount = scalarLong(conn, "SELECT COUNT(*) FROM contours_rtree") ?: return null
        if (cCount == 0L || cCount != rCount) return null
        // Guard against bad ft -> m unit conversion on any row
        val badUnits = scalarLong(conn, "SELECT COUNT(*) FROM contours WHERE ABS(elevation_m - ROUND(elevation_ft * 0.3048, 2)) > 0.05") ?: return null
        if (badUnits != 0L) return null
        val idxCount = scalarLong(conn, "SELECT COUNT(*) FROM contours WHERE is_index = 1") ?: 0L
        val areas = readSampleAreas(conn)
        if (areas.isEmpty()) return null
        return InstalledTopoPack(
            packId = meta["pack_id"].orEmpty().ifBlank { file.nameWithoutExtension },
            regionId = meta["region_id"].orEmpty().lowercase(),
            file = file,
            schemaVersion = meta["schema_version"].orEmpty(),
            buildVersion = meta["build_version"].orEmpty(),
            builtAtUtc = meta["built_at_utc"].orEmpty(),
            isSample = meta["is_sample"].equals("true", ignoreCase = true),
            verticalDatum = meta["vertical_datum"].orEmpty().ifBlank { "NAVD88" },
            disclaimerEn = meta["disclaimer_en"].orEmpty(),
            disclaimerFa = meta["disclaimer_fa"].orEmpty(),
            sizeBytes = file.length(),
            contourCount = cCount.toInt(),
            indexContourCount = idxCount.toInt(),
            sampleAreas = areas,
            sources = readTopoSources(conn),
            validationSamples = readValidationSamples(conn)
        )
    }

    private fun readValidatedBuildingsInternal(conn: SQLiteConnection, file: File): InstalledBuildingsPack? {
        if (!scalarText(conn, "PRAGMA integrity_check").equals("ok", ignoreCase = true)) return null
        val tables = readTableNames(conn)
        if (!BUILDINGS_TABLES.all { it in tables }) return null
        val meta = readMetaMap(conn)
        if (meta["schema_name"] != BUILDINGS_SCHEMA_NAME || meta["schema_version"] != EXPECTED_SCHEMA_VERSION) return null
        val bCount = scalarLong(conn, "SELECT COUNT(*) FROM buildings") ?: return null
        val rCount = scalarLong(conn, "SELECT COUNT(*) FROM buildings_rtree") ?: return null
        if (bCount == 0L || bCount != rCount) return null
        // Never allow missing height to carry fabricated non-null height_m
        val badMissing = scalarLong(conn, "SELECT COUNT(*) FROM buildings WHERE height_source='missing' AND height_m IS NOT NULL") ?: return null
        if (badMissing != 0L) return null
        val measured = scalarLong(conn, "SELECT COUNT(*) FROM buildings WHERE height_source IN ('measured_meters','measured_part_meters')") ?: 0L
        val estimated = scalarLong(conn, "SELECT COUNT(*) FROM buildings WHERE height_source='estimated_from_floors'") ?: 0L
        val missing = scalarLong(conn, "SELECT COUNT(*) FROM buildings WHERE height_source='missing'") ?: 0L
        val areas = readSampleAreas(conn)
        if (areas.isEmpty()) return null
        return InstalledBuildingsPack(
            packId = meta["pack_id"].orEmpty().ifBlank { file.nameWithoutExtension },
            regionId = meta["region_id"].orEmpty().lowercase(),
            file = file,
            schemaVersion = meta["schema_version"].orEmpty(),
            buildVersion = meta["build_version"].orEmpty(),
            builtAtUtc = meta["built_at_utc"].orEmpty(),
            isSample = meta["is_sample"].equals("true", ignoreCase = true),
            disclaimerEn = meta["disclaimer_en"].orEmpty(),
            disclaimerFa = meta["disclaimer_fa"].orEmpty(),
            sizeBytes = file.length(),
            buildingCount = bCount.toInt(),
            measuredCount = measured.toInt(),
            estimatedCount = estimated.toInt(),
            missingCount = missing.toInt(),
            sampleAreas = areas,
            sources = readBuildingsSources(conn)
        )
    }

    private fun readSampleAreas(conn: SQLiteConnection): List<DetailSampleArea> =
        conn.prepare("SELECT zone_id, label_en, label_fa, min_lon, min_lat, max_lon, max_lat FROM sample_areas ORDER BY zone_id").use { s ->
            buildList {
                while (s.step()) add(DetailSampleArea(s.getText(0), s.getText(1), s.getText(2), s.getDouble(3), s.getDouble(4), s.getDouble(5), s.getDouble(6)))
            }
        }

    private fun readTopoSources(conn: SQLiteConnection): List<TopoSourceInfo> =
        conn.prepare("SELECT source_id, agency, service_url, layer_id, license, attribution, vertical_datum, native_units, native_resolution, source_date, retrieved_at_utc, records_accepted FROM sources ORDER BY source_id").use { s ->
            buildList {
                while (s.step()) add(TopoSourceInfo(s.getText(0), s.getText(1), s.getText(2), if (s.isNull(3)) null else s.getLong(3).toInt(), s.getText(4), s.getText(5), s.getText(6), s.getText(7), s.getText(8), s.getText(9), s.getText(10), s.getLong(11).toInt()))
            }
        }

    private fun readValidationSamples(conn: SQLiteConnection): List<TopoValidationSample> =
        conn.prepare("SELECT sample_id, label, lat, lon, epqs_elev_ft, epqs_elev_m, nearest_contour_ft, abs_diff_ft, epqs_acq_date, within_interval FROM validation_samples ORDER BY sample_id").use { s ->
            buildList {
                while (s.step()) add(TopoValidationSample(s.getText(0), s.getText(1), s.getDouble(2), s.getDouble(3), s.getDouble(4), s.getDouble(5), if (s.isNull(6)) null else s.getDouble(6), if (s.isNull(7)) null else s.getDouble(7), s.getText(8), s.getLong(9) != 0L))
            }
        }

    private fun readBuildingsSources(conn: SQLiteConnection): List<BuildingsSourceInfo> =
        conn.prepare("SELECT source_id, provider, service_url, release_version, license, attribution, retrieved_at_utc, records_accepted, notes FROM sources ORDER BY source_id").use { s ->
            buildList {
                while (s.step()) add(BuildingsSourceInfo(s.getText(0), s.getText(1), s.getText(2), s.getText(3), s.getText(4), s.getText(5), s.getText(6), s.getLong(7).toInt(), s.getText(8)))
            }
        }

    private fun readTableNames(conn: SQLiteConnection): Set<String> =
        conn.prepare("SELECT name FROM sqlite_master WHERE type='table'").use { s ->
            buildSet { while (s.step()) add(s.getText(0).lowercase()) }
        }

    private fun readMetaMap(conn: SQLiteConnection): Map<String, String> =
        conn.prepare("SELECT key, value FROM meta").use { s ->
            buildMap { while (s.step()) put(s.getText(0), s.getText(1)) }
        }

    private fun scalarText(conn: SQLiteConnection, sql: String): String? =
        conn.prepare(sql).use { s -> if (s.step() && !s.isNull(0)) s.getText(0) else null }

    private fun scalarLong(conn: SQLiteConnection, sql: String): Long? =
        conn.prepare(sql).use { s -> if (s.step() && !s.isNull(0)) s.getLong(0) else null }

    companion object {
        const val TOPO_SCHEMA_NAME = "rahyab_topo_pilot_v1"
        const val BUILDINGS_SCHEMA_NAME = "rahyab_buildings_pilot_v1"
        const val EXPECTED_SCHEMA_VERSION = "1"
        const val DEFAULT_TOPO_LIMIT = 450
        const val MAX_TOPO_LIMIT = 900
        const val DEFAULT_BUILDINGS_LIMIT = 900
        const val MAX_BUILDINGS_LIMIT = 1800
        private val TOPO_TABLES = setOf("meta", "sources", "sample_areas", "contours", "contours_rtree", "validation_samples")
        private val BUILDINGS_TABLES = setOf("meta", "sources", "sample_areas", "buildings", "buildings_rtree")

        fun feetToMeters(feet: Double): Double = Math.round(feet * 0.3048 * 100.0) / 100.0
        fun isExactFeetToMetersMatch(feet: Double, meters: Double): Boolean = abs(meters - feetToMeters(feet)) <= 0.05
    }
}

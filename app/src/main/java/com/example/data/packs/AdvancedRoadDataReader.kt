package com.example.data.packs

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class ValidatedAdvancedRoadDbMeta(
    val regionId: String,
    val schemaVersion: String,
    val buildVersion: String,
    val builtAtUtc: String,
    val counts: AdvancedRoadCounts,
    val datasets: List<AdvancedRoadDatasetInfo>
)

/**
 * Safe read-only SQLite + R*Tree spatial reader for optional `<region>_advanced_roads.db` packs.
 * Uses [BundledSQLiteDriver] across Android and JVM tests. Silently no-ops if packs are absent,
 * corrupt, or incompatible.
 */
class AdvancedRoadDataReader(
    private val packProvider: (() -> List<InstalledAdvancedRoadPack>)? = null,
    private val sqliteDriver: SQLiteDriver = BundledSQLiteDriver()
) {
    private val validationCache = ConcurrentHashMap<String, Pair<Long, Boolean>>()

    fun clearCaches() {
        validationCache.clear()
    }

    fun hasAnyValidPack(): Boolean = activeFiles().any { isSchemaSupported(it) }

    fun isSchemaSupported(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() < 1024L) return false
        val path = file.absolutePath
        val mtime = file.lastModified()
        validationCache[path]?.let { (cachedMtime, ok) ->
            if (cachedMtime == mtime) return ok
        }
        val ok = validatePackFile(file) != null
        validationCache[path] = mtime to ok
        return ok
    }

    fun validatePackFile(file: File): ValidatedAdvancedRoadDbMeta? {
        if (!file.exists() || !file.isFile || file.length() < 1024L) return null
        return runCatching {
            val conn = sqliteDriver.open(file.absolutePath)
            try {
                if (!checkIntegrity(conn)) return@runCatching null
                val tables = readTableNames(conn)
                if (!REQUIRED_TABLES.all { it in tables }) return@runCatching null

                val meta = readMetaMap(conn)
                if (meta["pack_format"] != AdvancedRoadManifestParser.PACK_FORMAT_V1) return@runCatching null
                val schemaVer = meta["schema_version"].orEmpty().trim()
                if (schemaVer !in SUPPORTED_SCHEMA_VERSIONS) return@runCatching null
                val regionId = meta["region_id"].orEmpty().trim().lowercase()
                if (regionId.isEmpty()) return@runCatching null

                val counts = AdvancedRoadCounts(
                    roadSegments = countRows(conn, "road_segments"),
                    trafficSignals = countRows(conn, "traffic_signals"),
                    highwayExits = countRows(conn, "highway_exits"),
                    roadRestrictions = countRows(conn, "road_restrictions")
                )
                val rtreeSeg = countRows(conn, "road_segments_rtree")
                val rtreeSig = countRows(conn, "traffic_signals_rtree")
                if (rtreeSeg != counts.roadSegments || rtreeSig != counts.trafficSignals) {
                    return@runCatching null
                }

                val datasets = readDatasets(conn)
                ValidatedAdvancedRoadDbMeta(
                    regionId = regionId,
                    schemaVersion = schemaVer,
                    buildVersion = meta["build_version"].orEmpty(),
                    builtAtUtc = meta["built_at_utc"].orEmpty(),
                    counts = counts,
                    datasets = datasets
                )
            } finally {
                conn.close()
            }
        }.getOrNull()
    }

    fun queryTrafficSignalsInBounds(
        minLat: Double, maxLat: Double, minLon: Double, maxLon: Double,
        limitPerPack: Int = 2000, files: List<File> = activeFiles()
    ): List<AdvancedRoadSignalRecord> = queryBounds(
        files = files,
        sql = """
            SELECT s.id, s.dataset_id, COALESCE(s.source_pub_date, ''), s.lat, s.lon,
                   s.location_desc, s.road_identifier, s.signal_type, s.control_type,
                   s.travel_direction, s.direction_deg, s.is_ramp_terminal,
                   s.is_verified_active, s.confidence
            FROM traffic_signals s JOIN traffic_signals_rtree r ON r.id = s.id
            WHERE s.is_verified_active = 1 AND r.min_lon <= ? AND r.max_lon >= ? AND r.min_lat <= ? AND r.max_lat >= ?
            LIMIT ?
        """.trimIndent(),
        minLat = minLat, maxLat = maxLat, minLon = minLon, maxLon = maxLon, limitPerPack = limitPerPack
    ) { stmt ->
        AdvancedRoadSignalRecord(
            id = stmt.getLong(0), datasetId = stmt.getText(1), sourcePubDate = stmt.getText(2),
            lat = stmt.getDouble(3), lon = stmt.getDouble(4), locationDesc = stmt.textOrNull(5),
            roadIdentifier = stmt.textOrNull(6), signalType = stmt.textOrNull(7), controlType = stmt.textOrNull(8),
            travelDirection = stmt.textOrNull(9), directionDeg = stmt.doubleOrNull(10),
            isRampTerminal = stmt.getLong(11) != 0L, isVerifiedActive = stmt.getLong(12) != 0L,
            confidence = stmt.getDouble(13)
        )
    }

    fun queryRoadSegmentsNear(
        lat: Double, lon: Double, padDeg: Double = 0.00045, limitPerPack: Int = 64, files: List<File> = activeFiles()
    ): List<AdvancedRoadSegmentRecord> = queryRoadSegmentsInBounds(
        lat - padDeg, lat + padDeg, lon - padDeg, lon + padDeg, limitPerPack, files
    )

    fun queryRoadSegmentsInBounds(
        minLat: Double, maxLat: Double, minLon: Double, maxLon: Double,
        limitPerPack: Int = 3000, files: List<File> = activeFiles()
    ): List<AdvancedRoadSegmentRecord> = queryBounds(
        files = files,
        sql = """
            SELECT s.id, s.dataset_id, COALESCE(s.source_pub_date, ''), s.road_name, s.route_ref,
                   s.road_identifier, s.functional_class, s.highway_type, s.is_ramp, s.oneway,
                   s.travel_direction, s.bearing_deg, s.z_level_start, s.z_level_end,
                   s.speed_limit_mph, s.through_lanes, s.turn_lanes, s.polyline,
                   s.min_lat, s.min_lon, s.max_lat, s.max_lon, s.confidence
            FROM road_segments s JOIN road_segments_rtree r ON r.id = s.id
            WHERE r.min_lon <= ? AND r.max_lon >= ? AND r.min_lat <= ? AND r.max_lat >= ?
            LIMIT ?
        """.trimIndent(),
        minLat = minLat, maxLat = maxLat, minLon = minLon, maxLon = maxLon, limitPerPack = limitPerPack,
        mapper = ::readSegment
    )

    fun queryExitsInBounds(
        minLat: Double, maxLat: Double, minLon: Double, maxLon: Double,
        limitPerPack: Int = 500, files: List<File> = activeFiles()
    ): List<AdvancedRoadExitRecord> = queryBounds(
        files = files,
        sql = """
            SELECT e.id, e.dataset_id, COALESCE(e.source_pub_date, ''), e.lat, e.lon,
                   e.road_identifier, e.highway_name, e.highway_number, e.exit_number,
                   e.connection_name, e.ramp_type, e.milepoint, e.travel_direction,
                   e.bearing_deg, e.confidence
            FROM highway_exits e JOIN highway_exits_rtree r ON r.id = e.id
            WHERE r.min_lon <= ? AND r.max_lon >= ? AND r.min_lat <= ? AND r.max_lat >= ?
            LIMIT ?
        """.trimIndent(),
        minLat = minLat, maxLat = maxLat, minLon = minLon, maxLon = maxLon, limitPerPack = limitPerPack
    ) { stmt ->
        AdvancedRoadExitRecord(
            id = stmt.getLong(0), datasetId = stmt.getText(1), sourcePubDate = stmt.getText(2),
            lat = stmt.getDouble(3), lon = stmt.getDouble(4), roadIdentifier = stmt.textOrNull(5),
            highwayName = stmt.textOrNull(6), highwayNumber = stmt.textOrNull(7), exitNumber = stmt.textOrNull(8),
            connectionName = stmt.textOrNull(9), rampType = stmt.textOrNull(10), milepoint = stmt.doubleOrNull(11),
            travelDirection = stmt.textOrNull(12), bearingDeg = stmt.doubleOrNull(13), confidence = stmt.getDouble(14)
        )
    }

    fun queryRestrictionsInBounds(
        minLat: Double, maxLat: Double, minLon: Double, maxLon: Double,
        limitPerPack: Int = 250, files: List<File> = activeFiles()
    ): List<AdvancedRoadRestrictionRecord> = queryBounds(
        files = files,
        sql = """
            SELECT t.id, t.dataset_id, t.lat, t.lon, t.road_identifier, t.category,
                   t.max_height_meters, t.max_weight_tons, t.max_width_meters,
                   t.is_one_lane, t.description, t.confidence
            FROM road_restrictions t JOIN road_restrictions_rtree r ON r.id = t.id
            WHERE r.min_lon <= ? AND r.max_lon >= ? AND r.min_lat <= ? AND r.max_lat >= ?
            LIMIT ?
        """.trimIndent(),
        minLat = minLat, maxLat = maxLat, minLon = minLon, maxLon = maxLon, limitPerPack = limitPerPack
    ) { stmt ->
        AdvancedRoadRestrictionRecord(
            id = stmt.getLong(0), datasetId = stmt.getText(1), lat = stmt.getDouble(2), lon = stmt.getDouble(3),
            roadIdentifier = stmt.textOrNull(4), category = stmt.textOrNull(5),
            maxHeightMeters = stmt.doubleOrNull(6), maxWeightTons = stmt.doubleOrNull(7),
            maxWidthMeters = stmt.doubleOrNull(8), isOneLane = stmt.getLong(9) != 0L,
            description = stmt.textOrNull(10), confidence = stmt.getDouble(11)
        )
    }

    private inline fun <T> queryBounds(
        files: List<File>, sql: String,
        minLat: Double, maxLat: Double, minLon: Double, maxLon: Double, limitPerPack: Int,
        mapper: (SQLiteStatement) -> T
    ): List<T> {
        if (files.isEmpty()) return emptyList()
        val out = mutableListOf<T>()
        for (file in files) {
            if (!isSchemaSupported(file)) continue
            runCatching {
                val conn = sqliteDriver.open(file.absolutePath)
                try {
                    val stmt = conn.prepare(sql)
                    try {
                        stmt.bindDouble(1, maxLon)
                        stmt.bindDouble(2, minLon)
                        stmt.bindDouble(3, maxLat)
                        stmt.bindDouble(4, minLat)
                        stmt.bindLong(5, limitPerPack.toLong())
                        while (stmt.step()) out.add(mapper(stmt))
                    } finally {
                        stmt.close()
                    }
                } finally {
                    conn.close()
                }
            }
        }
        return out
    }

    private fun activeFiles(): List<File> =
        packProvider?.invoke().orEmpty().map { it.file }.filter { it.exists() && it.isFile }

    private fun checkIntegrity(conn: SQLiteConnection): Boolean {
        val stmt = conn.prepare("PRAGMA quick_check(1)")
        return try { stmt.step() && stmt.getText(0).equals("ok", ignoreCase = true) } finally { stmt.close() }
    }

    private fun readTableNames(conn: SQLiteConnection): Set<String> {
        val out = HashSet<String>()
        val stmt = conn.prepare("SELECT name FROM sqlite_master WHERE type IN ('table','virtual table')")
        try { while (stmt.step()) out.add(stmt.getText(0)) } finally { stmt.close() }
        return out
    }

    private fun readMetaMap(conn: SQLiteConnection): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val stmt = conn.prepare("SELECT key, value FROM meta")
        try { while (stmt.step()) out[stmt.getText(0)] = stmt.getText(1) } finally { stmt.close() }
        return out
    }

    private fun countRows(conn: SQLiteConnection, table: String): Int {
        val stmt = conn.prepare("SELECT COUNT(*) FROM $table")
        return try { if (stmt.step()) stmt.getLong(0).toInt() else 0 } finally { stmt.close() }
    }

    private fun readDatasets(conn: SQLiteConnection): List<AdvancedRoadDatasetInfo> {
        val out = mutableListOf<AdvancedRoadDatasetInfo>()
        val stmt = conn.prepare(
            """
            SELECT dataset_id, source_agency, dataset_name, COALESCE(source_pub_date, ''),
                   license, attribution, records_downloaded, records_accepted, records_rejected
            FROM datasets ORDER BY dataset_id
            """.trimIndent()
        )
        try {
            while (stmt.step()) {
                out.add(
                    AdvancedRoadDatasetInfo(
                        datasetId = stmt.getText(0),
                        sourceAgency = stmt.getText(1),
                        datasetName = stmt.getText(2),
                        sourcePubDate = stmt.getText(3),
                        license = stmt.getText(4),
                        attribution = stmt.getText(5),
                        recordsDownloaded = stmt.getLong(6).toInt(),
                        recordsAccepted = stmt.getLong(7).toInt(),
                        recordsRejected = stmt.getLong(8).toInt()
                    )
                )
            }
        } finally {
            stmt.close()
        }
        return out
    }

    private fun readSegment(stmt: SQLiteStatement): AdvancedRoadSegmentRecord = AdvancedRoadSegmentRecord(
        id = stmt.getLong(0),
        datasetId = stmt.getText(1),
        sourcePubDate = stmt.getText(2),
        roadName = stmt.textOrNull(3),
        routeRef = stmt.textOrNull(4),
        roadIdentifier = stmt.textOrNull(5),
        functionalClass = stmt.textOrNull(6),
        highwayType = stmt.textOrNull(7),
        isRamp = stmt.getLong(8) != 0L,
        oneway = stmt.textOrNull(9),
        travelDirection = stmt.textOrNull(10),
        bearingDeg = stmt.doubleOrNull(11),
        zLevelStart = stmt.intOrNull(12),
        zLevelEnd = stmt.intOrNull(13),
        speedLimitMph = stmt.intOrNull(14),
        throughLanes = stmt.intOrNull(15),
        turnLanes = stmt.textOrNull(16),
        polyline = stmt.getText(17),
        minLat = stmt.getDouble(18),
        minLon = stmt.getDouble(19),
        maxLat = stmt.getDouble(20),
        maxLon = stmt.getDouble(21),
        confidence = stmt.getDouble(22)
    )

    private fun SQLiteStatement.textOrNull(i: Int): String? =
        if (isNull(i)) null else getText(i).trim().takeIf { it.isNotEmpty() }

    private fun SQLiteStatement.intOrNull(i: Int): Int? =
        if (isNull(i)) null else getLong(i).toInt()

    private fun SQLiteStatement.doubleOrNull(i: Int): Double? =
        if (isNull(i)) null else getDouble(i)

    companion object {
        val SUPPORTED_SCHEMA_VERSIONS: Set<String> = setOf("1")
        val REQUIRED_TABLES: Set<String> = setOf(
            "meta", "datasets",
            "road_segments", "road_segments_rtree",
            "traffic_signals", "traffic_signals_rtree",
            "highway_exits", "highway_exits_rtree",
            "road_restrictions", "road_restrictions_rtree"
        )
    }
}

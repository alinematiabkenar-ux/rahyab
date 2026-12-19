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
    private val tableCache = ConcurrentHashMap<String, Pair<Long, Set<String>>>()
    private val exitColsCache = ConcurrentHashMap<String, Pair<Long, Set<String>>>()
    private val regionIdCache = ConcurrentHashMap<String, Pair<Long, String>>()

    fun clearCaches() {
        validationCache.clear()
        tableCache.clear()
        exitColsCache.clear()
        regionIdCache.clear()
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

    private fun hasOptionalTable(file: File, tableName: String): Boolean {
        val path = file.absolutePath
        val mtime = file.lastModified()
        val cached = tableCache[path]
        if (cached != null && cached.first == mtime) return tableName in cached.second
        val tables = runCatching {
            val conn = sqliteDriver.open(path)
            try { readTableNames(conn) } finally { conn.close() }
        }.getOrDefault(emptySet())
        tableCache[path] = mtime to tables
        return tableName in tables
    }

    private fun readExitColumns(file: File): Set<String> {
        val path = file.absolutePath
        val mtime = file.lastModified()
        exitColsCache[path]?.let { (cachedMtime, cols) ->
            if (cachedMtime == mtime) return cols
        }
        val cols = runCatching {
            val conn = sqliteDriver.open(path)
            try {
                val out = HashSet<String>()
                val stmt = conn.prepare("PRAGMA table_info(highway_exits)")
                try { while (stmt.step()) out.add(stmt.getText(1).lowercase()) } finally { stmt.close() }
                out
            } finally { conn.close() }
        }.getOrDefault(emptySet())
        exitColsCache[path] = mtime to cols
        return cols
    }

    private fun regionIdForFile(file: File): String {
        val path = file.absolutePath
        val mtime = file.lastModified()
        regionIdCache[path]?.let { (cachedMtime, rid) ->
            if (cachedMtime == mtime) return rid
        }
        val rid = runCatching {
            val conn = sqliteDriver.open(path)
            try { readMetaMap(conn)["region_id"].orEmpty().trim().lowercase() } finally { conn.close() }
        }.getOrDefault("").ifBlank { file.nameWithoutExtension.lowercase() }
        regionIdCache[path] = mtime to rid
        return rid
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

                regionIdCache[file.absolutePath] = file.lastModified() to regionId
                ValidatedAdvancedRoadDbMeta(
                    regionId = regionId,
                    schemaVersion = schemaVer,
                    buildVersion = meta["build_version"].orEmpty(),
                    builtAtUtc = meta["built_at_utc"].orEmpty(),
                    counts = counts,
                    datasets = readDatasets(conn)
                )
            } finally {
                conn.close()
            }
        }.getOrNull()
    }

    fun querySpeedSegmentsInBoundsPaged(
        minLat: Double, maxLat: Double, minLon: Double, maxLon: Double,
        pageSize: Int = AdvancedRoadPagedQueries.DEFAULT_PAGE_SIZE,
        maxRowsPerPack: Int = AdvancedRoadPagedQueries.DEFAULT_MAX_ROWS_PER_TILE,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        files: List<File> = activeFiles()
    ): PagedQueryResult<AdvancedRoadSegmentRecord> =
        AdvancedRoadPagedQueries.querySpeedSegmentsInBoundsPaged(
            sqliteDriver, files.filter(::isSchemaSupported), ::regionIdForFile,
            minLat, maxLat, minLon, maxLon, pageSize, maxRowsPerPack, isCancelled
        )

    fun queryTrafficSignalsInBoundsPaged(
        minLat: Double, maxLat: Double, minLon: Double, maxLon: Double,
        pageSize: Int = AdvancedRoadPagedQueries.DEFAULT_PAGE_SIZE,
        maxRowsPerPack: Int = AdvancedRoadPagedQueries.DEFAULT_MAX_ROWS_PER_TILE,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        files: List<File> = activeFiles()
    ): PagedQueryResult<AdvancedRoadSignalRecord> =
        AdvancedRoadPagedQueries.queryTrafficSignalsInBoundsPaged(
            sqliteDriver, files.filter(::isSchemaSupported), ::regionIdForFile,
            minLat, maxLat, minLon, maxLon, pageSize, maxRowsPerPack, isCancelled
        )

    fun queryTrafficSignalsInBounds(
        minLat: Double, maxLat: Double, minLon: Double, maxLon: Double,
        limitPerPack: Int = 2000, files: List<File> = activeFiles()
    ): List<AdvancedRoadSignalRecord> = queryTrafficSignalsInBoundsPaged(
        minLat, maxLat, minLon, maxLon,
        pageSize = limitPerPack.coerceIn(100, AdvancedRoadPagedQueries.DEFAULT_PAGE_SIZE),
        files = files
    ).items

    fun queryRoadSegmentsNear(
        lat: Double, lon: Double, padDeg: Double = 0.00045, limitPerPack: Int = 64, files: List<File> = activeFiles()
    ): List<AdvancedRoadSegmentRecord> = queryRoadSegmentsInBounds(
        lat - padDeg, lat + padDeg, lon - padDeg, lon + padDeg, limitPerPack, files
    )

    fun queryRoadSegmentsInBounds(
        minLat: Double, maxLat: Double, minLon: Double, maxLon: Double,
        limitPerPack: Int = 3000, files: List<File> = activeFiles()
    ): List<AdvancedRoadSegmentRecord> = AdvancedRoadPagedQueries.queryRoadSegmentsInBoundsPaged(
        sqliteDriver, files.filter(::isSchemaSupported), ::regionIdForFile,
        minLat, maxLat, minLon, maxLon,
        pageSize = limitPerPack.coerceIn(100, AdvancedRoadPagedQueries.DEFAULT_PAGE_SIZE)
    ).items

    fun queryExitsInBounds(
        minLat: Double, maxLat: Double, minLon: Double, maxLon: Double,
        limitPerPack: Int = 500, files: List<File> = activeFiles()
    ): List<AdvancedRoadExitRecord> = AdvancedRoadPagedQueries.queryExitsInBoundsPaged(
        sqliteDriver, files.filter(::isSchemaSupported), ::readExitColumns, ::regionIdForFile,
        minLat, maxLat, minLon, maxLon,
        pageSize = limitPerPack.coerceIn(64, AdvancedRoadPagedQueries.DEFAULT_PAGE_SIZE)
    ).items

    fun queryOsmLaneWaysNear(
        lat: Double, lon: Double, padDeg: Double = 0.0008, limitPerPack: Int = 64, files: List<File> = activeFiles()
    ): List<AdvancedOsmLaneWayRecord> = queryOsmLaneWaysInBounds(
        lat - padDeg, lat + padDeg, lon - padDeg, lon + padDeg, limitPerPack, files
    )

    fun queryOsmLaneWaysInBounds(
        minLat: Double, maxLat: Double, minLon: Double, maxLon: Double,
        limitPerPack: Int = 250, files: List<File> = activeFiles()
    ): List<AdvancedOsmLaneWayRecord> {
        val eligible = files.filter {
            isSchemaSupported(it) && hasOptionalTable(it, "osm_lane_ways") && hasOptionalTable(it, "osm_lane_ways_rtree")
        }
        return AdvancedRoadPagedQueries.queryOsmLaneWaysInBoundsPaged(
            sqliteDriver, eligible, ::regionIdForFile,
            minLat, maxLat, minLon, maxLon,
            pageSize = limitPerPack.coerceIn(64, AdvancedRoadPagedQueries.DEFAULT_PAGE_SIZE)
        ).items
    }

    fun queryOsmExitNodesInBounds(
        minLat: Double, maxLat: Double, minLon: Double, maxLon: Double,
        limitPerPack: Int = 64, files: List<File> = activeFiles()
    ): List<AdvancedOsmExitNodeRecord> {
        val eligible = files.filter {
            isSchemaSupported(it) && hasOptionalTable(it, "osm_exit_nodes") && hasOptionalTable(it, "osm_exit_nodes_rtree")
        }
        return AdvancedRoadPagedQueries.queryOsmExitNodesInBoundsPaged(
            sqliteDriver, eligible, ::regionIdForFile,
            minLat, maxLat, minLon, maxLon,
            pageSize = limitPerPack.coerceIn(64, AdvancedRoadPagedQueries.DEFAULT_PAGE_SIZE)
        ).items
    }

    fun queryRestrictionsInBounds(
        minLat: Double, maxLat: Double, minLon: Double, maxLon: Double,
        limitPerPack: Int = 250, files: List<File> = activeFiles()
    ): List<AdvancedRoadRestrictionRecord> = AdvancedRoadPagedQueries.queryRestrictionsInBoundsPaged(
        sqliteDriver, files.filter(::isSchemaSupported),
        minLat, maxLat, minLon, maxLon,
        pageSize = limitPerPack.coerceIn(64, AdvancedRoadPagedQueries.DEFAULT_PAGE_SIZE)
    ).items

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

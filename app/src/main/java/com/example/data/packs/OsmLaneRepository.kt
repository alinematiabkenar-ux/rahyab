package com.example.data.packs

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.example.data.search.OfflinePlaceSearchEngine
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.cos

data class OsmLaneWayRecord(
    val wayId: Long,
    val highway: String? = null,
    val ref: String? = null,
    val name: String? = null,
    val oneway: String? = null,
    val lanes: Int? = null,
    val lanesFwd: Int? = null,
    val lanesBwd: Int? = null,
    val turnLanes: String? = null,
    val turnLanesFwd: String? = null,
    val turnLanesBwd: String? = null,
    val destinationLanes: String? = null,
    val restrictedLanes: String? = null,
    val changeLanes: String? = null,
    val firstLat: Double? = null,
    val firstLon: Double? = null,
    val lastLat: Double? = null,
    val lastLon: Double? = null
)

data class OsmExitNodeRecord(
    val nodeId: Long,
    val lat: Double,
    val lon: Double,
    val ref: String? = null,
    val name: String? = null,
    val exitTo: String? = null,
    val destination: String? = null,
    val destinationRef: String? = null
) {
    val hasUsefulInfo: Boolean
        get() = !ref.isNullOrBlank() ||
            !name.isNullOrBlank() ||
            !exitTo.isNullOrBlank() ||
            !destination.isNullOrBlank() ||
            !destinationRef.isNullOrBlank()
}

data class RouteOsmLaneData(
    val routeId: String,
    val waysById: Map<Long, OsmLaneWayRecord> = emptyMap(),
    val exitNodesByManeuverIndex: Map<Int, OsmExitNodeRecord> = emptyMap(),
    val extrasSchemaVersion: String? = null,
    val exitCandidatesByManeuverIndex: Map<Int, List<OsmExitNodeRecord>> = emptyMap()
)

/**
 * A1: Read-only repository for OSM `osm_lane_ways` and `osm_exit_nodes` stored in schema v3
 * `<state>_extras.db` files. Batch-loads a route's way IDs and exit nodes once, caches per
 * `route.id`, and tolerates older v1/v2 extras DBs missing these tables without throwing.
 */
class OsmLaneRepository(
    private val packManager: StatePackManager? = null,
    private val sqliteDriver: SQLiteDriver = BundledSQLiteDriver()
) {
    private val routeCache = ConcurrentHashMap<String, RouteOsmLaneData>()

    fun clearCaches() {
        routeCache.clear()
    }

    fun getCachedForRoute(routeId: String): RouteOsmLaneData? = routeCache[routeId]

    fun loadForRoute(
        route: OfflineRoute,
        files: List<Pair<String, File>> = packManager?.getInstalledExtrasDatabases().orEmpty(),
        exitRadiusMeters: Double = DEFAULT_EXIT_RADIUS_METERS
    ): RouteOsmLaneData {
        routeCache[route.id]?.let { return it }

        val wayIds = route.edgeWayIdsByShapeIndex.values.filter { it > 0L }.distinct()
        val waysById = if (wayIds.isNotEmpty() && files.isNotEmpty()) {
            queryWaysByIds(wayIds, files)
        } else {
            emptyMap()
        }

        val exitNodesByManeuver = LinkedHashMap<Int, OsmExitNodeRecord>()
        val exitCandidatesByManeuver = LinkedHashMap<Int, List<OsmExitNodeRecord>>()
        if (files.isNotEmpty()) {
            for (m in route.maneuvers) {
                if (!isExitOrForkManeuver(m.type)) continue
                val candidates = queryExitNodesNear(
                    lat = m.lat,
                    lon = m.lon,
                    radiusMeters = exitRadiusMeters,
                    files = files
                )
                if (candidates.isNotEmpty()) {
                    exitCandidatesByManeuver[m.index] = candidates
                    exitNodesByManeuver[m.index] = candidates.first()
                }
            }
        }

        val data = RouteOsmLaneData(
            routeId = route.id,
            waysById = waysById,
            exitNodesByManeuverIndex = exitNodesByManeuver,
            extrasSchemaVersion = readExtrasSchemaVersion(files),
            exitCandidatesByManeuverIndex = exitCandidatesByManeuver
        )
        if (routeCache.size >= MAX_CACHED_ROUTES) {
            routeCache.clear()
        }
        routeCache[route.id] = data
        return data
    }

    fun queryWaysByIds(
        wayIds: Collection<Long>,
        files: List<Pair<String, File>> = packManager?.getInstalledExtrasDatabases().orEmpty()
    ): Map<Long, OsmLaneWayRecord> {
        val uniqueIds = wayIds.filter { it > 0L }.distinct()
        if (uniqueIds.isEmpty() || files.isEmpty()) return emptyMap()
        val out = LinkedHashMap<Long, OsmLaneWayRecord>(uniqueIds.size)

        for ((_, file) in files) {
            if (!isReadableDbFile(file)) continue
            runCatching {
                val conn = sqliteDriver.open(file.absolutePath)
                try {
                    if (!hasTable(conn, TABLE_OSM_LANE_WAYS)) return@runCatching
                    for (chunk in uniqueIds.chunked(WAY_ID_BATCH_SIZE)) {
                        val remaining = chunk.filter { it !in out }
                        if (remaining.isEmpty()) continue
                        val placeholders = remaining.joinToString(",") { "?" }
                        val sql = """
                            SELECT way_id, highway, ref, name, oneway,
                                   lanes, lanes_fwd, lanes_bwd,
                                   turn_lanes, turn_lanes_fwd, turn_lanes_bwd,
                                   destination_lanes, restricted_lanes, change_lanes,
                                   first_lat, first_lon, last_lat, last_lon
                            FROM $TABLE_OSM_LANE_WAYS
                            WHERE way_id IN ($placeholders)
                        """.trimIndent()
                        val stmt = conn.prepare(sql)
                        try {
                            remaining.forEachIndexed { idx, id -> stmt.bindLong(idx + 1, id) }
                            while (stmt.step()) {
                                val rec = readWayRecord(stmt)
                                out[rec.wayId] = rec
                            }
                        } finally {
                            stmt.close()
                        }
                    }
                } finally {
                    conn.close()
                }
            }
        }
        return out
    }

    fun queryExitNodesNear(
        lat: Double,
        lon: Double,
        radiusMeters: Double = DEFAULT_EXIT_RADIUS_METERS,
        files: List<Pair<String, File>> = packManager?.getInstalledExtrasDatabases().orEmpty()
    ): List<OsmExitNodeRecord> {
        if (files.isEmpty() || radiusMeters <= 0.0) return emptyList()
        val latPad = radiusMeters / com.example.navigation.GeoMath.metersPerDegreeLat(lat)
        val lonPad = radiusMeters / com.example.navigation.GeoMath.metersPerDegreeLon(lat)
        val minLat = lat - latPad
        val maxLat = lat + latPad
        val minLon = lon - lonPad
        val maxLon = lon + lonPad

        val byId = LinkedHashMap<Long, Pair<OsmExitNodeRecord, Double>>()
        for ((_, file) in files) {
            if (!isReadableDbFile(file)) continue
            runCatching {
                val conn = sqliteDriver.open(file.absolutePath)
                try {
                    if (!hasTable(conn, TABLE_OSM_EXIT_NODES)) return@runCatching
                    val stmt = conn.prepare(
                        """
                        SELECT node_id, lat, lon, ref, name, exit_to, destination, destination_ref
                        FROM $TABLE_OSM_EXIT_NODES
                        WHERE lat >= ? AND lat <= ? AND lon >= ? AND lon <= ?
                        LIMIT 64
                        """.trimIndent()
                    )
                    try {
                        stmt.bindDouble(1, minLat)
                        stmt.bindDouble(2, maxLat)
                        stmt.bindDouble(3, minLon)
                        stmt.bindDouble(4, maxLon)
                        while (stmt.step()) {
                            val rec = OsmExitNodeRecord(
                                nodeId = stmt.getLong(0),
                                lat = stmt.getDouble(1),
                                lon = stmt.getDouble(2),
                                ref = stmt.textOrNull(3),
                                name = stmt.textOrNull(4),
                                exitTo = stmt.textOrNull(5),
                                destination = stmt.textOrNull(6),
                                destinationRef = stmt.textOrNull(7)
                            )
                            val dist = com.example.navigation.GeoMath.haversineMeters(lat, lon, rec.lat, rec.lon)
                            if (dist <= radiusMeters) {
                                val prev = byId[rec.nodeId]
                                if (prev == null || dist < prev.second) {
                                    byId[rec.nodeId] = rec to dist
                                }
                            }
                        }
                    } finally {
                        stmt.close()
                    }
                } finally {
                    conn.close()
                }
            }
        }
        return byId.values.sortedBy { it.second }.map { it.first }
    }

    fun findNearestExitNode(
        lat: Double,
        lon: Double,
        radiusMeters: Double = DEFAULT_EXIT_RADIUS_METERS,
        files: List<Pair<String, File>> = packManager?.getInstalledExtrasDatabases().orEmpty()
    ): OsmExitNodeRecord? = queryExitNodesNear(lat, lon, radiusMeters, files).firstOrNull()

    /**
     * R4: Checks whether at least one motorway/trunk/primary/secondary OSM way exists within
     * [radiusMeters] of ([lat], [lon]) in `<state>_extras.db`. Returns `null` if no extras DB with
     * `osm_lane_ways` is available (so callers avoid false positives on legacy packs).
     */
    fun hasMajorRoadNear(
        lat: Double,
        lon: Double,
        radiusMeters: Double = com.example.navigation.RoutingSanityGuard.NEARBY_MAJOR_ROAD_RADIUS_METERS,
        files: List<Pair<String, File>> = packManager?.getInstalledExtrasDatabases().orEmpty()
    ): Boolean? {
        if (files.isEmpty() || radiusMeters <= 0.0) return null
        val latPad = radiusMeters / com.example.navigation.GeoMath.metersPerDegreeLat(lat)
        val lonPad = radiusMeters / com.example.navigation.GeoMath.metersPerDegreeLon(lat)
        val minLat = lat - latPad
        val maxLat = lat + latPad
        val minLon = lon - lonPad
        val maxLon = lon + lonPad
        var queriedAnyTable = false

        for ((_, file) in files) {
            if (!isReadableDbFile(file)) continue
            val found = runCatching {
                val conn = sqliteDriver.open(file.absolutePath)
                try {
                    if (!hasTable(conn, TABLE_OSM_LANE_WAYS)) return@runCatching false
                    queriedAnyTable = true
                    val stmt = conn.prepare(
                        """
                        SELECT 1 FROM $TABLE_OSM_LANE_WAYS
                        WHERE highway IN ('motorway','trunk','primary','secondary','motorway_link','trunk_link','primary_link','secondary_link')
                          AND (
                            (first_lat >= ? AND first_lat <= ? AND first_lon >= ? AND first_lon <= ?)
                            OR (last_lat >= ? AND last_lat <= ? AND last_lon >= ? AND last_lon <= ?)
                          )
                        LIMIT 1
                        """.trimIndent()
                    )
                    try {
                        stmt.bindDouble(1, minLat)
                        stmt.bindDouble(2, maxLat)
                        stmt.bindDouble(3, minLon)
                        stmt.bindDouble(4, maxLon)
                        stmt.bindDouble(5, minLat)
                        stmt.bindDouble(6, maxLat)
                        stmt.bindDouble(7, minLon)
                        stmt.bindDouble(8, maxLon)
                        stmt.step()
                    } finally {
                        stmt.close()
                    }
                } finally {
                    conn.close()
                }
            }.getOrDefault(false)
            if (found) return true
        }
        return if (queriedAnyTable) false else null
    }

    fun readExtrasSchemaVersion(
        files: List<Pair<String, File>> = packManager?.getInstalledExtrasDatabases().orEmpty()
    ): String? {
        val versions = LinkedHashSet<String>()
        for ((_, file) in files) {
            if (!isReadableDbFile(file)) continue
            runCatching {
                val conn = sqliteDriver.open(file.absolutePath)
                try {
                    if (!hasTable(conn, "meta")) return@runCatching
                    val stmt = conn.prepare("SELECT value FROM meta WHERE key = 'schema_version' LIMIT 1")
                    try {
                        if (stmt.step()) {
                            stmt.textOrNull(0)?.let { versions.add(it) }
                        }
                    } finally {
                        stmt.close()
                    }
                } finally {
                    conn.close()
                }
            }
        }
        return when {
            versions.isEmpty() -> null
            versions.size == 1 -> versions.first()
            else -> versions.sorted().joinToString(",")
        }
    }

    private fun readWayRecord(stmt: SQLiteStatement): OsmLaneWayRecord = OsmLaneWayRecord(
        wayId = stmt.getLong(0),
        highway = stmt.textOrNull(1),
        ref = stmt.textOrNull(2),
        name = stmt.textOrNull(3),
        oneway = stmt.textOrNull(4),
        lanes = stmt.intOrNull(5),
        lanesFwd = stmt.intOrNull(6),
        lanesBwd = stmt.intOrNull(7),
        turnLanes = stmt.textOrNull(8),
        turnLanesFwd = stmt.textOrNull(9),
        turnLanesBwd = stmt.textOrNull(10),
        destinationLanes = stmt.textOrNull(11),
        restrictedLanes = stmt.textOrNull(12),
        changeLanes = stmt.textOrNull(13),
        firstLat = stmt.doubleOrNull(14),
        firstLon = stmt.doubleOrNull(15),
        lastLat = stmt.doubleOrNull(16),
        lastLon = stmt.doubleOrNull(17)
    )

    private fun isReadableDbFile(file: File): Boolean =
        file.exists() && file.isFile && file.length() >= 512L

    private fun hasTable(conn: SQLiteConnection, name: String): Boolean {
        val stmt = conn.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")
        return try {
            stmt.bindText(1, name)
            stmt.step()
        } finally {
            stmt.close()
        }
    }

    private fun SQLiteStatement.textOrNull(index: Int): String? =
        if (isNull(index)) null else getText(index).trim().takeIf { it.isNotEmpty() }

    private fun SQLiteStatement.intOrNull(index: Int): Int? =
        if (isNull(index)) null else getLong(index).toInt()

    private fun SQLiteStatement.doubleOrNull(index: Int): Double? =
        if (isNull(index)) null else getDouble(index)

    companion object {
        const val TABLE_OSM_LANE_WAYS = "osm_lane_ways"
        const val TABLE_OSM_EXIT_NODES = "osm_exit_nodes"
        const val DEFAULT_EXIT_RADIUS_METERS = 150.0
        private const val WAY_ID_BATCH_SIZE = 400
        private const val MAX_CACHED_ROUTES = 8

        fun isExitOrForkManeuver(type: ManeuverType): Boolean = type in setOf(
            ManeuverType.EXIT_RIGHT,
            ManeuverType.EXIT_LEFT,
            ManeuverType.RAMP_RIGHT,
            ManeuverType.RAMP_LEFT,
            ManeuverType.STAY_RIGHT,
            ManeuverType.STAY_LEFT
        )
    }
}

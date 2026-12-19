package com.example.data.packs

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import com.example.data.packs.AdvancedRoadKeysetRunner.doubleOrNull
import com.example.data.packs.AdvancedRoadKeysetRunner.intOrNull
import com.example.data.packs.AdvancedRoadKeysetRunner.queryFilesPaged
import com.example.data.packs.AdvancedRoadKeysetRunner.textOrNull
import java.io.File

data class PagedQueryResult<T>(
    val items: List<T>,
    val truncated: Boolean = false,
    val pagesFetched: Int = 0,
    val cancelled: Boolean = false
)

internal object AdvancedRoadPagedQueries {

    const val DEFAULT_PAGE_SIZE = 1000
    const val DEFAULT_MAX_ROWS_PER_TILE = 50_000

    fun stableSignalHazardId(sig: AdvancedRoadSignalRecord): Long =
        AdvancedRoadKeysetRunner.stableSignalHazardId(sig)

    fun querySpeedSegmentsInBoundsPaged(
        driver: SQLiteDriver,
        files: List<File>,
        regionIdForFile: (File) -> String,
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        maxRowsPerPack: Int = DEFAULT_MAX_ROWS_PER_TILE,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): PagedQueryResult<AdvancedRoadSegmentRecord> = queryFilesPaged(
        driver = driver,
        files = files,
        sqlBuilder = {
            """
            SELECT s.id, s.dataset_id, COALESCE(s.source_pub_date, ''), s.road_name, s.route_ref,
                   s.road_identifier, s.functional_class, s.highway_type, s.is_ramp, s.oneway,
                   s.travel_direction, s.bearing_deg, s.z_level_start, s.z_level_end,
                   s.speed_limit_mph, s.through_lanes, s.turn_lanes, s.polyline,
                   s.min_lat, s.min_lon, s.max_lat, s.max_lon, s.confidence,
                   COALESCE(s.source_record_id, '')
            FROM road_segments s JOIN road_segments_rtree r ON r.id = s.id
            WHERE s.speed_limit_mph IS NOT NULL AND s.speed_limit_mph > 0
              AND r.min_lon <= ? AND r.max_lon >= ? AND r.min_lat <= ? AND r.max_lat >= ?
              AND s.id > ?
            ORDER BY s.id ASC
            LIMIT ?
            """.trimIndent()
        },
        minLat = minLat, maxLat = maxLat, minLon = minLon, maxLon = maxLon,
        pageSize = pageSize, maxRowsPerTile = maxRowsPerPack, isCancelled = isCancelled,
        idOf = { it.id },
        dedupKeyOf = { "${it.stableIdentityKey()}|${it.id}" },
        mapper = { stmt, file -> readSegment(stmt, regionIdForFile(file)) }
    )

    fun queryRoadSegmentsInBoundsPaged(
        driver: SQLiteDriver,
        files: List<File>,
        regionIdForFile: (File) -> String,
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        maxRowsPerPack: Int = DEFAULT_MAX_ROWS_PER_TILE,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): PagedQueryResult<AdvancedRoadSegmentRecord> = queryFilesPaged(
        driver = driver,
        files = files,
        sqlBuilder = {
            """
            SELECT s.id, s.dataset_id, COALESCE(s.source_pub_date, ''), s.road_name, s.route_ref,
                   s.road_identifier, s.functional_class, s.highway_type, s.is_ramp, s.oneway,
                   s.travel_direction, s.bearing_deg, s.z_level_start, s.z_level_end,
                   s.speed_limit_mph, s.through_lanes, s.turn_lanes, s.polyline,
                   s.min_lat, s.min_lon, s.max_lat, s.max_lon, s.confidence,
                   COALESCE(s.source_record_id, '')
            FROM road_segments s JOIN road_segments_rtree r ON r.id = s.id
            WHERE r.min_lon <= ? AND r.max_lon >= ? AND r.min_lat <= ? AND r.max_lat >= ?
              AND s.id > ?
            ORDER BY s.id ASC
            LIMIT ?
            """.trimIndent()
        },
        minLat = minLat, maxLat = maxLat, minLon = minLon, maxLon = maxLon,
        pageSize = pageSize, maxRowsPerTile = maxRowsPerPack, isCancelled = isCancelled,
        idOf = { it.id },
        dedupKeyOf = { "${it.stableIdentityKey()}|${it.id}" },
        mapper = { stmt, file -> readSegment(stmt, regionIdForFile(file)) }
    )

    fun queryTrafficSignalsInBoundsPaged(
        driver: SQLiteDriver,
        files: List<File>,
        regionIdForFile: (File) -> String,
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        maxRowsPerPack: Int = DEFAULT_MAX_ROWS_PER_TILE,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): PagedQueryResult<AdvancedRoadSignalRecord> = queryFilesPaged(
        driver = driver,
        files = files,
        sqlBuilder = {
            """
            SELECT s.id, s.dataset_id, COALESCE(s.source_pub_date, ''), s.lat, s.lon,
                   s.location_desc, s.road_identifier, s.signal_type, s.control_type,
                   s.travel_direction, s.direction_deg, s.is_ramp_terminal,
                   s.is_verified_active, s.confidence, COALESCE(s.source_record_id, '')
            FROM traffic_signals s JOIN traffic_signals_rtree r ON r.id = s.id
            WHERE s.is_verified_active = 1
              AND r.min_lon <= ? AND r.max_lon >= ? AND r.min_lat <= ? AND r.max_lat >= ?
              AND s.id > ?
            ORDER BY s.id ASC
            LIMIT ?
            """.trimIndent()
        },
        minLat = minLat, maxLat = maxLat, minLon = minLon, maxLon = maxLon,
        pageSize = pageSize, maxRowsPerTile = maxRowsPerPack, isCancelled = isCancelled,
        idOf = { it.id },
        dedupKeyOf = { "${it.stableIdentityKey()}|${it.id}" },
        mapper = { stmt, file ->
            AdvancedRoadSignalRecord(
                id = stmt.getLong(0), datasetId = stmt.getText(1), sourcePubDate = stmt.getText(2),
                lat = stmt.getDouble(3), lon = stmt.getDouble(4), locationDesc = stmt.textOrNull(5),
                roadIdentifier = stmt.textOrNull(6), signalType = stmt.textOrNull(7), controlType = stmt.textOrNull(8),
                travelDirection = stmt.textOrNull(9), directionDeg = stmt.doubleOrNull(10),
                isRampTerminal = stmt.getLong(11) != 0L, isVerifiedActive = stmt.getLong(12) != 0L,
                confidence = stmt.getDouble(13), sourceRecordId = stmt.getText(14),
                packRegionId = regionIdForFile(file)
            )
        }
    )

    fun queryExitsInBoundsPaged(
        driver: SQLiteDriver,
        files: List<File>,
        exitColsForFile: (File) -> Set<String>,
        regionIdForFile: (File) -> String,
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        pageSize: Int = 500,
        maxRowsPerPack: Int = DEFAULT_MAX_ROWS_PER_TILE,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): PagedQueryResult<AdvancedRoadExitRecord> = queryFilesPaged(
        driver = driver,
        files = files,
        sqlBuilder = { file ->
            val cols = exitColsForFile(file)
            val polyExpr = if ("polyline" in cols) "e.polyline" else "NULL"
            val attrExpr = if ("attributes_json" in cols) "e.attributes_json" else "NULL"
            """
            SELECT e.id, e.dataset_id, COALESCE(e.source_pub_date, ''), e.lat, e.lon,
                   e.road_identifier, e.highway_name, e.highway_number, e.exit_number,
                   e.connection_name, e.ramp_type, e.milepoint, e.travel_direction,
                   e.bearing_deg, e.confidence, $polyExpr, $attrExpr,
                   COALESCE(e.source_record_id, '')
            FROM highway_exits e JOIN highway_exits_rtree r ON r.id = e.id
            WHERE r.min_lon <= ? AND r.max_lon >= ? AND r.min_lat <= ? AND r.max_lat >= ?
              AND e.id > ?
            ORDER BY e.id ASC
            LIMIT ?
            """.trimIndent()
        },
        minLat = minLat, maxLat = maxLat, minLon = minLon, maxLon = maxLon,
        pageSize = pageSize, maxRowsPerTile = maxRowsPerPack, isCancelled = isCancelled,
        idOf = { it.id },
        dedupKeyOf = { "${it.packRegionId}|${it.datasetId}|${it.sourceRecordId}|${it.id}" },
        mapper = { stmt, file ->
            AdvancedRoadExitRecord(
                id = stmt.getLong(0), datasetId = stmt.getText(1), sourcePubDate = stmt.getText(2),
                lat = stmt.getDouble(3), lon = stmt.getDouble(4), roadIdentifier = stmt.textOrNull(5),
                highwayName = stmt.textOrNull(6), highwayNumber = stmt.textOrNull(7), exitNumber = stmt.textOrNull(8),
                connectionName = stmt.textOrNull(9), rampType = stmt.textOrNull(10), milepoint = stmt.doubleOrNull(11),
                travelDirection = stmt.textOrNull(12), bearingDeg = stmt.doubleOrNull(13), confidence = stmt.getDouble(14),
                polyline = stmt.textOrNull(15), attributesJson = stmt.textOrNull(16),
                sourceRecordId = stmt.getText(17), packRegionId = regionIdForFile(file)
            )
        }
    )

    fun queryOsmLaneWaysInBoundsPaged(
        driver: SQLiteDriver,
        files: List<File>,
        regionIdForFile: (File) -> String,
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        pageSize: Int = 500,
        maxRowsPerPack: Int = DEFAULT_MAX_ROWS_PER_TILE,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): PagedQueryResult<AdvancedOsmLaneWayRecord> = queryFilesPaged(
        driver = driver,
        files = files,
        sqlBuilder = {
            """
            SELECT w.way_id, COALESCE(w.source_pub_date, ''), COALESCE(w.highway, ''), w.ref, w.name,
                   COALESCE(w.oneway, ''), w.is_ramp, w.lanes, w.lanes_fwd, w.lanes_bwd, w.lanes_both_ways,
                   w.turn_lanes, w.turn_lanes_fwd, w.turn_lanes_bwd, w.destination_lanes, w.destination_ref_lanes,
                   w.restricted_lanes, w.change_lanes, w.junction_ref, w.destination, w.destination_ref,
                   w.z_level, w.bearing_deg, w.polyline, w.min_lat, w.min_lon, w.max_lat, w.max_lon, w.confidence
            FROM osm_lane_ways w JOIN osm_lane_ways_rtree r ON r.id = w.way_id
            WHERE r.min_lon <= ? AND r.max_lon >= ? AND r.min_lat <= ? AND r.max_lat >= ?
              AND w.way_id > ?
            ORDER BY w.way_id ASC
            LIMIT ?
            """.trimIndent()
        },
        minLat = minLat, maxLat = maxLat, minLon = minLon, maxLon = maxLon,
        pageSize = pageSize, maxRowsPerTile = maxRowsPerPack, isCancelled = isCancelled,
        idOf = { it.wayId },
        dedupKeyOf = { "${it.packRegionId}|osm|${it.wayId}" },
        mapper = { stmt, file ->
            AdvancedOsmLaneWayRecord(
                wayId = stmt.getLong(0), sourcePubDate = stmt.getText(1), highway = stmt.getText(2),
                ref = stmt.textOrNull(3), name = stmt.textOrNull(4), oneway = stmt.getText(5),
                isRamp = stmt.getLong(6) != 0L, lanes = stmt.intOrNull(7), lanesFwd = stmt.intOrNull(8),
                lanesBwd = stmt.intOrNull(9), lanesBothWays = stmt.intOrNull(10),
                turnLanes = stmt.textOrNull(11), turnLanesFwd = stmt.textOrNull(12), turnLanesBwd = stmt.textOrNull(13),
                destinationLanes = stmt.textOrNull(14), destinationRefLanes = stmt.textOrNull(15),
                restrictedLanes = stmt.textOrNull(16), changeLanes = stmt.textOrNull(17),
                junctionRef = stmt.textOrNull(18), destination = stmt.textOrNull(19), destinationRef = stmt.textOrNull(20),
                zLevel = stmt.intOrNull(21), bearingDeg = stmt.doubleOrNull(22), polyline = stmt.getText(23),
                minLat = stmt.getDouble(24), minLon = stmt.getDouble(25), maxLat = stmt.getDouble(26),
                maxLon = stmt.getDouble(27), confidence = stmt.getDouble(28),
                packRegionId = regionIdForFile(file)
            )
        }
    )

    fun queryOsmExitNodesInBoundsPaged(
        driver: SQLiteDriver,
        files: List<File>,
        regionIdForFile: (File) -> String,
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        pageSize: Int = 500,
        maxRowsPerPack: Int = DEFAULT_MAX_ROWS_PER_TILE,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): PagedQueryResult<AdvancedOsmExitNodeRecord> = queryFilesPaged(
        driver = driver,
        files = files,
        sqlBuilder = {
            """
            SELECT n.node_id, COALESCE(n.source_pub_date, ''), n.lat, n.lon, n.ref, n.name,
                   n.exit_to, n.destination, n.destination_ref, n.highway_ref, n.is_alphanumeric_ref, n.confidence
            FROM osm_exit_nodes n JOIN osm_exit_nodes_rtree r ON r.id = n.node_id
            WHERE r.min_lon <= ? AND r.max_lon >= ? AND r.min_lat <= ? AND r.max_lat >= ?
              AND n.node_id > ?
            ORDER BY n.node_id ASC
            LIMIT ?
            """.trimIndent()
        },
        minLat = minLat, maxLat = maxLat, minLon = minLon, maxLon = maxLon,
        pageSize = pageSize, maxRowsPerTile = maxRowsPerPack, isCancelled = isCancelled,
        idOf = { it.nodeId },
        dedupKeyOf = { "${it.packRegionId}|osm_exit|${it.nodeId}" },
        mapper = { stmt, file ->
            AdvancedOsmExitNodeRecord(
                nodeId = stmt.getLong(0), sourcePubDate = stmt.getText(1), lat = stmt.getDouble(2),
                lon = stmt.getDouble(3), ref = stmt.textOrNull(4), name = stmt.textOrNull(5),
                exitTo = stmt.textOrNull(6), destination = stmt.textOrNull(7), destinationRef = stmt.textOrNull(8),
                highwayRef = stmt.textOrNull(9), isAlphanumericRef = stmt.getLong(10) != 0L, confidence = stmt.getDouble(11),
                packRegionId = regionIdForFile(file)
            )
        }
    )

    fun queryRestrictionsInBoundsPaged(
        driver: SQLiteDriver,
        files: List<File>,
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        pageSize: Int = 500,
        maxRowsPerPack: Int = DEFAULT_MAX_ROWS_PER_TILE,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted }
    ): PagedQueryResult<AdvancedRoadRestrictionRecord> = queryFilesPaged(
        driver = driver,
        files = files,
        sqlBuilder = {
            """
            SELECT t.id, t.dataset_id, t.lat, t.lon, t.road_identifier, t.category,
                   t.max_height_meters, t.max_weight_tons, t.max_width_meters,
                   t.is_one_lane, t.description, t.confidence
            FROM road_restrictions t JOIN road_restrictions_rtree r ON r.id = t.id
            WHERE r.min_lon <= ? AND r.max_lon >= ? AND r.min_lat <= ? AND r.max_lat >= ?
              AND t.id > ?
            ORDER BY t.id ASC
            LIMIT ?
            """.trimIndent()
        },
        minLat = minLat, maxLat = maxLat, minLon = minLon, maxLon = maxLon,
        pageSize = pageSize, maxRowsPerTile = maxRowsPerPack, isCancelled = isCancelled,
        idOf = { it.id },
        dedupKeyOf = { "${it.datasetId}|${it.id}|${it.lat}|${it.lon}" },
        mapper = { stmt, _ ->
            AdvancedRoadRestrictionRecord(
                id = stmt.getLong(0), datasetId = stmt.getText(1), lat = stmt.getDouble(2), lon = stmt.getDouble(3),
                roadIdentifier = stmt.textOrNull(4), category = stmt.textOrNull(5),
                maxHeightMeters = stmt.doubleOrNull(6), maxWeightTons = stmt.doubleOrNull(7),
                maxWidthMeters = stmt.doubleOrNull(8), isOneLane = stmt.getLong(9) != 0L,
                description = stmt.textOrNull(10), confidence = stmt.getDouble(11)
            )
        }
    )

    private fun readSegment(stmt: SQLiteStatement, packRegionId: String): AdvancedRoadSegmentRecord =
        AdvancedRoadSegmentRecord(
            id = stmt.getLong(0), datasetId = stmt.getText(1), sourcePubDate = stmt.getText(2),
            roadName = stmt.textOrNull(3), routeRef = stmt.textOrNull(4), roadIdentifier = stmt.textOrNull(5),
            functionalClass = stmt.textOrNull(6), highwayType = stmt.textOrNull(7),
            isRamp = stmt.getLong(8) != 0L, oneway = stmt.textOrNull(9), travelDirection = stmt.textOrNull(10),
            bearingDeg = stmt.doubleOrNull(11), zLevelStart = stmt.intOrNull(12), zLevelEnd = stmt.intOrNull(13),
            speedLimitMph = stmt.intOrNull(14), throughLanes = stmt.intOrNull(15), turnLanes = stmt.textOrNull(16),
            polyline = stmt.getText(17), minLat = stmt.getDouble(18), minLon = stmt.getDouble(19),
            maxLat = stmt.getDouble(20), maxLon = stmt.getDouble(21), confidence = stmt.getDouble(22),
            sourceRecordId = stmt.getText(23), packRegionId = packRegionId
        )
}

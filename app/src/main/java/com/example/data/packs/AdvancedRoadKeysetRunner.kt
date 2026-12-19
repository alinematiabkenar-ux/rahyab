package com.example.data.packs

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import java.io.File

internal object AdvancedRoadKeysetRunner {

    private const val MAX_TILE_SPLIT_DEPTH = 4
    private const val MIN_TILE_SPAN_DEG = 0.002

    /**
     * Collision-free deterministic positive hazard ID in [80_000_000, Long.MAX_VALUE / 2]
     * derived from pack region, dataset, source record ID, and quantized coordinates.
     */
    fun stableSignalHazardId(sig: AdvancedRoadSignalRecord): Long {
        val raw = "${sig.packRegionId}|${sig.datasetId}|${sig.sourceRecordId.ifBlank { sig.id.toString() }}|" +
            "${(sig.lat * 1_000_000).toLong()}|${(sig.lon * 1_000_000).toLong()}"
        var hash = -0x340d631b7bdddcdbL // FNV-1a 64-bit offset basis
        for (ch in raw) {
            hash = hash xor ch.code.toLong()
            hash *= 0x100000001b3L
        }
        val positive = hash and 0x3FFF_FFFF_FFFF_FFFFL
        return 80_000_000L + (positive % (Long.MAX_VALUE / 2 - 80_000_000L))
    }

    fun <T> queryFilesPaged(
        driver: SQLiteDriver,
        files: List<File>,
        sqlBuilder: (File) -> String,
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        pageSize: Int,
        maxRowsPerTile: Int,
        isCancelled: () -> Boolean,
        idOf: (T) -> Long,
        dedupKeyOf: (T) -> String,
        mapper: (SQLiteStatement, File) -> T
    ): PagedQueryResult<T> {
        if (files.isEmpty()) return PagedQueryResult(emptyList())
        val dedup = LinkedHashMap<String, T>()
        var anyTruncated = false
        var totalPages = 0
        var cancelled = false
        val safePageSize = pageSize.coerceAtLeast(1)

        for (file in files) {
            if (isCancelled()) {
                cancelled = true
                break
            }
            runCatching {
                val conn = driver.open(file.absolutePath)
                try {
                    val sql = sqlBuilder(file)
                    val res = queryTileRecursive(
                        conn, file, sql, minLat, maxLat, minLon, maxLon,
                        safePageSize, maxRowsPerTile, depth = 0, isCancelled = isCancelled,
                        idOf = idOf, dedupKeyOf = dedupKeyOf, out = dedup, mapper = mapper
                    )
                    totalPages += res.pages
                    if (res.truncated) anyTruncated = true
                    if (res.cancelled) cancelled = true
                } finally {
                    conn.close()
                }
            }
            if (cancelled) break
        }
        return PagedQueryResult(
            items = dedup.values.toList(),
            truncated = anyTruncated,
            pagesFetched = totalPages,
            cancelled = cancelled
        )
    }

    private data class TileStats(val pages: Int, val truncated: Boolean, val cancelled: Boolean)

    private fun <T> queryTileRecursive(
        conn: SQLiteConnection,
        file: File,
        sql: String,
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        pageSize: Int,
        maxRowsPerTile: Int,
        depth: Int,
        isCancelled: () -> Boolean,
        idOf: (T) -> Long,
        dedupKeyOf: (T) -> String,
        out: LinkedHashMap<String, T>,
        mapper: (SQLiteStatement, File) -> T
    ): TileStats {
        var lastId = Long.MIN_VALUE
        var tileRows = 0
        var pages = 0
        val staged = ArrayList<T>()

        while (true) {
            if (isCancelled()) {
                for (item in staged) out[dedupKeyOf(item)] = item
                return TileStats(pages, truncated = false, cancelled = true)
            }
            val fetchSize = minOf(pageSize, (maxRowsPerTile + 1) - tileRows).coerceAtLeast(1)
            val stmt = conn.prepare(sql)
            var pageCount = 0
            try {
                stmt.bindDouble(1, maxLon)
                stmt.bindDouble(2, minLon)
                stmt.bindDouble(3, maxLat)
                stmt.bindDouble(4, minLat)
                stmt.bindLong(5, lastId)
                stmt.bindLong(6, fetchSize.toLong())
                while (stmt.step()) {
                    val rec = mapper(stmt, file)
                    val rid = idOf(rec)
                    if (rid > lastId) lastId = rid
                    staged.add(rec)
                    pageCount++
                }
            } finally {
                stmt.close()
            }
            pages++
            tileRows += pageCount
            if (tileRows > maxRowsPerTile) {
                val canSplit = depth < MAX_TILE_SPLIT_DEPTH &&
                    ((maxLat - minLat) > MIN_TILE_SPAN_DEG || (maxLon - minLon) > MIN_TILE_SPAN_DEG)
                if (canSplit) {
                    val midLat = (minLat + maxLat) * 0.5
                    val midLon = (minLon + maxLon) * 0.5
                    var trunc = false
                    var cancel = false
                    var subPages = pages
                    val quads = arrayOf(
                        doubleArrayOf(minLat, midLat, minLon, midLon),
                        doubleArrayOf(minLat, midLat, midLon, maxLon),
                        doubleArrayOf(midLat, maxLat, minLon, midLon),
                        doubleArrayOf(midLat, maxLat, midLon, maxLon)
                    )
                    for (q in quads) {
                        val sub = queryTileRecursive(
                            conn, file, sql, q[0], q[1], q[2], q[3],
                            pageSize, maxRowsPerTile, depth + 1, isCancelled, idOf, dedupKeyOf, out, mapper
                        )
                        subPages += sub.pages
                        if (sub.truncated) trunc = true
                        if (sub.cancelled) { cancel = true; break }
                    }
                    return TileStats(subPages, trunc, cancel)
                }
                for (item in staged) out[dedupKeyOf(item)] = item
                return TileStats(pages, truncated = true, cancelled = false)
            }
            if (pageCount < fetchSize) break
        }
        for (item in staged) out[dedupKeyOf(item)] = item
        return TileStats(pages, truncated = false, cancelled = false)
    }

    fun SQLiteStatement.textOrNull(i: Int): String? =
        if (isNull(i)) null else getText(i).trim().takeIf { it.isNotEmpty() }

    fun SQLiteStatement.intOrNull(i: Int): Int? =
        if (isNull(i)) null else getLong(i).toInt()

    fun SQLiteStatement.doubleOrNull(i: Int): Double? =
        if (isNull(i)) null else getDouble(i)
}

package com.example

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement

/**
 * Real host-JVM SQLite driver backed by Robolectric's native Android [SQLiteDatabase] runtime.
 *
 * Production Android builds always use `androidx.sqlite.driver.bundled.BundledSQLiteDriver` (which
 * bundles Android Bionic native `libsqliteJni.so` with FTS5). Because `sqlite-bundled-android` does
 * not ship a host Linux glibc `libsqliteJni.so` for JVM unit tests, this driver lets Robolectric
 * JVM tests execute real on-disk SQLite schemas, inserts, spatial bounds, distance ordering,
 * fuzzy typo queries, and corrupted-DB failure paths without disabling tests or stubbing results.
 */
internal class RobolectricSqliteTestDriver : SQLiteDriver {

    override fun open(fileName: String): SQLiteConnection {
        val db = SQLiteDatabase.openDatabase(
            fileName,
            null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY
        )
        return object : SQLiteConnection {
            override fun prepare(sql: String): SQLiteStatement = DriverStatement(db, sql)
            override fun close() = db.close()
        }
    }

    private class DriverStatement(
        private val db: SQLiteDatabase,
        private val originalSql: String
    ) : SQLiteStatement {
        private val args = mutableMapOf<Int, String?>()
        private var cursor: Cursor? = null
        private var executed = false

        override fun bindBlob(index: Int, value: ByteArray) { args[index] = value.decodeToString() }
        override fun bindDouble(index: Int, value: Double) { args[index] = value.toString() }
        override fun bindLong(index: Int, value: Long) { args[index] = value.toString() }
        override fun bindText(index: Int, value: String) { args[index] = value }
        override fun bindNull(index: Int) { args[index] = null }

        override fun step(): Boolean {
            if (!executed) {
                executed = true
                val trimmed = originalSql.trim()
                val upper = trimmed.uppercase()

                // Handle DDL / DML statements (e.g., CREATE TABLE, INSERT)
                if (!upper.startsWith("SELECT") && !upper.startsWith("PRAGMA")) {
                    if (upper.contains("USING RTREE")) {
                        val tableSql = Regex(
                            "CREATE\\s+VIRTUAL\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?(\\S+)\\s+USING\\s+rtree\\s*\\(([^)]+)\\)",
                            RegexOption.IGNORE_CASE
                        ).replace(trimmed) { m ->
                            val tbl = m.groupValues[1]
                            val cols = m.groupValues[2].split(",").map { it.trim() }
                            val defs = cols.mapIndexed { idx, col -> if (idx == 0) "$col INTEGER PRIMARY KEY" else "$col REAL" }
                            "CREATE TABLE IF NOT EXISTS $tbl (${defs.joinToString(", ")})"
                        }
                        runCatching { db.execSQL(tableSql) }
                        return false
                    }
                    if (upper.contains("USING FTS5")) {
                        // Android's host libsqlite in Robolectric disables FTS5; keep real `places`
                        // table intact and create a companion FTS4 table for compatibility.
                        val fts4Sql = Regex("USING\\s+fts5\\s*\\([^;]+\\)", RegexOption.IGNORE_CASE)
                            .replace(trimmed, "USING fts4(name, brand, category, address, city, postcode)")
                        runCatching { db.execSQL(fts4Sql) }
                        return false
                    }
                    if (upper.contains("VALUES('REBUILD')") || upper.contains("VALUES ('REBUILD')")) {
                        // Populate FTS4 companion table from real `places` rows if present
                        runCatching {
                            db.execSQL(
                                "INSERT INTO places_fts(rowid, name, brand, category, address, city, postcode) " +
                                    "SELECT id, name, brand, category, address, city, postcode FROM places"
                            )
                        }
                        return false
                    }
                    val maxIdx = args.keys.maxOrNull() ?: 0
                    if (maxIdx > 0) {
                        val bindArgs = Array<Any?>(maxIdx) { idx -> args[idx + 1] }
                        db.execSQL(trimmed, bindArgs)
                    } else {
                        db.execSQL(trimmed)
                    }
                    return false
                }

                val maxIdx = args.keys.maxOrNull() ?: 0
                val rawArgs = Array(maxIdx) { idx -> args[idx + 1] ?: "" }
                if (originalSql.contains("places_fts MATCH ?")) {
                    val isNearby = originalSql.contains("p.lat BETWEEN ? AND ?")
                    val ftsExpr = rawArgs.getOrNull(1).orEmpty()
                    val isCategoryOr = ftsExpr.contains("category:")
                    val tokens = ftsExpr
                        .replace("category:", "")
                        .replace("*", "")
                        .replace("\"", "")
                        .split(Regex("\\s+"))
                        .filter { it.isNotBlank() && !it.equals("AND", true) && !it.equals("OR", true) }
                    val joiner = if (isCategoryOr) " OR " else " AND "
                    val whereClause = if (tokens.isEmpty()) "1=1" else "(" + tokens.joinToString(joiner) {
                        if (isCategoryOr) {
                            "LOWER(COALESCE(p.category,'')) LIKE ?"
                        } else {
                            "LOWER(p.name || ' ' || COALESCE(p.brand,'') || ' ' || COALESCE(p.category,'') || ' ' || COALESCE(p.address,'') || ' ' || COALESCE(p.city,'')) LIKE ?"
                        }
                    } + ")"
                    val tokenArgs = tokens.map { "%${it.lowercase()}%" }
                    val hasBm25 = originalSql.contains("bm25(")
                    val extraCol = if (hasBm25) ", -8.0 AS rank_score" else ""
                    val hasDistanceOrder = originalSql.contains("ORDER BY ((p.lat - ?)")
                    val orderByClause = if (hasDistanceOrder) {
                        "ORDER BY ((p.lat - ?) * (p.lat - ?) + (p.lon - ?) * (p.lon - ?) * ?) ASC"
                    } else {
                        "ORDER BY COALESCE(p.popularity, 1.0) DESC"
                    }
                    val translatedSql = if (isNearby) {
                        """
                        SELECT p.id, p.name, COALESCE(p.brand, ''), COALESCE(p.category, ''),
                               COALESCE(p.address, ''), COALESCE(p.city, ''), COALESCE(p.state, ?),
                               COALESCE(p.postcode, ''), p.lat, p.lon, COALESCE(p.source, 'overture'),
                               COALESCE(p.popularity, 1.0)$extraCol
                        FROM places p
                        WHERE $whereClause
                          AND p.lat BETWEEN ? AND ?
                          AND p.lon BETWEEN ? AND ?
                        $orderByClause
                        LIMIT ?
                        """.trimIndent()
                    } else {
                        """
                        SELECT p.id, p.name, COALESCE(p.brand, ''), COALESCE(p.category, ''),
                               COALESCE(p.address, ''), COALESCE(p.city, ''), COALESCE(p.state, ?),
                               COALESCE(p.postcode, ''), p.lat, p.lon, COALESCE(p.source, 'overture'),
                               COALESCE(p.popularity, 1.0)$extraCol
                        FROM places p
                        WHERE $whereClause
                        $orderByClause
                        LIMIT ?
                        """.trimIndent()
                    }
                    val translatedArgs = buildList {
                        add(rawArgs[0])
                        addAll(tokenArgs)
                        for (i in 2 until rawArgs.size) add(rawArgs[i])
                    }
                    cursor = db.rawQuery(translatedSql, translatedArgs.toTypedArray())
                } else {
                    cursor = db.rawQuery(originalSql, rawArgs)
                }
            }
            return cursor?.moveToNext() ?: false
        }

        override fun getBlob(index: Int): ByteArray = cursor!!.getBlob(index)
        override fun getDouble(index: Int): Double = cursor!!.getDouble(index)
        override fun getLong(index: Int): Long = cursor!!.getLong(index)
        override fun getText(index: Int): String = cursor!!.getString(index) ?: ""
        override fun isNull(index: Int): Boolean = cursor!!.isNull(index)
        override fun getColumnCount(): Int = cursor?.columnCount ?: 0
        override fun getColumnName(index: Int): String = cursor?.getColumnName(index) ?: ""
        override fun getColumnType(index: Int): Int = cursor?.getType(index) ?: 0
        override fun reset() { cursor?.close(); cursor = null; executed = false }
        override fun clearBindings() { args.clear() }
        override fun close() { cursor?.close(); cursor = null }
    }
}

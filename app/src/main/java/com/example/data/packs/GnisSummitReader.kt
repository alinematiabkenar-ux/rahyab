package com.example.data.packs

import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File

data class GnisSummitPoint(
    val name: String,
    val lat: Double,
    val lon: Double
)

/**
 * M5: Reads GNIS summits (`feature_class = 'Summit'`) from installed `<state>_extras.db` files
 * for display on the TERRAIN map mode. Fails silently when extras DB or table is absent.
 */
object GnisSummitReader {

    fun querySummitsInBounds(
        extrasFiles: List<Pair<String, File>>,
        minLat: Double,
        maxLat: Double,
        minLon: Double,
        maxLon: Double,
        limitPerPack: Int = 180,
        sqliteDriver: SQLiteDriver = BundledSQLiteDriver()
    ): List<GnisSummitPoint> {
        if (extrasFiles.isEmpty()) return emptyList()
        val out = mutableListOf<GnisSummitPoint>()
        for ((_, file) in extrasFiles) {
            if (!file.exists() || !file.isFile || file.length() < 512L) continue
            runCatching {
                val conn = sqliteDriver.open(file.absolutePath)
                try {
                    val check = conn.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='gnis_names'")
                    val exists = try { check.step() } finally { check.close() }
                    if (!exists) return@runCatching

                    val stmt = conn.prepare(
                        """
                        SELECT name, lat, lon
                        FROM gnis_names
                        WHERE LOWER(COALESCE(feature_class, '')) = 'summit'
                          AND lat >= ? AND lat <= ? AND lon >= ? AND lon <= ?
                        LIMIT ?
                        """.trimIndent()
                    )
                    try {
                        stmt.bindDouble(1, minLat)
                        stmt.bindDouble(2, maxLat)
                        stmt.bindDouble(3, minLon)
                        stmt.bindDouble(4, maxLon)
                        stmt.bindLong(5, limitPerPack.toLong())
                        while (stmt.step()) {
                            val name = stmt.getText(0).trim()
                            if (name.isNotEmpty()) {
                                out.add(GnisSummitPoint(name = name, lat = stmt.getDouble(1), lon = stmt.getDouble(2)))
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
        return out
    }
}

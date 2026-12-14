package com.example.diagnostics

import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File

/**
 * A5: Read-only SQLite health inspector for per-state offline Places and Extras databases.
 * Verifies required tables, non-empty record counts, and an actual FTS match against a record
 * discovered inside the specific database file being audited.
 */
internal object PackSqliteHealthInspector {

    data class PlacesCheckOutcome(
        val valid: Boolean,
        val rowCount: Int,
        val sampleQuery: String?,
        val searchVerified: Boolean,
        val errorEn: String = "",
        val errorFa: String = ""
    )

    fun validatePlacesDb(file: File): PlacesCheckOutcome {
        if (!file.exists()) {
            return PlacesCheckOutcome(
                valid = false, rowCount = 0, sampleQuery = null, searchVerified = false,
                errorEn = "Places search DB missing",
                errorFa = "پایگاه داده جستجوی مکان‌ها موجود نیست"
            )
        }
        if (file.length() < 4096L) {
            return PlacesCheckOutcome(
                valid = false, rowCount = 0, sampleQuery = null, searchVerified = false,
                errorEn = "Places search DB truncated or corrupted",
                errorFa = "پایگاه داده مکان‌ها ناقص یا خراب است"
            )
        }
        return try {
            validateWithBundledDriver(file)
        } catch (_: LinkageError) {
            validateWithAndroidSqlite(file)
        } catch (t: Throwable) {
            PlacesCheckOutcome(
                valid = false, rowCount = 0, sampleQuery = null, searchVerified = false,
                errorEn = "Places search DB corrupted (${t.message?.take(60) ?: "SQLite error"})",
                errorFa = "پایگاه داده مکان‌ها خراب است"
            )
        }
    }

    fun isValidSqliteFile(file: File): Boolean {
        if (!file.exists() || file.length() < 4096L) return false
        return try {
            val conn = BundledSQLiteDriver().open(file.absolutePath)
            try {
                conn.prepare("SELECT COUNT(*) FROM sqlite_master").useStmt { it.step() }
            } finally {
                conn.close()
            }
        } catch (_: LinkageError) {
            runCatching {
                SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("SELECT COUNT(*) FROM sqlite_master", null).use { it.moveToFirst() }
                }
            }.getOrDefault(false)
        } catch (_: Throwable) {
            false
        }
    }

    private fun validateWithBundledDriver(file: File): PlacesCheckOutcome {
        val conn = BundledSQLiteDriver().open(file.absolutePath)
        try {
            val tableCount = conn.prepare(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('places', 'places_fts')"
            ).useStmt { if (it.step()) it.getLong(0).toInt() else 0 }
            if (tableCount < 2) {
                return PlacesCheckOutcome(
                    false, 0, null, false,
                    "Places DB missing required tables (places / places_fts)",
                    "جداول اصلی پایگاه داده مکان‌ها ناقص است"
                )
            }
            val rowCount = conn.prepare("SELECT COUNT(*) FROM places").useStmt {
                if (it.step()) it.getLong(0).toInt() else 0
            }
            if (rowCount <= 0) {
                return PlacesCheckOutcome(
                    false, 0, null, false,
                    "Places search DB is empty (0 records)",
                    "پایگاه داده جستجوی مکان‌ها خالی است (۰ ردیف)"
                )
            }
            val sampleName = conn.prepare(
                "SELECT name FROM places WHERE name IS NOT NULL AND length(trim(name)) >= 2 LIMIT 1"
            ).useStmt { if (it.step()) it.getText(0).trim() else "" }
            val token = extractSafeFtsToken(sampleName)
            if (token.isEmpty()) {
                return PlacesCheckOutcome(
                    false, rowCount, null, false,
                    "Places DB has no searchable place names",
                    "هیچ نام مکان قابل جستجو در پایگاه داده یافت نشد"
                )
            }
            val ftsHits = conn.prepare(
                "SELECT COUNT(*) FROM places_fts WHERE places_fts MATCH ?"
            ).useStmt {
                it.bindText(1, "\"$token\"*")
                if (it.step()) it.getLong(0).toInt() else 0
            }
            if (ftsHits <= 0) {
                return PlacesCheckOutcome(
                    false, rowCount, token, false,
                    "Places FTS index returned 0 hits for '$token'",
                    "نمایه جستجوی FTS برای «$token» نتیجه‌ای برنگرداند"
                )
            }
            return PlacesCheckOutcome(true, rowCount, token, true)
        } finally {
            conn.close()
        }
    }

    private fun validateWithAndroidSqlite(file: File): PlacesCheckOutcome = runCatching {
        SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            val tables = db.rawQuery(
                "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('places','places_fts')", null
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            if (tables < 2) {
                return@use PlacesCheckOutcome(false, 0, null, false, "Places DB missing required tables", "جداول پایگاه داده مکان‌ها ناقص است")
            }
            val count = db.rawQuery("SELECT COUNT(*) FROM places", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            if (count <= 0) {
                return@use PlacesCheckOutcome(false, 0, null, false, "Places search DB is empty (0 records)", "پایگاه داده جستجوی مکان‌ها خالی است")
            }
            val sample = db.rawQuery(
                "SELECT name FROM places WHERE name IS NOT NULL AND length(trim(name)) >= 2 LIMIT 1", null
            ).use { c -> if (c.moveToFirst()) c.getString(0).orEmpty().trim() else "" }
            val token = extractSafeFtsToken(sample)
            if (token.isEmpty()) {
                return@use PlacesCheckOutcome(false, count, null, false, "Places DB has no searchable names", "نام مکان قابل جستجو یافت نشد")
            }
            val hits = db.rawQuery("SELECT COUNT(*) FROM places_fts WHERE places_fts MATCH ?", arrayOf("\"$token\"*"))
                .use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            if (hits <= 0) {
                PlacesCheckOutcome(false, count, token, false, "Places FTS returned 0 hits for '$token'", "جستجوی FTS نتیجه‌ای برنگرداند")
            } else {
                PlacesCheckOutcome(true, count, token, true)
            }
        }
    }.getOrElse { err ->
        PlacesCheckOutcome(false, 0, null, false, "Places DB corrupted (${err.message?.take(60)})", "پایگاه داده مکان‌ها خراب است")
    }

    private fun extractSafeFtsToken(name: String): String =
        name.split(Regex("[^\\p{L}\\p{N}]+")).firstOrNull { it.length >= 2 }.orEmpty()

    private inline fun <T> androidx.sqlite.SQLiteStatement.useStmt(block: (androidx.sqlite.SQLiteStatement) -> T): T =
        try { block(this) } finally { close() }
}

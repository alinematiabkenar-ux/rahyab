package com.example.data.packs

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import com.example.data.model.UsStatesCatalog
import com.example.i18n.AppLanguage
import com.example.i18n.stringsFor
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Safe manual pack importer with temp-copy, validation, atomic `.bak` replacement,
 * SQLite content classification (places vs extras), state-code mismatch checks,
 * free-storage checks, and startup `.bak`/`.import.tmp` recovery (STABILITY1 B5).
 */
object SafePackImportHelper {

    const val IMPORT_TMP_SUFFIX = ".import.tmp"
    const val BACKUP_SUFFIX = ".bak"
    const val MIN_FREE_STORAGE_MARGIN_BYTES = 16L * 1024L * 1024L

    enum class SqlitePackDbKind { PLACES_DB, EXTRAS_DB, AMBIGUOUS, UNKNOWN }

    data class StartupRecoveryReport(
        val deletedTempFiles: Int = 0,
        val restoredBackupFiles: Int = 0,
        val cleanedStaleBackups: Int = 0
    )

    data class ImportTargets(
        val stateDir: File,
        val pmtilesFile: File,
        val valhallaTarFile: File,
        val placesDbFile: File,
        val extrasDbFile: File,
        val onTarReplaced: () -> Unit = {},
        val onPlacesDbReplaced: (File) -> Unit = {}
    )

    private val knownPackCodesByLengthDesc: List<String> by lazy {
        UsStatesCatalog.allPackEntries.map { it.code.lowercase() }.distinct().sortedByDescending { it.length }
    }

    /** Deletes leftover `*.import.tmp` files and restores any `*.bak` whose target is missing/empty. */
    fun cleanupAndRecoverOnStartup(packsRootDir: File): StartupRecoveryReport {
        if (!packsRootDir.exists() || !packsRootDir.isDirectory) return StartupRecoveryReport()
        var deletedTemps = 0; var restoredBaks = 0; var cleanedBaks = 0
        val allFiles = packsRootDir.walkTopDown().filter { it.isFile }.toList()
        for (file in allFiles) {
            if (file.name.endsWith(IMPORT_TMP_SUFFIX) && file.delete()) deletedTemps++
        }
        for (file in allFiles) {
            if (!file.name.endsWith(BACKUP_SUFFIX)) continue
            val origName = file.name.removeSuffix(BACKUP_SUFFIX)
            if (origName.isBlank()) continue
            val origFile = File(file.parentFile, origName)
            if (!origFile.exists() || origFile.length() == 0L) {
                if (origFile.exists()) origFile.delete()
                if (moveWithFallback(file, origFile)) restoredBaks++
            } else if (file.delete()) {
                cleanedBaks++
            }
        }
        return StartupRecoveryReport(deletedTemps, restoredBaks, cleanedBaks)
    }

    /** Detects when [fileName] starts with a known US state/region code other than [targetStateCode]. */
    fun detectFilenameStateMismatch(targetStateCode: String, fileName: String): String? {
        val target = targetStateCode.trim().lowercase()
        val base = File(fileName).name.trim().lowercase()
        if (base.isEmpty()) return null
        for (code in knownPackCodesByLengthDesc) {
            val matched = base == code || base.startsWith("${code}_") || base.startsWith("${code}-") || base.startsWith("${code}.")
            if (matched) return if (code == target) null else code
        }
        return null
    }

    fun checkSufficientStorage(
        targetDir: File,
        incomingBytes: Long?,
        language: AppLanguage = AppLanguage.ENGLISH,
        availableBytesProvider: (File) -> Long = { dir ->
            runCatching { StatFs(dir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
        }
    ): Result<Unit> {
        targetDir.mkdirs()
        val required = (incomingBytes?.coerceAtLeast(0L) ?: 0L) + MIN_FREE_STORAGE_MARGIN_BYTES
        return if (availableBytesProvider(targetDir) < required) {
            Result.failure(IOException(stringsFor(language).importErrorLowStorage))
        } else Result.success(Unit)
    }

    fun queryUriSizeBytes(context: Context, uri: Uri): Long? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0).takeIf { it >= 0L } else null
        }
    }.getOrNull()

    /** Classifies a SQLite pack DB strictly by its tables (places vs extras), rejecting unknown/ambiguous DBs. */
    fun classifySqlitePackDb(
        file: File,
        fileName: String,
        extrasValidator: (File) -> Boolean = { f -> ExtrasDbReader().isSchemaSupported(f) }
    ): SqlitePackDbKind {
        if (!file.exists() || !file.isFile || file.length() < 512L || !hasSqliteHeader(file)) {
            return SqlitePackDbKind.UNKNOWN
        }
        val tables = readSqliteTableNames(file) ?: return SqlitePackDbKind.UNKNOWN
        val isPlaces = "places" in tables && "places_fts" in tables
        val isExtras = "meta" in tables && extrasValidator(file)
        val lower = File(fileName).name.lowercase()
        val nameSaysExtras = lower.contains("_extras") || lower.contains("-extras")
        val nameSaysPlaces = lower.contains("_places") || lower.contains("-places")
        return when {
            isPlaces && isExtras -> SqlitePackDbKind.AMBIGUOUS
            isPlaces -> if (nameSaysExtras) SqlitePackDbKind.AMBIGUOUS else SqlitePackDbKind.PLACES_DB
            isExtras -> if (nameSaysPlaces) SqlitePackDbKind.AMBIGUOUS else SqlitePackDbKind.EXTRAS_DB
            else -> SqlitePackDbKind.UNKNOWN
        }
    }

    /** Atomically replaces [targetFile] with validated [tmpFile] using a `.bak` rollback copy. */
    fun atomicReplaceValidatedTemp(tmpFile: File, targetFile: File): Result<Unit> {
        val parent = targetFile.parentFile ?: tmpFile.parentFile
        val bakFile = File(parent, "${targetFile.name}$BACKUP_SUFFIX")
        var backedUp = false
        return try {
            if (targetFile.exists()) {
                if (bakFile.exists()) bakFile.delete()
                if (!moveWithFallback(targetFile, bakFile)) {
                    tmpFile.delete()
                    return Result.failure(IOException("Could not back up existing ${targetFile.name}"))
                }
                backedUp = true
            }
            if (!moveWithFallback(tmpFile, targetFile)) {
                tmpFile.delete()
                if (backedUp && bakFile.exists()) moveWithFallback(bakFile, targetFile)
                return Result.failure(IOException("Could not install ${targetFile.name}"))
            }
            if (backedUp && bakFile.exists()) bakFile.delete()
            Result.success(Unit)
        } catch (t: Throwable) {
            tmpFile.delete()
            if (backedUp && !targetFile.exists() && bakFile.exists()) runCatching { moveWithFallback(bakFile, targetFile) }
            Result.failure(t)
        }
    }

    fun importStreamForState(
        stateCode: String,
        displayName: String,
        stream: InputStream,
        targets: ImportTargets,
        incomingSizeBytes: Long? = null,
        language: AppLanguage = AppLanguage.ENGLISH,
        availableBytesProvider: (File) -> Long = { dir ->
            runCatching { StatFs(dir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
        },
        extrasValidator: (File) -> Boolean = { f -> ExtrasDbReader().isSchemaSupported(f) }
    ): Result<String> {
        val str = stringsFor(language)
        val code = stateCode.trim().lowercase()
        val lowerName = File(displayName).name.trim().lowercase()
        detectFilenameStateMismatch(code, lowerName)?.let { detected ->
            return Result.failure(IllegalArgumentException(String.format(str.importErrorWrongStateFormat, detected.uppercase(), code.uppercase())))
        }
        checkSufficientStorage(targets.stateDir, incomingSizeBytes, language, availableBytesProvider)
            .onFailure { return Result.failure(it) }

        return when {
            lowerName.endsWith(".zip") || lowerName.endsWith(".rahyab") ->
                importZipStreamForState(code, stream, targets, language, availableBytesProvider, extrasValidator)
            lowerName.endsWith(".pmtiles") -> importSingleFileViaTemp(
                stream = stream, targetFile = targets.pmtilesFile,
                validate = { tmp ->
                    if (PackArchiveAndValidation.isValidPmtilesFile(tmp)) Result.success(Unit)
                    else Result.failure(IllegalArgumentException(str.importErrorInvalidPmtiles))
                }
            ).map { displayName }
            lowerName.endsWith(".tar") -> importSingleFileViaTemp(
                stream = stream, targetFile = targets.valhallaTarFile,
                validate = { tmp ->
                    if (ValhallaPerStateStorage.isReadableValhallaTar(tmp)) Result.success(Unit)
                    else Result.failure(IllegalArgumentException(str.importErrorInvalidTar))
                },
                onInstalled = { targets.onTarReplaced() }
            ).map { displayName }
            lowerName.endsWith(".db") || lowerName.endsWith(".sqlite") ->
                importSqliteStreamForState(lowerName, stream, targets, language, extrasValidator).map { displayName }
            else -> Result.failure(IllegalArgumentException(str.importErrorUnsupportedType))
        }
    }

    private fun importSingleFileViaTemp(
        stream: InputStream,
        targetFile: File,
        validate: (File) -> Result<Unit>,
        onInstalled: (File) -> Unit = {}
    ): Result<Unit> {
        targetFile.parentFile?.mkdirs()
        val tmpFile = File(targetFile.parentFile, "${targetFile.name}$IMPORT_TMP_SUFFIX")
        if (tmpFile.exists()) tmpFile.delete()
        return try {
            copyStream(stream, tmpFile)
            val valid = validate(tmpFile)
            if (valid.isFailure) { tmpFile.delete(); return valid }
            atomicReplaceValidatedTemp(tmpFile, targetFile).onSuccess { onInstalled(targetFile) }
        } catch (t: Throwable) {
            tmpFile.delete(); Result.failure(t)
        }
    }

    private fun importSqliteStreamForState(
        fileName: String,
        stream: InputStream,
        targets: ImportTargets,
        language: AppLanguage,
        extrasValidator: (File) -> Boolean
    ): Result<SqlitePackDbKind> {
        val str = stringsFor(language)
        targets.stateDir.mkdirs()
        val tmpFile = File(targets.stateDir, "db_incoming_${System.nanoTime()}$IMPORT_TMP_SUFFIX")
        if (tmpFile.exists()) tmpFile.delete()
        return try {
            copyStream(stream, tmpFile)
            when (val kind = classifySqlitePackDb(tmpFile, fileName, extrasValidator)) {
                SqlitePackDbKind.PLACES_DB -> atomicReplaceValidatedTemp(tmpFile, targets.placesDbFile)
                    .onSuccess { targets.onPlacesDbReplaced(targets.placesDbFile) }.map { kind }
                SqlitePackDbKind.EXTRAS_DB -> atomicReplaceValidatedTemp(tmpFile, targets.extrasDbFile).map { kind }
                SqlitePackDbKind.AMBIGUOUS -> { tmpFile.delete(); Result.failure(IllegalArgumentException(str.importErrorAmbiguousDb)) }
                SqlitePackDbKind.UNKNOWN -> { tmpFile.delete(); Result.failure(IllegalArgumentException(str.importErrorUnknownDb)) }
            }
        } catch (t: Throwable) {
            tmpFile.delete(); Result.failure(t)
        }
    }

    private fun importZipStreamForState(
        stateCode: String,
        stream: InputStream,
        targets: ImportTargets,
        language: AppLanguage,
        availableBytesProvider: (File) -> Long,
        extrasValidator: (File) -> Boolean
    ): Result<String> {
        val str = stringsFor(language)
        var importedCount = 0
        ZipInputStream(BufferedInputStream(stream)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val entryName = File(entry.name).name.lowercase()
                    if (entryName.endsWith(".pmtiles") || entryName.endsWith(".tar") ||
                        entryName.endsWith(".db") || entryName.endsWith(".sqlite")
                    ) {
                        val res = importStreamForState(
                            stateCode = stateCode, displayName = entryName, stream = NonClosingInputStream(zis),
                            targets = targets, incomingSizeBytes = entry.size.takeIf { it > 0L },
                            language = language, availableBytesProvider = availableBytesProvider, extrasValidator = extrasValidator
                        )
                        if (res.isFailure) return res
                        importedCount++
                    }
                }
                zis.closeEntry(); entry = zis.nextEntry
            }
        }
        return if (importedCount > 0) Result.success("$importedCount file(s)")
        else Result.failure(IllegalArgumentException(str.importErrorEmptyZip))
    }

    private class NonClosingInputStream(private val delegate: InputStream) : InputStream() {
        override fun read(): Int = delegate.read()
        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
        override fun close() {}
    }

    private fun copyStream(stream: InputStream, dest: File) {
        FileOutputStream(dest).use { out ->
            val buf = ByteArray(32 * 1024); var read: Int
            while (stream.read(buf).also { read = it } != -1) out.write(buf, 0, read)
            out.flush()
        }
    }

    private fun moveWithFallback(src: File, dst: File): Boolean {
        if (src.renameTo(dst)) return true
        return runCatching { src.copyTo(dst, overwrite = true); src.delete(); dst.exists() }.getOrDefault(false)
    }

    private fun hasSqliteHeader(file: File): Boolean = runCatching {
        FileInputStream(file).use { fis ->
            val header = ByteArray(16)
            fis.read(header) == 16 && String(header, Charsets.US_ASCII).startsWith("SQLite format 3")
        }
    }.getOrDefault(false)

    private fun readSqliteTableNames(file: File): Set<String>? = try {
        val conn = androidx.sqlite.driver.bundled.BundledSQLiteDriver().open(file.absolutePath)
        try {
            val stmt = conn.prepare("SELECT name FROM sqlite_master WHERE type='table'")
            try {
                val out = mutableSetOf<String>()
                while (stmt.step()) out.add(stmt.getText(0).lowercase())
                out
            } finally { stmt.close() }
        } finally { conn.close() }
    } catch (_: LinkageError) {
        runCatching {
            android.database.sqlite.SQLiteDatabase.openDatabase(
                file.absolutePath, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY
            ).use { db ->
                db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
                    val out = mutableSetOf<String>()
                    while (c.moveToNext()) out.add(c.getString(0).lowercase())
                    out
                }
            }
        }.getOrNull()
    } catch (_: Throwable) { null }
}

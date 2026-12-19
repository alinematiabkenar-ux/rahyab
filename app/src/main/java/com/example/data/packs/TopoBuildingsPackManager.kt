package com.example.data.packs

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * Isolated pack manager for optional offline Topography (`filesDir/topo_packs/`) and
 * Building Detail (`filesDir/building_packs/`) pilot packs.
 * Reuses [SafePackImportHelper] for `.bak`/`.import.tmp` recovery and atomic replacement.
 */
class TopoBuildingsPackManager(
    private val context: Context?,
    val reader: TopoBuildingsPackReader = TopoBuildingsPackReader(),
    private val topoDirOverride: File? = null,
    private val buildingsDirOverride: File? = null,
    private val availableBytesProvider: (File) -> Long = { dir ->
        runCatching { android.os.StatFs(dir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
    }
) {
    val topoDir: File get() = topoDirOverride ?: File(requireNotNull(context).filesDir, TOPO_DIR_NAME)
    val buildingsDir: File get() = buildingsDirOverride ?: File(requireNotNull(context).filesDir, BUILDINGS_DIR_NAME)

    val topoCatalogEntry: DetailPackCatalogEntry = OREGON_TOPO_CATALOG_ENTRY
    val buildingsCatalogEntry: DetailPackCatalogEntry = OREGON_BUILDINGS_CATALOG_ENTRY

    private val _installedTopoPack = MutableStateFlow<InstalledTopoPack?>(null)
    val installedTopoPack: StateFlow<InstalledTopoPack?> = _installedTopoPack.asStateFlow()

    private val _installedBuildingsPack = MutableStateFlow<InstalledBuildingsPack?>(null)
    val installedBuildingsPack: StateFlow<InstalledBuildingsPack?> = _installedBuildingsPack.asStateFlow()

    private val _busyPackId = MutableStateFlow<String?>(null)
    val busyPackId: StateFlow<String?> = _busyPackId.asStateFlow()

    private val _lastTopoError = MutableStateFlow<String?>(null)
    val lastTopoError: StateFlow<String?> = _lastTopoError.asStateFlow()

    private val _lastBuildingsError = MutableStateFlow<String?>(null)
    val lastBuildingsError: StateFlow<String?> = _lastBuildingsError.asStateFlow()

    init {
        recoverAndScan()
    }

    fun recoverAndScan(): Pair<SafePackImportHelper.StartupRecoveryReport, SafePackImportHelper.StartupRecoveryReport> {
        val topoReport = SafePackImportHelper.cleanupAndRecoverOnStartup(topoDir)
        val bldgReport = SafePackImportHelper.cleanupAndRecoverOnStartup(buildingsDir)
        reader.clearCaches()
        _installedTopoPack.value = scanFirstValid(topoDir) { reader.validateAndReadTopoMeta(it) }
        _installedBuildingsPack.value = scanFirstValid(buildingsDir) { reader.validateAndReadBuildingsMeta(it) }
        return topoReport to bldgReport
    }

    suspend fun importTopoUri(uri: Uri, expectedPackId: String = OREGON_TOPO_PACK_ID): Result<InstalledTopoPack> =
        withContext(Dispatchers.IO) {
            val ctx = context ?: return@withContext Result.failure(IllegalStateException("Context unavailable"))
            val size = SafePackImportHelper.queryUriSizeBytes(ctx, uri)
            val stream = runCatching { ctx.contentResolver.openInputStream(uri) }.getOrNull()
                ?: return@withContext Result.failure(IOException("Could not open selected topography file"))
            stream.use { importTopoStream(it, expectedPackId, size) }
        }

    fun importTopoStream(
        input: InputStream,
        expectedPackId: String = OREGON_TOPO_PACK_ID,
        incomingSizeBytes: Long? = null,
        expectedSha256: String? = null
    ): Result<InstalledTopoPack> = importIntoDir(
        dir = topoDir,
        input = input,
        expectedPackId = expectedPackId,
        incomingSizeBytes = incomingSizeBytes,
        expectedSha256 = expectedSha256,
        errorFlow = _lastTopoError,
        validate = { file, id -> reader.validateAndReadTopoMeta(file, id) },
        onInstalled = { _installedTopoPack.value = it },
        label = "topography"
    )

    suspend fun importBuildingsUri(uri: Uri, expectedPackId: String = OREGON_BUILDINGS_PACK_ID): Result<InstalledBuildingsPack> =
        withContext(Dispatchers.IO) {
            val ctx = context ?: return@withContext Result.failure(IllegalStateException("Context unavailable"))
            val size = SafePackImportHelper.queryUriSizeBytes(ctx, uri)
            val stream = runCatching { ctx.contentResolver.openInputStream(uri) }.getOrNull()
                ?: return@withContext Result.failure(IOException("Could not open selected buildings file"))
            stream.use { importBuildingsStream(it, expectedPackId, size) }
        }

    fun importBuildingsStream(
        input: InputStream,
        expectedPackId: String = OREGON_BUILDINGS_PACK_ID,
        incomingSizeBytes: Long? = null,
        expectedSha256: String? = null
    ): Result<InstalledBuildingsPack> = importIntoDir(
        dir = buildingsDir,
        input = input,
        expectedPackId = expectedPackId,
        incomingSizeBytes = incomingSizeBytes,
        expectedSha256 = expectedSha256,
        errorFlow = _lastBuildingsError,
        validate = { file, id -> reader.validateAndReadBuildingsMeta(file, id) },
        onInstalled = { _installedBuildingsPack.value = it },
        label = "building detail"
    )

    fun deleteTopoPack(packId: String = OREGON_TOPO_PACK_ID): Boolean {
        val deleted = deletePackFiles(topoDir, packId)
        reader.clearCaches()
        _installedTopoPack.value = null
        _lastTopoError.value = null
        return deleted
    }

    fun deleteBuildingsPack(packId: String = OREGON_BUILDINGS_PACK_ID): Boolean {
        val deleted = deletePackFiles(buildingsDir, packId)
        reader.clearCaches()
        _installedBuildingsPack.value = null
        _lastBuildingsError.value = null
        return deleted
    }

    private fun <T> importIntoDir(
        dir: File,
        input: InputStream,
        expectedPackId: String,
        incomingSizeBytes: Long?,
        expectedSha256: String?,
        errorFlow: MutableStateFlow<String?>,
        validate: (File, String) -> T?,
        onInstalled: (T) -> Unit,
        label: String
    ): Result<T> {
        _busyPackId.value = expectedPackId
        errorFlow.value = null
        dir.mkdirs()
        val targetFile = File(dir, "$expectedPackId.db")
        val tmpFile = File(dir, "${targetFile.name}${SafePackImportHelper.IMPORT_TMP_SUFFIX}")
        return try {
            SafePackImportHelper.checkSufficientStorage(dir, incomingSizeBytes, availableBytesProvider = availableBytesProvider)
                .onFailure { throw it }
            if (tmpFile.exists()) tmpFile.delete()
            val digest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(tmpFile).use { out ->
                val buf = ByteArray(32 * 1024)
                var read: Int
                while (input.read(buf).also { read = it } != -1) {
                    digest.update(buf, 0, read)
                    out.write(buf, 0, read)
                }
                out.flush()
            }
            if (!expectedSha256.isNullOrBlank()) {
                val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualHex.equals(expectedSha256.trim(), ignoreCase = true)) {
                    tmpFile.delete()
                    return Result.failure(IOException("Checksum mismatch for $label pack"))
                }
            }
            val validated = validate(tmpFile, expectedPackId)
            if (validated == null) {
                tmpFile.delete()
                return Result.failure(IllegalArgumentException("Invalid or unsupported $label pilot database"))
            }
            SafePackImportHelper.atomicReplaceValidatedTemp(tmpFile, targetFile)
                .onFailure { throw it }
            reader.clearCaches()
            val installed = validate(targetFile, expectedPackId)
                ?: return Result.failure(IOException("Installed $label pack failed verification"))
            onInstalled(installed)
            Result.success(installed)
        } catch (t: Throwable) {
            tmpFile.delete()
            errorFlow.value = t.message ?: "Failed to import $label pack"
            Result.failure(t)
        } finally {
            _busyPackId.value = null
        }
    }

    private fun <T> scanFirstValid(dir: File, validate: (File) -> T?): T? {
        if (!dir.exists() || !dir.isDirectory) return null
        return dir.listFiles { f -> f.isFile && f.name.endsWith(".db") }
            ?.sortedBy { it.name }
            ?.firstNotNullOfOrNull(validate)
    }

    private fun deletePackFiles(dir: File, packId: String): Boolean {
        val target = File(dir, "$packId.db")
        val bak = File(dir, "${target.name}${SafePackImportHelper.BACKUP_SUFFIX}")
        val tmp = File(dir, "${target.name}${SafePackImportHelper.IMPORT_TMP_SUFFIX}")
        var deletedAny = false
        if (target.exists() && target.delete()) deletedAny = true
        if (bak.exists()) bak.delete()
        if (tmp.exists()) tmp.delete()
        return deletedAny
    }

    companion object {
        const val TOPO_DIR_NAME = "topo_packs"
        const val BUILDINGS_DIR_NAME = "building_packs"
        const val OREGON_TOPO_PACK_ID = "or_topo_eugene_pilot"
        const val OREGON_BUILDINGS_PACK_ID = "or_buildings_eugene_pilot"

        val OREGON_TOPO_CATALOG_ENTRY = DetailPackCatalogEntry(
            packId = OREGON_TOPO_PACK_ID,
            regionId = "or",
            titleEn = "Oregon Topography Contours (Pilot)",
            titleFa = "خطوط تراز توپوگرافی اورگن (آزمایشی)",
            previewSizeBytes = 1_798_144L,
            isSample = true,
            sampleNoteEn = "Bounded Eugene foothills sample (Spencer Butte) — NOT statewide. Contour lines only (no 3D terrain mesh).",
            sampleNoteFa = "نمونه محدود تپه‌های یوجین (اسپنسر بیوت) — کل ایالت نیست. فقط خطوط تراز (بدون شبکه سه‌بعدی)."
        )

        val OREGON_BUILDINGS_CATALOG_ENTRY = DetailPackCatalogEntry(
            packId = OREGON_BUILDINGS_PACK_ID,
            regionId = "or",
            titleEn = "Oregon Building Detail (Pilot)",
            titleFa = "جزئیات ساختمان‌های اورگن (آزمایشی)",
            previewSizeBytes = 2_097_152L,
            isSample = true,
            sampleNoteEn = "Bounded Downtown Eugene & University of Oregon sample — NOT statewide. Floor-estimated or missing heights labeled honestly.",
            sampleNoteFa = "نمونه محدود مرکز یوجین و دانشگاه اورگن — کل ایالت نیست. ارتفاع تخمینی از طبقات یا نامشخص شفاف برچسب‌گذاری می‌شود."
        )
    }
}

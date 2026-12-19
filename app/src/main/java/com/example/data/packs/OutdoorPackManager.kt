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
 * Isolated pack manager for optional offline Outdoor & Forest pilot packs under `filesDir/outdoor_packs/`.
 * Never modifies core map, routing, road enhancement, imagery, or voice packs.
 * Reuses [SafePackImportHelper] for startup `.bak`/`.import.tmp` recovery and atomic replacement.
 */
class OutdoorPackManager(
    private val context: Context?,
    val reader: OutdoorPackReader = OutdoorPackReader(),
    private val packsDirOverride: File? = null,
    private val availableBytesProvider: (File) -> Long = { dir ->
        runCatching { android.os.StatFs(dir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
    }
) {
    val outdoorPacksDir: File
        get() = packsDirOverride ?: File(requireNotNull(context).filesDir, DIR_NAME)

    val catalogEntries: List<OutdoorPackCatalogEntry> = listOf(OREGON_PILOT_CATALOG_ENTRY)

    private val _installedPacks = MutableStateFlow<Map<String, InstalledOutdoorPack>>(emptyMap())
    val installedPacks: StateFlow<Map<String, InstalledOutdoorPack>> = _installedPacks.asStateFlow()

    private val _busyPackId = MutableStateFlow<String?>(null)
    val busyPackId: StateFlow<String?> = _busyPackId.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    init {
        recoverAndScan()
    }

    fun recoverAndScan(): SafePackImportHelper.StartupRecoveryReport {
        val dir = outdoorPacksDir
        val report = SafePackImportHelper.cleanupAndRecoverOnStartup(dir)
        reader.clearCaches()
        val found = LinkedHashMap<String, InstalledOutdoorPack>()
        if (dir.exists() && dir.isDirectory) {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".db") }
                ?.sortedBy { it.name }
                ?.forEach { file ->
                    reader.validateAndReadMeta(file)?.let { pack ->
                        found[pack.packId] = pack
                    }
                }
        }
        _installedPacks.value = found
        return report
    }

    fun getInstalledPack(packId: String = OREGON_PILOT_PACK_ID): InstalledOutdoorPack? =
        _installedPacks.value[packId]

    fun clearError() {
        _lastError.value = null
    }

    suspend fun importLocalPackUri(uri: Uri, expectedPackId: String = OREGON_PILOT_PACK_ID): Result<InstalledOutdoorPack> =
        withContext(Dispatchers.IO) {
            val ctx = context ?: return@withContext Result.failure(IllegalStateException("Context unavailable"))
            val incomingSize = SafePackImportHelper.queryUriSizeBytes(ctx, uri)
            val stream = runCatching { ctx.contentResolver.openInputStream(uri) }.getOrNull()
                ?: return@withContext Result.failure(IOException("Could not open selected file"))
            stream.use { input ->
                importFromStream(
                    input = input,
                    expectedPackId = expectedPackId,
                    incomingSizeBytes = incomingSize
                )
            }
        }

    fun importFromStream(
        input: InputStream,
        expectedPackId: String = OREGON_PILOT_PACK_ID,
        incomingSizeBytes: Long? = null,
        expectedSha256: String? = null
    ): Result<InstalledOutdoorPack> {
        _busyPackId.value = expectedPackId
        _lastError.value = null
        val dir = outdoorPacksDir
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
                    return Result.failure(IOException("Checksum mismatch for outdoor pack"))
                }
            }

            // Validate SQLite schema, integrity, sample flag, and R*Tree parity BEFORE replacing existing pack
            val validated = reader.validateAndReadMeta(tmpFile, expectedPackId)
            if (validated == null) {
                tmpFile.delete()
                return Result.failure(IllegalArgumentException("Invalid or unsupported outdoor pilot database"))
            }

            SafePackImportHelper.atomicReplaceValidatedTemp(tmpFile, targetFile)
                .onFailure { throw it }

            reader.clearCaches()
            val installed = reader.validateAndReadMeta(targetFile, expectedPackId)
                ?: return Result.failure(IOException("Installed outdoor pack failed verification"))
            _installedPacks.value = _installedPacks.value + (installed.packId to installed)
            Result.success(installed)
        } catch (t: Throwable) {
            tmpFile.delete()
            _lastError.value = t.message ?: "Outdoor pack import failed"
            Result.failure(t)
        } finally {
            _busyPackId.value = null
        }
    }

    fun deletePack(packId: String = OREGON_PILOT_PACK_ID): Boolean {
        val dir = outdoorPacksDir
        val target = File(dir, "$packId.db")
        val bak = File(dir, "${target.name}${SafePackImportHelper.BACKUP_SUFFIX}")
        val tmp = File(dir, "${target.name}${SafePackImportHelper.IMPORT_TMP_SUFFIX}")
        var deletedAny = false
        if (target.exists() && target.delete()) deletedAny = true
        if (bak.exists()) bak.delete()
        if (tmp.exists()) tmp.delete()
        reader.clearCaches()
        val updated = LinkedHashMap(_installedPacks.value)
        if (updated.remove(packId) != null) deletedAny = true
        _installedPacks.value = updated
        return deletedAny
    }

    companion object {
        const val DIR_NAME = "outdoor_packs"
        const val OREGON_PILOT_PACK_ID = "or_outdoor_pilot"

        val OREGON_PILOT_CATALOG_ENTRY = OutdoorPackCatalogEntry(
            packId = OREGON_PILOT_PACK_ID,
            regionId = "or",
            titleEn = "Oregon Outdoor & Forest (Pilot)",
            titleFa = "جنگل و طبیعت اورگن (آزمایشی)",
            previewSizeBytes = 11_624_448L,
            isSample = true,
            sampleNoteEn = "3 bounded sample zones only (Willamette NF, BLM Bend, BLM Lakeview) — NOT statewide.",
            sampleNoteFa = "فقط ۳ محدوده نمونه (ویلامت، بند، لیک‌ویو) — کل ایالت را پوشش نمی‌دهد."
        )
    }
}

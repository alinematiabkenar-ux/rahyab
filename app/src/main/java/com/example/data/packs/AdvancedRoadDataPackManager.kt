package com.example.data.packs

import android.content.Context
import android.net.Uri
import com.example.data.online.ValidatedInternetGate
import com.example.util.CrashLogManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

enum class EnhancementDownloadStatus { IDLE, DOWNLOADING, PAUSED, VERIFYING, ERROR }

data class EnhancementDownloadState(
    val status: EnhancementDownloadStatus = EnhancementDownloadStatus.IDLE,
    val progress: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val errorMessage: String? = null
)

/**
 * Isolated manager for optional offline Advanced Road Data SQLite packs stored in
 * `filesDir/enhancement_packs`. Never touches core map/routing packs, imagery packs, or voice packs.
 */
class AdvancedRoadDataPackManager(
    context: Context,
    sqliteDriver: androidx.sqlite.SQLiteDriver = androidx.sqlite.driver.bundled.BundledSQLiteDriver()
) {

    private val appContext = context.applicationContext
    val enhancementDir: File = File(appContext.filesDir, "enhancement_packs").apply { mkdirs() }
    private val cachedManifestFile = File(enhancementDir, AdvancedRoadManifestParser.MANIFEST_FILENAME)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    val reader = AdvancedRoadDataReader(packProvider = { installedPacks.value }, sqliteDriver = sqliteDriver)

    private val _manifestEntries = MutableStateFlow<List<AdvancedRoadPackEntry>>(emptyList())
    val manifestEntries: StateFlow<List<AdvancedRoadPackEntry>> = _manifestEntries.asStateFlow()

    private val _installedPacks = MutableStateFlow<List<InstalledAdvancedRoadPack>>(emptyList())
    val installedPacks: StateFlow<List<InstalledAdvancedRoadPack>> = _installedPacks.asStateFlow()

    private val _downloadStates = MutableStateFlow<Map<String, EnhancementDownloadState>>(emptyMap())
    val downloadStates: StateFlow<Map<String, EnhancementDownloadState>> = _downloadStates.asStateFlow()

    private val _isFetchingManifest = MutableStateFlow(false)
    val isFetchingManifest: StateFlow<Boolean> = _isFetchingManifest.asStateFlow()

    private val _manifestError = MutableStateFlow<String?>(null)
    val manifestError: StateFlow<String?> = _manifestError.asStateFlow()

    private val _totalStorageBytes = MutableStateFlow(0L)
    val totalStorageBytes: StateFlow<Long> = _totalStorageBytes.asStateFlow()

    private val _packsChangedTick = MutableStateFlow(0L)
    val packsChangedTick: StateFlow<Long> = _packsChangedTick.asStateFlow()

    init {
        loadCachedManifest()
        rescanInstalledPacks()
    }

    private fun loadCachedManifest() {
        if (!cachedManifestFile.exists()) return
        runCatching {
            val parsed = AdvancedRoadManifestParser.parseManifestJson(cachedManifestFile.readText(Charsets.UTF_8))
            if (parsed.isNotEmpty()) _manifestEntries.value = parsed
        }
    }

    fun rescanInstalledPacks() {
        val dir = enhancementDir
        if (!dir.exists()) {
            _installedPacks.value = emptyList(); _totalStorageBytes.value = 0L; return
        }
        val manifestByRegion = _manifestEntries.value.associateBy { it.regionId }
        val builtInByRegion = AdvancedRoadBuiltInCatalog.defaultEntries().associateBy { it.regionId }
        val installed = mutableListOf<InstalledAdvancedRoadPack>()
        var total = 0L
        dir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val name = file.name
            if (name.endsWith("_advanced_roads.db")) {
                total += file.length()
                val validated = reader.validatePackFile(file) ?: return@forEach
                val reg = validated.regionId
                val entry = manifestByRegion[reg] ?: builtInByRegion[reg] ?: return@forEach
                installed.add(
                    InstalledAdvancedRoadPack(
                        entry = entry.copy(sizeBytes = file.length()),
                        file = file,
                        installedVersion = validated.buildVersion,
                        schemaVersion = validated.schemaVersion,
                        builtAtUtc = validated.builtAtUtc,
                        counts = validated.counts,
                        datasets = validated.datasets
                    )
                )
            } else if (name.endsWith(".part") || name.endsWith(".tmp")) {
                total += file.length()
            }
        }
        _installedPacks.value = installed.sortedBy { it.entry.regionId }
        _totalStorageBytes.value = total
        reader.clearCaches()
    }

    fun buildCatalog(owner: String, repo: String): List<AdvancedRoadPackEntry> {
        val manifestByRegion = _manifestEntries.value.associateBy { it.regionId }
        return AdvancedRoadBuiltInCatalog.defaultEntries(owner, repo).map { def ->
            val m = manifestByRegion[def.regionId]
            if (m != null) {
                m.copy(
                    coverageSummaryEn = def.coverageSummaryEn.ifEmpty { m.coverageSummaryEn },
                    coverageSummaryFa = def.coverageSummaryFa.ifEmpty { m.coverageSummaryFa }
                )
            } else def
        }
    }

    fun hasUpdateAvailable(entry: AdvancedRoadPackEntry): Boolean {
        val installed = _installedPacks.value.firstOrNull { it.entry.regionId == entry.regionId } ?: return false
        return entry.hasVerifiedManifestEntry && installed.installedVersion.isNotBlank() &&
            entry.version != installed.installedVersion
    }

    suspend fun refreshManifest(owner: String, repo: String): Result<Int> = withContext(Dispatchers.IO) {
        if (!ValidatedInternetGate.allowFetchOrDefer(appContext, ValidatedInternetGate.KEY_ENHANCEMENT_MANIFEST)) {
            _manifestError.value = null; return@withContext Result.success(_manifestEntries.value.size)
        }
        _isFetchingManifest.value = true; _manifestError.value = null
        var conn: HttpURLConnection? = null
        try {
            val url = AdvancedRoadBuiltInCatalog.buildReleaseUrl(owner, repo, AdvancedRoadManifestParser.MANIFEST_FILENAME)
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000; readTimeout = 20_000; instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val msg = if (code == 404) {
                    "No Advanced Road Data release published yet on $RELEASE_TAG (HTTP 404)."
                } else {
                    "Advanced Road Data manifest check failed (HTTP $code)"
                }
                _manifestError.value = msg
                return@withContext Result.failure(IllegalStateException(msg))
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val parsed = AdvancedRoadManifestParser.parseManifestJson(body)
            if (parsed.isNotEmpty()) {
                cachedManifestFile.writeText(body, Charsets.UTF_8)
                _manifestEntries.value = parsed
                rescanInstalledPacks()
                _packsChangedTick.value = System.currentTimeMillis()
            }
            Result.success(parsed.size)
        } catch (err: Exception) {
            val msg = err.message ?: "Failed to check Advanced Road Data updates"
            _manifestError.value = msg
            CrashLogManager.logError(appContext, "EnhancementPacks", "Manifest fetch failed", err)
            Result.failure(err)
        } finally {
            conn?.disconnect()
            _isFetchingManifest.value = false
        }
    }

    fun startDownload(
        entry: AdvancedRoadPackEntry,
        scope: CoroutineScope,
        requireWifi: Boolean,
        isWifiConnected: Boolean,
        onWifiBlocked: () -> Unit = {}
    ) {
        if (requireWifi && !isWifiConnected) {
            updateDownloadState(
                entry.id,
                EnhancementDownloadState(status = EnhancementDownloadStatus.ERROR, errorMessage = "Wi-Fi required")
            )
            onWifiBlocked(); return
        }
        if (activeJobs[entry.id]?.isActive == true) return
        activeJobs[entry.id] = scope.launch(Dispatchers.IO) { executeDownload(entry) }
    }

    fun pauseDownload(packId: String) {
        activeJobs.remove(packId)?.cancel()
        val prev = _downloadStates.value[packId] ?: EnhancementDownloadState()
        updateDownloadState(packId, prev.copy(status = EnhancementDownloadStatus.PAUSED, errorMessage = null))
    }

    fun deletePack(entry: AdvancedRoadPackEntry) {
        activeJobs.remove(entry.id)?.cancel()
        runCatching {
            File(enhancementDir, entry.filename).delete()
            File(enhancementDir, "${entry.filename}.part").delete()
            enhancementDir.listFiles()?.filter { it.name.startsWith("${entry.filename}.") }?.forEach { it.delete() }
        }
        _downloadStates.value = _downloadStates.value - entry.id
        rescanInstalledPacks()
        _packsChangedTick.value = System.currentTimeMillis()
    }

    suspend fun importLocalPack(regionId: String, uri: Uri): Result<InstalledAdvancedRoadPack> =
        withContext(Dispatchers.IO) {
            val normRegion = regionId.trim().lowercase()
            val stagingFile = File(enhancementDir, "${normRegion}_advanced_roads.db.import.tmp")
            stagingFile.delete()
            try {
                appContext.contentResolver.openInputStream(uri)?.use { ins ->
                    FileOutputStream(stagingFile).use { outs ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = ins.read(buf)
                            if (n == -1) break
                            outs.write(buf, 0, n)
                        }
                        outs.flush()
                    }
                } ?: return@withContext Result.failure(IllegalStateException("Unable to read selected file"))

                val validated = reader.validatePackFile(stagingFile)
                    ?: return@withContext Result.failure(IllegalStateException("Invalid or corrupt Advanced Road Data SQLite pack"))
                if (validated.regionId != normRegion) {
                    return@withContext Result.failure(
                        IllegalStateException("Selected pack is for '${validated.regionId}', expected '$normRegion'")
                    )
                }
                val targetFile = File(enhancementDir, "${normRegion}_advanced_roads.db")
                if (targetFile.exists()) targetFile.delete()
                if (!stagingFile.renameTo(targetFile)) {
                    stagingFile.copyTo(targetFile, overwrite = true); stagingFile.delete()
                }
                rescanInstalledPacks()
                _packsChangedTick.value = System.currentTimeMillis()
                val installed = _installedPacks.value.firstOrNull { it.entry.regionId == normRegion }
                    ?: return@withContext Result.failure(IllegalStateException("Imported file validation failed"))
                Result.success(installed)
            } catch (err: Exception) {
                Result.failure(err)
            } finally {
                stagingFile.delete()
            }
        }

    private suspend fun executeDownload(entry: AdvancedRoadPackEntry) {
        val targetFile = File(enhancementDir, entry.filename)
        val stagingFile = File(enhancementDir, "${entry.filename}.staging.tmp")
        try {
            val partFilesToAssemble: List<File>
            if (entry.parts.isNotEmpty()) {
                val totalKnown = entry.sizeBytes.coerceAtLeast(entry.parts.sumOf { it.sizeBytes })
                var completedBefore = 0L
                val partTargets = mutableListOf<File>()
                for (part in entry.parts) {
                    val pFile = File(enhancementDir, part.filename)
                    val pPart = File(enhancementDir, "${part.filename}.part")
                    if (!(pFile.exists() && part.sha256.isNotBlank() && ImageryPackManager.computeSha256(pFile).equals(part.sha256, true))) {
                        downloadSingleResumable(entry.id, part.downloadUrl, pPart, completedBefore, totalKnown)
                        if (part.sha256.isNotBlank() && !ImageryPackManager.computeSha256(pPart).equals(part.sha256, true)) {
                            pPart.delete(); throw IllegalStateException("Part ${part.partIndex} checksum mismatch")
                        }
                        if (pFile.exists()) pFile.delete()
                        if (!pPart.renameTo(pFile)) { pPart.copyTo(pFile, overwrite = true); pPart.delete() }
                    }
                    completedBefore += pFile.length()
                    partTargets.add(pFile)
                }
                partFilesToAssemble = partTargets
            } else {
                val dlUrl = entry.downloadUrl.ifBlank { AdvancedRoadBuiltInCatalog.buildReleaseUrl(AdvancedRoadBuiltInCatalog.DEFAULT_OWNER, AdvancedRoadBuiltInCatalog.DEFAULT_REPO, entry.filename) }
                val singlePart = File(enhancementDir, "${entry.filename}.part")
                downloadSingleResumable(entry.id, dlUrl, singlePart, 0L, entry.sizeBytes)
                partFilesToAssemble = listOf(singlePart)
            }

            updateDownloadState(entry.id, EnhancementDownloadState(EnhancementDownloadStatus.VERIFYING, 1f, entry.sizeBytes, entry.sizeBytes))
            stagingFile.delete()
            if (partFilesToAssemble.size == 1) {
                if (!partFilesToAssemble[0].renameTo(stagingFile)) {
                    partFilesToAssemble[0].copyTo(stagingFile, overwrite = true)
                    partFilesToAssemble[0].delete()
                }
            } else {
                FileOutputStream(stagingFile).use { outs ->
                    val buf = ByteArray(64 * 1024)
                    for (pf in partFilesToAssemble) {
                        pf.inputStream().use { ins ->
                            while (true) {
                                val n = ins.read(buf)
                                if (n == -1) break
                                outs.write(buf, 0, n)
                            }
                        }
                    }
                    outs.flush()
                }
                partFilesToAssemble.forEach { it.delete() }
            }

            if (entry.sha256.isNotBlank() && !ImageryPackManager.computeSha256(stagingFile).equals(entry.sha256, true)) {
                stagingFile.delete()
                updateDownloadState(entry.id, EnhancementDownloadState(EnhancementDownloadStatus.ERROR, errorMessage = "SHA-256 verification failed"))
                return
            }
            if (reader.validatePackFile(stagingFile) == null) {
                stagingFile.delete()
                updateDownloadState(entry.id, EnhancementDownloadState(EnhancementDownloadStatus.ERROR, errorMessage = "Invalid SQLite R-tree pack"))
                return
            }
            if (targetFile.exists()) targetFile.delete()
            if (!stagingFile.renameTo(targetFile)) { stagingFile.copyTo(targetFile, overwrite = true); stagingFile.delete() }
            _downloadStates.value = _downloadStates.value - entry.id
            rescanInstalledPacks()
            _packsChangedTick.value = System.currentTimeMillis()
        } catch (ce: CancellationException) {
            val cur = _downloadStates.value[entry.id] ?: EnhancementDownloadState()
            updateDownloadState(entry.id, cur.copy(status = EnhancementDownloadStatus.PAUSED, errorMessage = null))
            throw ce
        } catch (err: Exception) {
            stagingFile.delete()
            CrashLogManager.logError(appContext, "EnhancementPacks", "Download failed for ${entry.id}", err)
            updateDownloadState(entry.id, EnhancementDownloadState(status = EnhancementDownloadStatus.ERROR, errorMessage = err.message ?: "Download error"))
        } finally {
            activeJobs.remove(entry.id)
        }
    }

    private suspend fun downloadSingleResumable(
        packId: String,
        urlString: String,
        partFile: File,
        baseOffsetBytes: Long,
        totalBytesHint: Long
    ) {
        var existing = if (partFile.exists()) partFile.length() else 0L
        var expectedTotal = totalBytesHint.coerceAtLeast(0L)
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000; readTimeout = 30_000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            if (existing > 0L) setRequestProperty("Range", "bytes=$existing-")
        }
        try {
            val code = conn.responseCode
            val appendMode = when (code) {
                HttpURLConnection.HTTP_PARTIAL -> true
                HttpURLConnection.HTTP_OK -> { existing = 0L; false }
                416 -> return
                else -> throw IllegalStateException(if (code == 404) "Pack not published yet on $RELEASE_TAG (HTTP 404)" else "HTTP $code")
            }
            val contentLen = conn.contentLengthLong
            if (contentLen > 0L && expectedTotal <= 0L) {
                expectedTotal = baseOffsetBytes + if (appendMode) existing + contentLen else contentLen
            }
            var downloaded = baseOffsetBytes + existing
            var lastEmit = 0L
            val buf = ByteArray(64 * 1024)
            conn.inputStream.use { input ->
                FileOutputStream(partFile, appendMode).use { output ->
                    while (true) {
                        if (!kotlin.coroutines.coroutineContext.isActive) throw CancellationException("Paused")
                        val n = input.read(buf)
                        if (n == -1) break
                        output.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 250L) {
                            lastEmit = now
                            val p = if (expectedTotal > 0L) (downloaded.toFloat() / expectedTotal).coerceIn(0f, 0.99f) else 0f
                            updateDownloadState(packId, EnhancementDownloadState(EnhancementDownloadStatus.DOWNLOADING, p, downloaded, expectedTotal))
                        }
                    }
                    output.flush()
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun updateDownloadState(packId: String, state: EnhancementDownloadState) {
        _downloadStates.value = _downloadStates.value + (packId to state)
    }

    companion object {
        private const val RELEASE_TAG = AdvancedRoadManifestParser.RELEASE_TAG
        private const val USER_AGENT = "RahYab-Android-Enhancements/1.0"
    }
}

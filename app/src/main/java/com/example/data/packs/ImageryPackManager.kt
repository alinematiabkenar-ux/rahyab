package com.example.data.packs

import android.content.Context
import com.example.data.model.UsStatesCatalog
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
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

enum class ImageryDownloadStatus {
    IDLE,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    ERROR
}

data class ImageryDownloadState(
    val status: ImageryDownloadStatus = ImageryDownloadStatus.IDLE,
    val progress: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val errorMessage: String? = null
)

/**
 * M8: Manages optional offline USGS satellite & shaded-relief PMTiles packs in an isolated
 * `filesDir/imagery_packs` directory. Never touches state vector/routing/search packs or
 * `packs-latest`; fetches its own `imagery_manifest.json` from release tag `imagery-latest`.
 */
class ImageryPackManager(context: Context) {

    private val appContext = context.applicationContext
    val imageryDir: File = File(appContext.filesDir, "imagery_packs").apply { mkdirs() }
    private val cachedManifestFile = File(imageryDir, "imagery_manifest.json")

    private val activeJobs = ConcurrentHashMap<String, Job>()

    private val _manifestEntries = MutableStateFlow<List<ImageryPackEntry>>(emptyList())
    val manifestEntries: StateFlow<List<ImageryPackEntry>> = _manifestEntries.asStateFlow()

    private val _installedImageryPacks = MutableStateFlow<List<InstalledImageryPack>>(emptyList())
    val installedImageryPacks: StateFlow<List<InstalledImageryPack>> = _installedImageryPacks.asStateFlow()

    private val _downloadStates = MutableStateFlow<Map<String, ImageryDownloadState>>(emptyMap())
    val downloadStates: StateFlow<Map<String, ImageryDownloadState>> = _downloadStates.asStateFlow()

    private val _isFetchingManifest = MutableStateFlow(false)
    val isFetchingManifest: StateFlow<Boolean> = _isFetchingManifest.asStateFlow()

    private val _manifestError = MutableStateFlow<String?>(null)
    val manifestError: StateFlow<String?> = _manifestError.asStateFlow()

    private val _totalStorageBytes = MutableStateFlow(0L)
    val totalStorageBytes: StateFlow<Long> = _totalStorageBytes.asStateFlow()

    private val _imageryChangedTick = MutableStateFlow(0L)
    val imageryChangedTick: StateFlow<Long> = _imageryChangedTick.asStateFlow()

    init {
        loadCachedManifest()
        rescanInstalledPacks()
    }

    private fun loadCachedManifest() {
        if (!cachedManifestFile.exists()) return
        runCatching {
            val parsed = ImageryManifestParser.parseManifestJson(cachedManifestFile.readText(Charsets.UTF_8))
            if (parsed.isNotEmpty()) _manifestEntries.value = parsed
        }
    }

    fun rescanInstalledPacks() {
        val dir = imageryDir
        if (!dir.exists()) {
            _installedImageryPacks.value = emptyList()
            _totalStorageBytes.value = 0L
            return
        }
        val knownByFile = LinkedHashMap<String, ImageryPackEntry>()
        for (entry in buildDefaultAllKnownEntries()) knownByFile[entry.fileName] = entry
        for (entry in _manifestEntries.value) knownByFile[entry.fileName] = entry

        val installed = mutableListOf<InstalledImageryPack>()
        var totalBytes = 0L
        dir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val name = file.name
            if (name.endsWith(".pmtiles")) {
                if (file.length() >= PMTILES_MIN_BYTES && hasPmtilesMagic(file)) {
                    totalBytes += file.length()
                    val matched = knownByFile[name] ?: inferEntryFromFileName(name, file.length())
                    if (matched != null) {
                        installed.add(InstalledImageryPack(matched.copy(sizeBytes = file.length()), file))
                    }
                }
            } else if (name.endsWith(".pmtiles.part")) {
                totalBytes += file.length()
            }
        }
        _installedImageryPacks.value = installed.sortedBy { it.entry.id }
        _totalStorageBytes.value = totalBytes
    }

    fun buildCatalogForStates(
        installedStateCodes: Set<String>,
        owner: String,
        repo: String
    ): List<ImageryPackEntry> {
        val effectiveOwner = owner.trim().ifBlank { DEFAULT_OWNER }
        val effectiveRepo = repo.trim().ifBlank { DEFAULT_REPO }
        val normalizedStates = installedStateCodes.map { it.trim().lowercase() }.toSet()
        val manifestById = _manifestEntries.value.associateBy { it.id }

        val out = LinkedHashMap<String, ImageryPackEntry>()
        val metros = ImageryBuiltInCatalog.defaultMetros(effectiveOwner, effectiveRepo)

        for (stCode in normalizedStates) {
            val stateInfo = UsStatesCatalog.byCode[stCode]
            if (stateInfo != null) {
                val bbox = ImageryBbox(stateInfo.minLon, stateInfo.minLat, stateInfo.maxLon, stateInfo.maxLat)
                for (def in ImageryBuiltInCatalog.defaultStatePackEntries(
                    stateCode = stCode,
                    nameEn = stateInfo.nameEn,
                    nameFa = stateInfo.nameFa,
                    bbox = bbox,
                    owner = effectiveOwner,
                    repo = effectiveRepo
                )) {
                    out[def.id] = manifestById[def.id] ?: def
                }
            }
            metros.filter { it.state == stCode || (stCode == "ca" && it.state.startsWith("ca-")) }
                .forEach { m -> out[m.id] = manifestById[m.id] ?: m }
        }
        // Include any extra manifest entries matching installed states
        for (entry in _manifestEntries.value) {
            if (entry.state in normalizedStates && entry.id !in out) {
                out[entry.id] = entry
            }
        }
        return out.values.toList()
    }

    suspend fun refreshImageryManifest(owner: String, repo: String): Result<Int> = withContext(Dispatchers.IO) {
        if (!com.example.data.online.ValidatedInternetGate.allowFetchOrDefer(appContext, com.example.data.online.ValidatedInternetGate.KEY_IMAGERY_MANIFEST)) {
            _manifestError.value = null; return@withContext Result.success(_manifestEntries.value.size)
        }
        val cleanOwner = owner.trim().ifBlank { DEFAULT_OWNER }; val cleanRepo = repo.trim().ifBlank { DEFAULT_REPO }
        _isFetchingManifest.value = true; _manifestError.value = null
        try {
            val url = ImageryBuiltInCatalog.buildDefaultUrl(cleanOwner, cleanRepo, "imagery_manifest.json")
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000; readTimeout = 20_000; instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val msg = if (code == 404) {
                    "No imagery release published yet (HTTP 404). Run 'Build imagery packs' on GitHub Actions first."
                } else {
                    "Imagery manifest check failed (HTTP $code)"
                }
                _manifestError.value = msg
                return@withContext Result.failure(IllegalStateException(msg))
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            conn.disconnect()
            val parsed = ImageryManifestParser.parseManifestJson(body)
            if (parsed.isNotEmpty()) {
                cachedManifestFile.writeText(body, Charsets.UTF_8)
                _manifestEntries.value = parsed
                rescanInstalledPacks()
                _imageryChangedTick.value = System.currentTimeMillis()
            }
            Result.success(parsed.size)
        } catch (err: Exception) {
            val msg = err.message ?: "Failed to check imagery updates"
            _manifestError.value = msg
            CrashLogManager.logError(appContext, "ImageryPackManager", "Manifest fetch failed", err)
            Result.failure(err)
        } finally {
            _isFetchingManifest.value = false
        }
    }

    fun startDownload(
        entry: ImageryPackEntry,
        scope: CoroutineScope,
        requireWifi: Boolean,
        isWifiConnected: Boolean,
        onWifiBlocked: () -> Unit = {}
    ) {
        if (requireWifi && !isWifiConnected) {
            updateDownloadState(
                entry.id,
                ImageryDownloadState(
                    status = ImageryDownloadStatus.ERROR,
                    errorMessage = "Wi-Fi required for large imagery downloads"
                )
            )
            onWifiBlocked()
            return
        }
        if (activeJobs[entry.id]?.isActive == true) return
        val job = scope.launch(Dispatchers.IO) {
            executeResumableDownload(entry)
        }
        activeJobs[entry.id] = job
    }

    fun pauseDownload(packId: String) {
        activeJobs.remove(packId)?.cancel()
        val prev = _downloadStates.value[packId] ?: ImageryDownloadState()
        updateDownloadState(packId, prev.copy(status = ImageryDownloadStatus.PAUSED, errorMessage = null))
    }

    fun deletePack(entry: ImageryPackEntry) {
        activeJobs.remove(entry.id)?.cancel()
        runCatching {
            File(imageryDir, entry.fileName).delete()
            File(imageryDir, "${entry.fileName}.part").delete()
        }
        _downloadStates.value = _downloadStates.value - entry.id
        rescanInstalledPacks()
        _imageryChangedTick.value = System.currentTimeMillis()
    }

    private suspend fun executeResumableDownload(entry: ImageryPackEntry) {
        val targetFile = File(imageryDir, entry.fileName)
        val partFile = File(imageryDir, "${entry.fileName}.part")
        var existingBytes = if (partFile.exists()) partFile.length() else 0L
        var expectedTotal = entry.sizeBytes.coerceAtLeast(0L)

        updateDownloadState(
            entry.id,
            ImageryDownloadState(
                status = ImageryDownloadStatus.DOWNLOADING,
                progress = if (expectedTotal > 0L) (existingBytes.toFloat() / expectedTotal).coerceIn(0f, 0.99f) else 0f,
                downloadedBytes = existingBytes,
                totalBytes = expectedTotal
            )
        )

        var conn: HttpURLConnection? = null
        try {
            conn = (URL(entry.url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                if (existingBytes > 0L) {
                    setRequestProperty("Range", "bytes=$existingBytes-")
                }
            }
            val code = conn.responseCode
            val appendMode = when (code) {
                HttpURLConnection.HTTP_PARTIAL -> true
                HttpURLConnection.HTTP_OK -> {
                    existingBytes = 0L
                    false
                }
                416 -> {
                    // Already fully downloaded in .part
                    true
                }
                else -> {
                    val hint = if (code == 404) "Pack not built yet on imagery-latest (HTTP 404)" else "Download failed (HTTP $code)"
                    updateDownloadState(entry.id, ImageryDownloadState(status = ImageryDownloadStatus.ERROR, errorMessage = hint))
                    return
                }
            }

            if (code != 416) {
                val contentLen = conn.contentLengthLong
                if (contentLen > 0L) {
                    expectedTotal = if (appendMode) existingBytes + contentLen else contentLen
                }
                var downloaded = existingBytes
                var lastEmitMs = 0L
                val buf = ByteArray(64 * 1024)
                conn.inputStream.use { input ->
                    FileOutputStream(partFile, appendMode).use { output ->
                        while (true) {
                            if (!kotlin.coroutines.coroutineContext.isActive) {
                                throw CancellationException("Paused by user")
                            }
                            val read = input.read(buf)
                            if (read == -1) break
                            output.write(buf, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= 250L) {
                                lastEmitMs = now
                                val p = if (expectedTotal > 0L) (downloaded.toFloat() / expectedTotal).coerceIn(0f, 0.99f) else 0f
                                updateDownloadState(
                                    entry.id,
                                    ImageryDownloadState(ImageryDownloadStatus.DOWNLOADING, p, downloaded, expectedTotal)
                                )
                            }
                        }
                        output.flush()
                    }
                }
            }

            updateDownloadState(
                entry.id,
                ImageryDownloadState(ImageryDownloadStatus.VERIFYING, 1f, partFile.length(), partFile.length())
            )
            if (partFile.length() < PMTILES_MIN_BYTES || !hasPmtilesMagic(partFile)) {
                partFile.delete()
                updateDownloadState(
                    entry.id,
                    ImageryDownloadState(status = ImageryDownloadStatus.ERROR, errorMessage = "Invalid PMTiles archive")
                )
                return
            }
            if (entry.sha256.isNotBlank()) {
                val actualSha = computeSha256(partFile)
                if (!actualSha.equals(entry.sha256, ignoreCase = true)) {
                    partFile.delete()
                    updateDownloadState(
                        entry.id,
                        ImageryDownloadState(status = ImageryDownloadStatus.ERROR, errorMessage = "SHA-256 verification failed")
                    )
                    return
                }
            }

            if (targetFile.exists()) targetFile.delete()
            if (!partFile.renameTo(targetFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
            }

            _downloadStates.value = _downloadStates.value - entry.id
            rescanInstalledPacks()
            _imageryChangedTick.value = System.currentTimeMillis()
        } catch (ce: CancellationException) {
            val cur = _downloadStates.value[entry.id] ?: ImageryDownloadState()
            updateDownloadState(entry.id, cur.copy(status = ImageryDownloadStatus.PAUSED, errorMessage = null))
            throw ce
        } catch (err: Exception) {
            CrashLogManager.logError(appContext, "ImageryPackManager", "Download failed for ${entry.id}", err)
            updateDownloadState(
                entry.id,
                ImageryDownloadState(
                    status = ImageryDownloadStatus.ERROR,
                    downloadedBytes = partFile.takeIf { it.exists() }?.length() ?: 0L,
                    totalBytes = expectedTotal,
                    errorMessage = err.message ?: "Download error"
                )
            )
        } finally {
            conn?.disconnect()
            activeJobs.remove(entry.id)
        }
    }

    private fun updateDownloadState(packId: String, state: ImageryDownloadState) {
        _downloadStates.value = _downloadStates.value + (packId to state)
    }

    private fun buildDefaultAllKnownEntries(): List<ImageryPackEntry> {
        val list = mutableListOf<ImageryPackEntry>()
        for (st in UsStatesCatalog.allPackEntries) {
            val bbox = ImageryBbox(st.minLon, st.minLat, st.maxLon, st.maxLat)
            list.addAll(ImageryBuiltInCatalog.defaultStatePackEntries(st.code, st.nameEn, st.nameFa, bbox))
        }
        list.addAll(ImageryBuiltInCatalog.defaultMetros())
        return list
    }

    private fun inferEntryFromFileName(name: String, sizeBytes: Long): ImageryPackEntry? {
        return when {
            name.endsWith("_sat_base.pmtiles") -> {
                val st = name.removeSuffix("_sat_base.pmtiles")
                val info = UsStatesCatalog.byCode[st] ?: return null
                ImageryBuiltInCatalog.defaultStatePackEntries(
                    st, info.nameEn, info.nameFa, ImageryBbox(info.minLon, info.minLat, info.maxLon, info.maxLat)
                ).first().copy(sizeBytes = sizeBytes)
            }
            name.endsWith("_relief.pmtiles") -> {
                val st = name.removeSuffix("_relief.pmtiles")
                val info = UsStatesCatalog.byCode[st] ?: return null
                ImageryBuiltInCatalog.defaultStatePackEntries(
                    st, info.nameEn, info.nameFa, ImageryBbox(info.minLon, info.minLat, info.maxLon, info.maxLat)
                ).last().copy(sizeBytes = sizeBytes)
            }
            name.endsWith("_sat.pmtiles") -> {
                val metroId = name.removeSuffix("_sat.pmtiles")
                ImageryBuiltInCatalog.defaultMetros().firstOrNull { it.id == metroId }?.copy(sizeBytes = sizeBytes)
            }
            else -> null
        }
    }

    companion object {
        private const val PMTILES_MIN_BYTES = 127L
        private const val DEFAULT_OWNER = "alinematiabkenar-ux"
        private const val DEFAULT_REPO = "rahyab"
        private const val USER_AGENT = "RahYab-Android-Imagery/1.0"

        fun hasPmtilesMagic(file: File): Boolean = runCatching {
            file.inputStream().use { ins ->
                val hdr = ByteArray(7)
                if (ins.read(hdr) != 7) return@use false
                String(hdr, Charsets.US_ASCII) == "PMTiles"
            }
        }.getOrDefault(false)

        fun computeSha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            file.inputStream().use { ins ->
                while (true) {
                    val n = ins.read(buf)
                    if (n == -1) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

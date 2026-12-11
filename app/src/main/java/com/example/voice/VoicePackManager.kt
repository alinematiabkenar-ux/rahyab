package com.example.voice

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * V2: Manages on-demand offline voice packs in `filesDir/voices/<id>/`.
 * Supports resumable Wi-Fi-only downloads, `.tar.bz2` extraction via Apache Commons Compress,
 * integrity validation (`.onnx`, `tokens.txt`, `espeak-ng-data`), SHA-256 + size metadata, and deletion.
 */
class VoicePackManager(
    context: Context,
    private val voicesRootDir: File = File(context.applicationContext.filesDir, "voices"),
    private val okHttpClient: OkHttpClient = defaultClient()
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()

    private val _installedVoices = MutableStateFlow<Map<String, InstalledVoicePack>>(emptyMap())
    val installedVoices: StateFlow<Map<String, InstalledVoicePack>> = _installedVoices.asStateFlow()

    private val _downloadStates = MutableStateFlow<Map<String, VoiceDownloadState>>(emptyMap())
    val downloadStates: StateFlow<Map<String, VoiceDownloadState>> = _downloadStates.asStateFlow()

    val extraManifestRepo = ExtraVoiceManifestRepository(
        voicesRootDir = voicesRootDir, okHttpClient = okHttpClient, isOnWifiProvider = ::isOnWifi,
        onManifestUpdated = { refreshInstalledVoices() }
    )
    val extraSamplePlayer = ExtraVoiceSamplePlayer(appContext, okHttpClient, ::isOnWifi)

    @Volatile var onVoiceInstalledCallback: ((VoicePackSpec) -> Unit)? = null

    init { refreshInstalledVoices() }

    fun refreshInstalledVoices(): Map<String, InstalledVoicePack> {
        val found = LinkedHashMap<String, InstalledVoicePack>()
        if (voicesRootDir.exists() && voicesRootDir.isDirectory) {
            for (spec in VoicePackCatalog.allKnownVoices()) {
                val dir = File(voicesRootDir, spec.id)
                val valid = VoicePackValidator.validateExtractedDir(dir, spec.modelKind, voicesRootDir, spec.hasEspeakData) ?: continue
                val meta = readMetadata(dir)
                val sizeBytes = meta?.optLong("sizeBytes", 0L)?.takeIf { it > 0L } ?: dirSizeBytes(dir)
                val sha256 = meta?.optString("sha256", "").orEmpty()
                val installedAt = meta?.optLong("installedAtMs", dir.lastModified()) ?: dir.lastModified()
                found[spec.id] = InstalledVoicePack(
                    spec.id, dir, valid.modelFile, valid.tokensFile, valid.dataDir, sizeBytes, sha256, installedAt, spec.modelKind, valid.vocoderFile, valid.hasEspeakData
                )
            }
        }
        _installedVoices.value = found
        return found
    }

    fun getInstalledVoice(id: String?): InstalledVoicePack? = if (id.isNullOrBlank()) null else _installedVoices.value[id]
    fun hasAnyInstalledPersianVoice(): Boolean = VoicePackCatalog.allPersianVoices().any { _installedVoices.value.containsKey(it.id) }
    fun firstInstalledPersianVoiceId(): String? = VoicePackCatalog.allPersianVoices().firstOrNull { _installedVoices.value.containsKey(it.id) }?.id

    fun isOnWifi(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    fun downloadVoice(voiceId: String, wifiOnly: Boolean = true) {
        val spec = VoicePackCatalog.findById(voiceId) ?: return
        if (activeJobs[voiceId]?.isActive == true) return
        if (wifiOnly && !isOnWifi()) {
            setDownloadState(voiceId, VoiceDownloadState(voiceId, errorMessage = ERROR_WIFI_REQUIRED))
            return
        }
        activeJobs[voiceId] = scope.launch { runDownloadAndExtract(spec) }
    }

    fun cancelDownload(voiceId: String) {
        activeJobs.remove(voiceId)?.cancel()
        setDownloadState(voiceId, VoiceDownloadState(voiceId, isDownloading = false, isExtracting = false))
    }

    fun deleteVoice(voiceId: String): Boolean {
        cancelDownload(voiceId)
        val dir = File(voicesRootDir, voiceId)
        runCatching { File(voicesRootDir, "$voiceId.tar.bz2.part").delete() }
        val deleted = if (dir.exists()) dir.deleteRecursively() else true
        val remaining = refreshInstalledVoices()
        VoicePackMatchaSupport.cleanupVocoderIfNoMatchaInstalled(voicesRootDir, remaining)
        _downloadStates.update { it - voiceId }
        return deleted
    }

    fun installVerifiedArchive(spec: VoicePackSpec, archiveFile: File): InstalledVoicePack {
        voicesRootDir.mkdirs()
        val stagingDir = File(voicesRootDir, "${spec.id}.staging")
        val targetDir = File(voicesRootDir, spec.id)
        try {
            val sha256 = sha256Hex(archiveFile)
            if (!ExtraVoiceManifestParser.verifyExpectedSha256(sha256, spec.expectedSha256)) {
                archiveFile.delete()
                throw IllegalStateException(ExtraVoiceManifestParser.ERROR_SHA256_MISMATCH)
            }
            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()
            extractTarBz2(archiveFile, stagingDir)
            VoicePackValidator.validateExtractedDir(stagingDir, spec.modelKind, voicesRootDir, spec.hasEspeakData)
                ?: throw IllegalStateException("Invalid voice pack: missing model, tokens.txt, espeak-ng-data, or vocoder")
            val finalSize = dirSizeBytes(stagingDir)
            writeMetadata(stagingDir, finalSize, sha256, System.currentTimeMillis())
            if (targetDir.exists()) targetDir.deleteRecursively()
            if (!stagingDir.renameTo(targetDir)) {
                stagingDir.copyRecursively(targetDir, overwrite = true)
                stagingDir.deleteRecursively()
            }
            refreshInstalledVoices()
            return _installedVoices.value[spec.id] ?: throw IllegalStateException("Installed voice validation failed")
        } catch (err: Throwable) {
            stagingDir.deleteRecursively()
            throw err
        }
    }

    private suspend fun runDownloadAndExtract(spec: VoicePackSpec) {
        voicesRootDir.mkdirs()
        val partFile = File(voicesRootDir, "${spec.id}.tar.bz2.part")
        try {
            val needVocoder = spec.modelKind == VoiceModelKind.MATCHA && !VoicePackMatchaSupport.isVocoderInstalled(voicesRootDir)
            val vocoderBudget = if (needVocoder) VoicePackMatchaSupport.VOCODER_EXPECTED_BYTES else 0L
            if (needVocoder) {
                VoicePackMatchaSupport.downloadVocoderIfNeeded(voicesRootDir, okHttpClient, { scope.isActive }) { dl, tot ->
                    val combinedTotal = tot + spec.estimatedBytes
                    val frac = if (combinedTotal > 0L) (dl.toFloat() / combinedTotal).coerceIn(0f, 0.45f) else 0f
                    setDownloadState(spec.id, VoiceDownloadState(spec.id, isDownloading = true, progressFraction = frac, downloadedBytes = dl, totalBytes = combinedTotal))
                }
            }
            var existingBytes = if (partFile.exists()) partFile.length() else 0L
            setDownloadState(spec.id, VoiceDownloadState(spec.id, isDownloading = true, downloadedBytes = vocoderBudget + existingBytes, totalBytes = vocoderBudget + spec.estimatedBytes))
            val reqBuilder = Request.Builder().url(spec.downloadUrl)
            if (existingBytes > 0L) reqBuilder.header("Range", "bytes=$existingBytes-")
            okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (resp.code == 416) { /* Already downloaded */ }
                else if (!resp.isSuccessful) {
                    if (existingBytes > 0L && resp.code != 206) { partFile.delete(); existingBytes = 0L }
                    throw IllegalStateException("HTTP ${resp.code}")
                } else {
                    val append = resp.code == 206 && existingBytes > 0L
                    if (!append) existingBytes = 0L
                    val contentLen = resp.body?.contentLength()?.takeIf { it > 0L } ?: spec.estimatedBytes
                    val totalBytes = if (append) existingBytes + contentLen else contentLen
                    val bodyStream = resp.body?.byteStream() ?: throw IllegalStateException("Empty body")
                    FileOutputStream(partFile, append).use { out ->
                        val buf = ByteArray(32 * 1024); var downloaded = existingBytes; var lastEmit = 0L
                        while (scope.isActive) {
                            val read = bodyStream.read(buf); if (read < 0) break
                            out.write(buf, 0, read); downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmit >= 180L || downloaded >= totalBytes) {
                                lastEmit = now; val combDl = vocoderBudget + downloaded; val combTot = vocoderBudget + totalBytes
                                val frac = if (combTot > 0L) (combDl.toFloat() / combTot).coerceIn(0f, 0.92f) else 0f
                                setDownloadState(spec.id, VoiceDownloadState(spec.id, isDownloading = true, progressFraction = frac, downloadedBytes = combDl, totalBytes = combTot))
                            }
                        }
                    }
                }
            }
            setDownloadState(spec.id, VoiceDownloadState(spec.id, isDownloading = false, isExtracting = true, progressFraction = 0.94f, downloadedBytes = partFile.length(), totalBytes = partFile.length()))
            installVerifiedArchive(spec, partFile)
            partFile.delete()
            _downloadStates.update { it - spec.id }
            onVoiceInstalledCallback?.invoke(spec)
        } catch (ce: CancellationException) { throw ce }
        catch (err: Throwable) {
            setDownloadState(spec.id, VoiceDownloadState(spec.id, isDownloading = false, isExtracting = false, errorMessage = err.message ?: "Download failed"))
        } finally { activeJobs.remove(spec.id) }
    }

    private fun setDownloadState(voiceId: String, state: VoiceDownloadState) { _downloadStates.update { it + (voiceId to state) } }
    private fun readMetadata(dir: File): JSONObject? = File(dir, META_FILE_NAME).takeIf { it.isFile }?.let { runCatching { JSONObject(it.readText()) }.getOrNull() }

    private fun writeMetadata(dir: File, sizeBytes: Long, sha256: String, installedAtMs: Long) {
        val json = JSONObject().apply {
            put("sizeBytes", sizeBytes)
            put("sha256", sha256)
            put("installedAtMs", installedAtMs)
        }
        File(dir, META_FILE_NAME).writeText(json.toString())
    }

    companion object {
        const val ERROR_WIFI_REQUIRED = "wifi_required"
        private const val META_FILE_NAME = "voice_pack_meta.json"

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        fun extractTarBz2(archiveFile: File, destDir: File) {
            val destCanonical = destDir.canonicalPath + File.separator
            BufferedInputStream(FileInputStream(archiveFile), 64 * 1024).use { bis ->
                BZip2CompressorInputStream(bis, true).use { bzIn ->
                    TarArchiveInputStream(bzIn).use { tarIn ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            val entry = (tarIn as org.apache.commons.compress.archivers.ArchiveInputStream<*>).nextEntry ?: break
                            val outFile = File(destDir, entry.name)
                            val outCanonical = outFile.canonicalPath
                            if (!outCanonical.startsWith(destCanonical) && outCanonical != destDir.canonicalPath) {
                                throw SecurityException("Blocked path traversal entry: ${entry.name}")
                            }
                            if (entry.isDirectory) {
                                outFile.mkdirs()
                            } else {
                                outFile.parentFile?.mkdirs()
                                FileOutputStream(outFile).use { fos ->
                                    while (true) {
                                        val read = tarIn.read(buf)
                                        if (read < 0) break
                                        fos.write(buf, 0, read)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buf = ByteArray(32 * 1024)
                while (true) {
                    val read = fis.read(buf)
                    if (read < 0) break
                    md.update(buf, 0, read)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        fun dirSizeBytes(dir: File): Long =
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }
}

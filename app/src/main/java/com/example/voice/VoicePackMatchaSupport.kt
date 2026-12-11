package com.example.voice

import com.k2fsa.sherpa.onnx.OfflineTtsMatchaModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream

enum class VoiceModelKind { VITS, MATCHA }

/**
 * N1: Shared Matcha vocoder (`vocos-22khz-univ.onnx`), new Persian voice catalog definitions,
 * Matcha/VITS sherpa-onnx model config builder, and vocoder lifecycle management.
 */
object VoicePackMatchaSupport {
    const val VOCODER_DIR_NAME = "_vocoder"
    const val VOCODER_FILE_NAME = "vocos-22khz-univ.onnx"
    const val VOCODER_DOWNLOAD_URL =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/vocoder-models/vocos-22khz-univ.onnx"
    const val VOCODER_EXPECTED_BYTES = 53_884_024L

    const val ID_FA_GANJI = "fa-ganji"
    const val ID_FA_GANJI_ADABI = "fa-ganji-adabi"
    const val ID_FA_HAANIYE = "fa-haaniye"
    const val ID_FA_EN_MUSA = "fa-en-musa"
    const val ID_FA_EN_KHADIJAH = "fa-en-khadijah"

    fun vocoderFile(voicesRootDir: File): File =
        File(File(voicesRootDir, VOCODER_DIR_NAME), VOCODER_FILE_NAME)

    fun isVocoderInstalled(voicesRootDir: File): Boolean =
        vocoderFile(voicesRootDir).let { it.isFile && it.length() > 1024L }

    fun displayedDownloadBytes(spec: VoicePackSpec, hasInstalledMatcha: Boolean): Long =
        if (spec.modelKind == VoiceModelKind.MATCHA && !hasInstalledMatcha) {
            spec.estimatedBytes + VOCODER_EXPECTED_BYTES
        } else {
            spec.estimatedBytes
        }

    fun buildModelConfig(voice: InstalledVoicePack, lengthScale: Float, numThreads: Int): OfflineTtsModelConfig {
        val resolvedDataDir = if (voice.hasEspeakData && voice.dataDir.path.isNotBlank()) voice.dataDir.absolutePath else ""
        return if (voice.modelKind == VoiceModelKind.MATCHA) {
            val vocoderPath = voice.vocoderFile?.absolutePath.orEmpty()
            require(vocoderPath.isNotBlank()) { "Matcha voice requires shared vocoder path" }
            val matcha = OfflineTtsMatchaModelConfig(
                acousticModel = voice.modelFile.absolutePath, vocoder = vocoderPath,
                tokens = voice.tokensFile.absolutePath, dataDir = resolvedDataDir, lengthScale = lengthScale
            )
            OfflineTtsModelConfig(matcha = matcha, numThreads = numThreads, debug = false, provider = "cpu")
        } else {
            val vits = OfflineTtsVitsModelConfig(
                model = voice.modelFile.absolutePath, tokens = voice.tokensFile.absolutePath,
                dataDir = resolvedDataDir, lengthScale = lengthScale
            )
            OfflineTtsModelConfig(vits = vits, numThreads = numThreads, debug = false, provider = "cpu")
        }
    }

    /**
     * Downloads the shared Matcha vocoder once into `filesDir/voices/_vocoder/vocos-22khz-univ.onnx`.
     * Supports resumable Range downloads if interrupted.
     */
    fun downloadVocoderIfNeeded(
        voicesRootDir: File,
        okHttpClient: OkHttpClient,
        isActive: () -> Boolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File {
        val target = vocoderFile(voicesRootDir)
        if (target.isFile && target.length() > 1024L) {
            onProgress(target.length(), target.length())
            return target
        }
        target.parentFile?.mkdirs()
        val partFile = File(target.parentFile, "$VOCODER_FILE_NAME.part")
        var existingBytes = if (partFile.exists()) partFile.length() else 0L
        val reqBuilder = Request.Builder().url(VOCODER_DOWNLOAD_URL)
        if (existingBytes > 0L) reqBuilder.header("Range", "bytes=$existingBytes-")
        okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code == 416) {
                // Already complete
            } else if (!resp.isSuccessful) {
                if (existingBytes > 0L && resp.code != 206) {
                    partFile.delete(); existingBytes = 0L
                }
                throw IllegalStateException("Vocoder HTTP ${resp.code}")
            } else {
                val append = resp.code == 206 && existingBytes > 0L
                if (!append) existingBytes = 0L
                val contentLen = resp.body?.contentLength()?.takeIf { it > 0L } ?: VOCODER_EXPECTED_BYTES
                val totalBytes = if (append) existingBytes + contentLen else contentLen
                val bodyStream = resp.body?.byteStream() ?: throw IllegalStateException("Empty vocoder body")
                FileOutputStream(partFile, append).use { out ->
                    val buf = ByteArray(32 * 1024)
                    var downloaded = existingBytes
                    var lastEmit = 0L
                    while (isActive()) {
                        val read = bodyStream.read(buf)
                        if (read < 0) break
                        out.write(buf, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 180L || downloaded >= totalBytes) {
                            lastEmit = now
                            onProgress(downloaded, totalBytes)
                        }
                    }
                }
            }
        }
        if (!partFile.isFile || partFile.length() <= 1024L) {
            throw IllegalStateException("Incomplete Matcha vocoder download")
        }
        if (target.exists()) target.delete()
        if (!partFile.renameTo(target)) {
            partFile.copyTo(target, overwrite = true)
            partFile.delete()
        }
        return target
    }

    /** Deletes the shared Matcha vocoder ONLY when zero installed voices use [VoiceModelKind.MATCHA]. */
    fun cleanupVocoderIfNoMatchaInstalled(
        voicesRootDir: File,
        installedVoices: Map<String, InstalledVoicePack>
    ): Boolean {
        val anyMatchaRemaining = installedVoices.values.any { it.modelKind == VoiceModelKind.MATCHA }
        if (anyMatchaRemaining) return false
        val dir = File(voicesRootDir, VOCODER_DIR_NAME)
        return if (dir.exists()) dir.deleteRecursively() else false
    }

    fun newPersianVoiceSpecs(): Map<String, VoicePackSpec> = mapOf(
        ID_FA_GANJI to VoicePackSpec(
            id = ID_FA_GANJI,
            archiveName = "vits-piper-fa_IR-ganji-medium",
            displayNameEn = "Ganji (Persian)",
            displayNameFa = "گنجی (فارسی)",
            descriptionEn = "Clear Persian male voice",
            descriptionFa = "صدای مردانه واضح فارسی",
            language = VoicePackLanguage.PERSIAN,
            estimatedBytes = 64L * 1024L * 1024L,
            sampleTextEn = "در ۳۰۰ متری، در چراغ راهنمایی دوم به راست بپیچید به Oak Street.",
            sampleTextFa = "در ۳۰۰ متری، در چراغ راهنمایی دوم به راست بپیچید به Oak Street.",
            modelKind = VoiceModelKind.VITS
        ),
        ID_FA_GANJI_ADABI to VoicePackSpec(
            id = ID_FA_GANJI_ADABI,
            archiveName = "vits-piper-fa_IR-ganji_adabi-medium",
            displayNameEn = "Ganji Adabi (Persian)",
            displayNameFa = "گنجی ادبی (فارسی)",
            descriptionEn = "Formal literary Persian male voice",
            descriptionFa = "صدای مردانه رسمی و ادبی فارسی",
            language = VoicePackLanguage.PERSIAN,
            estimatedBytes = 64L * 1024L * 1024L,
            sampleTextEn = "در ۵۰۰ متری، از خط راست برای خروجی 194B استفاده کنید.",
            sampleTextFa = "در ۵۰۰ متری، از خط راست برای خروجی 194B استفاده کنید.",
            modelKind = VoiceModelKind.VITS
        ),
        ID_FA_EN_MUSA to VoicePackSpec(
            id = ID_FA_EN_MUSA,
            archiveName = "matcha-tts-fa_en-musa",
            displayNameEn = "Musa (Persian + English)",
            displayNameFa = "موسی (فارسی و انگلیسی)",
            descriptionEn = "Bilingual male voice (Matcha) for Persian & English",
            descriptionFa = "صدای مردانه دوزبانه (فارسی و انگلیسی)",
            language = VoicePackLanguage.BILINGUAL_FA_EN,
            estimatedBytes = 73L * 1024L * 1024L,
            sampleTextEn = "در نیم مایلی، از خط راست وارد I-5 به سمت Portland شوید.",
            sampleTextFa = "در نیم مایلی، از خط راست وارد I-5 به سمت Portland شوید.",
            modelKind = VoiceModelKind.MATCHA
        ),
        ID_FA_EN_KHADIJAH to VoicePackSpec(
            id = ID_FA_EN_KHADIJAH,
            archiveName = "matcha-tts-fa_en-khadijah",
            displayNameEn = "Khadijah (Female, Persian + English)",
            displayNameFa = "خدیجه (زن، فارسی و انگلیسی)",
            descriptionEn = "Bilingual female voice (Matcha) for Persian & English",
            descriptionFa = "صدای زنانه دوزبانه (فارسی و انگلیسی)",
            language = VoicePackLanguage.BILINGUAL_FA_EN,
            estimatedBytes = 73L * 1024L * 1024L,
            sampleTextEn = "در ۳۰۰ متری، به سمت راست بپیچید به Oak Street.",
            sampleTextFa = "در ۳۰۰ متری، به سمت راست بپیچید به Oak Street.",
            modelKind = VoiceModelKind.MATCHA
        ),
        ID_FA_HAANIYE to VoicePackSpec(
            id = ID_FA_HAANIYE,
            archiveName = "vits-mimic3-fa-haaniye_low",
            displayNameEn = "Haaniye (Female, lower quality)",
            displayNameFa = "هانیه (زن، کیفیت پایین‌تر)",
            descriptionEn = "Offline Persian female voice (lower quality)",
            descriptionFa = "صدای زنانه آفلاین فارسی (کیفیت پایین‌تر)",
            language = VoicePackLanguage.PERSIAN,
            estimatedBytes = 64L * 1024L * 1024L,
            sampleTextEn = "در ۳۰۰ متری، به سمت چپ بپیچید به 22nd Ave.",
            sampleTextFa = "در ۳۰۰ متری، به سمت چپ بپیچید به 22nd Ave.",
            modelKind = VoiceModelKind.VITS
        )
    )
}

package com.example.voice

import java.io.File

enum class VoicePackLanguage(val code: String) {
    PERSIAN("fa"), BILINGUAL_FA_EN("fa_en"), ENGLISH("en")
}

data class VoicePackSpec(
    val id: String, val archiveName: String, val displayNameEn: String, val displayNameFa: String,
    val descriptionEn: String, val descriptionFa: String, val language: VoicePackLanguage,
    val estimatedBytes: Long, val sampleTextEn: String, val sampleTextFa: String,
    val modelKind: VoiceModelKind = VoiceModelKind.VITS, val customDownloadUrl: String? = null,
    val expectedSha256: String? = null, val hasEspeakData: Boolean = true, val gender: String = "",
    val sampleUrl: String? = null, val license: String = "", val isExtraManifestVoice: Boolean = false
) {
    val downloadUrl: String get() = customDownloadUrl ?: "${VoicePackCatalog.BASE_RELEASE_URL}$archiveName.tar.bz2"
    val isPersianCapable: Boolean get() = language == VoicePackLanguage.PERSIAN || language == VoicePackLanguage.BILINGUAL_FA_EN
    val isBilingual: Boolean get() = language == VoicePackLanguage.BILINGUAL_FA_EN
}

data class ValidatedVoiceFiles(
    val modelFile: File, val tokensFile: File, val dataDir: File,
    val vocoderFile: File? = null, val hasEspeakData: Boolean = true
)

data class InstalledVoicePack(
    val id: String, val voiceDir: File, val modelFile: File, val tokensFile: File, val dataDir: File,
    val sizeBytes: Long, val sha256: String, val installedAtMs: Long,
    val modelKind: VoiceModelKind = VoiceModelKind.VITS, val vocoderFile: File? = null, val hasEspeakData: Boolean = true
)

data class VoiceDownloadState(
    val voiceId: String, val isDownloading: Boolean = false, val isExtracting: Boolean = false,
    val progressFraction: Float = 0f, val downloadedBytes: Long = 0L, val totalBytes: Long = 0L, val errorMessage: String? = null
)

object VoicePackCatalog {
    const val BASE_RELEASE_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/"

    const val ID_FA_GYRO = "fa-gyro"
    const val ID_FA_AMIR = "fa-amir"
    const val ID_FA_GANJI = VoicePackMatchaSupport.ID_FA_GANJI
    const val ID_FA_GANJI_ADABI = VoicePackMatchaSupport.ID_FA_GANJI_ADABI
    const val ID_FA_EN_REZA_IBRAHIM = "fa-en-reza-ibrahim"
    const val ID_FA_EN_MUSA = VoicePackMatchaSupport.ID_FA_EN_MUSA
    const val ID_FA_EN_KHADIJAH = VoicePackMatchaSupport.ID_FA_EN_KHADIJAH
    const val ID_FA_HAANIYE = VoicePackMatchaSupport.ID_FA_HAANIYE
    const val ID_EN_US = "en-us"

    private val extraSpecs = VoicePackMatchaSupport.newPersianVoiceSpecs()

    // Exact Settings order: Gyro, Amir, Ganji, Ganji Adabi, Reza & Ibrahim, Musa, Khadijah, Haaniye, then English
    val ALL_VOICES: List<VoicePackSpec> = listOf(
        VoicePackSpec(
            ID_FA_GYRO, "vits-piper-fa_IR-gyro-medium", "Gyro (Persian)", "جایرو (فارسی)",
            "Clear, crisp Persian male voice", "صدای شفاف و واضح فارسی", VoicePackLanguage.PERSIAN, 66L * 1024L * 1024L,
            "در ۳۰۰ متری، در چراغ راهنمایی دوم به راست بپیچید به Oak Street.", "در ۳۰۰ متری، در چراغ راهنمایی دوم به راست بپیچید به Oak Street."
        ),
        VoicePackSpec(
            ID_FA_AMIR, "vits-piper-fa_IR-amir-medium", "Amir (Persian)", "امیر (فارسی)",
            "Warm, natural Persian male voice", "صدای گرم و طبیعی فارسی", VoicePackLanguage.PERSIAN, 66L * 1024L * 1024L,
            "در ۵۰۰ متری، از خط راست برای خروجی 194B استفاده کنید.", "در ۵۰۰ متری، از خط راست برای خروجی 194B استفاده کنید."
        ),
        extraSpecs.getValue(ID_FA_GANJI),
        extraSpecs.getValue(ID_FA_GANJI_ADABI),
        VoicePackSpec(
            ID_FA_EN_REZA_IBRAHIM, "vits-piper-fa_en-rezahedayatfar-ibrahimwalk-medium",
            "Reza & Ibrahim (Persian + English)", "رضا و ابراهیم (دوزبانه فارسی و انگلیسی)",
            "Single bilingual voice for Persian directions with US street names",
            "صدای دوزبانه برای خواندن یکپارچه مسیر فارسی و نام خیابان‌های انگلیسی", VoicePackLanguage.BILINGUAL_FA_EN, 68L * 1024L * 1024L,
            "در نیم مایلی، از خط راست وارد I-5 به سمت Portland شوید.", "در نیم مایلی، از خط راست وارد I-5 به سمت Portland شوید."
        ),
        extraSpecs.getValue(ID_FA_EN_MUSA),
        extraSpecs.getValue(ID_FA_EN_KHADIJAH),
        extraSpecs.getValue(ID_FA_HAANIYE),
        VoicePackSpec(
            ID_EN_US, "vits-piper-en_US-lessac-medium", "Lessac (US English)", "لساک (انگلیسی آمریکایی)",
            "Natural offline US English voice", "صدای طبیعی انگلیسی آمریکایی آفلاین", VoicePackLanguage.ENGLISH, 65L * 1024L * 1024L,
            "In 500 feet, at the second traffic light, turn right onto Oak Street.", "In 500 feet, at the second traffic light, turn right onto Oak Street."
        )
    )

    val PERSIAN_VOICES: List<VoicePackSpec> = ALL_VOICES.filter { it.isPersianCapable }
    val ENGLISH_VOICES: List<VoicePackSpec> = ALL_VOICES.filter { it.language == VoicePackLanguage.ENGLISH }
    fun allKnownVoices(): List<VoicePackSpec> = ALL_VOICES + ExtraVoiceManifestRegistry.currentSpecs()
    fun allPersianVoices(): List<VoicePackSpec> = PERSIAN_VOICES + ExtraVoiceManifestRegistry.currentSpecs().filter { it.isPersianCapable }
    fun findById(id: String?): VoicePackSpec? =
        ALL_VOICES.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: ExtraVoiceManifestRegistry.findById(id)
}

object VoicePackValidator {
    fun validateExtractedDir(
        voiceDir: File, modelKind: VoiceModelKind = VoiceModelKind.VITS,
        voicesRootDir: File? = voiceDir.parentFile, requireEspeakData: Boolean = true
    ): ValidatedVoiceFiles? {
        if (!voiceDir.exists() || !voiceDir.isDirectory) return null
        val vocoder = if (modelKind == VoiceModelKind.MATCHA) {
            val root = voicesRootDir ?: return null
            VoicePackMatchaSupport.vocoderFile(root).takeIf { it.isFile && it.length() > 1024L } ?: return null
        } else null
        val candidates = buildList { add(voiceDir); voiceDir.listFiles()?.filter { it.isDirectory }?.forEach { add(it) } }
        for (dir in candidates) {
            val files = dir.listFiles() ?: continue
            val onnx = if (modelKind == VoiceModelKind.MATCHA) {
                File(dir, "model.onnx").takeIf { it.isFile && it.length() > 1024L }
                    ?: files.firstOrNull { it.isFile && it.name.endsWith(".onnx") && it.length() > 1024L }
            } else files.firstOrNull { it.isFile && it.name.endsWith(".onnx") && it.length() > 1024L }
            val tokens = File(dir, "tokens.txt").takeIf { it.isFile && it.length() > 10L }
            val dataDir = File(dir, "espeak-ng-data").takeIf { it.isDirectory && (it.list()?.isNotEmpty() == true) }
            if (onnx != null && tokens != null) {
                if (dataDir != null) return ValidatedVoiceFiles(onnx, tokens, dataDir, vocoder, hasEspeakData = true)
                if (!requireEspeakData && modelKind == VoiceModelKind.VITS) {
                    return ValidatedVoiceFiles(onnx, tokens, File(""), vocoder, hasEspeakData = false)
                }
            }
        }
        return null
    }
}

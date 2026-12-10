package com.example.voice

import java.io.File

enum class VoicePackLanguage(val code: String) {
    PERSIAN("fa"),
    BILINGUAL_FA_EN("fa_en"),
    ENGLISH("en")
}

data class VoicePackSpec(
    val id: String,
    val archiveName: String,
    val displayNameEn: String,
    val displayNameFa: String,
    val descriptionEn: String,
    val descriptionFa: String,
    val language: VoicePackLanguage,
    val estimatedBytes: Long,
    val sampleTextEn: String,
    val sampleTextFa: String
) {
    val downloadUrl: String
        get() = "${VoicePackCatalog.BASE_RELEASE_URL}$archiveName.tar.bz2"

    val isPersianCapable: Boolean
        get() = language == VoicePackLanguage.PERSIAN || language == VoicePackLanguage.BILINGUAL_FA_EN

    val isBilingual: Boolean
        get() = language == VoicePackLanguage.BILINGUAL_FA_EN
}

data class ValidatedVoiceFiles(
    val modelFile: File,
    val tokensFile: File,
    val dataDir: File
)

data class InstalledVoicePack(
    val id: String,
    val voiceDir: File,
    val modelFile: File,
    val tokensFile: File,
    val dataDir: File,
    val sizeBytes: Long,
    val sha256: String,
    val installedAtMs: Long
)

data class VoiceDownloadState(
    val voiceId: String,
    val isDownloading: Boolean = false,
    val isExtracting: Boolean = false,
    val progressFraction: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val errorMessage: String? = null
)

object VoicePackCatalog {
    const val BASE_RELEASE_URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/"

    const val ID_FA_GYRO = "fa-gyro"
    const val ID_FA_AMIR = "fa-amir"
    const val ID_FA_EN_REZA_IBRAHIM = "fa-en-reza-ibrahim"
    const val ID_EN_US = "en-us"

    val ALL_VOICES: List<VoicePackSpec> = listOf(
        VoicePackSpec(
            id = ID_FA_GYRO,
            archiveName = "vits-piper-fa_IR-gyro-medium",
            displayNameEn = "Gyro (Persian)",
            displayNameFa = "جایرو (فارسی)",
            descriptionEn = "Clear, crisp Persian male voice",
            descriptionFa = "صدای شفاف و واضح فارسی",
            language = VoicePackLanguage.PERSIAN,
            estimatedBytes = 66L * 1024L * 1024L,
            sampleTextEn = "در ۳۰۰ متری، در چراغ راهنمایی دوم به راست بپیچید به Oak Street.",
            sampleTextFa = "در ۳۰۰ متری، در چراغ راهنمایی دوم به راست بپیچید به Oak Street."
        ),
        VoicePackSpec(
            id = ID_FA_AMIR,
            archiveName = "vits-piper-fa_IR-amir-medium",
            displayNameEn = "Amir (Persian)",
            displayNameFa = "امیر (فارسی)",
            descriptionEn = "Warm, natural Persian male voice",
            descriptionFa = "صدای گرم و طبیعی فارسی",
            language = VoicePackLanguage.PERSIAN,
            estimatedBytes = 66L * 1024L * 1024L,
            sampleTextEn = "در ۵۰۰ متری، از خط راست برای خروجی 194B استفاده کنید.",
            sampleTextFa = "در ۵۰۰ متری، از خط راست برای خروجی 194B استفاده کنید."
        ),
        VoicePackSpec(
            id = ID_FA_EN_REZA_IBRAHIM,
            archiveName = "vits-piper-fa_en-rezahedayatfar-ibrahimwalk-medium",
            displayNameEn = "Reza & Ibrahim (Persian + English)",
            displayNameFa = "رضا و ابراهیم (دوزبانه فارسی و انگلیسی)",
            descriptionEn = "Single bilingual voice for Persian directions with US street names",
            descriptionFa = "صدای دوزبانه برای خواندن یکپارچه مسیر فارسی و نام خیابان‌های انگلیسی",
            language = VoicePackLanguage.BILINGUAL_FA_EN,
            estimatedBytes = 68L * 1024L * 1024L,
            sampleTextEn = "در نیم مایلی، از خط راست وارد I-5 به سمت Portland شوید.",
            sampleTextFa = "در نیم مایلی، از خط راست وارد I-5 به سمت Portland شوید."
        ),
        VoicePackSpec(
            id = ID_EN_US,
            archiveName = "vits-piper-en_US-lessac-medium",
            displayNameEn = "Lessac (US English)",
            displayNameFa = "لساک (انگلیسی آمریکایی)",
            descriptionEn = "Natural offline US English voice",
            descriptionFa = "صدای طبیعی انگلیسی آمریکایی آفلاین",
            language = VoicePackLanguage.ENGLISH,
            estimatedBytes = 65L * 1024L * 1024L,
            sampleTextEn = "In 500 feet, at the second traffic light, turn right onto Oak Street.",
            sampleTextFa = "In 500 feet, at the second traffic light, turn right onto Oak Street."
        )
    )

    val PERSIAN_VOICES: List<VoicePackSpec> = ALL_VOICES.filter { it.isPersianCapable }
    val ENGLISH_VOICES: List<VoicePackSpec> = ALL_VOICES.filter { it.language == VoicePackLanguage.ENGLISH }

    fun findById(id: String?): VoicePackSpec? =
        ALL_VOICES.firstOrNull { it.id.equals(id, ignoreCase = true) }
}

object VoicePackValidator {
    fun validateExtractedDir(voiceDir: File): ValidatedVoiceFiles? {
        if (!voiceDir.exists() || !voiceDir.isDirectory) return null
        val candidates = buildList {
            add(voiceDir)
            voiceDir.listFiles()?.filter { it.isDirectory }?.forEach { add(it) }
        }
        for (dir in candidates) {
            val onnx = dir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".onnx") && it.length() > 1024L }
            val tokens = File(dir, "tokens.txt").takeIf { it.isFile && it.length() > 10L }
            val dataDir = File(dir, "espeak-ng-data").takeIf { it.isDirectory && (it.list()?.isNotEmpty() == true) }
            if (onnx != null && tokens != null && dataDir != null) {
                return ValidatedVoiceFiles(modelFile = onnx, tokensFile = tokens, dataDir = dataDir)
            }
        }
        return null
    }
}

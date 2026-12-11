package com.example

import com.example.data.preferences.VoiceEngineMode
import com.example.data.preferences.VoicePreferencesConfig
import com.example.i18n.AppLanguage
import com.example.voice.EnglishToPersianTransliterator
import com.example.voice.InstalledVoicePack
import com.example.voice.MixedLanguagePcmStitcher
import com.example.voice.OfflineSynthesizerBackend
import com.example.voice.OfflineVoiceCoordinator
import com.example.voice.SpeechTextNormalizer
import com.example.voice.SynthesizedPcm
import com.example.voice.TranslitDictionary
import com.example.voice.VoiceDiagnosticsStore
import com.example.voice.VoiceModelKind
import com.example.voice.VoicePackCatalog
import com.example.voice.VoicePackManager
import com.example.voice.VoicePackMatchaSupport
import com.example.voice.VoicePackValidator
import com.example.voice.VoiceSelfTest
import com.example.voice.VoiceSelfTestResult
import com.example.voice.VoiceSelfTestStatus
import com.example.voice.VoiceTranslitDiagnosticsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * F4: Unit tests covering CARVOICE2 voice items F3 (Persian voice fallback),
 * T1 (English-to-Persian street-name transliteration), and N1 (five new Persian voices + Matcha).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CarVoice2VoiceTest {

    @Before
    fun setUp() {
        VoiceDiagnosticsStore.clearForTest()
        VoiceTranslitDiagnosticsStore.clearForTest()
    }

    // --- F3: Persian voice fallback ---

    @Test
    fun f3_failedSelectedVoiceFallsBackToPassingOrUntestedAndPreservesSelection() {
        val context = RuntimeEnvironment.getApplication()
        val tempRoot = Files.createTempDirectory("rahyab_f3_fallback").toFile()
        try {
            installFakeVitsPack(tempRoot, VoicePackCatalog.ID_FA_GYRO)
            installFakeVitsPack(tempRoot, VoicePackCatalog.ID_FA_AMIR)
            val packManager = VoicePackManager(context, voicesRootDir = tempRoot)
            val okBackend = object : OfflineSynthesizerBackend {
                override fun synthesize(voice: InstalledVoicePack, text: String, speechRate: Float): SynthesizedPcm =
                    SynthesizedPcm(FloatArray(2205) { 0.1f }, 22050, 10L, 0.1, 10L)
            }
            val selfTest = VoiceSelfTest(tempRoot, okBackend)
            val switchedTo = AtomicReference<String?>(null)
            val failedCount = AtomicInteger(0)
            val coordinator = OfflineVoiceCoordinator(
                context = context, packManager = packManager,
                onAcquireDuckingFocus = {}, onReleaseDuckingFocus = {},
                backend = okBackend, selfTest = selfTest
            ).apply {
                onBuiltInPersianSwitchedOnce = { spec -> switchedTo.set(spec.id) }
                onBuiltInPersianFailedOnce = { failedCount.incrementAndGet() }
                updateConfig(VoicePreferencesConfig(engineMode = VoiceEngineMode.BUILT_IN, selectedPersianVoiceId = VoicePackCatalog.ID_FA_GYRO))
            }

            // Selected Gyro FAILS, Amir is UNTESTED -> Amir is usable fallback, saved selection stays Gyro
            selfTest.recordResultForTest(VoiceSelfTestResult(VoicePackCatalog.ID_FA_GYRO, VoiceSelfTest.SHERPA_LIB_VERSION, VoiceSelfTestStatus.FAIL, "empty"))
            val resolvedUntested = coordinator.resolveBuiltInPack(AppLanguage.PERSIAN)
            assertNotNull("Untested other voice must count as usable fallback", resolvedUntested)
            assertEquals(VoicePackCatalog.ID_FA_AMIR, resolvedUntested!!.first.id)
            assertEquals(VoicePackCatalog.ID_FA_GYRO, coordinator.currentConfig.selectedPersianVoiceId)
            assertEquals(VoicePackCatalog.ID_FA_AMIR, switchedTo.get())

            // Amir explicitly PASSES -> still uses Amir
            selfTest.recordResultForTest(VoiceSelfTestResult(VoicePackCatalog.ID_FA_AMIR, VoiceSelfTest.SHERPA_LIB_VERSION, VoiceSelfTestStatus.PASS, "", 20L))
            assertEquals(VoicePackCatalog.ID_FA_AMIR, coordinator.resolveBuiltInPack(AppLanguage.PERSIAN)?.first?.id)

            // Both Gyro and Amir FAIL -> returns null & fires one-time failure callback
            selfTest.recordResultForTest(VoiceSelfTestResult(VoicePackCatalog.ID_FA_AMIR, VoiceSelfTest.SHERPA_LIB_VERSION, VoiceSelfTestStatus.FAIL, "empty"))
            assertNull("All Persian voices FAIL must return null", coordinator.resolveBuiltInPack(AppLanguage.PERSIAN))
            assertEquals(1, failedCount.get())
            coordinator.shutdown()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    // --- T1: Street names spoken by the Persian voice ---

    @Test
    fun t1_transliteratorDictionaryRulesAndSingleCallSynthesis() {
        val smallDict = TranslitDictionary.fromMap(
            mapOf(
                "oak" to "اُک",
                "street" to "اِسْتْریت",
                "five" to "فایْو",
                "one" to "وَن",
                "twenty" to "تْوِنْتی",
                "second" to "سِکِنْد",
                "avenue" to "اَوِنو"
            )
        )

        assertEquals("اُک اِسْتْریت", EnglishToPersianTransliterator.transliterateSegment("Oak Street", smallDict))
        assertEquals("آی فایْو", EnglishToPersianTransliterator.transliterateSegment("I-5", smallDict))
        assertEquals("یو اِس وَنُ وَن", EnglishToPersianTransliterator.transliterateSegment("US-101", smallDict))
        assertEquals("تْوِنْتی سِکِنْد اَوِنو", EnglishToPersianTransliterator.transliterateSegment("22nd Ave", smallDict))
        assertEquals("اِن ای", EnglishToPersianTransliterator.transliterateSegment("NE", smallDict))

        // Unknown word -> rule-based fallback with zero Latin letters AND recorded as unknown
        val unknownFa = EnglishToPersianTransliterator.transliterateSegment("Skylark", smallDict)
        assertTrue("Fallback must produce Persian output", unknownFa.isNotBlank())
        assertFalse("Fallback must contain zero Latin letters: $unknownFa", Regex("[A-Za-z]").containsMatchIn(unknownFa))
        assertTrue(
            "Unknown word must be recorded in diagnostics",
            VoiceTranslitDiagnosticsStore.snapshot.value.unknownWords.contains("skylark")
        )

        // With "Persian voice" mode: normalized Persian sentence has zero Latin letters & stitcher makes 1 call
        val rawSentence = "در ۳۰۰ متری به سمت راست بپیچید به Oak Street"
        val normalizedFaVoice = SpeechTextNormalizer.normalize(
            text = rawSentence,
            language = AppLanguage.PERSIAN,
            hasBilingualOrEnglishVoice = false,
            transliterateLatinToPersian = true,
            translitDictionary = smallDict
        )
        assertFalse("Normalized Persian-voice text must have zero Latin letters: $normalizedFaVoice", Regex("[A-Za-z]").containsMatchIn(normalizedFaVoice))
        assertTrue(normalizedFaVoice.contains("اُک اِسْتْریت"))

        val backendCalls = AtomicInteger(0)
        val enFallbackCalls = AtomicInteger(0)
        val countingBackend = object : OfflineSynthesizerBackend {
            override fun synthesize(voice: InstalledVoicePack, text: String, speechRate: Float): SynthesizedPcm {
                backendCalls.incrementAndGet()
                return SynthesizedPcm(FloatArray(2205) { 0.2f }, 22050, 12L, 0.12, 10L)
            }
        }
        val faSpec = VoicePackCatalog.findById(VoicePackCatalog.ID_FA_AMIR)!!
        val faPack = fakePack(VoicePackCatalog.ID_FA_AMIR)
        val enPack = fakePack(VoicePackCatalog.ID_EN_US)

        val pcmSingle = MixedLanguagePcmStitcher.synthesizePersianOrMixed(
            normalizedText = normalizedFaVoice, persianSpec = faSpec, persianPack = faPack,
            englishPack = enPack, speechRate = 1.0f, backend = countingBackend,
            synthesizeEnglishFallback = { enFallbackCalls.incrementAndGet(); null }
        )
        assertNotNull(pcmSingle)
        assertEquals("Persian-voice mode must make exactly 1 backend call", 1, backendCalls.get())
        assertEquals("Persian-voice mode must not call English fallback", 0, enFallbackCalls.get())

        // With "English voice" mode: behavior unchanged (Latin preserved, stitched across Persian + English)
        backendCalls.set(0)
        val normalizedEnVoice = SpeechTextNormalizer.normalize(
            text = rawSentence,
            language = AppLanguage.PERSIAN,
            hasBilingualOrEnglishVoice = true,
            transliterateLatinToPersian = false,
            translitDictionary = smallDict
        )
        assertTrue("English-voice mode must retain Oak Street", normalizedEnVoice.contains("Oak Street"))
        val pcmMixed = MixedLanguagePcmStitcher.synthesizePersianOrMixed(
            normalizedText = normalizedEnVoice, persianSpec = faSpec, persianPack = faPack,
            englishPack = enPack, speechRate = 1.0f, backend = countingBackend
        )
        assertNotNull(pcmMixed)
        assertTrue("English-voice mode must synthesize Persian + English segments separately", backendCalls.get() >= 2)
    }

    // --- N1: Five new Persian voices + Matcha support ---

    @Test
    fun n1_catalogOrderUrlsMatchaValidationConfigAndVocoderLifecycle() {
        val expectedOrder = listOf(
            VoicePackCatalog.ID_FA_GYRO,
            VoicePackCatalog.ID_FA_AMIR,
            VoicePackCatalog.ID_FA_GANJI,
            VoicePackCatalog.ID_FA_GANJI_ADABI,
            VoicePackCatalog.ID_FA_EN_REZA_IBRAHIM,
            VoicePackCatalog.ID_FA_EN_MUSA,
            VoicePackCatalog.ID_FA_EN_KHADIJAH,
            VoicePackCatalog.ID_FA_HAANIYE
        )
        assertEquals(expectedOrder, VoicePackCatalog.PERSIAN_VOICES.map { it.id })

        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-fa_IR-ganji-medium.tar.bz2",
            VoicePackCatalog.findById(VoicePackCatalog.ID_FA_GANJI)?.downloadUrl
        )
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-fa_IR-ganji_adabi-medium.tar.bz2",
            VoicePackCatalog.findById(VoicePackCatalog.ID_FA_GANJI_ADABI)?.downloadUrl
        )
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-mimic3-fa-haaniye_low.tar.bz2",
            VoicePackCatalog.findById(VoicePackCatalog.ID_FA_HAANIYE)?.downloadUrl
        )
        val musa = VoicePackCatalog.findById(VoicePackCatalog.ID_FA_EN_MUSA)!!
        val khadijah = VoicePackCatalog.findById(VoicePackCatalog.ID_FA_EN_KHADIJAH)!!
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/matcha-tts-fa_en-musa.tar.bz2",
            musa.downloadUrl
        )
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/matcha-tts-fa_en-khadijah.tar.bz2",
            khadijah.downloadUrl
        )
        assertEquals(VoiceModelKind.MATCHA, musa.modelKind)
        assertEquals(VoiceModelKind.MATCHA, khadijah.modelKind)
        assertTrue(musa.isBilingual && khadijah.isBilingual)

        // Matcha validator requires shared vocoder
        val context = RuntimeEnvironment.getApplication()
        val tempRoot = Files.createTempDirectory("rahyab_n1_matcha").toFile()
        try {
            val musaDir = installFakeMatchaPackFiles(tempRoot, VoicePackCatalog.ID_FA_EN_MUSA)
            val khadijahDir = installFakeMatchaPackFiles(tempRoot, VoicePackCatalog.ID_FA_EN_KHADIJAH)
            assertNull(
                "Matcha pack without shared vocoder must fail validation",
                VoicePackValidator.validateExtractedDir(musaDir, VoiceModelKind.MATCHA, tempRoot)
            )

            // Place shared vocoder -> validation passes
            val vocoder = VoicePackMatchaSupport.vocoderFile(tempRoot)
            vocoder.parentFile!!.mkdirs()
            vocoder.writeBytes(ByteArray(4096) { 7 })
            val validated = VoicePackValidator.validateExtractedDir(musaDir, VoiceModelKind.MATCHA, tempRoot)
            assertNotNull("Matcha pack with shared vocoder must validate", validated)
            assertEquals(vocoder.absolutePath, validated!!.vocoderFile?.absolutePath)

            // Matcha config built with vocoder path
            val packManager = VoicePackManager(context, voicesRootDir = tempRoot)
            val installedMusa = packManager.getInstalledVoice(VoicePackCatalog.ID_FA_EN_MUSA)
            assertNotNull(installedMusa)
            assertNotNull(packManager.getInstalledVoice(VoicePackCatalog.ID_FA_EN_KHADIJAH))
            val modelConfig = VoicePackMatchaSupport.buildModelConfig(installedMusa!!, lengthScale = 1.0f, numThreads = 2)
            assertEquals(vocoder.absolutePath, modelConfig.matcha.vocoder)
            assertEquals(installedMusa.modelFile.absolutePath, modelConfig.matcha.acousticModel)
            assertEquals(installedMusa.tokensFile.absolutePath, modelConfig.matcha.tokens)
            assertEquals(installedMusa.dataDir.absolutePath, modelConfig.matcha.dataDir)

            // Deleting first Matcha voice keeps shared vocoder
            assertTrue(packManager.deleteVoice(VoicePackCatalog.ID_FA_EN_MUSA))
            assertTrue("Vocoder must stay while Khadijah is still installed", vocoder.exists())
            assertTrue(khadijahDir.exists())

            // Deleting last Matcha voice removes shared vocoder
            assertTrue(packManager.deleteVoice(VoicePackCatalog.ID_FA_EN_KHADIJAH))
            assertFalse("Vocoder must be deleted after last Matcha voice is removed", vocoder.exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    private fun installFakeVitsPack(root: File, voiceId: String): File {
        val dir = File(root, voiceId).apply { mkdirs() }
        File(dir, "$voiceId.onnx").writeBytes(ByteArray(2048) { 1 })
        File(dir, "tokens.txt").writeText("a 0\nb 1\nc 2\n")
        File(dir, "espeak-ng-data").apply { mkdirs(); File(this, "phontab").writeBytes(byteArrayOf(1, 2, 3)) }
        return dir
    }

    private fun installFakeMatchaPackFiles(root: File, voiceId: String): File {
        val dir = File(root, voiceId).apply { mkdirs() }
        File(dir, "model.onnx").writeBytes(ByteArray(2048) { 2 })
        File(dir, "tokens.txt").writeText("a 0\nb 1\nc 2\n")
        File(dir, "espeak-ng-data").apply { mkdirs(); File(this, "phontab").writeBytes(byteArrayOf(1, 2, 3)) }
        return dir
    }

    private fun fakePack(id: String) = InstalledVoicePack(
        id = id, voiceDir = File("/tmp/$id"), modelFile = File("/tmp/$id/model.onnx"),
        tokensFile = File("/tmp/$id/tokens.txt"), dataDir = File("/tmp/$id/espeak-ng-data"),
        sizeBytes = 64_000_000L, sha256 = "abc", installedAtMs = 1L
    )
}

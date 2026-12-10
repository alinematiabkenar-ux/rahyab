package com.example

import androidx.datastore.preferences.core.mutablePreferencesOf
import com.example.data.preferences.EnglishVoiceSource
import com.example.data.preferences.VoiceEngineMode
import com.example.data.preferences.VoiceLanguageOverride
import com.example.data.preferences.VoicePreferencesHelper
import com.example.i18n.AppLanguage
import com.example.navigation.SpeechPriority
import com.example.voice.InstalledVoicePack
import com.example.voice.MixedLanguagePcmStitcher
import com.example.voice.OfflineSynthesizerBackend
import com.example.voice.OfflineVoiceCoordinator
import com.example.voice.OfflineVoicePriority
import com.example.voice.OfflineVoicePriorityQueue
import com.example.voice.PcmAudioDsp
import com.example.voice.SherpaOfflineTtsEngine
import com.example.voice.SpeechTextNormalizer
import com.example.voice.SynthesizedPcm
import com.example.voice.VoiceDiagnosticsStore
import com.example.voice.VoicePackCatalog
import com.example.voice.VoicePackManager
import com.example.voice.VoicePackValidator
import com.example.voice.VoicePrerenderCache
import com.example.voice.VoiceUtteranceDiag
import com.example.voice.VoiceUtteranceStatus
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files

class OfflineVoiceTest {

    // -------------------------------------------------------------------------
    // V7: SpeechTextNormalizer (45+ test cases)
    // -------------------------------------------------------------------------

    @Test
    fun normalizer_persianDigitsUnitsOrdinalsExitsAndRoadCodes_over40Cases() {
        val faBilingualCases = listOf(
            "در ۳۰۰ متری به راست بپیچید" to "در سیصد متری به راست بپیچید",
            "در ۵۰۰ متری به چپ بپیچید" to "در پانصد متری به چپ بپیچید",
            "در ۲۵۰ فوتی بپیچید" to "در دویست و پنجاه فوتی بپیچید",
            "در ۱۲۶ متری" to "در صد و بیست و شش متری",
            "در ۱۹۴ متری" to "در صد و نود و چهار متری",
            "در ۰ متری" to "در صفر متری",
            "در ۱۰۰۰ متری" to "در هزار متری",
            "در ۱۲۳۴ متری" to "در هزار و دویست و سی و چهار متری",
            "در ۱۹ متری" to "در نوزده متری",
            "در ۱۰ متری" to "در ده متری",
            "در ۴۵ متری" to "در چهل و پنج متری",
            "در ۰.۵ مایل به راست بپیچید" to "در نیم مایل به راست بپیچید",
            "در 0.5 کیلومتر مستقیم بروید" to "در نیم کیلومتر مستقیم بروید",
            "در 500 ft به راست بپیچید" to "در پانصد فوت به راست بپیچید",
            "در 2 mi وارد خروجی شوید" to "در دو مایل وارد خروجی شوید",
            "در 300 m به چپ بپیچید" to "در سیصد متر به چپ بپیچید",
            "در 3 km مستقیم بروید" to "در سه کیلومتر مستقیم بروید",
            "در چراغ 1st بپیچید" to "در چراغ اول بپیچید",
            "در چراغ 2nd بپیچید" to "در چراغ دوم بپیچید",
            "در چراغ 3rd بپیچید" to "در چراغ سوم بپیچید",
            "در خیابان ۱م بپیچید" to "در خیابان اول بپیچید",
            "در خیابان ۲م بپیچید" to "در خیابان دوم بپیچید",
            "در خیابان ۳م بپیچید" to "در خیابان سوم بپیچید",
            "خروجی 194B را بگیرید" to "خروجی صد و نود و چهار بی را بگیرید",
            "خروجی ۵A را بگیرید" to "خروجی پنج اِی را بگیرید",
            "وارد I-5 شوید" to "وارد I five شوید",
            "وارد OR-126 شوید" to "وارد Oregon one twenty-six شوید",
            "وارد US-101 شوید" to "وارد U S one oh one شوید",
            "وارد OR-99W شوید" to "وارد Oregon ninety-nine West شوید",
            "وارد Oak St شوید" to "وارد Oak Street شوید",
            "به سمت St. Helens بروید" to "به سمت Saint Helens بروید",
            "وارد NW Burnside Ave شوید" to "وارد Northwest Burnside Avenue شوید"
        )
        for ((input, expected) in faBilingualCases) {
            assertEquals("Persian bilingual mismatch for [$input]", expected, SpeechTextNormalizer.normalize(input, AppLanguage.PERSIAN, hasBilingualOrEnglishVoice = true))
        }

        val faPersianOnlyCases = listOf(
            "وارد I-5 شوید" to "وارد آی فایو شوید",
            "وارد I-105 شوید" to "وارد آی صد و پنج شوید",
            "وارد OR-126 شوید" to "وارد اورگان صد و بیست و شش شوید",
            "وارد US-101 شوید" to "وارد یو اس صد و یک شوید",
            "وارد OR-99W شوید" to "وارد اورگان نود و نه غرب شوید",
            "وارد OR-99E شوید" to "وارد اورگان نود و نه شرق شوید",
            "وارد CA-1 شوید" to "وارد کالیفرنیا یک شوید"
        )
        for ((input, expected) in faPersianOnlyCases) {
            assertEquals("Persian-only mismatch for [$input]", expected, SpeechTextNormalizer.normalize(input, AppLanguage.PERSIAN, hasBilingualOrEnglishVoice = false))
        }

        val enCases = listOf(
            "Merge onto I-5" to "Merge onto I five",
            "Merge onto I-105" to "Merge onto I one oh five",
            "Merge onto I-205" to "Merge onto I two oh five",
            "Continue on I-84E" to "Continue on I eighty-four East",
            "Take OR-126" to "Take Oregon one twenty-six",
            "Take US-101" to "Take U S one oh one",
            "Take OR-99W" to "Take Oregon ninety-nine West",
            "Take Exit 194B" to "Take Exit one ninety-four B",
            "Turn right onto St. Helens Rd" to "Turn right onto Saint Helens Road",
            "Turn left onto St. Johns Blvd" to "Turn left onto Saint Johns Boulevard",
            "Turn right onto Oak St" to "Turn right onto Oak Street",
            "Turn right onto Main St." to "Turn right onto Main Street",
            "Turn left onto NW Glisan Ave" to "Turn left onto Northwest Glisan Avenue",
            "Turn right onto NE Sandy Blvd" to "Turn right onto Northeast Sandy Boulevard",
            "Turn left onto SW Barbur Pkwy" to "Turn left onto Southwest Barbur Parkway",
            "Turn right onto SE Powell Hwy" to "Turn right onto Southeast Powell Highway",
            "Turn left onto W 11th Ave" to "Turn left onto West 11th Avenue",
            "Turn right onto N Cedar Dr" to "Turn right onto North Cedar Drive",
            "Turn left onto E Elm Ln" to "Turn left onto East Elm Lane",
            "Turn right onto S Maple Ct" to "Turn right onto South Maple Court",
            "Turn left onto Pine Pl" to "Turn left onto Pine Place"
        )
        for ((input, expected) in enCases) {
            assertEquals("English mismatch for [$input]", expected, SpeechTextNormalizer.normalize(input, AppLanguage.ENGLISH))
        }
        assertTrue(faBilingualCases.size + faPersianOnlyCases.size + enCases.size >= 55)
    }

    // -------------------------------------------------------------------------
    // V2: Catalog URLs, .tar.bz2 extraction, validation, SHA-256 & zip-slip
    // -------------------------------------------------------------------------

    @Test
    fun catalog_hasAllVerifiedUrlsAndLanguages() {
        assertEquals(4, VoicePackCatalog.ALL_VOICES.size)
        assertEquals(3, VoicePackCatalog.PERSIAN_VOICES.size)
        assertEquals(1, VoicePackCatalog.ENGLISH_VOICES.size)
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-fa_IR-gyro-medium.tar.bz2",
            VoicePackCatalog.findById(VoicePackCatalog.ID_FA_GYRO)?.downloadUrl
        )
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-fa_IR-amir-medium.tar.bz2",
            VoicePackCatalog.findById(VoicePackCatalog.ID_FA_AMIR)?.downloadUrl
        )
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-fa_en-rezahedayatfar-ibrahimwalk-medium.tar.bz2",
            VoicePackCatalog.findById(VoicePackCatalog.ID_FA_EN_REZA_IBRAHIM)?.downloadUrl
        )
        assertEquals(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/vits-piper-en_US-lessac-medium.tar.bz2",
            VoicePackCatalog.findById(VoicePackCatalog.ID_EN_US)?.downloadUrl
        )
    }

    @Test
    fun voicePackExtraction_extractsValidTarBz2AndComputesSha256() {
        val tempRoot = Files.createTempDirectory("rahyab_voice_test").toFile()
        try {
            val archive = File(tempRoot, "test_voice.tar.bz2")
            val onnxBytes = ByteArray(2048) { (it % 127).toByte() }
            val tokensBytes = "a 0\nb 1\nc 2\nd 3\n".toByteArray()
            val espeakBytes = "phontab".toByteArray()

            FileOutputStream(archive).use { fos ->
                BZip2CompressorOutputStream(fos).use { bzos ->
                    TarArchiveOutputStream(bzos).use { tos ->
                        fun addFile(path: String, data: ByteArray) {
                            val entry = TarArchiveEntry(path).apply { size = data.size.toLong() }
                            tos.putArchiveEntry(entry)
                            tos.write(data)
                            tos.closeArchiveEntry()
                        }
                        addFile("vits-piper-fa_IR-gyro-medium/fa_IR-gyro-medium.onnx", onnxBytes)
                        addFile("vits-piper-fa_IR-gyro-medium/tokens.txt", tokensBytes)
                        addFile("vits-piper-fa_IR-gyro-medium/espeak-ng-data/phontab", espeakBytes)
                    }
                }
            }

            val dest = File(tempRoot, "extracted")
            dest.mkdirs()
            VoicePackManager.extractTarBz2(archive, dest)
            val validated = VoicePackValidator.validateExtractedDir(dest)
            assertNotNull(validated)
            assertTrue(validated!!.modelFile.name.endsWith(".onnx"))
            assertEquals("tokens.txt", validated.tokensFile.name)
            assertEquals("espeak-ng-data", validated.dataDir.name)

            val sha = VoicePackManager.sha256Hex(archive)
            assertEquals(64, sha.length)

            // Deleting tokens.txt must invalidate
            validated.tokensFile.delete()
            assertNull(VoicePackValidator.validateExtractedDir(dest))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    // -------------------------------------------------------------------------
    // V4: PCM DSP & Priority Queue
    // -------------------------------------------------------------------------

    @Test
    fun pcmAudioDsp_prepends250msSilenceFadesAndSoftLimits() {
        val sr = 22050
        val raw = FloatArray(sr) { 0.95f } // 1 sec loud signal
        val out = PcmAudioDsp.preparePcm16(raw, sr, boostDb = 6f)
        val expectedLead = (sr * 250) / 1000
        assertEquals(expectedLead + raw.size, out.size)
        for (i in 0 until expectedLead) {
            assertEquals("Leading silence must be 0 at $i", 0.toShort(), out[i])
        }
        assertEquals("Fade-in must start at 0", 0.toShort(), out[expectedLead])
        assertEquals("Fade-out must end at 0", 0.toShort(), out.last())
        assertTrue("Soft limiter must cap peaks cleanly", out.maxOf { kotlin.math.abs(it.toInt()) } <= 32767)
    }

    @Test
    fun priorityQueue_ordersStrictlyDropsStaleAndNeverPreemptsEqualOrLower() {
        var now = 1_000L
        val q = OfflineVoicePriorityQueue(clockMs = { now })
        val results = mutableListOf<Pair<String, VoiceUtteranceStatus>>()

        q.enqueue(OfflineVoicePriority.INFO, 5000L, "info", { true }, { null }, { s, _, _, _, _ -> results.add("info" to s) }, {})
        q.enqueue(OfflineVoicePriority.CRITICAL_ALERT, 5000L, "alert", { true }, { null }, { s, _, _, _, _ -> results.add("alert" to s) }, {})
        q.enqueue(OfflineVoicePriority.LANE, 5000L, "lane", { true }, { null }, { s, _, _, _, _ -> results.add("lane" to s) }, {})
        q.enqueue(OfflineVoicePriority.IMMINENT_MANEUVER, 5000L, "imminent", { true }, { null }, { s, _, _, _, _ -> results.add("imminent" to s) }, {})

        assertEquals("imminent", q.pollNextValid()?.textPreview)
        // Active is IMMINENT_MANEUVER -> must NOT preempt for equal or lower
        assertFalse(q.shouldPreemptActive(OfflineVoicePriority.IMMINENT_MANEUVER, forcePreempt = false))
        assertFalse(q.shouldPreemptActive(OfflineVoicePriority.LANE, forcePreempt = false))
        q.markActiveDone()

        assertEquals("lane", q.pollNextValid()?.textPreview)
        // Active is LANE -> IMMINENT_MANEUVER preempts, CRITICAL_ALERT & LANE do NOT
        assertTrue(q.shouldPreemptActive(OfflineVoicePriority.IMMINENT_MANEUVER, forcePreempt = false))
        assertFalse(q.shouldPreemptActive(OfflineVoicePriority.LANE, forcePreempt = false))
        assertFalse(q.shouldPreemptActive(OfflineVoicePriority.CRITICAL_ALERT, forcePreempt = false))
        q.markActiveDone()

        // Advance time past maxWaitMs so remaining queued items expire
        now += 10_000L
        assertNull(q.pollNextValid())
        assertTrue(results.any { it.first == "alert" && it.second == VoiceUtteranceStatus.DROPPED_STALE })
        assertTrue(results.any { it.first == "info" && it.second == VoiceUtteranceStatus.DROPPED_STALE })
    }

    // -------------------------------------------------------------------------
    // V5: 8-clip LRU Pre-render Cache
    // -------------------------------------------------------------------------

    @Test
    fun prerenderCache_lruEvictsAt8Entries() {
        val cache = VoicePrerenderCache(maxEntries = 8)
        val dummy = SynthesizedPcm(FloatArray(100) { 0.1f }, 22050, 12L, 0.2, 50L)
        for (i in 1..8) {
            cache.put(cache.makeKey("phrase $i", "fa-gyro", 1.0f), dummy)
        }
        assertEquals(8, cache.size())
        // Touch phrase 1 so phrase 2 becomes eldest
        assertNotNull(cache.get(cache.makeKey("phrase 1", "fa-gyro", 1.0f)))
        cache.put(cache.makeKey("phrase 9", "fa-gyro", 1.0f), dummy)
        assertEquals(8, cache.size())
        assertNotNull(cache.get(cache.makeKey("phrase 1", "fa-gyro", 1.0f)))
        assertNull(cache.get(cache.makeKey("phrase 2", "fa-gyro", 1.0f)))
    }

    // -------------------------------------------------------------------------
    // V6: Mixed-Language Resample & Stitch
    // -------------------------------------------------------------------------

    @Test
    fun mixedLanguageStitcher_bilingualWholeSentenceAndPersianOnlySplitsWithoutSendingPersianToSystem() {
        val faPack = fakeInstalledPack(VoicePackCatalog.ID_FA_GYRO)
        val bilingualPack = fakeInstalledPack(VoicePackCatalog.ID_FA_EN_REZA_IBRAHIM)
        val enPack = fakeInstalledPack(VoicePackCatalog.ID_EN_US)

        // 1. Bilingual model: single call for entire mixed sentence
        val bilingualCalls = mutableListOf<Pair<String, String>>()
        val bilingualBackend = object : OfflineSynthesizerBackend {
            override fun synthesize(voice: InstalledVoicePack, text: String, speechRate: Float): SynthesizedPcm {
                bilingualCalls.add(voice.id to text)
                return SynthesizedPcm(FloatArray(4410) { 0.2f }, 22050, 20L, 0.1, 10L)
            }
        }
        val biSpec = VoicePackCatalog.findById(VoicePackCatalog.ID_FA_EN_REZA_IBRAHIM)!!
        val biPcm = MixedLanguagePcmStitcher.synthesizePersianOrMixed(
            normalizedText = "در پانصد متری وارد Oak Street شوید.",
            persianSpec = biSpec,
            persianPack = bilingualPack,
            englishPack = null,
            speechRate = 1.0f,
            backend = bilingualBackend,
            synthesizeEnglishFallback = { throw AssertionError("Bilingual voice must never call English fallback") }
        )
        assertNotNull(biPcm)
        assertEquals(1, bilingualCalls.size)

        // 2. Persian-only voice: splits segments, resamples 16 kHz English -> 22.05 kHz, stitches with 80 ms gaps
        val faSpec = VoicePackCatalog.findById(VoicePackCatalog.ID_FA_GYRO)!!
        val faBackendCalls = mutableListOf<Pair<String, String>>()
        val enFallbackCalls = mutableListOf<String>()
        val splitBackend = object : OfflineSynthesizerBackend {
            override fun synthesize(voice: InstalledVoicePack, text: String, speechRate: Float): SynthesizedPcm {
                faBackendCalls.add(voice.id to text)
                val sr = if (voice.id == VoicePackCatalog.ID_EN_US) 16000 else 22050
                return SynthesizedPcm(FloatArray(sr / 5) { 0.25f }, sr, 15L, 0.1, 10L)
            }
        }
        val stitchedNoEnPack = MixedLanguagePcmStitcher.synthesizePersianOrMixed(
            normalizedText = "در پانصد متری وارد Oak Street شوید",
            persianSpec = faSpec,
            persianPack = faPack,
            englishPack = null,
            speechRate = 1.0f,
            backend = splitBackend,
            synthesizeEnglishFallback = { enSeg ->
                enFallbackCalls.add(enSeg)
                FloatArray(3200) { 0.15f } to 16000
            }
        )
        assertNotNull(stitchedNoEnPack)
        assertEquals(22050, stitchedNoEnPack!!.sampleRate)
        assertTrue("English fallback must ONLY receive Latin text, never Persian", enFallbackCalls.all { seg -> seg.none { it in '\u0600'..'\u06FF' } })
        assertEquals(1, enFallbackCalls.size)
        assertTrue(enFallbackCalls[0].contains("Oak Street"))
        assertEquals(2, faBackendCalls.size)

        // With built-in English pack installed, system English fallback is NOT called at all
        val stitchedWithEnPack = MixedLanguagePcmStitcher.synthesizePersianOrMixed(
            normalizedText = "در پانصد متری وارد Oak Street شوید",
            persianSpec = faSpec,
            persianPack = faPack,
            englishPack = enPack,
            speechRate = 1.0f,
            backend = splitBackend,
            synthesizeEnglishFallback = { throw AssertionError("Should use installed en-us pack instead of system TTS") }
        )
        assertNotNull(stitchedWithEnPack)
        val expectedGapSamples = (22050 * 80) / 1000
        assertTrue("Stitched PCM must include 80 ms gaps between 3 segments", stitchedWithEnPack!!.samples.size > 3 * 4400 + 2 * expectedGapSamples - 50)
    }

    // -------------------------------------------------------------------------
    // V8, V9, V11: Preferences, Language Override, Rate Clamp & Diagnostics Cap
    // -------------------------------------------------------------------------

    @Test
    fun preferences_languageOverrideAndDiagnosticsStore_workEndToEnd() {
        val prefs = mutablePreferencesOf(
            VoicePreferencesHelper.KEY_VOICE_ENGINE_MODE to VoiceEngineMode.BUILT_IN.code,
            VoicePreferencesHelper.KEY_VOICE_ENGINE_USER_SELECTED to true,
            VoicePreferencesHelper.KEY_SELECTED_PERSIAN_VOICE_ID to VoicePackCatalog.ID_FA_EN_REZA_IBRAHIM,
            VoicePreferencesHelper.KEY_ENGLISH_VOICE_SOURCE to EnglishVoiceSource.BUILT_IN.code,
            VoicePreferencesHelper.KEY_VOICE_LANGUAGE_OVERRIDE to VoiceLanguageOverride.PERSIAN.code,
            VoicePreferencesHelper.KEY_VOICE_SPEECH_RATE to 1.40f, // should clamp to 1.15f
            VoicePreferencesHelper.KEY_VOICE_BOOST_DB to 9.0f      // should clamp to 6.0f
        )
        val cfg = VoicePreferencesHelper.readVoicePreferences(prefs)
        assertEquals(VoiceEngineMode.BUILT_IN, cfg.engineMode)
        assertTrue(cfg.engineUserSelected)
        assertEquals(VoicePackCatalog.ID_FA_EN_REZA_IBRAHIM, cfg.selectedPersianVoiceId)
        assertEquals(EnglishVoiceSource.BUILT_IN, cfg.englishVoiceSource)
        assertEquals(VoiceLanguageOverride.PERSIAN, cfg.voiceLanguageOverride)
        assertEquals(1.15f, cfg.speechRate, 0.001f)
        assertEquals(6.0f, cfg.boostDb, 0.001f)

        // Independent of UI language
        assertEquals(AppLanguage.PERSIAN, VoiceLanguageOverride.PERSIAN.resolveLanguage(AppLanguage.ENGLISH))
        assertEquals(AppLanguage.ENGLISH, VoiceLanguageOverride.ENGLISH.resolveLanguage(AppLanguage.PERSIAN))
        assertEquals(AppLanguage.PERSIAN, VoiceLanguageOverride.SAME_AS_APP.resolveLanguage(AppLanguage.PERSIAN))
        assertEquals(AppLanguage.ENGLISH, VoiceLanguageOverride.SAME_AS_APP.resolveLanguage(AppLanguage.ENGLISH))

        // Priority mapping
        assertEquals(OfflineVoicePriority.IMMINENT_MANEUVER, OfflineVoiceCoordinator.mapPriority(SpeechPriority.REROUTE))
        assertEquals(OfflineVoicePriority.IMMINENT_MANEUVER, OfflineVoiceCoordinator.mapPriority(SpeechPriority.IMMINENT_MANEUVER))
        assertEquals(OfflineVoicePriority.LANE, OfflineVoiceCoordinator.mapPriority(SpeechPriority.LANE_CUE))
        assertEquals(OfflineVoicePriority.CRITICAL_ALERT, OfflineVoiceCoordinator.mapPriority(SpeechPriority.CRITICAL_ALERT))
        assertEquals(OfflineVoicePriority.INFO, OfflineVoiceCoordinator.mapPriority(SpeechPriority.LOW_PRIORITY_ALERT))

        // Sherpa lengthScale clamping
        assertEquals(1.0f, SherpaOfflineTtsEngine.speechRateToLengthScale(1.0f), 0.001f)
        assertTrue(SherpaOfflineTtsEngine.speechRateToLengthScale(0.5f) in 0.85f..1.15f)
        assertTrue(SherpaOfflineTtsEngine.speechRateToLengthScale(2.0f) in 0.85f..1.15f)

        // V11 Diagnostics ring buffer caps at 20 and records fallback
        VoiceDiagnosticsStore.clearForTest()
        VoiceDiagnosticsStore.updateActiveEngine("Built-in (sherpa-onnx)", VoicePackCatalog.ID_FA_GYRO, 410L)
        VoiceDiagnosticsStore.recordFallbackReason("test_fallback")
        for (i in 1..25) {
            VoiceDiagnosticsStore.recordUtterance(
                VoiceUtteranceDiag(i * 1000L, "utterance #$i", "Built-in", "fa-gyro", 45L, 0.18, 90L, 1200L, VoiceUtteranceStatus.COMPLETED)
            )
        }
        val snap = VoiceDiagnosticsStore.snapshot.value
        assertEquals("Built-in (sherpa-onnx)", snap.activeEngine)
        assertEquals(410L, snap.modelLoadTimeMs)
        assertEquals("test_fallback", snap.lastFallbackReason)
        assertEquals(20, snap.recentUtterances.size)
        assertEquals("utterance #25", snap.recentUtterances.first().textPreview)
        assertEquals("utterance #6", snap.recentUtterances.last().textPreview)
    }

    private fun fakeInstalledPack(id: String): InstalledVoicePack = InstalledVoicePack(
        id = id,
        voiceDir = File("/tmp/$id"),
        modelFile = File("/tmp/$id/model.onnx"),
        tokensFile = File("/tmp/$id/tokens.txt"),
        dataDir = File("/tmp/$id/espeak-ng-data"),
        sizeBytes = 64_000_000L,
        sha256 = "abc123",
        installedAtMs = 1L
    )
}

package com.example

import androidx.test.core.app.ApplicationProvider
import com.example.data.preferences.PersianStreetNameVoiceMode
import com.example.data.preferences.VoiceEngineMode
import com.example.data.preferences.VoiceLanguageOverride
import com.example.data.preferences.VoicePreferencesConfig
import com.example.i18n.AppLanguage
import com.example.navigation.SpeechPriority
import com.example.voice.ExtraVoiceManifestParser
import com.example.voice.ExtraVoiceManifestRegistry
import com.example.voice.ExtraVoiceManifestRepository
import com.example.voice.ExtraVoiceManifestState
import com.example.voice.InstalledVoicePack
import com.example.voice.OfflineSynthesizerBackend
import com.example.voice.OfflineVoiceCoordinator
import com.example.voice.SynthesizedPcm
import com.example.voice.TranslitDictionary
import com.example.voice.TranslitDictionaryHolder
import com.example.voice.TranslitDictionaryWaiter
import com.example.voice.VoiceDiagnosticsStore
import com.example.voice.VoiceModelKind
import com.example.voice.VoicePackCatalog
import com.example.voice.VoicePackLanguage
import com.example.voice.VoicePackManager
import com.example.voice.VoicePackMatchaSupport
import com.example.voice.VoicePackSpec
import com.example.voice.VoicePackValidator
import com.example.voice.VoicePrerenderCache
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
class Voice3Test {

    @Before
    fun setUp() {
        TranslitDictionaryWaiter.setTestAwaitHook(null)
        TranslitDictionaryHolder.resetForTest()
        VoiceDiagnosticsStore.clearForTest()
        ExtraVoiceManifestRegistry.clearForTest()
    }

    @After
    fun tearDown() {
        TranslitDictionaryWaiter.setTestAwaitHook(null)
        TranslitDictionaryHolder.resetForTest()
        ExtraVoiceManifestRegistry.clearForTest()
    }

    @Test
    fun d1_dictionaryNotReadyWaitsFallsBackNotCached_thenReadyRendersAndCachesWithDistinctKey() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = java.nio.file.Files.createTempDirectory("voice3_d1").toFile()
        try {
            val gyroDir = File(root, VoicePackCatalog.ID_FA_GYRO).apply { mkdirs() }
            File(gyroDir, "fa_IR-gyro-medium.onnx").writeBytes(ByteArray(2048) { 1 })
            File(gyroDir, "tokens.txt").writeText("_ 0\n^ 1\n$ 2\na 10\n")
            File(gyroDir, "espeak-ng-data").apply { mkdirs(); File(this, "phontab").writeText("ok") }

            val packManager = VoicePackManager(ctx, voicesRootDir = root)
            val synthesizedTexts = mutableListOf<String>()
            val backend = object : OfflineSynthesizerBackend {
                override fun synthesize(voice: InstalledVoicePack, text: String, speechRate: Float): SynthesizedPcm {
                    synthesizedTexts.add(text)
                    return SynthesizedPcm(FloatArray(2205) { 0.2f }, 22050, 15L, 0.15, 10L)
                }
            }
            val cache = VoicePrerenderCache()
            val waitedMsRef = AtomicLong(0L)
            TranslitDictionaryWaiter.setTestAwaitHook { limitMs ->
                waitedMsRef.set(limitMs)
                Thread.sleep(25L)
                null
            }

            val coordinator = OfflineVoiceCoordinator(
                context = ctx, packManager = packManager,
                onAcquireDuckingFocus = {}, onReleaseDuckingFocus = {},
                backend = backend, prerenderCache = cache, dictWaitTimeoutMs = 120L
            )
            coordinator.setAppLanguage(AppLanguage.PERSIAN)
            coordinator.updateConfig(
                VoicePreferencesConfig(
                    engineMode = VoiceEngineMode.BUILT_IN,
                    selectedPersianVoiceId = VoicePackCatalog.ID_FA_GYRO,
                    persianStreetNameMode = PersianStreetNameVoiceMode.PERSIAN_VOICE
                )
            )

            val rawPhrase = "به راست بپیچید به Oak Street"
            val fallbackOutcome = TranslitDictionaryWaiter.normalizeForSpeech(
                ctx, rawPhrase, AppLanguage.PERSIAN, false, true, timeoutMs = 120L
            )
            assertEquals(120L, waitedMsRef.get())
            assertTrue(fallbackOutcome.usedFallback)
            assertFalse(fallbackOutcome.dictionaryLoaded)
            assertEquals(TranslitDictionaryWaiter.DIAG_DICT_NOT_READY, VoiceDiagnosticsStore.snapshot.value.lastFallbackReason)

            // First trySpeak with dictionary not ready -> fallback used, NOT stored in pre-render cache
            val done1 = CountDownLatch(1)
            assertTrue(
                coordinator.trySpeak(
                    rawPhrase, AppLanguage.PERSIAN, SpeechPriority.IMMINENT_MANEUVER,
                    onCompleted = { done1.countDown() }, onNotConsumed = { done1.countDown() },
                    onFallbackToSystem = { done1.countDown() }
                )
            )
            assertTrue(done1.await(3, TimeUnit.SECONDS))
            assertEquals("Fallback utterance must never enter pre-render cache", 0, cache.size())
            assertEquals(1, synthesizedTexts.size)
            val fallbackSpoken = synthesizedTexts[0]

            // Now dictionary becomes ready -> same phrase renders with dictionary AND is cached
            TranslitDictionaryWaiter.setTestAwaitHook(null)
            val dict = TranslitDictionary.fromMap(mapOf("oak" to "اُک", "street" to "اِسْتْریت"))
            TranslitDictionaryHolder.setForTest(dict)

            val dictOutcome = TranslitDictionaryWaiter.normalizeForSpeech(
                ctx, rawPhrase, AppLanguage.PERSIAN, false, true, timeoutMs = 120L
            )
            assertFalse(dictOutcome.usedFallback)
            assertTrue(dictOutcome.dictionaryLoaded)
            assertTrue(dictOutcome.normalizedText.contains("اُک"))
            assertTrue(dictOutcome.normalizedText.contains("اِسْتْریت"))

            val keyFallback = cache.makeKey(dictOutcome.normalizedText, VoicePackCatalog.ID_FA_GYRO, 1.0f, "persian_voice", dictionaryLoaded = false)
            val keyLoaded = cache.makeKey(dictOutcome.normalizedText, VoicePackCatalog.ID_FA_GYRO, 1.0f, "persian_voice", dictionaryLoaded = true)
            assertNotEquals("Cache key must differ between dictionary-not-loaded and dictionary-loaded", keyFallback, keyLoaded)

            val done2 = CountDownLatch(1)
            assertTrue(
                coordinator.trySpeak(
                    rawPhrase, AppLanguage.PERSIAN, SpeechPriority.IMMINENT_MANEUVER,
                    onCompleted = { done2.countDown() }, onNotConsumed = { done2.countDown() },
                    onFallbackToSystem = { done2.countDown() }
                )
            )
            assertTrue(done2.await(3, TimeUnit.SECONDS))
            assertEquals("Dictionary-backed utterance must be cached", 1, cache.size())
            assertEquals(2, synthesizedTexts.size)
            assertNotEquals(fallbackSpoken, synthesizedTexts[1])
            assertTrue(synthesizedTexts[1].contains("اُک"))

            // Third utterance with same phrase must hit cache (no extra synthesis call)
            val done3 = CountDownLatch(1)
            assertTrue(
                coordinator.trySpeak(
                    rawPhrase, AppLanguage.PERSIAN, SpeechPriority.IMMINENT_MANEUVER,
                    onCompleted = { done3.countDown() }, onNotConsumed = { done3.countDown() },
                    onFallbackToSystem = { done3.countDown() }
                )
            )
            assertTrue(done3.await(3, TimeUnit.SECONDS))
            assertEquals("Cached dictionary utterance should avoid re-synthesis", 2, synthesizedTexts.size)

            coordinator.shutdown()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun d1_startupPreloadPolicyConditions() {
        val faBuiltInCfg = VoicePreferencesConfig(
            voiceLanguageOverride = VoiceLanguageOverride.SAME_AS_APP,
            persianStreetNameMode = PersianStreetNameVoiceMode.PERSIAN_VOICE
        )
        assertTrue(TranslitDictionaryWaiter.shouldPreloadForApp(AppLanguage.PERSIAN, faBuiltInCfg, true))
        assertFalse(TranslitDictionaryWaiter.shouldPreloadForApp(AppLanguage.ENGLISH, faBuiltInCfg, true))
        assertFalse(TranslitDictionaryWaiter.shouldPreloadForApp(AppLanguage.PERSIAN, faBuiltInCfg, false))
        assertFalse(
            TranslitDictionaryWaiter.shouldPreloadForApp(
                AppLanguage.PERSIAN,
                faBuiltInCfg.copy(persianStreetNameMode = PersianStreetNameVoiceMode.ENGLISH_VOICE),
                true
            )
        )
    }

    @Test
    fun a1_manifestParsingAndOrderingAfterBuiltInCatalog() {
        val json = """
            {
              "version": "2026-12-10",
              "voices": [
                {
                  "id": "fa-mana",
                  "displayNameEn": "Mana",
                  "displayNameFa": "مانا",
                  "gender": "unknown",
                  "kind": "VITS",
                  "url": "https://github.com/alinematiabkenar-ux/rahyab/releases/download/voices-extra/fa-mana.tar.bz2",
                  "sizeBytes": 61234567,
                  "sha256": "abc123",
                  "hasEspeakData": true,
                  "license": "MIT (data CC0-1.0)",
                  "sampleUrl": "https://github.com/alinematiabkenar-ux/rahyab/releases/download/voices-extra/sample-fa-mana.wav"
                },
                {
                  "id": "fa-karim-female1",
                  "displayNameEn": "Karim Female 1",
                  "displayNameFa": "کریم زن ۱",
                  "gender": "female",
                  "kind": "VITS",
                  "url": "https://github.com/alinematiabkenar-ux/rahyab/releases/download/voices-extra/fa-karim-female1.tar.bz2",
                  "sizeBytes": 45000000,
                  "sha256": "def456",
                  "hasEspeakData": false,
                  "license": "license not stated, personal use",
                  "sampleUrl": "https://github.com/alinematiabkenar-ux/rahyab/releases/download/voices-extra/sample-fa-karim-female1.wav"
                }
              ]
            }
        """.trimIndent()

        val parsed = ExtraVoiceManifestParser.parse(json)
        assertEquals("2026-12-10", parsed.version)
        assertEquals(2, parsed.voices.size)
        assertTrue(parsed.voices[0].hasEspeakData)
        assertFalse(parsed.voices[1].hasEspeakData)

        val specs = ExtraVoiceManifestParser.toVoicePackSpecs(parsed)
        ExtraVoiceManifestRegistry.update(specs)

        val allPersian = VoicePackCatalog.allPersianVoices()
        assertEquals(VoicePackCatalog.PERSIAN_VOICES.size + 2, allPersian.size)
        assertEquals("fa-mana", allPersian[VoicePackCatalog.PERSIAN_VOICES.size].id)
        assertEquals("fa-karim-female1", allPersian[VoicePackCatalog.PERSIAN_VOICES.size + 1].id)
        val manaSpec = VoicePackCatalog.findById("fa-mana")
        assertNotNull(manaSpec)
        assertEquals("abc123", manaSpec!!.expectedSha256)
        assertTrue(manaSpec.downloadUrl.contains("/voices-extra/fa-mana.tar.bz2"))
    }

    @Test
    fun a1_http404ReturnsEmptyStateAndOfflineUsesCachedManifest() {
        val root = java.nio.file.Files.createTempDirectory("voice3_404").toFile()
        try {
            val client404 = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(404)
                    .message("Not Found")
                    .body("".toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()
            val repo = ExtraVoiceManifestRepository(root, client404, isOnWifiProvider = { true })
            val res = repo.refreshSync()
            assertEquals(ExtraVoiceManifestState.EmptyNotPublished, res)
            assertEquals(ExtraVoiceManifestState.EmptyNotPublished, repo.state.value)

            // Write cached copy and verify offline refresh reads it without network
            File(root, ExtraVoiceManifestParser.CACHE_FILE_NAME).writeText(
                """{"version":"2026-12-10","voices":[{"id":"fa-mana","displayNameEn":"Mana","displayNameFa":"مانا","gender":"unknown","kind":"VITS","url":"https://example.com/fa-mana.tar.bz2","sizeBytes":10000000,"sha256":"00","hasEspeakData":true,"license":"MIT","sampleUrl":"https://example.com/s.wav"}]}"""
            )
            val offlineRepo = ExtraVoiceManifestRepository(root, client404, isOnWifiProvider = { false })
            val offlineState = offlineRepo.refreshSync()
            assertTrue(offlineState is ExtraVoiceManifestState.Loaded)
            val loaded = offlineState as ExtraVoiceManifestState.Loaded
            assertTrue(loaded.fromCache)
            assertEquals(1, loaded.voices.size)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun a1_sha256MismatchFailsInstallAndNoEspeakVitsValidatesWithEmptyDataDir() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = java.nio.file.Files.createTempDirectory("voice3_sha").toFile()
        try {
            val archive = File(root, "fa-karim-female1.tar.bz2")
            writeTarBz2Archive(
                archive,
                mapOf(
                    "fa-karim-female1/model.onnx" to ByteArray(2048) { 7 },
                    "fa-karim-female1/tokens.txt" to "_ 0\nا 1\nب 2\nت 3\n".toByteArray()
                )
            )
            val realSha = VoicePackManager.sha256Hex(archive)
            val badSpec = VoicePackSpec(
                id = "fa-karim-female1", archiveName = "fa-karim-female1",
                displayNameEn = "Karim Female 1", displayNameFa = "کریم زن ۱",
                descriptionEn = "Test", descriptionFa = "تست",
                language = VoicePackLanguage.PERSIAN, estimatedBytes = 10_000_000L,
                sampleTextEn = "test", sampleTextFa = "تست",
                modelKind = VoiceModelKind.VITS, customDownloadUrl = "https://example.com/a.tar.bz2",
                expectedSha256 = "0000000000000000000000000000000000000000000000000000000000000000",
                hasEspeakData = false, isExtraManifestVoice = true
            )
            ExtraVoiceManifestRegistry.update(listOf(badSpec))
            val pm = VoicePackManager(ctx, voicesRootDir = root)

            try {
                pm.installVerifiedArchive(badSpec, archive)
                fail("Expected SHA-256 mismatch to fail install")
            } catch (e: IllegalStateException) {
                assertEquals(ExtraVoiceManifestParser.ERROR_SHA256_MISMATCH, e.message)
            }
            assertNull(pm.getInstalledVoice("fa-karim-female1"))

            // Recreate archive and install with matching SHA-256 + hasEspeakData = false
            writeTarBz2Archive(
                archive,
                mapOf(
                    "fa-karim-female1/model.onnx" to ByteArray(2048) { 7 },
                    "fa-karim-female1/tokens.txt" to "_ 0\nا 1\nب 2\nت 3\n".toByteArray()
                )
            )
            val goodSpec = badSpec.copy(expectedSha256 = realSha)
            ExtraVoiceManifestRegistry.update(listOf(goodSpec))
            val installed = pm.installVerifiedArchive(goodSpec, archive)
            assertFalse(installed.hasEspeakData)

            // Validator rejects when requireEspeakData=true, accepts when requireEspeakData=false
            assertNull(VoicePackValidator.validateExtractedDir(installed.voiceDir, VoiceModelKind.VITS, root, requireEspeakData = true))
            val validated = VoicePackValidator.validateExtractedDir(installed.voiceDir, VoiceModelKind.VITS, root, requireEspeakData = false)
            assertNotNull(validated)
            assertFalse(validated!!.hasEspeakData)

            // Sherpa model config receives dataDir == ""
            val cfg = VoicePackMatchaSupport.buildModelConfig(installed, lengthScale = 1.0f, numThreads = 2)
            assertEquals("", cfg.vits.dataDir)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun writeTarBz2Archive(outFile: File, entries: Map<String, ByteArray>) {
        FileOutputStream(outFile).use { fos ->
            BufferedOutputStream(fos).use { bos ->
                BZip2CompressorOutputStream(bos).use { bzOut ->
                    for ((name, bytes) in entries) {
                        val header = ByteArray(512)
                        name.toByteArray(Charsets.UTF_8).copyInto(header, 0, 0, minOf(name.length, 100))
                        "0000644\u0000".toByteArray().copyInto(header, 100)
                        "0000000\u0000".toByteArray().copyInto(header, 108)
                        "0000000\u0000".toByteArray().copyInto(header, 116)
                        String.format("%011o\u0000", bytes.size).toByteArray().copyInto(header, 124)
                        "00000000000\u0000".toByteArray().copyInto(header, 136)
                        for (i in 148 until 156) header[i] = ' '.code.toByte()
                        header[156] = '0'.code.toByte()
                        "ustar\u000000".toByteArray().copyInto(header, 257)
                        val sum = header.sumOf { it.toInt() and 0xFF }
                        String.format("%06o\u0000 ", sum).toByteArray().copyInto(header, 148)
                        bzOut.write(header)
                        bzOut.write(bytes)
                        val pad = (512 - (bytes.size % 512)) % 512
                        if (pad > 0) bzOut.write(ByteArray(pad))
                    }
                    bzOut.write(ByteArray(1024))
                }
            }
        }
    }
}

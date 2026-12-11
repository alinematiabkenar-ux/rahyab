package com.example

import com.example.data.preferences.VoiceEngineMode
import com.example.data.preferences.VoicePreferencesConfig
import com.example.i18n.AppLanguage
import com.example.voice.InstalledVoicePack
import com.example.voice.MixedLanguagePcmStitcher
import com.example.voice.OfflineSynthesizerBackend
import com.example.voice.OfflineVoiceCoordinator
import com.example.voice.SherpaOfflineTtsEngine
import com.example.voice.SherpaTtsFactory
import com.example.voice.SherpaTtsInstance
import com.example.voice.SynthesizedPcm
import com.example.voice.VoiceDiagnosticsStore
import com.example.voice.VoicePackCatalog
import com.example.voice.VoicePackManager
import com.example.voice.VoiceSelfTest
import com.example.voice.VoiceSelfTestResult
import com.example.voice.VoiceSelfTestStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
class VoiceFixTest {

    @Test
    fun v1_buildGradleReferences1138AndNo2xAarInLibs() {
        val projectRoot = locateProjectRoot()
        val gradleFile = File(projectRoot, "app/build.gradle.kts")
        assertTrue("app/build.gradle.kts must exist", gradleFile.isFile)
        val content = gradleFile.readText()
        assertTrue(
            "app/build.gradle.kts must reference sherpa-onnx-1.13.8-arm64.aar",
            content.contains("libs/sherpa-onnx-1.13.8-arm64.aar")
        )
        assertFalse(
            "app/build.gradle.kts must not reference sherpa-onnx-2.",
            content.contains("sherpa-onnx-2.")
        )
        val libsDir = File(projectRoot, "app/libs")
        val aarFiles = libsDir.listFiles()?.map { it.name }.orEmpty()
        assertTrue("sherpa-onnx-1.13.8-arm64.aar must exist in app/libs", aarFiles.contains("sherpa-onnx-1.13.8-arm64.aar"))
        assertTrue("No sherpa-onnx-2.* file may exist in app/libs", aarFiles.none { it.startsWith("sherpa-onnx-2.") })
    }

    @Test
    fun v2_emptyGenerateOutputRecordsSherpaEmptyOutputAndReturnsNull() {
        VoiceDiagnosticsStore.clearForTest()
        val emptyFactory = SherpaTtsFactory { _, _, _ ->
            object : SherpaTtsInstance {
                override fun generate(text: String, sid: Int, speed: Float): Pair<FloatArray, Int> = FloatArray(0) to 22050
                override fun release() {}
            }
        }
        val engine = SherpaOfflineTtsEngine(ttsFactory = emptyFactory, elapsedMs = { 100L })
        val pack = fakeInstalledPack(VoicePackCatalog.ID_FA_GYRO)
        val result = engine.synthesize(pack, "مسیر آماده است برای حرکت", 1.0f)
        assertNull("Empty generate() must return null", result)
        val reason = VoiceDiagnosticsStore.snapshot.value.lastFallbackReason.orEmpty()
        assertTrue("Must record sherpa_empty_output reason, got: $reason", reason.startsWith("sherpa_empty_output"))
        assertTrue("Reason must include voice id", reason.contains(VoicePackCatalog.ID_FA_GYRO))
        engine.releaseAll()
    }

    @Test
    fun v3_mixedPersianEnglishSentenceDoesNotReloadPersianModel() {
        val loadsByVoice = mutableMapOf<String, AtomicInteger>()
        val countingFactory = SherpaTtsFactory { voice, _, _ ->
            loadsByVoice.getOrPut(voice.id) { AtomicInteger(0) }.incrementAndGet()
            object : SherpaTtsInstance {
                override fun generate(text: String, sid: Int, speed: Float): Pair<FloatArray, Int> =
                    FloatArray(2205) { 0.2f } to 22050
                override fun release() {}
            }
        }
        val engine = SherpaOfflineTtsEngine(ttsFactory = countingFactory, elapsedMs = { 100L })
        val faPack = fakeInstalledPack(VoicePackCatalog.ID_FA_GYRO)
        val enPack = fakeInstalledPack(VoicePackCatalog.ID_EN_US)
        val faSpec = VoicePackCatalog.findById(VoicePackCatalog.ID_FA_GYRO)!!

        // Synthesize two mixed Persian + English sentences back to back
        val pcm1 = MixedLanguagePcmStitcher.synthesizePersianOrMixed(
            normalizedText = "در پانصد متری به راست بپیچید به Oak Street و ادامه دهید",
            persianSpec = faSpec,
            persianPack = faPack,
            englishPack = enPack,
            speechRate = 1.0f,
            backend = engine
        )
        val pcm2 = MixedLanguagePcmStitcher.synthesizePersianOrMixed(
            normalizedText = "در سیصد متری وارد Main Avenue شوید",
            persianSpec = faSpec,
            persianPack = faPack,
            englishPack = enPack,
            speechRate = 1.0f,
            backend = engine
        )
        assertNotNull(pcm1)
        assertNotNull(pcm2)
        assertEquals("Persian model must load only once across mixed sentences", 1, loadsByVoice[VoicePackCatalog.ID_FA_GYRO]?.get())
        assertEquals("English model must load only once across mixed sentences", 1, loadsByVoice[VoicePackCatalog.ID_EN_US]?.get())
        engine.releaseAll()
    }

    @Test
    fun v2_selfTestFailDisablesBuiltInPersianAndPassEnablesIt() {
        val context = RuntimeEnvironment.getApplication()
        val tempRoot = Files.createTempDirectory("rahyab_selftest_gate").toFile()
        try {
            installFakePackOnDisk(tempRoot, VoicePackCatalog.ID_FA_GYRO)
            val packManager = VoicePackManager(context, voicesRootDir = tempRoot)
            val okBackend = object : OfflineSynthesizerBackend {
                override fun synthesize(voice: InstalledVoicePack, text: String, speechRate: Float): SynthesizedPcm =
                    SynthesizedPcm(FloatArray(2205) { 0.1f }, 22050, 15L, 0.15, 20L)
            }
            val selfTest = VoiceSelfTest(tempRoot, okBackend)
            val failedCallbacks = AtomicInteger(0)
            val coordinator = OfflineVoiceCoordinator(
                context = context,
                packManager = packManager,
                onAcquireDuckingFocus = {},
                onReleaseDuckingFocus = {},
                backend = okBackend,
                selfTest = selfTest
            ).apply {
                onBuiltInPersianFailedOnce = { failedCallbacks.incrementAndGet() }
                updateConfig(VoicePreferencesConfig(engineMode = VoiceEngineMode.BUILT_IN, selectedPersianVoiceId = VoicePackCatalog.ID_FA_GYRO))
            }

            // Record FAIL -> canHandleBuiltIn(PERSIAN) must be false and notify once
            selfTest.recordResultForTest(
                VoiceSelfTestResult(VoicePackCatalog.ID_FA_GYRO, VoiceSelfTest.SHERPA_LIB_VERSION, VoiceSelfTestStatus.FAIL, "sherpa_empty_output")
            )
            assertFalse("FAIL self-test must disable built-in Persian", coordinator.canHandleBuiltIn(AppLanguage.PERSIAN))
            assertEquals("One-time failure callback must fire once", 1, failedCallbacks.get())
            assertFalse(coordinator.canHandleBuiltIn(AppLanguage.PERSIAN))
            assertEquals("One-time failure callback must not repeat", 1, failedCallbacks.get())

            // Record PASS -> canHandleBuiltIn(PERSIAN) must be true
            selfTest.recordResultForTest(
                VoiceSelfTestResult(VoicePackCatalog.ID_FA_GYRO, VoiceSelfTest.SHERPA_LIB_VERSION, VoiceSelfTestStatus.PASS, "", 25L)
            )
            assertTrue("PASS self-test must enable built-in Persian", coordinator.canHandleBuiltIn(AppLanguage.PERSIAN))
            coordinator.shutdown()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun v2_failedSampleReportsFailureOutcomeForSnackbar() {
        VoiceDiagnosticsStore.clearForTest()
        val context = RuntimeEnvironment.getApplication()
        val tempRoot = Files.createTempDirectory("rahyab_sample_fail").toFile()
        try {
            installFakePackOnDisk(tempRoot, VoicePackCatalog.ID_FA_GYRO)
            val packManager = VoicePackManager(context, voicesRootDir = tempRoot)
            val emptyFactory = SherpaTtsFactory { _, _, _ ->
                object : SherpaTtsInstance {
                    override fun generate(text: String, sid: Int, speed: Float): Pair<FloatArray, Int> = FloatArray(0) to 22050
                    override fun release() {}
                }
            }
            val engine = SherpaOfflineTtsEngine(ttsFactory = emptyFactory, elapsedMs = { 100L })
            val coordinator = OfflineVoiceCoordinator(
                context = context,
                packManager = packManager,
                onAcquireDuckingFocus = {},
                onReleaseDuckingFocus = {},
                backend = engine,
                selfTest = VoiceSelfTest(tempRoot, engine)
            )

            val latch = CountDownLatch(1)
            val outcomeSuccess = AtomicReference<Boolean?>(null)
            val outcomeReason = AtomicReference<String?>(null)

            coordinator.playVoicePackSample(VoicePackCatalog.ID_FA_GYRO) { ok, reason ->
                outcomeSuccess.set(ok)
                outcomeReason.set(reason)
                latch.countDown()
            }
            assertTrue("Sample outcome callback must complete", latch.await(4, TimeUnit.SECONDS))
            assertEquals(false, outcomeSuccess.get())
            assertTrue(
                "Failure reason must include sherpa_empty_output, got: ${outcomeReason.get()}",
                outcomeReason.get().orEmpty().contains("sherpa_empty_output")
            )
            coordinator.shutdown()
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    private fun installFakePackOnDisk(root: File, voiceId: String) {
        val dir = File(root, voiceId).apply { mkdirs() }
        File(dir, "$voiceId.onnx").writeBytes(ByteArray(2048) { 1 })
        File(dir, "tokens.txt").writeText("a 0\nb 1\nc 2\n")
        val dataDir = File(dir, "espeak-ng-data").apply { mkdirs() }
        File(dataDir, "phontab").writeBytes(byteArrayOf(1, 2, 3))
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

    private fun locateProjectRoot(): File {
        var cur: File? = File(System.getProperty("user.dir") ?: ".")
        while (cur != null) {
            if (File(cur, "app/build.gradle.kts").isFile) return cur
            cur = cur.parentFile
        }
        return File(".")
    }
}

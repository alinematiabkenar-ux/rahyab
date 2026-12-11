package com.example.voice

import com.example.i18n.EnglishStrings
import com.example.i18n.PersianStrings
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Seam wrapping `sherpa-onnx` [OfflineTts] so JVM unit tests can count model loads and
 * simulate empty output or errors without arm64 native libraries.
 */
interface SherpaTtsInstance {
    fun generate(text: String, sid: Int = 0, speed: Float = 1.0f): Pair<FloatArray, Int>
    fun release()
}

fun interface SherpaTtsFactory {
    fun create(voice: InstalledVoicePack, lengthScale: Float, numThreads: Int): SherpaTtsInstance
}

object DefaultSherpaTtsFactory : SherpaTtsFactory {
    override fun create(voice: InstalledVoicePack, lengthScale: Float, numThreads: Int): SherpaTtsInstance {
        val vits = OfflineTtsVitsModelConfig(
            model = voice.modelFile.absolutePath,
            tokens = voice.tokensFile.absolutePath,
            dataDir = voice.dataDir.absolutePath,
            lengthScale = lengthScale
        )
        val modelConfig = OfflineTtsModelConfig(
            vits = vits,
            numThreads = numThreads,
            debug = false,
            provider = "cpu"
        )
        // Pass null AssetManager because model files are in filesDir
        val tts = OfflineTts(assetManager = null, config = OfflineTtsConfig(model = modelConfig))
        return object : SherpaTtsInstance {
            override fun generate(text: String, sid: Int, speed: Float): Pair<FloatArray, Int> {
                val g = tts.generate(text = text, sid = sid, speed = speed)
                val sr = g.sampleRate.takeIf { it > 0 } ?: runCatching { tts.sampleRate() }.getOrDefault(22050)
                return g.samples to sr
            }
            override fun release() { runCatching { tts.release() } }
        }
    }
}

enum class VoiceSelfTestStatus { PASS, FAIL }

data class VoiceSelfTestResult(
    val voiceId: String,
    val libVersion: String,
    val status: VoiceSelfTestStatus,
    val reason: String = "",
    val synthesisMs: Long = 0L,
    val testedAtMs: Long = 0L
)

/**
 * V2: Off-main-thread self-test for installed built-in voices.
 * Synthesizes a short phrase without playing audio and persists PASS/FAIL results keyed by
 * `(voiceId, SHERPA_LIB_VERSION)` to `filesDir/voices/voice_self_test.json`.
 */
class VoiceSelfTest(
    voicesRootDir: File,
    private val backend: OfflineSynthesizerBackend,
    private val libVersion: String = SHERPA_LIB_VERSION,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val storeFile = File(voicesRootDir, RESULT_FILE_NAME)
    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RahYab-VoiceSelfTest").apply { isDaemon = true }
    }
    private val _results = MutableStateFlow<Map<String, VoiceSelfTestResult>>(loadPersisted())
    val results: StateFlow<Map<String, VoiceSelfTestResult>> = _results.asStateFlow()

    fun getResult(voiceId: String): VoiceSelfTestResult? =
        _results.value[voiceId]?.takeIf { it.libVersion == libVersion }

    fun isVoiceFailed(voiceId: String): Boolean = getResult(voiceId)?.status == VoiceSelfTestStatus.FAIL

    fun hasResultForCurrentVersion(voiceId: String): Boolean = getResult(voiceId) != null

    fun runSelfTestAsync(
        pack: InstalledVoicePack,
        onFinished: ((VoiceSelfTestResult) -> Unit)? = null
    ) {
        executor.execute {
            val res = runSelfTestSync(pack)
            onFinished?.invoke(res)
        }
    }

    fun runSelfTestSync(pack: InstalledVoicePack): VoiceSelfTestResult {
        val spec = VoicePackCatalog.findById(pack.id)
        val phrase = if (spec?.isPersianCapable != false) PersianStrings.voiceSelfTestPhrase else EnglishStrings.voiceSelfTestPhrase
        val pcm = runCatching { backend.synthesize(pack, phrase, 1.0f) }.getOrNull()
        val result = if (pcm != null && pcm.samples.isNotEmpty() && pcm.sampleRate > 0) {
            VoiceSelfTestResult(
                voiceId = pack.id,
                libVersion = libVersion,
                status = VoiceSelfTestStatus.PASS,
                reason = "",
                synthesisMs = pcm.synthesisMs,
                testedAtMs = clockMs()
            )
        } else {
            val diag = VoiceDiagnosticsStore.snapshot.value
            val failReason = diag.abiFallbackNotice
                ?: diag.lastFallbackReason?.takeIf { it.isNotBlank() }
                ?: "sherpa_empty_output"
            VoiceSelfTestResult(
                voiceId = pack.id,
                libVersion = libVersion,
                status = VoiceSelfTestStatus.FAIL,
                reason = failReason,
                synthesisMs = 0L,
                testedAtMs = clockMs()
            )
        }
        saveResult(result)
        return result
    }

    fun clearResult(voiceId: String) {
        synchronized(lock) {
            val updated = _results.value - voiceId
            _results.value = updated
            persistLocked(updated)
        }
    }

    fun recordResultForTest(result: VoiceSelfTestResult) = saveResult(result)

    private fun saveResult(result: VoiceSelfTestResult) {
        synchronized(lock) {
            val updated = _results.value + (result.voiceId to result)
            _results.value = updated
            persistLocked(updated)
        }
    }

    private fun loadPersisted(): Map<String, VoiceSelfTestResult> {
        if (!storeFile.isFile) return emptyMap()
        return runCatching {
            val root = JSONObject(storeFile.readText())
            val out = LinkedHashMap<String, VoiceSelfTestResult>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = root.optJSONObject(key) ?: continue
                val voiceId = obj.optString("voiceId", key)
                val ver = obj.optString("libVersion", "")
                if (ver != libVersion) continue
                val status = runCatching { VoiceSelfTestStatus.valueOf(obj.optString("status", "FAIL")) }
                    .getOrDefault(VoiceSelfTestStatus.FAIL)
                out[voiceId] = VoiceSelfTestResult(
                    voiceId = voiceId,
                    libVersion = ver,
                    status = status,
                    reason = obj.optString("reason", ""),
                    synthesisMs = obj.optLong("synthesisMs", 0L),
                    testedAtMs = obj.optLong("testedAtMs", 0L)
                )
            }
            out
        }.getOrDefault(emptyMap())
    }

    private fun persistLocked(map: Map<String, VoiceSelfTestResult>) {
        runCatching {
            storeFile.parentFile?.mkdirs()
            val root = JSONObject()
            for ((k, v) in map) {
                root.put(k, JSONObject().apply {
                    put("voiceId", v.voiceId)
                    put("libVersion", v.libVersion)
                    put("status", v.status.name)
                    put("reason", v.reason)
                    put("synthesisMs", v.synthesisMs)
                    put("testedAtMs", v.testedAtMs)
                })
            }
            storeFile.writeText(root.toString())
        }
    }

    companion object {
        const val SHERPA_LIB_VERSION = "1.13.8"
        private const val RESULT_FILE_NAME = "voice_self_test.json"
    }
}

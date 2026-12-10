package com.example.voice

import android.os.SystemClock
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

data class SynthesizedPcm(
    val samples: FloatArray,
    val sampleRate: Int,
    val synthesisMs: Long,
    val rtf: Double,
    val modelLoadMs: Long
) {
    val audioDurationMs: Long
        get() = if (sampleRate > 0) ((samples.size * 1000L) / sampleRate) else 0L
}

/**
 * Abstract backend so [SherpaOfflineTtsEngine] can be unit-tested on JVM without native arm64 JNI.
 */
interface OfflineSynthesizerBackend {
    fun synthesize(voice: InstalledVoicePack, text: String, speechRate: Float): SynthesizedPcm?
    fun preload(voice: InstalledVoicePack, speechRate: Float): Boolean = true
    fun setNavigating(navigating: Boolean) {}
    fun releaseAll() {}
}

/**
 * V3: Thread-safe `sherpa-onnx` VITS OfflineTts engine wrapper.
 * - Loads model from `filesDir` (`assetManager = null`), 2 CPU threads.
 * - Maps speech rate (`0.85..1.15`) to VITS `lengthScale` (`0.85..1.15`).
 * - Catches `UnsatisfiedLinkError` on non-arm64 devices/emulators and reports to [VoiceDiagnosticsStore].
 * - Keeps loaded while actively navigating; auto-releases after 2 minutes idle when not navigating.
 */
class SherpaOfflineTtsEngine(
    private val idleUnloadDelayMs: Long = IDLE_UNLOAD_DELAY_MS
) : OfflineSynthesizerBackend {

    private val engineLock = Any()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "RahYab-SherpaIdle").apply { isDaemon = true }
    }
    private val preloadExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RahYab-SherpaLoad").apply { isDaemon = true }
    }

    private var loadedTts: OfflineTts? = null
    private var loadedVoiceId: String? = null
    private var loadedLengthScale: Float = 1.0f
    private var lastModelLoadMs: Long = 0L
    @Volatile private var isNavigating: Boolean = false
    @Volatile private var nativeLoadFailedAbi: Boolean = false
    private var idleUnloadFuture: ScheduledFuture<*>? = null

    val isNativeAbiUnsupported: Boolean get() = nativeLoadFailedAbi

    override fun setNavigating(navigating: Boolean) {
        synchronized(engineLock) {
            isNavigating = navigating
            if (navigating) {
                idleUnloadFuture?.cancel(false)
                idleUnloadFuture = null
            } else if (loadedTts != null) {
                scheduleIdleUnloadLocked()
            }
        }
    }

    fun preloadAsync(voice: InstalledVoicePack, speechRate: Float) {
        preloadExecutor.execute { preload(voice, speechRate) }
    }

    override fun preload(voice: InstalledVoicePack, speechRate: Float): Boolean {
        if (nativeLoadFailedAbi) return false
        return synchronized(engineLock) {
            ensureLoadedLocked(voice, speechRateToLengthScale(speechRate)) != null
        }
    }

    override fun synthesize(voice: InstalledVoicePack, text: String, speechRate: Float): SynthesizedPcm? {
        if (text.isBlank() || nativeLoadFailedAbi) return null
        val clampedRate = clampSpeechRate(speechRate)
        val lengthScale = speechRateToLengthScale(clampedRate)
        synchronized(engineLock) {
            idleUnloadFuture?.cancel(false)
            idleUnloadFuture = null
            val tts = ensureLoadedLocked(voice, lengthScale) ?: return null
            val startMs = SystemClock.elapsedRealtime()
            val generated = try {
                // Model lengthScale already encodes speed; keep generate speed = 1.0f
                tts.generate(text = text, sid = 0, speed = 1.0f)
            } catch (ule: UnsatisfiedLinkError) {
                handleAbiLinkErrorLocked(ule)
                return null
            } catch (t: Throwable) {
                VoiceDiagnosticsStore.recordFallbackReason("sherpa_generate_error: ${t.message}")
                return null
            }
            val synthMs = (SystemClock.elapsedRealtime() - startMs).coerceAtLeast(1L)
            val samples = generated.samples
            val sr = generated.sampleRate.takeIf { it > 0 } ?: runCatching { tts.sampleRate() }.getOrDefault(22050)
            if (samples.isEmpty()) return null
            val audioSec = samples.size.toDouble() / sr.toDouble()
            val rtf = if (audioSec > 0.001) (synthMs / 1000.0) / audioSec else 0.0
            if (!isNavigating) scheduleIdleUnloadLocked()
            return SynthesizedPcm(
                samples = samples,
                sampleRate = sr,
                synthesisMs = synthMs,
                rtf = rtf,
                modelLoadMs = lastModelLoadMs
            )
        }
    }

    private fun ensureLoadedLocked(voice: InstalledVoicePack, lengthScale: Float): OfflineTts? {
        if (nativeLoadFailedAbi) return null
        val sameModel = loadedTts != null &&
            loadedVoiceId == voice.id &&
            kotlin.math.abs(loadedLengthScale - lengthScale) < 0.02f
        if (sameModel) return loadedTts

        releaseLoadedLocked()
        val t0 = SystemClock.elapsedRealtime()
        return try {
            val vits = OfflineTtsVitsModelConfig(
                model = voice.modelFile.absolutePath,
                tokens = voice.tokensFile.absolutePath,
                dataDir = voice.dataDir.absolutePath,
                lengthScale = lengthScale
            )
            val modelConfig = OfflineTtsModelConfig(
                vits = vits,
                numThreads = CPU_THREADS,
                debug = false,
                provider = "cpu"
            )
            val config = OfflineTtsConfig(model = modelConfig)
            // Pass null AssetManager because model files are in filesDir
            val created = OfflineTts(assetManager = null, config = config)
            val loadMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
            loadedTts = created
            loadedVoiceId = voice.id
            loadedLengthScale = lengthScale
            lastModelLoadMs = loadMs
            VoiceDiagnosticsStore.updateActiveEngine(
                engine = "Built-in (sherpa-onnx)",
                voiceLabel = voice.id,
                modelLoadTimeMs = loadMs
            )
            created
        } catch (ule: UnsatisfiedLinkError) {
            handleAbiLinkErrorLocked(ule)
            null
        } catch (t: Throwable) {
            VoiceDiagnosticsStore.recordFallbackReason("sherpa_load_error: ${t.message}")
            null
        }
    }

    private fun handleAbiLinkErrorLocked(ule: UnsatisfiedLinkError) {
        nativeLoadFailedAbi = true
        releaseLoadedLocked()
        val reason = "Built-in voice requires arm64-v8a; falling back to System TTS (${ule.message ?: "UnsatisfiedLinkError"})"
        VoiceDiagnosticsStore.recordAbiUnsupported(reason)
    }

    private fun scheduleIdleUnloadLocked() {
        idleUnloadFuture?.cancel(false)
        idleUnloadFuture = scheduler.schedule({
            synchronized(engineLock) {
                if (!isNavigating) releaseLoadedLocked()
            }
        }, idleUnloadDelayMs, TimeUnit.MILLISECONDS)
    }

    private fun releaseLoadedLocked() {
        runCatching { loadedTts?.release() }
        loadedTts = null
        loadedVoiceId = null
    }

    override fun releaseAll() {
        synchronized(engineLock) {
            idleUnloadFuture?.cancel(false)
            idleUnloadFuture = null
            releaseLoadedLocked()
        }
    }

    companion object {
        const val CPU_THREADS = 2
        const val MIN_RATE = 0.85f
        const val MAX_RATE = 1.15f
        const val IDLE_UNLOAD_DELAY_MS = 120_000L

        fun clampSpeechRate(rate: Float): Float = rate.coerceIn(MIN_RATE, MAX_RATE)

        fun speechRateToLengthScale(rate: Float): Float =
            (1.0f / clampSpeechRate(rate)).coerceIn(MIN_RATE, MAX_RATE)
    }
}

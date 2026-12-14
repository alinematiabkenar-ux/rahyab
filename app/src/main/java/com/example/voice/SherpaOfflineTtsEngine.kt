package com.example.voice

import android.os.SystemClock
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

/** Abstract backend so [SherpaOfflineTtsEngine] can be unit-tested on JVM without arm64 JNI. */
interface OfflineSynthesizerBackend {
    fun synthesize(voice: InstalledVoicePack, text: String, speechRate: Float): SynthesizedPcm?
    fun preload(voice: InstalledVoicePack, speechRate: Float): Boolean = true
    fun setNavigating(navigating: Boolean) {}
    fun releaseAll() {}
}

/**
 * V3: Thread-safe `sherpa-onnx` VITS engine keeping up to 2 loaded models simultaneously
 * (selected Persian voice + built-in English voice) so mixed-language sentences do not reload models.
 * Records `"sherpa_empty_output"` (V2) on empty generate() output and catches UnsatisfiedLinkError.
 */
class SherpaOfflineTtsEngine(
    private val idleUnloadDelayMs: Long = IDLE_UNLOAD_DELAY_MS,
    private val ttsFactory: SherpaTtsFactory = DefaultSherpaTtsFactory,
    private val elapsedMs: () -> Long = { runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L } }
) : OfflineSynthesizerBackend {

    private data class LoadedModel(val tts: SherpaTtsInstance, val lengthScale: Float, val loadMs: Long)

    private val engineLock = Any()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "RahYab-SherpaIdle").apply { isDaemon = true }
    }
    private val preloadExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RahYab-SherpaLoad").apply { isDaemon = true }
    }

    private val loadedModels = LinkedHashMap<String, LoadedModel>(4, 0.75f, true)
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
            } else if (loadedModels.isNotEmpty()) {
                scheduleIdleUnloadLocked()
            }
        }
    }

    fun preloadAsync(voice: InstalledVoicePack, speechRate: Float) = preloadVoicesAsync(listOf(voice), speechRate)

    fun preloadVoicesAsync(voices: List<InstalledVoicePack>, speechRate: Float) {
        val unique = voices.distinctBy { it.id }.take(MAX_LOADED_MODELS)
        if (unique.isEmpty()) return
        preloadExecutor.execute { unique.forEach { preload(it, speechRate) } }
    }

    override fun preload(voice: InstalledVoicePack, speechRate: Float): Boolean {
        if (nativeLoadFailedAbi) return false
        return synchronized(engineLock) {
            ensureLoadedLocked(voice, speechRateToLengthScale(speechRate)) != null
        }
    }

    override fun synthesize(voice: InstalledVoicePack, text: String, speechRate: Float): SynthesizedPcm? {
        if (text.isBlank() || nativeLoadFailedAbi) return null
        val lengthScale = speechRateToLengthScale(clampSpeechRate(speechRate))
        synchronized(engineLock) {
            idleUnloadFuture?.cancel(false)
            idleUnloadFuture = null
            val entry = ensureLoadedLocked(voice, lengthScale) ?: return null
            val startMs = elapsedMs()
            val generated = try {
                entry.tts.generate(text = text, sid = 0, speed = 1.0f)
            } catch (ule: UnsatisfiedLinkError) {
                handleAbiLinkErrorLocked(ule)
                return null
            } catch (t: Throwable) {
                VoiceDiagnosticsStore.recordFallbackReason("sherpa_generate_error: ${t.message}")
                return null
            }
            val synthMs = (elapsedMs() - startMs).coerceAtLeast(1L)
            val (samples, sr) = generated
            if (samples.isEmpty()) {
                VoiceDiagnosticsStore.recordFallbackReason("sherpa_empty_output:${voice.id}:${text.take(30)}")
                if (!isNavigating) scheduleIdleUnloadLocked()
                return null
            }
            val safeSr = sr.takeIf { it > 0 } ?: 22050
            val audioSec = samples.size.toDouble() / safeSr.toDouble()
            val rtf = if (audioSec > 0.001) (synthMs / 1000.0) / audioSec else 0.0
            if (!isNavigating) scheduleIdleUnloadLocked()
            return SynthesizedPcm(samples, safeSr, synthMs, rtf, entry.loadMs)
        }
    }

    private fun ensureLoadedLocked(voice: InstalledVoicePack, lengthScale: Float): LoadedModel? {
        if (nativeLoadFailedAbi) return null
        val existing = loadedModels[voice.id]
        if (existing != null && kotlin.math.abs(existing.lengthScale - lengthScale) < 0.02f) {
            return existing
        }
        if (existing != null) {
            runCatching { existing.tts.release() }
            loadedModels.remove(voice.id)
        }
        while (loadedModels.size >= MAX_LOADED_MODELS) {
            val eldest = loadedModels.entries.iterator().next()
            runCatching { eldest.value.tts.release() }
            loadedModels.remove(eldest.key)
        }
        val t0 = elapsedMs()
        return try {
            val instance = ttsFactory.create(voice, lengthScale, CPU_THREADS)
            val loadMs = (elapsedMs() - t0).coerceAtLeast(1L)
            val model = LoadedModel(instance, lengthScale, loadMs)
            loadedModels[voice.id] = model
            VoiceDiagnosticsStore.updateActiveEngine("Built-in (sherpa-onnx)", voice.id, loadMs)
            model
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
            synchronized(engineLock) { if (!isNavigating) releaseLoadedLocked() }
        }, idleUnloadDelayMs, TimeUnit.MILLISECONDS)
    }

    private fun releaseLoadedLocked() {
        loadedModels.values.forEach { runCatching { it.tts.release() } }
        loadedModels.clear()
    }

    fun loadedVoiceIds(): List<String> = synchronized(engineLock) { loadedModels.keys.toList() }

    /** R2: Unloads every secondary model while keeping [keepVoiceId] (or MRU model) loaded. */
    fun unloadSecondaryModels(keepVoiceId: String? = null): List<String> = synchronized(engineLock) {
        if (loadedModels.size <= 1) return emptyList()
        val keep = keepVoiceId?.takeIf { loadedModels.containsKey(it) } ?: loadedModels.keys.lastOrNull() ?: return emptyList()
        val toUnload = loadedModels.keys.filter { it != keep }
        toUnload.forEach { id -> loadedModels.remove(id)?.let { runCatching { it.tts.release() } } }
        toUnload
    }

    override fun releaseAll() {
        synchronized(engineLock) {
            idleUnloadFuture?.cancel(false)
            idleUnloadFuture = null
            releaseLoadedLocked()
        }
    }

    companion object {
        const val MAX_LOADED_MODELS = 2
        const val CPU_THREADS = 2
        const val MIN_RATE = 0.85f
        const val MAX_RATE = 1.15f
        const val IDLE_UNLOAD_DELAY_MS = 120_000L

        fun clampSpeechRate(rate: Float): Float = rate.coerceIn(MIN_RATE, MAX_RATE)
        fun speechRateToLengthScale(rate: Float): Float = (1.0f / clampSpeechRate(rate)).coerceIn(MIN_RATE, MAX_RATE)
    }
}

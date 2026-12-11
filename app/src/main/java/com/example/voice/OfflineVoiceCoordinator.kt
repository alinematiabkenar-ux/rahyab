package com.example.voice

import android.content.Context
import com.example.data.preferences.EnglishVoiceSource
import com.example.data.preferences.VoiceEngineMode
import com.example.data.preferences.VoicePreferencesConfig
import com.example.i18n.AppLanguage
import com.example.navigation.SpeechPriority
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates V2-V10 offline neural voice pipeline:
 * - Resolves effective voice language (V9), built-in vs system engine selection (V8), and self-test status (V2)
 * - Auto-defaults Persian to Built-in when installed & passing self-test; falls back when self-test FAILs
 * - Preloads Persian + English models together on navigation start (V3)
 * - Reports true sample synthesis/playback outcome (V2) and logs all utterances/fallbacks to [VoiceDiagnosticsStore]
 */
class OfflineVoiceCoordinator(
    context: Context,
    private val packManager: VoicePackManager,
    onAcquireDuckingFocus: () -> Unit,
    onReleaseDuckingFocus: () -> Unit,
    private val backend: OfflineSynthesizerBackend = SherpaOfflineTtsEngine(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    val selfTest: VoiceSelfTest = VoiceSelfTest(File(context.applicationContext.filesDir, "voices"), backend, clockMs = clockMs)
) {
    private val appContext = context.applicationContext
    private val systemEnglishSynth = SystemEnglishSegmentSynthesizer(appContext)
    private val prerenderCache = VoicePrerenderCache()
    private val configRef = AtomicReference(VoicePreferencesConfig())
    private val plannedNextRef = AtomicReference<Pair<AppLanguage, List<String>>>(AppLanguage.ENGLISH to emptyList())
    private val failedFallbackNotified = AtomicBoolean(false)

    @Volatile var onBuiltInPersianFailedOnce: ((String) -> Unit)? = null

    private val player = NavPcmAudioPlayer(
        onAcquireDuckingFocus = onAcquireDuckingFocus,
        onReleaseDuckingFocus = onReleaseDuckingFocus,
        boostDbProvider = { configRef.get().boostDb },
        clockMs = clockMs
    ).apply {
        onUtteranceCompletedCallback = { schedulePrerenderOfPlannedPhrases() }
    }

    val currentConfig: VoicePreferencesConfig get() = configRef.get()
    val isNativeAbiUnsupported: Boolean get() = (backend as? SherpaOfflineTtsEngine)?.isNativeAbiUnsupported == true

    fun updateConfig(config: VoicePreferencesConfig) {
        val prev = configRef.getAndSet(config)
        if (prev.selectedPersianVoiceId != config.selectedPersianVoiceId ||
            prev.englishVoiceSource != config.englishVoiceSource ||
            kotlin.math.abs(prev.speechRate - config.speechRate) > 0.01f
        ) {
            prerenderCache.clear()
            if (prev.selectedPersianVoiceId != config.selectedPersianVoiceId) failedFallbackNotified.set(false)
        }
        val activeLang = config.voiceLanguageOverride.resolveLanguage(AppLanguage.PERSIAN)
        val builtIn = resolveBuiltInPack(activeLang)
        if (builtIn != null) VoiceDiagnosticsStore.updateActiveEngine("Built-in (sherpa-onnx)", builtIn.first.id)
        else VoiceDiagnosticsStore.updateActiveEngine("System TTS", "System default")
    }

    fun resolveEffectiveLanguage(appLanguage: AppLanguage): AppLanguage =
        configRef.get().voiceLanguageOverride.resolveLanguage(appLanguage)

    fun resolveBuiltInPack(targetLanguage: AppLanguage): Pair<VoicePackSpec, InstalledVoicePack>? {
        if (isNativeAbiUnsupported) return null
        val cfg = configRef.get()
        return when (targetLanguage) {
            AppLanguage.PERSIAN -> {
                if (cfg.engineUserSelected && cfg.engineMode == VoiceEngineMode.SYSTEM) return null
                val pack = packManager.getInstalledVoice(cfg.selectedPersianVoiceId)
                    ?: packManager.firstInstalledPersianVoiceId()?.let { packManager.getInstalledVoice(it) }
                    ?: return null
                if (selfTest.isVoiceFailed(pack.id)) {
                    if (failedFallbackNotified.compareAndSet(false, true)) {
                        val reason = selfTest.getResult(pack.id)?.reason.orEmpty()
                        onBuiltInPersianFailedOnce?.invoke(reason)
                    }
                    return null
                }
                val spec = VoicePackCatalog.findById(pack.id) ?: return null
                spec to pack
            }
            AppLanguage.ENGLISH -> {
                if (cfg.engineMode != VoiceEngineMode.BUILT_IN || cfg.englishVoiceSource != EnglishVoiceSource.BUILT_IN) return null
                val pack = packManager.getInstalledVoice(VoicePackCatalog.ID_EN_US) ?: return null
                if (selfTest.isVoiceFailed(pack.id)) return null
                val spec = VoicePackCatalog.findById(pack.id) ?: return null
                spec to pack
            }
        }
    }

    fun canHandleBuiltIn(targetLanguage: AppLanguage): Boolean = resolveBuiltInPack(targetLanguage) != null
    fun hasInstalledPersianBuiltIn(): Boolean = !isNativeAbiUnsupported && resolveBuiltInPack(AppLanguage.PERSIAN) != null
    fun isSpeakingOrQueued(): Boolean = player.isSpeakingOrQueued()

    fun setNavigating(navigating: Boolean) {
        backend.setNavigating(navigating)
        if (navigating && backend is SherpaOfflineTtsEngine) {
            val cfg = configRef.get()
            val toPreload = buildList {
                resolveBuiltInPack(AppLanguage.PERSIAN)?.second?.let { add(it) }
                packManager.getInstalledVoice(VoicePackCatalog.ID_EN_US)?.let { en ->
                    if (!selfTest.isVoiceFailed(en.id) &&
                        (cfg.englishVoiceSource == EnglishVoiceSource.BUILT_IN || isNotEmpty())
                    ) add(en)
                }
            }
            if (toPreload.isNotEmpty()) backend.preloadVoicesAsync(toPreload, cfg.speechRate)
        }
    }

    fun updatePlannedNextPhrases(targetLanguage: AppLanguage, phrases: List<String>) {
        plannedNextRef.set(targetLanguage to phrases.filter { it.isNotBlank() }.take(VoicePrerenderCache.MAX_PRERENDER_AHEAD))
    }

    fun trySpeak(
        rawText: String, targetLanguage: AppLanguage, priority: SpeechPriority,
        isStillValid: () -> Boolean = { true }, forcePreempt: Boolean = false,
        onStarted: (() -> Unit)? = null, onCompleted: (() -> Unit)? = null, onNotConsumed: ((String) -> Unit)? = null,
        onFallbackToSystem: (reason: String) -> Unit
    ): Boolean {
        if (rawText.isBlank()) return false
        val (spec, pack) = resolveBuiltInPack(targetLanguage) ?: return false
        val cfg = configRef.get()
        val offlinePriority = mapPriority(priority)
        val maxWaitMs = when (offlinePriority) {
            OfflineVoicePriority.IMMINENT_MANEUVER -> 5_000L
            OfflineVoicePriority.LANE -> 6_500L
            OfflineVoicePriority.CRITICAL_ALERT -> 5_000L
            OfflineVoicePriority.INFO -> 4_500L
        }
        val enPack = packManager.getInstalledVoice(VoicePackCatalog.ID_EN_US)?.takeUnless { selfTest.isVoiceFailed(it.id) }
        val hasBilingualOrEn = spec.isBilingual || enPack != null || cfg.englishVoiceSource == EnglishVoiceSource.SYSTEM_GOOGLE
        val normalized = SpeechTextNormalizer.normalize(rawText, targetLanguage, hasBilingualOrEn)
        if (normalized.isBlank()) return false
        val cacheKey = prerenderCache.makeKey(normalized, spec.id, cfg.speechRate)
        var cacheHit = false

        VoiceDiagnosticsStore.updateActiveEngine("Built-in (sherpa-onnx)", spec.id)

        player.enqueue(
            priority = offlinePriority, textPreview = rawText.take(80), maxWaitMs = maxWaitMs,
            forcePreempt = forcePreempt, isStillValid = isStillValid,
            synthesizeAction = {
                val cached = prerenderCache.get(cacheKey)
                if (cached != null) { cacheHit = true; cached }
                else {
                    val synth = synthesizeWithSpec(normalized, targetLanguage, spec, pack, enPack, cfg.speechRate)
                    if (synth != null) prerenderCache.put(cacheKey, synth)
                    synth
                }
            },
            onPlaybackResult = { status, reason, pcm, startLatencyMs, playbackMs ->
                VoiceDiagnosticsStore.recordUtterance(
                    VoiceUtteranceDiag(
                        clockMs(), rawText.take(72), "Built-in (sherpa-onnx)", spec.id,
                        if (cacheHit) 0L else (pcm?.synthesisMs ?: 0L), pcm?.rtf ?: 0.0,
                        startLatencyMs, playbackMs, status, reason, cacheHit
                    )
                )
                when (status) {
                    VoiceUtteranceStatus.COMPLETED -> { onStarted?.invoke(); onCompleted?.invoke() }
                    VoiceUtteranceStatus.INTERRUPTED, VoiceUtteranceStatus.DROPPED_STALE, VoiceUtteranceStatus.FAILED -> onNotConsumed?.invoke(reason)
                    VoiceUtteranceStatus.FALLBACK_SYSTEM_TTS -> Unit
                }
            },
            onFallbackToSystem = { reason ->
                val detail = VoiceDiagnosticsStore.snapshot.value.lastFallbackReason?.takeIf { it.isNotBlank() } ?: reason
                VoiceDiagnosticsStore.recordFallbackReason(detail)
                VoiceDiagnosticsStore.recordUtterance(
                    VoiceUtteranceDiag(clockMs(), rawText.take(72), "System TTS (fallback)", spec.id, 0L, 0.0, 0L, 0L, VoiceUtteranceStatus.FALLBACK_SYSTEM_TTS, detail, false)
                )
                onFallbackToSystem(detail)
            }
        )
        return true
    }

    fun playVoicePackSample(voiceId: String, onResult: ((success: Boolean, reason: String?) -> Unit)? = null): Boolean {
        if (isNativeAbiUnsupported) {
            val r = VoiceDiagnosticsStore.snapshot.value.abiFallbackNotice ?: "arm64_required"
            onResult?.invoke(false, r); return false
        }
        val spec = VoicePackCatalog.findById(voiceId) ?: run { onResult?.invoke(false, "unknown_voice"); return false }
        val pack = packManager.getInstalledVoice(voiceId) ?: run { onResult?.invoke(false, "voice_not_installed"); return false }
        val cfg = configRef.get()
        val lang = if (spec.isPersianCapable) AppLanguage.PERSIAN else AppLanguage.ENGLISH
        val sampleText = if (lang == AppLanguage.PERSIAN) spec.sampleTextFa else spec.sampleTextEn
        val enPack = packManager.getInstalledVoice(VoicePackCatalog.ID_EN_US)
        val normalized = SpeechTextNormalizer.normalize(sampleText, lang, spec.isBilingual || enPack != null || cfg.englishVoiceSource == EnglishVoiceSource.SYSTEM_GOOGLE)
        VoiceDiagnosticsStore.updateActiveEngine("Built-in (sherpa-onnx)", spec.id)

        player.enqueue(
            priority = OfflineVoicePriority.IMMINENT_MANEUVER, textPreview = sampleText.take(80), maxWaitMs = 8_000L,
            forcePreempt = true, isStillValid = { true },
            synthesizeAction = { synthesizeWithSpec(normalized, lang, spec, pack, enPack, cfg.speechRate) },
            onPlaybackResult = { status, reason, pcm, startLatencyMs, playbackMs ->
                VoiceDiagnosticsStore.recordUtterance(
                    VoiceUtteranceDiag(clockMs(), sampleText.take(72), "Built-in (sherpa-onnx)", spec.id, pcm?.synthesisMs ?: 0L, pcm?.rtf ?: 0.0, startLatencyMs, playbackMs, status, reason, false)
                )
                if (status == VoiceUtteranceStatus.COMPLETED) onResult?.invoke(true, null)
                else if (status != VoiceUtteranceStatus.INTERRUPTED) onResult?.invoke(false, reason.ifBlank { status.name })
            },
            onFallbackToSystem = { reason ->
                val detail = VoiceDiagnosticsStore.snapshot.value.lastFallbackReason?.takeIf { it.isNotBlank() } ?: reason
                VoiceDiagnosticsStore.recordFallbackReason("sample_failed:$detail")
                onResult?.invoke(false, detail)
            }
        )
        return true
    }

    private fun synthesizeWithSpec(
        normalizedText: String, targetLanguage: AppLanguage, spec: VoicePackSpec,
        pack: InstalledVoicePack, englishPack: InstalledVoicePack?, speechRate: Float
    ): SynthesizedPcm? = if (targetLanguage == AppLanguage.PERSIAN) {
        MixedLanguagePcmStitcher.synthesizePersianOrMixed(
            normalizedText, spec, pack, englishPack, speechRate, backend
        ) { latinSeg ->
            if (configRef.get().englishVoiceSource == EnglishVoiceSource.SYSTEM_GOOGLE) systemEnglishSynth.synthesizeEnglishToPcm(latinSeg) else null
        }
    } else {
        backend.synthesize(pack, normalizedText, speechRate)
    }

    private fun schedulePrerenderOfPlannedPhrases() {
        val (lang, phrases) = plannedNextRef.get()
        if (phrases.isEmpty()) return
        val (spec, pack) = resolveBuiltInPack(lang) ?: return
        val cfg = configRef.get()
        val enPack = packManager.getInstalledVoice(VoicePackCatalog.ID_EN_US)
        val hasBilingualOrEn = spec.isBilingual || enPack != null || cfg.englishVoiceSource == EnglishVoiceSource.SYSTEM_GOOGLE
        val targets = phrases.mapNotNull { SpeechTextNormalizer.normalize(it, lang, hasBilingualOrEn).takeIf { n -> n.isNotBlank() } }
        prerenderCache.prerenderPlannedAsync(targets, spec.id, cfg.speechRate) { synthesizeWithSpec(it, lang, spec, pack, enPack, cfg.speechRate) }
    }

    fun stopAll(reason: String = "explicit_stop") = player.stopAll(reason)

    fun shutdown() {
        player.stopAll("shutdown"); prerenderCache.clear(); systemEnglishSynth.shutdown(); backend.releaseAll()
    }

    companion object {
        fun mapPriority(priority: SpeechPriority): OfflineVoicePriority = when (priority) {
            SpeechPriority.REROUTE, SpeechPriority.IMMINENT_MANEUVER -> OfflineVoicePriority.IMMINENT_MANEUVER
            SpeechPriority.LANE_CUE, SpeechPriority.PREPARATION_MANEUVER -> OfflineVoicePriority.LANE
            SpeechPriority.CRITICAL_ALERT -> OfflineVoicePriority.CRITICAL_ALERT
            SpeechPriority.LOW_PRIORITY_ALERT -> OfflineVoicePriority.INFO
        }
    }
}

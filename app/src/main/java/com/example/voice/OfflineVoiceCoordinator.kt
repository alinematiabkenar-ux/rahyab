package com.example.voice

import android.content.Context
import com.example.data.preferences.EnglishVoiceSource
import com.example.data.preferences.VoiceEngineMode
import com.example.data.preferences.VoicePreferencesConfig
import com.example.i18n.AppLanguage
import com.example.navigation.SpeechPriority
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates the complete V2-V10 offline neural voice pipeline:
 * - Resolves effective voice language (V9) & built-in vs system engine selection (V8)
 * - Auto-defaults Persian to Built-in when any Persian voice pack is installed (V8)
 * - Normalizes text (V7), checks 8-clip LRU pre-render cache (V5), stitches mixed Persian+English (V6)
 * - Plays whole-utterance PCM through a single AudioTrack with ducking focus & priority queue (V4/V10)
 * - Records every utterance and per-utterance fallback reason into [VoiceDiagnosticsStore] (V11)
 */
class OfflineVoiceCoordinator(
    context: Context,
    private val packManager: VoicePackManager,
    onAcquireDuckingFocus: () -> Unit,
    onReleaseDuckingFocus: () -> Unit,
    private val backend: OfflineSynthesizerBackend = SherpaOfflineTtsEngine(),
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val appContext = context.applicationContext
    private val systemEnglishSynth = SystemEnglishSegmentSynthesizer(appContext)
    private val prerenderCache = VoicePrerenderCache()
    private val configRef = AtomicReference(VoicePreferencesConfig())
    private val plannedNextRef = AtomicReference<Pair<AppLanguage, List<String>>>(AppLanguage.ENGLISH to emptyList())

    private val player = NavPcmAudioPlayer(
        onAcquireDuckingFocus = onAcquireDuckingFocus,
        onReleaseDuckingFocus = onReleaseDuckingFocus,
        boostDbProvider = { configRef.get().boostDb },
        clockMs = clockMs
    ).apply {
        onUtteranceCompletedCallback = { schedulePrerenderOfPlannedPhrases() }
    }

    val currentConfig: VoicePreferencesConfig get() = configRef.get()

    val isNativeAbiUnsupported: Boolean
        get() = (backend as? SherpaOfflineTtsEngine)?.isNativeAbiUnsupported == true

    fun updateConfig(config: VoicePreferencesConfig) {
        val prev = configRef.getAndSet(config)
        if (prev.selectedPersianVoiceId != config.selectedPersianVoiceId ||
            prev.englishVoiceSource != config.englishVoiceSource ||
            kotlin.math.abs(prev.speechRate - config.speechRate) > 0.01f
        ) {
            prerenderCache.clear()
        }
        val activeLang = config.voiceLanguageOverride.resolveLanguage(AppLanguage.PERSIAN)
        val builtIn = resolveBuiltInPack(activeLang)
        if (builtIn != null) {
            VoiceDiagnosticsStore.updateActiveEngine("Built-in (sherpa-onnx)", builtIn.first.id)
        } else {
            VoiceDiagnosticsStore.updateActiveEngine("System TTS", "System default")
        }
    }

    fun resolveEffectiveLanguage(appLanguage: AppLanguage): AppLanguage =
        configRef.get().voiceLanguageOverride.resolveLanguage(appLanguage)

    fun resolveBuiltInPack(targetLanguage: AppLanguage): Pair<VoicePackSpec, InstalledVoicePack>? {
        if (isNativeAbiUnsupported) return null
        val cfg = configRef.get()
        return when (targetLanguage) {
            AppLanguage.PERSIAN -> {
                if (cfg.engineUserSelected && cfg.engineMode == VoiceEngineMode.SYSTEM) return null
                val chosenId = cfg.selectedPersianVoiceId
                val pack = packManager.getInstalledVoice(chosenId)
                    ?: packManager.firstInstalledPersianVoiceId()?.let { packManager.getInstalledVoice(it) }
                    ?: return null
                val spec = VoicePackCatalog.findById(pack.id) ?: return null
                spec to pack
            }
            AppLanguage.ENGLISH -> {
                if (cfg.engineMode != VoiceEngineMode.BUILT_IN) return null
                if (cfg.englishVoiceSource != EnglishVoiceSource.BUILT_IN) return null
                val pack = packManager.getInstalledVoice(VoicePackCatalog.ID_EN_US) ?: return null
                val spec = VoicePackCatalog.findById(pack.id) ?: return null
                spec to pack
            }
        }
    }

    fun canHandleBuiltIn(targetLanguage: AppLanguage): Boolean = resolveBuiltInPack(targetLanguage) != null

    fun hasInstalledPersianBuiltIn(): Boolean =
        !isNativeAbiUnsupported && packManager.hasAnyInstalledPersianVoice()

    fun isSpeakingOrQueued(): Boolean = player.isSpeakingOrQueued()

    fun setNavigating(navigating: Boolean) {
        backend.setNavigating(navigating)
        if (navigating) {
            val cfg = configRef.get()
            val prefLang = cfg.voiceLanguageOverride.resolveLanguage(AppLanguage.PERSIAN)
            val pair = resolveBuiltInPack(prefLang) ?: resolveBuiltInPack(AppLanguage.ENGLISH)
            if (pair != null && backend is SherpaOfflineTtsEngine) {
                backend.preloadAsync(pair.second, cfg.speechRate)
            }
        }
    }

    fun updatePlannedNextPhrases(targetLanguage: AppLanguage, phrases: List<String>) {
        plannedNextRef.set(targetLanguage to phrases.filter { it.isNotBlank() }.take(VoicePrerenderCache.MAX_PRERENDER_AHEAD))
    }

    fun trySpeak(
        rawText: String,
        targetLanguage: AppLanguage,
        priority: SpeechPriority,
        isStillValid: () -> Boolean = { true },
        forcePreempt: Boolean = false,
        onStarted: (() -> Unit)? = null,
        onCompleted: (() -> Unit)? = null,
        onNotConsumed: ((String) -> Unit)? = null,
        onFallbackToSystem: (reason: String) -> Unit
    ): Boolean {
        if (rawText.isBlank()) return false
        val pair = resolveBuiltInPack(targetLanguage) ?: return false
        val (spec, pack) = pair
        val cfg = configRef.get()
        val offlinePriority = mapPriority(priority)
        val maxWaitMs = when (offlinePriority) {
            OfflineVoicePriority.IMMINENT_MANEUVER -> 5_000L
            OfflineVoicePriority.LANE -> 6_500L
            OfflineVoicePriority.CRITICAL_ALERT -> 5_000L
            OfflineVoicePriority.INFO -> 4_500L
        }
        val enPack = packManager.getInstalledVoice(VoicePackCatalog.ID_EN_US)
        val hasBilingualOrEn = spec.isBilingual || enPack != null || cfg.englishVoiceSource == EnglishVoiceSource.SYSTEM_GOOGLE
        val normalized = SpeechTextNormalizer.normalize(rawText, targetLanguage, hasBilingualOrEn)
        if (normalized.isBlank()) return false
        val cacheKey = prerenderCache.makeKey(normalized, spec.id, cfg.speechRate)
        var cacheHit = false

        VoiceDiagnosticsStore.updateActiveEngine("Built-in (sherpa-onnx)", spec.id)

        player.enqueue(
            priority = offlinePriority,
            textPreview = rawText.take(80),
            maxWaitMs = maxWaitMs,
            forcePreempt = forcePreempt,
            isStillValid = isStillValid,
            synthesizeAction = {
                val cached = prerenderCache.get(cacheKey)
                if (cached != null) {
                    cacheHit = true
                    cached
                } else {
                    val synthesized = synthesizeWithSpec(normalized, targetLanguage, spec, pack, enPack, cfg.speechRate)
                    if (synthesized != null) prerenderCache.put(cacheKey, synthesized)
                    synthesized
                }
            },
            onPlaybackResult = { status, reason, pcm, startLatencyMs, playbackMs ->
                VoiceDiagnosticsStore.recordUtterance(
                    VoiceUtteranceDiag(
                        timestampMs = clockMs(),
                        textPreview = rawText.take(72),
                        engineUsed = "Built-in (sherpa-onnx)",
                        voiceId = spec.id,
                        synthesisMs = if (cacheHit) 0L else (pcm?.synthesisMs ?: 0L),
                        rtf = pcm?.rtf ?: 0.0,
                        startLatencyMs = startLatencyMs,
                        playbackMs = playbackMs,
                        status = status,
                        reason = reason,
                        cacheHit = cacheHit
                    )
                )
                when (status) {
                    VoiceUtteranceStatus.COMPLETED -> {
                        onStarted?.invoke()
                        onCompleted?.invoke()
                    }
                    VoiceUtteranceStatus.INTERRUPTED,
                    VoiceUtteranceStatus.DROPPED_STALE,
                    VoiceUtteranceStatus.FAILED -> onNotConsumed?.invoke(reason)
                    VoiceUtteranceStatus.FALLBACK_SYSTEM_TTS -> Unit
                }
            },
            onFallbackToSystem = { reason ->
                VoiceDiagnosticsStore.recordFallbackReason(reason)
                VoiceDiagnosticsStore.recordUtterance(
                    VoiceUtteranceDiag(
                        timestampMs = clockMs(),
                        textPreview = rawText.take(72),
                        engineUsed = "System TTS (fallback)",
                        voiceId = spec.id,
                        synthesisMs = 0L,
                        rtf = 0.0,
                        startLatencyMs = 0L,
                        playbackMs = 0L,
                        status = VoiceUtteranceStatus.FALLBACK_SYSTEM_TTS,
                        reason = reason,
                        cacheHit = false
                    )
                )
                onFallbackToSystem(reason)
            }
        )
        return true
    }

    fun playVoicePackSample(voiceId: String): Boolean {
        if (isNativeAbiUnsupported) return false
        val spec = VoicePackCatalog.findById(voiceId) ?: return false
        val pack = packManager.getInstalledVoice(voiceId) ?: return false
        val cfg = configRef.get()
        val lang = if (spec.isPersianCapable) AppLanguage.PERSIAN else AppLanguage.ENGLISH
        val sampleText = if (lang == AppLanguage.PERSIAN) spec.sampleTextFa else spec.sampleTextEn
        val enPack = packManager.getInstalledVoice(VoicePackCatalog.ID_EN_US)
        val normalized = SpeechTextNormalizer.normalize(sampleText, lang, spec.isBilingual || enPack != null || cfg.englishVoiceSource == EnglishVoiceSource.SYSTEM_GOOGLE)
        VoiceDiagnosticsStore.updateActiveEngine("Built-in (sherpa-onnx)", spec.id)

        player.enqueue(
            priority = OfflineVoicePriority.IMMINENT_MANEUVER,
            textPreview = sampleText.take(80),
            maxWaitMs = 8_000L,
            forcePreempt = true,
            isStillValid = { true },
            synthesizeAction = {
                synthesizeWithSpec(normalized, lang, spec, pack, enPack, cfg.speechRate)
            },
            onPlaybackResult = { status, reason, pcm, startLatencyMs, playbackMs ->
                VoiceDiagnosticsStore.recordUtterance(
                    VoiceUtteranceDiag(
                        timestampMs = clockMs(),
                        textPreview = sampleText.take(72),
                        engineUsed = "Built-in (sherpa-onnx)",
                        voiceId = spec.id,
                        synthesisMs = pcm?.synthesisMs ?: 0L,
                        rtf = pcm?.rtf ?: 0.0,
                        startLatencyMs = startLatencyMs,
                        playbackMs = playbackMs,
                        status = status,
                        reason = reason,
                        cacheHit = false
                    )
                )
            },
            onFallbackToSystem = { reason ->
                VoiceDiagnosticsStore.recordFallbackReason("sample_failed:$reason")
            }
        )
        return true
    }

    private fun synthesizeWithSpec(
        normalizedText: String,
        targetLanguage: AppLanguage,
        spec: VoicePackSpec,
        pack: InstalledVoicePack,
        englishPack: InstalledVoicePack?,
        speechRate: Float
    ): SynthesizedPcm? {
        return if (targetLanguage == AppLanguage.PERSIAN) {
            MixedLanguagePcmStitcher.synthesizePersianOrMixed(
                normalizedText = normalizedText,
                persianSpec = spec,
                persianPack = pack,
                englishPack = englishPack,
                speechRate = speechRate,
                backend = backend,
                synthesizeEnglishFallback = { latinSeg ->
                    if (configRef.get().englishVoiceSource == EnglishVoiceSource.SYSTEM_GOOGLE) {
                        systemEnglishSynth.synthesizeEnglishToPcm(latinSeg)
                    } else null
                }
            )
        } else {
            backend.synthesize(pack, normalizedText, speechRate)
        }
    }

    private fun schedulePrerenderOfPlannedPhrases() {
        val (lang, phrases) = plannedNextRef.get()
        if (phrases.isEmpty()) return
        val pair = resolveBuiltInPack(lang) ?: return
        val (spec, pack) = pair
        val cfg = configRef.get()
        val enPack = packManager.getInstalledVoice(VoicePackCatalog.ID_EN_US)
        val hasBilingualOrEn = spec.isBilingual || enPack != null || cfg.englishVoiceSource == EnglishVoiceSource.SYSTEM_GOOGLE
        val normalizedTargets = phrases.mapNotNull { raw ->
            SpeechTextNormalizer.normalize(raw, lang, hasBilingualOrEn).takeIf { it.isNotBlank() }
        }
        prerenderCache.prerenderPlannedAsync(normalizedTargets, spec.id, cfg.speechRate) { norm ->
            synthesizeWithSpec(norm, lang, spec, pack, enPack, cfg.speechRate)
        }
    }

    fun stopAll(reason: String = "explicit_stop") {
        player.stopAll(reason)
    }

    fun shutdown() {
        player.stopAll("shutdown")
        prerenderCache.clear()
        systemEnglishSynth.shutdown()
        backend.releaseAll()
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

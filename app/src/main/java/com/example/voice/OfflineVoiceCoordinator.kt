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

/** Coordinates V2-V10 offline neural voice pipeline (language override, fallback, preloading, T1 transliteration, diagnostics). */
class OfflineVoiceCoordinator(
    context: Context,
    private val packManager: VoicePackManager,
    onAcquireDuckingFocus: () -> Unit,
    onReleaseDuckingFocus: () -> Unit,
    private val backend: OfflineSynthesizerBackend = SherpaOfflineTtsEngine(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    val selfTest: VoiceSelfTest = VoiceSelfTest(File(context.applicationContext.filesDir, "voices"), backend, clockMs = clockMs),
    val prerenderCache: VoicePrerenderCache = VoicePrerenderCache(),
    private val dictWaitTimeoutMs: Long = TranslitDictionaryWaiter.DEFAULT_WAIT_TIMEOUT_MS
) {
    private val appContext = context.applicationContext
    private val systemEnglishSynth = SystemEnglishSegmentSynthesizer(appContext)
    private val configRef = AtomicReference(VoicePreferencesConfig())
    private val plannedNextRef = AtomicReference<Pair<AppLanguage, List<String>>>(AppLanguage.ENGLISH to emptyList())
    private val failedFallbackNotified = AtomicBoolean(false)
    private val switchedFallbackNotified = AtomicBoolean(false)
    @Volatile private var appLanguage: AppLanguage = AppLanguage.ENGLISH

    @Volatile var onBuiltInPersianFailedOnce: ((String) -> Unit)? = null
    @Volatile var onBuiltInPersianSwitchedOnce: ((VoicePackSpec) -> Unit)? = null

    private val player = NavPcmAudioPlayer(
        onAcquireDuckingFocus = onAcquireDuckingFocus, onReleaseDuckingFocus = onReleaseDuckingFocus,
        boostDbProvider = { configRef.get().boostDb }, clockMs = clockMs
    ).apply { onUtteranceCompletedCallback = { schedulePrerenderOfPlannedPhrases() } }

    val currentConfig: VoicePreferencesConfig get() = configRef.get()
    val isNativeAbiUnsupported: Boolean get() = (backend as? SherpaOfflineTtsEngine)?.isNativeAbiUnsupported == true

    fun setAppLanguage(language: AppLanguage) { appLanguage = language; maybePreloadTranslitDictionary(configRef.get()) }
    private fun maybePreloadTranslitDictionary(config: VoicePreferencesConfig) {
        if (TranslitDictionaryWaiter.shouldPreloadForApp(appLanguage, config, resolveBuiltInPack(AppLanguage.PERSIAN) != null)) TranslitDictionaryHolder.preloadAsync(appContext)
    }

    fun updateConfig(config: VoicePreferencesConfig) {
        val prev = configRef.getAndSet(config)
        if (prev.selectedPersianVoiceId != config.selectedPersianVoiceId || prev.englishVoiceSource != config.englishVoiceSource ||
            prev.persianStreetNameMode != config.persianStreetNameMode || kotlin.math.abs(prev.speechRate - config.speechRate) > 0.01f
        ) {
            prerenderCache.clear()
            if (prev.selectedPersianVoiceId != config.selectedPersianVoiceId) { failedFallbackNotified.set(false); switchedFallbackNotified.set(false) }
        }
        val builtIn = resolveBuiltInPack(config.voiceLanguageOverride.resolveLanguage(appLanguage))
        if (builtIn != null) VoiceDiagnosticsStore.updateActiveEngine("Built-in (sherpa-onnx)", builtIn.first.id)
        else VoiceDiagnosticsStore.updateActiveEngine("System TTS", "System default")
        maybePreloadTranslitDictionary(config)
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
                    val alt = PersianVoiceFallbackResolver.findFallbackPack(pack.id, packManager, selfTest)
                    if (alt != null) {
                        if (switchedFallbackNotified.compareAndSet(false, true)) onBuiltInPersianSwitchedOnce?.invoke(alt.first)
                        return alt
                    }
                    if (failedFallbackNotified.compareAndSet(false, true)) onBuiltInPersianFailedOnce?.invoke(selfTest.getResult(pack.id)?.reason.orEmpty())
                    return null
                }
                val spec = VoicePackCatalog.findById(pack.id) ?: return null; spec to pack
            }
            AppLanguage.ENGLISH -> {
                if (cfg.engineMode != VoiceEngineMode.BUILT_IN || cfg.englishVoiceSource != EnglishVoiceSource.BUILT_IN) return null
                val pack = packManager.getInstalledVoice(VoicePackCatalog.ID_EN_US) ?: return null
                if (selfTest.isVoiceFailed(pack.id)) return null
                val spec = VoicePackCatalog.findById(pack.id) ?: return null; spec to pack
            }
        }
    }

    fun canHandleBuiltIn(targetLanguage: AppLanguage): Boolean = resolveBuiltInPack(targetLanguage) != null
    fun hasInstalledPersianBuiltIn(): Boolean = !isNativeAbiUnsupported && resolveBuiltInPack(AppLanguage.PERSIAN) != null
    fun isSpeakingOrQueued(): Boolean = player.isSpeakingOrQueued()

    fun setNavigating(navigating: Boolean) { backend.setNavigating(navigating); if (navigating) preloadForCarSession() }
    fun preloadForCarSession() {
        val cfg = configRef.get(); val needEnForMixed = cfg.persianStreetNameMode == com.example.data.preferences.PersianStreetNameVoiceMode.ENGLISH_VOICE
        val faPack = resolveBuiltInPack(AppLanguage.PERSIAN)?.second
        if (faPack != null && !needEnForMixed) TranslitDictionaryHolder.preloadAsync(appContext)
        if (backend is SherpaOfflineTtsEngine) {
            val toPreload = buildList {
                faPack?.let { add(it) }
                packManager.getInstalledVoice(VoicePackCatalog.ID_EN_US)?.let { en ->
                    if (!selfTest.isVoiceFailed(en.id) && (cfg.englishVoiceSource == EnglishVoiceSource.BUILT_IN || (needEnForMixed && isNotEmpty()))) add(en)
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
        val cfg = configRef.get(); val offlinePriority = mapPriority(priority)
        val maxWaitMs = when (offlinePriority) {
            OfflineVoicePriority.IMMINENT_MANEUVER, OfflineVoicePriority.CRITICAL_ALERT -> 5_000L
            OfflineVoicePriority.LANE -> 6_500L
            OfflineVoicePriority.INFO -> 4_500L
        }
        val useTranslit = shouldUsePersianTranslit(targetLanguage, cfg)
        val enPack = if (useTranslit) null else packManager.getInstalledVoice(VoicePackCatalog.ID_EN_US)?.takeUnless { selfTest.isVoiceFailed(it.id) }
        val hasBilingualOrEn = !useTranslit && (spec.isBilingual || enPack != null || cfg.englishVoiceSource == EnglishVoiceSource.SYSTEM_GOOGLE)
        val modeTag = cfg.persianStreetNameMode.code; var cacheHit = false
        VoiceDiagnosticsStore.updateActiveEngine("Built-in (sherpa-onnx)", spec.id)

        player.enqueue(
            priority = offlinePriority, textPreview = rawText.take(80), maxWaitMs = maxWaitMs,
            forcePreempt = forcePreempt, isStillValid = isStillValid,
            synthesizeAction = {
                val out = TranslitDictionaryWaiter.normalizeForSpeech(appContext, rawText, targetLanguage, hasBilingualOrEn, useTranslit, dictWaitTimeoutMs)
                if (out.normalizedText.isBlank()) return@enqueue null
                val cacheKey = prerenderCache.makeKey(out.normalizedText, spec.id, cfg.speechRate, modeTag, out.dictionaryLoaded)
                val cached = if (out.usedFallback) null else prerenderCache.get(cacheKey)
                if (cached != null) { cacheHit = true; cached }
                else synthesizeWithSpec(out.normalizedText, targetLanguage, spec, pack, enPack, cfg.speechRate)?.also {
                    if (!out.usedFallback) prerenderCache.put(cacheKey, it)
                }
            },
            onPlaybackResult = { status, reason, pcm, startLatencyMs, playbackMs ->
                VoiceDiagnosticsStore.recordUtterance(
                    VoiceUtteranceDiag(
                        clockMs(), rawText.take(72), "Built-in (sherpa-onnx)", spec.id,
                        if (cacheHit) 0L else (pcm?.synthesisMs ?: 0L), pcm?.rtf ?: 0.0, startLatencyMs, playbackMs, status, reason, cacheHit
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
            onResult?.invoke(false, VoiceDiagnosticsStore.snapshot.value.abiFallbackNotice ?: "arm64_required"); return false
        }
        val spec = VoicePackCatalog.findById(voiceId) ?: run { onResult?.invoke(false, "unknown_voice"); return false }
        val pack = packManager.getInstalledVoice(voiceId) ?: run { onResult?.invoke(false, "voice_not_installed"); return false }
        val cfg = configRef.get(); val lang = if (spec.isPersianCapable) AppLanguage.PERSIAN else AppLanguage.ENGLISH
        val sampleText = if (lang == AppLanguage.PERSIAN) spec.sampleTextFa else spec.sampleTextEn
        val useTranslit = shouldUsePersianTranslit(lang, cfg)
        val enPack = if (useTranslit) null else packManager.getInstalledVoice(VoicePackCatalog.ID_EN_US)
        val hasBilingualOrEn = !useTranslit && (spec.isBilingual || enPack != null || cfg.englishVoiceSource == EnglishVoiceSource.SYSTEM_GOOGLE)
        VoiceDiagnosticsStore.updateActiveEngine("Built-in (sherpa-onnx)", spec.id)

        player.enqueue(
            priority = OfflineVoicePriority.IMMINENT_MANEUVER, textPreview = sampleText.take(80), maxWaitMs = 8_000L,
            forcePreempt = true, isStillValid = { true },
            synthesizeAction = {
                val out = TranslitDictionaryWaiter.normalizeForSpeech(appContext, sampleText, lang, hasBilingualOrEn, useTranslit, dictWaitTimeoutMs)
                synthesizeWithSpec(out.normalizedText, lang, spec, pack, enPack, cfg.speechRate)
            },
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

    private fun shouldUsePersianTranslit(lang: AppLanguage, cfg: VoicePreferencesConfig): Boolean =
        lang == AppLanguage.PERSIAN && cfg.persianStreetNameMode == com.example.data.preferences.PersianStreetNameVoiceMode.PERSIAN_VOICE

    private fun synthesizeWithSpec(
        normalizedText: String, targetLanguage: AppLanguage, spec: VoicePackSpec,
        pack: InstalledVoicePack, englishPack: InstalledVoicePack?, speechRate: Float
    ): SynthesizedPcm? {
        com.example.util.CrashLoopGuard.setActiveFeatureContext(appContext, com.example.util.CrashFeatureContext.BUILT_IN_VOICE)
        return try {
            if (targetLanguage == AppLanguage.PERSIAN) {
                MixedLanguagePcmStitcher.synthesizePersianOrMixed(normalizedText, spec, pack, englishPack, speechRate, backend) { latinSeg ->
                    if (configRef.get().englishVoiceSource == EnglishVoiceSource.SYSTEM_GOOGLE) systemEnglishSynth.synthesizeEnglishToPcm(latinSeg) else null
                }
            } else backend.synthesize(pack, normalizedText, speechRate)
        } finally {
            com.example.util.CrashLoopGuard.setActiveFeatureContext(appContext, com.example.util.CrashFeatureContext.NONE)
        }
    }

    private fun schedulePrerenderOfPlannedPhrases() {
        val (lang, phrases) = plannedNextRef.get()
        if (phrases.isEmpty()) return
        val (spec, pack) = resolveBuiltInPack(lang) ?: return
        val cfg = configRef.get(); val useTranslit = shouldUsePersianTranslit(lang, cfg)
        val dict = if (useTranslit) TranslitDictionaryHolder.currentOrNull() else null
        if (useTranslit && dict == null) { TranslitDictionaryHolder.preloadAsync(appContext); return }
        val enPack = if (useTranslit) null else packManager.getInstalledVoice(VoicePackCatalog.ID_EN_US)
        val hasBi = !useTranslit && (spec.isBilingual || enPack != null || cfg.englishVoiceSource == EnglishVoiceSource.SYSTEM_GOOGLE)
        val targets = phrases.mapNotNull { SpeechTextNormalizer.normalize(it, lang, hasBi, useTranslit, dict).takeIf { n -> n.isNotBlank() } }
        prerenderCache.prerenderPlannedAsync(targets, spec.id, cfg.speechRate, cfg.persianStreetNameMode.code, useTranslit) { synthesizeWithSpec(it, lang, spec, pack, enPack, cfg.speechRate) }
    }

    fun trimMemory(critical: Boolean): List<String> {
        val released = mutableListOf<String>()
        if (prerenderCache.size() > 0) {
            prerenderCache.clear()
            released.add("voice_prerender_cache")
        }
        val activeVoiceId = resolveBuiltInPack(resolveEffectiveLanguage(appLanguage))?.first?.id
        val unloadedVoices = (backend as? SherpaOfflineTtsEngine)?.unloadSecondaryModels(activeVoiceId).orEmpty()
        unloadedVoices.forEach { released.add("tts_model:$it") }
        if (critical && !(isSpeakingOrQueued() && resolveEffectiveLanguage(appLanguage) == AppLanguage.PERSIAN)) {
            if (TranslitDictionaryHolder.dropCachedDictionary()) {
                released.add("translit_dictionary")
            }
        }
        return released
    }

    fun stopAll(reason: String = "explicit_stop") = player.stopAll(reason)
    fun shutdown() { player.stopAll("shutdown"); prerenderCache.clear(); systemEnglishSynth.shutdown(); backend.releaseAll() }

    companion object {
        fun mapPriority(priority: SpeechPriority): OfflineVoicePriority = when (priority) {
            SpeechPriority.REROUTE, SpeechPriority.IMMINENT_MANEUVER -> OfflineVoicePriority.IMMINENT_MANEUVER
            SpeechPriority.LANE_CUE, SpeechPriority.PREPARATION_MANEUVER -> OfflineVoicePriority.LANE
            SpeechPriority.CRITICAL_ALERT -> OfflineVoicePriority.CRITICAL_ALERT
            SpeechPriority.LOW_PRIORITY_ALERT -> OfflineVoicePriority.INFO
        }
    }
}

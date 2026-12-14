package com.example.navigation

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.speech.tts.TextToSpeech
import com.example.data.preferences.VoiceLanguageOverride
import com.example.data.preferences.VoicePreferencesConfig
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.util.CrashLogManager
import com.example.voice.OfflineVoiceCoordinator
import com.example.voice.VoicePackManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor

/**
 * Bilingual voice guidance coordinator for American English (en-US) and Persian (fa-IR).
 * Uses [OfflineVoiceCoordinator] (sherpa-onnx VITS) when a built-in voice pack is installed and selected,
 * with automatic per-utterance fallback to Android System TTS ([VoiceTtsEngineSelector] + [VoiceSpeechQueue]).
 */
class VoiceGuidanceManager(
    context: Context,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    ttsFactory: SystemTtsFactory = DefaultSystemTtsFactory,
    preferredEngineProvider: (() -> String?)? = null,
    initExecutor: Executor? = null,
    voicePackManager: VoicePackManager? = null
) : TextToSpeech.OnInitListener {

    private val appContext = context.applicationContext

    data class SpeechSegment(val text: String, val isEnglish: Boolean)
    enum class VoiceSampleResult { STARTED, ENGINE_NOT_READY, PERSIAN_VOICE_UNAVAILABLE, SPEAK_FAILED }
    data class TtsDiagnosticsInfo(
        val enginePackage: String = "", val engineLabel: String = "",
        val persianEnginePackage: String = "", val persianEngineLabel: String = "",
        val englishEnginePackage: String = "", val englishEngineLabel: String = "",
        val isInitialized: Boolean = false, val initFailed: Boolean = false,
        val isPersianAvailable: Boolean = false, val isPersianInstalled: Boolean = false,
        val isEnglishUsAvailable: Boolean = false, val isEnglishUsInstalled: Boolean = false
    )

    private var currentLanguage: AppLanguage = AppLanguage.ENGLISH
    private var persianVoiceMode: PersianVoiceMode = PersianVoiceMode.SYSTEM_TTS
    private var useEnglishVoiceInPersianMode: Boolean = false
    private var voiceConfig: VoicePreferencesConfig = VoicePreferencesConfig()
    private var voiceEnabled: Boolean = true
    private var lastOverspeedBeepMs: Long = 0L
    private var lastCameraChimeMs: Long = 0L
    private val stageTracker = VoiceStageClaimTracker()
    private val laneChangeTonePlayer = LaneChangeTonePlayer()

    @Volatile var onStageNotConsumed: ((routeId: String?, maneuverIndex: Int, stage: String) -> Unit)? = null

    private val resolvedPreferredEngineProvider: () -> String? =
        preferredEngineProvider ?: { DefaultSystemTtsFactory.readPreferredEnginePackage(appContext) }

    private val engineSelector: VoiceTtsEngineSelector = if (initExecutor != null) {
        VoiceTtsEngineSelector(appContext, createUtteranceCallbacks(), ttsFactory, resolvedPreferredEngineProvider, initExecutor)
    } else {
        VoiceTtsEngineSelector(appContext, createUtteranceCallbacks(), ttsFactory, resolvedPreferredEngineProvider)
    }

    private val offlineCoordinator: OfflineVoiceCoordinator? = voicePackManager?.let { pm ->
        OfflineVoiceCoordinator(
            context = appContext, packManager = pm,
            onAcquireDuckingFocus = { engineSelector.acquireNavigationAudioFocus(VoiceTtsEngineSelector.FOCUS_OWNER_SPEECH) },
            onReleaseDuckingFocus = { engineSelector.releaseNavigationAudioFocus(VoiceTtsEngineSelector.FOCUS_OWNER_SPEECH) },
            clockMs = clockMs
        )
    }

    private fun createUtteranceCallbacks(): TtsUtteranceCallbacks = object : TtsUtteranceCallbacks {
        override fun onStart(utteranceId: String) = speechQueue.handleUtteranceStarted(utteranceId)
        override fun onDone(utteranceId: String) = speechQueue.handleUtteranceDone(utteranceId)
        override fun onStop(utteranceId: String, interrupted: Boolean) = speechQueue.handleUtteranceStopped(utteranceId, interrupted)
        override fun onError(utteranceId: String, errorCode: Int) = speechQueue.handleUtteranceError(utteranceId, errorCode)
    }

    private fun notifyStageNotConsumed(ctx: SpeechContextTag) {
        stageTracker.markNotConsumed(ctx)
        val idx = ctx.maneuverIndex
        if (idx != null && ctx.stage.isNotBlank()) onStageNotConsumed?.invoke(ctx.routeId, idx, ctx.stage)
    }

    private val speechQueue: VoiceSpeechQueue = VoiceSpeechQueue(
        appContext = appContext, engineSelector = engineSelector, isVoiceEnabledProvider = { voiceEnabled },
        clockMsProvider = clockMs,
        onInstructionStarted = { stageTracker.markStarted(it) },
        onInstructionCompleted = { stageTracker.markCompleted(it) },
        onInstructionNotConsumed = { ctx, _ -> notifyStageNotConsumed(ctx) }
    )
    private val turnFocusAudioPlayer = TurnFocusAudioPlayer(
        context = appContext, clockMs = clockMs,
        onAcquireFocus = { engineSelector.acquireNavigationAudioFocus(VoiceTtsEngineSelector.FOCUS_OWNER_BEEPS) },
        onReleaseFocus = { engineSelector.releaseNavigationAudioFocus(VoiceTtsEngineSelector.FOCUS_OWNER_BEEPS) }
    )

    val isPersianVoiceAvailable: StateFlow<Boolean> = engineSelector.isPersianVoiceAvailable
    val ttsDiagnostics: StateFlow<TtsDiagnosticsInfo> = engineSelector.ttsDiagnostics
    private val _lastSpokenText = MutableStateFlow("")
    val lastSpokenText: StateFlow<String> = _lastSpokenText.asStateFlow()

    init { engineSelector.persianVoiceMode = persianVoiceMode; engineSelector.createBaseEngine(this) }

    fun setPlaybackSink(sink: SpeechPlaybackSink?) { speechQueue.playbackSink = sink }
    fun setTraceSink(sink: SpeechTraceSink?) { speechQueue.setTraceSink(sink) }
    fun getRecentSpeechTraces(): List<SpeechTraceRecord> = speechQueue.getRecentTraces()
    fun setTestEngineDriver(driver: TtsEngineDriver?) { engineSelector.testEngineDriver = driver; engineSelector.refreshTtsDiagnostics() }
    fun hasStageStarted(routeId: String?, maneuverIndex: Int, stage: String): Boolean = stageTracker.hasStarted(routeId, maneuverIndex, stage)
    fun hasStageCompleted(routeId: String?, maneuverIndex: Int, stage: String): Boolean = stageTracker.hasCompleted(routeId, maneuverIndex, stage)
    fun updateOfflineVoiceConfig(config: VoicePreferencesConfig) {
        voiceConfig = config; offlineCoordinator?.updateConfig(config)
        val eff = resolveEffectiveLanguage(currentLanguage); if (engineSelector.isReadyForLanguage(eff)) engineSelector.applyLanguage(eff)
    }
    fun setNavigating(navigating: Boolean) { offlineCoordinator?.setNavigating(navigating) }; fun preloadForCarSession() { offlineCoordinator?.preloadForCarSession() }
    fun updatePlannedNextPhrases(appLanguage: AppLanguage, phrases: List<String>) { offlineCoordinator?.updatePlannedNextPhrases(resolveEffectiveLanguage(appLanguage), phrases) }
    fun playBuiltInVoicePackSample(voiceId: String, onResult: ((Boolean, String?) -> Unit)? = null): Boolean = offlineCoordinator?.playVoicePackSample(voiceId, onResult) == true
    fun hasBuiltInPersianInstalled(): Boolean = offlineCoordinator?.hasInstalledPersianBuiltIn() == true
    fun getVoiceSelfTest(): com.example.voice.VoiceSelfTest? = offlineCoordinator?.selfTest
    fun setOnBuiltInPersianFailedListener(listener: ((String) -> Unit)?, switched: ((com.example.voice.VoicePackSpec) -> Unit)? = null) { offlineCoordinator?.onBuiltInPersianFailedOnce = listener; offlineCoordinator?.onBuiltInPersianSwitchedOnce = switched }
    private fun canUseBuiltIn(lang: AppLanguage): Boolean = engineSelector.testEngineDriver == null && offlineCoordinator?.canHandleBuiltIn(lang) == true
    private fun isAnyEngineReadyFor(lang: AppLanguage): Boolean = canUseBuiltIn(lang) || engineSelector.isReadyForLanguage(lang)

    private fun dispatchSpeech(
        text: String, effectiveLanguage: AppLanguage, priority: SpeechPriority,
        context: SpeechContextTag = SpeechContextTag(), isStillValid: () -> Boolean = { true }, forcePreempt: Boolean = false
    ): Boolean {
        if (!voiceEnabled || text.isBlank()) return false
        if (canUseBuiltIn(effectiveLanguage)) {
            val handled = offlineCoordinator!!.trySpeak(
                rawText = text, targetLanguage = effectiveLanguage, priority = priority,
                isStillValid = isStillValid, forcePreempt = forcePreempt,
                onStarted = { stageTracker.markStarted(context) }, onCompleted = { stageTracker.markCompleted(context) }, onNotConsumed = { notifyStageNotConsumed(context) },
                onFallbackToSystem = {
                    if (effectiveLanguage == AppLanguage.PERSIAN && !isPersianVoiceAvailable.value) com.example.voice.VoiceDiagnosticsStore.recordFallbackReason("fallback_without_persian_system_voice")
                    if (voiceEnabled && isStillValid() && engineSelector.isReadyForLanguage(effectiveLanguage)) speechQueue.speakRaw(text, effectiveLanguage, priority, context, isStillValid, forcePreempt)
                }
            )
            if (handled) return true
        }
        return speechQueue.speakRaw(text, effectiveLanguage, priority, context, isStillValid, forcePreempt)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            runCatching {
                engineSelector.markBaseInitialized()
                engineSelector.applyLanguage(resolveEffectiveLanguage(currentLanguage))
            }.onFailure { CrashLogManager.logError(appContext, "TTS", "TextToSpeech onInit setup failed", it) }
        } else engineSelector.markBaseInitFailed()
    }

    fun refreshPreferredEngineIfChanged(): Boolean = engineSelector.refreshPreferredEngineIfChanged(this)
    fun awaitTtsReady(timeoutMs: Long = 2_000L): Boolean = engineSelector.awaitInitialization(timeoutMs)
    fun refreshTtsDiagnostics(): TtsDiagnosticsInfo = engineSelector.refreshTtsDiagnostics()
    fun checkPersianAvailability(): Boolean = hasBuiltInPersianInstalled() || refreshTtsDiagnostics().let { it.isPersianAvailable && it.isPersianInstalled }
    fun setLanguage(language: AppLanguage) { currentLanguage = language; offlineCoordinator?.setAppLanguage(language); val eff = resolveEffectiveLanguage(language); if (engineSelector.isReadyForLanguage(eff)) engineSelector.applyLanguage(eff) }
    fun setPersianVoiceMode(mode: PersianVoiceMode) {
        persianVoiceMode = mode; useEnglishVoiceInPersianMode = (mode == PersianVoiceMode.ENGLISH_VOICE)
        engineSelector.persianVoiceMode = mode; engineSelector.refreshTtsDiagnostics()
        val eff = resolveEffectiveLanguage(currentLanguage); if (engineSelector.isReadyForLanguage(eff)) engineSelector.applyLanguage(eff)
    }
    fun setUseEnglishVoiceInPersianMode(enabled: Boolean) = setPersianVoiceMode(if (enabled) PersianVoiceMode.ENGLISH_VOICE else PersianVoiceMode.SYSTEM_TTS)
    fun setVoiceEnabled(enabled: Boolean) { voiceEnabled = enabled; if (!enabled) { stopSpeaking(reason = "voice_disabled"); engineSelector.abandonDuckingFocus() } }
    fun isSpeakingOrQueued(): Boolean = speechQueue.isSpeakingOrQueued() || offlineCoordinator?.isSpeakingOrQueued() == true

    private fun resolveEffectiveLanguage(requested: AppLanguage): AppLanguage {
        val target = voiceConfig.voiceLanguageOverride.resolveLanguage(requested)
        if (target == AppLanguage.ENGLISH) return AppLanguage.ENGLISH
        if (canUseBuiltIn(AppLanguage.PERSIAN)) return AppLanguage.PERSIAN
        val legacyEnOverride = voiceConfig.voiceLanguageOverride == VoiceLanguageOverride.SAME_AS_APP &&
            (persianVoiceMode == PersianVoiceMode.ENGLISH_VOICE || useEnglishVoiceInPersianMode)
        return when {
            legacyEnOverride -> AppLanguage.ENGLISH
            isPersianVoiceAvailable.value -> AppLanguage.PERSIAN
            else -> AppLanguage.ENGLISH
        }
    }

    fun speakManeuver(
        maneuver: RouteManeuver, distanceMeters: Double, unit: DistanceUnit, language: AppLanguage,
        announcementStage: String, includeLaneGuidance: Boolean = true, nextManeuver: RouteManeuver? = null,
        laneDecision: LaneGuidanceDecision? = null, routeId: String? = null,
        useShortCloseTurn: Boolean = false, isStillValid: () -> Boolean = { true }, mergedLaneSentence: String? = null,
        sectionProfile: LaneSectionProfile? = null, speedMps: Float = 0f, isHighway: Boolean = false,
        unknownBeforeApproachDrawMeters: Double? = null, maneuverReference: ManeuverReference? = null
    ): String {
        val effectiveLanguage = resolveEffectiveLanguage(language)
        val spokenDistMeters = if (speedMps > 0.5f && !VoicePhraseBuilder.isFinalTurnStage(announcementStage)) {
            SpeechTimingEstimator.roundSpokenDistanceMeters(SpeechTimingEstimator.expectedDistanceAtSpeechStartMeters(distanceMeters, speedMps, effectiveLanguage), unit)
        } else distanceMeters
        val utterance = formatSpokenInstruction(
            maneuver, spokenDistMeters, unit, effectiveLanguage, includeLaneGuidance && !useShortCloseTurn, announcementStage,
            if (useShortCloseTurn) null else nextManeuver, if (useShortCloseTurn) null else laneDecision,
            useShortCloseTurn, if (useShortCloseTurn) null else mergedLaneSentence, sectionProfile, speedMps, isHighway,
            unknownBeforeApproachDrawMeters, maneuverReference
        )
        _lastSpokenText.value = utterance
        val ctx = SpeechContextTag(routeId = routeId, maneuverIndex = maneuver.index, stage = announcementStage)
        if (!voiceEnabled) return utterance
        if (!isAnyEngineReadyFor(effectiveLanguage)) {
            speechQueue.speakRaw(utterance, effectiveLanguage, SpeechPriority.PREPARATION_MANEUVER, ctx, isStillValid)
            return utterance
        }
        val now = clockMs()
        val key = stageTracker.tryClaim(routeId, maneuver.index, announcementStage, now) ?: return utterance
        val priority = if (VoicePhraseBuilder.isFinalTurnStage(announcementStage) || announcementStage == NavigationSessionController.STAGE_ARRIVED) {
            SpeechPriority.IMMINENT_MANEUVER
        } else SpeechPriority.PREPARATION_MANEUVER
        if (dispatchSpeech(utterance, effectiveLanguage, priority, ctx, isStillValid)) stageTracker.confirmClaim(key, now)
        else stageTracker.releaseClaim(routeId, key)
        return utterance
    }

    fun speakStartInstruction(route: OfflineRoute, language: AppLanguage): String {
        val eff = resolveEffectiveLanguage(language); val utterance = formatStartInstruction(route, eff)
        if (utterance.isBlank()) return ""
        _lastSpokenText.value = utterance
        if (voiceEnabled && isAnyEngineReadyFor(eff)) {
            dispatchSpeech(utterance, eff, SpeechPriority.PREPARATION_MANEUVER, SpeechContextTag(route.id, 0, "start"))
            stageTracker.recordStandalone("route_start_${route.id}", clockMs())
        }
        return utterance
    }

    fun speakRerouting(language: AppLanguage): String {
        val eff = resolveEffectiveLanguage(language); val utterance = formatReroutingPrompt(eff)
        _lastSpokenText.value = utterance; stopSpeaking(reason = "preempted_by_reroute")
        if (voiceEnabled && isAnyEngineReadyFor(eff)) dispatchSpeech(utterance, eff, SpeechPriority.REROUTE, SpeechContextTag(stage = "rerouting"), forcePreempt = true)
        return utterance
    }

    fun speakArrival(maneuverType: ManeuverType, destinationName: String, language: AppLanguage): String {
        val eff = resolveEffectiveLanguage(language); val utterance = formatArrivalPrompt(maneuverType, destinationName, eff)
        _lastSpokenText.value = utterance
        if (voiceEnabled && isAnyEngineReadyFor(eff)) dispatchSpeech(utterance, eff, SpeechPriority.IMMINENT_MANEUVER, SpeechContextTag(stage = NavigationSessionController.STAGE_ARRIVED))
        return utterance
    }

    fun speakCustomText(text: String, language: AppLanguage): String {
        if (text.isBlank()) return ""
        val eff = resolveEffectiveLanguage(language); _lastSpokenText.value = text
        if (voiceEnabled && isAnyEngineReadyFor(eff)) dispatchSpeech(text, eff, SpeechPriority.PREPARATION_MANEUVER)
        return text
    }

    fun speakAfterCurrentSpeech(text: String, language: AppLanguage, context: SpeechContextTag = SpeechContextTag(), isStillValid: () -> Boolean = { true }): String {
        val eff = resolveEffectiveLanguage(language)
        if (text.isBlank() || !voiceEnabled || !isAnyEngineReadyFor(eff)) return text
        if (canUseBuiltIn(eff)) dispatchSpeech(text, eff, SpeechPriority.LOW_PRIORITY_ALERT, context, isStillValid)
        else if (isSpeakingOrQueued()) speechQueue.enqueueAfterCurrentSpeech(context, isStillValid) {
            if (voiceEnabled && engineSelector.isReadyForLanguage(eff) && isStillValid()) speechQueue.speakRaw(text, eff, SpeechPriority.LOW_PRIORITY_ALERT, context, isStillValid)
        } else if (isStillValid()) speechQueue.speakRaw(text, eff, SpeechPriority.LOW_PRIORITY_ALERT, context, isStillValid)
        return text
    }

    fun cancelStaleForManeuverOrReroute(activeRouteId: String?, activeManeuverIndex: Int?) {
        laneChangeTonePlayer.cancelPending(); turnFocusAudioPlayer.cancelPending()
        speechQueue.cancelStaleForContext(activeRouteId, activeManeuverIndex)
    }

    fun stopSpeaking(reason: String = "explicit_stop") {
        laneChangeTonePlayer.cancelPending(); turnFocusAudioPlayer.cancelPending()
        offlineCoordinator?.stopAll(reason); speechQueue.stopAllSpeech(clearPendingActions = true, reason = reason)
    }

    fun repeatLastInstruction(language: AppLanguage) {
        val text = _lastSpokenText.value; val eff = resolveEffectiveLanguage(language)
        if (text.isBlank() || !isAnyEngineReadyFor(eff)) return
        dispatchSpeech(text, eff, SpeechPriority.PREPARATION_MANEUVER, SpeechContextTag(stage = "repeat"), forcePreempt = true)
    }

    fun speakAlert(alert: AheadAlert, language: AppLanguage, unit: DistanceUnit = DistanceUnit.IMPERIAL): String {
        val eff = resolveEffectiveLanguage(language); val text = formatAlertAnnouncement(alert, eff, unit)
        val priority = when (alert.kind) {
            RoadAlertKind.SPEED_CAMERA, RoadAlertKind.RED_LIGHT_CAMERA, RoadAlertKind.RAILROAD_CROSSING,
            RoadAlertKind.USER_CRASH, RoadAlertKind.USER_ROAD_CLOSURE -> SpeechPriority.CRITICAL_ALERT
            else -> SpeechPriority.LOW_PRIORITY_ALERT
        }
        if (voiceEnabled && isAnyEngineReadyFor(eff)) dispatchSpeech(text, eff, priority, SpeechContextTag(stage = "alert_${alert.kind.name.lowercase()}"))
        return text
    }

    fun updateUserMotionForAlerts(lat: Double, lon: Double, headingDegrees: Float) = speechQueue.updateUserMotionForAlerts(lat, lon, headingDegrees)

    fun speakQueuedAlert(alert: AheadAlert, language: AppLanguage, unit: DistanceUnit = DistanceUnit.IMPERIAL): String {
        val eff = resolveEffectiveLanguage(language); val text = formatAlertAnnouncement(alert, eff, unit)
        if (!voiceEnabled || !isAnyEngineReadyFor(eff) || text.isBlank()) return text
        if (canUseBuiltIn(eff)) dispatchSpeech(text, eff, SpeechPriority.LOW_PRIORITY_ALERT)
        else if (isSpeakingOrQueued()) speechQueue.offerLowPriorityAlert(text, eff, alert.lat, alert.lon)
        else speechQueue.speakRaw(text, eff, SpeechPriority.LOW_PRIORITY_ALERT)
        return text
    }

    fun speakWeatherAlert(title: String, language: AppLanguage): String {
        val eff = resolveEffectiveLanguage(language)
        val text = if (eff == AppLanguage.PERSIAN) "هشدار هواشناسی شدید: $title" else "Severe weather alert: $title"
        if (voiceEnabled && isAnyEngineReadyFor(eff)) dispatchSpeech(text, eff, SpeechPriority.LOW_PRIORITY_ALERT)
        return text
    }

    fun playVoiceSample(appLanguage: AppLanguage): VoiceSampleResult {
        val target = voiceConfig.voiceLanguageOverride.resolveLanguage(appLanguage)
        if (canUseBuiltIn(target)) {
            val sample = if (target == AppLanguage.PERSIAN) PERSIAN_SAMPLE_TEXT else "In 1 mile, use the right two lanes to take exit 194B toward Portland."
            _lastSpokenText.value = sample
            return if (dispatchSpeech(sample, target, SpeechPriority.PREPARATION_MANEUVER, SpeechContextTag(stage = "test_sample"), forcePreempt = true)) VoiceSampleResult.STARTED else VoiceSampleResult.SPEAK_FAILED
        }
        val wantsFa = target == AppLanguage.PERSIAN && persianVoiceMode == PersianVoiceMode.SYSTEM_TTS && !useEnglishVoiceInPersianMode
        val diag = refreshTtsDiagnostics()
        if (!engineSelector.isInitialized) return VoiceSampleResult.ENGINE_NOT_READY
        if (wantsFa && !(diag.isPersianAvailable && diag.isPersianInstalled)) return VoiceSampleResult.PERSIAN_VOICE_UNAVAILABLE
        val eff = if (wantsFa) AppLanguage.PERSIAN else AppLanguage.ENGLISH
        val sample = if (eff == AppLanguage.PERSIAN) PERSIAN_SAMPLE_TEXT else "In 1 mile, use the right two lanes to take exit 194B toward Portland."
        _lastSpokenText.value = sample
        return if (speechQueue.speakRaw(sample, eff, SpeechPriority.PREPARATION_MANEUVER, SpeechContextTag(stage = "test_sample"), forcePreempt = true)) VoiceSampleResult.STARTED else VoiceSampleResult.SPEAK_FAILED
    }

    fun speakTestSample(language: AppLanguage): Boolean = playVoiceSample(language) == VoiceSampleResult.STARTED

    fun speakExplicitLanguageTest(targetLanguage: AppLanguage): Boolean {
        val sample = if (targetLanguage == AppLanguage.PERSIAN) PERSIAN_SAMPLE_TEXT else "RahYab English voice test. In half a mile, use the right lane to turn right onto Main Street."
        if (canUseBuiltIn(targetLanguage)) {
            _lastSpokenText.value = sample
            return dispatchSpeech(sample, targetLanguage, SpeechPriority.PREPARATION_MANEUVER, SpeechContextTag(stage = "test_lang"), forcePreempt = true)
        }
        val diag = refreshTtsDiagnostics()
        if (!engineSelector.isReadyForLanguage(targetLanguage)) return false
        if (targetLanguage == AppLanguage.PERSIAN && !(diag.isPersianAvailable && diag.isPersianInstalled)) return false
        _lastSpokenText.value = sample
        return speechQueue.speakRaw(sample, targetLanguage, SpeechPriority.PREPARATION_MANEUVER, SpeechContextTag(stage = "test_lang"), forcePreempt = true)
    }

    fun playOverspeedChime() {
        val now = clockMs(); if (now - lastOverspeedBeepMs < 6000L) return; lastOverspeedBeepMs = now
        runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 85).startTone(ToneGenerator.TONE_PROP_BEEP2, 220) }
    }

    fun playCameraAlertSound() {
        if (!voiceEnabled) return; val now = clockMs(); if (now - lastCameraChimeMs < 2000L) return; lastCameraChimeMs = now
        runCatching { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90).startTone(ToneGenerator.TONE_PROP_ACK, 180) }
    }

    fun playLaneChangeCue(
        event: LaneChangeCueEvent, maneuver: RouteManeuver, distanceMeters: Double, unit: DistanceUnit,
        language: AppLanguage, routeId: String? = null, isStillValid: () -> Boolean = { true },
        laneDecision: LaneGuidanceDecision? = null, verb: LaneVoiceVerb = LaneVoiceVerb.USE
    ): String {
        val eff = resolveEffectiveLanguage(language)
        val ctx = SpeechContextTag(routeId = routeId, maneuverIndex = maneuver.index, stage = "lane_cue")
        if (event.kind == LaneChangeCueKind.LAST_CHANCE) {
            if (voiceEnabled && isStillValid()) {
                if (isSpeakingOrQueued()) speechQueue.enqueueAfterCurrentSpeech(ctx, isStillValid) { if (isStillValid()) laneChangeTonePlayer.playSingleBeep() }
                else laneChangeTonePlayer.playSingleBeep()
            }
            return ""
        }
        val decision = laneDecision ?: if (maneuver.lanes.isNotEmpty()) LaneGuidanceDecision.evaluate(maneuver) else null
        val phrase = if (event.mergeWithHalfMile) {
            LaneChangeTonePlayer.appendNowToPrompt(formatSpokenInstruction(maneuver, distanceMeters, unit, eff, true, NavigationSessionController.STAGE_HW_HALF_MI, laneDecision = decision), eff)
        } else LaneVoiceCueBuilder.buildStandaloneCue(decision, maneuver.type, eff, verb).orEmpty()
        val dispatch: () -> Unit = {
            if (voiceEnabled && isStillValid()) {
                if (event.mergeWithHalfMile && isAnyEngineReadyFor(eff) && phrase.isNotBlank()) {
                    _lastSpokenText.value = phrase; dispatchSpeech(phrase, eff, SpeechPriority.LANE_CUE, ctx, isStillValid)
                    speechQueue.enqueueAfterCurrentSpeech(ctx, isStillValid) { if (isStillValid()) laneChangeTonePlayer.playTripleBeep() }
                } else laneChangeTonePlayer.playTripleBeep {
                    if (voiceEnabled && isAnyEngineReadyFor(eff) && phrase.isNotBlank() && isStillValid()) {
                        _lastSpokenText.value = phrase; dispatchSpeech(phrase, eff, SpeechPriority.LANE_CUE, ctx, isStillValid)
                    }
                }
            }
        }
        if (voiceEnabled && isStillValid()) {
            if (isSpeakingOrQueued() && !canUseBuiltIn(eff)) speechQueue.enqueueAfterCurrentSpeech(ctx, isStillValid, dispatch) else dispatch()
        }
        return phrase
    }

    fun playTurnFocusBeeps(
        language: AppLanguage, speakShortPhrase: Boolean, context: SpeechContextTag = SpeechContextTag(),
        isStillValid: () -> Boolean = { true }, phraseProvider: (() -> String?)? = null, onAllBeepsFinished: () -> Unit
    ) {
        if (!voiceEnabled) { if (isStillValid()) onAllBeepsFinished(); return }
        val eff = resolveEffectiveLanguage(language)
        turnFocusAudioPlayer.playTurnFocusBeeps(isVoiceSpeaking = { isSpeakingOrQueued() }, isStillValid = isStillValid) {
            if (!isStillValid()) return@playTurnFocusBeeps
            onAllBeepsFinished()
            if (speakShortPhrase && voiceEnabled && isAnyEngineReadyFor(eff) && isStillValid()) {
                val phrase = phraseProvider?.invoke()?.takeIf { it.isNotBlank() } ?: return@playTurnFocusBeeps
                _lastSpokenText.value = phrase; dispatchSpeech(phrase, eff, SpeechPriority.LANE_CUE, context, isStillValid)
            }
        }
    }

    fun speakScheduledLaneCue(phrase: String, language: AppLanguage, context: SpeechContextTag = SpeechContextTag(), isStillValid: () -> Boolean = { true }): Boolean {
        if (phrase.isBlank() || !voiceEnabled || !isStillValid()) return false
        val eff = resolveEffectiveLanguage(language)
        if (!isAnyEngineReadyFor(eff)) return false
        _lastSpokenText.value = phrase
        return dispatchSpeech(phrase, eff, SpeechPriority.LANE_CUE, context, isStillValid)
    }

    fun cancelTurnFocusBeeps() = turnFocusAudioPlayer.cancelPending()
    fun resetDeduplication() = stageTracker.reset()
    fun trimMemory(critical: Boolean): List<String> = offlineCoordinator?.trimMemory(critical).orEmpty()
    fun shutdown() { stopSpeaking(reason = "shutdown"); offlineCoordinator?.shutdown(); engineSelector.shutdown() }

    companion object {
        const val GOOGLE_TTS_PACKAGE = "com.google.android.tts"
        const val PERSIAN_SAMPLE_TEXT = "در ۵۰۰ متری، به راست بپیچید و وارد Oak Street شوید."
        fun splitPersianAndEnglishSegments(text: String): List<SpeechSegment> = VoiceSpeechQueue.splitPersianAndEnglishSegments(text)
        fun formatReroutingPrompt(language: AppLanguage): String = VoicePhraseBuilder.formatReroutingPrompt(language)
        fun formatAlertAnnouncement(alert: AheadAlert, language: AppLanguage, unit: DistanceUnit = DistanceUnit.IMPERIAL): String = VoicePhraseBuilder.formatAlertAnnouncement(alert, language, unit)
        fun formatArrivalPrompt(type: ManeuverType, destinationName: String, language: AppLanguage): String = VoicePhraseBuilder.formatArrivalPrompt(type, destinationName, language)
        fun formatStartInstruction(route: OfflineRoute, language: AppLanguage): String = VoicePhraseBuilder.formatStartInstruction(route, language)
        fun isEarlyPrepareStage(stage: String): Boolean = VoicePhraseBuilder.isEarlyPrepareStage(stage)
        fun formatSpokenInstruction(
            maneuver: RouteManeuver, distanceMeters: Double, unit: DistanceUnit, language: AppLanguage,
            includeLaneGuidance: Boolean = true, announcementStage: String = "", nextManeuver: RouteManeuver? = null,
            laneDecision: LaneGuidanceDecision? = null, useShortCloseTurn: Boolean = false, mergedLaneSentence: String? = null,
            sectionProfile: LaneSectionProfile? = null, speedMps: Float = 0f, isHighway: Boolean = false,
            unknownBeforeApproachDrawMeters: Double? = null, maneuverReference: ManeuverReference? = null
        ): String = VoicePhraseBuilder.formatSpokenInstruction(maneuver, distanceMeters, unit, language, includeLaneGuidance, announcementStage, nextManeuver, laneDecision, useShortCloseTurn, mergedLaneSentence, sectionProfile, speedMps, isHighway, unknownBeforeApproachDrawMeters, maneuverReference)
        fun buildLaneVoiceClause(lanes: List<LaneInfo>, language: AppLanguage): String? = VoicePhraseBuilder.buildLaneVoiceClause(lanes, language)
        internal fun formatSpokenDistance(meters: Double, unit: DistanceUnit, language: AppLanguage): String = VoicePhraseBuilder.formatSpokenDistance(meters, unit, language)
    }
}

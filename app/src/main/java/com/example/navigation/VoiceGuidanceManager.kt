package com.example.navigation

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.speech.tts.TextToSpeech
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.util.CrashLogManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executor

/**
 * Bilingual Android Text-to-Speech voice guidance coordinator for American English (en-US)
 * and Persian (fa-IR). Delegates Preferred engine binding/focus to [VoiceTtsEngineSelector],
 * lifecycle-tracked priority sequencing to [VoiceSpeechQueue], and phrasing to [VoicePhraseBuilder].
 */
class VoiceGuidanceManager(
    context: Context,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    ttsFactory: SystemTtsFactory = DefaultSystemTtsFactory,
    preferredEngineProvider: (() -> String?)? = null,
    initExecutor: Executor? = null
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
    private var voiceEnabled: Boolean = true
    private var lastSpokenKey: String = ""
    private var lastSpokenTimeMs: Long = 0L
    private var lastSpokenRouteId: String? = null
    private val stageLock = Any()
    private val queuedRouteStageKeys = mutableSetOf<String>()
    private val startedRouteStageKeys = mutableSetOf<String>()
    private val completedRouteStageKeys = mutableSetOf<String>()
    private var lastOverspeedBeepMs: Long = 0L
    private var lastCameraChimeMs: Long = 0L
    private val laneChangeTonePlayer = LaneChangeTonePlayer()

    @Volatile
    var onStageNotConsumed: ((routeId: String?, maneuverIndex: Int, stage: String) -> Unit)? = null

    private val resolvedPreferredEngineProvider: () -> String? =
        preferredEngineProvider ?: { DefaultSystemTtsFactory.readPreferredEnginePackage(appContext) }

    private val engineSelector: VoiceTtsEngineSelector = if (initExecutor != null) {
        VoiceTtsEngineSelector(appContext, createUtteranceCallbacks(), ttsFactory, resolvedPreferredEngineProvider, initExecutor)
    } else {
        VoiceTtsEngineSelector(appContext, createUtteranceCallbacks(), ttsFactory, resolvedPreferredEngineProvider)
    }

    private fun createUtteranceCallbacks(): TtsUtteranceCallbacks = object : TtsUtteranceCallbacks {
        override fun onStart(utteranceId: String) = speechQueue.handleUtteranceStarted(utteranceId)
        override fun onDone(utteranceId: String) = speechQueue.handleUtteranceDone(utteranceId)
        override fun onStop(utteranceId: String, interrupted: Boolean) = speechQueue.handleUtteranceStopped(utteranceId, interrupted)
        override fun onError(utteranceId: String, errorCode: Int) = speechQueue.handleUtteranceError(utteranceId, errorCode)
    }

    private val speechQueue: VoiceSpeechQueue = VoiceSpeechQueue(
        appContext = appContext,
        engineSelector = engineSelector,
        isVoiceEnabledProvider = { voiceEnabled },
        clockMsProvider = clockMs,
        onInstructionStarted = { ctx ->
            stageKey(ctx.routeId, ctx.maneuverIndex, ctx.stage)?.let { k -> synchronized(stageLock) { startedRouteStageKeys.add(k) } }
        },
        onInstructionCompleted = { ctx ->
            stageKey(ctx.routeId, ctx.maneuverIndex, ctx.stage)?.let { k ->
                synchronized(stageLock) { queuedRouteStageKeys.remove(k); startedRouteStageKeys.add(k); completedRouteStageKeys.add(k) }
            }
        },
        onInstructionNotConsumed = { ctx, _ ->
            stageKey(ctx.routeId, ctx.maneuverIndex, ctx.stage)?.let { k ->
                synchronized(stageLock) { queuedRouteStageKeys.remove(k); if (k !in completedRouteStageKeys) startedRouteStageKeys.remove(k) }
            }
            val idx = ctx.maneuverIndex
            if (idx != null && ctx.stage.isNotBlank()) onStageNotConsumed?.invoke(ctx.routeId, idx, ctx.stage)
        }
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

    init {
        engineSelector.persianVoiceMode = persianVoiceMode
        engineSelector.createBaseEngine(this)
    }

    fun setPlaybackSink(sink: SpeechPlaybackSink?) { speechQueue.playbackSink = sink }
    fun setTraceSink(sink: SpeechTraceSink?) { speechQueue.setTraceSink(sink) }
    fun getRecentSpeechTraces(): List<SpeechTraceRecord> = speechQueue.getRecentTraces()
    fun setTestEngineDriver(driver: TtsEngineDriver?) { engineSelector.testEngineDriver = driver; engineSelector.refreshTtsDiagnostics() }
    fun hasStageStarted(routeId: String?, maneuverIndex: Int, stage: String): Boolean =
        stageKey(routeId, maneuverIndex, stage)?.let { synchronized(stageLock) { it in startedRouteStageKeys } } ?: false
    fun hasStageCompleted(routeId: String?, maneuverIndex: Int, stage: String): Boolean =
        stageKey(routeId, maneuverIndex, stage)?.let { synchronized(stageLock) { it in completedRouteStageKeys } } ?: false

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            runCatching {
                engineSelector.markBaseInitialized()
                engineSelector.applyLanguage(resolveEffectiveLanguage(currentLanguage))
            }.onFailure { CrashLogManager.logError(appContext, "TTS", "TextToSpeech onInit setup failed", it) }
        } else {
            engineSelector.markBaseInitFailed()
        }
    }

    fun refreshPreferredEngineIfChanged(): Boolean = engineSelector.refreshPreferredEngineIfChanged(this)
    fun awaitTtsReady(timeoutMs: Long = 2_000L): Boolean = engineSelector.awaitInitialization(timeoutMs)
    fun refreshTtsDiagnostics(): TtsDiagnosticsInfo = engineSelector.refreshTtsDiagnostics()
    fun checkPersianAvailability(): Boolean = refreshTtsDiagnostics().let { it.isPersianAvailable && it.isPersianInstalled }

    fun setLanguage(language: AppLanguage) {
        currentLanguage = language
        val effective = resolveEffectiveLanguage(language)
        if (engineSelector.isReadyForLanguage(effective)) engineSelector.applyLanguage(effective)
    }

    fun setPersianVoiceMode(mode: PersianVoiceMode) {
        persianVoiceMode = mode
        useEnglishVoiceInPersianMode = (mode == PersianVoiceMode.ENGLISH_VOICE)
        engineSelector.persianVoiceMode = mode
        engineSelector.refreshTtsDiagnostics()
        val effective = resolveEffectiveLanguage(currentLanguage)
        if (engineSelector.isReadyForLanguage(effective)) engineSelector.applyLanguage(effective)
    }

    fun setUseEnglishVoiceInPersianMode(enabled: Boolean) {
        setPersianVoiceMode(if (enabled) PersianVoiceMode.ENGLISH_VOICE else PersianVoiceMode.SYSTEM_TTS)
    }

    fun setVoiceEnabled(enabled: Boolean) {
        voiceEnabled = enabled
        if (!enabled) { stopSpeaking(reason = "voice_disabled"); engineSelector.abandonDuckingFocus() }
    }

    fun isSpeakingOrQueued(): Boolean = speechQueue.isSpeakingOrQueued()

    private fun resolveEffectiveLanguage(requested: AppLanguage): AppLanguage = when {
        requested == AppLanguage.PERSIAN && (persianVoiceMode == PersianVoiceMode.ENGLISH_VOICE || useEnglishVoiceInPersianMode) -> AppLanguage.ENGLISH
        requested == AppLanguage.PERSIAN && isPersianVoiceAvailable.value -> AppLanguage.PERSIAN
        else -> AppLanguage.ENGLISH
    }

    private fun stageKey(routeId: String?, maneuverIndex: Int?, stage: String): String? =
        if (!routeId.isNullOrBlank() && maneuverIndex != null && stage.isNotBlank()) "${routeId}_${maneuverIndex}_$stage" else null

    fun speakManeuver(
        maneuver: RouteManeuver, distanceMeters: Double, unit: DistanceUnit, language: AppLanguage,
        announcementStage: String, includeLaneGuidance: Boolean = true, nextManeuver: RouteManeuver? = null,
        laneDecision: LaneGuidanceDecision? = null, routeId: String? = null,
        useShortCloseTurn: Boolean = false, isStillValid: () -> Boolean = { true }, mergedLaneSentence: String? = null,
        sectionProfile: LaneSectionProfile? = null, speedMps: Float = 0f, isHighway: Boolean = false,
        unknownBeforeApproachDrawMeters: Double? = null, maneuverReference: ManeuverReference? = null
    ): String {
        val effectiveLanguage = resolveEffectiveLanguage(language)
        val effectiveNext = if (useShortCloseTurn) null else nextManeuver
        val spokenDistMeters = if (speedMps > 0.5f && !VoicePhraseBuilder.isFinalTurnStage(announcementStage)) {
            SpeechTimingEstimator.roundSpokenDistanceMeters(SpeechTimingEstimator.expectedDistanceAtSpeechStartMeters(distanceMeters, speedMps, effectiveLanguage), unit)
        } else distanceMeters
        val utterance = formatSpokenInstruction(
            maneuver = maneuver, distanceMeters = spokenDistMeters, unit = unit, language = effectiveLanguage,
            includeLaneGuidance = includeLaneGuidance && !useShortCloseTurn, announcementStage = announcementStage,
            nextManeuver = effectiveNext, laneDecision = if (useShortCloseTurn) null else laneDecision,
            useShortCloseTurn = useShortCloseTurn, mergedLaneSentence = if (useShortCloseTurn) null else mergedLaneSentence,
            sectionProfile = sectionProfile, speedMps = speedMps, isHighway = isHighway,
            unknownBeforeApproachDrawMeters = unknownBeforeApproachDrawMeters, maneuverReference = maneuverReference
        )
        _lastSpokenText.value = utterance
        val ctx = SpeechContextTag(routeId = routeId, maneuverIndex = maneuver.index, stage = announcementStage)
        if (!voiceEnabled) return utterance
        if (!engineSelector.isReadyForLanguage(effectiveLanguage)) {
            speechQueue.speakRaw(utterance, effectiveLanguage, SpeechPriority.PREPARATION_MANEUVER, ctx, isStillValid)
            return utterance
        }
        if (routeId != null && routeId != lastSpokenRouteId) {
            synchronized(stageLock) { queuedRouteStageKeys.clear(); startedRouteStageKeys.clear(); completedRouteStageKeys.clear() }
            lastSpokenRouteId = routeId
        }
        val key = "${routeId.orEmpty()}_${maneuver.index}_$announcementStage"
        val now = clockMs()
        val alreadyClaimed = synchronized(stageLock) {
            routeId != null && (key in queuedRouteStageKeys || key in startedRouteStageKeys || key in completedRouteStageKeys)
        }
        if (alreadyClaimed || (routeId == null && key == lastSpokenKey && now - lastSpokenTimeMs < 7000L)) return utterance
        val priority = if (VoicePhraseBuilder.isFinalTurnStage(announcementStage) || announcementStage == NavigationSessionController.STAGE_ARRIVED) {
            SpeechPriority.IMMINENT_MANEUVER
        } else SpeechPriority.PREPARATION_MANEUVER
        if (routeId != null) synchronized(stageLock) { queuedRouteStageKeys.add(key) }
        val accepted = speechQueue.speakRaw(utterance, effectiveLanguage, priority, ctx, isStillValid)
        if (accepted) { lastSpokenKey = key; lastSpokenTimeMs = now } else if (routeId != null) synchronized(stageLock) { queuedRouteStageKeys.remove(key) }
        return utterance
    }

    fun speakStartInstruction(route: OfflineRoute, language: AppLanguage): String {
        val effectiveLanguage = resolveEffectiveLanguage(language)
        val utterance = formatStartInstruction(route, effectiveLanguage)
        if (utterance.isBlank()) return ""
        _lastSpokenText.value = utterance
        if (voiceEnabled && engineSelector.isReadyForLanguage(effectiveLanguage)) {
            speechQueue.speakRaw(utterance, effectiveLanguage, SpeechPriority.PREPARATION_MANEUVER, SpeechContextTag(route.id, 0, "start"))
            lastSpokenKey = "route_start_${route.id}"; lastSpokenTimeMs = clockMs()
        }
        return utterance
    }

    fun speakRerouting(language: AppLanguage): String {
        val effectiveLanguage = resolveEffectiveLanguage(language)
        val utterance = formatReroutingPrompt(effectiveLanguage)
        _lastSpokenText.value = utterance; stopSpeaking(reason = "preempted_by_reroute")
        if (voiceEnabled && engineSelector.isReadyForLanguage(effectiveLanguage)) speechQueue.speakRaw(utterance, effectiveLanguage, SpeechPriority.REROUTE, SpeechContextTag(stage = "rerouting"))
        return utterance
    }

    fun speakArrival(maneuverType: ManeuverType, destinationName: String, language: AppLanguage): String {
        val effectiveLanguage = resolveEffectiveLanguage(language)
        val utterance = formatArrivalPrompt(maneuverType, destinationName, effectiveLanguage)
        _lastSpokenText.value = utterance
        if (voiceEnabled && engineSelector.isReadyForLanguage(effectiveLanguage)) speechQueue.speakRaw(utterance, effectiveLanguage, SpeechPriority.IMMINENT_MANEUVER, SpeechContextTag(stage = NavigationSessionController.STAGE_ARRIVED))
        return utterance
    }

    fun speakCustomText(text: String, language: AppLanguage): String {
        if (text.isBlank()) return ""
        val effectiveLanguage = resolveEffectiveLanguage(language)
        _lastSpokenText.value = text
        if (voiceEnabled && engineSelector.isReadyForLanguage(effectiveLanguage)) speechQueue.speakRaw(text, effectiveLanguage, SpeechPriority.PREPARATION_MANEUVER)
        return text
    }

    fun speakAfterCurrentSpeech(
        text: String, language: AppLanguage, context: SpeechContextTag = SpeechContextTag(), isStillValid: () -> Boolean = { true }
    ): String {
        val effectiveLanguage = resolveEffectiveLanguage(language)
        if (text.isBlank() || !voiceEnabled || !engineSelector.isReadyForLanguage(effectiveLanguage)) return text
        if (isSpeakingOrQueued()) {
            speechQueue.enqueueAfterCurrentSpeech(context = context, isStillValid = isStillValid) {
                if (voiceEnabled && engineSelector.isReadyForLanguage(effectiveLanguage) && isStillValid()) speechQueue.speakRaw(text, effectiveLanguage, SpeechPriority.LOW_PRIORITY_ALERT, context, isStillValid)
            }
        } else if (isStillValid()) speechQueue.speakRaw(text, effectiveLanguage, SpeechPriority.LOW_PRIORITY_ALERT, context, isStillValid)
        return text
    }

    fun cancelStaleForManeuverOrReroute(activeRouteId: String?, activeManeuverIndex: Int?) {
        laneChangeTonePlayer.cancelPending(); turnFocusAudioPlayer.cancelPending()
        speechQueue.cancelStaleForContext(activeRouteId, activeManeuverIndex)
    }

    fun stopSpeaking(reason: String = "explicit_stop") {
        laneChangeTonePlayer.cancelPending(); turnFocusAudioPlayer.cancelPending()
        speechQueue.stopAllSpeech(clearPendingActions = true, reason = reason)
    }

    fun repeatLastInstruction(language: AppLanguage) {
        val text = _lastSpokenText.value
        val effectiveLanguage = resolveEffectiveLanguage(language)
        if (text.isBlank() || !engineSelector.isReadyForLanguage(effectiveLanguage)) return
        speechQueue.speakRaw(text, effectiveLanguage, SpeechPriority.PREPARATION_MANEUVER, SpeechContextTag(stage = "repeat"), forcePreempt = true)
    }

    fun speakAlert(alert: AheadAlert, language: AppLanguage, unit: DistanceUnit = DistanceUnit.IMPERIAL): String {
        val effectiveLanguage = resolveEffectiveLanguage(language)
        val text = formatAlertAnnouncement(alert, effectiveLanguage, unit)
        val priority = when (alert.kind) {
            RoadAlertKind.SPEED_CAMERA, RoadAlertKind.RED_LIGHT_CAMERA, RoadAlertKind.RAILROAD_CROSSING,
            RoadAlertKind.USER_CRASH, RoadAlertKind.USER_ROAD_CLOSURE -> SpeechPriority.CRITICAL_ALERT
            else -> SpeechPriority.LOW_PRIORITY_ALERT
        }
        if (voiceEnabled && engineSelector.isReadyForLanguage(effectiveLanguage)) speechQueue.speakRaw(text, effectiveLanguage, priority, SpeechContextTag(stage = "alert_${alert.kind.name.lowercase()}"))
        return text
    }

    fun updateUserMotionForAlerts(lat: Double, lon: Double, headingDegrees: Float) = speechQueue.updateUserMotionForAlerts(lat, lon, headingDegrees)

    fun speakQueuedAlert(alert: AheadAlert, language: AppLanguage, unit: DistanceUnit = DistanceUnit.IMPERIAL): String {
        val effectiveLanguage = resolveEffectiveLanguage(language)
        val text = formatAlertAnnouncement(alert, effectiveLanguage, unit)
        if (!voiceEnabled || !engineSelector.isReadyForLanguage(effectiveLanguage) || text.isBlank()) return text
        if (isSpeakingOrQueued()) speechQueue.offerLowPriorityAlert(text, effectiveLanguage, alert.lat, alert.lon)
        else speechQueue.speakRaw(text, effectiveLanguage, SpeechPriority.LOW_PRIORITY_ALERT)
        return text
    }

    fun speakWeatherAlert(title: String, language: AppLanguage): String {
        val effectiveLanguage = resolveEffectiveLanguage(language)
        val text = if (effectiveLanguage == AppLanguage.PERSIAN) "هشدار هواشناسی شدید: $title" else "Severe weather alert: $title"
        if (voiceEnabled && engineSelector.isReadyForLanguage(effectiveLanguage)) speechQueue.speakRaw(text, effectiveLanguage, SpeechPriority.LOW_PRIORITY_ALERT)
        return text
    }

    /** Plays a voice sample through the same [VoiceSpeechQueue] + system TTS path as live navigation. */
    fun playVoiceSample(appLanguage: AppLanguage): VoiceSampleResult {
        val wantsPersian = appLanguage == AppLanguage.PERSIAN && persianVoiceMode == PersianVoiceMode.SYSTEM_TTS && !useEnglishVoiceInPersianMode
        val diag = refreshTtsDiagnostics()
        if (!engineSelector.isInitialized) return VoiceSampleResult.ENGINE_NOT_READY
        if (wantsPersian && !(diag.isPersianAvailable && diag.isPersianInstalled)) return VoiceSampleResult.PERSIAN_VOICE_UNAVAILABLE
        val effectiveLanguage = if (wantsPersian) AppLanguage.PERSIAN else AppLanguage.ENGLISH
        val sample = if (effectiveLanguage == AppLanguage.PERSIAN) PERSIAN_SAMPLE_TEXT else "In 1 mile, use the right two lanes to take exit 194B toward Portland."
        _lastSpokenText.value = sample
        val ok = speechQueue.speakRaw(sample, effectiveLanguage, SpeechPriority.PREPARATION_MANEUVER, SpeechContextTag(stage = "test_sample"), forcePreempt = true)
        return if (ok) VoiceSampleResult.STARTED else VoiceSampleResult.SPEAK_FAILED
    }

    fun speakTestSample(language: AppLanguage): Boolean = playVoiceSample(language) == VoiceSampleResult.STARTED

    fun speakExplicitLanguageTest(targetLanguage: AppLanguage): Boolean {
        val diag = refreshTtsDiagnostics()
        if (!engineSelector.isReadyForLanguage(targetLanguage)) return false
        if (targetLanguage == AppLanguage.PERSIAN && !(diag.isPersianAvailable && diag.isPersianInstalled)) return false
        val sample = if (targetLanguage == AppLanguage.PERSIAN) PERSIAN_SAMPLE_TEXT
        else "RahYab English voice test. In half a mile, use the right lane to turn right onto Main Street."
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
        val effectiveLang = resolveEffectiveLanguage(language)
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
            LaneChangeTonePlayer.appendNowToPrompt(
                formatSpokenInstruction(maneuver, distanceMeters, unit, effectiveLang, true, NavigationSessionController.STAGE_HW_HALF_MI, laneDecision = decision), effectiveLang
            )
        } else LaneVoiceCueBuilder.buildStandaloneCue(decision, maneuver.type, effectiveLang, verb).orEmpty()
        val dispatch: () -> Unit = {
            if (voiceEnabled && isStillValid()) {
                if (event.mergeWithHalfMile && engineSelector.isReadyForLanguage(effectiveLang) && phrase.isNotBlank()) {
                    _lastSpokenText.value = phrase
                    speechQueue.speakRaw(phrase, effectiveLang, SpeechPriority.LANE_CUE, ctx, isStillValid)
                    speechQueue.enqueueAfterCurrentSpeech(ctx, isStillValid) { if (isStillValid()) laneChangeTonePlayer.playTripleBeep() }
                } else laneChangeTonePlayer.playTripleBeep {
                    if (voiceEnabled && engineSelector.isReadyForLanguage(effectiveLang) && phrase.isNotBlank() && isStillValid()) {
                        _lastSpokenText.value = phrase
                        speechQueue.speakRaw(phrase, effectiveLang, SpeechPriority.LANE_CUE, ctx, isStillValid)
                    }
                }
            }
        }
        if (voiceEnabled && isStillValid()) {
            if (isSpeakingOrQueued()) speechQueue.enqueueAfterCurrentSpeech(ctx, isStillValid, dispatch) else dispatch()
        }
        return phrase
    }

    fun playTurnFocusBeeps(
        language: AppLanguage, speakShortPhrase: Boolean, context: SpeechContextTag = SpeechContextTag(),
        isStillValid: () -> Boolean = { true }, phraseProvider: (() -> String?)? = null, onAllBeepsFinished: () -> Unit
    ) {
        if (!voiceEnabled) { if (isStillValid()) onAllBeepsFinished(); return }
        val effectiveLang = resolveEffectiveLanguage(language)
        turnFocusAudioPlayer.playTurnFocusBeeps(isVoiceSpeaking = { isSpeakingOrQueued() }, isStillValid = isStillValid) {
            if (!isStillValid()) return@playTurnFocusBeeps
            onAllBeepsFinished()
            if (speakShortPhrase && voiceEnabled && engineSelector.isReadyForLanguage(effectiveLang) && isStillValid()) {
                val phrase = phraseProvider?.invoke()?.takeIf { it.isNotBlank() } ?: return@playTurnFocusBeeps
                _lastSpokenText.value = phrase
                speechQueue.speakRaw(phrase, effectiveLang, SpeechPriority.LANE_CUE, context, isStillValid)
            }
        }
    }

    fun speakScheduledLaneCue(
        phrase: String, language: AppLanguage, context: SpeechContextTag = SpeechContextTag(), isStillValid: () -> Boolean = { true }
    ): Boolean {
        if (phrase.isBlank() || !voiceEnabled || !isStillValid()) return false
        val effectiveLang = resolveEffectiveLanguage(language)
        if (!engineSelector.isReadyForLanguage(effectiveLang)) return false
        _lastSpokenText.value = phrase
        return speechQueue.speakRaw(phrase, effectiveLang, SpeechPriority.LANE_CUE, context, isStillValid)
    }

    fun cancelTurnFocusBeeps() = turnFocusAudioPlayer.cancelPending()
    fun resetDeduplication() {
        lastSpokenKey = ""; lastSpokenTimeMs = 0L; lastSpokenRouteId = null
        synchronized(stageLock) { queuedRouteStageKeys.clear(); startedRouteStageKeys.clear(); completedRouteStageKeys.clear() }
    }
    fun shutdown() { stopSpeaking(reason = "shutdown"); engineSelector.shutdown() }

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

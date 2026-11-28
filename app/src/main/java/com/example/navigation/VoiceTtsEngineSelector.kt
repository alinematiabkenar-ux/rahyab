package com.example.navigation

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.example.i18n.AppLanguage
import com.example.util.CrashLogManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Manages Android system TextToSpeech engines:
 * - Always honors Android's currently selected Preferred TTS engine for Persian System TTS
 *   (no package override or Sherpa priority).
 * - Optionally binds Google TTS solely for English segments when distinct from Preferred engine.
 * - Detects Preferred engine changes (e.g., on resume from Android TTS Settings) and rebinds
 *   asynchronously off the main thread.
 * - Manages ref-counted shared transient-ducking audio focus across speech and Turn Focus cues.
 */
internal class VoiceTtsEngineSelector(
    private val appContext: Context,
    private val callbacks: TtsUtteranceCallbacks,
    private val ttsFactory: SystemTtsFactory = DefaultSystemTtsFactory,
    private val preferredEngineProvider: () -> String? = { DefaultSystemTtsFactory.readPreferredEnginePackage(appContext) },
    private val initExecutor: Executor = defaultInitExecutor()
) {
    private val audioFocus = NavigationAudioFocusCoordinator(appContext)
    private val engineLock = Any()
    private val bindGeneration = AtomicLong(0L)

    @Volatile var tts: SystemTtsClient? = null
        private set
    @Volatile private var baseInitialized: Boolean = false
    @Volatile private var baseInitFailed: Boolean = false
    @Volatile private var boundPreferredPackage: String = ""
    @Volatile private var initLatch: CountDownLatch = CountDownLatch(0)
    @Volatile private var pendingExternalInitListener: TextToSpeech.OnInitListener? = null

    @Volatile var testEngineDriver: TtsEngineDriver? = null
    @Volatile var persianVoiceMode: PersianVoiceMode = PersianVoiceMode.SYSTEM_TTS

    val isInitialized: Boolean
        get() = testEngineDriver?.isReady ?: baseInitialized

    val hasInitFailed: Boolean
        get() = testEngineDriver == null && baseInitFailed && !baseInitialized

    fun isReadyForLanguage(@Suppress("UNUSED_PARAMETER") language: AppLanguage): Boolean = isInitialized

    @Volatile var englishTts: SystemTtsClient? = null
        private set
    @Volatile private var isEnglishEngineReady = false
    private var englishEnginePkgCandidate: String = ""
    private var englishEngineLabelCandidate: String = ""

    private val _isPersianVoiceAvailable = MutableStateFlow(false)
    val isPersianVoiceAvailable: StateFlow<Boolean> = _isPersianVoiceAvailable.asStateFlow()

    private val _ttsDiagnostics = MutableStateFlow(VoiceGuidanceManager.TtsDiagnosticsInfo())
    val ttsDiagnostics: StateFlow<VoiceGuidanceManager.TtsDiagnosticsInfo> = _ttsDiagnostics.asStateFlow()

    fun createBaseEngine(listener: TextToSpeech.OnInitListener) {
        pendingExternalInitListener = listener
        rebindBaseEngineAsync(preferredEngineProvider(), listener)
    }

    /**
     * Checks whether Android's Preferred TTS engine changed (or previously failed to initialize).
     * If so, shuts down the stale engine and binds to the new Preferred engine asynchronously.
     * Returns true when a rebind was initiated.
     */
    fun refreshPreferredEngineIfChanged(listener: TextToSpeech.OnInitListener? = pendingExternalInitListener): Boolean {
        if (testEngineDriver != null) return false
        val currentPreferred = preferredEngineProvider()?.trim().orEmpty()
        val liveDefault = runCatching { tts?.defaultEngine?.trim().orEmpty() }.getOrDefault("")
        val effectiveTarget = currentPreferred.ifBlank { liveDefault }
        val needsRebind = synchronized(engineLock) {
            tts == null ||
                baseInitFailed ||
                (effectiveTarget.isNotBlank() && boundPreferredPackage.isNotBlank() &&
                    !effectiveTarget.equals(boundPreferredPackage, ignoreCase = true))
        }
        if (!needsRebind) return false
        rebindBaseEngineAsync(effectiveTarget.ifBlank { null }, listener)
        return true
    }

    fun awaitInitialization(timeoutMs: Long): Boolean {
        if (isInitialized) return true
        val latch = initLatch
        runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
        return isInitialized
    }

    private fun rebindBaseEngineAsync(preferredHint: String?, listener: TextToSpeech.OnInitListener?) {
        val gen = bindGeneration.incrementAndGet()
        val latch = CountDownLatch(1)
        val oldBase: SystemTtsClient?
        val oldEnglish: SystemTtsClient?
        synchronized(engineLock) {
            oldBase = tts
            oldEnglish = englishTts
            tts = null
            englishTts = null
            baseInitialized = false
            baseInitFailed = false
            isEnglishEngineReady = false
            englishEnginePkgCandidate = ""
            englishEngineLabelCandidate = ""
            boundPreferredPackage = preferredHint.orEmpty()
            initLatch = latch
        }
        initExecutor.execute {
            runCatching {
                if (oldEnglish != null && oldEnglish !== oldBase) oldEnglish.shutdown()
                oldBase?.shutdown()
            }
            if (bindGeneration.get() != gen) { latch.countDown(); return@execute }
            var assigned = false
            var syncInitStatus: Int? = null
            val created = runCatching {
                ttsFactory.create(appContext, null) { status ->
                    if (bindGeneration.get() != gen) return@create
                    val runNow = synchronized(engineLock) {
                        if (!assigned) { syncInitStatus = status; false } else true
                    }
                    if (runNow) {
                        if (status == TextToSpeech.SUCCESS) markBaseInitialized() else markBaseInitFailed()
                        listener?.onInit(status)
                        latch.countDown()
                    }
                }
            }.onFailure { CrashLogManager.logError(appContext, "TTS", "TextToSpeech engine creation failed", it) }.getOrNull()
            val deferredStatus: Int? = synchronized(engineLock) {
                if (bindGeneration.get() != gen) {
                    runCatching { created?.shutdown() }
                    latch.countDown()
                    return@execute
                }
                tts = created
                assigned = true
                if (created != null) {
                    val detectedPkg = created.defaultEngine?.takeIf { it.isNotBlank() }
                        ?: created.boundEnginePackage.takeIf { it.isNotBlank() } ?: preferredHint.orEmpty()
                    if (detectedPkg.isNotBlank()) boundPreferredPackage = detectedPkg
                    syncInitStatus
                } else {
                    baseInitFailed = true
                    _isPersianVoiceAvailable.value = false
                    _ttsDiagnostics.value = VoiceGuidanceManager.TtsDiagnosticsInfo(
                        enginePackage = preferredHint.orEmpty(), persianEnginePackage = preferredHint.orEmpty(),
                        isInitialized = false, initFailed = true
                    )
                    latch.countDown()
                    null
                }
            }
            if (created != null && deferredStatus != null) {
                if (deferredStatus == TextToSpeech.SUCCESS) markBaseInitialized() else markBaseInitFailed()
                listener?.onInit(deferredStatus)
                latch.countDown()
            }
        }
    }

    fun markBaseInitialized() {
        val baseEngine: SystemTtsClient?
        val gen = bindGeneration.get()
        synchronized(engineLock) {
            baseInitialized = true
            baseInitFailed = false
            baseEngine = tts
            val detected = preferredEngineProvider()?.takeIf { it.isNotBlank() }
                ?: baseEngine?.defaultEngine?.takeIf { it.isNotBlank() }
                ?: baseEngine?.boundEnginePackage?.takeIf { it.isNotBlank() }
            if (!detected.isNullOrBlank()) boundPreferredPackage = detected
        }
        initLatch.countDown()
        if (baseEngine != null) {
            configureTtsInstance(baseEngine)
            discoverAndBindEnglishEngine(gen, baseEngine)
        }
        refreshTtsDiagnostics()
    }

    fun markBaseInitFailed() {
        synchronized(engineLock) {
            baseInitialized = false
            baseInitFailed = true
        }
        initLatch.countDown()
        _isPersianVoiceAvailable.value = false
        _ttsDiagnostics.value = VoiceGuidanceManager.TtsDiagnosticsInfo(
            enginePackage = boundPreferredPackage,
            persianEnginePackage = boundPreferredPackage,
            isInitialized = false,
            initFailed = true
        )
    }

    fun createProgressListener(): UtteranceProgressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) { utteranceId?.let { callbacks.onStart(it) } }
        override fun onDone(utteranceId: String?) { utteranceId?.let { callbacks.onDone(it) } }
        override fun onStop(utteranceId: String?, interrupted: Boolean) { utteranceId?.let { callbacks.onStop(it, interrupted) } }
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) { utteranceId?.let { callbacks.onError(it, TextToSpeech.ERROR) } }
        override fun onError(utteranceId: String?, errorCode: Int) { utteranceId?.let { callbacks.onError(it, errorCode) } }
    }

    fun configureTtsInstance(engine: SystemTtsClient?) {
        if (engine == null) return
        runCatching {
            engine.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            engine.setOnUtteranceProgressListener(createProgressListener())
        }
    }

    private fun discoverAndBindEnglishEngine(gen: Long, baseEngine: SystemTtsClient) {
        val engines = runCatching { baseEngine.engines }.getOrDefault(emptyList())
        val defaultPkg = preferredEngineProvider()?.takeIf { it.isNotBlank() }
            ?: runCatching { baseEngine.defaultEngine.orEmpty() }.getOrDefault("")
        val googleEngine = engines.firstOrNull {
            it.name.equals(VoiceGuidanceManager.GOOGLE_TTS_PACKAGE, ignoreCase = true)
        } ?: return

        englishEnginePkgCandidate = googleEngine.name
        englishEngineLabelCandidate = googleEngine.label?.takeIf { it.isNotBlank() } ?: googleEngine.name
        if (googleEngine.name.equals(defaultPkg, ignoreCase = true)) {
            englishTts = baseEngine
            isEnglishEngineReady = true
            return
        }
        runCatching {
            var candidateRef: SystemTtsClient? = null
            candidateRef = ttsFactory.create(appContext, googleEngine.name) { initStatus ->
                if (bindGeneration.get() != gen) {
                    runCatching { candidateRef?.shutdown() }
                    return@create
                }
                if (initStatus == TextToSpeech.SUCCESS) {
                    val candidate = candidateRef ?: englishTts
                    if (candidate != null) {
                        configureTtsInstance(candidate)
                        candidate.setLanguage(Locale.US)
                        englishTts = candidate
                        isEnglishEngineReady = true
                    }
                } else {
                    isEnglishEngineReady = false
                    runCatching { (candidateRef ?: englishTts)?.shutdown() }
                    englishTts = null
                }
                refreshTtsDiagnostics()
            }
            if (bindGeneration.get() == gen && englishTts == null) {
                englishTts = candidateRef
            } else if (bindGeneration.get() != gen) {
                runCatching { candidateRef?.shutdown() }
            }
        }.onFailure { err ->
            isEnglishEngineReady = false
            CrashLogManager.logError(appContext, "TTS", "Failed to bind Google English TTS engine", err)
        }
    }

    fun selectPersianLocale(engine: SystemTtsClient) {
        val faIr = Locale.forLanguageTag("fa-IR")
        val faIrStatus = engine.isLanguageAvailable(faIr)
        if (faIrStatus >= TextToSpeech.LANG_AVAILABLE) {
            engine.setLanguage(faIr)
        } else {
            engine.setLanguage(Locale.forLanguageTag("fa"))
        }
    }

    /** Always returns Android's currently selected Preferred TTS engine for Persian speech. */
    fun activePersianEngine(): SystemTtsClient? = tts

    fun activeEnglishEngine(): SystemTtsClient? =
        if (isEnglishEngineReady && englishTts != null) englishTts else tts

    fun hasDistinctFallbackEngine(isEnglish: Boolean): Boolean {
        if (testEngineDriver != null) return true
        val primary = if (isEnglish) activeEnglishEngine() else activePersianEngine()
        return tts != null && primary !== tts
    }

    fun speakSegment(text: String, isEnglish: Boolean, utteranceId: String, useFallbackEngine: Boolean = false): Boolean {
        testEngineDriver?.let { d -> return runCatching { d.speakSegment(text, isEnglish, useFallbackEngine, utteranceId, callbacks) }.getOrDefault(false) }
        val engine = (if (useFallbackEngine) tts else if (isEnglish) activeEnglishEngine() ?: tts else activePersianEngine()) ?: return false
        return runCatching {
            if (isEnglish) engine.setLanguage(Locale.US) else selectPersianLocale(engine)
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, utteranceId) == TextToSpeech.SUCCESS
        }.onFailure { err ->
            CrashLogManager.logError(appContext, "TTS", "Segment speak failed (en=$isEnglish, fb=$useFallbackEngine)", err)
        }.getOrDefault(false)
    }

    fun isAnyEngineSpeaking(): Boolean {
        testEngineDriver?.let { return it.isSpeaking }
        return runCatching {
            (tts?.isSpeaking == true) || (activeEnglishEngine()?.isSpeaking == true)
        }.getOrDefault(false)
    }

    fun acquireNavigationAudioFocus(owner: String) = audioFocus.acquire(owner)
    fun releaseNavigationAudioFocus(owner: String) = audioFocus.release(owner)
    fun requestDuckingFocus() = audioFocus.acquire(FOCUS_OWNER_SPEECH)
    fun abandonDuckingFocus() = audioFocus.release(FOCUS_OWNER_SPEECH)

    fun refreshTtsDiagnostics(): VoiceGuidanceManager.TtsDiagnosticsInfo {
        testEngineDriver?.let { driver ->
            val ready = driver.isReady
            _isPersianVoiceAvailable.value = ready
            return VoiceGuidanceManager.TtsDiagnosticsInfo(
                enginePackage = "test.driver", engineLabel = "Test Driver",
                persianEnginePackage = "test.driver", persianEngineLabel = "Test Driver",
                englishEnginePackage = "test.driver", englishEngineLabel = "Test Driver",
                isInitialized = ready, initFailed = !ready,
                isPersianAvailable = ready, isPersianInstalled = ready,
                isEnglishUsAvailable = ready, isEnglishUsInstalled = ready
            ).also { _ttsDiagnostics.value = it }
        }
        val baseEngine = tts
        if (baseEngine == null || !baseInitialized) {
            _isPersianVoiceAvailable.value = false
            return VoiceGuidanceManager.TtsDiagnosticsInfo(
                enginePackage = boundPreferredPackage,
                persianEnginePackage = boundPreferredPackage,
                isInitialized = isInitialized,
                initFailed = baseInitFailed,
                isPersianAvailable = false,
                isPersianInstalled = false
            ).also { _ttsDiagnostics.value = it }
        }
        return runCatching {
            val defaultPkg = preferredEngineProvider()?.takeIf { it.isNotBlank() }
                ?: baseEngine.defaultEngine?.takeIf { it.isNotBlank() }
                ?: baseEngine.boundEnginePackage
            val enginesList = baseEngine.engines
            fun labelForPackage(pkg: String): String {
                if (pkg.isBlank()) return ""
                return enginesList.firstOrNull { it.name == pkg }?.label?.takeIf { it.isNotBlank() } ?: runCatching {
                    appContext.packageManager.getApplicationLabel(appContext.packageManager.getApplicationInfo(pkg, 0)).toString()
                }.getOrDefault(pkg)
            }
            val defaultLabel = labelForPackage(defaultPkg)
            val enEngine = activeEnglishEngine() ?: baseEngine
            val enEnginePkg = if (isEnglishEngineReady && englishTts != null) englishEnginePkgCandidate else defaultPkg
            val enEngineLabel = if (isEnglishEngineReady && englishTts != null) englishEngineLabelCandidate.ifBlank { labelForPackage(enEnginePkg) } else defaultLabel

            val faStatus = maxOf(
                baseEngine.isLanguageAvailable(Locale.forLanguageTag("fa-IR")),
                baseEngine.isLanguageAvailable(Locale.forLanguageTag("fa"))
            )
            val faVoices = baseEngine.voices.orEmpty().filter { it.locale.language.equals("fa", ignoreCase = true) }
            val usableOfflineFaVoices = faVoices.filter { v ->
                !v.isNetworkConnectionRequired &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in (v.features ?: emptySet())
            }
            val faInstalled = if (faVoices.isNotEmpty()) usableOfflineFaVoices.isNotEmpty() else faStatus >= TextToSpeech.LANG_AVAILABLE
            val faAvailable = (faStatus >= TextToSpeech.LANG_AVAILABLE) || usableOfflineFaVoices.isNotEmpty()

            val enStatus = enEngine.isLanguageAvailable(Locale.US)
            val enVoices = enEngine.voices.orEmpty().filter {
                it.locale.language.equals("en", ignoreCase = true) && it.locale.country.equals("US", ignoreCase = true)
            }
            val usableOfflineEnVoices = enVoices.filter { v ->
                !v.isNetworkConnectionRequired &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in (v.features ?: emptySet())
            }
            val enAvailable = enStatus >= TextToSpeech.LANG_AVAILABLE || usableOfflineEnVoices.isNotEmpty()
            val enInstalled = if (enVoices.isNotEmpty()) usableOfflineEnVoices.isNotEmpty() else enStatus >= TextToSpeech.LANG_AVAILABLE

            _isPersianVoiceAvailable.value = faAvailable && faInstalled
            VoiceGuidanceManager.TtsDiagnosticsInfo(
                enginePackage = defaultPkg, engineLabel = defaultLabel.ifBlank { defaultPkg },
                persianEnginePackage = defaultPkg, persianEngineLabel = defaultLabel.ifBlank { defaultPkg },
                englishEnginePackage = enEnginePkg, englishEngineLabel = enEngineLabel.ifBlank { enEnginePkg },
                isInitialized = true, initFailed = false,
                isPersianAvailable = faAvailable, isPersianInstalled = faInstalled,
                isEnglishUsAvailable = enAvailable, isEnglishUsInstalled = enInstalled
            ).also { _ttsDiagnostics.value = it }
        }.onFailure { err ->
            CrashLogManager.logError(appContext, "TTS", "refreshTtsDiagnostics failed", err)
        }.getOrElse {
            _isPersianVoiceAvailable.value = false
            VoiceGuidanceManager.TtsDiagnosticsInfo(isInitialized = isInitialized, initFailed = baseInitFailed)
                .also { _ttsDiagnostics.value = it }
        }
    }

    fun applyLanguage(language: AppLanguage) {
        if (language == AppLanguage.PERSIAN && _isPersianVoiceAvailable.value) {
            activePersianEngine()?.let { selectPersianLocale(it) }
        } else {
            runCatching { activeEnglishEngine()?.setLanguage(Locale.US) }
        }
    }

    fun stopEngines() {
        testEngineDriver?.let { runCatching { it.stopAll() }; return }
        runCatching { tts?.stop() }
        if (englishTts != null && englishTts !== tts) runCatching { englishTts?.stop() }
    }

    fun shutdown() {
        bindGeneration.incrementAndGet()
        runCatching {
            testEngineDriver?.stopAll()
            if (englishTts != null && englishTts !== tts) englishTts?.shutdown()
            tts?.shutdown()
            audioFocus.releaseAll()
        }
        englishTts = null; tts = null
        isEnglishEngineReady = false; baseInitialized = false; baseInitFailed = false
    }

    companion object {
        const val FOCUS_OWNER_SPEECH = "speech"
        const val FOCUS_OWNER_BEEPS = "beeps"

        private fun defaultInitExecutor(): Executor =
            if ("robolectric".equals(Build.FINGERPRINT, ignoreCase = true)) {
                Executor { it.run() }
            } else {
                Executors.newSingleThreadExecutor { r ->
                    Thread(r, "RahYab-TtsInit").apply { isDaemon = true }
                }
            }
    }
}

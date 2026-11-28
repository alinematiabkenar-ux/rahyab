package com.example

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.example.data.preferences.UserPreferencesRepository
import com.example.data.preferences.rahYabDataStore
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.i18n.PersianStrings
import com.example.navigation.ManeuverType
import com.example.navigation.NavigationSessionController
import com.example.navigation.PersianVoiceMode
import com.example.navigation.RouteManeuver
import com.example.navigation.SystemTtsClient
import com.example.navigation.SystemTtsFactory
import com.example.navigation.VoiceGuidanceManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies removal of the built-in Persian voice engine and proper Android system TTS behavior:
 * 1. Upgrade migration from saved `builtin_offline` -> `SYSTEM_TTS` while preserving Persian
 *    app language and any explicit `ENGLISH_VOICE` preference.
 * 2. Honoring Android's currently selected Preferred TTS engine when two Persian-capable engines
 *    (e.g. Sherpa + AvaCore) are installed, and dynamically switching when Preferred changes.
 * 3. Non-blocking background initialization and repeated "پخش نمونه" taps without overlap/freeze.
 * 4. Graceful localized errors when offline Persian voice is missing or engine init fails.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SystemPersianVoiceAndUpgradeTest {

    private class FakeSystemTtsClient(
        override val boundEnginePackage: String,
        private val preferredProvider: () -> String,
        private val installedEngines: List<TextToSpeech.EngineInfo>,
        private val fakeVoices: Set<Voice>,
        private val persianLangStatus: Int = TextToSpeech.LANG_COUNTRY_AVAILABLE,
        private val englishLangStatus: Int = TextToSpeech.LANG_COUNTRY_AVAILABLE,
        private val autoCompleteImmediately: Boolean = true
    ) : SystemTtsClient {

        private var listener: UtteranceProgressListener? = null
        private val activeUtteranceId = AtomicReference<String?>(null)
        private val activeCounter = AtomicInteger(0)

        val spokenTexts = CopyOnWriteArrayList<String>()
        val stoppedCount = AtomicInteger(0)
        val maxConcurrentSpoken = AtomicInteger(0)
        @Volatile var isShutdown: Boolean = false

        override val defaultEngine: String? get() = preferredProvider()
        override val engines: List<TextToSpeech.EngineInfo> get() = installedEngines
        override val voices: Set<Voice>? get() = fakeVoices
        override val isSpeaking: Boolean get() = activeUtteranceId.get() != null

        override fun isLanguageAvailable(locale: Locale): Int = when (locale.language.lowercase(Locale.US)) {
            "fa" -> persianLangStatus
            "en" -> englishLangStatus
            else -> TextToSpeech.LANG_NOT_SUPPORTED
        }

        override fun setLanguage(locale: Locale): Int = isLanguageAvailable(locale)
        override fun setAudioAttributes(attributes: AudioAttributes): Int = TextToSpeech.SUCCESS
        override fun setOnUtteranceProgressListener(listener: UtteranceProgressListener): Int {
            this.listener = listener
            return TextToSpeech.SUCCESS
        }

        override fun speak(text: String, queueMode: Int, utteranceId: String): Int {
            if (isShutdown) return TextToSpeech.ERROR
            if (queueMode == TextToSpeech.QUEUE_FLUSH) {
                val prev = activeUtteranceId.getAndSet(null)
                if (prev != null) {
                    activeCounter.decrementAndGet()
                    stoppedCount.incrementAndGet()
                    listener?.onStop(prev, true)
                }
            }
            activeUtteranceId.set(utteranceId)
            val concurrent = activeCounter.incrementAndGet()
            maxConcurrentSpoken.accumulateAndGet(concurrent, Math::max)
            spokenTexts.add(text)
            listener?.onStart(utteranceId)
            if (autoCompleteImmediately) {
                if (activeUtteranceId.compareAndSet(utteranceId, null)) {
                    activeCounter.decrementAndGet()
                    listener?.onDone(utteranceId)
                }
            }
            return TextToSpeech.SUCCESS
        }

        fun finishActiveUtterance() {
            val id = activeUtteranceId.getAndSet(null) ?: return
            activeCounter.decrementAndGet()
            listener?.onDone(id)
        }

        override fun stop(): Int {
            val prev = activeUtteranceId.getAndSet(null)
            if (prev != null) {
                activeCounter.decrementAndGet()
                stoppedCount.incrementAndGet()
                listener?.onStop(prev, true)
            }
            return TextToSpeech.SUCCESS
        }

        override fun shutdown() {
            stop()
            isShutdown = true
        }
    }

    private fun engineInfo(pkg: String, label: String): TextToSpeech.EngineInfo =
        TextToSpeech.EngineInfo().apply {
            this.name = pkg
            this.label = label
        }

    private fun offlineVoice(name: String, localeTag: String): Voice =
        Voice(name, Locale.forLanguageTag(localeTag), Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, false, emptySet())

    private fun networkOnlyVoice(name: String, localeTag: String): Voice =
        Voice(
            name,
            Locale.forLanguageTag(localeTag),
            Voice.QUALITY_NORMAL,
            Voice.LATENCY_NORMAL,
            true,
            setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
        )

    @Test
    fun upgradeFromBuiltInOfflineMigratesToSystemTtsAndPreservesLanguageAndEnglishChoice() = runBlocking {
        // 1. Pure preference-mapping check for legacy saved builtin_offline values
        val legacyPrefs = mutablePreferencesOf(
            stringPreferencesKey("language") to "fa",
            stringPreferencesKey("persian_voice_mode") to "builtin_offline"
        )
        val mappedLegacy = UserPreferencesRepository.mapPreferencesToSettings(legacyPrefs)
        assertEquals(AppLanguage.PERSIAN, mappedLegacy.language)
        assertEquals(PersianVoiceMode.SYSTEM_TTS, mappedLegacy.persianVoiceMode)
        assertFalse(mappedLegacy.useEnglishVoiceInPersianMode)

        // 2. Real DataStore upgrade migration: PERSIAN + legacy "builtin_offline" -> SYSTEM_TTS
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = UserPreferencesRepository(context)
        context.rahYabDataStore.edit { prefs ->
            prefs[stringPreferencesKey("language")] = AppLanguage.PERSIAN.code
            prefs[stringPreferencesKey("persian_voice_mode")] = PersianVoiceMode.LEGACY_BUILTIN_OFFLINE_CODE
        }
        repo.runOneTimeBuiltInVoiceMigrationIfNeeded()
        val afterUpgrade = repo.settingsFlow.first()
        assertEquals("App must open in Persian after upgrade", AppLanguage.PERSIAN, afterUpgrade.language)
        assertEquals("Legacy builtin_offline must migrate to SYSTEM_TTS", PersianVoiceMode.SYSTEM_TTS, afterUpgrade.persianVoiceMode)
        assertFalse(afterUpgrade.useEnglishVoiceInPersianMode)

        // Verify persisted value in DataStore is now "system_tts" (not "builtin_offline")
        val persistedCode = context.rahYabDataStore.data.first()[stringPreferencesKey("persian_voice_mode")]
        assertEquals(PersianVoiceMode.SYSTEM_TTS.code, persistedCode)

        // 3. Explicit ENGLISH_VOICE preference must be preserved across migration
        context.rahYabDataStore.edit { prefs ->
            prefs[stringPreferencesKey("language")] = AppLanguage.PERSIAN.code
            prefs[stringPreferencesKey("persian_voice_mode")] = PersianVoiceMode.ENGLISH_VOICE.code
        }
        repo.runOneTimeBuiltInVoiceMigrationIfNeeded()
        val afterEnglishCheck = repo.settingsFlow.first()
        assertEquals(AppLanguage.PERSIAN, afterEnglishCheck.language)
        assertEquals(PersianVoiceMode.ENGLISH_VOICE, afterEnglishCheck.persianVoiceMode)
        assertTrue(afterEnglishCheck.useEnglishVoiceInPersianMode)

        // 4. Complete Persian interface strings and voice sample button label remain intact
        assertEquals("پخش نمونه", PersianStrings.testVoiceButton)
        assertEquals("تنظیمات", PersianStrings.settingsTitle)
        assertTrue(PersianStrings.voiceSamplePersianUnavailableError.isNotBlank())
        assertTrue(PersianStrings.voiceSampleInitFailedError.isNotBlank())
    }

    @Test
    fun honorsAndroidPreferredTtsEngineAcrossSherpaAndAvaCoreAndSwitchesDynamically() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sherpaPkg = "com.k2fsa.sherpa.onnx.tts.engine"
        val avaCorePkg = "com.avacore.tts"
        val installedEngines = listOf(
            engineInfo(sherpaPkg, "Sherpa TTS"),
            engineInfo(avaCorePkg, "AvaCore TTS")
        )
        val voices = setOf(
            offlineVoice("fa-ir-offline", "fa-IR"),
            offlineVoice("en-us-offline", "en-US")
        )

        val currentPreferred = AtomicReference(avaCorePkg)
        val createdByPackage = mutableMapOf<String, MutableList<FakeSystemTtsClient>>()

        val factory = SystemTtsFactory { _, requestedPkg, listener ->
            val targetPkg = requestedPkg?.takeIf { it.isNotBlank() } ?: currentPreferred.get()
            val client = FakeSystemTtsClient(
                boundEnginePackage = targetPkg,
                preferredProvider = { currentPreferred.get() },
                installedEngines = installedEngines,
                fakeVoices = voices
            )
            createdByPackage.getOrPut(targetPkg) { mutableListOf() }.add(client)
            listener.onInit(TextToSpeech.SUCCESS)
            client
        }

        val voiceManager = VoiceGuidanceManager(
            context = context,
            ttsFactory = factory,
            preferredEngineProvider = { currentPreferred.get() }
        )
        voiceManager.setLanguage(AppLanguage.PERSIAN)
        voiceManager.setPersianVoiceMode(PersianVoiceMode.SYSTEM_TTS)

        // Step 1: AvaCore is Android Preferred -> must use AvaCore, NOT Sherpa
        val diagAva = voiceManager.refreshTtsDiagnostics()
        assertTrue(diagAva.isInitialized)
        assertEquals(avaCorePkg, diagAva.enginePackage)
        assertEquals(avaCorePkg, diagAva.persianEnginePackage)
        assertEquals("AvaCore TTS", diagAva.persianEngineLabel)
        assertTrue(diagAva.isPersianAvailable && diagAva.isPersianInstalled)

        val sampleRes1 = voiceManager.playVoiceSample(AppLanguage.PERSIAN)
        assertEquals(VoiceGuidanceManager.VoiceSampleResult.STARTED, sampleRes1)

        val testManeuver = RouteManeuver(
            index = 1,
            type = ManeuverType.LEFT,
            instructionEn = "Turn left onto Oak Street",
            streetNames = listOf("Oak Street"),
            lengthMeters = 200.0,
            timeSeconds = 20.0,
            beginShapeIndex = 0,
            endShapeIndex = 5,
            lat = 44.05,
            lon = -123.09
        )
        voiceManager.speakManeuver(
            maneuver = testManeuver,
            distanceMeters = 50.0,
            unit = DistanceUnit.METRIC,
            language = AppLanguage.PERSIAN,
            announcementStage = NavigationSessionController.STAGE_CITY_NOW,
            routeId = "pref_test_route_1"
        )

        val avaClients1 = createdByPackage[avaCorePkg].orEmpty()
        val sherpaClients1 = createdByPackage[sherpaPkg].orEmpty()
        assertTrue("AvaCore must receive spoken Persian sample & navigation", avaClients1.sumOf { it.spokenTexts.size } >= 2)
        assertEquals("Sherpa must NOT be used while AvaCore is Android Preferred", 0, sherpaClients1.sumOf { it.spokenTexts.size })

        // Step 2: User switches Android Preferred TTS engine to Sherpa and returns to RahYab
        currentPreferred.set(sherpaPkg)
        assertTrue("Preferred engine change must trigger rebind", voiceManager.refreshPreferredEngineIfChanged())
        assertTrue(voiceManager.awaitTtsReady(2_000L))
        val diagSherpa = voiceManager.refreshTtsDiagnostics()
        assertEquals(sherpaPkg, diagSherpa.persianEnginePackage)
        assertEquals("Sherpa TTS", diagSherpa.persianEngineLabel)

        val avaCountBeforeSherpa = createdByPackage[avaCorePkg].orEmpty().sumOf { it.spokenTexts.size }
        val sampleRes2 = voiceManager.playVoiceSample(AppLanguage.PERSIAN)
        assertEquals(VoiceGuidanceManager.VoiceSampleResult.STARTED, sampleRes2)

        assertTrue("Sherpa must receive speech after becoming Preferred", createdByPackage[sherpaPkg].orEmpty().sumOf { it.spokenTexts.size } >= 1)
        assertEquals("AvaCore must not receive new speech while Sherpa is Preferred", avaCountBeforeSherpa, createdByPackage[avaCorePkg].orEmpty().sumOf { it.spokenTexts.size })

        // Step 3: User switches Android Preferred back to AvaCore
        currentPreferred.set(avaCorePkg)
        assertTrue(voiceManager.refreshPreferredEngineIfChanged())
        assertTrue(voiceManager.awaitTtsReady(2_000L))
        val sherpaCountBeforeReturn = createdByPackage[sherpaPkg].orEmpty().sumOf { it.spokenTexts.size }
        assertEquals(VoiceGuidanceManager.VoiceSampleResult.STARTED, voiceManager.playVoiceSample(AppLanguage.PERSIAN))
        assertTrue("AvaCore must receive speech again after switching back", createdByPackage[avaCorePkg].orEmpty().sumOf { it.spokenTexts.size } > avaCountBeforeSherpa)
        assertEquals(sherpaCountBeforeReturn, createdByPackage[sherpaPkg].orEmpty().sumOf { it.spokenTexts.size })

        voiceManager.shutdown()
    }

    @Test
    fun asyncInitializationDoesNotBlockCallerAndRepeatedSampleTapsDoNotOverlap() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val avaCorePkg = "com.avacore.tts"
        val installedEngines = listOf(engineInfo(avaCorePkg, "AvaCore TTS"))
        val voices = setOf(offlineVoice("fa-ir-offline", "fa-IR"), offlineVoice("en-us-offline", "en-US"))

        val bgExecutor = Executors.newSingleThreadExecutor()
        val activeClientRef = AtomicReference<FakeSystemTtsClient?>(null)
        val initThreadName = AtomicReference<String>("")

        try {
            val factory = SystemTtsFactory { _, _, listener ->
                initThreadName.set(Thread.currentThread().name)
                Thread.sleep(75L)
                val client = FakeSystemTtsClient(
                    boundEnginePackage = avaCorePkg,
                    preferredProvider = { avaCorePkg },
                    installedEngines = installedEngines,
                    fakeVoices = voices,
                    autoCompleteImmediately = false
                )
                activeClientRef.set(client)
                listener.onInit(TextToSpeech.SUCCESS)
                client
            }

            val callerThreadName = Thread.currentThread().name
            val startNanos = System.nanoTime()
            val voiceManager = VoiceGuidanceManager(
                context = context,
                ttsFactory = factory,
                preferredEngineProvider = { avaCorePkg },
                initExecutor = bgExecutor
            )
            val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
            assertTrue("Constructor must return asynchronously without blocking UI thread (took ${elapsedMs}ms)", elapsedMs < 55L)

            assertTrue("Engine should initialize asynchronously", voiceManager.awaitTtsReady(2_000L))
            assertFalse("TTS init must run off caller thread", initThreadName.get() == callerThreadName)

            voiceManager.setLanguage(AppLanguage.PERSIAN)
            voiceManager.setPersianVoiceMode(PersianVoiceMode.SYSTEM_TTS)

            // Simulate 5 rapid repeated taps on "پخش نمونه" while previous playback is still active
            repeat(5) {
                val res = voiceManager.playVoiceSample(AppLanguage.PERSIAN)
                assertEquals(VoiceGuidanceManager.VoiceSampleResult.STARTED, res)
            }

            val client = activeClientRef.get()!!
            assertEquals("Repeated taps must NEVER overlap concurrent utterances", 1, client.maxConcurrentSpoken.get())
            assertTrue("Prior in-flight samples must be cleanly stopped before next tap", client.stoppedCount.get() >= 4)

            // Complete remaining segments of the final sample cleanly
            repeat(6) { client.finishActiveUtterance() }
            assertFalse("Final sample should finish cleanly with no stuck speaking state", voiceManager.isSpeakingOrQueued())

            voiceManager.shutdown()
        } finally {
            bgExecutor.shutdownNow()
        }
    }

    @Test
    fun missingOfflinePersianVoiceAndFailedEngineInitReturnGracefulErrorsWithoutCrashing() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val enginePkg = "com.example.tts.enonly"
        val installedEngines = listOf(engineInfo(enginePkg, "English Only TTS"))

        // Case A: Engine initializes, but Persian voice is network-only / not installed offline
        val networkOnlyFactory = SystemTtsFactory { _, _, listener ->
            val client = FakeSystemTtsClient(
                boundEnginePackage = enginePkg,
                preferredProvider = { enginePkg },
                installedEngines = installedEngines,
                fakeVoices = setOf(
                    offlineVoice("en-us-offline", "en-US"),
                    networkOnlyVoice("fa-ir-network", "fa-IR")
                ),
                persianLangStatus = TextToSpeech.LANG_MISSING_DATA,
                englishLangStatus = TextToSpeech.LANG_COUNTRY_AVAILABLE
            )
            listener.onInit(TextToSpeech.SUCCESS)
            client
        }

        val managerMissingFa = VoiceGuidanceManager(
            context = context,
            ttsFactory = networkOnlyFactory,
            preferredEngineProvider = { enginePkg }
        )
        managerMissingFa.setLanguage(AppLanguage.PERSIAN)
        managerMissingFa.setPersianVoiceMode(PersianVoiceMode.SYSTEM_TTS)

        val diagMissing = managerMissingFa.refreshTtsDiagnostics()
        assertTrue(diagMissing.isInitialized)
        assertFalse("Network-only Persian voice must NOT count as installed offline", diagMissing.isPersianInstalled)
        assertFalse(managerMissingFa.isPersianVoiceAvailable.value)
        assertEquals(
            VoiceGuidanceManager.VoiceSampleResult.PERSIAN_VOICE_UNAVAILABLE,
            managerMissingFa.playVoiceSample(AppLanguage.PERSIAN)
        )
        // Explicit English voice mode remains usable even when Persian voice is unavailable
        managerMissingFa.setPersianVoiceMode(PersianVoiceMode.ENGLISH_VOICE)
        assertEquals(
            VoiceGuidanceManager.VoiceSampleResult.STARTED,
            managerMissingFa.playVoiceSample(AppLanguage.PERSIAN)
        )
        managerMissingFa.shutdown()

        // Case B: Engine fails to initialize (TextToSpeech.ERROR)
        val failingFactory = SystemTtsFactory { _, _, listener ->
            val client = FakeSystemTtsClient(
                boundEnginePackage = enginePkg,
                preferredProvider = { enginePkg },
                installedEngines = installedEngines,
                fakeVoices = emptySet()
            )
            listener.onInit(TextToSpeech.ERROR)
            client
        }

        val managerFailedInit = VoiceGuidanceManager(
            context = context,
            ttsFactory = failingFactory,
            preferredEngineProvider = { enginePkg }
        )
        val diagFailed = managerFailedInit.refreshTtsDiagnostics()
        assertFalse(diagFailed.isInitialized)
        assertTrue(diagFailed.initFailed)
        assertEquals(
            VoiceGuidanceManager.VoiceSampleResult.ENGINE_NOT_READY,
            managerFailedInit.playVoiceSample(AppLanguage.PERSIAN)
        )
        managerFailedInit.shutdown()
    }
}

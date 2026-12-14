package com.example

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.preferences.UserSettings
import com.example.data.preferences.VoiceEngineMode
import com.example.data.preferences.VoicePreferencesConfig
import com.example.i18n.AppLanguage
import com.example.i18n.EnglishStrings
import com.example.map.MapDisplayMode
import com.example.navigation.ActiveSessionRecoveryStore
import com.example.navigation.RecoverableTripSnapshot
import com.example.navigation.ValhallaEnginePool
import com.example.ui.screens.DiagnosticsFullReportBuilder
import com.example.util.CrashFeatureContext
import com.example.util.CrashLoopGuard
import com.example.util.MainThreadStallEngine
import com.example.util.MainThreadStallRecord
import com.example.util.MainThreadStallWatchdog
import com.example.util.MemoryPressureManager
import com.example.util.MemoryTrimTargets
import com.example.util.ProcessExitRecorder
import com.example.util.RawExitEntry
import com.example.voice.InstalledVoicePack
import com.example.voice.SherpaOfflineTtsEngine
import com.example.voice.SherpaTtsFactory
import com.example.voice.SherpaTtsInstance
import com.example.voice.SynthesizedPcm
import com.example.voice.TranslitDictionary
import com.example.voice.TranslitDictionaryHolder
import com.example.voice.VoicePrerenderCache
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Reliability1HardeningTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        resetAll()
        context.getSharedPreferences("rahyab_process_exits", Context.MODE_PRIVATE).edit().clear().commit()
        ProcessExitRecorder.storageFile(context.filesDir).delete()
        ProcessExitRecorder.tracesDir(context.filesDir).deleteRecursively()
        ActiveSessionRecoveryStore(context).clearActiveTrip()
    }

    @After
    fun tearDown() = resetAll()

    private fun resetAll() {
        ProcessExitRecorder.resetForTest(); MemoryPressureManager.resetForTest()
        CrashLoopGuard.resetForTest(context); MainThreadStallWatchdog.resetForTest(); TranslitDictionaryHolder.resetForTest()
    }

    // -------------------------------------------------------------------------
    // R1: Process exit reasons
    // -------------------------------------------------------------------------

    @Test
    fun r1_recordsOnlyNewExits_trimsTracesTo64Kb_keepsLast5TraceFiles_andAppearsAfterAppDevice() {
        ActiveSessionRecoveryStore(context).saveActiveTrip(
            RecoverableTripSnapshot("d1", "Home", "123 Main", 44.05, -123.09, startedAtMs = 1_000L, lastActiveAtMs = 2_000L)
        )
        ProcessExitRecorder.markCarSessionActive(context, true)

        val bigTrace = ByteArray(100_000) { 'A'.code.toByte() }
        val firstBatch = (1..7).map { i ->
            RawExitEntry(
                timestampMs = 10_000L + i * 1_000L,
                reasonCode = if (i % 2 == 0) ProcessExitRecorder.REASON_ANR else ProcessExitRecorder.REASON_CRASH_NATIVE,
                importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND,
                pssKb = 120_000L,
                rssKb = 220_000L,
                description = "native/anr exit #$i",
                traceStreamProvider = { ByteArrayInputStream(bigTrace) }
            )
        }

        val added1 = ProcessExitRecorder.recordSynchronously(context, provider = { firstBatch })
        assertEquals(7, added1.size)
        assertTrue(added1.first().navWasActive)
        assertTrue(added1.first().carSessionWasActive)

        // Verify trace files capped at 5 and each trimmed to <= 64 KB
        val traceFiles = ProcessExitRecorder.tracesDir(context.filesDir).listFiles()?.filter { it.isFile }.orEmpty()
        assertEquals("Must keep at most 5 trace files", 5, traceFiles.size)
        traceFiles.forEach { file ->
            assertEquals("Each trace must be capped at 64 KB", ProcessExitRecorder.MAX_TRACE_BYTES.toLong(), file.length())
        }

        // Re-running with old entries + 1 new LOW_MEMORY entry records ONLY the 1 new entry
        val secondBatch = firstBatch + RawExitEntry(
            timestampMs = 25_000L,
            reasonCode = ProcessExitRecorder.REASON_LOW_MEMORY,
            importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED,
            pssKb = 95_000L,
            rssKb = 180_000L,
            description = "lmk kill"
        )
        val added2 = ProcessExitRecorder.recordSynchronously(context, provider = { secondBatch })
        assertEquals("Only entries newer than last timestamp should be recorded", 1, added2.size)
        assertEquals("LOW_MEMORY", added2.single().reasonName)
        assertEquals(8, ProcessExitRecorder.records.value.size)
        assertEquals("Newest exit must be first", 25_000L, ProcessExitRecorder.records.value.first().timestampMs)

        val report = DiagnosticsFullReportBuilder.build(
            DiagnosticsFullReportBuilder.Input(strings = EnglishStrings, language = AppLanguage.ENGLISH, processExits = ProcessExitRecorder.records.value)
        )
        val appIdx = report.indexOf("[${EnglishStrings.diagSectionAppDevice}]")
        val exitIdx = report.indexOf("[${EnglishStrings.diagSectionProcessExits}]")
        val autoIdx = report.indexOf("[${EnglishStrings.diagSectionAutomotiveReadiness}]")
        assertTrue(appIdx >= 0 && exitIdx > appIdx && exitIdx < autoIdx)
        assertTrue(report.contains("LOW_MEMORY"))
    }

    @Test
    fun r1_recordAsync_neverRunsOnMainThread() {
        val ranOnMain = AtomicBoolean(true); val workerName = AtomicReference(""); val latch = CountDownLatch(1)
        val thread = ProcessExitRecorder.recordAsync(context, onComplete = {
            ranOnMain.set(ProcessExitRecorder.isOnMainThread()); workerName.set(Thread.currentThread().name); latch.countDown()
        })
        assertTrue(latch.await(5, TimeUnit.SECONDS)); thread.join(2_000L)
        assertFalse("recordAsync must never run on main thread", ranOnMain.get())
        assertEquals("rahyab-exit-recorder", workerName.get())
    }

    // -------------------------------------------------------------------------
    // R2: Memory pressure handling
    // -------------------------------------------------------------------------

    @Test
    fun r2_runningLow_releasesSecondaryTtsAndValhalla_preservesActive_andReloadsOnNextUse() {
        val closedStates = mutableListOf<String>()
        var engineSeq = 0
        val valhallaPool = ValhallaEnginePool<String>(maxOpenEngines = 2) { closedStates.add(it) }
        val orEngine1 = valhallaPool.getOrCreate("or", 1L, "v1") { "or_eng_${++engineSeq}" }
        val waEngine1 = valhallaPool.getOrCreate("wa", 1L, "v1") { "wa_eng_${++engineSeq}" }
        assertNotNull(orEngine1); assertNotNull(waEngine1)
        assertEquals(2, valhallaPool.size())

        val releasedTts = mutableListOf<String>()
        var ttsLoadCount = 0
        val fakeFactory = object : SherpaTtsFactory {
            override fun create(voice: InstalledVoicePack, lengthScale: Float, numThreads: Int): SherpaTtsInstance {
                val id = voice.id
                ttsLoadCount++
                return object : SherpaTtsInstance {
                    override fun generate(text: String, sid: Int, speed: Float) = FloatArray(220) { 0.1f } to 22050
                    override fun release() { releasedTts.add(id) }
                }
            }
        }
        val ttsEngine = SherpaOfflineTtsEngine(ttsFactory = fakeFactory)
        val faDir = File(context.filesDir, "fa")
        val enDir = File(context.filesDir, "en")
        val faPack = InstalledVoicePack("fa_gyro", faDir, File(faDir, "m.onnx"), File(faDir, "t.txt"), File(faDir, "espeak"), 1024L, "abc", 1_000L)
        val enPack = InstalledVoicePack("en_lessac", enDir, File(enDir, "m.onnx"), File(enDir, "t.txt"), File(enDir, "espeak"), 1024L, "def", 1_000L)
        assertTrue(ttsEngine.preload(faPack, 1.0f))
        assertTrue(ttsEngine.preload(enPack, 1.0f))
        assertEquals(2, ttsEngine.loadedVoiceIds().size)

        val prerenderCache = VoicePrerenderCache()
        val cacheKey = prerenderCache.makeKey("Turn right", faPack.id, 1.0f, "persian", true)
        prerenderCache.put(cacheKey, SynthesizedPcm(FloatArray(100), 22050, 5L, 0.1, 10L))
        assertEquals(1, prerenderCache.size())

        var searchCacheCount = 3
        val targets = object : MemoryTrimTargets {
            override fun trimVoice(critical: Boolean): List<String> = buildList {
                if (prerenderCache.size() > 0) { prerenderCache.clear(); add("voice_prerender_cache") }
                ttsEngine.unloadSecondaryModels(keepVoiceId = faPack.id).forEach { add("tts_model:$it") }
            }
            override fun trimSecondaryValhallaEngines(): List<String> =
                valhallaPool.evictExcept(keepStateCode = "or").map { "valhalla_engine:$it" }
            override fun clearSearchCaches(): Int = searchCacheCount.also { searchCacheCount = 0 }
            override fun dropTranslitDictionaryIfIdle(): Boolean = false
        }

        // RUNNING_LOW: releases secondary TTS ("en_lessac") and secondary Valhalla ("wa"), keeps active ("fa_gyro", "or")
        val event = MemoryPressureManager.handleTrim(
            level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            targets = targets,
            availMemMb = 380L,
            lowMemory = false,
            nowMs = 50_000L
        )
        assertNotNull(event)
        assertEquals(0, prerenderCache.size())
        assertEquals(listOf("fa_gyro"), ttsEngine.loadedVoiceIds())
        assertEquals(listOf("en_lessac"), releasedTts)
        assertEquals(listOf("or"), valhallaPool.openStateCodes())
        assertEquals(listOf(waEngine1), closedStates)
        assertTrue(event!!.releasedItems.contains("tts_model:en_lessac"))
        assertTrue(event.releasedItems.contains("valhalla_engine:wa"))
        assertTrue(event.releasedItems.contains("voice_prerender_cache"))
        assertEquals(1, MemoryPressureManager.events.value.size)

        // Released items reload automatically on next use without user action
        val reloadedWa = valhallaPool.getOrCreate("wa", 1L, "v1") { "wa_eng_${++engineSeq}" }
        assertNotNull(reloadedWa)
        assertTrue(reloadedWa != waEngine1)
        assertEquals(2, valhallaPool.size())

        val synthEn = ttsEngine.synthesize(enPack, "Turn right", 1.0f)
        assertNotNull("Unloaded TTS model must reload automatically on next synthesize", synthEn)
        assertEquals(2, ttsEngine.loadedVoiceIds().size)
        assertEquals(3, ttsLoadCount)

        // CRITICAL trims idle translit dictionary
        TranslitDictionaryHolder.setForTest(null)
        val dictEvent = MemoryPressureManager.handleTrim(
            level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            targets = object : MemoryTrimTargets {
                override fun trimVoice(critical: Boolean) = emptyList<String>()
                override fun trimSecondaryValhallaEngines() = emptyList<String>()
                override fun clearSearchCaches() = 0
                override fun dropTranslitDictionaryIfIdle(): Boolean = true
            },
            availMemMb = 120L,
            lowMemory = true,
            nowMs = 60_000L
        )
        assertTrue(dictEvent!!.releasedItems.contains("translit_dictionary"))
    }

    // -------------------------------------------------------------------------
    // R3: Crash-loop safe mode
    // -------------------------------------------------------------------------

    @Test
    fun r3_twoCrashesIn10Min_triggersSafeMode_preservesSavedSettings_clearsAfter30MinOrRestore() {
        val baseTime = 1_000_000L
        val savedSettings = UserSettings(
            mapDisplayMode = MapDisplayMode.SATELLITE,
            carMapDisplayMode = MapDisplayMode.TERRAIN,
            voiceGuidanceEnabled = true,
            turnFocusModeEnabled = true,
            is3DView = true,
            show3DBuildings = true,
            voiceConfig = VoicePreferencesConfig(engineMode = VoiceEngineMode.BUILT_IN, engineUserSelected = true)
        )

        // Single crash (plus a duplicate ExitInfo report 1s later) must NOT trigger Safe Mode
        CrashLoopGuard.setActiveFeatureContext(context, CrashFeatureContext.TURN_FOCUS_3D)
        CrashLoopGuard.recordCrashEvent(context, "JAVA_CRASH:IllegalState", baseTime)
        CrashLoopGuard.recordCrashEvent(context, "CRASH", baseTime + 1_000L)
        val afterOne = CrashLoopGuard.onAppStart(context, nowMs = baseTime + 5_000L, scheduleAutoClear = false)
        assertFalse("One crash must NOT activate safe mode", afterOne.active)
        assertEquals(savedSettings, CrashLoopGuard.applySafeModeOverrides(savedSettings, afterOne))

        // Second crash 2 minutes later triggers Safe Mode
        CrashLoopGuard.setActiveFeatureContext(context, CrashFeatureContext.TURN_FOCUS_3D)
        CrashLoopGuard.recordCrashEvent(context, "CRASH_NATIVE", baseTime + 120_000L)
        val safeState = CrashLoopGuard.onAppStart(context, nowMs = baseTime + 130_000L, scheduleAutoClear = false)
        assertTrue("Two crashes within 10 minutes must activate safe mode", safeState.active)
        assertEquals(CrashFeatureContext.TURN_FOCUS_3D, safeState.triggerFeature)
        assertTrue(safeState.forceDefaultMapMode)
        assertTrue(safeState.forceSystemVoice)
        assertTrue(safeState.disableTurnFocus3D)

        // Verify temporary overrides do NOT mutate savedSettings and never disable routing/GPS/base map/nav
        val overridden = CrashLoopGuard.applySafeModeOverrides(savedSettings, safeState)
        assertEquals(MapDisplayMode.CITY, overridden.mapDisplayMode)
        assertEquals(MapDisplayMode.DRIVE_SIMPLE, overridden.carMapDisplayMode)
        assertEquals(VoiceEngineMode.SYSTEM, overridden.voiceConfig.engineMode)
        assertFalse("Last crash feature Turn Focus 3D must be disabled", overridden.turnFocusModeEnabled)
        assertFalse(overridden.is3DView)
        assertTrue("Voice guidance / core navigation must remain enabled", overridden.voiceGuidanceEnabled)
        assertEquals("Saved settings must remain unchanged", MapDisplayMode.SATELLITE, savedSettings.mapDisplayMode)
        assertEquals("Saved voice mode must remain unchanged", VoiceEngineMode.BUILT_IN, savedSettings.voiceConfig.engineMode)

        // 29 minutes without crash: still active
        assertFalse(CrashLoopGuard.checkAutoClearIfHealthy(context, nowMs = baseTime + 130_000L + 29 * 60_000L))
        assertTrue(CrashLoopGuard.safeModeState.value.active)

        // 30 minutes without crash: automatically clears
        assertTrue(CrashLoopGuard.checkAutoClearIfHealthy(context, nowMs = baseTime + 130_000L + 30 * 60_000L))
        assertFalse(CrashLoopGuard.safeModeState.value.active)
        assertEquals(savedSettings, CrashLoopGuard.applySafeModeOverrides(savedSettings))

        // Re-trigger and verify manual "Restore settings" clears immediately
        CrashLoopGuard.recordCrashEvent(context, "ANR", baseTime + 3_000_000L, CrashFeatureContext.MAP_MODE_IMAGERY)
        CrashLoopGuard.recordCrashEvent(context, "ANR", baseTime + 3_060_000L, CrashFeatureContext.MAP_MODE_IMAGERY)
        assertTrue(CrashLoopGuard.onAppStart(context, nowMs = baseTime + 3_070_000L, scheduleAutoClear = false).active)
        CrashLoopGuard.restoreNormalSettings(context)
        assertFalse(CrashLoopGuard.safeModeState.value.active)
    }

    // -------------------------------------------------------------------------
    // R4: Main-thread stall capture
    // -------------------------------------------------------------------------

    @Test
    fun r4_simulated900msBlock_recordsOneStallWithStack_andCaps20PerHour() {
        val fakeClock = AtomicLong(1_000_000L)
        var pendingTick: Runnable? = null
        var active = true
        val recorded = mutableListOf<MainThreadStallRecord>()
        val fakeStack = (1..22).map { i -> StackTraceElement("com.example.FakeUi", "heavyWork$i", "FakeUi.kt", i * 10) }.toTypedArray()

        val engine = MainThreadStallEngine(
            postTick = { r -> pendingTick = r; true },
            stackTraceProvider = { fakeStack },
            clockMs = { fakeClock.get() },
            isActiveProvider = { active },
            isCarConnectedProvider = { true },
            onStallRecorded = { rec -> recorded.add(rec) },
            onStallDurationFinalized = { ts, dur ->
                val idx = recorded.indexOfFirst { it.timestampMs == ts }
                if (idx >= 0) recorded[idx] = recorded[idx].copy(durationMs = dur)
            }
        )

        // Post tick at t=0, block main thread for 900 ms across 250 ms polls
        assertNull(engine.pollOnce()) // t=0 posts tick
        fakeClock.addAndGet(250L); assertNull(engine.pollOnce()) // t=250
        fakeClock.addAndGet(250L); assertNull(engine.pollOnce()) // t=500
        fakeClock.addAndGet(250L); assertNotNull(engine.pollOnce()) // t=750 (>=700ms) captures once!
        fakeClock.addAndGet(150L); assertNull(engine.pollOnce()) // t=900 still same stall -> must NOT duplicate!

        // Main thread finally handles tick at t=900
        pendingTick?.run()
        pendingTick = null

        assertEquals("900 ms block must record exactly 1 stall", 1, recorded.size)
        assertEquals(900L, recorded.single().durationMs)
        assertEquals("Stack must be capped at top 15 frames", MainThreadStallWatchdog.MAX_STACK_FRAMES, recorded.single().topFrames.size)
        assertTrue(recorded.single().topFrames.first().contains("com.example.FakeUi.heavyWork1"))
        assertTrue(recorded.single().carSessionConnected)

        // Inactive (background & no car) must not record stalls
        active = false
        fakeClock.addAndGet(1_000L)
        assertNull(engine.pollOnce())
        active = true

        // Simulate 25 more stalls within the same hour -> capped at 20 total/hour
        repeat(25) {
            fakeClock.addAndGet(1_000L)
            engine.pollOnce() // posts tick
            fakeClock.addAndGet(800L)
            engine.pollOnce() // crosses 700ms
            pendingTick?.run()
            pendingTick = null
        }
        assertEquals("Must enforce 20 records/hour cap", 20, recorded.size)

        // After > 1 hour passes, recording resumes
        fakeClock.addAndGet(MainThreadStallWatchdog.HOUR_MS + 10_000L)
        engine.pollOnce()
        fakeClock.addAndGet(800L)
        val afterHour = engine.pollOnce()
        pendingTick?.run()
        assertNotNull("Should record again once rolling hour window advances", afterHour)
        assertEquals(21, recorded.size)

        // Verify "Copy all" includes [Main-thread stalls]
        val report = DiagnosticsFullReportBuilder.build(
            DiagnosticsFullReportBuilder.Input(
                strings = EnglishStrings,
                language = AppLanguage.ENGLISH,
                mainThreadStalls = recorded.take(10)
            )
        )
        assertTrue(report.contains("[${EnglishStrings.diagSectionMainThreadStalls}]"))
        assertTrue(report.contains("900ms"))
        assertTrue(report.contains("com.example.FakeUi.heavyWork1"))
    }
}

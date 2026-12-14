package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.car.CarMapView
import com.example.car.CarScreenDiagnosticsStore
import com.example.car.CarViewDiagnosticsStore
import com.example.car.PhoneViewportSource
import com.example.diagnostics.CarSessionDiagnosticsRecorder
import com.example.diagnostics.CarSessionPersistenceWriter
import com.example.navigation.CarSyncDiagnosticsStore
import com.example.navigation.GpsForegroundHold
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
import java.io.File
import java.io.IOException
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A1 & A2: Deterministic deadlock regression tests, 12,000-op concurrent stress test,
 * generation-gated non-blocking persistence, idempotent disconnect, corrupted JSON recovery,
 * and storage-failure resilience tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutomotiveDiagnosticsConcurrencyTest {

    private lateinit var context: Context
    private lateinit var sessionFile: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        CarSessionPersistenceWriter.awaitIdle(3_000L)
        CarSessionPersistenceWriter.resetMetricsForTest()
        CarSessionDiagnosticsRecorder.clearForTest()
        CarScreenDiagnosticsStore.resetForTest()
        CarViewDiagnosticsStore.reset()
        CarSyncDiagnosticsStore.clearForTest()
        sessionFile = CarSessionDiagnosticsRecorder.storageFile(context.filesDir)
        sessionFile.delete()
        File(sessionFile.parentFile, "${sessionFile.name}.tmp").delete()
    }

    @After
    fun tearDown() {
        CarSessionPersistenceWriter.testWriteInterceptor = null
        CarSessionPersistenceWriter.awaitIdle(3_000L)
        CarSessionPersistenceWriter.resetMetricsForTest()
        CarSessionDiagnosticsRecorder.clearForTest()
        sessionFile.delete()
        File(sessionFile.parentFile, "${sessionFile.name}.tmp").delete()
    }

    @Test(timeout = 15_000L)
    fun a1_deterministicBarrierInterleaving_zeroDeadlocksBetweenCameraSaveAndGps() {
        val rounds = 500
        val barrier = CyclicBarrier(4)
        val errors = CopyOnWriteArrayList<Throwable>()
        val pool = Executors.newFixedThreadPool(4)
        val stages = arrayOf("NONE", "PRE_APPROACH", "APPROACH", "TIGHTEN", "NONE")

        CarSessionDiagnosticsRecorder.startSessionCounters(1_760_000_000_000L)
        CarScreenDiagnosticsStore.onSessionConnected(7)
        CarScreenDiagnosticsStore.onSurfaceAvailable(1280, 720, 240, 1.5f)
        CarSyncDiagnosticsStore.setCarSessionConnected(true)

        val t1 = pool.submit {
            runCatching {
                for (i in 0 until rounds) {
                    barrier.await(5, TimeUnit.SECONDS)
                    CarViewDiagnosticsStore.updateCarCamera(
                        selectedCarMapView = CarMapView.MATCH_PHONE,
                        matchPhoneActive = true,
                        phoneViewportSource = PhoneViewportSource.LIVE,
                        zoom = 16.0 + (i % 5) * 0.2,
                        tilt = 45.0,
                        bearing = (i * 7) % 360.0,
                        visibleForwardMeters = 240.0,
                        turnFocusStage = stages[i % stages.size],
                        laneOverlayVisible = i % 2 == 0,
                        laneEffectiveMinZoom = 15.0f
                    )
                }
            }.onFailure { errors.add(it) }
        }

        val t2 = pool.submit {
            runCatching {
                for (i in 0 until rounds) {
                    barrier.await(5, TimeUnit.SECONDS)
                    CarSessionDiagnosticsRecorder.enqueueSaveToFile(
                        file = sessionFile,
                        isFinal = false,
                        nowMs = 1_760_000_000_000L + i * 1_000L
                    )
                }
            }.onFailure { errors.add(it) }
        }

        val t3 = pool.submit {
            runCatching {
                for (i in 0 until rounds) {
                    barrier.await(5, TimeUnit.SECONDS)
                    CarSyncDiagnosticsStore.recordGpsProfile(
                        profileLabel = if (i % 2 == 0) "ACTIVE_DRIVE" else "CRUISE",
                        intervalMs = 1_000L,
                        holds = setOf(GpsForegroundHold.CAR_SESSION)
                    )
                }
            }.onFailure { errors.add(it) }
        }

        val t4 = pool.submit {
            runCatching {
                for (i in 0 until rounds) {
                    barrier.await(5, TimeUnit.SECONDS)
                    val snap = CarViewDiagnosticsStore.snapshot()
                    assertNotNull(snap)
                    CarSessionDiagnosticsRecorder.latestSession()
                }
            }.onFailure { errors.add(it) }
        }

        listOf(t1, t2, t3, t4).forEach { it.get(10, TimeUnit.SECONDS) }
        pool.shutdown()
        assertTrue("Worker pool must terminate cleanly", pool.awaitTermination(5, TimeUnit.SECONDS))
        assertTrue("Background writer must flush cleanly", CarSessionPersistenceWriter.awaitIdle(5_000L))
        assertTrue("Expected zero errors/deadlocks, got: $errors", errors.isEmpty())

        val latest = CarSessionDiagnosticsRecorder.latestSession()
        assertNotNull(latest)
        assertTrue("Expected Turn Focus entries recorded accurately", latest!!.turnFocusEntries > 0)
        assertTrue("Expected GPS profile changes recorded", latest.gpsProfileChanges > 0)
    }

    @Test(timeout = 20_000L)
    fun a1_randomized12000ConcurrentOperations_zeroDeadlocksZeroCorruption() {
        val threadCount = 6
        val opsPerThread = 2_000 // 12,000 total concurrent ops (>= 10,000 required)
        val pool = Executors.newFixedThreadPool(threadCount)
        val startGate = CountDownLatch(1)
        val errors = CopyOnWriteArrayList<Throwable>()
        val completedOps = AtomicInteger(0)
        val stages = arrayOf("NONE", "PRE_APPROACH", "APPROACH", "NONE")
        val maxCameraCallMs = AtomicInteger(0)

        CarSessionDiagnosticsRecorder.startSessionNonBlocking(context, nowMs = 1_760_100_000_000L)

        val futures = (0 until threadCount).map { workerIdx ->
            pool.submit {
                val rng = Random(42L + workerIdx)
                try {
                    startGate.await(5, TimeUnit.SECONDS)
                    for (step in 0 until opsPerThread) {
                        val ts = 1_760_100_000_000L + step * 500L + workerIdx
                        when (rng.nextInt(7)) {
                            0 -> {
                                val t0 = System.nanoTime()
                                CarViewDiagnosticsStore.updateCarCamera(
                                    selectedCarMapView = CarMapView.MATCH_PHONE,
                                    matchPhoneActive = true,
                                    phoneViewportSource = PhoneViewportSource.LIVE,
                                    zoom = 15.5 + rng.nextDouble() * 3.0,
                                    tilt = 40.0 + rng.nextDouble() * 10.0,
                                    bearing = rng.nextDouble() * 360.0,
                                    visibleForwardMeters = 200.0 + rng.nextDouble() * 100.0,
                                    turnFocusStage = stages[rng.nextInt(stages.size)],
                                    laneOverlayVisible = rng.nextBoolean(),
                                    laneEffectiveMinZoom = 15.0f
                                )
                                val ms = ((System.nanoTime() - t0) / 1_000_000L).toInt()
                                maxCameraCallMs.accumulateAndGet(ms, ::maxOf)
                            }
                            1 -> CarSyncDiagnosticsStore.recordGpsProfile("DRIVE", 1_000L, emptySet())
                            2 -> CarSessionDiagnosticsRecorder.enqueueSaveToFile(sessionFile, isFinal = false, nowMs = ts)
                            3 -> {
                                CarViewDiagnosticsStore.snapshot()
                                CarSyncDiagnosticsStore.snapshot.value
                            }
                            4 -> CarScreenDiagnosticsStore.onTemplateBuilt("NavigationTemplate-fallback", true)
                            5 -> CarSessionDiagnosticsRecorder.endSessionNonBlocking(context, nowMs = ts)
                            6 -> CarSessionDiagnosticsRecorder.startSessionNonBlocking(context, nowMs = ts)
                        }
                        completedOps.incrementAndGet()
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }
        }

        startGate.countDown()
        futures.forEach { it.get(15, TimeUnit.SECONDS) }
        pool.shutdown()
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        assertTrue(CarSessionPersistenceWriter.awaitIdle(5_000L))

        assertEquals(threadCount * opsPerThread, completedOps.get())
        assertTrue("Expected zero exceptions under 12k concurrent ops, got: $errors", errors.isEmpty())
        assertTrue("Camera update must never stall on diagnostics locks (max=${maxCameraCallMs.get()}ms)", maxCameraCallMs.get() < 500)

        // Verify persisted file parses cleanly with <= 5 unique session IDs and zero corruption
        if (sessionFile.isFile) {
            val parsed = CarSessionDiagnosticsRecorder.parseJsonArray(sessionFile.readText(Charsets.UTF_8))
            assertTrue(parsed.size <= CarSessionDiagnosticsRecorder.MAX_SESSIONS)
            assertEquals("Session IDs must be unique", parsed.size, parsed.map { it.sessionId }.distinct().size)
        }
    }

    @Test
    fun a2_generationGating_idempotentDisconnect_andRapidReconnectCycles() {
        val baseMs = 1_760_200_000_000L
        CarScreenDiagnosticsStore.onSessionConnected(7)
        CarScreenDiagnosticsStore.onSurfaceAvailable(1280, 720, 240, 1.5f)

        val gen1 = CarSessionDiagnosticsRecorder.startSessionNonBlocking(context, nowMs = baseMs)
        val ended1 = CarSessionDiagnosticsRecorder.endSessionNonBlocking(context, expectedGeneration = gen1, nowMs = baseMs + 60_000L)
        assertNotNull("First disconnect must capture final record", ended1)

        // Idempotent second disconnect for same generation returns null (no duplicate)
        val duplicateEnd = CarSessionDiagnosticsRecorder.endSessionNonBlocking(context, expectedGeneration = gen1, nowMs = baseMs + 61_000L)
        assertNull("Repeated disconnect must be idempotent", duplicateEnd)

        // Delayed periodic save from ended gen1 must be ignored (cannot resurrect ended session)
        val stalePeriodic = CarSessionDiagnosticsRecorder.enqueuePeriodicSave(context, expectedGeneration = gen1, nowMs = baseMs + 90_000L)
        assertNull("Delayed periodic save after disconnect must not recreate ended session", stalePeriodic)

        // Start newer session gen2; stale gen1 save cannot overwrite gen2
        val gen2 = CarSessionDiagnosticsRecorder.startSessionNonBlocking(context, nowMs = baseMs + 100_000L)
        assertTrue(gen2 > gen1)
        assertNull(CarSessionDiagnosticsRecorder.enqueuePeriodicSave(context, expectedGeneration = gen1, nowMs = baseMs + 120_000L))

        // Rapid connect/disconnect cycles (25 cycles) preserve last 5 unique sessions
        for (i in 1..25) {
            val g = CarSessionDiagnosticsRecorder.startSessionNonBlocking(context, nowMs = baseMs + 200_000L + i * 20_000L)
            CarSessionDiagnosticsRecorder.endSessionNonBlocking(context, expectedGeneration = g, nowMs = baseMs + 200_000L + i * 20_000L + 5_000L)
        }
        assertTrue(CarSessionPersistenceWriter.awaitIdle(5_000L))
        assertTrue(sessionFile.isFile)

        CarSessionDiagnosticsRecorder.clearForTest()
        val reloaded = CarSessionDiagnosticsRecorder.loadFromFile(sessionFile)
        assertEquals(CarSessionDiagnosticsRecorder.MAX_SESSIONS, reloaded.size)
        assertEquals(reloaded.size, reloaded.map { it.sessionId }.distinct().size)
    }

    @Test
    fun a2_corruptedJsonRecovery_tmpRecovery_andStorageFailureResilience() {
        // 1. Truncated / corrupted JSON must never throw
        sessionFile.parentFile?.mkdirs()
        sessionFile.writeText("[{\"sessionId\":\"broken_halfway", Charsets.UTF_8)
        val fromTruncated = CarSessionDiagnosticsRecorder.loadFromFile(sessionFile)
        assertTrue(fromTruncated.isEmpty())

        // 2. Binary garbage must never throw
        sessionFile.writeBytes(byteArrayOf(0x00, 0xFF.toByte(), 0x13, 0x37, 0x7F))
        val fromBinary = CarSessionDiagnosticsRecorder.loadFromFile(sessionFile)
        assertTrue(fromBinary.isEmpty())

        // 3. Orphaned .tmp recovery when main file is missing
        sessionFile.delete()
        val tmpFile = File(sessionFile.parentFile, "${sessionFile.name}.tmp")
        val validJson = """[{"sessionId":"recovered_1","startTimeMs":1000,"endTimeMs":5000,"durationMs":4000,"surfaceWidthPx":1024,"surfaceHeightPx":600}]"""
        tmpFile.writeText(validJson, Charsets.UTF_8)
        val recovered = CarSessionDiagnosticsRecorder.loadFromFile(sessionFile)
        assertEquals(1, recovered.size)
        assertEquals("recovered_1", recovered.first().sessionId)
        assertEquals(1024, recovered.first().surfaceWidthPx)
        tmpFile.delete()

        // 4. Simulated full-disk / IOException during write must never interrupt navigation
        CarSessionPersistenceWriter.testWriteInterceptor = { _, _ -> throw IOException("ENOSPC: No space left on device") }
        val gen = CarSessionDiagnosticsRecorder.startSessionNonBlocking(context, nowMs = 1_760_300_000_000L)
        val rec = CarSessionDiagnosticsRecorder.endSessionNonBlocking(context, expectedGeneration = gen, nowMs = 1_760_300_030_000L)
        assertNotNull("In-memory final record must still succeed even if storage fails", rec)
        assertTrue(CarSessionPersistenceWriter.awaitIdle(5_000L))
        assertTrue("Write failure count should increment on ENOSPC", CarSessionPersistenceWriter.writeFailureCount >= 1)
        assertFalse("File should not be corrupted", sessionFile.exists())
    }
}

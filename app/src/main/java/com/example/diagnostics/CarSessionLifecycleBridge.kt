package com.example.diagnostics

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * A1/A2/K1: Connects [com.example.car.RahYabCarSession] lifecycle to [CarSessionDiagnosticsRecorder]
 * without ever performing blocking disk I/O on the Android main thread.
 *
 * Uses monotonic session generation IDs so:
 * - Delayed periodic saves cannot recreate or overwrite an ended or newer session.
 * - Disconnect/end is idempotent and captures the immutable final snapshot before renderer teardown.
 */
object CarSessionLifecycleBridge {

    private val activeGeneration = AtomicLong(0L)
    private val periodicJobRef = AtomicReference<Job?>(null)

    fun startSessionAndPeriodicSave(
        context: Context,
        scope: CoroutineScope
    ): Job {
        val appContext = context.applicationContext
        val generation = CarSessionDiagnosticsRecorder.startSessionNonBlocking(appContext)
        activeGeneration.set(generation)
        val job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(CarSessionDiagnosticsRecorder.PERIODIC_SAVE_INTERVAL_MS)
                CarSessionDiagnosticsRecorder.enqueuePeriodicSave(
                    context = appContext,
                    expectedGeneration = generation
                )
            }
        }
        periodicJobRef.getAndSet(job)?.cancel()
        return job
    }

    fun onSessionEnded(context: Context) {
        val generation = activeGeneration.getAndSet(0L)
        periodicJobRef.getAndSet(null)?.cancel()
        if (generation <= 0L) return
        // Captures immutable snapshots immediately in memory (zero disk I/O on main thread)
        // and enqueues atomic persistence onto the single background writer.
        CarSessionDiagnosticsRecorder.endSessionNonBlocking(
            context = context.applicationContext,
            expectedGeneration = generation
        )
    }
}

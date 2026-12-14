package com.example.diagnostics

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * K1: Connects [com.example.car.RahYabCarSession] lifecycle to [CarSessionDiagnosticsRecorder]
 * so a snapshot is persisted every 60 s while connected and finalized on disconnect/onDestroy.
 */
object CarSessionLifecycleBridge {

    fun startSessionAndPeriodicSave(
        context: Context,
        scope: CoroutineScope
    ): Job {
        val appContext = context.applicationContext
        CarSessionDiagnosticsRecorder.onSessionStarted(appContext)
        return scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(CarSessionDiagnosticsRecorder.PERIODIC_SAVE_INTERVAL_MS)
                CarSessionDiagnosticsRecorder.persistCurrentSession(appContext, isFinal = false)
            }
        }
    }

    fun onSessionEnded(context: Context) {
        CarSessionDiagnosticsRecorder.persistCurrentSession(context.applicationContext, isFinal = true)
    }
}

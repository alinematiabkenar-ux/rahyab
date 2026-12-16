package com.example.car

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.ScreenManager
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.example.RahYabApplication
import com.example.navigation.TravelMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Android Auto entry point for RahYab offline turn-by-turn navigation.
 *
 * Debuggable builds allow all hosts (including local DHU/dev testing); release builds restrict
 * connections to the official AndroidX Car App Library trusted hosts allowlist (Google Android
 * Auto, Android Automotive OS, and DHU).
 */
class RahYabCarAppService : CarAppService() {

    override fun onCreate() {
        super.onCreate()
        CarSessionAttemptLog.recordServiceCreate(applicationContext)
    }

    override fun createHostValidator(): HostValidator {
        return createHostValidatorForFlags(applicationInfo.flags)
    }

    internal fun createHostValidatorForFlags(appFlags: Int): HostValidator {
        return if ((appFlags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        } else {
            HostValidator.Builder(applicationContext)
                .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
                .build()
        }
    }

    override fun onCreateSession(): Session {
        CarSessionAttemptLog.recordSessionCreate(applicationContext)
        return RahYabCarSession()
    }
}

/**
 * B1/D3/C2/C4: Single source of truth for switching Android Auto between [CarHomeScreen] and
 * [CarNavigationScreen] whenever navigation starts or ends (from phone OR car), with fast
 * non-blocking startup and generation-guarded cleanup.
 */
class RahYabCarSession : Session() {

    private var surfaceRenderer: CarMapSurfaceRenderer? = null
    private var sessionScope: CoroutineScope? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeSessionGen: Long = 0L
    private var deferredStartupStarted: Boolean = false
    private var fallbackStartupRunnable: Runnable? = null

    override fun onCreateScreen(intent: Intent): Screen {
        val app = carContext.applicationContext as RahYabApplication
        CarSessionAttemptLog.recordOnCreateScreen(app, carContext.carAppApiLevel)

        val sessionGen = CarSessionLifecycleGuard.beginSession()
        activeSessionGen = sessionGen
        deferredStartupStarted = false

        val renderer = CarMapSurfaceRenderer(carContext, app, sessionGen = sessionGen)
        surfaceRenderer = renderer

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        sessionScope = scope

        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                fallbackStartupRunnable?.let { mainHandler.removeCallbacks(it) }
                fallbackStartupRunnable = null
                CarSessionLifecycleGuard.endSession(sessionGen)
                CarSessionAttemptLog.recordSessionEnd(app, "onDestroy")
                com.example.diagnostics.CarSessionLifecycleBridge.onSessionEnded(app)
                com.example.util.ProcessExitRecorder.markCarSessionActive(app, false)
                com.example.util.MainThreadStallWatchdog.setCarSessionConnected(false)
                com.example.util.CrashLoopGuard.setActiveFeatureContext(app, com.example.util.CrashFeatureContext.NONE)
                sessionScope?.cancel(); sessionScope = null
                surfaceRenderer?.release(); surfaceRenderer = null
                CarScreenDiagnosticsStore.onSessionDisconnected()
                if (app.isNavigationHubInitialized) {
                    app.navigationHub.setCarSessionConnected(false)
                    if (!app.navigationHub.navigationState.value.isNavigating) {
                        com.example.service.NavigationForegroundService.stop(app)
                    }
                } else {
                    com.example.service.NavigationForegroundService.stop(app)
                }
            }
        })

        val onFirstTemplate = { triggerDeferredStartup(app, renderer, sessionGen) }
        val backup = Runnable { triggerDeferredStartup(app, renderer, sessionGen) }
        fallbackStartupRunnable = backup
        mainHandler.postDelayed(backup, 250L)

        val screenManager = carContext.getCarService(ScreenManager::class.java)
        val home = CarHomeScreen(carContext, app, renderer, onFirstTemplateRendered = onFirstTemplate)
        val initialNav = if (app.isNavigationHubInitialized) app.navigationHub.navigationState.value else null
        val startInNav = initialNav != null && initialNav.isNavigating && initialNav.effectiveTravelMode == TravelMode.DRIVE

        return if (startInNav) {
            screenManager.push(home)
            CarScreenDiagnosticsStore.onTopScreenChanged("CarNavigationScreen")
            CarNavigationScreen(carContext, app, renderer, onFirstTemplateRendered = onFirstTemplate)
        } else {
            CarScreenDiagnosticsStore.onTopScreenChanged("CarHomeScreen")
            home
        }
    }

    private fun triggerDeferredStartup(
        app: RahYabApplication,
        renderer: CarMapSurfaceRenderer,
        sessionGen: Long
    ) {
        if (deferredStartupStarted || !CarSessionLifecycleGuard.isSessionActive(sessionGen)) return
        deferredStartupStarted = true
        fallbackStartupRunnable?.let { mainHandler.removeCallbacks(it) }
        fallbackStartupRunnable = null

        mainHandler.post {
            if (!CarSessionLifecycleGuard.isSessionActive(sessionGen)) return@post
            renderer.attachToHost()
            app.navigationHub.setCarSessionConnected(true)
            com.example.util.ProcessExitRecorder.markCarSessionActive(app, true)
            com.example.util.MainThreadStallWatchdog.setCarSessionConnected(true)
            com.example.util.CrashLoopGuard.setActiveFeatureContext(app, com.example.util.CrashFeatureContext.CAR_RENDERER)
            val safeState = com.example.util.CrashLoopGuard.safeModeState.value
            if (safeState.active) {
                val str = com.example.i18n.stringsFor(app.navigationHub.latestSettings.value.language)
                runCatching { androidx.car.app.CarToast.makeText(carContext, com.example.util.CrashLoopGuard.describeDisabledSummary(safeState, str), androidx.car.app.CarToast.LENGTH_LONG).show() }
            }
            CarScreenDiagnosticsStore.onSessionConnected(carContext.carAppApiLevel)
            val scope = sessionScope ?: return@post
            com.example.diagnostics.CarSessionLifecycleBridge.startSessionAndPeriodicSave(app, scope)
            val screenManager = carContext.getCarService(ScreenManager::class.java)
            scope.launch(Dispatchers.Main) {
                if (!CarSessionLifecycleGuard.isSessionActive(sessionGen)) return@launch
                app.navigationHub.navigationState.collectLatest { nav ->
                    if (!CarSessionLifecycleGuard.isSessionActive(sessionGen)) return@collectLatest
                    runCatching {
                        val top = screenManager.top
                        val shouldShowNav = nav.isNavigating && nav.effectiveTravelMode == TravelMode.DRIVE
                        if (shouldShowNav && top !is CarNavigationScreen) {
                            if (CarScreenStackGuard.pushNavigationIfNeeded(screenManager, carContext, app, renderer)) {
                                CarScreenDiagnosticsStore.onTopScreenChanged("CarNavigationScreen")
                            }
                        } else if (!nav.isNavigating && top is CarNavigationScreen) {
                            screenManager.popToRoot()
                            CarScreenDiagnosticsStore.onTopScreenChanged("CarHomeScreen")
                        } else {
                            CarScreenDiagnosticsStore.onTopScreenChanged(top.javaClass.simpleName)
                        }
                    }
                }
            }
        }
    }

    override fun onCarConfigurationChanged(newConfiguration: Configuration) {
        super.onCarConfigurationChanged(newConfiguration)
        surfaceRenderer?.onDarkModeChanged(carContext.isDarkMode)
    }
}

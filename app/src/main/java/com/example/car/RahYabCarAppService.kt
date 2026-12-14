package com.example.car

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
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
        return RahYabCarSession()
    }
}

/**
 * B1/D3: Single source of truth for switching Android Auto between [CarHomeScreen] and
 * [CarNavigationScreen] whenever navigation starts or ends (from phone OR car).
 */
class RahYabCarSession : Session() {

    private var surfaceRenderer: CarMapSurfaceRenderer? = null
    private var sessionScope: CoroutineScope? = null

    override fun onCreateScreen(intent: Intent): Screen {
        val app = carContext.applicationContext as RahYabApplication
        val renderer = CarMapSurfaceRenderer(carContext, app)
        surfaceRenderer = renderer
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

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate); sessionScope = scope
        com.example.diagnostics.CarSessionLifecycleBridge.startSessionAndPeriodicSave(app, scope)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                com.example.diagnostics.CarSessionLifecycleBridge.onSessionEnded(app)
                com.example.util.ProcessExitRecorder.markCarSessionActive(app, false)
                com.example.util.MainThreadStallWatchdog.setCarSessionConnected(false)
                com.example.util.CrashLoopGuard.setActiveFeatureContext(app, com.example.util.CrashFeatureContext.NONE)
                sessionScope?.cancel(); sessionScope = null
                app.navigationHub.setCarSessionConnected(false)
                CarScreenDiagnosticsStore.onSessionDisconnected()
                surfaceRenderer?.release(); surfaceRenderer = null
            }
        })

        val screenManager = carContext.getCarService(ScreenManager::class.java)
        val home = CarHomeScreen(carContext, app, renderer)
        val initialNav = app.navigationHub.navigationState.value
        val startInNav = initialNav.isNavigating && initialNav.effectiveTravelMode == TravelMode.DRIVE

        val initialScreen: Screen = if (startInNav) {
            screenManager.push(home)
            CarScreenDiagnosticsStore.onTopScreenChanged("CarNavigationScreen")
            CarNavigationScreen(carContext, app, renderer)
        } else {
            CarScreenDiagnosticsStore.onTopScreenChanged("CarHomeScreen")
            home
        }

        // Dispatch on Dispatchers.Main (non-immediate) so the initial screen returned by
        // onCreateScreen() is attached to ScreenManager before any reactive push/pop runs,
        // eliminating duplicate CarNavigationScreen stacking on active-trip reconnect.
        scope.launch(Dispatchers.Main) {
            app.navigationHub.navigationState.collectLatest { nav ->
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

        return initialScreen
    }

    override fun onCarConfigurationChanged(newConfiguration: Configuration) {
        super.onCarConfigurationChanged(newConfiguration)
        surfaceRenderer?.onDarkModeChanged(carContext.isDarkMode)
    }
}

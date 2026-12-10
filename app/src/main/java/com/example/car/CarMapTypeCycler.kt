package com.example.car

import androidx.car.app.CarContext
import androidx.car.app.CarToast
import androidx.car.app.model.Action
import com.example.R
import com.example.RahYabApplication
import com.example.data.packs.ImageryPackKind
import com.example.data.packs.InstalledImageryPack
import com.example.data.preferences.UserSettings
import com.example.i18n.AppLanguage
import com.example.i18n.stringsFor
import com.example.map.MapDisplayMode
import com.example.ui.components.mapTypeShortLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * S6: Android Auto "Map type" cycling helper.
 *
 * Cycles `Default (CITY) -> Satellite -> Terrain -> Simple (DRIVE_SIMPLE)` while skipping
 * any imagery-dependent type whose offline pack is not currently installed, persists the new
 * car-specific map display mode, and shows a localized [CarToast].
 */
object CarMapTypeCycler {

    val CYCLE_ORDER: List<MapDisplayMode> = listOf(
        MapDisplayMode.CITY,
        MapDisplayMode.SATELLITE,
        MapDisplayMode.TERRAIN,
        MapDisplayMode.DRIVE_SIMPLE
    )

    fun isModeAvailableOnCar(
        mode: MapDisplayMode,
        installedImageryPacks: List<InstalledImageryPack>
    ): Boolean = when (mode) {
        MapDisplayMode.CITY, MapDisplayMode.DRIVE_SIMPLE -> true
        MapDisplayMode.SATELLITE -> installedImageryPacks.any {
            it.entry.kind == ImageryPackKind.SAT_BASE || it.entry.kind == ImageryPackKind.SAT_METRO
        }
        MapDisplayMode.TERRAIN -> installedImageryPacks.any {
            it.entry.kind == ImageryPackKind.RELIEF
        }
    }

    fun availableModes(installedImageryPacks: List<InstalledImageryPack>): List<MapDisplayMode> =
        CYCLE_ORDER.filter { isModeAvailableOnCar(it, installedImageryPacks) }

    fun nextAvailableMode(
        current: MapDisplayMode,
        installedImageryPacks: List<InstalledImageryPack>
    ): MapDisplayMode {
        val startIdx = CYCLE_ORDER.indexOf(current).let { if (it < 0) 0 else it }
        for (offset in 1..CYCLE_ORDER.size) {
            val candidate = CYCLE_ORDER[(startIdx + offset) % CYCLE_ORDER.size]
            if (isModeAvailableOnCar(candidate, installedImageryPacks)) {
                return candidate
            }
        }
        return MapDisplayMode.CITY
    }

    @Volatile
    var lastCycleToastEpochMs: Long = 0L
        private set

    fun wasRecentlyToasted(nowMs: Long = System.currentTimeMillis()): Boolean =
        (nowMs - lastCycleToastEpochMs) in 0L..1500L

    fun formatModeToastText(mode: MapDisplayMode, language: AppLanguage): String {
        val str = stringsFor(language)
        return str.carToastMapTypeFormat.format(mapTypeShortLabel(mode, str))
    }

    fun buildMapTypeAction(
        carContext: CarContext,
        app: RahYabApplication,
        settings: UserSettings,
        scope: CoroutineScope?
    ): Action {
        val str = stringsFor(settings.language)
        return Action.Builder()
            .setIcon(CarMapActionsHelper.icon(carContext, R.drawable.ic_car_layers))
            .setTitle(str.carActionMapType)
            .setOnClickListener {
                val installed = app.imageryPackManager.installedImageryPacks.value
                val nextMode = nextAvailableMode(settings.effectiveCarMapDisplayMode, installed)
                val launchScope = scope ?: CoroutineScope(Dispatchers.IO)
                launchScope.launch {
                    if (settings.carFollowsPhoneMapDisplayMode) {
                        app.preferencesRepository.setMapDisplayMode(nextMode)
                    } else {
                        app.preferencesRepository.setCarMapDisplayMode(nextMode)
                    }
                }
                lastCycleToastEpochMs = System.currentTimeMillis()
                runCatching {
                    CarToast.makeText(
                        carContext,
                        formatModeToastText(nextMode, settings.language),
                        CarToast.LENGTH_SHORT
                    ).show()
                }
            }
            .build()
    }

    /** A1: One-tap Android Auto quick toggle for Minimal Alerts mode. */
    fun buildMinimalAlertsAction(
        carContext: CarContext,
        app: RahYabApplication,
        settings: UserSettings,
        scope: CoroutineScope?
    ): Action {
        val str = stringsFor(settings.language)
        val iconRes = if (settings.minimalAlertsEnabled) R.drawable.ic_car_volume_off else R.drawable.ic_car_volume_on
        return Action.Builder()
            .setIcon(CarMapActionsHelper.icon(carContext, iconRes))
            .setTitle(str.carActionMinimalAlerts)
            .setOnClickListener {
                val next = !settings.minimalAlertsEnabled
                val launchScope = scope ?: CoroutineScope(Dispatchers.IO)
                launchScope.launch {
                    app.preferencesRepository.setMinimalAlertsEnabled(next, settings)
                }
                val toastText = if (next) "${str.carActionMinimalAlerts}: ON" else "${str.carActionMinimalAlerts}: OFF"
                runCatching {
                    CarToast.makeText(carContext, toastText, CarToast.LENGTH_SHORT).show()
                }
            }
            .build()
    }
}

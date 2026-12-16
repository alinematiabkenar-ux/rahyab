package com.example.navigation

import android.content.Context
import android.os.PowerManager
import com.example.RahYabApplication
import com.example.data.local.ReportType
import com.example.data.local.UserReportEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Self-contained stateless helpers extracted from [RahYabNavigationHub] to keep the hub
 * modular and within the 450-line architecture limit.
 */
internal object HubUtilityActions {

    fun resolveActiveLaneDisplaySurface(
        app: RahYabApplication,
        isCarSessionConnected: Boolean,
        phoneUiInForeground: Boolean,
        isScreenInteractiveOverride: Boolean? = null
    ): LaneDisplaySurface {
        if (isCarSessionConnected) return LaneDisplaySurface.ANDROID_AUTO
        val interactive = isScreenInteractiveOverride ?: runCatching {
            (app.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
        }.getOrDefault(true)
        return if (phoneUiInForeground && interactive) {
            LaneDisplaySurface.PHONE_SCREEN
        } else {
            LaneDisplaySurface.SCREEN_OFF
        }
    }

    fun evaluateStartupRecovery(
        app: RahYabApplication,
        tripRecoveryCoordinator: ActiveTripRecoveryCoordinator,
        navigationState: ActiveNavigationState,
        nowMs: Long
    ): RecoverableTripSnapshot? = tripRecoveryCoordinator.evaluatePendingRecoveryOnStartup(
        currentLoc = app.locationTracker.currentFix.value?.let { LatLon(it.lat, it.lon) },
        installedRoutingPackCodes = runCatching { app.packManager.getInstalledRoutingPackCodes() }
            .getOrDefault(emptySet()),
        isCurrentlyNavigating = navigationState.isNavigating,
        nowMs = nowMs
    )

    fun insertRoadClosureReportAsync(
        app: RahYabApplication,
        scope: CoroutineScope,
        loc: LatLon,
        bearingDegrees: Float
    ) {
        scope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            app.database.userReportDao().insert(
                UserReportEntity(
                    type = ReportType.ROAD_CLOSURE.name,
                    lat = loc.lat,
                    lon = loc.lon,
                    bearing = bearingDegrees,
                    createdAt = now,
                    expiresAt = now + 24 * 60 * 60_000L,
                    note = ""
                )
            )
        }
    }
}

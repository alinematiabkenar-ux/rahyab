package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.navigation.ActiveNavigationState
import com.example.ui.RahYabViewModel
import com.example.ui.components.ArrivedAtParkingWalkPromptCard
import com.example.ui.components.DestinationParkingOptionsCard
import com.example.ui.components.VoiceAutoStartCountdownPill
import com.example.ui.components.VoiceCommandListeningCard

/**
 * Hosts PK2/PK3 destination parking overlays and VC1/VC3 offline voice command overlays outside
 * [DriveScreen] so [DriveScreen] stays clean and well under 400 lines.
 */
@Composable
internal fun DriveNextBatchOverlays(
    viewModel: RahYabViewModel,
    navState: ActiveNavigationState,
    modifier: Modifier = Modifier
) {
    val parkingOptions by viewModel.destinationParkingOptions.collectAsStateWithLifecycle()
    val showParkingCard by viewModel.showDestinationParkingCard.collectAsStateWithLifecycle()
    val showWalkPrompt by viewModel.showWalkToOriginalDestinationPrompt.collectAsStateWithLifecycle()
    val originalDest by viewModel.originalFinalDestination.collectAsStateWithLifecycle()
    val voiceState by viewModel.voiceListenState.collectAsStateWithLifecycle()
    val voiceCountdownSec by viewModel.voiceAutoStartSecondsLeft.collectAsStateWithLifecycle()

    Box(modifier = modifier.fillMaxSize()) {
        if (voiceCountdownSec > 0 && !navState.isNavigating) {
            VoiceAutoStartCountdownPill(
                secondsLeft = voiceCountdownSec,
                onCancel = { viewModel.cancelVoiceAutoStartCountdown() },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(start = 12.dp, end = 12.dp, bottom = 286.dp)
            )
        }

        if (showParkingCard && parkingOptions.isNotEmpty() && !showWalkPrompt) {
            DestinationParkingOptionsCard(
                options = parkingOptions,
                onSelectOption = { viewModel.selectDestinationParking(it) },
                onDismiss = { viewModel.dismissDestinationParkingCard() },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(
                        start = 12.dp,
                        end = 12.dp,
                        bottom = if (navState.isNavigating) 114.dp else 284.dp
                    )
            )
        }

        if (showWalkPrompt && originalDest != null) {
            ArrivedAtParkingWalkPromptCard(
                originalDestinationName = originalDest?.name.orEmpty(),
                onWalkToDestination = { viewModel.startWalkFromParkingToOriginalDestination() },
                onDismiss = { viewModel.dismissWalkToOriginalDestinationPrompt() },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(start = 12.dp, end = 12.dp, bottom = 114.dp)
            )
        }

        if (voiceState.isListening || voiceState.offlineModelMissing || voiceState.errorMessage != null) {
            VoiceCommandListeningCard(
                state = voiceState,
                onCancel = { viewModel.cancelVoiceCommandListening() },
                onDownloadModel = { viewModel.downloadOfflineEnglishModel() },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(start = 12.dp, end = 12.dp, top = 74.dp)
            )
        }
        val settings by viewModel.settings.collectAsStateWithLifecycle()
        val gpsFix by viewModel.currentGpsFix.collectAsStateWithLifecycle()
        val imageryStatus by viewModel.imageryViewportStatus.collectAsStateWithLifecycle()
        val installedImagery by viewModel.installedImageryPacks.collectAsStateWithLifecycle()
        val imageryTick by viewModel.imageryChangedTick.collectAsStateWithLifecycle()
        val showMapModesSheet by viewModel.showMapModesSheet.collectAsStateWithLifecycle()

        // M9: Smooth NOAA twilight crossfade tint in AUTO theme (updates once/min, zero style reloads)
        var solarMinuteTick by androidx.compose.runtime.remember { androidx.compose.runtime.mutableLongStateOf(System.currentTimeMillis() / 60_000L) }
        androidx.compose.runtime.LaunchedEffect(settings.themeMode) {
            if (settings.themeMode == com.example.i18n.MapThemeMode.AUTO) {
                while (true) {
                    solarMinuteTick = System.currentTimeMillis() / 60_000L
                    kotlinx.coroutines.delay(60_000L)
                }
            }
        }
        val twilightFactor = androidx.compose.runtime.remember(settings.themeMode, gpsFix, solarMinuteTick) {
            if (settings.themeMode != com.example.i18n.MapThemeMode.AUTO) 0f else {
                val lat = gpsFix?.lat ?: RahYabViewModel.EUGENE_OR_LAT
                val lon = gpsFix?.lon ?: RahYabViewModel.EUGENE_OR_LON
                val f = com.example.navigation.NoaaSolarCalculator.computeTwilightNightFactor(lat, lon)
                // Bell-shaped dusk/dawn tint peaking at 0.5 (sunrise/sunset transition), 0 at full day/night
                if (f in 0.01f..0.99f) (1f - kotlin.math.abs(f - 0.5f) * 2f).coerceIn(0f, 1f) else 0f
            }
        }
        val animatedTwilightAlpha by androidx.compose.animation.core.animateFloatAsState(
            targetValue = twilightFactor * 0.14f,
            animationSpec = androidx.compose.animation.core.tween(durationMillis = 1200),
            label = "noaa_twilight_crossfade"
        )
        if (animatedTwilightAlpha > 0.002f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(androidx.compose.ui.graphics.Color(0xFF1E293B).copy(alpha = animatedTwilightAlpha))
            )
        }

        val bannerKey = "${settings.mapDisplayMode}_${imageryStatus.needsSatelliteFallbackBanner}_${imageryStatus.needsTerrainFallbackBanner}_${imageryStatus.offeredMetroPack?.id}"
        var dismissedBannerKey by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }

        val showFallbackBanner = dismissedBannerKey != bannerKey &&
            (!navState.isNavigating || imageryStatus.needsSatelliteFallbackBanner || imageryStatus.needsTerrainFallbackBanner)
        if (showFallbackBanner) {
            com.example.ui.components.MapImageryFallbackBanner(
                status = imageryStatus,
                onOpenMaps = { viewModel.requestOpenMapsTab() },
                onDismiss = { dismissedBannerKey = bannerKey },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(start = 12.dp, end = 12.dp, top = if (navState.isNavigating) 172.dp else 74.dp)
            )
        }

        val hasActiveImagery = when (settings.mapDisplayMode) {
            com.example.map.MapDisplayMode.SATELLITE -> imageryStatus.hasCoveringSatBase || imageryStatus.hasCoveringSatMetro
            com.example.map.MapDisplayMode.TERRAIN -> imageryStatus.hasCoveringRelief
            else -> false
        }
        if (hasActiveImagery && !navState.isNavigating) {
            com.example.ui.components.MapImageryAttributionPill(
                displayMode = settings.mapDisplayMode,
                hasActiveImagery = true,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 12.dp, bottom = 10.dp)
            )
        }

        if (showMapModesSheet) {
            val imageryDownloads by viewModel.imageryDownloadStates.collectAsStateWithLifecycle()
            val packsTick by viewModel.packsChangedTick.collectAsStateWithLifecycle()
            val installedPmtiles = androidx.compose.runtime.remember(packsTick) { viewModel.getInstalledPmtilesFiles() }
            val isNightMode = viewModel.resolveEffectiveNightMode(settings, gpsFix)
            val badges = androidx.compose.runtime.remember(installedImagery, imageryTick, imageryDownloads, settings.language) {
                viewModel.computeModeBadges()
            }
            val reliefBadge = androidx.compose.runtime.remember(installedImagery, imageryTick, imageryDownloads, settings.language) {
                viewModel.getReliefBadge()
            }
            val center = viewModel.getCurrentViewportCenter()
            com.example.ui.components.MapDisplayModeSheet(
                selectedMode = settings.mapDisplayMode,
                mapDetails = settings.mapDetails,
                badges = badges,
                reliefBadge = reliefBadge,
                isNightMode = isNightMode,
                installedPmtiles = installedPmtiles,
                installedImageryPacks = installedImagery,
                useDevOnlineBasemap = settings.devOnlineOregonMode,
                centerLat = center.lat,
                centerLon = center.lon,
                onSelectMode = { viewModel.selectMapModeOrStartDownload(it) },
                onToggleDetail = { viewModel.toggleMapDetail(it) },
                onDismiss = { viewModel.dismissMapModesSheet() },
                minimalAlertsEnabled = settings.minimalAlertsEnabled,
                onToggleMinimalAlerts = { viewModel.setMinimalAlertsEnabled(it) }
            )
        }
    }
}

package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.preferences.UserSettings
import com.example.i18n.LocalAppLanguage
import com.example.i18n.LocalAppStrings
import com.example.map.MapDisplayMode
import com.example.map.MapModePackBadge
import com.example.map.MapTypeThumbnailGenerator
import com.example.ui.RahYabViewModel
import com.example.ui.components.MapTypeThumbnailTile
import com.example.ui.components.mapTypeShortLabel

/**
 * T1: Settings "Map type" / "نوع نقشه" card with clearly labeled Phone & Car screen thumbnail rows
 * reusing [MapTypeThumbnailTile] + [MapTypeThumbnailGenerator] from the layers sheet, plus the
 * "Car screen uses the same map type as the phone" switch (default ON).
 */
@Composable
fun SettingsMapTypeSection(
    settings: UserSettings,
    viewModel: RahYabViewModel,
    modifier: Modifier = Modifier
) {
    val strings = LocalAppStrings.current
    val language = LocalAppLanguage.current
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current

    val gpsFix by viewModel.currentGpsFix.collectAsStateWithLifecycle()
    val packsTick by viewModel.packsChangedTick.collectAsStateWithLifecycle()
    val installedImagery by viewModel.installedImageryPacks.collectAsStateWithLifecycle()
    val imageryTick by viewModel.imageryChangedTick.collectAsStateWithLifecycle()
    val imageryDownloads by viewModel.imageryDownloadStates.collectAsStateWithLifecycle()

    val installedPmtiles = remember(packsTick) { viewModel.getInstalledPmtilesFiles() }
    val isNightMode = viewModel.resolveEffectiveNightMode(settings, gpsFix)
    val badges = remember(installedImagery, imageryTick, imageryDownloads, settings.language) {
        viewModel.computeModeBadges()
    }
    val center = viewModel.getCurrentViewportCenter()

    val allModes = remember {
        listOf(
            MapDisplayMode.CITY,
            MapDisplayMode.SATELLITE,
            MapDisplayMode.TERRAIN,
            MapDisplayMode.DRIVE_SIMPLE
        )
    }

    var thumbnails by remember {
        mutableStateOf<Map<MapDisplayMode, MapTypeThumbnailGenerator.ThumbnailResult>>(emptyMap())
    }

    LaunchedEffect(
        isNightMode,
        language,
        installedPmtiles,
        installedImagery,
        settings.devOnlineOregonMode,
        center,
        badges
    ) {
        for (mode in allModes) {
            val missingPack = badges[mode]?.needsDownload == true
            val res = MapTypeThumbnailGenerator.getOrRenderThumbnail(
                context = context,
                mode = mode,
                isNightMode = isNightMode,
                language = language,
                installedPmtiles = installedPmtiles,
                installedImageryPacks = installedImagery,
                useDevOnlineBasemap = settings.devOnlineOregonMode,
                centerLat = center.lat,
                centerLon = center.lon,
                missingImageryPack = missingPack
            )
            thumbnails = thumbnails + (mode to res)
        }
    }

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("settings_map_type_section")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Layers,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = strings.settingsMapTypeSectionTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }

            // Phone map type row
            Text(
                text = strings.settingsMapTypePhoneLabel,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.testTag("settings_map_type_phone_label")
            )
            MapTypeThumbnailsStrip(
                modes = allModes,
                selectedMode = settings.mapDisplayMode,
                badges = badges,
                thumbnails = thumbnails,
                isNightMode = isNightMode,
                testTagPrefix = "settings_phone_map_mode_",
                onSelect = { mode ->
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    viewModel.selectMapModeOrStartDownload(mode)
                }
            )

            HorizontalDivider()

            // Switch: "Car screen uses the same map type as the phone"
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = strings.settingsCarFollowsPhoneMapType,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp)
                )
                Switch(
                    checked = settings.carFollowsPhoneMapDisplayMode,
                    onCheckedChange = { enabled ->
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        viewModel.setCarFollowsPhoneMapDisplayMode(enabled)
                    },
                    modifier = Modifier.testTag("switch_car_follows_phone_map_mode")
                )
            }

            // Car screen map type row (hidden when switch is ON)
            if (!settings.carFollowsPhoneMapDisplayMode) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = strings.settingsMapTypeCarLabel,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("settings_map_type_car_label")
                )
                MapTypeThumbnailsStrip(
                    modes = allModes,
                    selectedMode = settings.carMapDisplayMode,
                    badges = badges,
                    thumbnails = thumbnails,
                    isNightMode = isNightMode,
                    testTagPrefix = "settings_car_map_mode_",
                    onSelect = { mode ->
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        viewModel.selectCarMapModeOrStartDownload(mode)
                    }
                )
            }
        }
    }
}

@Composable
private fun MapTypeThumbnailsStrip(
    modes: List<MapDisplayMode>,
    selectedMode: MapDisplayMode,
    badges: Map<MapDisplayMode, MapModePackBadge>,
    thumbnails: Map<MapDisplayMode, MapTypeThumbnailGenerator.ThumbnailResult>,
    isNightMode: Boolean,
    testTagPrefix: String,
    onSelect: (MapDisplayMode) -> Unit
) {
    val strings = LocalAppStrings.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.Top
    ) {
        modes.forEach { mode ->
            MapTypeThumbnailTile(
                mode = mode,
                label = mapTypeShortLabel(mode, strings),
                selected = selectedMode == mode,
                badge = badges[mode] ?: MapModePackBadge(),
                thumbnailResult = thumbnails[mode],
                isNightMode = isNightMode,
                downloadFormat = strings.mapTypeDownloadSizeFormat,
                selectedStateText = strings.mapDetailSelectedState,
                onClick = { onSelect(mode) },
                testTagPrefix = testTagPrefix
            )
        }
    }
}

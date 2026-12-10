package com.example.ui.components

import android.content.res.Configuration
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.packs.InstalledImageryPack
import com.example.i18n.LocalAppLanguage
import com.example.i18n.LocalAppStrings
import com.example.map.MapDetailToggle
import com.example.map.MapDetailsState
import com.example.map.MapDisplayMode
import com.example.map.MapModePackBadge
import com.example.map.MapTypeThumbnailGenerator
import java.io.File

/**
 * S2/S3/S4/S5/S7: Redesigned Map Type / Map Details bottom sheet.
 *
 * - Transparent scrim & capped ~55% height so the live map remains visible and updates behind it.
 * - Stays open on tap until the user explicitly closes via `X` or swipe/back.
 * - Row of 4 square (`84.dp`) offline MapSnapshotter thumbnails (with original Canvas fallbacks
 *   and shimmer loading placeholder) + missing-pack download badge, size label, and progress ring.
 * - Grid of 8 independent Map Details toggles (4 columns portrait, 6 columns landscape) applied
 *   strictly via MapLibre layer visibility with zero style reloads.
 * - Full EN/FA bilingual + RTL support, 48dp+ touch targets, content descriptions, and haptic tick.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MapDisplayModeSheet(
    selectedMode: MapDisplayMode,
    mapDetails: MapDetailsState,
    badges: Map<MapDisplayMode, MapModePackBadge>,
    reliefBadge: MapModePackBadge,
    isNightMode: Boolean,
    installedPmtiles: List<Pair<String, File>>,
    installedImageryPacks: List<InstalledImageryPack>,
    useDevOnlineBasemap: Boolean,
    centerLat: Double?,
    centerLon: Double?,
    onSelectMode: (MapDisplayMode) -> Unit,
    onToggleDetail: (MapDetailToggle) -> Unit,
    onDismiss: () -> Unit,
    minimalAlertsEnabled: Boolean = false,
    onToggleMinimalAlerts: ((Boolean) -> Unit)? = null
) {
    val strings = LocalAppStrings.current
    val language = LocalAppLanguage.current
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val config = LocalConfiguration.current
    val isLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
    val maxSheetHeightDp = (config.screenHeightDp * 0.56f).coerceIn(280f, 520f).dp
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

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
        installedImageryPacks,
        useDevOnlineBasemap,
        centerLat,
        centerLon,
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
                installedImageryPacks = installedImageryPacks,
                useDevOnlineBasemap = useDevOnlineBasemap,
                centerLat = centerLat,
                centerLon = centerLon,
                missingImageryPack = missingPack
            )
            thumbnails = thumbnails + (mode to res)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        scrimColor = Color.Transparent,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        dragHandle = null,
        modifier = Modifier.testTag("map_display_mode_sheet")
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxSheetHeightDp)
                .navigationBarsPadding()
        ) {
            val useWideLayout = isLandscape || maxWidth >= 560.dp
            val detailColumns = if (useWideLayout) 6 else 4
            val isSimpleMode = selectedMode == MapDisplayMode.DRIVE_SIMPLE

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = strings.mapSheetSectionType,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("map_sheet_type_header")
                    )
                    IconButton(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onDismiss()
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("map_sheet_close_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = strings.close,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))
                if (onToggleMinimalAlerts != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = strings.settingsMinimalAlertsTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        androidx.compose.material3.Switch(
                            checked = minimalAlertsEnabled,
                            onCheckedChange = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleMinimalAlerts(it)
                            },
                            modifier = Modifier.testTag("drive_menu_minimal_alerts_switch")
                        )
                    }
                    HorizontalDivider(modifier = Modifier.padding(bottom = 8.dp))
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = if (useWideLayout) {
                        Arrangement.spacedBy(14.dp)
                    } else {
                        Arrangement.spacedBy(8.dp)
                    },
                    verticalAlignment = Alignment.Top
                ) {
                    allModes.forEach { mode ->
                        val badge = badges[mode] ?: MapModePackBadge()
                        MapTypeThumbnailTile(
                            mode = mode,
                            label = mapTypeShortLabel(mode, strings),
                            selected = selectedMode == mode,
                            badge = badge,
                            thumbnailResult = thumbnails[mode],
                            isNightMode = isNightMode,
                            downloadFormat = strings.mapTypeDownloadSizeFormat,
                            selectedStateText = strings.mapDetailSelectedState,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSelectMode(mode)
                            }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = strings.mapSheetSectionDetails,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("map_sheet_details_header")
                    )
                    if (isSimpleMode) {
                        Text(
                            text = strings.mapDetailHiddenInSimpleMode,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("map_sheet_simple_hint")
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                val rows = MapDetailToggle.entries.chunked(detailColumns)
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    rows.forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            rowItems.forEach { toggle ->
                                val disabledBySimple = isSimpleMode && toggle.isHiddenInSimpleMode()
                                val isRelief = toggle == MapDetailToggle.RELIEF_SHADING
                                val needsReliefDownload = isRelief && reliefBadge.needsDownload
                                val isSelected = !disabledBySimple && !needsReliefDownload && mapDetails.isEnabled(toggle)
                                MapDetailSquareTile(
                                    toggle = toggle,
                                    label = mapDetailLabel(toggle, strings),
                                    selected = isSelected,
                                    disabled = disabledBySimple,
                                    disabledHint = if (disabledBySimple) strings.mapDetailHiddenInSimpleMode else null,
                                    needsDownload = needsReliefDownload,
                                    isDownloading = isRelief && reliefBadge.isDownloading,
                                    downloadProgress = if (isRelief) reliefBadge.downloadProgress else 0f,
                                    downloadSizeLabel = if (needsReliefDownload && reliefBadge.estimatedSizeLabel.isNotBlank()) {
                                        strings.mapTypeDownloadSizeFormat.format(reliefBadge.estimatedSizeLabel)
                                    } else null,
                                    isNightMode = isNightMode,
                                    onStateText = strings.mapDetailSelectedState,
                                    offStateText = strings.mapDetailOffState,
                                    onClick = {
                                        if (!disabledBySimple) {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            onToggleDetail(toggle)
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            repeat(detailColumns - rowItems.size) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
            }
        }
    }
}

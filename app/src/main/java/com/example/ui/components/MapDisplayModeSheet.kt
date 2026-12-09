package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.LocationCity
import androidx.compose.material.icons.filled.SatelliteAlt
import androidx.compose.material.icons.filled.Terrain
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.i18n.LocalAppStrings
import com.example.map.MapDisplayMode
import com.example.map.MapModePackBadge
import com.example.ui.theme.AlertAmber

/**
 * M1: 4-card Material 3 bottom sheet for switching between City, Satellite, Terrain, and Drive Simple
 * map display modes without interrupting camera position or active navigation.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MapDisplayModeSheet(
    selectedMode: MapDisplayMode,
    badges: Map<MapDisplayMode, MapModePackBadge>,
    onSelectMode: (MapDisplayMode) -> Unit,
    onDismiss: () -> Unit
) {
    val strings = LocalAppStrings.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        modifier = Modifier.testTag("map_display_mode_sheet")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = strings.mapModesSheetTitle,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                MapModeCard(
                    mode = MapDisplayMode.CITY,
                    title = strings.mapModeCityName,
                    description = strings.mapModeCityDesc,
                    icon = Icons.Filled.LocationCity,
                    accentColor = Color(0xFF0284C7),
                    selected = selectedMode == MapDisplayMode.CITY,
                    badge = badges[MapDisplayMode.CITY],
                    onClick = {
                        onSelectMode(MapDisplayMode.CITY)
                        onDismiss()
                    },
                    modifier = Modifier.weight(1f)
                )
                MapModeCard(
                    mode = MapDisplayMode.SATELLITE,
                    title = strings.mapModeSatelliteName,
                    description = strings.mapModeSatelliteDesc,
                    icon = Icons.Filled.SatelliteAlt,
                    accentColor = Color(0xFF0D9488),
                    selected = selectedMode == MapDisplayMode.SATELLITE,
                    badge = badges[MapDisplayMode.SATELLITE],
                    onClick = {
                        onSelectMode(MapDisplayMode.SATELLITE)
                        onDismiss()
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                MapModeCard(
                    mode = MapDisplayMode.TERRAIN,
                    title = strings.mapModeTerrainName,
                    description = strings.mapModeTerrainDesc,
                    icon = Icons.Filled.Terrain,
                    accentColor = Color(0xFF16A34A),
                    selected = selectedMode == MapDisplayMode.TERRAIN,
                    badge = badges[MapDisplayMode.TERRAIN],
                    onClick = {
                        onSelectMode(MapDisplayMode.TERRAIN)
                        onDismiss()
                    },
                    modifier = Modifier.weight(1f)
                )
                MapModeCard(
                    mode = MapDisplayMode.DRIVE_SIMPLE,
                    title = strings.mapModeDriveSimpleName,
                    description = strings.mapModeDriveSimpleDesc,
                    icon = Icons.Filled.DirectionsCar,
                    accentColor = Color(0xFF2563EB),
                    selected = selectedMode == MapDisplayMode.DRIVE_SIMPLE,
                    badge = badges[MapDisplayMode.DRIVE_SIMPLE],
                    onClick = {
                        onSelectMode(MapDisplayMode.DRIVE_SIMPLE)
                        onDismiss()
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun MapModeCard(
    mode: MapDisplayMode,
    title: String,
    description: String,
    icon: ImageVector,
    accentColor: Color,
    selected: Boolean,
    badge: MapModePackBadge?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val strings = LocalAppStrings.current
    val containerColor = if (selected) {
        accentColor.copy(alpha = 0.12f)
    } else {
        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
    }
    val borderStroke = if (selected) {
        BorderStroke(2.dp, accentColor)
    } else {
        BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.28f))
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = containerColor,
        border = borderStroke,
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .testTag("map_mode_card_${mode.code}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(accentColor.copy(alpha = 0.16f))
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = title,
                        tint = accentColor,
                        modifier = Modifier.size(22.dp)
                    )
                }
                if (selected) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )

            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                lineHeight = 16.sp
            )

            if (badge?.needsDownload == true) {
                val badgeText = if (badge.estimatedSizeLabel.isNotBlank()) {
                    strings.mapModeNeedsDownloadWithSize.format(badge.estimatedSizeLabel)
                } else {
                    strings.mapModeNeedsDownload
                }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = AlertAmber.copy(alpha = 0.2f),
                    modifier = Modifier.testTag("map_mode_badge_${mode.code}")
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Download,
                            contentDescription = null,
                            tint = AlertAmber,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = badgeText,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            } else {
                Spacer(modifier = Modifier.height(2.dp))
            }
        }
    }
}

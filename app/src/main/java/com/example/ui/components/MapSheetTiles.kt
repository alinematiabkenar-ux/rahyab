package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.i18n.AppStrings
import com.example.map.MapDetailToggle
import com.example.map.MapDisplayMode
import com.example.map.MapModePackBadge
import com.example.map.MapTypeThumbnailGenerator

/**
 * S2/S3/S7: Square 84dp Map Type thumbnail tile and 72dp Map Detail toggle tile used by
 * [MapDisplayModeSheet], plus localized short label mappers.
 */
@Composable
internal fun MapTypeThumbnailTile(
    mode: MapDisplayMode,
    label: String,
    selected: Boolean,
    badge: MapModePackBadge,
    thumbnailResult: MapTypeThumbnailGenerator.ThumbnailResult?,
    isNightMode: Boolean,
    downloadFormat: String,
    selectedStateText: String,
    onClick: () -> Unit,
    testTagPrefix: String = "map_mode_card_"
) {
    val accent = MaterialTheme.colorScheme.primary
    val downloadSubLabel = if (badge.needsDownload && badge.estimatedSizeLabel.isNotBlank()) {
        downloadFormat.format(badge.estimatedSizeLabel)
    } else null
    val a11yDescription = buildString {
        append(label)
        if (selected) append(", ").append(selectedStateText)
        if (downloadSubLabel != null) append(", ").append(downloadSubLabel)
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(86.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = a11yDescription }
            .testTag("${testTagPrefix}${mode.code}")
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            border = if (selected) BorderStroke(3.dp, accent) else null,
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.size(84.dp)
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                when {
                    thumbnailResult == null -> MapThumbnailShimmerPlaceholder()
                    thumbnailResult.bitmap != null -> Image(
                        bitmap = thumbnailResult.bitmap.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                    else -> MapTypeFallbackArtwork(mode = mode, isNightMode = isNightMode)
                }

                if (badge.isDownloading) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.45f))
                    ) {
                        if (badge.downloadProgress > 0.01f) {
                            CircularProgressIndicator(
                                progress = { badge.downloadProgress.coerceIn(0f, 1f) },
                                color = accent,
                                trackColor = Color.White.copy(alpha = 0.3f),
                                strokeWidth = 3.dp,
                                modifier = Modifier.size(34.dp)
                            )
                        } else {
                            CircularProgressIndicator(
                                color = accent,
                                strokeWidth = 3.dp,
                                modifier = Modifier.size(34.dp)
                            )
                        }
                    }
                } else if (badge.needsDownload) {
                    Surface(
                        shape = CircleShape,
                        color = Color(0xCC0F172A),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(5.dp)
                            .size(24.dp)
                            .testTag("map_mode_download_badge_${mode.code}")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Filled.CloudDownload,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (selected) accent else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
        if (downloadSubLabel != null) {
            Text(
                text = downloadSubLabel,
                fontSize = 10.sp,
                lineHeight = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.testTag("map_mode_download_size_${mode.code}")
            )
        }
    }
}

@Composable
internal fun MapDetailSquareTile(
    toggle: MapDetailToggle,
    label: String,
    selected: Boolean,
    disabled: Boolean,
    disabledHint: String?,
    needsDownload: Boolean,
    isDownloading: Boolean,
    downloadProgress: Float,
    downloadSizeLabel: String?,
    isNightMode: Boolean,
    onStateText: String,
    offStateText: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val accent = MaterialTheme.colorScheme.primary
    val a11y = buildString {
        append(label)
        when {
            disabledHint != null -> append(", ").append(disabledHint)
            downloadSizeLabel != null -> append(", ").append(downloadSizeLabel)
            selected -> append(", ").append(onStateText)
            else -> append(", ").append(offStateText)
        }
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .alpha(if (disabled) 0.42f else 1f)
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = !disabled, role = Role.Checkbox, onClick = onClick)
            .semantics { contentDescription = a11y }
            .testTag("map_detail_tile_${toggle.code}")
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            border = if (selected) BorderStroke(3.dp, accent) else null,
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.size(72.dp)
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                MapDetailTileArtwork(
                    toggle = toggle,
                    isNightMode = isNightMode,
                    accentColor = accent
                )
                if (isDownloading) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.45f))
                    ) {
                        CircularProgressIndicator(
                            progress = { downloadProgress.coerceIn(0.05f, 1f) },
                            color = accent,
                            strokeWidth = 3.dp,
                            modifier = Modifier.size(28.dp)
                        )
                    }
                } else if (needsDownload) {
                    Surface(
                        shape = CircleShape,
                        color = Color(0xCC0F172A),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(4.dp)
                            .size(22.dp)
                            .testTag("map_detail_download_badge_${toggle.code}")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Filled.CloudDownload,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(13.dp)
                            )
                        }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(5.dp))
        Text(
            text = label,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (selected) accent else MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}

fun mapTypeShortLabel(mode: MapDisplayMode, strings: AppStrings): String = when (mode) {
    MapDisplayMode.CITY -> strings.mapTypeDefaultLabel
    MapDisplayMode.SATELLITE -> strings.mapTypeSatelliteLabel
    MapDisplayMode.TERRAIN -> strings.mapTypeTerrainLabel
    MapDisplayMode.DRIVE_SIMPLE -> strings.mapTypeSimpleLabel
}

fun mapDetailLabel(toggle: MapDetailToggle, strings: AppStrings): String = when (toggle) {
    MapDetailToggle.BUILDINGS_3D -> strings.mapDetailBuildings3d
    MapDetailToggle.PLACES -> strings.mapDetailPlaces
    MapDetailToggle.TRANSIT -> strings.mapDetailTransit
    MapDetailToggle.BIKING -> strings.mapDetailBiking
    MapDetailToggle.ROAD_ALERTS -> strings.mapDetailRoadAlerts
    MapDetailToggle.PARKING -> strings.mapDetailParking
    MapDetailToggle.RELIEF_SHADING -> strings.mapDetailReliefShading
    MapDetailToggle.LABELS -> strings.mapDetailLabels
}

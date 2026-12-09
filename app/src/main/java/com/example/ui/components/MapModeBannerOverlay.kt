package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.packs.ImageryViewportStatus
import com.example.i18n.AppLanguage
import com.example.i18n.LocalAppLanguage
import com.example.i18n.LocalAppStrings
import com.example.map.MapDisplayMode
import com.example.ui.theme.AlertAmber

/**
 * M4/M5/M8: Compact fallback & metro-upgrade banner for SATELLITE / TERRAIN modes when
 * covering imagery packs are not installed, plus attribution pill for USGS imagery / 3DEP relief.
 */
@Composable
fun MapImageryFallbackBanner(
    status: ImageryViewportStatus,
    onOpenMaps: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val strings = LocalAppStrings.current
    val language = LocalAppLanguage.current

    val message: String? = when {
        status.needsSatelliteFallbackBanner -> strings.bannerDownloadSatellite
        status.offeredMetroPack != null -> {
            val metroName = if (language == AppLanguage.PERSIAN) {
                status.offeredMetroPack.nameFa
            } else {
                status.offeredMetroPack.nameEn
            }
            strings.bannerDownloadMetroTemplate.format(metroName)
        }
        status.needsTerrainFallbackBanner -> strings.bannerDownloadTerrain
        else -> null
    }
    if (message == null) return

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
        border = BorderStroke(1.dp, AlertAmber.copy(alpha = 0.7f)),
        shadowElevation = 4.dp,
        modifier = modifier.testTag("imagery_fallback_banner")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Download,
                contentDescription = null,
                tint = AlertAmber,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            TextButton(
                onClick = onOpenMaps,
                modifier = Modifier.testTag("imagery_banner_open_maps_button")
            ) {
                Text(strings.bannerOpenMapsAction, fontWeight = FontWeight.Bold)
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = strings.carAlertDismiss,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
fun MapImageryAttributionPill(
    displayMode: MapDisplayMode,
    hasActiveImagery: Boolean,
    onClick: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    if (!hasActiveImagery) return
    val strings = LocalAppStrings.current
    val text = when (displayMode) {
        MapDisplayMode.SATELLITE -> strings.imageryAttributionSatellite
        MapDisplayMode.TERRAIN -> strings.imageryAttributionRelief
        else -> return
    }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.80f),
        modifier = modifier
            .clickable(onClick = onClick)
            .testTag("imagery_attribution_pill")
    ) {
        Text(
            text = text,
            fontSize = 10.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
        )
    }
}

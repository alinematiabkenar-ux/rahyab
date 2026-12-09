package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Landscape
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SatelliteAlt
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.packs.ImageryDownloadState
import com.example.data.packs.ImageryDownloadStatus
import com.example.data.packs.ImageryPackEntry
import com.example.data.packs.ImageryPackKind
import com.example.data.packs.InstalledImageryPack
import com.example.i18n.AppLanguage
import com.example.i18n.BilingualFormatter
import com.example.i18n.LocalAppLanguage
import com.example.i18n.LocalAppStrings
import com.example.ui.theme.AlertRed
import com.example.ui.theme.AlertSafeGreen

/**
 * M8: "Satellite & terrain" section inside the Maps screen. Lists optional offline USGS
 * satellite base, shaded relief, and high-res metro imagery packs for installed states.
 */
@Composable
fun ImageryDownloadsSection(
    catalogEntries: List<ImageryPackEntry>,
    installedPacks: List<InstalledImageryPack>,
    downloadStates: Map<String, ImageryDownloadState>,
    totalImageryBytes: Long,
    isFetchingManifest: Boolean,
    manifestError: String?,
    wifiOnlyEnabled: Boolean,
    onRefreshManifest: () -> Unit,
    onDownloadOrResume: (ImageryPackEntry) -> Unit,
    onPause: (String) -> Unit,
    onDelete: (ImageryPackEntry) -> Unit,
    modifier: Modifier = Modifier
) {
    val strings = LocalAppStrings.current
    val language = LocalAppLanguage.current
    val installedById = installedPacks.associateBy { it.entry.id }

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("imagery_downloads_section")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = strings.imagerySectionTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = strings.imagerySectionSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(
                    onClick = onRefreshManifest,
                    enabled = !isFetchingManifest,
                    modifier = Modifier
                        .height(40.dp)
                        .testTag("refresh_imagery_manifest_button")
                ) {
                    if (isFetchingManifest) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(strings.imageryCheckUpdatesButton, fontSize = 12.sp)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${strings.imageryStorageUsedLabel}: ${BilingualFormatter.formatBytes(totalImageryBytes, language)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                if (wifiOnlyEnabled) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Wifi,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = strings.imageryWifiOnlyHint,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (manifestError != null) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = manifestError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            if (catalogEntries.isEmpty()) {
                Text(
                    text = strings.imageryNoInstalledStatesHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                catalogEntries.forEach { entry ->
                    ImageryPackRowCard(
                        entry = entry,
                        installed = installedById[entry.id],
                        downloadState = downloadStates[entry.id],
                        onDownloadOrResume = { onDownloadOrResume(entry) },
                        onPause = { onPause(entry.id) },
                        onDelete = { onDelete(entry) }
                    )
                }
            }
        }
    }
}

@Composable
private fun ImageryPackRowCard(
    entry: ImageryPackEntry,
    installed: InstalledImageryPack?,
    downloadState: ImageryDownloadState?,
    onDownloadOrResume: () -> Unit,
    onPause: () -> Unit,
    onDelete: () -> Unit
) {
    val strings = LocalAppStrings.current
    val language = LocalAppLanguage.current
    val title = if (language == AppLanguage.PERSIAN) entry.nameFa else entry.nameEn
    val kindLabel = when (entry.kind) {
        ImageryPackKind.SAT_BASE -> strings.imageryKindSatBase
        ImageryPackKind.SAT_METRO -> strings.imageryKindSatMetro
        ImageryPackKind.RELIEF -> strings.imageryKindRelief
    }
    val status = downloadState?.status ?: ImageryDownloadStatus.IDLE
    val sizeBytes = installed?.file?.length() ?: entry.sizeBytes

    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = 1.dp,
            color = if (installed != null) AlertSafeGreen.copy(alpha = 0.45f) else MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("imagery_pack_card_${entry.id}")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = if (entry.kind == ImageryPackKind.RELIEF) Icons.Filled.Landscape else Icons.Filled.SatelliteAlt,
                    contentDescription = null,
                    tint = if (installed != null) AlertSafeGreen else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "$kindLabel • ${BilingualFormatter.formatBytes(sizeBytes, language)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (installed != null && status == ImageryDownloadStatus.IDLE) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = strings.statusInstalled,
                        tint = AlertSafeGreen,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            if (status == ImageryDownloadStatus.DOWNLOADING || status == ImageryDownloadStatus.PAUSED || status == ImageryDownloadStatus.VERIFYING) {
                LinearProgressIndicator(
                    progress = { (downloadState?.progress ?: 0f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (status == ImageryDownloadStatus.ERROR && !downloadState?.errorMessage.isNullOrBlank()) {
                Text(
                    text = downloadState?.errorMessage.orEmpty(),
                    style = MaterialTheme.typography.labelSmall,
                    color = AlertRed
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                when {
                    status == ImageryDownloadStatus.DOWNLOADING || status == ImageryDownloadStatus.VERIFYING -> {
                        OutlinedButton(
                            onClick = onPause,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("imagery_pause_${entry.id}")
                        ) {
                            Icon(Icons.Filled.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(strings.actionPause)
                        }
                    }
                    status == ImageryDownloadStatus.PAUSED -> {
                        Button(
                            onClick = onDownloadOrResume,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("imagery_resume_${entry.id}")
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(strings.actionResume)
                        }
                        IconButton(
                            onClick = onDelete,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(Icons.Filled.Delete, contentDescription = strings.actionDelete, tint = AlertRed)
                        }
                    }
                    installed != null -> {
                        OutlinedButton(
                            onClick = onDelete,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("imagery_delete_${entry.id}")
                        ) {
                            Icon(Icons.Filled.Delete, contentDescription = null, tint = AlertRed, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(strings.actionDelete, color = AlertRed)
                        }
                    }
                    else -> {
                        Button(
                            onClick = onDownloadOrResume,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("imagery_download_${entry.id}")
                        ) {
                            Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (status == ImageryDownloadStatus.ERROR) strings.actionRetry else strings.actionDownload)
                        }
                    }
                }
            }
        }
    }
}

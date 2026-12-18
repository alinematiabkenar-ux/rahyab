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
import androidx.compose.material.icons.automirrored.filled.AltRoute
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SystemUpdateAlt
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
import com.example.data.packs.AdvancedRoadPackEntry
import com.example.data.packs.EnhancementDownloadState
import com.example.data.packs.EnhancementDownloadStatus
import com.example.data.packs.InstalledAdvancedRoadPack
import com.example.i18n.AppLanguage
import com.example.i18n.BilingualFormatter
import com.example.i18n.LocalAppLanguage
import com.example.i18n.LocalAppStrings
import com.example.ui.theme.AlertAmber
import com.example.ui.theme.AlertRed
import com.example.ui.theme.AlertSafeGreen

@Composable
fun DownloadAdvancedRoadDataSection(
    catalogEntries: List<AdvancedRoadPackEntry>,
    installedPacks: List<InstalledAdvancedRoadPack>,
    downloadStates: Map<String, EnhancementDownloadState>,
    totalStorageBytes: Long,
    isFetchingManifest: Boolean,
    manifestError: String?,
    onRefreshManifest: () -> Unit,
    onDownloadOrResume: (AdvancedRoadPackEntry) -> Unit,
    onPause: (String) -> Unit,
    onDelete: (AdvancedRoadPackEntry) -> Unit,
    onImportLocalDb: (AdvancedRoadPackEntry) -> Unit,
    hasUpdateFor: (AdvancedRoadPackEntry) -> Boolean,
    modifier: Modifier = Modifier
) {
    val strings = LocalAppStrings.current
    val language = LocalAppLanguage.current
    val installedByRegion = installedPacks.associateBy { it.entry.regionId }

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("advanced_road_data_section")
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
                        text = strings.advRoadSectionTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = strings.advRoadSectionSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(
                    onClick = onRefreshManifest,
                    enabled = !isFetchingManifest,
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("refresh_advanced_roads_button")
                ) {
                    if (isFetchingManifest) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(strings.advRoadCheckUpdatesButton, fontSize = 12.sp)
                }
            }

            Text(
                text = "${strings.advRoadStorageUsedLabel}: ${BilingualFormatter.formatBytes(totalStorageBytes, language)}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary
            )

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

            catalogEntries.forEach { entry ->
                AdvancedRoadPackRowCard(
                    entry = entry,
                    installed = installedByRegion[entry.regionId],
                    downloadState = downloadStates[entry.id],
                    hasUpdate = hasUpdateFor(entry),
                    onDownloadOrResume = { onDownloadOrResume(entry) },
                    onPause = { onPause(entry.id) },
                    onDelete = { onDelete(entry) },
                    onImportLocalDb = { onImportLocalDb(entry) }
                )
            }
        }
    }
}

@Composable
private fun AdvancedRoadPackRowCard(
    entry: AdvancedRoadPackEntry,
    installed: InstalledAdvancedRoadPack?,
    downloadState: EnhancementDownloadState?,
    hasUpdate: Boolean,
    onDownloadOrResume: () -> Unit,
    onPause: () -> Unit,
    onDelete: () -> Unit,
    onImportLocalDb: () -> Unit
) {
    val strings = LocalAppStrings.current
    val language = LocalAppLanguage.current
    val title = if (language == AppLanguage.PERSIAN) entry.nameFa else entry.nameEn
    val coverage = if (language == AppLanguage.PERSIAN) entry.coverageSummaryFa else entry.coverageSummaryEn
    val status = downloadState?.status ?: EnhancementDownloadStatus.IDLE
    val sizeBytes = installed?.file?.length() ?: entry.sizeBytes
    val datasets = installed?.datasets?.takeIf { it.isNotEmpty() } ?: entry.datasets
    val sourcesLine = datasets.map { it.sourceAgency }.distinct().joinToString(" • ")

    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = 1.dp,
            color = when {
                hasUpdate -> AlertAmber
                installed != null -> AlertSafeGreen.copy(alpha = 0.5f)
                else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
            }
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("advanced_road_card_${entry.regionId}")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.AltRoute,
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
                    val sizeText = if (sizeBytes > 0L) BilingualFormatter.formatBytes(sizeBytes, language) else "—"
                    val verText = installed?.installedVersion?.ifBlank { null }
                        ?: entry.version.ifBlank { null }
                    val sub = listOfNotNull(sizeText, verText?.let { "${strings.advRoadVersionLabel}: $it" })
                        .joinToString(" • ")
                    Text(
                        text = sub,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (installed != null && status == EnhancementDownloadStatus.IDLE) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = strings.statusInstalled,
                        tint = if (hasUpdate) AlertAmber else AlertSafeGreen,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            if (coverage.isNotBlank()) {
                Text(
                    text = "${strings.advRoadCoverageLabel}: $coverage",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (sourcesLine.isNotBlank()) {
                Text(
                    text = "${strings.advRoadSourcesLabel}: $sourcesLine",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (installed != null) {
                val c = installed.counts
                Text(
                    text = "${strings.advRoadRecordsLabel}: ${BilingualFormatter.formatNumber(c.roadSegments, language)} segs • " +
                        "${BilingualFormatter.formatNumber(c.trafficSignals, language)} signals • " +
                        "${BilingualFormatter.formatNumber(c.highwayExits, language)} ramps",
                    style = MaterialTheme.typography.labelSmall,
                    color = AlertSafeGreen
                )
            }

            if (status == EnhancementDownloadStatus.DOWNLOADING ||
                status == EnhancementDownloadStatus.PAUSED ||
                status == EnhancementDownloadStatus.VERIFYING
            ) {
                LinearProgressIndicator(
                    progress = { (downloadState?.progress ?: 0f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
            }
            val errMsg = downloadState?.errorMessage
            if (status == EnhancementDownloadStatus.ERROR && !errMsg.isNullOrBlank()) {
                Text(
                    text = errMsg,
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
                    status == EnhancementDownloadStatus.DOWNLOADING || status == EnhancementDownloadStatus.VERIFYING -> {
                        OutlinedButton(
                            onClick = onPause,
                            modifier = Modifier.weight(1f).height(48.dp).testTag("adv_road_pause_${entry.regionId}")
                        ) {
                            Icon(Icons.Filled.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(strings.actionPause)
                        }
                    }
                    status == EnhancementDownloadStatus.PAUSED -> {
                        Button(
                            onClick = onDownloadOrResume,
                            modifier = Modifier.weight(1f).height(48.dp).testTag("adv_road_resume_${entry.regionId}")
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(strings.actionResume)
                        }
                    }
                    hasUpdate -> {
                        Button(
                            onClick = onDownloadOrResume,
                            modifier = Modifier.weight(1f).height(48.dp).testTag("adv_road_update_${entry.regionId}")
                        ) {
                            Icon(Icons.Filled.SystemUpdateAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(strings.actionUpdate)
                        }
                    }
                    installed != null -> {
                        OutlinedButton(
                            onClick = onDelete,
                            modifier = Modifier.weight(1f).height(48.dp).testTag("adv_road_delete_${entry.regionId}")
                        ) {
                            Icon(Icons.Filled.Delete, contentDescription = null, tint = AlertRed, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(strings.actionDelete, color = AlertRed)
                        }
                    }
                    entry.hasVerifiedManifestEntry -> {
                        Button(
                            onClick = onDownloadOrResume,
                            modifier = Modifier.weight(1f).height(48.dp).testTag("adv_road_download_${entry.regionId}")
                        ) {
                            Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (status == EnhancementDownloadStatus.ERROR) strings.actionRetry else strings.actionDownload)
                        }
                    }
                    else -> {
                        Button(
                            onClick = onDownloadOrResume,
                            modifier = Modifier.weight(1f).height(48.dp).testTag("adv_road_download_${entry.regionId}")
                        ) {
                            Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(strings.actionDownload)
                        }
                    }
                }

                OutlinedButton(
                    onClick = onImportLocalDb,
                    modifier = Modifier.height(48.dp).testTag("adv_road_import_${entry.regionId}")
                ) {
                    Icon(Icons.Filled.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(strings.advRoadImportDbButton, fontSize = 12.sp)
                }

                if (installed != null && (hasUpdate || status == EnhancementDownloadStatus.PAUSED)) {
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier.size(48.dp).testTag("adv_road_delete_icon_${entry.regionId}")
                    ) {
                        Icon(Icons.Filled.Delete, contentDescription = strings.actionDelete, tint = AlertRed)
                    }
                }
            }
        }
    }
}

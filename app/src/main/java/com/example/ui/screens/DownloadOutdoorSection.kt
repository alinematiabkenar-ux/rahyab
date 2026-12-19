package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Forest
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.packs.InstalledOutdoorPack
import com.example.data.packs.OutdoorPackCatalogEntry
import com.example.i18n.AppLanguage
import com.example.i18n.BilingualFormatter
import com.example.i18n.LocalAppLanguage
import com.example.i18n.LocalAppStrings

/**
 * Separate Outdoor & Forest (Pilot) category inside DownloadMapsScreen.
 * Clearly shows sample-zone scope (NOT statewide), preview size, expiry date, offline attribution,
 * advisory-only disclaimer, OFF-by-default toggle, import/update, and remove actions.
 */
@Composable
fun DownloadOutdoorSection(
    catalogEntries: List<OutdoorPackCatalogEntry>,
    installedPacks: Map<String, InstalledOutdoorPack>,
    busyPackId: String?,
    overlayEnabled: Boolean,
    lastError: String?,
    onToggleOverlay: (Boolean) -> Unit,
    onImportLocalDb: (String) -> Unit,
    onDeletePack: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val str = LocalAppStrings.current
    val lang = LocalAppLanguage.current
    var showAttributionFor by remember { mutableStateOf<InstalledOutdoorPack?>(null) }
    var confirmDeletePackId by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp)
            .testTag("outdoor_pilot_section"),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Forest,
                contentDescription = str.outdoorSectionTitle,
                tint = MaterialTheme.colorScheme.primary
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = str.outdoorSectionTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = str.outdoorSectionSubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Advisory offline snapshot disclaimer
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = str.outdoorAdvisoryDisclaimer,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
        }

        if (!lastError.isNullOrBlank()) {
            Text(
                text = lastError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("outdoor_error_text")
            )
        }

        catalogEntries.forEach { entry ->
            val installed = installedPacks[entry.packId]
            val isBusy = busyPackId == entry.packId
            val isExpired = installed?.isExpired() == true

            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("outdoor_pack_card_${entry.packId}")
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (lang == AppLanguage.PERSIAN) entry.titleFa else entry.titleEn,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (lang == AppLanguage.PERSIAN) entry.sampleNoteFa else entry.sampleNoteEn,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer
                        ) {
                            Text(
                                text = str.outdoorSampleBadge,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    val sizeLabel = BilingualFormatter.formatBytes(
                        installed?.sizeBytes ?: entry.previewSizeBytes,
                        lang
                    )
                    Text(
                        text = "${str.outdoorPreviewSizeLabel}: $sizeLabel",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (installed != null) {
                        val expiryDate = installed.expiresAtUtc.take(10)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "${str.outdoorExpiryLabel}: $expiryDate (${installed.featureCount} ${str.advRoadRecordsLabel})",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isExpired) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (isExpired) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = MaterialTheme.colorScheme.errorContainer
                                ) {
                                    Text(
                                        text = str.outdoorExpiredBadge,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                            }
                        }

                        // OFF by default map overlay toggle
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = str.outdoorOverlayToggleLabel,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Switch(
                                checked = overlayEnabled,
                                onCheckedChange = onToggleOverlay,
                                modifier = Modifier.testTag("outdoor_overlay_toggle")
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = { onImportLocalDb(entry.packId) },
                            enabled = !isBusy,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("outdoor_import_button_${entry.packId}")
                        ) {
                            Icon(Icons.Default.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (installed != null) str.outdoorUpdateButton else str.outdoorImportButton)
                        }
                        if (installed != null) {
                            OutlinedButton(
                                onClick = { showAttributionFor = installed },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("outdoor_sources_button_${entry.packId}")
                            ) {
                                Icon(Icons.Default.Info, contentDescription = str.outdoorAttributionLabel, modifier = Modifier.size(18.dp))
                            }
                            IconButton(
                                onClick = { confirmDeletePackId = entry.packId },
                                modifier = Modifier.testTag("outdoor_delete_button_${entry.packId}")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = str.outdoorRemoveButton,
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    showAttributionFor?.let { pack ->
        AlertDialog(
            onDismissRequest = { showAttributionFor = null },
            title = { Text(str.outdoorAttributionLabel) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = if (lang == AppLanguage.PERSIAN) pack.sampleLabelFa else pack.sampleLabelEn,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (lang == AppLanguage.PERSIAN) pack.disclaimerFa else pack.disclaimerEn,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(Modifier.height(4.dp))
                    pack.includedSources().forEach { src ->
                        Text(
                            text = "• ${src.agency} — ${src.layerName} (${src.sourceDate}): ${src.recordsAccepted} records",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { showAttributionFor = null },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(str.outdoorCloseButton)
                }
            }
        )
    }

    confirmDeletePackId?.let { packId ->
        AlertDialog(
            onDismissRequest = { confirmDeletePackId = null },
            title = { Text(str.outdoorRemoveButton) },
            text = { Text(str.outdoorRemoveConfirmMessage) },
            confirmButton = {
                Button(
                    onClick = {
                        onDeletePack(packId)
                        confirmDeletePackId = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("outdoor_delete_confirm_button")
                ) {
                    Text(str.outdoorRemoveButton)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmDeletePackId = null },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(str.cancel)
                }
            }
        )
    }
}

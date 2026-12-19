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
import androidx.compose.material.icons.filled.Apartment
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Terrain
import androidx.compose.material.icons.filled.UploadFile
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
import com.example.data.packs.DetailPackCatalogEntry
import com.example.data.packs.InstalledBuildingsPack
import com.example.data.packs.InstalledTopoPack
import com.example.i18n.AppLanguage
import com.example.i18n.BilingualFormatter
import com.example.i18n.LocalAppLanguage
import com.example.i18n.LocalAppStrings

/**
 * Two independent optional offline detail sections inside DownloadMapsScreen (TASK 06):
 * 1. Topography Contours (Pilot) — OFF by default; honest note: no 3D terrain mesh, avoids double hillshade.
 * 2. Building Detail (Pilot) — OFF by default; honest height provenance (measured vs floor-estimated vs missing).
 */
@Composable
fun DownloadTopoBuildingsSection(
    topoEntry: DetailPackCatalogEntry,
    buildingsEntry: DetailPackCatalogEntry,
    installedTopo: InstalledTopoPack?,
    installedBuildings: InstalledBuildingsPack?,
    busyPackId: String?,
    topoEnabled: Boolean,
    buildingsEnabled: Boolean,
    topoError: String?,
    buildingsError: String?,
    onToggleTopo: (Boolean) -> Unit,
    onToggleBuildings: (Boolean) -> Unit,
    onImportTopo: () -> Unit,
    onImportBuildings: () -> Unit,
    onDeleteTopo: () -> Unit,
    onDeleteBuildings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val str = LocalAppStrings.current
    val lang = LocalAppLanguage.current
    var showTopoInfo by remember { mutableStateOf(false) }
    var showBuildingsInfo by remember { mutableStateOf(false) }
    var confirmDeleteKind by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp)
            .testTag("topo_buildings_pilot_section"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Card 1: Optional Topography Contours
        DetailPilotCard(
            cardTag = "topo_pilot_card",
            toggleTag = "topo_detail_toggle",
            importTag = "topo_import_button",
            sourcesTag = "topo_sources_button",
            deleteTag = "topo_delete_button",
            errorTag = "topo_error_text",
            icon = Icons.Default.Terrain,
            sectionTitle = str.topoSectionTitle,
            sectionSubtitle = str.topoSectionSubtitle,
            entry = topoEntry,
            installedSizeBytes = installedTopo?.sizeBytes,
            statsLine = installedTopo?.let { "${it.contourCount} ${str.topoContoursLabel} (${it.indexContourCount} index • ${it.verticalDatum})" },
            toggleLabel = str.topoToggleLabel,
            toggleEnabled = topoEnabled,
            isInstalled = installedTopo != null,
            isBusy = busyPackId == topoEntry.packId,
            errorText = topoError,
            lang = lang,
            onToggle = onToggleTopo,
            onImport = onImportTopo,
            onShowInfo = { showTopoInfo = true },
            onRequestDelete = { confirmDeleteKind = "topo" }
        )

        // Card 2: Optional Building Detail
        DetailPilotCard(
            cardTag = "buildings_pilot_card",
            toggleTag = "buildings_detail_toggle",
            importTag = "buildings_import_button",
            sourcesTag = "buildings_sources_button",
            deleteTag = "buildings_delete_button",
            errorTag = "buildings_error_text",
            icon = Icons.Default.Apartment,
            sectionTitle = str.buildingsSectionTitle,
            sectionSubtitle = str.buildingsSectionSubtitle,
            entry = buildingsEntry,
            installedSizeBytes = installedBuildings?.sizeBytes,
            statsLine = installedBuildings?.let {
                "${it.buildingCount} (${str.buildingsMeasuredLabel}: ${it.measuredCount}, ${str.buildingsEstimatedLabel}: ${it.estimatedCount}, ${str.buildingsMissingLabel}: ${it.missingCount})"
            },
            toggleLabel = str.buildingsToggleLabel,
            toggleEnabled = buildingsEnabled,
            isInstalled = installedBuildings != null,
            isBusy = busyPackId == buildingsEntry.packId,
            errorText = buildingsError,
            lang = lang,
            onToggle = onToggleBuildings,
            onImport = onImportBuildings,
            onShowInfo = { showBuildingsInfo = true },
            onRequestDelete = { confirmDeleteKind = "buildings" }
        )
    }

    if (showTopoInfo && installedTopo != null) {
        AlertDialog(
            onDismissRequest = { showTopoInfo = false },
            title = { Text(str.outdoorAttributionLabel) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(if (lang == AppLanguage.PERSIAN) installedTopo.disclaimerFa else installedTopo.disclaimerEn, style = MaterialTheme.typography.bodySmall)
                    installedTopo.sources.forEach { src ->
                        Text("• ${src.agency} (${src.verticalDatum}, ${src.nativeUnits}, ${src.sourceDate}): ${src.recordsAccepted}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (installedTopo.validationSamples.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text("EPQS cross-check (${installedTopo.validationSamples.size} pts):", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                        installedTopo.validationSamples.forEach { v ->
                            Text("• ${v.label}: EPQS ${"%.1f".format(v.epqsElevFt)} ft vs contour ${v.nearestContourFt?.let { "%.0f".format(it) } ?: "—"} ft", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showTopoInfo = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(str.outdoorCloseButton) } }
        )
    }

    if (showBuildingsInfo && installedBuildings != null) {
        AlertDialog(
            onDismissRequest = { showBuildingsInfo = false },
            title = { Text(str.outdoorAttributionLabel) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(if (lang == AppLanguage.PERSIAN) installedBuildings.disclaimerFa else installedBuildings.disclaimerEn, style = MaterialTheme.typography.bodySmall)
                    installedBuildings.sources.forEach { src ->
                        Text("• ${src.provider} (${src.releaseVersion}, ${src.license}): ${src.recordsAccepted}", style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showBuildingsInfo = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(str.outdoorCloseButton) } }
        )
    }

    confirmDeleteKind?.let { kind ->
        AlertDialog(
            onDismissRequest = { confirmDeleteKind = null },
            title = { Text(str.outdoorRemoveButton) },
            text = { Text(if (kind == "topo") str.topoRemoveConfirmMessage else str.buildingsRemoveConfirmMessage) },
            confirmButton = {
                Button(
                    onClick = {
                        if (kind == "topo") onDeleteTopo() else onDeleteBuildings()
                        confirmDeleteKind = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.heightIn(min = 48.dp).testTag("detail_delete_confirm_button")
                ) { Text(str.outdoorRemoveButton) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteKind = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text(str.cancel) }
            }
        )
    }
}

@Composable
private fun DetailPilotCard(
    cardTag: String,
    toggleTag: String,
    importTag: String,
    sourcesTag: String,
    deleteTag: String,
    errorTag: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    sectionTitle: String,
    sectionSubtitle: String,
    entry: DetailPackCatalogEntry,
    installedSizeBytes: Long?,
    statsLine: String?,
    toggleLabel: String,
    toggleEnabled: Boolean,
    isInstalled: Boolean,
    isBusy: Boolean,
    errorText: String?,
    lang: AppLanguage,
    onToggle: (Boolean) -> Unit,
    onImport: () -> Unit,
    onShowInfo: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val str = LocalAppStrings.current
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth().testTag(cardTag)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(imageVector = icon, contentDescription = sectionTitle, tint = MaterialTheme.colorScheme.primary)
                Column(modifier = Modifier.weight(1f)) {
                    Text(sectionTitle, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                    Text(sectionSubtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Surface(shape = RoundedCornerShape(8.dp), color = MaterialTheme.colorScheme.tertiaryContainer) {
                    Text(str.outdoorSampleBadge, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onTertiaryContainer, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                }
            }
            Text(if (lang == AppLanguage.PERSIAN) entry.sampleNoteFa else entry.sampleNoteEn, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            val sizeLabel = BilingualFormatter.formatBytes(installedSizeBytes ?: entry.previewSizeBytes, lang)
            Text("${str.outdoorPreviewSizeLabel}: $sizeLabel", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!statsLine.isNullOrBlank()) {
                Text(statsLine, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!errorText.isNullOrBlank()) {
                Text(errorText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag(errorTag))
            }
            if (isInstalled) {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(toggleLabel, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                    Switch(checked = toggleEnabled, onCheckedChange = onToggle, modifier = Modifier.testTag(toggleTag))
                }
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onImport, enabled = !isBusy, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag(importTag)) {
                    Icon(Icons.Default.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (isInstalled) str.outdoorUpdateButton else str.outdoorImportButton)
                }
                if (isInstalled) {
                    OutlinedButton(onClick = onShowInfo, modifier = Modifier.heightIn(min = 48.dp).testTag(sourcesTag)) {
                        Icon(Icons.Default.Info, contentDescription = str.outdoorAttributionLabel, modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onRequestDelete, modifier = Modifier.testTag(deleteTag)) {
                        Icon(Icons.Default.Delete, contentDescription = str.outdoorRemoveButton, tint = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

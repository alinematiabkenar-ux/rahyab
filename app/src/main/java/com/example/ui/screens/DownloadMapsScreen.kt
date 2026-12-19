package com.example.ui.screens

import android.provider.OpenableColumns
import com.example.ui.deleteOutdoorPack
import com.example.ui.importLocalOutdoorPack
import com.example.ui.setOutdoorOverlayEnabled
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.SystemUpdateAlt
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.local.PackInstallStatus
import com.example.data.packs.StatePackUiItem
import com.example.i18n.AppLanguage
import com.example.i18n.BilingualFormatter
import com.example.i18n.LocalAppLanguage
import com.example.i18n.LocalAppStrings
import com.example.ui.RahYabViewModel
import com.example.ui.deleteBuildingsPack
import com.example.ui.deleteTopoPack
import com.example.ui.importLocalBuildingsPack
import com.example.ui.importLocalTopoPack
import com.example.ui.setBuildingsDetailEnabled
import com.example.ui.setTopoDetailEnabled
import com.example.ui.theme.AlertAmber
import com.example.ui.theme.AlertRed
import com.example.ui.theme.AlertSafeGreen

@Composable
fun DownloadMapsScreen(
    viewModel: RahYabViewModel,
    modifier: Modifier = Modifier
) {
    val strings = LocalAppStrings.current
    val language = LocalAppLanguage.current
    val context = LocalContext.current

    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val statePacks by viewModel.statePacks.collectAsStateWithLifecycle()
    val isFetchingManifest by viewModel.isFetchingManifest.collectAsStateWithLifecycle()
    val manifestError by viewModel.manifestError.collectAsStateWithLifecycle()
    val lowStorageStateCode by viewModel.lowStoragePromptStateCode.collectAsStateWithLifecycle()
    val mismatchedBuilds by viewModel.mismatchedBuildVersions.collectAsStateWithLifecycle()
    val packsTick by viewModel.packsChangedTick.collectAsStateWithLifecycle()
    val indexingStatus by viewModel.indexingStatusMessage.collectAsStateWithLifecycle()
    val installedImagery by viewModel.installedImageryPacks.collectAsStateWithLifecycle()
    val imageryDownloads by viewModel.imageryDownloadStates.collectAsStateWithLifecycle()
    val imageryTotalBytes by viewModel.imageryTotalStorageBytes.collectAsStateWithLifecycle()
    val isFetchingImagery by viewModel.isFetchingImageryManifest.collectAsStateWithLifecycle()
    val imageryError by viewModel.imageryManifestError.collectAsStateWithLifecycle()
    val imageryTick by viewModel.imageryChangedTick.collectAsStateWithLifecycle()
    val imageryCatalog = remember(statePacks, imageryTick, settings.githubOwner, settings.githubRepo) {
        viewModel.getImageryCatalog()
    }
    val installedEnhancements by viewModel.installedEnhancementPacks.collectAsStateWithLifecycle()
    val enhancementDownloads by viewModel.enhancementDownloadStates.collectAsStateWithLifecycle()
    val enhancementStorageBytes by viewModel.enhancementStorageBytes.collectAsStateWithLifecycle()
    val isFetchingEnhancements by viewModel.isFetchingEnhancements.collectAsStateWithLifecycle()
    val enhancementError by viewModel.enhancementManifestError.collectAsStateWithLifecycle()
    val enhancementsTick by viewModel.enhancementsChangedTick.collectAsStateWithLifecycle()
    val enhancementCatalog = remember(enhancementsTick, settings.githubOwner, settings.githubRepo) {
        viewModel.getAdvancedRoadCatalog()
    }

    var filterText by remember { mutableStateOf("") }
    var showInstalledOnly by remember { mutableStateOf(false) }
    var deleteConfirmStateCode by remember { mutableStateOf<String?>(null) }
    var pendingImportStateCode by remember { mutableStateOf<String?>(null) }
    var pendingEnhancementImportRegion by remember { mutableStateOf<String?>(null) }
    val installedOutdoorPacks by viewModel.installedOutdoorPacks.collectAsStateWithLifecycle()
    val outdoorBusyPackId by viewModel.outdoorBusyPackId.collectAsStateWithLifecycle()
    val outdoorLastError by viewModel.outdoorLastError.collectAsStateWithLifecycle()
    var pendingOutdoorImportPackId by remember { mutableStateOf<String?>(null) }
    val installedTopoPack by viewModel.installedTopoPack.collectAsStateWithLifecycle()
    val installedBuildingsPack by viewModel.installedBuildingsPack.collectAsStateWithLifecycle()
    val topoBuildingsBusyPackId by viewModel.topoBuildingsBusyPackId.collectAsStateWithLifecycle()
    val topoLastError by viewModel.topoLastError.collectAsStateWithLifecycle()
    val buildingsLastError by viewModel.buildingsLastError.collectAsStateWithLifecycle()

    val (usedBytes, availableBytes) = remember(packsTick, statePacks) {
        viewModel.getStorageStats()
    }
    val effectiveUrl = settings.effectivePackBaseUrl
    val outdatedCount = remember(statePacks) {
        statePacks.count { it.status == PackInstallStatus.UPDATE_AVAILABLE }
    }

    // Zero-permission Android Storage Access Framework document picker for local pack import
    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val stateCode = pendingImportStateCode
        if (uri != null && stateCode != null) {
            val displayName = context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
            viewModel.importLocalPackFile(stateCode, uri, displayName)
        }
        pendingImportStateCode = null
    }

    val enhancementImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val reg = pendingEnhancementImportRegion
        if (uri != null && reg != null) {
            viewModel.importLocalAdvancedRoadPack(reg, uri)
        }
        pendingEnhancementImportRegion = null
    }
    val outdoorImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val packId = pendingOutdoorImportPackId
        if (uri != null && packId != null) {
            viewModel.importLocalOutdoorPack(uri, packId)
        }
        pendingOutdoorImportPackId = null
    }
    val topoImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importLocalTopoPack(uri)
    }
    val buildingsImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importLocalBuildingsPack(uri)
    }

    // Group regional sub-packs under their parent state (CA, TX, FL, NY) when available or installed
    val regionalByParent = remember(statePacks) {
        statePacks.filter { it.parentStateCode != null }
            .groupBy { it.parentStateCode!! }
    }

    val filteredTopLevelStates = remember(statePacks, filterText, showInstalledOnly, regionalByParent) {
        val q = filterText.trim().lowercase()
        statePacks
            .filter { it.parentStateCode == null }
            .filter { pack ->
                val regions = regionalByParent[pack.stateCode].orEmpty()
                val anyRegionInstalled = regions.any {
                    it.status == PackInstallStatus.INSTALLED ||
                        it.status == PackInstallStatus.UPDATE_AVAILABLE ||
                        it.status == PackInstallStatus.CORRUPTED
                }
                val matchesFilter = if (showInstalledOnly) {
                    pack.status == PackInstallStatus.INSTALLED ||
                        pack.status == PackInstallStatus.UPDATE_AVAILABLE ||
                        pack.status == PackInstallStatus.CORRUPTED ||
                        anyRegionInstalled
                } else true

                val matchesText = q.isEmpty() ||
                    pack.nameEn.lowercase().contains(q) ||
                    pack.nameFa.contains(q) ||
                    pack.abbr.lowercase().contains(q) ||
                    regions.any {
                        it.nameEn.lowercase().contains(q) || it.nameFa.contains(q)
                    }

                matchesFilter && matchesText
            }
            .sortedWith(
                // Pin current GPS state at the very top, then sort all 50 states + D.C. alphabetically
                compareByDescending<StatePackUiItem> { it.isCurrentLocationState }
                    .thenBy { it.nameEn }
            )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .statusBarsPadding()
    ) {
        // Header & Storage Overview
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            indexingStatus?.let { note ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("places_indexing_progress_banner")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        LinearProgressIndicator(
                            modifier = Modifier
                                .width(48.dp)
                                .height(4.dp)
                        )
                        Text(
                            text = note,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = strings.mapsScreenTitle,
                    style = MaterialTheme.typography.headlineMedium,
                    modifier = Modifier.weight(1f)
                )
                if (outdatedCount > 0 && effectiveUrl.isNotBlank()) {
                    Button(
                        onClick = { viewModel.updateAllOutdatedPacks() },
                        modifier = Modifier
                            .height(40.dp)
                            .testTag("update_all_packs_button")
                    ) {
                        Icon(Icons.Filled.SystemUpdateAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("${strings.updateAllButton} ($outdatedCount)", fontSize = 12.sp)
                    }
                    Spacer(Modifier.width(4.dp))
                }
                IconButton(
                    onClick = { viewModel.refreshManifest() },
                    enabled = !isFetchingManifest && effectiveUrl.isNotBlank(),
                    modifier = Modifier.testTag("refresh_manifest_button")
                ) {
                    if (isFetchingManifest) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Filled.Refresh, contentDescription = strings.refreshManifest)
                    }
                }
            }

            // Storage Meter Card
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Storage,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(28.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "${strings.storageUsedLabel}: ${BilingualFormatter.formatBytes(usedBytes, language)}",
                            style = MaterialTheme.typography.titleSmall
                        )
                        Text(
                            text = "${strings.storageAvailableLabel}: ${BilingualFormatter.formatBytes(availableBytes, language)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Build Version Mismatch Warning (Phase 4)
            if (mismatchedBuilds.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = AlertAmber.copy(alpha = 0.18f),
                    border = BorderStroke(1.dp, AlertAmber),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("build_mismatch_banner")
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(Icons.Filled.Warning, contentDescription = null, tint = AlertAmber)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = strings.buildMismatchTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "${strings.buildMismatchBody} (${mismatchedBuilds.joinToString(", ")})",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }

            if (effectiveUrl.isBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = strings.manifestUnconfiguredHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            } else if (manifestError != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = manifestError!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            // Search & Filter Row
            OutlinedTextField(
                value = filterText,
                onValueChange = { filterText = it },
                placeholder = { Text(strings.filterStatesHint) },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("filter_states_input")
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = !showInstalledOnly,
                    onClick = { showInstalledOnly = false },
                    label = { Text(strings.filterAll) }
                )
                FilterChip(
                    selected = showInstalledOnly,
                    onClick = { showInstalledOnly = true },
                    label = {
                        val count = statePacks.count {
                            it.status == PackInstallStatus.INSTALLED || it.status == PackInstallStatus.UPDATE_AVAILABLE
                        }
                        Text("${strings.filterInstalled} (${BilingualFormatter.formatNumber(count, language)})")
                    }
                )
            }
        }

        // All 50 States + Washington, D.C. List (with regional sub-packs grouped under CA, TX, FL, NY)
        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (filterText.isBlank()) {
                item(key = "imagery_downloads_section") {
                    ImageryDownloadsSection(
                        catalogEntries = imageryCatalog,
                        installedPacks = installedImagery,
                        downloadStates = imageryDownloads,
                        totalImageryBytes = imageryTotalBytes,
                        isFetchingManifest = isFetchingImagery,
                        manifestError = imageryError,
                        wifiOnlyEnabled = settings.wifiOnlyLargeDownloads,
                        onRefreshManifest = { viewModel.refreshImageryManifest() },
                        onDownloadOrResume = { viewModel.downloadImageryPack(it) },
                        onPause = { viewModel.pauseImageryDownload(it) },
                        onDelete = { viewModel.deleteImageryPack(it) }
                    )
                }
                item(key = "advanced_road_data_section") {
                    DownloadAdvancedRoadDataSection(
                        catalogEntries = enhancementCatalog,
                        installedPacks = installedEnhancements,
                        downloadStates = enhancementDownloads,
                        totalStorageBytes = enhancementStorageBytes,
                        isFetchingManifest = isFetchingEnhancements,
                        manifestError = enhancementError,
                        onRefreshManifest = { viewModel.refreshAdvancedRoadManifest() },
                        onDownloadOrResume = { viewModel.downloadAdvancedRoadPack(it) },
                        onPause = { viewModel.pauseAdvancedRoadDownload(it) },
                        onDelete = { viewModel.deleteAdvancedRoadPack(it) },
                        onImportLocalDb = { entry ->
                            pendingEnhancementImportRegion = entry.regionId
                            enhancementImportLauncher.launch(arrayOf("*/*"))
                        },
                        hasUpdateFor = { viewModel.hasAdvancedRoadUpdate(it) }
                    )
                }
                item(key = "outdoor_pilot_section") {
                    com.example.ui.screens.DownloadOutdoorSection(
                        catalogEntries = viewModel.outdoorCatalogEntries,
                        installedPacks = installedOutdoorPacks,
                        busyPackId = outdoorBusyPackId,
                        overlayEnabled = settings.outdoorOverlayEnabled,
                        lastError = outdoorLastError,
                        onToggleOverlay = { viewModel.setOutdoorOverlayEnabled(it) },
                        onImportLocalDb = { packId ->
                            pendingOutdoorImportPackId = packId
                            outdoorImportLauncher.launch(arrayOf("*/*"))
                        },
                        onDeletePack = { packId -> viewModel.deleteOutdoorPack(packId) }
                    )
                }
                item(key = "topo_buildings_pilot_section") {
                    com.example.ui.screens.DownloadTopoBuildingsSection(
                        topoEntry = viewModel.topoCatalogEntry,
                        buildingsEntry = viewModel.buildingsCatalogEntry,
                        installedTopo = installedTopoPack,
                        installedBuildings = installedBuildingsPack,
                        busyPackId = topoBuildingsBusyPackId,
                        topoEnabled = settings.topoDetailEnabled,
                        buildingsEnabled = settings.buildingsDetailEnabled,
                        topoError = topoLastError,
                        buildingsError = buildingsLastError,
                        onToggleTopo = { viewModel.setTopoDetailEnabled(it) },
                        onToggleBuildings = { viewModel.setBuildingsDetailEnabled(it) },
                        onImportTopo = { topoImportLauncher.launch(arrayOf("*/*")) },
                        onImportBuildings = { buildingsImportLauncher.launch(arrayOf("*/*")) },
                        onDeleteTopo = { viewModel.deleteTopoPack() },
                        onDeleteBuildings = { viewModel.deleteBuildingsPack() }
                    )
                }
            }
            items(filteredTopLevelStates, key = { it.stateCode }) { pack ->
                val childRegions = regionalByParent[pack.stateCode].orEmpty()
                val showRegionalSplit = childRegions.any {
                    it.hasManifestEntry || it.status != PackInstallStatus.NOT_DOWNLOADED
                }

                if (showRegionalSplit && !pack.hasManifestEntry && pack.status == PackInstallStatus.NOT_DOWNLOADED) {
                    // Render parent state header with its regional packs directly underneath
                    RegionalStateGroupCard(
                        parentState = pack,
                        regions = childRegions,
                        canDownloadOnline = effectiveUrl.isNotBlank(),
                        onDownloadOrResume = { viewModel.requestDownloadStatePack(it) },
                        onPause = { viewModel.pauseStatePackDownload(it) },
                        onDelete = { deleteConfirmStateCode = it },
                        onImportLocal = { regionCode ->
                            pendingImportStateCode = regionCode
                            importLauncher.launch(arrayOf("*/*"))
                        }
                    )
                } else {
                    StatePackCard(
                        pack = pack,
                        canDownloadOnline = effectiveUrl.isNotBlank() && pack.hasManifestEntry,
                        onDownloadOrResume = { viewModel.requestDownloadStatePack(pack.stateCode) },
                        onPause = { viewModel.pauseStatePackDownload(pack.stateCode) },
                        onDelete = { deleteConfirmStateCode = pack.stateCode },
                        onImportLocal = {
                            pendingImportStateCode = pack.stateCode
                            importLauncher.launch(arrayOf("*/*"))
                        }
                    )
                }
            }
        }
    }

    // Low Storage Warning Dialog
    if (lowStorageStateCode != null) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissLowStoragePrompt() },
            title = { Text(strings.lowStorageTitle) },
            text = { Text(strings.lowStorageBody) },
            confirmButton = {
                Button(onClick = { viewModel.confirmLowStorageDownload() }) {
                    Text(strings.proceedAnyway)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissLowStoragePrompt() }) {
                    Text(strings.cancel)
                }
            }
        )
    }

    // Delete Confirmation Dialog
    if (deleteConfirmStateCode != null) {
        val code = deleteConfirmStateCode!!
        AlertDialog(
            onDismissRequest = { deleteConfirmStateCode = null },
            title = { Text(strings.confirmDeleteTitle) },
            text = { Text(strings.confirmDeleteBody) },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteStatePack(code)
                        deleteConfirmStateCode = null
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AlertRed)
                ) {
                    Text(strings.actionDelete)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirmStateCode = null }) {
                    Text(strings.cancel)
                }
            }
        )
    }
}

@Composable
private fun RegionalStateGroupCard(
    parentState: StatePackUiItem,
    regions: List<StatePackUiItem>,
    canDownloadOnline: Boolean,
    onDownloadOrResume: (String) -> Unit,
    onPause: (String) -> Unit,
    onDelete: (String) -> Unit,
    onImportLocal: (String) -> Unit
) {
    val strings = LocalAppStrings.current
    val language = LocalAppLanguage.current
    val parentName = if (language == AppLanguage.PERSIAN) "${parentState.nameFa} (${parentState.abbr})" else "${parentState.nameEn} (${parentState.abbr})"

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("regional_group_${parentState.stateCode}")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(parentName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                if (parentState.isCurrentLocationState) {
                    CurrentLocationBadge()
                }
            }
            Text(
                text = strings.regionalPacksHint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            regions.forEach { region ->
                StatePackCard(
                    pack = region,
                    canDownloadOnline = canDownloadOnline && region.hasManifestEntry,
                    onDownloadOrResume = { onDownloadOrResume(region.stateCode) },
                    onPause = { onPause(region.stateCode) },
                    onDelete = { onDelete(region.stateCode) },
                    onImportLocal = { onImportLocal(region.stateCode) }
                )
            }
        }
    }
}

@Composable
private fun CurrentLocationBadge() {
    val strings = LocalAppStrings.current
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.primaryContainer
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.MyLocation,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(12.dp)
            )
            Text(
                text = strings.currentStateBadge,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}

@Composable
private fun StatePackCard(
    pack: StatePackUiItem,
    canDownloadOnline: Boolean,
    onDownloadOrResume: () -> Unit,
    onPause: () -> Unit,
    onDelete: () -> Unit,
    onImportLocal: () -> Unit
) {
    val strings = LocalAppStrings.current
    val language = LocalAppLanguage.current
    val stateName = if (language == AppLanguage.PERSIAN) "${pack.nameFa} (${pack.abbr})" else "${pack.nameEn} (${pack.abbr})"

    val statusText = when (pack.status) {
        PackInstallStatus.NOT_DOWNLOADED -> strings.statusNotDownloaded
        PackInstallStatus.QUEUED -> strings.statusQueued
        PackInstallStatus.DOWNLOADING -> "${strings.statusDownloading} (${BilingualFormatter.formatNumber((pack.progress * 100).toInt(), language)}%)"
        PackInstallStatus.PAUSED -> strings.statusPaused
        PackInstallStatus.VERIFYING -> strings.statusVerifying
        PackInstallStatus.INSTALLED -> "${strings.statusInstalled}${if (pack.installedVersion.isNotBlank()) " • v${pack.installedVersion}" else ""}"
        PackInstallStatus.UPDATE_AVAILABLE -> "${strings.statusUpdateAvailable} (v${pack.availableVersion})"
        PackInstallStatus.CORRUPTED -> pack.errorMessage ?: strings.statusCorrupted
    }

    val statusColor = when (pack.status) {
        PackInstallStatus.INSTALLED -> AlertSafeGreen
        PackInstallStatus.UPDATE_AVAILABLE -> AlertAmber
        PackInstallStatus.CORRUPTED -> AlertRed
        PackInstallStatus.QUEUED, PackInstallStatus.DOWNLOADING, PackInstallStatus.VERIFYING -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            width = if (pack.isCurrentLocationState) 1.5.dp else 1.dp,
            color = when {
                pack.isCurrentLocationState -> MaterialTheme.colorScheme.primary
                pack.status == PackInstallStatus.INSTALLED -> AlertSafeGreen.copy(alpha = 0.5f)
                else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
            }
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("state_pack_card_${pack.stateCode}")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(stateName, style = MaterialTheme.typography.titleMedium)
                        if (pack.isCurrentLocationState) {
                            CurrentLocationBadge()
                        }
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = statusColor,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Column(horizontalAlignment = Alignment.End) {
                    val displaySizeBytes = if (pack.status == PackInstallStatus.UPDATE_AVAILABLE && pack.smartUpdateDownloadBytes > 0L) {
                        pack.smartUpdateDownloadBytes
                    } else {
                        pack.totalSizeBytes
                    }
                    if (displaySizeBytes > 0L) {
                        Text(
                            text = BilingualFormatter.formatBytes(displaySizeBytes, language),
                            style = MaterialTheme.typography.labelLarge,
                            color = if (pack.status == PackInstallStatus.UPDATE_AVAILABLE) AlertAmber else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (pack.installedBytesOnDisk > 0L && pack.installedBytesOnDisk != displaySizeBytes) {
                        Text(
                            text = BilingualFormatter.formatBytes(pack.installedBytesOnDisk, language),
                            style = MaterialTheme.typography.labelSmall,
                            color = AlertSafeGreen
                        )
                    }
                }
            }

            // Clear per-region offline readiness & 3-component usability (Map, Routing, Search)
            if (pack.status != PackInstallStatus.NOT_DOWNLOADED) {
                val readinessLabel = when { pack.routingSelfTestFailed -> strings.packRoutingTestFailedBadge; pack.isOfflineReady -> strings.packOfflineReadyBadge; else -> strings.packIncompleteBadge }
                val readinessColor = when { pack.routingSelfTestFailed -> AlertRed; pack.isOfflineReady -> AlertSafeGreen; else -> AlertAmber }
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = readinessColor.copy(alpha = 0.16f),
                    modifier = Modifier.testTag("pack_readiness_${pack.stateCode}")
                ) {
                    Text(
                        text = readinessLabel,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = readinessColor,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilePillBadge(strings.packComponentMap, pack.hasPmtiles)
                FilePillBadge(strings.packComponentRouting, pack.hasValhalla && pack.hasUsableRoutingTiles)
                FilePillBadge(strings.packComponentSearch, pack.hasPlacesDb)
            }
            if (pack.hasValhalla && !pack.hasUsableRoutingTiles) {
                Text(
                    text = strings.packComponentRoutingTilesMissing,
                    style = MaterialTheme.typography.labelSmall,
                    color = AlertAmber
                )
            }

            if (pack.isOsmOnlyPlaces) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("osm_only_note_${pack.stateCode}")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Warning,
                        contentDescription = null,
                        tint = AlertAmber,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = strings.osmOnlyPlacesNote,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (pack.status == PackInstallStatus.DOWNLOADING ||
                pack.status == PackInstallStatus.PAUSED ||
                pack.status == PackInstallStatus.VERIFYING ||
                pack.status == PackInstallStatus.QUEUED
            ) {
                if (pack.status == PackInstallStatus.QUEUED) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(
                        progress = { pack.progress },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // Action Buttons Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when (pack.status) {
                    PackInstallStatus.NOT_DOWNLOADED, PackInstallStatus.CORRUPTED -> {
                        if (canDownloadOnline) {
                            Button(
                                onClick = onDownloadOrResume,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("download_pack_${pack.stateCode}")
                            ) {
                                Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(if (pack.status == PackInstallStatus.CORRUPTED) strings.actionRetry else strings.actionDownload)
                            }
                        }
                        OutlinedButton(
                            onClick = onImportLocal,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("import_pack_${pack.stateCode}")
                        ) {
                            Icon(Icons.Filled.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(strings.actionImportFiles)
                        }
                        if (pack.status == PackInstallStatus.CORRUPTED) {
                            IconButton(
                                onClick = onDelete,
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(Icons.Filled.Delete, contentDescription = strings.actionDelete, tint = AlertRed)
                            }
                        }
                    }
                    PackInstallStatus.QUEUED, PackInstallStatus.DOWNLOADING, PackInstallStatus.VERIFYING -> {
                        OutlinedButton(
                            onClick = onPause,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        ) {
                            Icon(
                                imageVector = if (pack.status == PackInstallStatus.QUEUED) Icons.Filled.Schedule else Icons.Filled.Pause,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(strings.actionPause)
                        }
                    }
                    PackInstallStatus.PAUSED -> {
                        Button(
                            onClick = onDownloadOrResume,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        ) {
                            Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(strings.actionResume)
                        }
                        OutlinedButton(
                            onClick = onDelete,
                            modifier = Modifier.height(48.dp)
                        ) {
                            Icon(Icons.Filled.Delete, contentDescription = strings.actionDelete, tint = AlertRed)
                        }
                    }
                    PackInstallStatus.UPDATE_AVAILABLE -> {
                        val updateSize = pack.smartUpdateDownloadBytes.takeIf { it > 0L } ?: pack.totalSizeBytes
                        val updateLabel = if (updateSize > 0L) {
                            "${strings.actionUpdate} (${BilingualFormatter.formatBytes(updateSize, language)})"
                        } else {
                            strings.actionUpdate
                        }
                        Button(
                            onClick = onDownloadOrResume,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("update_pack_${pack.stateCode}")
                        ) {
                            Icon(Icons.Filled.SystemUpdateAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(updateLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = onDelete,
                            modifier = Modifier.height(48.dp)
                        ) {
                            Icon(Icons.Filled.Delete, contentDescription = strings.actionDelete, tint = AlertRed)
                        }
                    }
                    PackInstallStatus.INSTALLED -> {
                        OutlinedButton(
                            onClick = onImportLocal,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                        ) {
                            Icon(Icons.Filled.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(strings.actionImportFiles)
                        }
                        OutlinedButton(
                            onClick = onDelete,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("delete_pack_${pack.stateCode}")
                        ) {
                            Icon(Icons.Filled.Delete, contentDescription = null, tint = AlertRed, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(strings.actionDelete, color = AlertRed)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FilePillBadge(label: String, present: Boolean) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (present) AlertSafeGreen.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceVariant
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = if (present) Icons.Filled.CheckCircle else Icons.Filled.Error,
                contentDescription = null,
                tint = if (present) AlertSafeGreen else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                modifier = Modifier.size(12.dp)
            )
            Text(
                text = label,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (present) AlertSafeGreen else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.i18n.BilingualFormatter
import com.example.voice.ExtraVoiceManifestParser
import com.example.voice.ExtraVoiceManifestState
import com.example.voice.InstalledVoicePack
import com.example.voice.PersianVoiceFallbackResolver
import com.example.voice.VoiceDownloadState
import com.example.voice.VoicePackManager
import com.example.voice.VoicePackSpec
import com.example.voice.VoiceSelfTestResult

/**
 * A1: "More Persian voices" section rendered after the built-in Persian catalog in Settings > Voice.
 * Refreshes `voice_manifest.json` from `voices-extra` on Wi-Fi when opened or refreshed, uses
 * the cached copy offline, and shows only "No extra voices yet" on HTTP 404.
 */
@Composable
fun SettingsMorePersianVoicesSection(
    manifestState: ExtraVoiceManifestState,
    selectedPersianVoiceId: String,
    appLanguage: AppLanguage,
    strings: AppStrings,
    isOnWifi: Boolean,
    installedVoices: Map<String, InstalledVoicePack>,
    downloadStates: Map<String, VoiceDownloadState>,
    selfTestResults: Map<String, VoiceSelfTestResult>,
    streamingVoiceId: String?,
    onRefresh: () -> Unit,
    onSelectVoice: (String) -> Unit,
    onDownloadVoice: (String) -> Unit,
    onCancelDownload: (String) -> Unit,
    onDeleteVoice: (String) -> Unit,
    onPlayInstalledSample: (String) -> Unit,
    onStreamRemoteSample: (String, String) -> Unit
) {
    var expanded by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(expanded) {
        if (expanded) onRefresh()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("more_persian_voices_section"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(vertical = 4.dp)
                .testTag("more_persian_voices_header"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = strings.voiceMorePersianTitle,
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.weight(1f)
            )
            if (expanded) {
                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier.testTag("more_persian_voices_refresh")
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = strings.voiceMorePersianRefresh)
                }
            }
            Icon(
                imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                contentDescription = strings.voiceMorePersianTitle
            )
        }

        if (!expanded) return

        when (manifestState) {
            is ExtraVoiceManifestState.EmptyNotPublished -> {
                Text(
                    text = strings.voiceMorePersianEmpty,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("more_persian_voices_empty")
                )
            }
            is ExtraVoiceManifestState.Idle -> {
                Text(
                    text = strings.voiceMorePersianLoading,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            is ExtraVoiceManifestState.Loading -> {
                if (manifestState.cachedVoices.isEmpty()) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        text = strings.voiceMorePersianLoading,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    ExtraVoiceList(
                        manifestState.cachedVoices, selectedPersianVoiceId, appLanguage, strings, isOnWifi,
                        installedVoices, downloadStates, selfTestResults, streamingVoiceId,
                        onSelectVoice, onDownloadVoice, onCancelDownload, onDeleteVoice, onPlayInstalledSample, onStreamRemoteSample
                    )
                }
            }
            is ExtraVoiceManifestState.Error -> {
                if (manifestState.cachedVoices.isEmpty()) {
                    Text(
                        text = manifestState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    ExtraVoiceList(
                        manifestState.cachedVoices, selectedPersianVoiceId, appLanguage, strings, isOnWifi,
                        installedVoices, downloadStates, selfTestResults, streamingVoiceId,
                        onSelectVoice, onDownloadVoice, onCancelDownload, onDeleteVoice, onPlayInstalledSample, onStreamRemoteSample
                    )
                }
            }
            is ExtraVoiceManifestState.Loaded -> {
                if (manifestState.voices.isEmpty()) {
                    Text(
                        text = strings.voiceMorePersianEmpty,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("more_persian_voices_empty")
                    )
                } else {
                    if (!isOnWifi) {
                        Text(
                            text = strings.voiceMorePersianWifiHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    ExtraVoiceList(
                        manifestState.voices, selectedPersianVoiceId, appLanguage, strings, isOnWifi,
                        installedVoices, downloadStates, selfTestResults, streamingVoiceId,
                        onSelectVoice, onDownloadVoice, onCancelDownload, onDeleteVoice, onPlayInstalledSample, onStreamRemoteSample
                    )
                }
            }
        }
    }
}

@Composable
private fun ExtraVoiceList(
    voices: List<VoicePackSpec>,
    selectedPersianVoiceId: String,
    appLanguage: AppLanguage,
    strings: AppStrings,
    isOnWifi: Boolean,
    installedVoices: Map<String, InstalledVoicePack>,
    downloadStates: Map<String, VoiceDownloadState>,
    selfTestResults: Map<String, VoiceSelfTestResult>,
    streamingVoiceId: String?,
    onSelectVoice: (String) -> Unit,
    onDownloadVoice: (String) -> Unit,
    onCancelDownload: (String) -> Unit,
    onDeleteVoice: (String) -> Unit,
    onPlayInstalledSample: (String) -> Unit,
    onStreamRemoteSample: (String, String) -> Unit
) {
    voices.forEach { spec ->
        val installed = installedVoices[spec.id]
        val isSel = selectedPersianVoiceId == spec.id && installed != null
        val fbName = if (isSel) {
            PersianVoiceFallbackResolver.findFallbackSpec(spec.id, installedVoices.keys, selfTestResults)?.let {
                if (appLanguage == AppLanguage.PERSIAN) it.displayNameFa else it.displayNameEn
            }
        } else null
        ExtraVoiceCardRow(
            spec = spec, appLanguage = appLanguage, strings = strings, isOnWifi = isOnWifi,
            installed = installed, downloadState = downloadStates[spec.id], selfTestResult = selfTestResults[spec.id],
            isSelected = isSel, fallbackVoiceName = fbName, isStreamingSample = streamingVoiceId == spec.id,
            onSelect = { onSelectVoice(spec.id) }, onDownload = { onDownloadVoice(spec.id) },
            onCancel = { onCancelDownload(spec.id) }, onDelete = { onDeleteVoice(spec.id) },
            onPlayInstalledSample = { onPlayInstalledSample(spec.id) },
            onStreamRemoteSample = { spec.sampleUrl?.let { url -> onStreamRemoteSample(spec.id, url) } }
        )
    }
}

@Composable
private fun ExtraVoiceCardRow(
    spec: VoicePackSpec, appLanguage: AppLanguage, strings: AppStrings, isOnWifi: Boolean,
    installed: InstalledVoicePack?, downloadState: VoiceDownloadState?, selfTestResult: VoiceSelfTestResult?,
    isSelected: Boolean, fallbackVoiceName: String?, isStreamingSample: Boolean,
    onSelect: () -> Unit, onDownload: () -> Unit, onCancel: () -> Unit, onDelete: () -> Unit,
    onPlayInstalledSample: () -> Unit, onStreamRemoteSample: () -> Unit
) {
    val name = if (appLanguage == AppLanguage.PERSIAN) spec.displayNameFa else spec.displayNameEn
    val genderLabel = when (spec.gender.lowercase()) {
        "female" -> strings.voiceGenderFemale
        "male" -> strings.voiceGenderMale
        else -> strings.voiceGenderUnknown
    }
    val rawBytes = installed?.sizeBytes ?: spec.estimatedBytes
    val sizeMb = (rawBytes / (1024L * 1024L)).coerceAtLeast(1L)
    val sizeLabel = BilingualFormatter.localizeDigits("$sizeMb MB", appLanguage)

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        border = BorderStroke(
            if (isSelected) 1.5.dp else 1.dp,
            if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier.fillMaxWidth().testTag("extra_voice_card_${spec.id}")
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text("$genderLabel • $sizeLabel", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (installed != null) SettingsVoiceStatusBadge(spec.id, selfTestResult, strings, fallbackVoiceName)
                }
                if (installed != null) {
                    IconButton(onClick = onDelete, modifier = Modifier.testTag("extra_voice_delete_${spec.id}")) {
                        Icon(Icons.Filled.Delete, contentDescription = strings.voiceDeleteButton, tint = MaterialTheme.colorScheme.error)
                    }
                }
            }

            if (downloadState != null && (downloadState.isDownloading || downloadState.isExtracting)) {
                LinearProgressIndicator(progress = { downloadState.progressFraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    val statusText = if (downloadState.isExtracting) strings.voiceExtractingLabel
                    else BilingualFormatter.localizeDigits("${downloadState.downloadedBytes / (1024L * 1024L)} / ${(downloadState.totalBytes / (1024L * 1024L)).coerceAtLeast(1L)} MB", appLanguage)
                    Text(statusText, style = MaterialTheme.typography.labelSmall)
                    OutlinedButton(onClick = onCancel, modifier = Modifier.height(48.dp).testTag("extra_voice_cancel_${spec.id}")) {
                        Icon(Icons.Filled.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(strings.voiceCancelButton, fontSize = 12.sp)
                    }
                }
            } else if (installed != null) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (isSelected) {
                        Button(onClick = onSelect, modifier = Modifier.weight(1f).height(48.dp).testTag("extra_voice_select_${spec.id}")) {
                            Icon(Icons.Filled.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(strings.voiceSelectedBadge, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    } else {
                        OutlinedButton(onClick = onSelect, modifier = Modifier.weight(1f).height(48.dp).testTag("extra_voice_select_${spec.id}")) {
                            Text(strings.voiceSelectButton, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    OutlinedButton(onClick = onPlayInstalledSample, modifier = Modifier.weight(1f).height(48.dp).testTag("extra_voice_sample_${spec.id}")) {
                        Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(strings.voicePlaySampleButton, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            } else {
                val dlErr = downloadState?.errorMessage
                if (!dlErr.isNullOrBlank()) {
                    val errText = when (dlErr) {
                        VoicePackManager.ERROR_WIFI_REQUIRED -> strings.voiceDownloadWifiRequiredNotice
                        ExtraVoiceManifestParser.ERROR_SHA256_MISMATCH -> strings.voiceSha256MismatchError
                        else -> dlErr
                    }
                    Text(errText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onStreamRemoteSample,
                        enabled = isOnWifi && !spec.sampleUrl.isNullOrBlank() && !isStreamingSample,
                        modifier = Modifier.weight(1f).height(48.dp).testTag("extra_voice_stream_sample_${spec.id}")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(strings.voicePlaySampleButton, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = onDownload,
                        modifier = Modifier.weight(1f).height(48.dp).testTag("extra_voice_download_${spec.id}")
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(strings.voiceDownloadButton, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

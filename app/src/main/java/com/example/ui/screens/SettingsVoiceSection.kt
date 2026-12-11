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
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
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
import com.example.data.preferences.EnglishVoiceSource
import com.example.data.preferences.VoiceEngineMode
import com.example.data.preferences.VoiceLanguageOverride
import com.example.data.preferences.VoicePreferencesConfig
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.i18n.BilingualFormatter
import com.example.voice.InstalledVoicePack
import com.example.voice.PcmAudioDsp
import com.example.voice.SherpaOfflineTtsEngine
import com.example.voice.VoiceDownloadState
import com.example.voice.VoicePackCatalog
import com.example.voice.VoicePackManager
import com.example.voice.VoicePackSpec
import java.util.Locale

/**
 * V8 & V9: Settings "Voice" / "صدا" section content for built-in offline neural Persian & English
 * voices, voice language override (independent of UI language), speech rate, and +0..6 dB boost.
 */
@Composable
fun SettingsVoiceSectionContent(
    voiceConfig: VoicePreferencesConfig, appLanguage: AppLanguage, strings: AppStrings,
    installedVoices: Map<String, InstalledVoicePack>, downloadStates: Map<String, VoiceDownloadState>,
    selfTestResults: Map<String, com.example.voice.VoiceSelfTestResult> = emptyMap(),
    onSelectVoiceLanguage: (VoiceLanguageOverride) -> Unit, onSelectEngineMode: (VoiceEngineMode) -> Unit,
    onSelectPersianVoice: (String) -> Unit, onSelectEnglishSource: (EnglishVoiceSource) -> Unit,
    onDownloadVoice: (String) -> Unit, onCancelDownload: (String) -> Unit,
    onDeleteVoice: (String) -> Unit, onPlaySample: (String) -> Unit,
    onSpeechRateChange: (Float) -> Unit, onBoostDbChange: (Float) -> Unit,
    onSelectPersianStreetNameMode: (com.example.data.preferences.PersianStreetNameVoiceMode) -> Unit = {},
    extraManifestState: com.example.voice.ExtraVoiceManifestState = com.example.voice.ExtraVoiceManifestState.EmptyNotPublished,
    isOnWifi: Boolean = false, streamingSampleVoiceId: String? = null,
    onRefreshExtraVoices: () -> Unit = {}, onStreamExtraSample: (String, String) -> Unit = { _, _ -> }
) {
    Column(modifier = Modifier.fillMaxWidth().testTag("settings_voice_section"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(strings.voiceLanguageLabel, style = MaterialTheme.typography.labelLarge)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                VoiceLanguageOverride.SAME_AS_APP to strings.voiceLanguageSameAsApp,
                VoiceLanguageOverride.PERSIAN to strings.voiceLanguagePersian,
                VoiceLanguageOverride.ENGLISH to strings.voiceLanguageEnglish
            ).forEach { (override, label) ->
                FilterChip(
                    selected = voiceConfig.voiceLanguageOverride == override, onClick = { onSelectVoiceLanguage(override) },
                    label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp) },
                    modifier = Modifier.weight(1f).testTag("voice_lang_${override.code}_chip")
                )
            }
        }

        Text(strings.voiceEngineLabel, style = MaterialTheme.typography.labelLarge)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = voiceConfig.engineMode == VoiceEngineMode.BUILT_IN, onClick = { onSelectEngineMode(VoiceEngineMode.BUILT_IN) },
                label = { Text(strings.voiceEngineBuiltIn, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp) },
                modifier = Modifier.weight(1f).testTag("voice_engine_built_in_chip")
            )
            FilterChip(
                selected = voiceConfig.engineMode == VoiceEngineMode.SYSTEM, onClick = { onSelectEngineMode(VoiceEngineMode.SYSTEM) },
                label = { Text(strings.voiceEngineSystem, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp) },
                modifier = Modifier.weight(1f).testTag("voice_engine_system_chip")
            )
        }
        Text(strings.voiceAutoDefaultHint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        HorizontalDivider()
        Text(strings.voicePersianCatalogTitle, style = MaterialTheme.typography.labelLarge)
        val hasInstalledMatcha = installedVoices.values.any { it.modelKind == com.example.voice.VoiceModelKind.MATCHA }
        VoicePackCatalog.PERSIAN_VOICES.forEach { spec ->
            val isSel = voiceConfig.selectedPersianVoiceId == spec.id && installedVoices.containsKey(spec.id)
            val fbName = if (isSel) com.example.voice.PersianVoiceFallbackResolver.findFallbackSpec(spec.id, installedVoices.keys, selfTestResults)?.let {
                if (appLanguage == AppLanguage.PERSIAN) it.displayNameFa else it.displayNameEn
            } else null
            VoicePackCardRow(
                spec, appLanguage, strings, installedVoices[spec.id], downloadStates[spec.id], selfTestResults[spec.id], isSel, fbName, hasInstalledMatcha,
                { onSelectPersianVoice(spec.id) }, { onDownloadVoice(spec.id) }, { onCancelDownload(spec.id) }, { onDeleteVoice(spec.id) }, { onPlaySample(spec.id) }
            )
        }

        HorizontalDivider()
        SettingsMorePersianVoicesSection(
            extraManifestState, voiceConfig.selectedPersianVoiceId, appLanguage, strings, isOnWifi,
            installedVoices, downloadStates, selfTestResults, streamingSampleVoiceId,
            onRefreshExtraVoices, onSelectPersianVoice, onDownloadVoice, onCancelDownload, onDeleteVoice, onPlaySample, onStreamExtraSample
        )

        HorizontalDivider()
        SettingsVoiceStreetNameRow(voiceConfig.persianStreetNameMode, strings, onSelectPersianStreetNameMode)
        HorizontalDivider()
        Text(strings.voiceEnglishSourceTitle, style = MaterialTheme.typography.labelLarge)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = voiceConfig.englishVoiceSource == EnglishVoiceSource.BUILT_IN,
                onClick = { onSelectEnglishSource(EnglishVoiceSource.BUILT_IN) },
                label = { Text(strings.voiceEnglishSourceBuiltIn, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("voice_en_source_built_in_chip")
            )
            FilterChip(
                selected = voiceConfig.englishVoiceSource == EnglishVoiceSource.SYSTEM_GOOGLE,
                onClick = { onSelectEnglishSource(EnglishVoiceSource.SYSTEM_GOOGLE) },
                label = { Text(strings.voiceEnglishSourceSystemGoogle, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("voice_en_source_system_chip")
            )
        }
        VoicePackCatalog.ENGLISH_VOICES.forEach { spec ->
            VoicePackCardRow(
                spec, appLanguage, strings, installedVoices[spec.id], downloadStates[spec.id], selfTestResults[spec.id],
                voiceConfig.englishVoiceSource == EnglishVoiceSource.BUILT_IN && installedVoices.containsKey(spec.id), null, hasInstalledMatcha,
                { onSelectEnglishSource(EnglishVoiceSource.BUILT_IN) }, { onDownloadVoice(spec.id) }, { onCancelDownload(spec.id) }, { onDeleteVoice(spec.id) }, { onPlaySample(spec.id) }
            )
        }

        HorizontalDivider()
        val rateText = BilingualFormatter.localizeDigits(String.format(Locale.US, "%.2f", voiceConfig.speechRate), appLanguage)
        Text(
            text = strings.voiceSpeechRateLabelFormat.format(rateText),
            style = MaterialTheme.typography.labelMedium
        )
        Slider(
            value = voiceConfig.speechRate,
            onValueChange = onSpeechRateChange,
            valueRange = SherpaOfflineTtsEngine.MIN_RATE..SherpaOfflineTtsEngine.MAX_RATE,
            steps = 5,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("voice_speech_rate_slider")
        )

        val boostText = BilingualFormatter.localizeDigits(String.format(Locale.US, "%.0f", voiceConfig.boostDb), appLanguage)
        Text(
            text = strings.voiceBoostLabelFormat.format(boostText),
            style = MaterialTheme.typography.labelMedium
        )
        Slider(
            value = voiceConfig.boostDb, onValueChange = onBoostDbChange,
            valueRange = PcmAudioDsp.MIN_BOOST_DB..PcmAudioDsp.MAX_BOOST_DB, steps = 5,
            modifier = Modifier.fillMaxWidth().testTag("voice_boost_db_slider")
        )
    }
}

@Composable
private fun VoicePackCardRow(
    spec: VoicePackSpec, appLanguage: AppLanguage, strings: AppStrings, installed: InstalledVoicePack?,
    downloadState: VoiceDownloadState?, selfTestResult: com.example.voice.VoiceSelfTestResult?,
    isSelected: Boolean, fallbackVoiceName: String?, hasInstalledMatcha: Boolean,
    onSelect: () -> Unit, onDownload: () -> Unit, onCancel: () -> Unit, onDelete: () -> Unit, onPlaySample: () -> Unit
) {
    val name = if (appLanguage == AppLanguage.PERSIAN) spec.displayNameFa else spec.displayNameEn
    val desc = if (appLanguage == AppLanguage.PERSIAN) spec.descriptionFa else spec.descriptionEn
    val rawBytes = installed?.sizeBytes ?: com.example.voice.VoicePackMatchaSupport.displayedDownloadBytes(spec, hasInstalledMatcha)
    val sizeMb = (rawBytes / (1024L * 1024L)).coerceAtLeast(1L)
    val sizeLabel = BilingualFormatter.localizeDigits("${sizeMb} MB", appLanguage)

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
        border = BorderStroke(if (isSelected) 1.5.dp else 1.dp, if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth().testTag("voice_pack_card_${spec.id}")
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text("$desc • $sizeLabel", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (installed != null) SettingsVoiceStatusBadge(spec.id, selfTestResult, strings, fallbackVoiceName)
                }
                if (installed != null) {
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier.testTag("voice_delete_${spec.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Delete,
                            contentDescription = strings.voiceDeleteButton,
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            if (downloadState != null && (downloadState.isDownloading || downloadState.isExtracting)) {
                LinearProgressIndicator(
                    progress = { downloadState.progressFraction.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val statusText = if (downloadState.isExtracting) {
                        strings.voiceExtractingLabel
                    } else {
                        val dlMb = downloadState.downloadedBytes / (1024L * 1024L)
                        val totMb = (downloadState.totalBytes / (1024L * 1024L)).coerceAtLeast(1L)
                        BilingualFormatter.localizeDigits("$dlMb / $totMb MB", appLanguage)
                    }
                    Text(statusText, style = MaterialTheme.typography.labelSmall)
                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("voice_cancel_${spec.id}")
                    ) {
                        Icon(Icons.Filled.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(strings.voiceCancelButton, fontSize = 12.sp)
                    }
                }
            } else if (installed != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (isSelected) {
                        Button(
                            onClick = onSelect,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("voice_select_${spec.id}")
                        ) {
                            Icon(Icons.Filled.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(strings.voiceSelectedBadge, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    } else {
                        OutlinedButton(
                            onClick = onSelect,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("voice_select_${spec.id}")
                        ) {
                            Text(strings.voiceSelectButton, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    OutlinedButton(
                        onClick = onPlaySample,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("voice_sample_${spec.id}")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(strings.voicePlaySampleButton, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            } else {
                val dlErr = downloadState?.errorMessage
                if (!dlErr.isNullOrBlank()) {
                    val errText = if (dlErr == VoicePackManager.ERROR_WIFI_REQUIRED) strings.voiceDownloadWifiRequiredNotice else dlErr
                    Text(errText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                OutlinedButton(
                    onClick = onDownload,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("voice_download_${spec.id}")
                ) {
                    Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("${strings.voiceDownloadButton} ($sizeLabel)", fontSize = 13.sp)
                }
            }
        }
    }
}

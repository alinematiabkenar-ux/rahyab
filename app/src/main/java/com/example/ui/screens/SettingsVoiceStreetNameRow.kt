package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.preferences.PersianStreetNameVoiceMode
import com.example.i18n.AppStrings

/**
 * T1: Selector in Settings > Voice controlling whether street names in Persian guidance
 * are transliterated and spoken by the Persian voice (default) or switched to an English voice.
 */
@Composable
internal fun SettingsVoiceStreetNameRow(
    selectedMode: PersianStreetNameVoiceMode,
    strings: AppStrings,
    onSelectMode: (PersianStreetNameVoiceMode) -> Unit
) {
    Text(strings.voiceStreetNamesModeLabel, style = MaterialTheme.typography.labelLarge)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        FilterChip(
            selected = selectedMode == PersianStreetNameVoiceMode.PERSIAN_VOICE,
            onClick = { onSelectMode(PersianStreetNameVoiceMode.PERSIAN_VOICE) },
            label = {
                Text(
                    strings.voiceStreetNamesPersianVoice,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 12.sp
                )
            },
            modifier = Modifier
                .weight(1f)
                .testTag("voice_street_names_persian_chip")
        )
        FilterChip(
            selected = selectedMode == PersianStreetNameVoiceMode.ENGLISH_VOICE,
            onClick = { onSelectMode(PersianStreetNameVoiceMode.ENGLISH_VOICE) },
            label = {
                Text(
                    strings.voiceStreetNamesEnglishVoice,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 12.sp
                )
            },
            modifier = Modifier
                .weight(1f)
                .testTag("voice_street_names_english_chip")
        )
    }
}

package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.preferences.UserSettings
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.i18n.BilingualFormatter
import com.example.map.MapDisplayDiagnosticsSnapshot
import com.example.ui.components.mapTypeShortLabel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * T5: Diagnostics "Map display" / "نمایش نقشه" section showing phone/car map modes,
 * "car follows phone" toggle state, effective modes after current-center coverage check,
 * covering imagery packs, and last style reload timestamps on phone & car.
 */
@Composable
fun DiagnosticsMapDisplayCard(
    settings: UserSettings,
    diag: MapDisplayDiagnosticsSnapshot,
    strings: AppStrings,
    language: AppLanguage,
    modifier: Modifier = Modifier
) {
    val coveringPacks = (diag.phoneCoveringPackIds + diag.carCoveringPackIds).distinct()
    val coveringText = if (coveringPacks.isEmpty()) strings.diagMapNone else coveringPacks.joinToString(", ")

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("diag_map_display_card")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Filled.Layers, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(
                    text = strings.diagSectionMapDisplay,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }
            MapDiagRow(strings.diagMapPhoneMode, mapTypeShortLabel(settings.mapDisplayMode, strings))
            MapDiagRow(strings.diagMapCarMode, mapTypeShortLabel(settings.carMapDisplayMode, strings))
            MapDiagRow(
                strings.diagMapCarFollowsPhone,
                if (settings.carFollowsPhoneMapDisplayMode) strings.diagYes else strings.diagNo
            )
            MapDiagRow(strings.diagMapEffectivePhone, mapTypeShortLabel(diag.phoneEffectiveMode, strings))
            MapDiagRow(strings.diagMapEffectiveCar, mapTypeShortLabel(diag.carEffectiveMode, strings))
            MapDiagRow(strings.diagMapCoveringPacks, coveringText)
            MapDiagRow(
                strings.diagMapLastPhoneReload,
                formatReloadTimestamp(diag.phoneLastReloadEpochMs, strings, language)
            )
            MapDiagRow(
                strings.diagMapLastCarReload,
                formatReloadTimestamp(diag.carLastReloadEpochMs, strings, language)
            )
        }
    }
}

@Composable
private fun MapDiagRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold
        )
    }
}

private fun formatReloadTimestamp(epochMs: Long, strings: AppStrings, language: AppLanguage): String {
    if (epochMs <= 0L) return strings.diagNeverChecked
    val formatted = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(epochMs))
    return BilingualFormatter.localizeDigits(formatted, language)
}

fun formatMapDisplayDiagnosticsSection(
    settings: UserSettings,
    diag: MapDisplayDiagnosticsSnapshot,
    strings: AppStrings,
    language: AppLanguage
): String = buildString {
    val coveringPacks = (diag.phoneCoveringPackIds + diag.carCoveringPackIds).distinct()
    val coveringText = if (coveringPacks.isEmpty()) strings.diagMapNone else coveringPacks.joinToString(", ")
    appendLine("[${strings.diagSectionMapDisplay}]")
    appendLine("${strings.diagMapPhoneMode}: ${mapTypeShortLabel(settings.mapDisplayMode, strings)}")
    appendLine("${strings.diagMapCarMode}: ${mapTypeShortLabel(settings.carMapDisplayMode, strings)}")
    appendLine("${strings.diagMapCarFollowsPhone}: ${if (settings.carFollowsPhoneMapDisplayMode) strings.diagYes else strings.diagNo}")
    appendLine("${strings.diagMapEffectivePhone}: ${mapTypeShortLabel(diag.phoneEffectiveMode, strings)}")
    appendLine("${strings.diagMapEffectiveCar}: ${mapTypeShortLabel(diag.carEffectiveMode, strings)}")
    appendLine("${strings.diagMapCoveringPacks}: $coveringText")
    appendLine("${strings.diagMapLastPhoneReload}: ${formatReloadTimestamp(diag.phoneLastReloadEpochMs, strings, language)}")
    appendLine("${strings.diagMapLastCarReload}: ${formatReloadTimestamp(diag.carLastReloadEpochMs, strings, language)}")
}.trimEnd()

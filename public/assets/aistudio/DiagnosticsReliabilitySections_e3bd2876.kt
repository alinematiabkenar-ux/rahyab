package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.i18n.BilingualFormatter
import com.example.util.ProcessExitRecord
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DiagnosticsProcessExitsCard(
    records: List<ProcessExitRecord>,
    strings: AppStrings,
    language: AppLanguage,
    modifier: Modifier = Modifier
) {
    DiagCard(
        title = strings.diagSectionProcessExits,
        icon = Icons.Filled.History
    ) {
        if (records.isEmpty()) {
            Text(
                text = strings.diagNoProcessExits,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = modifier.testTag("diag_process_exits_empty")
            )
        } else {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = modifier.testTag("diag_process_exits_list")
            ) {
                records.take(10).forEachIndexed { idx, rec ->
                    if (idx > 0) HorizontalDivider()
                    val ts = BilingualFormatter.localizeDigits(fmt.format(Date(rec.timestampMs)), language)
                    val pssMb = String.format(Locale.US, "%.1f MB", rec.pssKb / 1024.0)
                    val rssMb = String.format(Locale.US, "%.1f MB", rec.rssKb / 1024.0)
                    Text(
                        text = "${rec.reasonName} — $ts",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (rec.isCrashOrAnr) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "${rec.importanceName} · PSS $pssMb · RSS $rssMb · nav=${rec.navWasActive} · car=${rec.carSessionWasActive}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (rec.description.isNotBlank()) {
                        Text(
                            text = rec.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!rec.traceFileName.isNullOrBlank()) {
                        Text(
                            text = "${strings.diagProcessExitTraceLabel}: ${rec.traceFileName}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun DiagnosticsMemoryTrimCard(
    events: List<com.example.util.MemoryTrimEvent>,
    strings: AppStrings,
    language: AppLanguage,
    modifier: Modifier = Modifier
) {
    DiagCard(
        title = strings.diagSectionMemoryTrim,
        icon = Icons.Filled.Memory
    ) {
        if (events.isEmpty()) {
            Text(
                text = strings.diagNoMemoryTrims,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = modifier.testTag("diag_memory_trim_empty")
            )
        } else {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = modifier.testTag("diag_memory_trim_list")
            ) {
                events.take(10).forEachIndexed { idx, e ->
                    if (idx > 0) HorizontalDivider()
                    val ts = BilingualFormatter.localizeDigits(fmt.format(Date(e.timestampMs)), language)
                    Text(
                        text = "${e.levelName} (${e.level}) — $ts",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "avail=${e.availMemMb} MB · lowMem=${e.lowMemory} · released=${if (e.releasedItems.isEmpty()) "none" else e.releasedItems.joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
fun SafeModeBanner(
    state: com.example.util.SafeModeState,
    strings: AppStrings,
    onRestoreSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!state.active) return
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = modifier.testTag("safe_mode_banner")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = strings.safeModeBannerTitle,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = com.example.util.CrashLoopGuard.describeDisabledSummary(state, strings),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            TextButton(
                onClick = onRestoreSettings,
                modifier = Modifier.testTag("safe_mode_restore_button")
            ) {
                Text(strings.safeModeRestoreSettingsButton)
            }
        }
    }
}

@Composable
fun DiagnosticsMainThreadStallsCard(
    records: List<com.example.util.MainThreadStallRecord>,
    strings: AppStrings,
    language: AppLanguage,
    modifier: Modifier = Modifier
) {
    DiagCard(
        title = strings.diagSectionMainThreadStalls,
        icon = Icons.Filled.Speed
    ) {
        if (records.isEmpty()) {
            Text(
                text = strings.diagNoMainThreadStalls,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = modifier.testTag("diag_main_thread_stalls_empty")
            )
        } else {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = modifier.testTag("diag_main_thread_stalls_list")
            ) {
                records.take(10).forEachIndexed { idx, rec ->
                    if (idx > 0) HorizontalDivider()
                    val ts = BilingualFormatter.localizeDigits(fmt.format(Date(rec.timestampMs)), language)
                    Text(
                        text = "${rec.durationMs} ms — $ts (car=${rec.carSessionConnected})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.error
                    )
                    if (rec.topFrames.isNotEmpty()) {
                        Text(
                            text = rec.topFrames.take(5).joinToString("\n"),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

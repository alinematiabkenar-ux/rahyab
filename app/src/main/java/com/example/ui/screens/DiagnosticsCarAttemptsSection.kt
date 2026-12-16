package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.car.CarAttemptRecord
import com.example.diagnostics.CarSessionDiagnosticsRecorder
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.i18n.BilingualFormatter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * C1: Diagnostics UI card and Copy-all formatter showing the last 10 car connection attempts
 * (newest first), step timings, cold/warm indicator, incomplete attempts, and end reasons.
 */
@Composable
fun DiagnosticsCarAttemptsCard(
    attempts: List<CarAttemptRecord>,
    strings: AppStrings,
    language: AppLanguage,
    modifier: Modifier = Modifier
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)),
        modifier = modifier.fillMaxWidth().testTag("diag_car_attempts_card")
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Filled.DirectionsCar, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(strings.diagSectionCarAttempts, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            if (attempts.isEmpty()) {
                Text(
                    text = strings.diagNoCarAttempts,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                val visible = attempts.take(10)
                visible.forEachIndexed { idx, attempt ->
                    if (idx > 0) HorizontalDivider()
                    val statusLabel = if (attempt.incomplete) {
                        strings.diagCarAttemptsStatusIncomplete
                    } else {
                        strings.diagCarAttemptsStatusOk
                    }
                    val startTag = if (attempt.coldStart) {
                        strings.diagCarAttemptsColdStart
                    } else {
                        strings.diagCarAttemptsWarmStart
                    }
                    Text(
                        text = "#${attempt.attemptId} • ${formatAttemptHeader(attempt, statusLabel, startTag, language)}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (attempt.incomplete) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = formatAttemptStepsLine(attempt),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

fun formatCarAttemptsForReport(
    attempts: List<CarAttemptRecord>,
    strings: AppStrings,
    language: AppLanguage
): String = buildString {
    appendLine("[${strings.diagSectionCarAttempts}]")
    if (attempts.isEmpty()) {
        appendLine(strings.diagNoCarAttempts)
    } else {
        attempts.take(10).forEachIndexed { idx, attempt ->
            val statusLabel = if (attempt.incomplete) {
                strings.diagCarAttemptsStatusIncomplete
            } else {
                strings.diagCarAttemptsStatusOk
            }
            val startTag = if (attempt.coldStart) {
                strings.diagCarAttemptsColdStart
            } else {
                strings.diagCarAttemptsWarmStart
            }
            appendLine("${idx + 1}. ${formatAttemptHeader(attempt, statusLabel, startTag, language)} | ${formatAttemptStepsLine(attempt)}")
        }
    }
}.trimEnd()

private fun formatAttemptHeader(
    a: CarAttemptRecord,
    statusLabel: String,
    startTag: String,
    language: AppLanguage
): String {
    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    val startStr = BilingualFormatter.localizeDigits(fmt.format(Date(a.startTimeMs)), language)
    val dur = if (a.durationMs > 0L) CarSessionDiagnosticsRecorder.formatCompactDuration(a.durationMs, language) else "active"
    return "$startStr | $statusLabel | $startTag | dur=$dur | last=${a.lastStepReached}"
}

private fun formatAttemptStepsLine(a: CarAttemptRecord): String = buildString {
    val t0 = a.startTimeMs
    fun rel(ts: Long): String = if (ts > 0L) "${(ts - t0).coerceAtLeast(0L)}ms" else "—"
    append("scr=${rel(a.onCreateScreenMs)}")
    append(" tpl=${rel(a.firstTemplateMs)}")
    if (a.firstTemplateScreen.isNotBlank()) append("(${a.firstTemplateScreen})")
    append(" surf=${rel(a.onSurfaceAvailableMs)}")
    if (a.surfaceWidth > 0 && a.surfaceHeight > 0) append("(${a.surfaceWidth}x${a.surfaceHeight}@${a.dpi})")
    append(" frame=${rel(a.firstMapFrameMs)}")
    if (a.carApiLevel > 0) append(" api=${a.carApiLevel}")
    if (a.fgsNote.isNotBlank()) append(" fgs=[${a.fgsNote}]")
    if (a.endReason.isNotBlank()) append(" end=${a.endReason}")
}

package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.i18n.AppStrings
import com.example.navigation.CarSyncDiagnosticsStore
import com.example.voice.OfflineVoiceDiagnosticsSnapshot
import java.util.Locale

@Composable
fun DiagnosticsCarSyncCard(
    strings: AppStrings,
    onCopied: (String) -> Unit,
    lastSession: com.example.diagnostics.CarSessionRecord? = null,
    language: com.example.i18n.AppLanguage = com.example.i18n.AppLanguage.ENGLISH
) {
    val context = LocalContext.current
    val snap by CarSyncDiagnosticsStore.snapshot.collectAsStateWithLifecycle()
    val exportText = if (!snap.carSessionConnected && lastSession != null) {
        DiagnosticsCarLastSessionHelper.formatCarSyncWithFallback(snap, lastSession, strings, language)
    } else CarSyncDiagnosticsStore.formatExportText()
    DiagCard(title = strings.diagSectionCarSync, icon = Icons.Filled.DirectionsCar) {
        Column(modifier = Modifier.fillMaxWidth().testTag("diag_car_sync_section"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!snap.carSessionConnected && lastSession != null) {
                Text(com.example.diagnostics.CarSessionDiagnosticsRecorder.formatHeader(lastSession, strings, language), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                DiagnosticsCarLastSessionHelper.carSyncRowsForLastSession(lastSession, strings).forEach { (k, v) -> CarSyncRow(k, v) }
            } else {
                CarSyncRow(strings.diagCarSyncOwnerLabel, "${snap.currentOwner} (#${snap.ownerGeneration})")
                CarSyncRow(strings.diagCarSyncHandoffsLabel, "${snap.handoffCount}")
                CarSyncRow(strings.diagCarSyncReroutesLabel, "Phone ${snap.reroutesByPhone} • Auto ${snap.reroutesByHeadless} • Blocked ${snap.reroutesBlocked}")
                CarSyncRow(strings.diagCarSyncAnimRestartsLabel, "${snap.carAnimRestartsPerMin}")
                CarSyncRow(strings.diagCarSyncDupSeqLabel, "${snap.carDupSeqDropped}")
                CarSyncRow(strings.diagCarSyncHeadingPosesLabel, "${snap.headingOnlyPoses}")
                CarSyncRow(strings.diagCarSyncApplyLagLabel, "${snap.avgCarApplyLagMs} ms / ${snap.maxCarApplyLagMs} ms")
                CarSyncRow(strings.diagCarSyncDivergenceLabel, String.format(Locale.US, "%.1f m / %.1f m", snap.avgDivergenceMeters, snap.maxDivergenceMeters))
                CarSyncRow(strings.diagCarSyncGpsProfileLabel, snap.activeGpsProfile)
            }
            OutlinedButton(
                onClick = { copyTextToClipboard(context, "RahYab Car Sync", exportText); onCopied(strings.diagCarSyncCopiedToast) },
                modifier = Modifier.fillMaxWidth().height(48.dp).testTag("diag_car_sync_copy_button")
            ) {
                Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp)); Text(strings.diagCarSyncCopyButton)
            }

            if (snap.recentEvents.isNotEmpty()) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                snap.recentEvents.take(8).forEachIndexed { idx, ev ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("diag_car_sync_event_$idx")
                    ) {
                        Text(
                            text = "${ev.type}: ${ev.detail}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun DiagnosticsVoiceCopyButton(
    strings: AppStrings,
    snapshot: OfflineVoiceDiagnosticsSnapshot,
    onCopied: (String) -> Unit
) {
    val context = LocalContext.current
    OutlinedButton(
        onClick = {
            copyTextToClipboard(context, "RahYab Voice Log", formatVoiceDiagnosticsExport(snapshot))
            onCopied(strings.diagVoiceCopiedToast)
        },
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .testTag("diag_voice_copy_button")
    ) {
        Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(strings.diagVoiceCopyButton)
    }
}

internal fun formatVoiceDiagnosticsExport(snapshot: OfflineVoiceDiagnosticsSnapshot): String = buildString {
    appendLine("=== RahYab Voice Diagnostics ===")
    appendLine("Engine: ${snapshot.activeEngine}")
    appendLine("Voice: ${snapshot.activeVoiceLabel}")
    appendLine("Model load ms: ${snapshot.modelLoadTimeMs}")
    appendLine("Dictionary: ${com.example.voice.VoiceDiagnosticsStore.formatDictionaryStatus(snapshot)}")
    appendLine("Pre-render cache hits: ${snapshot.prerenderCacheHits}")
    if (!snapshot.abiFallbackNotice.isNullOrBlank()) appendLine("ABI notice: ${snapshot.abiFallbackNotice}")
    if (!snapshot.lastFallbackReason.isNullOrBlank()) appendLine("Last fallback: ${snapshot.lastFallbackReason}")
    appendLine("--- Recent utterances (${snapshot.recentUtterances.size}) ---")
    snapshot.recentUtterances.forEach { u ->
        val rtf = String.format(Locale.US, "%.2f", u.rtf)
        val reason = if (u.reason.isNotBlank()) " (${u.reason})" else ""
        appendLine("${u.status.name}$reason | ${u.voiceId} | synth=${u.synthesisMs}ms rtf=$rtf start=${u.startLatencyMs}ms play=${u.playbackMs}ms cache=${u.cacheHit} | ${u.textPreview}")
    }
}

private fun copyTextToClipboard(context: Context, label: String, text: String) {
    runCatching {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}

@Composable
private fun CarSyncRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

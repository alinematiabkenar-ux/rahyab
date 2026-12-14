package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.i18n.AppStrings
import com.example.voice.VoiceDiagnosticsStore
import java.util.Locale

/**
 * V11: Diagnostics "Voice" / "صدا" section showing active engine, active voice, model load time,
 * ABI or per-utterance fallback reasons, and the last 20 utterances (synth ms, RTF, start latency,
 * playback ms, completed/interrupted + reason).
 */
@Composable
fun DiagnosticsVoiceSectionContent(strings: AppStrings, onCopied: (String) -> Unit = {}) {
    val snapshot by VoiceDiagnosticsStore.snapshot.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier.fillMaxWidth().testTag("diag_offline_voice_section"),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        VoiceDiagRow(strings.diagVoiceEngineLabel, snapshot.activeEngine)
        VoiceDiagRow(strings.diagVoiceActiveVoiceLabel, snapshot.activeVoiceLabel)
        VoiceDiagRow(
            strings.diagVoiceModelLoadLabel,
            if (snapshot.modelLoadTimeMs > 0L) "${snapshot.modelLoadTimeMs} ms" else "—"
        )
        VoiceDiagRow(
            strings.diagVoiceDictionaryLabel,
            VoiceDiagnosticsStore.formatDictionaryStatus(snapshot)
        )
        VoiceDiagRow(
            strings.diagVoicePrerenderCacheHitsLabel,
            snapshot.prerenderCacheHits.toString()
        )
        if (!snapshot.abiFallbackNotice.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                modifier = Modifier.fillMaxWidth().testTag("diag_voice_abi_notice")
            ) {
                Text(
                    text = snapshot.abiFallbackNotice!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(8.dp)
                )
            }
        }
        if (!snapshot.lastFallbackReason.isNullOrBlank()) {
            VoiceDiagRow(strings.diagVoiceFallbackLabel, snapshot.lastFallbackReason!!)
        }
        DiagnosticsVoiceCopyButton(strings = strings, snapshot = snapshot, onCopied = onCopied)

        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
        Text(
            text = "${strings.diagVoiceRecentUtterancesTitle} (${snapshot.recentUtterances.size})",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold
        )
        if (snapshot.recentUtterances.isEmpty()) {
            Text(
                text = strings.diagVoiceNoUtterances,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            snapshot.recentUtterances.forEachIndexed { idx, utt ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth().testTag("diag_voice_utterance_$idx")
                ) {
                    Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = utt.textPreview,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        val rtfStr = String.format(Locale.US, "%.2f", utt.rtf)
                        val cacheTag = if (utt.cacheHit) " • ${strings.diagVoiceCacheHitTag}" else ""
                        val reasonPart = if (utt.reason.isNotBlank()) " (${utt.reason})" else ""
                        Text(
                            text = "${utt.voiceId} • synth ${utt.synthesisMs}ms • RTF $rtfStr • start ${utt.startLatencyMs}ms • play ${utt.playbackMs}ms$cacheTag",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text("${utt.status.name}$reasonPart", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        DiagnosticsVoiceTranslitSection(strings = strings, onCopied = onCopied)
    }
}

@Composable
private fun VoiceDiagRow(label: String, value: String) {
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

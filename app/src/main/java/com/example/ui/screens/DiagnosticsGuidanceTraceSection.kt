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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.diagnostics.GuidanceTraceStore
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.i18n.BilingualFormatter

@Composable
fun DiagnosticsGuidanceTraceCard(
    strings: AppStrings,
    language: AppLanguage,
    isParkedForCopy: Boolean,
    onCopied: (String) -> Unit
) {
    val context = LocalContext.current
    val snap by GuidanceTraceStore.snapshot.collectAsStateWithLifecycle()

    DiagCard(title = strings.diagSectionGuidanceTrace, icon = Icons.Filled.Timeline) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("diag_guidance_trace_section"),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.diagGuidanceTraceToggleLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = strings.diagGuidanceTraceToggleSubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = snap.enabled,
                    onCheckedChange = { GuidanceTraceStore.setEnabled(it, sessionLabel = "phone_diag") },
                    modifier = Modifier.testTag("diag_guidance_trace_toggle")
                )
            }

            val countText = String.format(
                strings.diagGuidanceTraceEventCountFormat,
                BilingualFormatter.localizeDigits(snap.records.size.toString(), language),
                BilingualFormatter.localizeDigits(snap.droppedCount.toString(), language),
                snap.sessionId.ifBlank { "—" }
            )
            Text(
                text = countText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = strings.diagGuidanceTracePrivacyNote,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!isParkedForCopy) {
                Text(
                    text = strings.diagGuidanceTraceParkedOnlyNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        val text = GuidanceTraceStore.formatExportText(snap)
                        runCatching {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            clipboard?.setPrimaryClip(ClipData.newPlainText("RahYab Guidance Trace", text))
                        }
                        onCopied(strings.diagGuidanceTraceCopiedToast)
                    },
                    enabled = isParkedForCopy,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("diag_guidance_trace_copy_button")
                ) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(strings.diagGuidanceTraceCopyButton, maxLines = 1)
                }
                OutlinedButton(
                    onClick = { GuidanceTraceStore.clear() },
                    enabled = isParkedForCopy && snap.records.isNotEmpty(),
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("diag_guidance_trace_clear_button")
                ) {
                    Icon(Icons.Filled.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(strings.diagGuidanceTraceClearButton, maxLines = 1)
                }
            }
        }
    }
}

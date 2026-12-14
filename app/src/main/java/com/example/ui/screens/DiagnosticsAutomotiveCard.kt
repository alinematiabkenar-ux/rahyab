package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.RahYabApplication
import com.example.diagnostics.AutomotiveDiagnosticsReport
import com.example.diagnostics.PreDriveCheckStatus
import com.example.diagnostics.PreDriveSelfTestHistoryStore
import com.example.diagnostics.PreDriveSelfTestRunner
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.ui.theme.AlertAmber
import kotlinx.coroutines.launch

/**
 * DRIVE-READY D15: Consolidated Automotive Readiness card with one-tap privacy-safe report copy
 * and an asynchronous local offline Pre-Drive Self-Test.
 */
@Composable
fun DiagnosticsAutomotiveCard(
    reportInput: AutomotiveDiagnosticsReport.Input,
    strings: AppStrings,
    language: AppLanguage,
    onCopied: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var isRunning by remember { mutableStateOf(false) }
    var selfTestReport by remember { mutableStateOf(PreDriveSelfTestHistoryStore.lastReport.value) }

    DiagCard(
        title = strings.diagSectionAutomotiveReadiness,
        icon = Icons.Filled.DirectionsCar
    ) {
        Text(
            text = strings.diagAutomotiveReadinessSubtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = {
                    val reportText = AutomotiveDiagnosticsReport.format(reportInput)
                    runCatching {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("RahYab Automotive Diagnostics", reportText))
                    }
                    onCopied(strings.diagAutomotiveCopiedToast)
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("copy_automotive_diagnostics_button")
            ) {
                Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(strings.diagCopyAutomotiveButton, maxLines = 1)
            }

            OutlinedButton(
                enabled = !isRunning,
                onClick = {
                    val app = context.applicationContext as? RahYabApplication ?: return@OutlinedButton
                    isRunning = true
                    scope.launch {
                        selfTestReport = runCatching { PreDriveSelfTestRunner.run(app) }.getOrNull()?.also { PreDriveSelfTestHistoryStore.record(it) }
                        isRunning = false
                    }
                },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("run_predrive_selftest_button")
            ) {
                if (isRunning) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(strings.diagPreDriveRunning, maxLines = 1)
                } else {
                    Icon(Icons.Filled.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(strings.diagRunPreDriveSelfTestButton, maxLines = 1)
                }
            }
        }

        selfTestReport?.let { report ->
            HorizontalDivider()
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.testTag("predrive_selftest_results")
            ) {
                report.checks.forEach { item ->
                    val badgeLabel = when (item.status) {
                        PreDriveCheckStatus.PASS -> strings.diagStatusPass
                        PreDriveCheckStatus.WARNING -> strings.diagStatusWarning
                        PreDriveCheckStatus.FAIL -> strings.diagStatusFail
                        PreDriveCheckStatus.NOT_TESTED -> strings.diagStatusNotTested
                    }
                    val badgeContainer = when (item.status) {
                        PreDriveCheckStatus.PASS -> MaterialTheme.colorScheme.primaryContainer
                        PreDriveCheckStatus.WARNING -> AlertAmber.copy(alpha = 0.22f)
                        PreDriveCheckStatus.FAIL -> MaterialTheme.colorScheme.errorContainer
                        PreDriveCheckStatus.NOT_TESTED -> MaterialTheme.colorScheme.surfaceVariant
                    }
                    val badgeContent = when (item.status) {
                        PreDriveCheckStatus.PASS -> MaterialTheme.colorScheme.onPrimaryContainer
                        PreDriveCheckStatus.WARNING -> MaterialTheme.colorScheme.onSurface
                        PreDriveCheckStatus.FAIL -> MaterialTheme.colorScheme.onErrorContainer
                        PreDriveCheckStatus.NOT_TESTED -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = item.title(language),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = item.detail(language),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = badgeContainer
                        ) {
                            Text(
                                text = badgeLabel,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = badgeContent,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

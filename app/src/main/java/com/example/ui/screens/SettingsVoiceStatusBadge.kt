package com.example.ui.screens

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import com.example.i18n.AppStrings
import com.example.voice.VoiceSelfTestResult
import com.example.voice.VoiceSelfTestStatus

/** V2/F3: Displays persisted self-test status ("Working", "Not working: <reason>", or "Not working; using <other>"). */
@Composable
fun SettingsVoiceStatusBadge(
    voiceId: String,
    result: VoiceSelfTestResult?,
    strings: AppStrings,
    fallbackVoiceName: String? = null
) {
    if (result == null) return
    val isPass = result.status == VoiceSelfTestStatus.PASS
    val text = when {
        isPass -> strings.voiceStatusWorking
        !fallbackVoiceName.isNullOrBlank() -> strings.voiceStatusNotWorkingUsingFormat.format(fallbackVoiceName)
        else -> strings.voiceStatusNotWorkingFormat.format(result.reason.ifBlank { "unknown" })
    }
    Text(
        text = text, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold,
        color = if (isPass) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
        modifier = Modifier.testTag("voice_selftest_status_$voiceId")
    )
}

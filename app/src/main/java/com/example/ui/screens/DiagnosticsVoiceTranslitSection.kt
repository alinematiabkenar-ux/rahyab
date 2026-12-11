package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.i18n.AppStrings
import com.example.voice.VoiceTranslitDiagnosticsStore

/**
 * T1: Diagnostics > Voice sub-section displaying the last 20 street-name transliterations
 * (original -> Persian) and unknown words handled by fallback rules with a one-tap Copy button.
 */
@Composable
internal fun DiagnosticsVoiceTranslitSection(
    strings: AppStrings,
    onCopied: (String) -> Unit
) {
    val translitSnap by VoiceTranslitDiagnosticsStore.snapshot.collectAsStateWithLifecycle()
    val context = LocalContext.current

    if (translitSnap.recentTransliterations.isEmpty() && translitSnap.unknownWords.isEmpty()) return

    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
    Text(
        text = "${strings.diagVoiceTranslitTitle} (${translitSnap.recentTransliterations.size})",
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold
    )
    translitSnap.recentTransliterations.forEachIndexed { idx, entry ->
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("diag_voice_translit_$idx")
        ) {
            Text(
                text = "${entry.original} \u2192 ${entry.persian}",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
            )
        }
    }

    if (translitSnap.unknownWords.isNotEmpty()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "${strings.diagVoiceUnknownWordsTitle} (${translitSnap.unknownWords.size})",
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = translitSnap.unknownWords.joinToString(", "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("diag_voice_unknown_words_list")
            )
            OutlinedButton(
                onClick = {
                    val clip = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clip?.setPrimaryClip(
                        ClipData.newPlainText("rahyab_unknown_words", VoiceTranslitDiagnosticsStore.formatUnknownWordsForCopy())
                    )
                    onCopied(strings.diagVoiceUnknownWordsCopiedToast)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("diag_voice_copy_unknown_words_button")
            ) {
                Text(strings.diagVoiceCopyUnknownWordsButton)
            }
        }
    }
}

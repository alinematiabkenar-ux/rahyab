package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.filled.Route
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.i18n.BilingualFormatter
import com.example.navigation.RouteCoverageSummary
import java.util.Locale

@Composable
fun DiagnosticsRouteCoverageCard(
    coverage: RouteCoverageSummary?,
    strings: AppStrings,
    language: AppLanguage,
    onCopyRouteAudit: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("diagnostics_route_coverage_card")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Filled.Route, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(
                    text = strings.diagSectionRouteCoverage,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }

            if (coverage == null) {
                Text(
                    text = strings.diagNoRouteForAudit,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                val pctText = BilingualFormatter.localizeDigits(
                    String.format(Locale.US, "%.1f%%", coverage.osmLaneCoveragePct),
                    language
                )
                CoverageRow(label = strings.diagOsmLaneCoveragePctLabel, value = pctText)

                val confText = BilingualFormatter.localizeDigits(
                    "H:${coverage.highConfidenceCount} • M:${coverage.mediumConfidenceCount} • L:${coverage.lowConfidenceCount} • —:${coverage.noLaneAdviceCount}",
                    language
                )
                CoverageRow(label = strings.diagManeuverConfidenceBreakdownLabel, value = confText)

                val exitsText = "${BilingualFormatter.formatNumber(coverage.exitsWithOsmNumberCount, language)} / ${BilingualFormatter.formatNumber(coverage.totalExitsCount, language)}"
                CoverageRow(label = strings.diagExitsWithOsmNumberLabel, value = exitsText)

                OutlinedButton(
                    onClick = onCopyRouteAudit,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("diag_copy_route_audit_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.ContentCopy,
                        contentDescription = strings.diagCopyRouteAuditButton,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(strings.diagCopyRouteAuditButton)
                }
            }
        }
    }
}

@Composable
private fun CoverageRow(label: String, value: String) {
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

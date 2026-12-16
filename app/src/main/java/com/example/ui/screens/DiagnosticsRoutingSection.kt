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
import androidx.compose.material.icons.filled.AltRoute
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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
import com.example.i18n.DistanceUnit
import com.example.navigation.RoutingPackSelfTest
import com.example.navigation.RoutingPackSelfTestResult
import com.example.ui.theme.AlertAmber
import java.util.Locale

/**
 * R5: Diagnostics "Routing" section listing each installed per-state routing pack with its
 * Valhalla tar size, build version, open status, and a one-tap offline self test between
 * fixed coordinates verifying distance, time, and I-5 / motorway usage.
 */
@Composable
fun DiagnosticsRoutingCard(
    installedPacks: List<DiagnosticsPackSnapshot>,
    results: Map<String, RoutingPackSelfTestResult>,
    distanceUnit: DistanceUnit,
    strings: AppStrings,
    language: AppLanguage,
    onRunSelfTest: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)),
        modifier = modifier
            .fillMaxWidth()
            .testTag("diag_routing_card")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.AltRoute,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = strings.diagSectionRouting,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }

            if (installedPacks.isEmpty()) {
                Text(
                    text = strings.diagNoPacksInstalled,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                installedPacks.forEachIndexed { idx, pack ->
                    if (idx > 0) HorizontalDivider()
                    val code = pack.stateCode.lowercase(Locale.US)
                    val res = results[code]
                    val trip = RoutingPackSelfTest.tripForState(code)

                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "${pack.name} (${code.uppercase(Locale.US)})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        RoutingDiagRow(
                            label = strings.diagRoutingTarSizeLabel,
                            value = BilingualFormatter.formatBytes(pack.fileSizes.valhallaBytes, language)
                        )
                        RoutingDiagRow(
                            label = strings.diagBuildVersion,
                            value = pack.buildVersion
                        )
                        val opensValue = when {
                            res?.isCheckingOpen == true -> strings.diagRoutingOpensChecking
                            res?.openedOk == true -> strings.diagYes
                            res?.openedOk == false -> buildString {
                                append(strings.diagNo)
                                if (!res.openError.isNullOrBlank()) append(" (${res.openError})")
                            }
                            else -> strings.diagRoutingNotCheckedYet
                        }
                        RoutingDiagRow(
                            label = strings.diagRoutingOpensLabel,
                            value = opensValue,
                            isError = res?.openedOk == false
                        )

                        if (trip != null) {
                            Text(
                                text = trip.labelEn,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedButton(
                                onClick = { onRunSelfTest(code) },
                                enabled = res?.isRunningSelfTest != true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("diag_routing_self_test_$code")
                            ) {
                                if (res?.isRunningSelfTest == true) {
                                    CircularProgressIndicator(
                                        strokeWidth = 2.dp,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(strings.diagRoutingSelfTestRunning)
                                } else {
                                    Icon(
                                        imageVector = Icons.Filled.PlayArrow,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(strings.diagRoutingRunSelfTest)
                                }
                            }
                        }

                        if (res?.routeSucceeded != null) {
                            val ok = res.routeSucceeded == true
                            val warnNoMotorway = ok && !res.usesI5 && !res.usesMotorway
                            val containerColor = when {
                                !ok -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f)
                                warnNoMotorway -> AlertAmber.copy(alpha = 0.14f)
                                else -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                            }
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = containerColor,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("diag_routing_self_test_result_$code")
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    if (ok) {
                                        val distStr = res.distanceMeters?.let {
                                            BilingualFormatter.formatDistance(it, distanceUnit, language)
                                        } ?: "—"
                                        val durStr = res.durationSeconds?.let {
                                            BilingualFormatter.formatDuration(it, language)
                                        } ?: "—"
                                        Text(
                                            text = "$distStr • $durStr",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        val motorwayValue = if (res.usesI5 || res.usesMotorway) {
                                            if (res.highwaySummary.isNotBlank()) {
                                                "${strings.diagYes} (${res.highwaySummary})"
                                            } else {
                                                strings.diagYes
                                            }
                                        } else {
                                            strings.diagNo
                                        }
                                        RoutingDiagRow(
                                            label = strings.diagRoutingUsesMotorwayLabel,
                                            value = motorwayValue,
                                            isError = warnNoMotorway
                                        )
                                    } else {
                                        Text(
                                            text = res.routeError.orEmpty().ifBlank { strings.diagNo },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RoutingDiagRow(
    label: String,
    value: String,
    isError: Boolean = false
) {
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
            fontWeight = FontWeight.SemiBold,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
        )
    }
}

fun formatRoutingSectionForReport(
    installedPacks: List<DiagnosticsPackSnapshot>,
    results: Map<String, RoutingPackSelfTestResult>,
    distanceUnit: DistanceUnit,
    strings: AppStrings,
    language: AppLanguage
): String = buildString {
    appendLine("[${strings.diagSectionRouting}]")
    if (installedPacks.isEmpty()) {
        appendLine(strings.diagNoPacksInstalled)
    } else {
        installedPacks.forEach { pack ->
            val code = pack.stateCode.lowercase(Locale.US)
            val res = results[code]
            val opensStr = when {
                res?.isCheckingOpen == true -> strings.diagRoutingOpensChecking
                res?.openedOk == true -> strings.diagYes
                res?.openedOk == false -> "${strings.diagNo} (${res.openError.orEmpty()})"
                else -> strings.diagRoutingNotCheckedYet
            }
            appendLine(
                "- ${pack.name} (${code.uppercase(Locale.US)}): " +
                    "${strings.diagRoutingTarSizeLabel}=${BilingualFormatter.formatBytes(pack.fileSizes.valhallaBytes, language)}, " +
                    "${strings.diagBuildVersion}=${pack.buildVersion}, " +
                    "${strings.diagRoutingOpensLabel}=$opensStr"
            )
            if (res?.routeSucceeded == true) {
                val distStr = res.distanceMeters?.let {
                    BilingualFormatter.formatDistance(it, distanceUnit, language)
                } ?: "—"
                val durStr = res.durationSeconds?.let {
                    BilingualFormatter.formatDuration(it, language)
                } ?: "—"
                val mw = if (res.usesI5 || res.usesMotorway) {
                    "${strings.diagYes}${if (res.highwaySummary.isNotBlank()) " (${res.highwaySummary})" else ""}"
                } else {
                    strings.diagNo
                }
                appendLine("  SelfTest: $distStr, $durStr, ${strings.diagRoutingUsesMotorwayLabel}=$mw")
            } else if (res?.routeSucceeded == false) {
                appendLine("  SelfTest: FAIL (${res.routeError.orEmpty()})")
            } else {
                appendLine("  SelfTest: NOT_RUN")
            }
        }
    }
}.trimEnd()

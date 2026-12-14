package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.car.CarViewDiagnosticsSnapshot
import com.example.car.CarViewDiagnosticsStore
import com.example.car.DisplayViewDiag
import com.example.car.VisibilityDisplayStats
import com.example.i18n.AppStrings
import java.util.Locale

/**
 * V8/P9: Dedicated "Car view" / "نمایش نقشه خودرو" diagnostics section with a dedicated Copy button.
 * Separates phone vs car, predicted vs actual clipping, margin vs true clip, and runtime vs test source.
 * Never exports raw geographic coordinates (lat/lon).
 */
@Composable
fun DiagnosticsCarViewCard(
    strings: AppStrings,
    onCopied: (String) -> Unit,
    snapshot: CarViewDiagnosticsSnapshot = CarViewDiagnosticsStore.snapshot(),
    lastSession: com.example.diagnostics.CarSessionRecord? = null,
    language: com.example.i18n.AppLanguage = com.example.i18n.AppLanguage.ENGLISH
) {
    val clipboard = LocalClipboardManager.current
    val report = DiagnosticsCarLastSessionHelper.formatCarViewWithFallback(snapshot, lastSession, strings, language)
    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)),
        modifier = Modifier.fillMaxWidth().testTag("diag_car_view_card")
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.weight(1f)) {
                    Icon(Icons.Filled.DirectionsCar, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text(strings.diagSectionCarView, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = { clipboard.setText(AnnotatedString(report)); onCopied(strings.diagCarViewCopied) },
                    modifier = Modifier.height(48.dp).testTag("diag_copy_car_view_button")
                ) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = strings.diagCopyCarViewButton)
                    Spacer(Modifier.width(6.dp)); Text(strings.diagCopyCarViewButton)
                }
            }
            if (!snapshot.carConnected && lastSession != null) {
                Text(com.example.diagnostics.CarSessionDiagnosticsRecorder.formatHeader(lastSession, strings, language), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                DiagnosticsCarLastSessionHelper.carViewRowsForLastSession(lastSession).forEach { (k, v) -> CarViewKvRow(k, v) }
                CarViewKvRow("Phone map / usable", formatDisplayDims(snapshot.phone))
            } else {
                CarViewKvRow("Measurement source", snapshot.measurementSource.code)
                CarViewKvRow("Car map view", "${snapshot.selectedCarMapView.code} (MATCH_PHONE=${snapshot.matchPhoneActive})")
                CarViewKvRow("Phone viewport source", formatPhoneSource(snapshot))
                CarViewKvRow("Phone map / usable", formatDisplayDims(snapshot.phone))
                CarViewKvRow("Car surface / usable", if (snapshot.carConnected) formatDisplayDims(snapshot.car) else strings.diagCarNotConnected)
                CarViewKvRow("Car stable / visible", "${snapshot.stableArea.formatCompact()} | ${snapshot.visibleArea.formatCompact()}")
                CarViewKvRow("Viewport source", snapshot.viewportFallbackSource.code)
                CarViewKvRow("Phone cam (z/t/b)", formatCam(snapshot.phone)); CarViewKvRow("Car cam (z/t/b)", formatCam(snapshot.car))
                CarViewKvRow("Forward route dist", formatForwardDist(snapshot)); CarViewKvRow("Turn Focus stage", snapshot.turnFocusStage)
                CarViewKvRow("Marker pos (phone/car)", "${formatMarkerPos(snapshot.phone)} | ${formatMarkerPos(snapshot.car)}")
                CarViewKvRow("Min clearance phone", snapshot.phone.minClearance.formatCompact())
                CarViewKvRow("Min clearance car", snapshot.car.minClearance.formatCompact())
                CarViewKvRow("Phone visibility", formatVisStats(snapshot.phone.visibility))
                CarViewKvRow("Car visibility", formatVisStats(snapshot.car.visibility))
                CarViewKvRow("Projection err (avg/max)", formatProjErr(snapshot))
                CarViewKvRow("Lane overlay (phone/car)", formatLaneStatus(snapshot))
                CarViewKvRow("Frame ms (phone/car)", formatFrameStats(snapshot))
            }
        }
    }
}

@Composable
private fun CarViewKvRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(0.42f))
        Spacer(Modifier.width(8.dp))
        Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(0.58f))
    }
}

fun formatCarViewDiagnosticsSection(snapshot: CarViewDiagnosticsSnapshot, strings: AppStrings): String = buildString {
    appendLine("[${strings.diagSectionCarView}]")
    appendLine("Measurement source: ${snapshot.measurementSource.code}")
    appendLine("Selected CarMapView: ${snapshot.selectedCarMapView.code} (MATCH_PHONE=${snapshot.matchPhoneActive})")
    appendLine("Phone viewport source: ${formatPhoneSource(snapshot)}")
    appendLine("Phone display: ${formatDisplayDims(snapshot.phone)}")
    appendLine("Car display: ${if (snapshot.carConnected) formatDisplayDims(snapshot.car) else strings.diagCarNotConnected}")
    appendLine("Car stableArea: ${snapshot.stableArea.formatCompact()}")
    appendLine("Car visibleArea: ${snapshot.visibleArea.formatCompact()}")
    appendLine("Car viewport fallback source: ${snapshot.viewportFallbackSource.code}")
    appendLine("Phone camera (zoom/tilt/bearing): ${formatCam(snapshot.phone)}")
    appendLine("Car camera (zoom/tilt/bearing): ${formatCam(snapshot.car)}")
    appendLine("Visible forward route distance: ${formatForwardDist(snapshot)}")
    appendLine("Turn Focus stage: ${snapshot.turnFocusStage}")
    appendLine("Phone marker screen / usable%: ${formatMarkerPos(snapshot.phone)}")
    appendLine("Car marker screen / usable%: ${formatMarkerPos(snapshot.car)}")
    appendLine("Phone min clearance (safe/actual): ${snapshot.phone.minClearance.formatCompact()} | ${snapshot.phone.minActualMarkerClearance.formatCompact()}")
    appendLine("Car min clearance (safe/actual): ${snapshot.car.minClearance.formatCompact()} | ${snapshot.car.minActualMarkerClearance.formatCompact()}")
    appendLine("Phone visibility (clip/margin/prev/emg/dur): ${formatVisStats(snapshot.phone.visibility)}")
    appendLine("Car visibility (clip/margin/prev/emg/dur): ${formatVisStats(snapshot.car.visibility)}")
    appendLine("Projection prediction error vs MapLibre: ${formatProjErr(snapshot)}")
    appendLine("Lane overlay visibility: ${formatLaneStatus(snapshot)}")
    appendLine("Camera frame timing & dropped frames: ${formatFrameStats(snapshot)}")
}.trimEnd()

private fun formatPhoneSource(s: CarViewDiagnosticsSnapshot): String =
    if (s.phoneFreshnessRejectReason != null && s.phoneViewportSource != com.example.car.PhoneViewportSource.LIVE) {
        "${s.phoneViewportSource.code} (${s.phoneFreshnessRejectReason})"
    } else s.phoneViewportSource.code

private fun formatVisStats(v: VisibilityDisplayStats): String =
    "clip=${v.actualMarkerClippingEvents} marginViol=${v.actualSafetyMarginViolations} " +
        "predUnsafe=${v.predictedUnsafeCandidates} prevented=${v.preventedUnsafeFrames} " +
        "emg=${v.emergencyCorrections} corr/m=${v.correctionsPerMin} maxDur=${v.maxCorrectionDurationMs}ms"

private fun formatDisplayDims(d: DisplayViewDiag): String {
    if (d.mapWidthPx <= 0 || d.mapHeightPx <= 0) return "—"
    return String.format(
        Locale.US, "%dx%d usable=%dx%d pr=%.2f (%s)",
        d.mapWidthPx, d.mapHeightPx, d.usableWidthPx, d.usableHeightPx, d.pixelRatio, d.orientation
    )
}

private fun formatCam(d: DisplayViewDiag): String =
    if (!d.zoom.isFinite()) "—" else String.format(Locale.US, "z=%.2f t=%.1f° b=%.0f°", d.zoom, d.tilt, d.bearing)

private fun formatForwardDist(s: CarViewDiagnosticsSnapshot): String {
    val p = if (s.phone.visibleForwardMeters.isFinite()) String.format(Locale.US, "%.0fm", s.phone.visibleForwardMeters) else "—"
    val c = if (s.car.visibleForwardMeters.isFinite()) String.format(Locale.US, "%.0fm", s.car.visibleForwardMeters) else "—"
    val diff = if (s.forwardDistanceDiffPct.isFinite()) String.format(Locale.US, " (Δ%.1f%%)", s.forwardDistanceDiffPct) else ""
    val relax = if (s.parityRelaxationReason != null) " [${s.parityRelaxationReason}]" else ""
    return "phone=$p, car=$c$diff$relax"
}

private fun formatMarkerPos(d: DisplayViewDiag): String =
    if (!d.markerScreenX.isFinite() || !d.markerScreenY.isFinite()) "—" else String.format(
        Locale.US, "(%.0f,%.0f) [%.0f%%,%.0f%%]", d.markerScreenX, d.markerScreenY, d.markerUsablePctX, d.markerUsablePctY
    )

private fun formatProjErr(s: CarViewDiagnosticsSnapshot): String =
    if (s.projectionSampleCount == 0 || !s.projectionAvgErrorPx.isFinite()) "no samples" else String.format(
        Locale.US, "avg=%.2fpx max=%.2fpx (n=%d)", s.projectionAvgErrorPx, s.projectionMaxErrorPx, s.projectionSampleCount
    )

private fun formatLaneStatus(s: CarViewDiagnosticsSnapshot): String = String.format(
    Locale.US, "phone=%s(>=%.2f) car=%s(>=%.2f)",
    s.phone.laneOverlayVisible, s.phone.laneEffectiveMinZoom, s.car.laneOverlayVisible, s.car.laneEffectiveMinZoom
)

private fun formatFrameStats(s: CarViewDiagnosticsSnapshot): String = String.format(
    Locale.US, "phone=%.1f/%.1fms drop=%d | car=%.1f/%.1fms drop=%d",
    s.phone.avgFrameMs, s.phone.maxFrameMs, s.phone.droppedFrames,
    s.car.avgFrameMs, s.car.maxFrameMs, s.car.droppedFrames
)

package com.example.ui.screens

import com.example.car.CarScreenDiagnosticsSnapshot
import com.example.car.CarViewDiagnosticsSnapshot
import com.example.diagnostics.CarSessionDiagnosticsRecorder
import com.example.diagnostics.CarSessionRecord
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.navigation.CarSyncDiagnosticsSnapshot
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * K1/K2: Builds UI rows and report text for Car Screen, Car View, Car Sync (live vs persisted
 * last car session when disconnected), and the "Last car sessions (summary of up to 5)" section.
 */
object DiagnosticsCarLastSessionHelper {

    fun screenRowsForLastSession(s: CarSessionRecord): List<Pair<String, String>> = listOf(
        "Surface" to "${s.surfaceWidthPx}x${s.surfaceHeightPx} @ ${s.dpi} dpi (ratio ${String.format(Locale.US, "%.2f", s.pixelRatio)})",
        "Car zoom / tilt" to "${s.carZoom?.let { String.format(Locale.US, "%.2f", it) } ?: "—"} / ${s.carTilt?.let { String.format(Locale.US, "%.0f°", it) } ?: "—"}",
        "Visible area" to s.visibleArea,
        "Stable area" to s.stableArea,
        "Car API level" to if (s.carApiLevel > 0) s.carApiLevel.toString() else "—",
        "Top screen" to s.topScreenClass,
        "Last template" to "${s.lastTemplateType} (fallbacks=${s.templateFallbackCount})",
        "Last template error" to (s.lastTemplateError ?: "—")
    )

    fun carViewRowsForLastSession(s: CarSessionRecord): List<Pair<String, String>> = listOf(
        "Car map view" to "${s.selectedCarMapView} (MATCH_PHONE=${s.matchPhoneActive})",
        "Car surface / usable" to String.format(
            Locale.US, "%dx%d usable=%dx%d pr=%.2f",
            s.surfaceWidthPx, s.surfaceHeightPx, s.usableWidthPx, s.usableHeightPx, s.pixelRatio
        ),
        "Car stable / visible" to "${s.stableArea} | ${s.visibleArea}",
        "Viewport source" to s.viewportFallbackSource,
        "Car cam (z/t)" to "${s.carZoom?.let { String.format(Locale.US, "z=%.2f", it) } ?: "—"} ${s.carTilt?.let { String.format(Locale.US, "t=%.1f°", it) } ?: ""}".trim(),
        "Turn Focus entries" to "${s.turnFocusEntries}",
        "Car visibility" to "clip=${s.actualClips} marginViol=${s.marginViolations} guardCorr=${s.guardCorrections} emg=${s.emergencyReframes} maxDur=${s.maxCorrectionDurationMs}ms",
        "Frame ms / dropped" to String.format(Locale.US, "avg=%.1fms worst=%.1fms drop=%d", s.avgFrameMs, s.worstFrameMs, s.droppedFrames)
    )

    fun carSyncRowsForLastSession(s: CarSessionRecord, strings: AppStrings): List<Pair<String, String>> = listOf(
        strings.diagCarSyncOwnerLabel to "${s.currentOwner} (#${s.ownerGeneration})",
        strings.diagCarSyncHandoffsLabel to "${s.ownerChanges}",
        strings.diagCarSyncReroutesLabel to "Phone ${s.reroutesByPhone} • Auto ${s.reroutesByHeadless} • Blocked ${s.reroutesBlocked}",
        strings.diagCarSyncAnimRestartsLabel to "${s.animRestarts}",
        strings.diagCarSyncDupSeqLabel to "${s.dupSeqDropped}",
        strings.diagCarSyncHeadingPosesLabel to "${s.headingOnlyPoses}",
        strings.diagCarSyncApplyLagLabel to "${s.avgCarApplyLagMs} ms / ${s.maxCarApplyLagMs} ms",
        strings.diagCarSyncDivergenceLabel to String.format(Locale.US, "%.1f m / %.1f m", s.avgDivergenceMeters, s.maxDivergenceMeters),
        strings.diagCarSyncGpsProfileLabel to "${s.lastGpsProfile} (changes=${s.gpsProfileChanges})"
    )

    fun formatCarScreenWithFallback(
        diag: CarScreenDiagnosticsSnapshot,
        lastSession: CarSessionRecord?,
        strings: AppStrings,
        language: AppLanguage
    ): String = buildString {
        appendLine("[${strings.diagSectionCarScreen}]")
        if (diag.isConnected || diag.surfaceWidth > 0) {
            appendLine("Connected: ${diag.isConnected}")
            appendLine("Surface: ${diag.surfaceWidth}x${diag.surfaceHeight} @ ${diag.dpi} dpi (pixelRatio=${String.format(Locale.US, "%.2f", diag.pixelRatio)})")
            appendLine("Zoom/Tilt: ${diag.currentZoom?.let { String.format(Locale.US, "%.2f", it) } ?: "—"} / ${diag.currentTilt?.let { String.format(Locale.US, "%.0f°", it) } ?: "—"}")
            appendLine("VisibleArea: ${diag.visibleArea}")
            appendLine("StableArea: ${diag.stableArea}")
            appendLine("CarApiLevel: ${diag.carApiLevel}")
            appendLine("TopScreen: ${diag.topScreenClass}")
            appendLine("LastTemplate: ${diag.lastTemplateType} (routingInfoHadStep=${diag.lastRoutingInfoHadStep ?: "null"})")
            appendLine("LastTemplateError: ${diag.lastTemplateError ?: "none"}")
        } else if (lastSession != null) {
            appendLine(CarSessionDiagnosticsRecorder.formatHeader(lastSession, strings, language))
            screenRowsForLastSession(lastSession).forEach { (k, v) -> appendLine("$k: $v") }
        } else {
            appendLine(strings.diagCarNotConnected)
        }
        appendLine("${strings.diagCarLiveResourcesLabel}: ${com.example.car.CarSessionLifecycleGuard.resourceSummary()}")
    }.trimEnd()

    fun formatCarViewWithFallback(
        snapshot: CarViewDiagnosticsSnapshot,
        lastSession: CarSessionRecord?,
        strings: AppStrings,
        language: AppLanguage
    ): String {
        if (snapshot.carConnected || lastSession == null) {
            return formatCarViewDiagnosticsSection(snapshot, strings)
        }
        return buildString {
            appendLine("[${strings.diagSectionCarView}]")
            appendLine(CarSessionDiagnosticsRecorder.formatHeader(lastSession, strings, language))
            carViewRowsForLastSession(lastSession).forEach { (k, v) -> appendLine("$k: $v") }
            appendLine("Phone display: ${snapshot.phone.mapWidthPx}x${snapshot.phone.mapHeightPx} pr=${String.format(Locale.US, "%.2f", snapshot.phone.pixelRatio)}")
        }.trimEnd()
    }

    fun formatCarSyncWithFallback(
        liveSnap: CarSyncDiagnosticsSnapshot,
        lastSession: CarSessionRecord?,
        strings: AppStrings,
        language: AppLanguage
    ): String = buildString {
        appendLine("[${strings.diagSectionCarSync}]")
        if (liveSnap.carSessionConnected || lastSession == null) {
            appendLine("Connected: ${liveSnap.carSessionConnected}")
            appendLine("Owner: ${liveSnap.currentOwner} (gen=${liveSnap.ownerGeneration}, handoffs=${liveSnap.handoffCount})")
            appendLine("Reroutes: phone=${liveSnap.reroutesByPhone}, headless=${liveSnap.reroutesByHeadless}, blocked=${liveSnap.reroutesBlocked}")
            appendLine("Car anim restarts/min: ${liveSnap.carAnimRestartsPerMin}, dupSeqDropped=${liveSnap.carDupSeqDropped}, headingOnly=${liveSnap.headingOnlyPoses}")
            appendLine("Car apply lag: avg=${liveSnap.avgCarApplyLagMs}ms, max=${liveSnap.maxCarApplyLagMs}ms")
            appendLine(String.format(Locale.US, "Phone-car divergence: avg=%.1fm, max=%.1fm", liveSnap.avgDivergenceMeters, liveSnap.maxDivergenceMeters))
            appendLine("GPS profile: ${liveSnap.activeGpsProfile}")
            if (liveSnap.recentEvents.isNotEmpty()) {
                appendLine("Recent sync events (${liveSnap.recentEvents.size}, last 8):")
                liveSnap.recentEvents.take(8).forEach { ev -> appendLine("  [${ev.elapsedMs}ms] ${ev.type}: ${ev.detail}") }
            }
        } else {
            appendLine(CarSessionDiagnosticsRecorder.formatHeader(lastSession, strings, language))
            carSyncRowsForLastSession(lastSession, strings).forEach { (k, v) -> appendLine("$k: $v") }
        }
    }.trimEnd()

    fun formatLastCarSessionsSection(
        sessions: List<CarSessionRecord>,
        strings: AppStrings,
        language: AppLanguage
    ): String = buildString {
        appendLine("[${strings.diagSectionLastCarSessions}]")
        if (sessions.isEmpty()) {
            appendLine(strings.diagNoLastCarSessions)
        } else {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            sessions.take(CarSessionDiagnosticsRecorder.MAX_SESSIONS).forEachIndexed { idx, s ->
                val ended = fmt.format(Date(s.endTimeMs))
                val dur = CarSessionDiagnosticsRecorder.formatCompactDuration(s.durationMs, language)
                appendLine(
                    "${idx + 1}. ended=$ended dur=$dur surface=${s.surfaceWidthPx}x${s.surfaceHeightPx} " +
                        "view=${s.selectedCarMapView} lag=${s.avgCarApplyLagMs}/${s.maxCarApplyLagMs}ms " +
                        "div=${String.format(Locale.US, "%.1f/%.1fm", s.avgDivergenceMeters, s.maxDivergenceMeters)} " +
                        "clips=${s.actualClips} marginViol=${s.marginViolations} guard=${s.guardCorrections} " +
                        "emg=${s.emergencyReframes} tf=${s.turnFocusEntries} drop=${s.droppedFrames} " +
                        "worstFrame=${String.format(Locale.US, "%.1fms", s.worstFrameMs)} " +
                        "reroutes=${s.reroutesByPhone}/${s.reroutesByHeadless}/${s.reroutesBlocked} " +
                        "ownerChg=${s.ownerChanges} gpsChg=${s.gpsProfileChanges} tplFallback=${s.templateFallbackCount}"
                )
            }
        }
    }.trimEnd()
}

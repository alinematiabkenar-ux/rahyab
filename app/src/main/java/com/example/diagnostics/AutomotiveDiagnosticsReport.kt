package com.example.diagnostics

import android.os.Build
import com.example.BuildConfig
import com.example.car.CarScreenDiagnosticsSnapshot
import com.example.car.CarViewDiagnosticsSnapshot
import com.example.data.preferences.UserSettings
import com.example.navigation.ActiveNavigationState
import com.example.navigation.CarSyncDiagnosticsSnapshot
import com.example.navigation.GpsFix
import com.example.navigation.LastRouteDiagnostics
import com.example.navigation.LocationReadinessState
import com.example.navigation.RoutingPackSelfTestResult
import com.example.navigation.VoiceGuidanceManager
import com.example.service.NavigationForegroundService
import com.example.ui.screens.DiagnosticsPackSnapshot
import com.example.voice.OfflineVoiceDiagnosticsSnapshot
import java.util.Locale

/**
 * Privacy-safe consolidated Automotive Readiness Report (DRIVE-READY D15).
 *
 * Includes all 18 automotive readiness dimensions while strictly excluding raw GPS
 * coordinates, saved home/work addresses, API keys, tokens, or credentials.
 */
object AutomotiveDiagnosticsReport {

    data class Input(
        val settings: UserSettings,
        val installedPacks: List<DiagnosticsPackSnapshot>,
        val routingSelfTests: Map<String, RoutingPackSelfTestResult>,
        val lastRoute: LastRouteDiagnostics?,
        val gpsFix: GpsFix?,
        val locationReadiness: LocationReadinessState,
        val hasFineLocationPermission: Boolean,
        val navState: ActiveNavigationState,
        val ttsInfo: VoiceGuidanceManager.TtsDiagnosticsInfo,
        val voiceDiag: OfflineVoiceDiagnosticsSnapshot,
        val carScreenDiag: CarScreenDiagnosticsSnapshot,
        val carViewDiag: CarViewDiagnosticsSnapshot,
        val carSyncDiag: CarSyncDiagnosticsSnapshot,
        val recentErrorLines: List<String>,
        val isForegroundServiceRunning: Boolean = NavigationForegroundService.isRunning(),
        val nowMs: Long = System.currentTimeMillis(),
        val usedHeapMb: Long = defaultUsedHeapMb(),
        val maxHeapMb: Long = defaultMaxHeapMb()
    )

    fun format(input: Input): String {
        val sb = StringBuilder()
        val buildType = if (BuildConfig.DEBUG) "DEBUG" else "RELEASE"
        val s = input.settings
        val cv = input.carViewDiag
        val cs = input.carSyncDiag
        val csc = input.carScreenDiag
        val nav = input.navState

        sb.appendLine("=== RahYab Automotive Readiness Report ===")
        // 1. App version & build type
        sb.appendLine("1. App: ${BuildConfig.VERSION_NAME} (code=${BuildConfig.VERSION_CODE}, $buildType)")
        // 2. Android OS & device
        sb.appendLine("2. Device: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        // 3. Language & units
        sb.appendLine("3. Locale: UI=${s.language.code}, VoiceOverride=${s.voiceConfig.voiceLanguageOverride.name}, Units=${s.distanceUnit.name}")
        // 4. Offline packs
        if (input.installedPacks.isEmpty()) {
            sb.appendLine("4. Offline Packs: NONE installed")
        } else {
            val packSummary = input.installedPacks.joinToString("; ") { p ->
                val sz = p.fileSizes
                val integrity = if (sz.pmtilesBytes > 0L && sz.valhallaBytes > 0L && sz.placesDbBytes > 0L) "COMPLETE" else "INCOMPLETE"
                "${p.stateCode.uppercase()}(v=${p.buildVersion}, $integrity, extras=${if (sz.extrasDbBytes > 0L) "yes" else "no"})"
            }
            sb.appendLine("4. Offline Packs (${input.installedPacks.size}): $packSummary")
        }
        // 5. Routing engine
        val routeStatus = input.lastRoute?.let { r ->
            "pack=${r.routingPackCode ?: "?"} time=${r.routingTimeMs}ms maneuvers=${r.maneuverCount} trace=${r.traceAttributesEnriched}(${r.traceMethod}/${r.traceStatus})"
        } ?: "idle"
        val selfTestSummary = if (input.routingSelfTests.isEmpty()) "not_run" else {
            input.routingSelfTests.entries.joinToString(",") { (k, v) ->
                "${k.uppercase()}=${formatRoutingSelfTestVerdict(v.routeSucceeded)}"
            }
        }
        sb.appendLine("5. Routing: $routeStatus | selfTests=$selfTestSummary")
        // 6. Voice engine
        val vd = input.voiceDiag
        val tts = input.ttsInfo
        val voiceFallback = vd.lastFallbackReason?.takeIf { it.isNotBlank() } ?: "none"
        sb.appendLine(
            "6. Voice: enabled=${s.voiceGuidanceEnabled} engine=${vd.activeEngine} voice=${vd.activeVoiceLabel} " +
                "sysInit=${tts.isInitialized} faSys=${tts.isPersianInstalled} enSys=${tts.isEnglishUsInstalled} " +
                "utterances=${vd.recentUtterances.size} fallback=${sanitizeLine(voiceFallback)}"
        )
        // 7. GPS readiness (NO raw coordinates)
        val gpsAgeSec = input.gpsFix?.let { ((input.nowMs - it.timestampMs).coerceAtLeast(0L) / 1000L) }
        val gpsAcc = input.gpsFix?.let { String.format(Locale.US, "%.1fm", it.accuracyMeters) } ?: "—"
        val gpsProv = input.gpsFix?.provider?.ifBlank { "unknown" } ?: "none"
        sb.appendLine(
            "7. GPS: readiness=${input.locationReadiness.name} finePerm=${input.hasFineLocationPermission} " +
                "provider=$gpsProv acc=$gpsAcc age=${gpsAgeSec?.let { "${it}s" } ?: "—"} profile=${cs.activeGpsProfile}"
        )
        // 8. Navigation owner & handoffs
        sb.appendLine("8. Owner: ${cs.currentOwner} (gen=${cs.ownerGeneration}, handoffs=${cs.handoffCount}, navigating=${nav.isNavigating})")
        // 9. Reroute counts
        sb.appendLine("9. Reroutes: phone=${cs.reroutesByPhone} headless=${cs.reroutesByHeadless} blocked=${cs.reroutesBlocked}")
        // 10. Android Auto connection & surface/areas
        sb.appendLine(
            "10. AndroidAuto: connected=${cv.carConnected} api=${csc.carApiLevel} " +
                "surface=${cv.car.mapWidthPx}x${cv.car.mapHeightPx} usable=${cv.car.usableWidthPx}x${cv.car.usableHeightPx} " +
                "stable=${cv.stableArea.formatCompact()} visible=${cv.visibleArea.formatCompact()} " +
                "fallback=${cv.viewportFallbackSource.code} top=${csc.topScreenClass}"
        )
        // 11. Car Map View & Phone Viewport source
        sb.appendLine(
            "11. CarMapView: mode=${cv.selectedCarMapView.name} matchPhone=${cv.matchPhoneActive} " +
                "phoneViewportSrc=${cv.phoneViewportSource.code} relax=${cv.parityRelaxationReason ?: "none"}"
        )
        // 12. Camera zoom, tilt, forward distance
        sb.appendLine(
            "12. Camera: phone(z=${fmtOpt(cv.phone.zoom)} t=${fmtOpt(cv.phone.tilt)} fwd=${fmtOpt(cv.phone.visibleForwardMeters)}m) " +
                "car(z=${fmtOpt(cv.car.zoom)} t=${fmtOpt(cv.car.tilt)} fwd=${fmtOpt(cv.car.visibleForwardMeters)}m) " +
                "diff=${fmtOpt(cv.forwardDistanceDiffPct)}%"
        )
        // 13. Turn Focus stage & camera distance setting
        sb.appendLine("13. TurnFocus: enabled=${s.turnFocusModeEnabled} stage=${cv.turnFocusStage} cityDist=${s.turnFocusCityDistanceMeters}m hwyDist=${s.turnFocusHighwayDistanceMeters}m")
        // 14. Lane guidance & blue lane visibility
        val laneSrc = nav.currentManeuver?.laneSource?.name ?: "NONE"
        sb.appendLine(
            "14. Lanes: onMap=${s.laneHighlightOnMapEnabled} color=${s.laneHighlightColor.name} " +
                "phoneVisible=${cv.phone.laneOverlayVisible} carVisible=${cv.car.laneOverlayVisible} " +
                "carMinZ=${String.format(Locale.US, "%.1f", cv.car.laneEffectiveMinZoom)} source=$laneSrc"
        )
        // 15. Vehicle marker visibility telemetry
        val pv = cv.phone.visibility
        val cvVis = cv.car.visibility
        sb.appendLine(
            "15. MarkerVisibility: source=${cv.measurementSource.code} " +
                "phone(visible=${cv.phoneMapVisible}, prevented=${pv.preventedUnsafeFrames}, marginViol=${pv.actualSafetyMarginViolations}, clip=${pv.actualMarkerClippingEvents}, emerg=${pv.emergencyCorrections}, maxCorr=${pv.maxCorrectionDurationMs}ms) " +
                "car(prevented=${cvVis.preventedUnsafeFrames}, marginViol=${cvVis.actualSafetyMarginViolations}, clip=${cvVis.actualMarkerClippingEvents}, emerg=${cvVis.emergencyCorrections}, maxCorr=${cvVis.maxCorrectionDurationMs}ms)"
        )
        // 16. Frame timing & sync performance
        sb.appendLine(
            "16. Performance: phoneFrame(avg=${fmtFloat(cv.phone.avgFrameMs)}ms max=${fmtFloat(cv.phone.maxFrameMs)}ms drop=${cv.phone.droppedFrames}) " +
                "carFrame(avg=${fmtFloat(cv.car.avgFrameMs)}ms max=${fmtFloat(cv.car.maxFrameMs)}ms drop=${cv.car.droppedFrames}) " +
                "animRestarts/m=${cs.carAnimRestartsPerMin} dupPosesDropped=${cs.carDupSeqDropped} carLagAvg=${cs.avgCarApplyLagMs}ms"
        )
        // 17. Memory & Foreground Service
        sb.appendLine("17. Runtime: heap=${input.usedHeapMb}/${input.maxHeapMb}MB fgsRunning=${input.isForegroundServiceRunning}")
        // 18. Recent crash/error summary (sanitized)
        val sanitizedErrors = input.recentErrorLines.takeLast(5).map { sanitizeLine(it) }
        if (sanitizedErrors.isEmpty()) {
            sb.appendLine("18. Errors: 0 recent errors")
        } else {
            sb.appendLine("18. Errors (${input.recentErrorLines.size} total, last ${sanitizedErrors.size}):")
            sanitizedErrors.forEach { sb.appendLine("   - $it") }
        }
        return sb.toString().trimEnd()
    }

    fun formatRoutingSelfTestVerdict(routeSucceeded: Boolean?): String = when (routeSucceeded) {
        true -> "PASS"
        false -> "FAIL"
        null -> "NOT_RUN"
    }

    private val COORD_PATTERN = Regex("""-?\d{1,2}\.\d{4,}\s*,\s*-?\d{1,3}\.\d{4,}""")
    private val SECRET_PATTERN = Regex("""(?i)(api[_-]?key|token|secret|password|bearer)\s*[:=]\s*\S+""")

    fun sanitizeLine(raw: String): String =
        raw.replace(COORD_PATTERN, "[redacted-coord]")
            .replace(SECRET_PATTERN, "$1=[redacted]")
            .replace('\n', ' ')
            .trim()
            .take(180)

    private fun fmtOpt(v: Double): String = if (v.isFinite()) String.format(Locale.US, "%.1f", v) else "—"
    private fun fmtFloat(v: Float): String = if (v.isFinite() && v > 0f) String.format(Locale.US, "%.1f", v) else "0.0"

    private fun defaultUsedHeapMb(): Long {
        val rt = Runtime.getRuntime()
        return ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).coerceAtLeast(0L)
    }

    private fun defaultMaxHeapMb(): Long =
        (Runtime.getRuntime().maxMemory() / (1024L * 1024L)).coerceAtLeast(1L)
}

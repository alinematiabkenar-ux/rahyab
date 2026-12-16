package com.example.ui.screens

import android.hardware.SensorManager
import android.os.Build
import com.example.BuildConfig
import com.example.car.CarScreenDiagnosticsSnapshot
import com.example.car.CarViewDiagnosticsSnapshot
import com.example.car.CarViewDiagnosticsStore
import com.example.data.local.WrongExitReportEntity
import com.example.data.local.WrongLaneReportEntity
import com.example.data.preferences.UserSettings
import com.example.diagnostics.AutomotiveDiagnosticsReport
import com.example.diagnostics.CarSessionDiagnosticsRecorder
import com.example.diagnostics.CarSessionRecord
import com.example.diagnostics.PersistedRouteDiagnosticsRecord
import com.example.diagnostics.PreDriveSelfTestHistoryStore
import com.example.diagnostics.PreDriveSelfTestReport
import com.example.diagnostics.RouteDiagnosticsHistoryStore
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.i18n.BilingualFormatter
import com.example.i18n.DistanceUnit
import com.example.map.MapDisplayDiagnosticsSnapshot
import com.example.navigation.ActiveNavigationState
import com.example.navigation.CarSyncDiagnosticsSnapshot
import com.example.navigation.CarSyncDiagnosticsStore
import com.example.navigation.GoreCueTimingRecord
import com.example.navigation.GpsFix
import com.example.navigation.LaneVoiceLogEntry
import com.example.navigation.LaneVoiceLogStore
import com.example.navigation.LastRouteDiagnostics
import com.example.navigation.LocationReadinessState
import com.example.navigation.RoutingPackSelfTestResult
import com.example.navigation.VoiceGuidanceManager
import com.example.voice.OfflineVoiceDiagnosticsSnapshot
import com.example.voice.VoiceDiagnosticsStore
import com.example.voice.VoiceSelfTestResult
import com.example.voice.VoiceTranslitDiagnosticsStore
import com.example.voice.VoiceUtteranceStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * K2: Builds the single unified "Copy all" diagnostics report containing every required section
 * in the exact K2 order, both when Android Auto is connected and when disconnected.
 */
object DiagnosticsFullReportBuilder {

    data class Input(
        val strings: AppStrings,
        val language: AppLanguage,
        val settings: UserSettings = UserSettings(),
        val installedPacks: List<DiagnosticsPackSnapshot> = emptyList(),
        val gpsFix: GpsFix? = null,
        val nowMs: Long = System.currentTimeMillis(),
        val hasFineLocationPermission: Boolean = false,
        val locationReadiness: LocationReadinessState = LocationReadinessState.WAITING_FOR_GPS,
        val compassHeadingDegrees: Float? = null,
        val compassSensorAccuracy: Int = SensorManager.SENSOR_STATUS_NO_CONTACT,
        val navState: ActiveNavigationState = ActiveNavigationState(),
        val lastRoute: LastRouteDiagnostics? = null,
        val persistedRoutes: List<PersistedRouteDiagnosticsRecord> = RouteDiagnosticsHistoryStore.routes.value,
        val ttsInfo: VoiceGuidanceManager.TtsDiagnosticsInfo = VoiceGuidanceManager.TtsDiagnosticsInfo(),
        val voiceDiag: OfflineVoiceDiagnosticsSnapshot = VoiceDiagnosticsStore.snapshot.value,
        val voiceSelfTestResult: VoiceSelfTestResult? = null,
        val unknownStreetWordsCount: Int = VoiceTranslitDiagnosticsStore.snapshot.value.unknownWords.size,
        val errorLines: List<String> = emptyList(),
        val lastMapUpdateCheckEpochMs: Long = 0L,
        val lastMapUpdateCheckResult: String = "",
        val parkedCarTimeEpochMs: Long? = null,
        val parkedCarAccuracyMeters: Float? = null,
        val speedLimitSource: String = "none",
        val currentManeuverLaneSource: String = "NONE",
        val currentManeuverExitInfoSource: String = "NONE",
        val exitGoreCues: List<GoreCueTimingRecord> = emptyList(),
        val wrongLaneReports: List<WrongLaneReportEntity> = emptyList(),
        val wrongExitReports: List<WrongExitReportEntity> = emptyList(),
        val carScreenDiag: CarScreenDiagnosticsSnapshot = CarScreenDiagnosticsSnapshot(),
        val carViewDiag: CarViewDiagnosticsSnapshot = CarViewDiagnosticsStore.snapshot(),
        val carSyncDiag: CarSyncDiagnosticsSnapshot = CarSyncDiagnosticsStore.snapshot.value,
        val carSessions: List<CarSessionRecord> = CarSessionDiagnosticsRecorder.sessions.value,
        val preDriveSelfTest: PreDriveSelfTestReport? = PreDriveSelfTestHistoryStore.lastReport.value,
        val routingSelfTests: Map<String, RoutingPackSelfTestResult> = emptyMap(),
        val distanceUnit: DistanceUnit = DistanceUnit.IMPERIAL,
        val laneVoiceLogs: List<LaneVoiceLogEntry> = emptyList(),
        val mapDisplayDiag: MapDisplayDiagnosticsSnapshot = MapDisplayDiagnosticsSnapshot(),
        val processExits: List<com.example.util.ProcessExitRecord> = com.example.util.ProcessExitRecorder.records.value,
        val memoryTrimEvents: List<com.example.util.MemoryTrimEvent> = com.example.util.MemoryPressureManager.events.value,
        val mainThreadStalls: List<com.example.util.MainThreadStallRecord> = com.example.util.MainThreadStallWatchdog.records.value,
        val carAttempts: List<com.example.car.CarAttemptRecord> = com.example.car.CarSessionAttemptLog.attempts.value
    )

    fun build(input: Input): String = buildString {
        val s = input.strings
        val lang = input.language
        val lastCarSession = input.carSessions.firstOrNull()
        val effectiveRoute = input.lastRoute ?: input.persistedRoutes.firstOrNull()?.toLastRouteDiagnostics()

        appendLine("=== ${s.appName} — ${s.diagnosticsTitle} ===")
        appendLine()

        // 1. App & Device
        appendLine("[${s.diagSectionAppDevice}]")
        appendLine("${s.appVersionLabel}: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("${s.diagAndroidVersion}: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        appendLine("${s.diagPhoneModel}: ${Build.MANUFACTURER} ${Build.MODEL}".trim())
        appendLine()

        // 1a. Process exits (R1)
        appendLine(com.example.util.ProcessExitRecorder.formatSectionForReport(input.processExits, s, lang))
        appendLine()

        // 2. Automotive readiness (with the last pre-drive self-test result and time)
        appendLine("[${s.diagSectionAutomotiveReadiness}]")
        appendLine(formatPreDriveSummary(input.preDriveSelfTest, s, lang))
        appendLine(
            AutomotiveDiagnosticsReport.format(
                AutomotiveDiagnosticsReport.Input(
                    settings = input.settings,
                    installedPacks = input.installedPacks,
                    routingSelfTests = input.routingSelfTests,
                    lastRoute = effectiveRoute,
                    gpsFix = input.gpsFix,
                    locationReadiness = input.locationReadiness,
                    hasFineLocationPermission = input.hasFineLocationPermission,
                    navState = input.navState,
                    ttsInfo = input.ttsInfo,
                    voiceDiag = input.voiceDiag,
                    carScreenDiag = input.carScreenDiag,
                    carViewDiag = input.carViewDiag,
                    carSyncDiag = input.carSyncDiag,
                    recentErrorLines = input.errorLines,
                    nowMs = input.nowMs
                )
            )
        )
        appendLine()

        // 3. Car screen (live or last session)
        appendLine(DiagnosticsCarLastSessionHelper.formatCarScreenWithFallback(input.carScreenDiag, lastCarSession, s, lang))
        appendLine()

        // 3a. Car connection attempts (C1)
        appendLine(formatCarAttemptsForReport(input.carAttempts, s, lang))
        appendLine()

        // 4. Car view (live or last session)
        appendLine(DiagnosticsCarLastSessionHelper.formatCarViewWithFallback(input.carViewDiag, lastCarSession, s, lang))
        appendLine()

        // 5. Car sync (live or last session)
        appendLine(DiagnosticsCarLastSessionHelper.formatCarSyncWithFallback(input.carSyncDiag, lastCarSession, s, lang))
        appendLine()

        // 6. Last car sessions (summary of up to 5)
        appendLine(DiagnosticsCarLastSessionHelper.formatLastCarSessionsSection(input.carSessions, s, lang))
        appendLine()

        // 7. Map display
        appendLine(formatMapDisplayDiagnosticsSection(input.settings, input.mapDisplayDiag, s, lang))
        appendLine()

        // 8. Installed Map Packs
        appendLine("[${s.diagSectionPacks}]")
        if (input.installedPacks.isEmpty()) {
            appendLine(s.diagNoPacksInstalled)
        } else {
            input.installedPacks.forEach { p ->
                appendLine("- ${p.name} (${p.stateCode.uppercase()}): ${s.diagBuildVersion}=${p.buildVersion}, ${s.diagPlacesSource}=${p.placesSource}")
                appendLine("  PMTiles=${BilingualFormatter.formatBytes(p.fileSizes.pmtilesBytes, lang)}, Valhalla=${BilingualFormatter.formatBytes(p.fileSizes.valhallaBytes, lang)}, PlacesDB=${BilingualFormatter.formatBytes(p.fileSizes.placesDbBytes, lang)}")
            }
        }
        appendLine("${s.diagLastUpdateCheckTime}: ${formatTimestamp(input.lastMapUpdateCheckEpochMs, s, lang)}")
        appendLine("${s.diagLastUpdateCheckResult}: ${input.lastMapUpdateCheckResult.ifBlank { s.diagNeverChecked }}")
        appendLine()

        // 9. Routing
        appendLine(formatRoutingSectionForReport(input.installedPacks, input.routingSelfTests, input.distanceUnit, s, lang))
        appendLine()

        // 10. GPS & Compass
        appendLine("[${s.diagSectionGpsCompass}]")
        val fix = input.gpsFix
        if (fix == null) {
            appendLine(s.diagNoGpsFix)
        } else {
            val ageSec = (input.nowMs - fix.timestampMs).coerceAtLeast(0L) / 1000L
            appendLine("${s.diagGpsAccuracy}: ${String.format(Locale.US, "%.1f m", fix.accuracyMeters)}")
            appendLine("${s.diagGpsProvider}: ${fix.provider.ifBlank { "unknown" }}")
            appendLine("${s.diagGpsFixAge}: ${ageSec} s")
        }
        appendLine("${s.diagPreciseLocation}: ${if (input.hasFineLocationPermission) s.diagGranted else s.diagNotGranted}")
        appendLine("${s.diagCompassHeading}: ${input.compassHeadingDegrees?.let { "${it.toInt()}°" } ?: "—"}")
        appendLine("${s.diagCompassAccuracy}: ${sensorAccuracyName(input.compassSensorAccuracy, s)}")
        appendLine()

        // 11. Last Calculated Route
        appendLine("[${s.diagSectionLastRoute}]")
        if (effectiveRoute == null) {
            appendLine(s.diagNoRouteYet)
        } else {
            appendLine("${s.diagRouteSourceLabel}: ${effectiveRoute.routeSource}")
            appendLine("${s.diagRoutingPackLabel}: ${effectiveRoute.routingPackCode?.uppercase(Locale.US) ?: "—"}")
            appendLine("${s.diagManeuversCount}: ${effectiveRoute.maneuverCount}")
            appendLine("${s.diagManeuversWithLanes}: ${effectiveRoute.maneuversWithLaneDataCount}/${effectiveRoute.maneuverCount}")
            appendLine("${s.diagShapeSpeedLimits}: ${effectiveRoute.shapePointsWithSpeedLimitCount}/${effectiveRoute.totalShapePoints}")
            appendLine("${s.diagRoutingTimeMs}: ${effectiveRoute.routingTimeMs} ms")
            val reasonPart = effectiveRoute.traceFailureReason?.takeIf { it.isNotBlank() }?.let { ", reason=${AutomotiveDiagnosticsReport.sanitizeLine(it)}" }.orEmpty()
            appendLine("${s.diagTraceResultLabel}: ${effectiveRoute.traceMethod} (status=${effectiveRoute.traceStatus}, enriched=${effectiveRoute.traceAttributesEnriched}, ${s.diagTraceFailuresLabel}=${effectiveRoute.traceFailureCount}$reasonPart)")
            val chunkDetail = effectiveRoute.traceChunkSummary?.takeIf { it.isNotBlank() }?.let { AutomotiveDiagnosticsReport.sanitizeLine(it) }
            val chunkLine = if (chunkDetail != null) {
                "${s.diagTraceChunksLabel} (${effectiveRoute.traceChunkCount}): $chunkDetail"
            } else {
                "${s.diagTraceChunksLabel} (${effectiveRoute.traceChunkCount})"
            }
            appendLine(chunkLine)
            if (!effectiveRoute.sanityWarning.isNullOrBlank()) {
                appendLine("${s.diagRoutingSanityWarningLabel}: ${effectiveRoute.sanityWarning}")
            }
        }
        val effectiveSpeedSrc = if (input.speedLimitSource != "none") input.speedLimitSource else (effectiveRoute?.speedLimitSource ?: "none")
        val effectiveLaneSrc = if (input.currentManeuverLaneSource != "NONE") input.currentManeuverLaneSource else (effectiveRoute?.laneSource ?: "NONE")
        val effectiveExitSrc = if (input.currentManeuverExitInfoSource != "NONE") input.currentManeuverExitInfoSource else (effectiveRoute?.exitInfoSource ?: "NONE")
        appendLine("${s.diagSpeedLimitSourceLabel}: $effectiveSpeedSrc")
        appendLine("${s.diagLaneSourceLabel}: $effectiveLaneSrc")
        appendLine("${s.diagExitInfoSourceLabel}: $effectiveExitSrc")
        appendLine("${s.diagExitGoreCueDistancesLabel}: ${if (input.exitGoreCues.isEmpty()) s.diagNoExitGoreCues else input.exitGoreCues.joinToString("; ") { it.formatCompact() }}")
        if (input.persistedRoutes.size > 1) {
            appendLine("Recent routes (${input.persistedRoutes.size}):")
            input.persistedRoutes.take(RouteDiagnosticsHistoryStore.MAX_ROUTES).forEachIndexed { idx, r ->
                appendLine("  ${idx + 1}. src=${r.routeSource} trace=${r.traceMethod}/${r.traceStatus}(fail=${r.traceFailureCount}) spd=${r.speedLimitSource} lane=${r.laneSource} exit=${r.exitInfoSource} time=${r.routingTimeMs}ms")
            }
        }
        appendLine()

        // 12. Built-in voice status
        appendLine("[${s.diagSectionBuiltInVoiceStatus}]")
        val vc = input.settings.voiceConfig
        val vd = input.voiceDiag
        appendLine("Selected voice: ${vc.selectedPersianVoiceId} (engine=${vd.activeEngine}, active=${vd.activeVoiceLabel}, mode=${vc.engineMode.code})")
        val stRes = input.voiceSelfTestResult
        appendLine("Self-test result: ${stRes?.let { "${it.status.name} (${it.reason.ifBlank { "ok" }})" } ?: "not_run"}")
        val synthErrors = vd.recentUtterances.filter {
            it.status == VoiceUtteranceStatus.FAILED || it.status == VoiceUtteranceStatus.FALLBACK_SYSTEM_TTS
        }.take(5)
        appendLine(
            "Last synthesis errors (${synthErrors.size}): " +
                if (synthErrors.isEmpty()) "none"
                else synthErrors.joinToString("; ") { "${it.status.name}:${it.reason.ifBlank { it.voiceId }}" }
        )
        if (!vd.lastFallbackReason.isNullOrBlank()) appendLine("Last fallback: ${vd.lastFallbackReason}")
        appendLine("Street-name mode: ${vc.persianStreetNameMode.code}")
        appendLine("Dictionary: ${VoiceDiagnosticsStore.formatDictionaryStatus(vd)}")
        appendLine("Pre-render cache hits: ${vd.prerenderCacheHits}")
        appendLine("Unknown street words count: ${input.unknownStreetWordsCount}")
        appendLine()

        // 13. TTS
        appendLine("[${s.diagSectionTts}]")
        val tts = input.ttsInfo
        appendLine("${s.diagPersianTtsEngine}: ${tts.persianEngineLabel.ifBlank { tts.persianEnginePackage.ifBlank { tts.engineLabel.ifBlank { tts.enginePackage.ifBlank { "—" } } } }}")
        appendLine("${s.diagEnglishTtsEngine}: ${tts.englishEngineLabel.ifBlank { tts.englishEnginePackage.ifBlank { tts.engineLabel.ifBlank { tts.enginePackage.ifBlank { "—" } } } }}")
        appendLine("${s.diagPersianVoiceStatus}: ${s.diagAvailableLabel}=${yn(tts.isPersianAvailable, s)}, ${s.diagInstalledLabel}=${yn(tts.isPersianInstalled, s)}")
        appendLine("${s.diagEnglishVoiceStatus}: ${s.diagAvailableLabel}=${yn(tts.isEnglishUsAvailable, s)}, ${s.diagInstalledLabel}=${yn(tts.isEnglishUsInstalled, s)}")
        appendLine()

        // 14. Lane reports
        appendLine(formatLaneReportsForCopyAll(input.wrongLaneReports, s))
        appendLine()

        // 15. Lane voice log
        appendLine("[${s.diagSectionLaneVoiceLog}]")
        appendLine(LaneVoiceLogStore.formatLogText(input.laneVoiceLogs))
        appendLine()

        // 16. Exit reports
        appendLine(formatExitReportsForCopyAll(input.wrongExitReports, s))
        appendLine()

        // 17. Memory trim events (R2)
        appendLine(com.example.util.MemoryPressureManager.formatSectionForReport(input.memoryTrimEvents, s, lang))
        appendLine()

        // 18. Main-thread stalls (R4)
        appendLine(com.example.util.MainThreadStallWatchdog.formatSectionForReport(input.mainThreadStalls, s, lang))
        appendLine()

        // 19. App Error Log
        appendLine("[${s.diagSectionErrorLog}]")
        if (input.errorLines.isEmpty()) {
            appendLine(s.diagNoErrorsLogged)
        } else {
            input.errorLines.forEach { appendLine(AutomotiveDiagnosticsReport.sanitizeLine(it)) }
        }
    }.trimEnd()

    private fun formatPreDriveSummary(report: PreDriveSelfTestReport?, s: AppStrings, lang: AppLanguage): String {
        if (report == null) return "Pre-Drive Self-Test: not run yet"
        val ts = formatTimestamp(report.timestampMs, s, lang)
        val details = report.checks.joinToString(", ") { "${it.id}=${it.status.name}" }
        return "Pre-Drive Self-Test ($ts): overall=${report.overallStatus.name} [$details]"
    }

    private fun yn(flag: Boolean, s: AppStrings): String = if (flag) s.diagYes else s.diagNo

    private fun sensorAccuracyName(accuracy: Int, s: AppStrings): String = when (accuracy) {
        SensorManager.SENSOR_STATUS_ACCURACY_HIGH -> s.diagSensorHigh
        SensorManager.SENSOR_STATUS_ACCURACY_MEDIUM -> s.diagSensorMedium
        SensorManager.SENSOR_STATUS_ACCURACY_LOW -> s.diagSensorLow
        SensorManager.SENSOR_STATUS_UNRELIABLE -> s.diagSensorUnreliable
        else -> s.diagSensorUnavailable
    }

    private fun formatTimestamp(epochMs: Long, s: AppStrings, lang: AppLanguage): String {
        if (epochMs <= 0L) return s.diagNeverChecked
        val formatted = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(epochMs))
        return BilingualFormatter.localizeDigits(formatted, lang)
    }
}

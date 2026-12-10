package com.example.navigation

import com.example.data.preferences.UserSettings
import kotlin.math.abs

enum class QuietWindowAction {
    PLAY_NOW,
    SUPPRESS,
    DELAY_UNTIL_SPEECH_DONE,
    DROP_PASSED
}

/**
 * A1/A3: Pure Kotlin policy for Minimal Alerts sound/voice filtering and the universal
 * maneuver Quiet Window (10 s before to 5 s after a maneuver and during Turn Focus).
 */
object MinimalAlertsPolicy {

    const val MINIMAL_OVERSPEED_THRESHOLD_MPH = 5.0f
    const val MINIMAL_OVERSPEED_SUSTAINED_MS = 3_000L
    const val MINIMAL_STEEP_DOWNGRADE_MIN_PCT = 6.0

    const val QUIET_WINDOW_BEFORE_MANEUVER_SEC = 10.0
    const val QUIET_WINDOW_AFTER_MANEUVER_SEC = 5.0

    private val GRADE_PERCENT_REGEX = Regex("(-?\\d+(?:\\.\\d+)?)\\s*%")

    /**
     * A1: Returns true if audio/voice is allowed for [alert] under current [settings].
     * Map icons always remain visible silently even when this returns false.
     */
    fun isAlertSoundAllowed(
        kind: RoadAlertKind,
        settings: UserSettings,
        gradePercent: Double? = null,
        detailText: String = ""
    ): Boolean {
        if (!settings.minimalAlertsEnabled) {
            return when (kind) {
                RoadAlertKind.SPEED_LIMIT_DROP -> settings.alertSpeedDropEnabled
                RoadAlertKind.SHARP_CURVE -> settings.alertSharpCurveEnabled
                RoadAlertKind.TOLL_BOOTH -> settings.alertTollBoothEnabled
                RoadAlertKind.RAILROAD_CROSSING -> settings.alertRailroadEnabled
                RoadAlertKind.SCHOOL_ZONE -> settings.alertSchoolZoneEnabled
                RoadAlertKind.STOP_SIGN -> settings.alertStopSignEnabled
                RoadAlertKind.TRAFFIC_SIGNAL -> settings.alertTrafficLightEnabled
                RoadAlertKind.SPEED_CAMERA -> settings.alertSpeedCameraEnabled
                RoadAlertKind.RED_LIGHT_CAMERA -> settings.alertRedLightCameraEnabled
                RoadAlertKind.SPEED_BUMP -> settings.alertSpeedBumpEnabled
                RoadAlertKind.STEEP_GRADE -> settings.alertSteepGradeEnabled
                RoadAlertKind.USER_POLICE,
                RoadAlertKind.USER_HAZARD,
                RoadAlertKind.USER_CRASH,
                RoadAlertKind.USER_ROAD_CLOSURE,
                RoadAlertKind.USER_SPEED_TRAP,
                RoadAlertKind.USER_CONSTRUCTION,
                RoadAlertKind.USER_OBJECT_ON_ROAD,
                RoadAlertKind.USER_STALLED_VEHICLE -> true
            }
        }
        // Minimal alerts ON: strict safety-only allowlist
        return when (kind) {
            RoadAlertKind.RAILROAD_CROSSING,
            RoadAlertKind.SCHOOL_ZONE,
            RoadAlertKind.SPEED_CAMERA,
            RoadAlertKind.USER_CRASH,
            RoadAlertKind.USER_ROAD_CLOSURE -> true
            RoadAlertKind.STEEP_GRADE -> {
                val effectiveGrade = gradePercent ?: parseDowngradePercent(detailText)
                effectiveGrade != null && effectiveGrade > MINIMAL_STEEP_DOWNGRADE_MIN_PCT
            }
            // Muted in Minimal Alerts (icons still shown silently on map)
            RoadAlertKind.TRAFFIC_SIGNAL,
            RoadAlertKind.STOP_SIGN,
            RoadAlertKind.SPEED_BUMP,
            RoadAlertKind.SPEED_LIMIT_DROP,
            RoadAlertKind.SHARP_CURVE,
            RoadAlertKind.TOLL_BOOTH,
            RoadAlertKind.RED_LIGHT_CAMERA,
            RoadAlertKind.USER_POLICE,
            RoadAlertKind.USER_HAZARD,
            RoadAlertKind.USER_SPEED_TRAP,
            RoadAlertKind.USER_CONSTRUCTION,
            RoadAlertKind.USER_OBJECT_ON_ROAD,
            RoadAlertKind.USER_STALLED_VEHICLE -> false
        }
    }

    fun isParkingSuggestionAudioAllowed(settings: UserSettings): Boolean = !settings.minimalAlertsEnabled

    fun isInformationalMessageAllowed(settings: UserSettings): Boolean = !settings.minimalAlertsEnabled

    fun isTurnFocusBeepAllowed(settings: UserSettings): Boolean =
        settings.turnFocusModeEnabled && settings.turnFocusBeepsEnabled

    fun isCriticalAlertKind(kind: RoadAlertKind): Boolean = when (kind) {
        RoadAlertKind.RAILROAD_CROSSING,
        RoadAlertKind.SPEED_CAMERA,
        RoadAlertKind.RED_LIGHT_CAMERA,
        RoadAlertKind.USER_CRASH,
        RoadAlertKind.USER_ROAD_CLOSURE -> true
        else -> false
    }

    /** A3: Quiet window active in EVERY mode from 10 s before to 5 s after a maneuver and during Turn Focus. */
    fun isInQuietWindow(
        timeToNextManeuverSeconds: Double,
        secondsSinceLastManeuver: Double,
        turnFocusActive: Boolean
    ): Boolean {
        if (turnFocusActive) return true
        if (timeToNextManeuverSeconds.isFinite() &&
            timeToNextManeuverSeconds >= 0.0 &&
            timeToNextManeuverSeconds <= QUIET_WINDOW_BEFORE_MANEUVER_SEC
        ) {
            return true
        }
        if (secondsSinceLastManeuver.isFinite() &&
            secondsSinceLastManeuver >= 0.0 &&
            secondsSinceLastManeuver <= QUIET_WINDOW_AFTER_MANEUVER_SEC
        ) {
            return true
        }
        return false
    }

    /**
     * A3: Decides whether an alert should play immediately, be suppressed by the quiet window,
     * wait until the active maneuver phrase finishes (critical alerts), or be dropped if passed.
     */
    fun evaluateQuietWindowAction(
        kind: RoadAlertKind,
        isInQuietWindow: Boolean,
        isManeuverPhraseSpeaking: Boolean,
        isAlreadyPassed: Boolean
    ): QuietWindowAction {
        if (isAlreadyPassed) return QuietWindowAction.DROP_PASSED
        if (isCriticalAlertKind(kind)) {
            return if (isManeuverPhraseSpeaking) {
                QuietWindowAction.DELAY_UNTIL_SPEECH_DONE
            } else {
                QuietWindowAction.PLAY_NOW
            }
        }
        return if (isInQuietWindow) {
            QuietWindowAction.SUPPRESS
        } else {
            QuietWindowAction.PLAY_NOW
        }
    }

    /** Evaluates overspeed audio (critical alert) under the quiet window. */
    fun evaluateOverspeedQuietWindowAction(
        isManeuverPhraseSpeaking: Boolean,
        stillOverspeed: Boolean
    ): QuietWindowAction = when {
        !stillOverspeed -> QuietWindowAction.DROP_PASSED
        isManeuverPhraseSpeaking -> QuietWindowAction.DELAY_UNTIL_SPEECH_DONE
        else -> QuietWindowAction.PLAY_NOW
    }

    fun parseDowngradePercent(detail: String): Double? {
        if (detail.isBlank()) return null
        val lower = detail.lowercase()
        val match = GRADE_PERCENT_REGEX.find(lower) ?: return null
        val raw = match.groupValues[1].toDoubleOrNull() ?: return null
        val isExplicitlyUp = (lower.contains("up") || lower.contains("climb")) && !lower.contains("down") && !lower.contains("descent")
        if (isExplicitlyUp && raw > 0.0) return 0.0
        return abs(raw)
    }
}

/**
 * A1: Tracks sustained overspeed duration so Minimal Alerts only chimes when over the speed limit
 * by `>= 5 mph` continuously for at least `3 seconds`.
 */
class OverspeedSustainedTracker {
    private var overspeedSinceMs: Long? = null

    fun reset() {
        overspeedSinceMs = null
    }

    fun shouldTriggerOverspeedAudio(
        currentSpeedMps: Float,
        speedLimitMph: Int?,
        settings: UserSettings,
        nowMs: Long
    ): Boolean {
        if (speedLimitMph == null || speedLimitMph <= 0) {
            overspeedSinceMs = null
            return false
        }
        val currentMph = currentSpeedMps * 2.23694f
        if (!settings.minimalAlertsEnabled) {
            overspeedSinceMs = null
            return settings.speedWarningAudioEnabled && currentMph > (speedLimitMph + settings.speedWarningThresholdMph)
        }
        val overByMph = currentMph - speedLimitMph
        if (overByMph < MinimalAlertsPolicy.MINIMAL_OVERSPEED_THRESHOLD_MPH) {
            overspeedSinceMs = null
            return false
        }
        val started = overspeedSinceMs
        if (started == null) {
            overspeedSinceMs = nowMs
            return false
        }
        return (nowMs - started) >= MinimalAlertsPolicy.MINIMAL_OVERSPEED_SUSTAINED_MS
    }
}

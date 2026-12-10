package com.example.ui

import com.example.data.preferences.UserSettings
import com.example.navigation.ActiveNavigationState
import com.example.navigation.AheadAlert
import com.example.navigation.GeoMath
import com.example.navigation.LatLon
import com.example.navigation.MinimalAlertsPolicy
import com.example.navigation.OverspeedSustainedTracker
import com.example.navigation.QuietWindowAction
import com.example.navigation.RoadAlertKind
import com.example.navigation.SpeechContextTag
import com.example.navigation.TravelMode

internal object NavigationAlertRuntimeState {
    val overspeedTracker = OverspeedSustainedTracker()
    @Volatile var lastManeuverCompletedAtMs: Long = 0L
    @Volatile var lastSeenManeuverIdx: Int = -1
    @Volatile var lastSeenRouteId: String? = null

    fun reset() {
        overspeedTracker.reset()
        lastManeuverCompletedAtMs = 0L
        lastSeenManeuverIdx = -1
        lastSeenRouteId = null
    }

    fun updateManeuverTransition(routeId: String?, maneuverIdx: Int, nowMs: Long) {
        if (routeId != lastSeenRouteId) {
            lastSeenRouteId = routeId
            lastSeenManeuverIdx = maneuverIdx
            lastManeuverCompletedAtMs = 0L
            return
        }
        if (lastSeenManeuverIdx >= 0 && maneuverIdx > lastSeenManeuverIdx) {
            lastManeuverCompletedAtMs = nowMs
        }
        lastSeenManeuverIdx = maneuverIdx
    }
}

internal fun RahYabViewModel.dispatchNavigationAlertsImpl(
    state: ActiveNavigationState,
    settings: UserSettings,
    mode: TravelMode,
    isDriveMode: Boolean,
    speedMps: Float,
    alertToSpeak: AheadAlert?,
    speedDropAhead: com.example.navigation.SpeedLimitDropAhead?,
    fallbackLoc: LatLon?,
    navPos: LatLon?,
    maneuverToSpeakPresent: Boolean
) {
    val nowMs = System.currentTimeMillis()
    NavigationAlertRuntimeState.updateManeuverTransition(state.route?.id, state.currentManeuverIndex, nowMs)
    val secSinceLastManeuver = if (NavigationAlertRuntimeState.lastManeuverCompletedAtMs > 0L) {
        (nowMs - NavigationAlertRuntimeState.lastManeuverCompletedAtMs) / 1000.0
    } else Double.POSITIVE_INFINITY
    val inQuietWindow = MinimalAlertsPolicy.isInQuietWindow(
        timeToNextManeuverSeconds = state.timeToNextManeuverSeconds,
        secondsSinceLastManeuver = secSinceLastManeuver,
        turnFocusActive = state.turnFocusActive
    )
    val isSpeakingManeuver = voiceManager.isSpeakingOrQueued()

    // A1 + A3: Overspeed chime (critical alert — waits until maneuver phrase finishes)
    if (isDriveMode && NavigationAlertRuntimeState.overspeedTracker.shouldTriggerOverspeedAudio(
            currentSpeedMps = speedMps,
            speedLimitMph = state.currentSpeedLimitMph,
            settings = settings,
            nowMs = nowMs
        )
    ) {
        when (MinimalAlertsPolicy.evaluateOverspeedQuietWindowAction(isSpeakingManeuver, stillOverspeed = true)) {
            QuietWindowAction.PLAY_NOW -> voiceManager.playOverspeedChime()
            QuietWindowAction.DELAY_UNTIL_SPEECH_DONE,
            QuietWindowAction.SUPPRESS,
            QuietWindowAction.DROP_PASSED -> Unit
        }
    }

    // A1 + A3: Road alerts
    if (mode != TravelMode.WALK && alertToSpeak != null && alertToSpeak.kind != RoadAlertKind.SPEED_LIMIT_DROP) {
        if (MinimalAlertsPolicy.isAlertSoundAllowed(alertToSpeak.kind, settings, detailText = alertToSpeak.detail)) {
            val action = MinimalAlertsPolicy.evaluateQuietWindowAction(
                kind = alertToSpeak.kind,
                isInQuietWindow = inQuietWindow,
                isManeuverPhraseSpeaking = isSpeakingManeuver,
                isAlreadyPassed = false
            )
            when (action) {
                QuietWindowAction.PLAY_NOW -> {
                    if (isDriveMode && (alertToSpeak.kind == RoadAlertKind.SPEED_CAMERA || alertToSpeak.kind == RoadAlertKind.RED_LIGHT_CAMERA)) {
                        voiceManager.playCameraAlertSound()
                    }
                    voiceManager.speakAlert(alertToSpeak, settings.language, settings.distanceUnit)
                }
                QuietWindowAction.DELAY_UNTIL_SPEECH_DONE -> {
                    val expectedRouteId = state.route?.id
                    val text = com.example.navigation.VoiceGuidanceManager.formatAlertAnnouncement(
                        alertToSpeak, settings.language, settings.distanceUnit
                    )
                    voiceManager.speakAfterCurrentSpeech(
                        text = text,
                        language = settings.language,
                        context = SpeechContextTag(routeId = expectedRouteId, stage = "alert_${alertToSpeak.kind.name.lowercase()}"),
                        isStillValid = {
                            val cur = _navigationState.value
                            val curPos = cur.snappedLocation
                            val notPassed = curPos == null || GeoMath.haversineMeters(curPos.lat, curPos.lon, alertToSpeak.lat, alertToSpeak.lon) > 15.0
                            cur.isNavigating && cur.route?.id == expectedRouteId && notPassed
                        }
                    )
                }
                QuietWindowAction.SUPPRESS, QuietWindowAction.DROP_PASSED -> Unit
            }
        }
    }

    if (!isDriveMode) return

    // Speed limit drop ahead (muted in Minimal Alerts & suppressed in quiet window)
    if (!inQuietWindow && MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.SPEED_LIMIT_DROP, settings)) {
        speedLimitDropTracker.checkVoiceTrigger(
            drop = speedDropAhead, speedMps = speedMps, travelMode = mode, enabled = settings.alertSpeedDropEnabled
        )?.let { triggered ->
            val phrase = com.example.navigation.SpeedLimitDropVoiceTracker.formatVoicePhrase(
                triggered.newLimitMph, settings.distanceUnit, settings.language
            )
            val routeId = state.route?.id
            voiceManager.speakAfterCurrentSpeech(
                text = phrase,
                language = settings.language,
                context = SpeechContextTag(routeId = routeId, stage = "speed_drop"),
                isStillValid = {
                    val cur = _navigationState.value
                    cur.isNavigating && !cur.isRerouting && cur.route?.id == routeId
                }
            )
        }
    }

    // Speed bumps (muted in Minimal Alerts & suppressed in quiet window)
    if (!inQuietWindow && MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.SPEED_BUMP, settings)) {
        evaluateSpeedBumpForNavigationImpl(state, fallbackLoc, speedMps)
    }

    // Parking suggestions (muted in Minimal Alerts)
    if (MinimalAlertsPolicy.isParkingSuggestionAudioAllowed(settings)) {
        maybeSearchParkingNearActiveDestinationImpl(state)
    }

    // Traffic light voice notice (muted in Minimal Alerts & suppressed in quiet window)
    if (!inQuietWindow && MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.TRAFFIC_SIGNAL, settings) &&
        navPos != null && !maneuverToSpeakPresent && alertToSpeak == null
    ) {
        evaluateTrafficLightVoiceImpl(navPos.lat, navPos.lon, state.snappedBearing, isDriveMode = true)
    }
}

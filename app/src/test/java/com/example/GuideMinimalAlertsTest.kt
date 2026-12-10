package com.example

import com.example.data.preferences.AlertSettingsSnapshot
import com.example.data.preferences.UserSettings
import com.example.navigation.MinimalAlertsPolicy
import com.example.navigation.OverspeedSustainedTracker
import com.example.navigation.QuietWindowAction
import com.example.navigation.RoadAlertKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A4 unit tests: Minimal alerts allowed/muted matrix, overspeed >= 5 mph for 3 s,
 * snapshot save/restore round-trip, and universal Quiet Window suppress/delay/drop behavior.
 */
class GuideMinimalAlertsTest {

    @Test
    fun minimalAlertsMatrixAllowsSafetyAlertsAndMutesNonEssentialNotices() {
        val minimalOn = UserSettings(minimalAlertsEnabled = true)

        // Allowed sound/voice when Minimal Alerts is ON
        assertTrue(MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.RAILROAD_CROSSING, minimalOn))
        assertTrue(MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.SCHOOL_ZONE, minimalOn))
        assertTrue(MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.SPEED_CAMERA, minimalOn))
        assertTrue(MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.USER_CRASH, minimalOn))
        assertTrue(MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.USER_ROAD_CLOSURE, minimalOn))
        assertTrue(MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.STEEP_GRADE, minimalOn, gradePercent = 7.5))
        assertTrue(MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.STEEP_GRADE, minimalOn, detailText = "Steep downgrade 8% ahead"))
        assertTrue(MinimalAlertsPolicy.isTurnFocusBeepAllowed(minimalOn))

        // Steep downgrade <= 6% is muted
        assertFalse(MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.STEEP_GRADE, minimalOn, gradePercent = 5.5))
        assertFalse(MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.STEEP_GRADE, minimalOn, detailText = "Grade 6%"))

        // Muted when Minimal Alerts is ON (icons still show silently on map)
        assertFalse(MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.TRAFFIC_SIGNAL, minimalOn))
        assertFalse(MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.STOP_SIGN, minimalOn))
        assertFalse(MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.SPEED_BUMP, minimalOn))
        assertFalse(MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.SPEED_LIMIT_DROP, minimalOn))
        assertFalse(MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.SHARP_CURVE, minimalOn))
        assertFalse(MinimalAlertsPolicy.isAlertSoundAllowed(RoadAlertKind.TOLL_BOOTH, minimalOn))
        assertFalse(MinimalAlertsPolicy.isParkingSuggestionAudioAllowed(minimalOn))
        assertFalse(MinimalAlertsPolicy.isInformationalMessageAllowed(minimalOn))
    }

    @Test
    fun minimalAlertsOverspeedRequiresAtLeast5MphFor3Seconds() {
        val tracker = OverspeedSustainedTracker()
        val minimalOn = UserSettings(minimalAlertsEnabled = true, speedWarningThresholdMph = 0)
        val limitMph = 35
        val speed39Mph = 39f / 2.23694f
        val speed41Mph = 41f / 2.23694f

        // 4 mph over -> never triggers in Minimal Alerts
        assertFalse(tracker.shouldTriggerOverspeedAudio(speed39Mph, limitMph, minimalOn, 1_000L))
        assertFalse(tracker.shouldTriggerOverspeedAudio(speed39Mph, limitMph, minimalOn, 5_000L))

        // 6 mph over -> must be sustained for >= 3 s
        assertFalse(tracker.shouldTriggerOverspeedAudio(speed41Mph, limitMph, minimalOn, 10_000L))
        assertFalse(tracker.shouldTriggerOverspeedAudio(speed41Mph, limitMph, minimalOn, 12_500L))
        assertTrue(tracker.shouldTriggerOverspeedAudio(speed41Mph, limitMph, minimalOn, 13_000L))

        // Dropping back below +5 mph resets timer
        assertFalse(tracker.shouldTriggerOverspeedAudio(speed39Mph, limitMph, minimalOn, 14_000L))
        assertFalse(tracker.shouldTriggerOverspeedAudio(speed41Mph, limitMph, minimalOn, 15_000L))
        assertTrue(tracker.shouldTriggerOverspeedAudio(speed41Mph, limitMph, minimalOn, 18_100L))
    }

    @Test
    fun snapshotPreservesAndRestoresExactIndividualAlertSettings() {
        val custom = UserSettings(
            alertSpeedDropEnabled = false,
            alertSharpCurveEnabled = true,
            alertTollBoothEnabled = false,
            alertRailroadEnabled = true,
            alertSchoolZoneEnabled = false,
            alertStopSignEnabled = true,
            alertTrafficLightEnabled = true,
            alertSpeedCameraEnabled = false,
            alertRedLightCameraEnabled = true,
            alertSpeedBumpEnabled = false,
            alertSteepGradeEnabled = true,
            speedWarningAudioEnabled = false,
            onlineWeatherAlertsEnabled = true
        )
        val encoded = AlertSettingsSnapshot.fromSettings(custom).encode()
        val restored = AlertSettingsSnapshot.decode(encoded)
        assertNotNull(restored)
        assertEquals(custom.alertSpeedDropEnabled, restored!!.alertSpeedDropEnabled)
        assertEquals(custom.alertSharpCurveEnabled, restored.alertSharpCurveEnabled)
        assertEquals(custom.alertTollBoothEnabled, restored.alertTollBoothEnabled)
        assertEquals(custom.alertRailroadEnabled, restored.alertRailroadEnabled)
        assertEquals(custom.alertSchoolZoneEnabled, restored.alertSchoolZoneEnabled)
        assertEquals(custom.alertStopSignEnabled, restored.alertStopSignEnabled)
        assertEquals(custom.alertTrafficLightEnabled, restored.alertTrafficLightEnabled)
        assertEquals(custom.alertSpeedCameraEnabled, restored.alertSpeedCameraEnabled)
        assertEquals(custom.alertRedLightCameraEnabled, restored.alertRedLightCameraEnabled)
        assertEquals(custom.alertSpeedBumpEnabled, restored.alertSpeedBumpEnabled)
        assertEquals(custom.alertSteepGradeEnabled, restored.alertSteepGradeEnabled)
        assertEquals(custom.speedWarningAudioEnabled, restored.speedWarningAudioEnabled)
        assertEquals(custom.onlineWeatherAlertsEnabled, restored.onlineWeatherAlertsEnabled)
    }

    @Test
    fun quietWindowSuppressesNonCriticalDelaysCriticalAndDropsPassed() {
        // 10 s before maneuver -> quiet
        assertTrue(MinimalAlertsPolicy.isInQuietWindow(9.5, 30.0, false))
        // 5 s after maneuver -> quiet
        assertTrue(MinimalAlertsPolicy.isInQuietWindow(45.0, 4.5, false))
        // Turn Focus active -> quiet
        assertTrue(MinimalAlertsPolicy.isInQuietWindow(25.0, 20.0, true))
        // Outside window -> open
        assertFalse(MinimalAlertsPolicy.isInQuietWindow(15.0, 8.0, false))

        // Non-critical in quiet window -> SUPPRESS
        assertEquals(
            QuietWindowAction.SUPPRESS,
            MinimalAlertsPolicy.evaluateQuietWindowAction(RoadAlertKind.SPEED_BUMP, isInQuietWindow = true, isManeuverPhraseSpeaking = false, isAlreadyPassed = false)
        )
        // Non-critical outside quiet window -> PLAY_NOW
        assertEquals(
            QuietWindowAction.PLAY_NOW,
            MinimalAlertsPolicy.evaluateQuietWindowAction(RoadAlertKind.SPEED_BUMP, isInQuietWindow = false, isManeuverPhraseSpeaking = false, isAlreadyPassed = false)
        )
        // Critical during maneuver phrase -> DELAY_UNTIL_SPEECH_DONE
        assertEquals(
            QuietWindowAction.DELAY_UNTIL_SPEECH_DONE,
            MinimalAlertsPolicy.evaluateQuietWindowAction(RoadAlertKind.RAILROAD_CROSSING, isInQuietWindow = true, isManeuverPhraseSpeaking = true, isAlreadyPassed = false)
        )
        assertEquals(
            QuietWindowAction.DELAY_UNTIL_SPEECH_DONE,
            MinimalAlertsPolicy.evaluateQuietWindowAction(RoadAlertKind.SPEED_CAMERA, isInQuietWindow = true, isManeuverPhraseSpeaking = true, isAlreadyPassed = false)
        )
        // Critical when maneuver phrase finished -> PLAY_NOW (even inside quiet window)
        assertEquals(
            QuietWindowAction.PLAY_NOW,
            MinimalAlertsPolicy.evaluateQuietWindowAction(RoadAlertKind.RAILROAD_CROSSING, isInQuietWindow = true, isManeuverPhraseSpeaking = false, isAlreadyPassed = false)
        )
        // Critical already passed -> DROP_PASSED
        assertEquals(
            QuietWindowAction.DROP_PASSED,
            MinimalAlertsPolicy.evaluateQuietWindowAction(RoadAlertKind.RAILROAD_CROSSING, isInQuietWindow = true, isManeuverPhraseSpeaking = false, isAlreadyPassed = true)
        )
    }
}

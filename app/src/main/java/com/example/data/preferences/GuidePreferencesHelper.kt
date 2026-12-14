package com.example.data.preferences

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.example.navigation.LeftTurnAvoidance

/**
 * Snapshot of individual alert toggles preserved while "Minimal alerts" (A1/A2) is ON
 * and restored verbatim when turned OFF.
 */
data class AlertSettingsSnapshot(
    val alertSpeedDropEnabled: Boolean,
    val alertSharpCurveEnabled: Boolean,
    val alertTollBoothEnabled: Boolean,
    val alertRailroadEnabled: Boolean,
    val alertSchoolZoneEnabled: Boolean,
    val alertStopSignEnabled: Boolean,
    val alertTrafficLightEnabled: Boolean,
    val alertSpeedCameraEnabled: Boolean,
    val alertRedLightCameraEnabled: Boolean,
    val alertSpeedBumpEnabled: Boolean,
    val alertSteepGradeEnabled: Boolean,
    val speedWarningAudioEnabled: Boolean,
    val onlineWeatherAlertsEnabled: Boolean
) {
    fun encode(): String = listOf(
        alertSpeedDropEnabled,
        alertSharpCurveEnabled,
        alertTollBoothEnabled,
        alertRailroadEnabled,
        alertSchoolZoneEnabled,
        alertStopSignEnabled,
        alertTrafficLightEnabled,
        alertSpeedCameraEnabled,
        alertRedLightCameraEnabled,
        alertSpeedBumpEnabled,
        alertSteepGradeEnabled,
        speedWarningAudioEnabled,
        onlineWeatherAlertsEnabled
    ).joinToString(",") { if (it) "1" else "0" }

    companion object {
        fun fromSettings(s: UserSettings): AlertSettingsSnapshot = AlertSettingsSnapshot(
            alertSpeedDropEnabled = s.alertSpeedDropEnabled,
            alertSharpCurveEnabled = s.alertSharpCurveEnabled,
            alertTollBoothEnabled = s.alertTollBoothEnabled,
            alertRailroadEnabled = s.alertRailroadEnabled,
            alertSchoolZoneEnabled = s.alertSchoolZoneEnabled,
            alertStopSignEnabled = s.alertStopSignEnabled,
            alertTrafficLightEnabled = s.alertTrafficLightEnabled,
            alertSpeedCameraEnabled = s.alertSpeedCameraEnabled,
            alertRedLightCameraEnabled = s.alertRedLightCameraEnabled,
            alertSpeedBumpEnabled = s.alertSpeedBumpEnabled,
            alertSteepGradeEnabled = s.alertSteepGradeEnabled,
            speedWarningAudioEnabled = s.speedWarningAudioEnabled,
            onlineWeatherAlertsEnabled = s.onlineWeatherAlertsEnabled
        )

        fun decode(raw: String?): AlertSettingsSnapshot? {
            if (raw.isNullOrBlank()) return null
            val parts = raw.split(",")
            if (parts.size < 13) return null
            return AlertSettingsSnapshot(
                alertSpeedDropEnabled = parts[0] == "1",
                alertSharpCurveEnabled = parts[1] == "1",
                alertTollBoothEnabled = parts[2] == "1",
                alertRailroadEnabled = parts[3] == "1",
                alertSchoolZoneEnabled = parts[4] == "1",
                alertStopSignEnabled = parts[5] == "1",
                alertTrafficLightEnabled = parts[6] == "1",
                alertSpeedCameraEnabled = parts[7] == "1",
                alertRedLightCameraEnabled = parts[8] == "1",
                alertSpeedBumpEnabled = parts[9] == "1",
                alertSteepGradeEnabled = parts[10] == "1",
                speedWarningAudioEnabled = parts[11] == "1",
                onlineWeatherAlertsEnabled = parts[12] == "1"
            )
        }
    }
}

/**
 * GUIDE DataStore keys and snapshot helpers kept outside [UserPreferencesRepository] so
 * repository size stays well under the architecture guardrail.
 */
object GuidePreferencesHelper {
    val KEY_LANDMARKS_AND_LIGHTS_IN_DIRECTIONS = booleanPreferencesKey("landmarks_and_lights_in_directions")
    val KEY_PREFER_MAIN_ROADS = booleanPreferencesKey("route_prefer_main_roads")
    val KEY_AVOID_UNPAVED_ROADS = booleanPreferencesKey("route_avoid_unpaved_roads")
    val KEY_AVOID_UNPROTECTED_LEFTS = stringPreferencesKey("route_avoid_unprotected_lefts")
    val KEY_MINIMAL_ALERTS_ENABLED = booleanPreferencesKey("minimal_alerts_enabled")
    val KEY_MINIMAL_ALERTS_SNAPSHOT = stringPreferencesKey("minimal_alerts_saved_snapshot")
    val KEY_AUTO_DECLUTTER_DRIVE = booleanPreferencesKey("auto_declutter_drive_screen")
    val KEY_SHOW_VEHICLE_IN_RECOMMENDED_LANE = booleanPreferencesKey("show_vehicle_in_recommended_lane")

    fun readLandmarksEnabled(prefs: Preferences): Boolean =
        prefs[KEY_LANDMARKS_AND_LIGHTS_IN_DIRECTIONS] ?: true

    fun readPreferMainRoads(prefs: Preferences): Boolean =
        prefs[KEY_PREFER_MAIN_ROADS] ?: false

    fun readAvoidUnpavedRoads(prefs: Preferences): Boolean =
        prefs[KEY_AVOID_UNPAVED_ROADS] ?: true

    fun readAvoidUnprotectedLefts(prefs: Preferences): LeftTurnAvoidance =
        LeftTurnAvoidance.fromCode(prefs[KEY_AVOID_UNPROTECTED_LEFTS])

    fun readMinimalAlertsEnabled(prefs: Preferences): Boolean =
        prefs[KEY_MINIMAL_ALERTS_ENABLED] ?: false

    fun readMinimalAlertsSnapshot(prefs: Preferences): String =
        prefs[KEY_MINIMAL_ALERTS_SNAPSHOT] ?: ""

    fun readAutoDeclutterDrive(prefs: Preferences): Boolean =
        prefs[KEY_AUTO_DECLUTTER_DRIVE] ?: true

    fun readShowVehicleInRecommendedLane(prefs: Preferences): Boolean =
        prefs[KEY_SHOW_VEHICLE_IN_RECOMMENDED_LANE] ?: false

    /**
     * Toggles Minimal Alerts ON (capturing current individual alert toggles into a snapshot)
     * or OFF (restoring the captured snapshot verbatim).
     */
    fun applyMinimalAlertsToggle(
        prefs: MutablePreferences,
        enable: Boolean,
        currentSettings: UserSettings,
        writeIndividual: (MutablePreferences, AlertSettingsSnapshot) -> Unit
    ) {
        val currentlyOn = prefs[KEY_MINIMAL_ALERTS_ENABLED] ?: false
        if (enable && !currentlyOn) {
            val snapshot = AlertSettingsSnapshot.fromSettings(currentSettings)
            prefs[KEY_MINIMAL_ALERTS_SNAPSHOT] = snapshot.encode()
            prefs[KEY_MINIMAL_ALERTS_ENABLED] = true
        } else if (!enable) {
            val saved = AlertSettingsSnapshot.decode(prefs[KEY_MINIMAL_ALERTS_SNAPSHOT])
            if (saved != null) {
                writeIndividual(prefs, saved)
            }
            prefs[KEY_MINIMAL_ALERTS_ENABLED] = false
        }
    }
}

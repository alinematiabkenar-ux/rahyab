package com.example.data.preferences

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey

/**
 * Isolated DataStore helper for optional offline Outdoor & Forest overlay preference (OFF by default).
 */
object OutdoorPreferencesHelper {
    val KEY_OUTDOOR_OVERLAY_ENABLED = booleanPreferencesKey("outdoor_overlay_enabled")

    fun readEnabled(prefs: Preferences): Boolean = prefs[KEY_OUTDOOR_OVERLAY_ENABLED] ?: false

    fun writeEnabled(prefs: MutablePreferences, enabled: Boolean) {
        prefs[KEY_OUTDOOR_OVERLAY_ENABLED] = enabled
    }
}

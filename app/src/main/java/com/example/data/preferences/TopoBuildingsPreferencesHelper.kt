package com.example.data.preferences

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit

/**
 * Isolated DataStore helper for TASK 06 optional offline Topography & Building Detail preferences.
 * Both default to OFF so existing map visuals and user settings remain unchanged.
 */
object TopoBuildingsPreferencesHelper {
    val KEY_TOPO_DETAIL_ENABLED = booleanPreferencesKey("topo_detail_enabled")
    val KEY_BUILDINGS_DETAIL_ENABLED = booleanPreferencesKey("buildings_detail_enabled")

    fun readTopoEnabled(prefs: Preferences): Boolean = prefs[KEY_TOPO_DETAIL_ENABLED] ?: false
    fun readBuildingsEnabled(prefs: Preferences): Boolean = prefs[KEY_BUILDINGS_DETAIL_ENABLED] ?: false
}

suspend fun UserPreferencesRepository.setTopoDetailEnabled(enabled: Boolean) {
    appContext.rahYabDataStore.edit { it[TopoBuildingsPreferencesHelper.KEY_TOPO_DETAIL_ENABLED] = enabled }
}

suspend fun UserPreferencesRepository.setBuildingsDetailEnabled(enabled: Boolean) {
    appContext.rahYabDataStore.edit { it[TopoBuildingsPreferencesHelper.KEY_BUILDINGS_DETAIL_ENABLED] = enabled }
}

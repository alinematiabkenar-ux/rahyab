package com.example.map

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey

/**
 * S4: The 8 independent "Map details" toggles shown in the redesigned Map Type / Map Details sheet.
 * Every toggle is applied strictly via MapLibre layer visibility (zero full style reloads) and
 * persisted separately for phone and Android Auto.
 */
enum class MapDetailToggle(val code: String) {
    BUILDINGS_3D("buildings_3d"),
    PLACES("places"),
    TRANSIT("transit"),
    BIKING("biking"),
    ROAD_ALERTS("road_alerts"),
    PARKING("parking"),
    RELIEF_SHADING("relief_shading"),
    LABELS("labels");

    fun isHiddenInSimpleMode(): Boolean =
        this == BUILDINGS_3D || this == PLACES
}

/**
 * Persisted toggle state for all 8 map detail overlays.
 * Phone and Android Auto maintain independent instances with tailored defaults.
 */
data class MapDetailsState(
    val buildings3d: Boolean = true,
    val places: Boolean = true,
    val transit: Boolean = false,
    val biking: Boolean = false,
    val roadAlerts: Boolean = true,
    val parking: Boolean = true,
    val reliefShading: Boolean = false,
    val labels: Boolean = true
) {
    fun isEnabled(toggle: MapDetailToggle): Boolean = when (toggle) {
        MapDetailToggle.BUILDINGS_3D -> buildings3d
        MapDetailToggle.PLACES -> places
        MapDetailToggle.TRANSIT -> transit
        MapDetailToggle.BIKING -> biking
        MapDetailToggle.ROAD_ALERTS -> roadAlerts
        MapDetailToggle.PARKING -> parking
        MapDetailToggle.RELIEF_SHADING -> reliefShading
        MapDetailToggle.LABELS -> labels
    }

    fun withToggle(toggle: MapDetailToggle, enabled: Boolean): MapDetailsState = when (toggle) {
        MapDetailToggle.BUILDINGS_3D -> copy(buildings3d = enabled)
        MapDetailToggle.PLACES -> copy(places = enabled)
        MapDetailToggle.TRANSIT -> copy(transit = enabled)
        MapDetailToggle.BIKING -> copy(biking = enabled)
        MapDetailToggle.ROAD_ALERTS -> copy(roadAlerts = enabled)
        MapDetailToggle.PARKING -> copy(parking = enabled)
        MapDetailToggle.RELIEF_SHADING -> copy(reliefShading = enabled)
        MapDetailToggle.LABELS -> copy(labels = enabled)
    }

    fun toggled(toggle: MapDetailToggle): MapDetailsState =
        withToggle(toggle, !isEnabled(toggle))

    companion object {
        val PHONE_DEFAULT = MapDetailsState(
            buildings3d = true,
            places = true,
            transit = false,
            biking = false,
            roadAlerts = true,
            parking = true,
            reliefShading = false,
            labels = true
        )

        /**
         * S6: Android Auto defaults — Places OFF, Road alerts ON, 3D buildings OFF.
         */
        val CAR_DEFAULT = MapDetailsState(
            buildings3d = false,
            places = false,
            transit = false,
            biking = false,
            roadAlerts = true,
            parking = false,
            reliefShading = false,
            labels = true
        )
    }
}

/**
 * Keeps DataStore keys and mapping for phone & car [MapDetailsState] cleanly modularized
 * outside `UserPreferencesRepository.kt`.
 */
object MapDetailsPreferencesHelper {

    private val PHONE_BUILDINGS_3D = booleanPreferencesKey("show_3d_buildings")
    private val PHONE_PLACES = booleanPreferencesKey("map_detail_places")
    private val PHONE_TRANSIT = booleanPreferencesKey("map_detail_transit")
    private val PHONE_BIKING = booleanPreferencesKey("map_detail_biking")
    private val PHONE_ROAD_ALERTS = booleanPreferencesKey("map_detail_road_alerts")
    private val PHONE_PARKING = booleanPreferencesKey("map_detail_parking")
    private val PHONE_RELIEF_SHADING = booleanPreferencesKey("map_detail_relief_shading")
    private val PHONE_LABELS = booleanPreferencesKey("map_detail_labels")

    private val CAR_BUILDINGS_3D = booleanPreferencesKey("car_map_detail_buildings_3d")
    private val CAR_PLACES = booleanPreferencesKey("car_map_detail_places")
    private val CAR_TRANSIT = booleanPreferencesKey("car_map_detail_transit")
    private val CAR_BIKING = booleanPreferencesKey("car_map_detail_biking")
    private val CAR_ROAD_ALERTS = booleanPreferencesKey("car_map_detail_road_alerts")
    private val CAR_PARKING = booleanPreferencesKey("car_map_detail_parking")
    private val CAR_RELIEF_SHADING = booleanPreferencesKey("car_map_detail_relief_shading")
    private val CAR_LABELS = booleanPreferencesKey("car_map_detail_labels")

    fun readPhoneDetails(prefs: Preferences): MapDetailsState {
        val d = MapDetailsState.PHONE_DEFAULT
        return MapDetailsState(
            buildings3d = prefs[PHONE_BUILDINGS_3D] ?: d.buildings3d,
            places = prefs[PHONE_PLACES] ?: d.places,
            transit = prefs[PHONE_TRANSIT] ?: d.transit,
            biking = prefs[PHONE_BIKING] ?: d.biking,
            roadAlerts = prefs[PHONE_ROAD_ALERTS] ?: d.roadAlerts,
            parking = prefs[PHONE_PARKING] ?: d.parking,
            reliefShading = prefs[PHONE_RELIEF_SHADING] ?: d.reliefShading,
            labels = prefs[PHONE_LABELS] ?: d.labels
        )
    }

    fun readCarDetails(prefs: Preferences): MapDetailsState {
        val d = MapDetailsState.CAR_DEFAULT
        return MapDetailsState(
            buildings3d = prefs[CAR_BUILDINGS_3D] ?: d.buildings3d,
            places = prefs[CAR_PLACES] ?: d.places,
            transit = prefs[CAR_TRANSIT] ?: d.transit,
            biking = prefs[CAR_BIKING] ?: d.biking,
            roadAlerts = prefs[CAR_ROAD_ALERTS] ?: d.roadAlerts,
            parking = prefs[CAR_PARKING] ?: d.parking,
            reliefShading = prefs[CAR_RELIEF_SHADING] ?: d.reliefShading,
            labels = prefs[CAR_LABELS] ?: d.labels
        )
    }

    fun writeToggle(
        prefs: MutablePreferences,
        isCar: Boolean,
        toggle: MapDetailToggle,
        enabled: Boolean
    ) {
        val key = keyFor(isCar, toggle)
        prefs[key] = enabled
    }

    fun keyFor(isCar: Boolean, toggle: MapDetailToggle): Preferences.Key<Boolean> = if (isCar) {
        when (toggle) {
            MapDetailToggle.BUILDINGS_3D -> CAR_BUILDINGS_3D
            MapDetailToggle.PLACES -> CAR_PLACES
            MapDetailToggle.TRANSIT -> CAR_TRANSIT
            MapDetailToggle.BIKING -> CAR_BIKING
            MapDetailToggle.ROAD_ALERTS -> CAR_ROAD_ALERTS
            MapDetailToggle.PARKING -> CAR_PARKING
            MapDetailToggle.RELIEF_SHADING -> CAR_RELIEF_SHADING
            MapDetailToggle.LABELS -> CAR_LABELS
        }
    } else {
        when (toggle) {
            MapDetailToggle.BUILDINGS_3D -> PHONE_BUILDINGS_3D
            MapDetailToggle.PLACES -> PHONE_PLACES
            MapDetailToggle.TRANSIT -> PHONE_TRANSIT
            MapDetailToggle.BIKING -> PHONE_BIKING
            MapDetailToggle.ROAD_ALERTS -> PHONE_ROAD_ALERTS
            MapDetailToggle.PARKING -> PHONE_PARKING
            MapDetailToggle.RELIEF_SHADING -> PHONE_RELIEF_SHADING
            MapDetailToggle.LABELS -> PHONE_LABELS
        }
    }

    val KEY_CAR_FOLLOWS_PHONE_MAP_MODE = booleanPreferencesKey("car_follows_phone_map_mode")
    val KEY_CAR_MAP_MODE_USER_MODIFIED = booleanPreferencesKey("car_map_mode_user_modified")

    /**
     * T1 migration: defaults ON (`true`) for new users and existing users who never changed
     * `carMapDisplayMode`. Existing users who previously saved `carMapDisplayMode` before
     * `carFollowsPhoneMapDisplayMode` existed get OFF (`false`) so their explicit car choice stays intact.
     */
    fun resolveCarFollowsPhoneMapMode(
        prefs: Preferences,
        carMapModeKey: Preferences.Key<String>
    ): Boolean {
        prefs[KEY_CAR_FOLLOWS_PHONE_MAP_MODE]?.let { return it }
        val previouslyModifiedCarMode =
            prefs[KEY_CAR_MAP_MODE_USER_MODIFIED] == true || prefs[carMapModeKey] != null
        return !previouslyModifiedCarMode
    }
}

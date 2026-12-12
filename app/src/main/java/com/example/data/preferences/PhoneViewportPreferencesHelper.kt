package com.example.data.preferences

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import com.example.car.PhoneViewportSnapshot
import com.example.car.PhoneViewportSource

/**
 * V5B: Persists the last valid normalized phone viewport in DataStore so headless Android Auto
 * (`CarMapView.MATCH_PHONE`) adapts accurately even when the phone screen is locked or MainActivity
 * has not been opened yet. Kept separate to keep UserPreferencesRepository compact.
 */
object PhoneViewportPreferencesHelper {
    val KEY_PHONE_VP_WIDTH_DP = floatPreferencesKey("carview_phone_vp_width_dp")
    val KEY_PHONE_VP_HEIGHT_DP = floatPreferencesKey("carview_phone_vp_height_dp")
    val KEY_PHONE_VP_USABLE_WIDTH_DP = floatPreferencesKey("carview_phone_vp_usable_width_dp")
    val KEY_PHONE_VP_USABLE_HEIGHT_DP = floatPreferencesKey("carview_phone_vp_usable_height_dp")
    val KEY_PHONE_VP_PIXEL_RATIO = floatPreferencesKey("carview_phone_vp_pixel_ratio")
    val KEY_PHONE_VP_IS_PORTRAIT = booleanPreferencesKey("carview_phone_vp_is_portrait")

    fun read(prefs: Preferences): PhoneViewportSnapshot? {
        val w = prefs[KEY_PHONE_VP_WIDTH_DP] ?: return null
        val h = prefs[KEY_PHONE_VP_HEIGHT_DP] ?: return null
        val uw = prefs[KEY_PHONE_VP_USABLE_WIDTH_DP] ?: return null
        val uh = prefs[KEY_PHONE_VP_USABLE_HEIGHT_DP] ?: return null
        val pr = prefs[KEY_PHONE_VP_PIXEL_RATIO] ?: return null
        val portrait = prefs[KEY_PHONE_VP_IS_PORTRAIT] ?: (h >= w)
        val snap = PhoneViewportSnapshot(
            widthDp = w,
            heightDp = h,
            usableWidthDp = uw,
            usableHeightDp = uh,
            pixelRatio = pr,
            isPortrait = portrait,
            source = PhoneViewportSource.CACHED
        )
        return snap.takeIf { it.isValid }
    }

    fun write(prefs: MutablePreferences, snapshot: PhoneViewportSnapshot) {
        if (!snapshot.isValid) return
        prefs[KEY_PHONE_VP_WIDTH_DP] = snapshot.widthDp
        prefs[KEY_PHONE_VP_HEIGHT_DP] = snapshot.heightDp
        prefs[KEY_PHONE_VP_USABLE_WIDTH_DP] = snapshot.usableWidthDp
        prefs[KEY_PHONE_VP_USABLE_HEIGHT_DP] = snapshot.usableHeightDp
        prefs[KEY_PHONE_VP_PIXEL_RATIO] = snapshot.pixelRatio
        prefs[KEY_PHONE_VP_IS_PORTRAIT] = snapshot.isPortrait
    }
}

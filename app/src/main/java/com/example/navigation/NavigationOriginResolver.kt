package com.example.navigation

import com.example.data.model.UsStatesCatalog
import kotlin.math.abs

/**
 * Pure-Kotlin resolver separating:
 * 1. **Vehicle Route Origin** ([resolveVehicleRouteOrigin]): requires either an explicitly chosen
 *    origin, an active navigation snapped position, or a valid, recent GPS fix. It NEVER falls back
 *    to hardcoded Eugene `(44.0521, -123.0868)` or a visual map center.
 * 2. **Visual Map Center / Search Proximity Bias** ([resolveVisualMapCenter]): used ONLY to frame
 *    the map camera or sort search results before GPS arrives.
 */
object NavigationOriginResolver {

    const val DEFAULT_VISUAL_CENTER_LAT = 44.0521
    const val DEFAULT_VISUAL_CENTER_LON = -123.0868

    /** Maximum age of a GPS fix accepted as a vehicle route origin (2 minutes). */
    const val MAX_ROUTE_ORIGIN_FIX_AGE_MS = 2 * 60 * 1000L

    /** Maximum horizontal accuracy radius accepted as a vehicle route origin. */
    const val MAX_ROUTE_ORIGIN_ACCURACY_METERS = 150f

    fun isValidCoordinate(lat: Double, lon: Double): Boolean {
        if (!lat.isFinite() || !lon.isFinite()) return false
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return false
        if (abs(lat) < 1e-6 && abs(lon) < 1e-6) return false
        return true
    }

    /**
     * Returns true iff [fix] is a valid, recent GPS fix suitable as a vehicle route origin.
     */
    fun isValidRouteOriginFix(
        fix: GpsFix?,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (fix == null) return false
        if (!isValidCoordinate(fix.lat, fix.lon)) return false
        if (fix.accuracyMeters < 0f || fix.accuracyMeters > MAX_ROUTE_ORIGIN_ACCURACY_METERS) {
            return false
        }
        if (fix.timestampMs > 0L) {
            val ageMs = nowMs - fix.timestampMs
            if (ageMs > MAX_ROUTE_ORIGIN_FIX_AGE_MS || ageMs < -30_000L) {
                return false
            }
        }
        return true
    }

    /**
     * Resolves a real route origin for turn-by-turn route calculation.
     *
     * Priority:
     * 1. [explicitOrigin] (when the caller/user explicitly chose a start location)
     * 2. [activeNavSnapped] (only when actively navigating with a valid snapped position)
     * 3. [currentFix] if [isValidRouteOriginFix] is true
     * 4. `null` — caller MUST wait for GPS rather than silently routing from Eugene or map center.
     */
    fun resolveVehicleRouteOrigin(
        currentFix: GpsFix?,
        activeNavSnapped: LatLon?,
        isActivelyNavigating: Boolean = false,
        explicitOrigin: LatLon? = null,
        nowMs: Long = System.currentTimeMillis()
    ): LatLon? {
        if (explicitOrigin != null && isValidCoordinate(explicitOrigin.lat, explicitOrigin.lon)) {
            return explicitOrigin
        }
        if (isActivelyNavigating && activeNavSnapped != null &&
            isValidCoordinate(activeNavSnapped.lat, activeNavSnapped.lon)
        ) {
            return activeNavSnapped
        }
        if (isValidRouteOriginFix(currentFix, nowMs)) {
            return LatLon(currentFix!!.lat, currentFix.lon)
        }
        return null
    }

    /**
     * Resolves a fallback location strictly for visual map centering or search distance sorting
     * when no GPS fix is available yet. NEVER pass this result as a vehicle route origin.
     */
    fun resolveVisualMapCenter(
        currentFix: GpsFix?,
        activeNavSnapped: LatLon?,
        installedPackCodes: Collection<String> = emptyList(),
        nowMs: Long = System.currentTimeMillis()
    ): LatLon {
        if (isValidRouteOriginFix(currentFix, nowMs)) {
            return LatLon(currentFix!!.lat, currentFix.lon)
        }
        if (activeNavSnapped != null && isValidCoordinate(activeNavSnapped.lat, activeNavSnapped.lon)) {
            return activeNavSnapped
        }
        val firstInstalled = installedPackCodes
            .asSequence()
            .map { it.trim().lowercase() }
            .mapNotNull { UsStatesCatalog.byCode[it] }
            .firstOrNull()
        if (firstInstalled != null) {
            return LatLon(firstInstalled.centerLat, firstInstalled.centerLon)
        }
        return LatLon(DEFAULT_VISUAL_CENTER_LAT, DEFAULT_VISUAL_CENTER_LON)
    }
}

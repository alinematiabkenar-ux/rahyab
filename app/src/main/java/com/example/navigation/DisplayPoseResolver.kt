package com.example.navigation

/**
 * S5: Single shared vehicle display pose published by the active navigation owner and consumed
 * by both the phone map and the Android Auto car map.
 *
 * Uses monotonic [poseElapsedMs] (`SystemClock.elapsedRealtime` / `Location.elapsedRealtimeNanos`)
 * so animation timing never depends on wall-clock `System.currentTimeMillis()`.
 */
data class DisplayPose(
    val seq: Long,
    val lat: Double,
    val lon: Double,
    val bearingDeg: Float,
    val speedMps: Float,
    val poseElapsedMs: Long,
    val routeId: String?,
    val isNavigating: Boolean,
    val isSimulated: Boolean,
    val source: String
)

/**
 * Pure helper matching the exact phone map position & heading resolution used by
 * `DriveScreen` + `MapLibreMapContainer`, so both phone and Android Auto render the same pose.
 */
object DisplayPoseResolver {

    const val SOURCE_NAV_SNAPPED = "nav_snapped"
    const val SOURCE_NAV_RAW_GPS = "nav_raw_gps"
    const val SOURCE_SIMULATION = "simulation"
    const val SOURCE_FREE_DRIVE = "free_drive"

    fun resolve(
        seq: Long,
        navState: ActiveNavigationState,
        gpsFix: GpsFix?,
        userHeadingDegrees: Float,
        nowElapsedMs: Long
    ): DisplayPose? {
        val snappedNavLoc = if (navState.isNavigating) navState.snappedLocation else null
        val loc = snappedNavLoc ?: gpsFix?.let { LatLon(it.lat, it.lon) } ?: return null

        val rawBearing = if (navState.isNavigating) {
            navState.snappedBearing
        } else {
            userHeadingDegrees
        }
        val bearingDeg = if (rawBearing.isFinite()) CompassTracker.normalizeAngle(rawBearing) else 0f

        val rawSpeed = if (navState.isNavigating) {
            navState.currentSpeedMps
        } else {
            gpsFix?.speedMps ?: 0f
        }
        val speedMps = if (rawSpeed.isFinite()) rawSpeed.coerceAtLeast(0f) else 0f

        val poseElapsedMs = when {
            navState.isSimulatingDrive -> nowElapsedMs
            gpsFix != null && gpsFix.elapsedRealtimeMs > 0L -> gpsFix.elapsedRealtimeMs
            else -> nowElapsedMs
        }

        val source = when {
            navState.isNavigating && navState.isSimulatingDrive -> SOURCE_SIMULATION
            navState.isNavigating && snappedNavLoc != null && !navState.isOffRoute -> SOURCE_NAV_SNAPPED
            navState.isNavigating -> SOURCE_NAV_RAW_GPS
            else -> SOURCE_FREE_DRIVE
        }

        return DisplayPose(
            seq = seq,
            lat = loc.lat,
            lon = loc.lon,
            bearingDeg = bearingDeg,
            speedMps = speedMps,
            poseElapsedMs = poseElapsedMs,
            routeId = if (navState.isNavigating) navState.route?.id else null,
            isNavigating = navState.isNavigating,
            isSimulated = navState.isNavigating && navState.isSimulatingDrive,
            source = source
        )
    }

    /**
     * S5/S6: Shared animation duration formula used identically on Phone and Android Auto
     * for real GPS fixes based on monotonic inter-fix interval.
     */
    fun computePoseAnimDurationMs(
        prevPoseElapsedMs: Long,
        currentPoseElapsedMs: Long,
        isSimulated: Boolean,
        simMultiplier: Int = 1,
        forceImmediate: Boolean = false
    ): Int {
        if (forceImmediate) return 450
        if (isSimulated) {
            return when {
                simMultiplier >= 16 -> 0
                simMultiplier >= 8 -> 140
                else -> 220
            }
        }
        if (prevPoseElapsedMs <= 0L || currentPoseElapsedMs <= prevPoseElapsedMs) {
            return 900
        }
        val dtMs = currentPoseElapsedMs - prevPoseElapsedMs
        return dtMs.coerceIn(MIN_POSE_ANIM_MS, MAX_POSE_ANIM_MS).toInt()
    }

    const val MIN_POSE_ANIM_MS = 300L
    const val MAX_POSE_ANIM_MS = 1_200L
}

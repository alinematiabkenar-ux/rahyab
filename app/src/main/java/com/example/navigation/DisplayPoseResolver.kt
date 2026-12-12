package com.example.navigation

/**
 * S5/F1: Shared vehicle display pose published by the active navigation owner for phone and car.
 * Uses monotonic [poseElapsedMs] so animation timing never depends on wall-clock time.
 */
data class DisplayPose(
    val seq: Long, val lat: Double, val lon: Double, val bearingDeg: Float, val speedMps: Float,
    val poseElapsedMs: Long, val routeId: String?, val isNavigating: Boolean, val isSimulated: Boolean,
    val source: String, val isHeadingOnly: Boolean = false, val fixElapsedMs: Long = poseElapsedMs,
    val gpsAccuracyMeters: Float = Float.NaN, val hasRealGpsFix: Boolean = false
)

/** Pure helper matching the exact phone map position & heading resolution for phone and car. */
object DisplayPoseResolver {

    const val SOURCE_NAV_SNAPPED = "nav_snapped"
    const val SOURCE_NAV_RAW_GPS = "nav_raw_gps"
    const val SOURCE_SIMULATION = "simulation"
    const val SOURCE_FREE_DRIVE = "free_drive"

    fun resolve(
        seq: Long, navState: ActiveNavigationState, gpsFix: GpsFix?, userHeadingDegrees: Float, nowElapsedMs: Long
    ): DisplayPose? {
        val snappedNavLoc = if (navState.isNavigating) navState.snappedLocation else null
        val loc = snappedNavLoc ?: gpsFix?.let { LatLon(it.lat, it.lon) } ?: return null
        val rawBearing = if (navState.isNavigating) navState.snappedBearing else userHeadingDegrees
        val bearingDeg = if (rawBearing.isFinite()) CompassTracker.normalizeAngle(rawBearing) else 0f
        val rawSpeed = if (navState.isNavigating) navState.currentSpeedMps else (gpsFix?.speedMps ?: 0f)
        val speedMps = if (rawSpeed.isFinite()) rawSpeed.coerceAtLeast(0f) else 0f
        val isSim = navState.isNavigating && navState.isSimulatingDrive
        val hasRealFix = !isSim && gpsFix != null && gpsFix.elapsedRealtimeMs > 0L
        val rawElapsedMs = when {
            isSim -> nowElapsedMs
            hasRealFix -> gpsFix!!.elapsedRealtimeMs
            else -> 0L
        }
        val poseElapsed = if (rawElapsedMs > 0L) rawElapsedMs else nowElapsedMs
        val accuracyMeters = when {
            isSim -> 3.0f
            gpsFix != null && gpsFix.accuracyMeters.isFinite() && gpsFix.accuracyMeters > 0f -> gpsFix.accuracyMeters
            else -> Float.NaN
        }
        val source = when {
            isSim -> SOURCE_SIMULATION
            navState.isNavigating && snappedNavLoc != null && !navState.isOffRoute -> SOURCE_NAV_SNAPPED
            navState.isNavigating -> SOURCE_NAV_RAW_GPS
            else -> SOURCE_FREE_DRIVE
        }
        return DisplayPose(
            seq = seq, lat = loc.lat, lon = loc.lon, bearingDeg = bearingDeg, speedMps = speedMps,
            poseElapsedMs = poseElapsed, routeId = if (navState.isNavigating) navState.route?.id else null,
            isNavigating = navState.isNavigating, isSimulated = isSim,
            source = source, isHeadingOnly = false, fixElapsedMs = rawElapsedMs,
            gpsAccuracyMeters = accuracyMeters, hasRealGpsFix = hasRealFix
        )
    }

    /**
     * S5/S6/F2: Shared animation duration formula used identically on Phone and Android Auto.
     * When interval is <= 0, reuses [lastValidIntervalMs] (clamped 300..1200 ms), or 1000 ms if none.
     */
    fun computePoseAnimDurationMs(
        prevPoseElapsedMs: Long,
        currentPoseElapsedMs: Long,
        isSimulated: Boolean,
        simMultiplier: Int = 1,
        forceImmediate: Boolean = false,
        lastValidIntervalMs: Long = 0L
    ): Int {
        if (forceImmediate) return 450
        if (isSimulated) {
            return when {
                simMultiplier >= 16 -> 0
                simMultiplier >= 8 -> 140
                else -> 220
            }
        }
        val dtMs = if (prevPoseElapsedMs > 0L) currentPoseElapsedMs - prevPoseElapsedMs else 0L
        if (dtMs > 0L) return dtMs.coerceIn(MIN_POSE_ANIM_MS, MAX_POSE_ANIM_MS).toInt()
        return if (lastValidIntervalMs > 0L) {
            lastValidIntervalMs.coerceIn(MIN_POSE_ANIM_MS, MAX_POSE_ANIM_MS).toInt()
        } else {
            DEFAULT_POSE_ANIM_MS
        }
    }

    fun nextLastValidIntervalMs(prevPoseElapsedMs: Long, currentPoseElapsedMs: Long, currentLastValidMs: Long): Long {
        if (prevPoseElapsedMs > 0L && currentPoseElapsedMs > prevPoseElapsedMs) {
            return (currentPoseElapsedMs - prevPoseElapsedMs).coerceIn(MIN_POSE_ANIM_MS, MAX_POSE_ANIM_MS)
        }
        return currentLastValidMs
    }

    const val MIN_POSE_ANIM_MS = 300L
    const val MAX_POSE_ANIM_MS = 1_200L
    const val DEFAULT_POSE_ANIM_MS = 1_000
}

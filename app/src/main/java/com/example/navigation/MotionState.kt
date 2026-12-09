package com.example.navigation

import kotlin.math.exp

/**
 * G3: Pure-Kotlin vehicle motion estimator for navigation timing decisions.
 *
 * Responsibilities:
 * - Exponentially smooths speed (`tau = 2.5 s`), resets after a time gap `> 5 s`, and ignores
 *   poor-accuracy fixes (`accuracyMeters > 50 m`) by retaining the last valid motion estimate.
 * - Selects GPS bearing when smoothed speed `>= 3 m/s` and valid bearing is available, else falls
 *   back to the matched route bearing.
 * - Computes timing-only latency compensation along the route via [RouteGeoIndex]:
 *   `lookahead = smoothedSpeed * clamp(fixAge + 0.35 s, 0, 2 s)`.
 *   This compensated progress is used ONLY for cue/focus/panel/junction/widening timing and never
 *   shifts the rendered map marker.
 */
data class MotionSnapshot(
    val smoothedSpeedMps: Float = 0f,
    val bearingDegrees: Float = 0f,
    val fixAgeSeconds: Double = 0.0,
    val lookaheadSeconds: Double = 0.0,
    val lookaheadMeters: Double = 0.0,
    val rawProgressMeters: Double = 0.0,
    val compensatedProgressMeters: Double = 0.0,
    val wasFixIgnoredForAccuracy: Boolean = false
) {
    /** Remaining distance along [geoIndex] from the timing-compensated position to [targetVertexIdx]. */
    fun compensatedDistanceToVertex(geoIndex: RouteGeoIndex, targetVertexIdx: Int): Double =
        geoIndex.distanceToVertex(compensatedProgressMeters, targetVertexIdx)
}

class MotionState {

    private var hasInitializedSpeed: Boolean = false
    private var smoothedSpeedMps: Float = 0f
    private var lastValidEventTimeMs: Long = 0L
    private var lastValidBearingDeg: Float = 0f
    private var hasLastValidBearing: Boolean = false

    fun reset() {
        hasInitializedSpeed = false
        smoothedSpeedMps = 0f
        lastValidEventTimeMs = 0L
        lastValidBearingDeg = 0f
        hasLastValidBearing = false
    }

    /** Current exponentially smoothed speed in m/s (0 until first valid fix). */
    val currentSmoothedSpeedMps: Float get() = smoothedSpeedMps

    /**
     * Updates motion state from [fix] and produces a timing-only [MotionSnapshot] along [geoIndex].
     */
    fun update(
        fix: GpsFix,
        rawProgressMeters: Double,
        routeBearingDegrees: Float,
        geoIndex: RouteGeoIndex?,
        nowMs: Long = System.currentTimeMillis()
    ): MotionSnapshot {
        val accuracyIgnored = fix.accuracyMeters.isFinite() && fix.accuracyMeters > MAX_VALID_ACCURACY_METERS
        val eventTimeMs = if (fix.timestampMs > 0L) fix.timestampMs else nowMs
        val fixAgeSec = computeFixAgeSeconds(fix.timestampMs, nowMs)

        if (!accuracyIgnored) {
            val rawSpeed = if (fix.speedMps.isFinite() && fix.speedMps >= 0f) fix.speedMps else 0f
            if (!hasInitializedSpeed) {
                smoothedSpeedMps = rawSpeed
                hasInitializedSpeed = true
            } else {
                val dtSec = ((eventTimeMs - lastValidEventTimeMs) / 1000.0)
                if (dtSec > GAP_RESET_SECONDS || dtSec < 0.0) {
                    // Gap > 5 s (or non-monotonic clock reset): re-seed directly from current fix
                    smoothedSpeedMps = rawSpeed
                } else if (dtSec > 0.0) {
                    val alpha = 1.0 - exp(-dtSec / SPEED_SMOOTH_TAU_SECONDS)
                    smoothedSpeedMps = (smoothedSpeedMps + alpha * (rawSpeed - smoothedSpeedMps)).toFloat()
                }
            }
            lastValidEventTimeMs = eventTimeMs
        }

        val gpsBearingUsable = !accuracyIgnored &&
            smoothedSpeedMps >= GPS_BEARING_MIN_SPEED_MPS &&
            fix.bearing.isFinite() &&
            (fix.hasBearing || fix.provider == "simulation")

        val resolvedBearing = when {
            gpsBearingUsable -> GeoMath.normalizeBearingDegrees(fix.bearing.toDouble()).toFloat()
            routeBearingDegrees.isFinite() -> GeoMath.normalizeBearingDegrees(routeBearingDegrees.toDouble()).toFloat()
            hasLastValidBearing -> lastValidBearingDeg
            else -> 0f
        }
        if (!accuracyIgnored || !hasLastValidBearing) {
            lastValidBearingDeg = resolvedBearing
            hasLastValidBearing = true
        }

        val lookaheadSec = (fixAgeSec + PIPELINE_LATENCY_SECONDS).coerceIn(0.0, MAX_LOOKAHEAD_SECONDS)
        val lookaheadMeters = if (smoothedSpeedMps > 0.05f) {
            smoothedSpeedMps.toDouble() * lookaheadSec
        } else {
            0.0
        }
        val maxRouteDist = geoIndex?.totalDistanceMeters ?: Double.MAX_VALUE
        val clampedRawProgress = rawProgressMeters.coerceIn(0.0, maxRouteDist)
        val compensatedProgress = (clampedRawProgress + lookaheadMeters).coerceAtMost(maxRouteDist)

        return MotionSnapshot(
            smoothedSpeedMps = smoothedSpeedMps,
            bearingDegrees = resolvedBearing,
            fixAgeSeconds = fixAgeSec,
            lookaheadSeconds = lookaheadSec,
            lookaheadMeters = lookaheadMeters,
            rawProgressMeters = clampedRawProgress,
            compensatedProgressMeters = compensatedProgress,
            wasFixIgnoredForAccuracy = accuracyIgnored
        )
    }

    companion object {
        const val SPEED_SMOOTH_TAU_SECONDS = 2.5
        const val GAP_RESET_SECONDS = 5.0
        const val MAX_VALID_ACCURACY_METERS = 50.0f
        const val GPS_BEARING_MIN_SPEED_MPS = 3.0f
        const val PIPELINE_LATENCY_SECONDS = 0.35
        const val MAX_LOOKAHEAD_SECONDS = 2.0
        private const val MAX_PLAUSIBLE_FIX_AGE_MS = 30_000L

        fun computeFixAgeSeconds(fixTimestampMs: Long, nowMs: Long): Double {
            if (fixTimestampMs <= 0L || nowMs < fixTimestampMs) return 0.0
            val ageMs = nowMs - fixTimestampMs
            if (ageMs > MAX_PLAUSIBLE_FIX_AGE_MS) return 0.0
            return (ageMs / 1000.0).coerceIn(0.0, MAX_LOOKAHEAD_SECONDS)
        }
    }
}

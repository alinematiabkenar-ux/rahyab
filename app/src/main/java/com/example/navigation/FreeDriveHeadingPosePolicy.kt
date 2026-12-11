package com.example.navigation

import kotlin.math.abs

/**
 * F1: Pure gating & construction logic for free-drive heading-only [DisplayPose] updates.
 *
 * In free drive (not navigating, not simulating), when the throttled user heading changes
 * by at least [MIN_HEADING_DELTA_DEG] (2 degrees) and at least [MIN_INTERVAL_MS] (100 ms)
 * have elapsed since the last published pose, publishes a heading-only pose with a new `seq`,
 * identical position/speed/`poseElapsedMs`, and `isHeadingOnly = true`.
 */
object FreeDriveHeadingPosePolicy {
    const val MIN_HEADING_DELTA_DEG = 2.0f
    const val MIN_INTERVAL_MS = 100L
    const val HEADING_ONLY_ANIM_MS = 150

    fun shouldPublishHeadingOnlyPose(
        lastPose: DisplayPose?,
        lastPublishElapsedMs: Long,
        isNavigating: Boolean,
        isSimulating: Boolean,
        newBearingDeg: Float,
        nowElapsedMs: Long
    ): Boolean {
        if (isNavigating || isSimulating) return false
        if (lastPose == null || lastPose.isNavigating || lastPose.isSimulated) return false
        if (!newBearingDeg.isFinite()) return false
        if (lastPublishElapsedMs != Long.MIN_VALUE && nowElapsedMs - lastPublishElapsedMs < MIN_INTERVAL_MS) {
            return false
        }
        val normalized = CompassTracker.normalizeAngle(newBearingDeg)
        val delta = abs(CompassTracker.shortestAngleDelta(lastPose.bearingDeg, normalized))
        return delta >= MIN_HEADING_DELTA_DEG
    }

    fun buildHeadingOnlyPose(
        seq: Long,
        lastPose: DisplayPose,
        newBearingDeg: Float
    ): DisplayPose = lastPose.copy(
        seq = seq,
        bearingDeg = CompassTracker.normalizeAngle(newBearingDeg),
        isHeadingOnly = true
    )
}

/**
 * F2: Tracks monotonic pose timestamps and last valid inter-pose interval so phone and car
 * share the exact same animation duration formula even when a pose interval is 0 or <= 0.
 */
class PoseIntervalTracker {
    @Volatile private var lastPoseElapsedMs: Long = 0L
    @Volatile private var lastValidIntervalMs: Long = 0L

    fun nextAnimDurationMs(
        poseElapsedMs: Long,
        isSimulated: Boolean,
        simMultiplier: Int = 1,
        forceImmediate: Boolean = false
    ): Int {
        val prev = lastPoseElapsedMs
        val duration = DisplayPoseResolver.computePoseAnimDurationMs(
            prevPoseElapsedMs = prev,
            currentPoseElapsedMs = poseElapsedMs,
            isSimulated = isSimulated,
            simMultiplier = simMultiplier,
            forceImmediate = forceImmediate,
            lastValidIntervalMs = lastValidIntervalMs
        )
        if (!isSimulated && poseElapsedMs > 0L) {
            lastValidIntervalMs = DisplayPoseResolver.nextLastValidIntervalMs(prev, poseElapsedMs, lastValidIntervalMs)
            if (poseElapsedMs > prev) lastPoseElapsedMs = poseElapsedMs
        }
        return duration
    }

    fun reset() {
        lastPoseElapsedMs = 0L
        lastValidIntervalMs = 0L
    }
}

package com.example.navigation

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * G7: Pace-adjusted ETA estimator backed by [RouteGeoIndex].
 *
 * Replaces the uniform-speed `durationSeconds * fractionRemaining` 65/35 blend with:
 * - `remainingTimeSeconds = max(10.0, geoIndex.expectedRemainingTimeSeconds(progress) * pace)`
 * - `timeToNextManeuverSeconds = geoIndex.expectedTimeBetween(progress, upcomingProgress) * pace`
 * - `pace` is a 3-minute (`tau = 180 s`) exponential moving average of
 *   `actualElapsed / expectedTimeForDistanceCovered`, clamped strictly to `0.6..1.6`.
 * - Pace updates pause (and discard stationary wait time) whenever the vehicle is stopped
 *   (`speedMps < 0.8 m/s`) for more than `90 s`, and short red-light stops never spike ETA.
 */
class RouteEtaEstimator {

    data class Estimate(
        val remainingTimeSeconds: Double,
        val timeToNextManeuverSeconds: Double,
        val paceFactor: Double,
        val isPacePausedForStop: Boolean
    )

    private var trackedRouteId: String? = null
    private var paceFactor: Double = 1.0
    private var hasLastSample: Boolean = false
    private var lastProgressMeters: Double = 0.0
    private var lastEventTimeMs: Long = 0L
    private var stoppedSinceMs: Long = 0L
    private var isPausedForLongStop: Boolean = false
    private var pendingActualSec: Double = 0.0
    private var pendingExpectedSec: Double = 0.0
    private var hasPendingStopTime: Boolean = false

    val currentPaceFactor: Double get() = paceFactor

    fun reset() {
        trackedRouteId = null
        paceFactor = 1.0
        hasLastSample = false
        lastProgressMeters = 0.0
        lastEventTimeMs = 0L
        stoppedSinceMs = 0L
        isPausedForLongStop = false
        pendingActualSec = 0.0
        pendingExpectedSec = 0.0
        hasPendingStopTime = false
    }

    fun update(
        routeId: String,
        geoIndex: RouteGeoIndex,
        progressMeters: Double,
        upcomingTargetVertexIdx: Int,
        speedMps: Float,
        eventTimeMs: Long
    ): Estimate {
        if (trackedRouteId != routeId) {
            reset()
            trackedRouteId = routeId
        }

        val clampedProgress = progressMeters.coerceIn(0.0, geoIndex.totalDistanceMeters)
        val isStopped = !speedMps.isFinite() || speedMps < STOPPED_SPEED_MPS

        if (!hasLastSample) {
            hasLastSample = true
            lastProgressMeters = clampedProgress
            lastEventTimeMs = eventTimeMs
            if (isStopped) stoppedSinceMs = eventTimeMs
        } else {
            val dtSec = ((eventTimeMs - lastEventTimeMs) / 1000.0).coerceAtLeast(0.0)
            if (dtSec > MAX_VALID_FIX_GAP_SEC) {
                // Long GPS/background gap: discard unmeasured interval without corrupting pace
                pendingActualSec = 0.0
                pendingExpectedSec = 0.0
                hasPendingStopTime = false
                stoppedSinceMs = if (isStopped) eventTimeMs else 0L
                isPausedForLongStop = false
            } else if (dtSec > 0.0) {
                if (isStopped) {
                    if (stoppedSinceMs == 0L) {
                        stoppedSinceMs = lastEventTimeMs
                    }
                    val stoppedDurationMs = (eventTimeMs - stoppedSinceMs).coerceAtLeast(0L)
                    if (stoppedDurationMs > STOP_PAUSE_THRESHOLD_MS) {
                        // Paused while stopped > 90 s: discard stationary wait time so pace stays frozen
                        isPausedForLongStop = true
                        pendingActualSec = 0.0
                        pendingExpectedSec = 0.0
                        hasPendingStopTime = false
                    } else if (!isPausedForLongStop) {
                        pendingActualSec += dtSec
                        hasPendingStopTime = true
                    }
                } else {
                    val wasLongStopped = isPausedForLongStop
                    stoppedSinceMs = 0L
                    isPausedForLongStop = false

                    val deltaProgress = clampedProgress - lastProgressMeters
                    if (!wasLongStopped && deltaProgress > MIN_PROGRESS_DELTA_METERS) {
                        val expectedDeltaSec = geoIndex.expectedTimeBetween(lastProgressMeters, clampedProgress)
                        if (expectedDeltaSec > 0.05) {
                            pendingActualSec += dtSec
                            pendingExpectedSec += expectedDeltaSec

                            val requiredExpected = if (hasPendingStopTime) {
                                POST_STOP_MIN_EXPECTED_SEC
                            } else {
                                MOVING_MIN_EXPECTED_SEC
                            }
                            if (pendingExpectedSec >= requiredExpected) {
                                val observedRatio = (pendingActualSec / pendingExpectedSec)
                                    .coerceIn(MIN_PACE_FACTOR, MAX_PACE_FACTOR)
                                // Weight the 3-min EMA by effective moving time so a single red light
                                // gently nudges pace rather than causing a large step jump.
                                val effectiveWindowSec = min(
                                    pendingActualSec,
                                    pendingExpectedSec * MAX_PACE_FACTOR
                                )
                                val alpha = 1.0 - exp(-effectiveWindowSec / EMA_TAU_SECONDS)
                                paceFactor = (paceFactor + alpha * (observedRatio - paceFactor))
                                    .coerceIn(MIN_PACE_FACTOR, MAX_PACE_FACTOR)
                                pendingActualSec = 0.0
                                pendingExpectedSec = 0.0
                                hasPendingStopTime = false
                            }
                        }
                    } else if (wasLongStopped) {
                        pendingActualSec = 0.0
                        pendingExpectedSec = 0.0
                        hasPendingStopTime = false
                    }
                }
            }
            lastProgressMeters = clampedProgress
            lastEventTimeMs = eventTimeMs
        }

        val remainingExpected = geoIndex.expectedRemainingTimeSeconds(clampedProgress)
        val remainingTime = max(MIN_REMAINING_ETA_SECONDS, remainingExpected * paceFactor)
        val upcomingProgress = geoIndex.vertexProgressMeters(upcomingTargetVertexIdx)
        val expectedToNext = geoIndex.expectedTimeBetween(clampedProgress, upcomingProgress)
        val timeToNext = (expectedToNext * paceFactor).coerceAtLeast(0.0)

        return Estimate(
            remainingTimeSeconds = remainingTime,
            timeToNextManeuverSeconds = timeToNext,
            paceFactor = paceFactor,
            isPacePausedForStop = isPausedForLongStop
        )
    }

    companion object {
        const val EMA_TAU_SECONDS = 180.0
        const val MIN_PACE_FACTOR = 0.6
        const val MAX_PACE_FACTOR = 1.6
        const val STOP_PAUSE_THRESHOLD_MS = 90_000L
        const val MIN_REMAINING_ETA_SECONDS = 10.0
        const val STOPPED_SPEED_MPS = 0.8f
        private const val MAX_VALID_FIX_GAP_SEC = 60.0
        private const val MIN_PROGRESS_DELTA_METERS = 0.5
        private const val MOVING_MIN_EXPECTED_SEC = 0.5
        private const val POST_STOP_MIN_EXPECTED_SEC = 5.0
    }
}

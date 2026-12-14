package com.example.navigation

/**
 * S3: Single active navigation owner so Phone and Android Auto Headless never process GPS fixes,
 * mutate navigation state, or trigger reroutes at the same time.
 */
enum class NavigationOwner {
    NONE,
    PHONE,
    HEADLESS
}

/**
 * Tracks the active owner and monotonically increasing generation across handoffs.
 */
class NavigationOwnerTracker(
    private val clockMs: () -> Long = { CarSyncDiagnosticsStore.monotonicMs() }
) {
    private val lock = Any()

    @Volatile
    var currentOwner: NavigationOwner = NavigationOwner.NONE
        private set

    @Volatile
    var ownerGeneration: Long = 0L
        private set

    val handoffGrace = HandoffGraceGuard()

    fun isCurrentOwner(owner: NavigationOwner): Boolean = currentOwner == owner

    fun transitionTo(
        nextOwner: NavigationOwner,
        reason: String,
        activateGrace: Boolean = false
    ): Long = synchronized(lock) {
        val prev = currentOwner
        if (prev == nextOwner) {
            return ownerGeneration
        }
        ownerGeneration += 1L
        currentOwner = nextOwner
        val now = clockMs()
        if (activateGrace && nextOwner != NavigationOwner.NONE) {
            handoffGrace.markHandoff(now)
        } else if (nextOwner == NavigationOwner.NONE) {
            handoffGrace.reset()
        }
        CarSyncDiagnosticsStore.recordOwnerChange(prev.name, nextOwner.name, ownerGeneration, reason, now)
        ownerGeneration
    }

    fun resetForTest() = synchronized(lock) {
        currentOwner = NavigationOwner.NONE
        ownerGeneration = 0L
        handoffGrace.reset()
    }
}

/**
 * S3: Suppresses automatic reroutes for 6 seconds or 4 GPS fixes (whichever is longer) after
 * any Phone <-> Headless handoff, unless the vehicle has 3 consecutive accurate fixes (<= 25 m)
 * more than 80 m off-route. Never blocks maneuver progress or voice cues.
 */
class HandoffGraceGuard {
    private val lock = Any()
    private var graceStartedElapsedMs: Long = -1L
    private var fixesSinceHandoff: Int = 0
    private var consecutiveStrongOffRouteFixes: Int = 0

    fun markHandoff(nowElapsedMs: Long) = synchronized(lock) {
        graceStartedElapsedMs = nowElapsedMs
        fixesSinceHandoff = 0
        consecutiveStrongOffRouteFixes = 0
    }

    fun reset() = synchronized(lock) {
        graceStartedElapsedMs = -1L
        fixesSinceHandoff = 0
        consecutiveStrongOffRouteFixes = 0
    }

    fun onFixProcessed(fix: GpsFix, offRouteMeters: Double, nowElapsedMs: Long) {
        synchronized(lock) {
            if (graceStartedElapsedMs < 0L) return
            fixesSinceHandoff += 1
            val accurate = fix.accuracyMeters > 0f && fix.accuracyMeters <= EMERGENCY_ACCURACY_MAX_M
            if (accurate && offRouteMeters > EMERGENCY_OFF_ROUTE_MIN_M) {
                consecutiveStrongOffRouteFixes += 1
            } else {
                consecutiveStrongOffRouteFixes = 0
            }
            if ((nowElapsedMs - graceStartedElapsedMs) >= GRACE_DURATION_MS && fixesSinceHandoff >= GRACE_FIX_COUNT) {
                graceStartedElapsedMs = -1L
                consecutiveStrongOffRouteFixes = 0
            }
        }
    }

    fun isGraceActive(nowElapsedMs: Long): Boolean = synchronized(lock) {
        if (graceStartedElapsedMs < 0L) return false
        (nowElapsedMs - graceStartedElapsedMs) < GRACE_DURATION_MS || fixesSinceHandoff < GRACE_FIX_COUNT
    }

    fun shouldBlockReroute(fix: GpsFix, offRouteMeters: Double, nowElapsedMs: Long): Boolean = synchronized(lock) {
        if (graceStartedElapsedMs < 0L) return false
        val stillInWindow = (nowElapsedMs - graceStartedElapsedMs) < GRACE_DURATION_MS ||
            fixesSinceHandoff < GRACE_FIX_COUNT
        if (!stillInWindow) {
            graceStartedElapsedMs = -1L
            return false
        }
        val strongEmergency = consecutiveStrongOffRouteFixes >= EMERGENCY_CONSECUTIVE_FIXES &&
            fix.accuracyMeters > 0f && fix.accuracyMeters <= EMERGENCY_ACCURACY_MAX_M &&
            offRouteMeters > EMERGENCY_OFF_ROUTE_MIN_M
        !strongEmergency
    }

    companion object {
        const val GRACE_DURATION_MS = 6_000L
        const val GRACE_FIX_COUNT = 4
        const val EMERGENCY_ACCURACY_MAX_M = 25f
        const val EMERGENCY_OFF_ROUTE_MIN_M = 80.0
        const val EMERGENCY_CONSECUTIVE_FIXES = 3
    }
}

/**
 * S3: Shared GPS fix normalization applied identically by both Phone and Headless owners
 * before calling `NavigationSessionController.processGpsFix`.
 */
object SharedFixPreprocessor {
    fun prepareFix(raw: GpsFix, fallbackElapsedMs: Long = CarSyncDiagnosticsStore.monotonicMs()): GpsFix {
        val normBearing = if (raw.bearing.isFinite()) CompassTracker.normalizeAngle(raw.bearing) else 0f
        val safeSpeed = if (raw.speedMps.isFinite()) raw.speedMps.coerceAtLeast(0f) else 0f
        val safeAccuracy = if (raw.accuracyMeters.isFinite()) raw.accuracyMeters.coerceAtLeast(0f) else 0f
        val safeElapsed = if (raw.elapsedRealtimeMs > 0L) raw.elapsedRealtimeMs else fallbackElapsedMs
        return raw.copy(
            bearing = normBearing,
            speedMps = safeSpeed,
            accuracyMeters = safeAccuracy,
            elapsedRealtimeMs = safeElapsed
        )
    }

    fun computeOffRouteMeters(state: ActiveNavigationState, fix: GpsFix): Double {
        val snapped = state.snappedLocation ?: return 0.0
        return GeoMath.haversineMeters(fix.lat, fix.lon, snapped.lat, snapped.lon)
    }
}

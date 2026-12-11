package com.example.navigation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

enum class RerouteDecision {
    ACCEPTED,
    BLOCKED_NOT_OWNER,
    BLOCKED_IN_FLIGHT,
    BLOCKED_HANDOFF_GRACE,
    BLOCKED_COOLDOWN
}

/**
 * S4: Single reroute coordinator owned by [RahYabNavigationHub].
 *
 * Enforces:
 * - Only the current [NavigationOwner] can request a reroute.
 * - Only one reroute can be in flight at any time.
 * - Handoff grace window suppression (6 s or 4 fixes, overridden by 3 consecutive accurate >80 m fixes).
 * - 10-second cooldown after an applied reroute unless diverging > 150 m further off-route.
 * - Result validation against captured `(ownerGeneration, destinationKey, isNavigating)`.
 * - Always clears `isRerouting` on success, failure, discard, or cancellation.
 * - Speaks "rerouting" at most once per accepted request (never for blocked requests).
 */
class RerouteCoordinator(
    private val scope: CoroutineScope,
    private val ownerTracker: NavigationOwnerTracker,
    private val clockMs: () -> Long = { CarSyncDiagnosticsStore.monotonicMs() }
) {
    private val lock = Any()
    private var inFlightJob: Job? = null
    private var lastAppliedRerouteElapsedMs: Long = -1L
    private var lastCooldownOffRouteMeters: Double = 0.0
    private var clearFlagCallback: (() -> Unit)? = null

    val isRerouteInFlight: Boolean
        get() = synchronized(lock) { inFlightJob?.isActive == true }

    fun reset() = synchronized(lock) {
        inFlightJob?.cancel()
        inFlightJob = null
        lastAppliedRerouteElapsedMs = -1L
        lastCooldownOffRouteMeters = 0.0
        clearFlagCallback?.invoke()
        clearFlagCallback = null
    }

    fun cancelActive(reason: String = "cancelled") {
        val clearCb: (() -> Unit)?
        val hadActive: Boolean
        synchronized(lock) {
            hadActive = inFlightJob?.isActive == true
            inFlightJob?.cancel()
            inFlightJob = null
            clearCb = clearFlagCallback
            clearFlagCallback = null
        }
        if (hadActive) {
            CarSyncDiagnosticsStore.recordRerouteResult(applied = false, detail = reason, nowElapsedMs = clockMs())
        }
        clearCb?.invoke()
    }

    fun request(
        origin: NavigationOwner,
        fix: GpsFix,
        reason: String,
        offRouteMeters: Double,
        destinationKey: String,
        isStillNavigating: () -> Boolean,
        currentDestinationKey: () -> String,
        onAcceptedMarkAndSpeak: () -> Unit,
        executeRouting: suspend () -> Result<OfflineRoute?>,
        onApplyRoute: suspend (OfflineRoute) -> Unit,
        onClearReroutingFlag: () -> Unit
    ): RerouteDecision {
        val nowMs = clockMs()
        val capturedGen: Long

        synchronized(lock) {
            if (!ownerTracker.isCurrentOwner(origin)) {
                CarSyncDiagnosticsStore.recordRerouteRequest(
                    origin.name, reason, offRouteMeters, accepted = false, detail = "not_owner(cur=${ownerTracker.currentOwner})", nowElapsedMs = nowMs
                )
                return RerouteDecision.BLOCKED_NOT_OWNER
            }
            if (inFlightJob?.isActive == true) {
                CarSyncDiagnosticsStore.recordRerouteRequest(
                    origin.name, reason, offRouteMeters, accepted = false, detail = "in_flight", nowElapsedMs = nowMs
                )
                return RerouteDecision.BLOCKED_IN_FLIGHT
            }
            if (ownerTracker.handoffGrace.shouldBlockReroute(fix, offRouteMeters, nowMs)) {
                CarSyncDiagnosticsStore.recordRerouteRequest(
                    origin.name, reason, offRouteMeters, accepted = false, detail = "handoff_grace", nowElapsedMs = nowMs
                )
                return RerouteDecision.BLOCKED_HANDOFF_GRACE
            }
            if (lastAppliedRerouteElapsedMs >= 0L && (nowMs - lastAppliedRerouteElapsedMs) < COOLDOWN_MS) {
                val divergingHard = offRouteMeters > DIVERGENCE_OVERRIDE_METERS &&
                    (lastCooldownOffRouteMeters <= 0.0 || offRouteMeters > lastCooldownOffRouteMeters)
                if (!divergingHard) {
                    lastCooldownOffRouteMeters = offRouteMeters
                    CarSyncDiagnosticsStore.recordRerouteRequest(
                        origin.name, reason, offRouteMeters, accepted = false, detail = "cooldown", nowElapsedMs = nowMs
                    )
                    return RerouteDecision.BLOCKED_COOLDOWN
                }
            }
            capturedGen = ownerTracker.ownerGeneration
            clearFlagCallback = onClearReroutingFlag
            CarSyncDiagnosticsStore.recordRerouteRequest(
                origin.name, reason, offRouteMeters, accepted = true, detail = "gen=$capturedGen", nowElapsedMs = nowMs
            )
        }

        // Accepted: mark isRerouting = true and speak "rerouting" ONCE before starting routing coroutine
        onAcceptedMarkAndSpeak()

        val job = scope.launch {
            var applied = false
            try {
                val res = executeRouting()
                val newRoute = res.getOrNull()
                val stillValid = ownerTracker.ownerGeneration == capturedGen &&
                    ownerTracker.isCurrentOwner(origin) &&
                    isStillNavigating() &&
                    currentDestinationKey() == destinationKey

                if (!stillValid) {
                    CarSyncDiagnosticsStore.recordRerouteResult(
                        applied = false,
                        detail = "discarded_stale_gen(expected=$capturedGen,cur=${ownerTracker.ownerGeneration})",
                        nowElapsedMs = clockMs()
                    )
                } else if (res.isFailure || newRoute == null) {
                    val errMsg = res.exceptionOrNull()?.message ?: "no_route"
                    CarSyncDiagnosticsStore.recordRerouteResult(
                        applied = false,
                        detail = "failed:$errMsg",
                        nowElapsedMs = clockMs()
                    )
                } else {
                    synchronized(lock) {
                        lastAppliedRerouteElapsedMs = clockMs()
                        lastCooldownOffRouteMeters = 0.0
                    }
                    CarSyncDiagnosticsStore.recordRerouteResult(
                        applied = true,
                        detail = "route=${newRoute.id}",
                        nowElapsedMs = clockMs()
                    )
                    applied = true
                    onApplyRoute(newRoute)
                }
            } finally {
                synchronized(lock) {
                    if (inFlightJob === coroutineContext[Job]) {
                        inFlightJob = null
                    }
                    clearFlagCallback = null
                }
                if (!applied) {
                    onClearReroutingFlag()
                }
            }
        }

        synchronized(lock) {
            if (job.isActive) {
                inFlightJob = job
            }
        }
        return RerouteDecision.ACCEPTED
    }

    companion object {
        const val COOLDOWN_MS = 10_000L
        const val DIVERGENCE_OVERRIDE_METERS = 150.0
    }
}

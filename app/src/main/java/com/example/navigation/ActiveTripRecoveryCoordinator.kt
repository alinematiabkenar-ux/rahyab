package com.example.navigation

import com.example.data.model.UsStatesCatalog
import com.example.data.search.PlaceSearchResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

/**
 * A6: End-to-end active navigation recovery coordinator shared by both phone-owned and
 * Android-Auto-owned navigation sessions.
 *
 * - Persists minimal trip metadata when navigation starts (never raw GPS trails).
 * - Refreshes the activity heartbeat periodically during long drives (throttled to 60 s).
 * - Clears persisted state immediately upon intentional stop/cancel or arrival.
 * - On startup after process death, validates destination, age, arrival distance, and offline
 *   routing pack coverage before exposing a safe one-tap Resume prompt.
 * - Never triggers recovery or recalculation when an in-memory route is already active.
 */
class ActiveTripRecoveryCoordinator(
    private val store: ActiveSessionRecoveryStore
) {
    private val _pendingRecoverableTrip = MutableStateFlow<RecoverableTripSnapshot?>(null)
    val pendingRecoverableTrip: StateFlow<RecoverableTripSnapshot?> = _pendingRecoverableTrip.asStateFlow()

    private val lastHeartbeatMs = AtomicLong(0L)

    fun onNavigationStarted(
        dest: PlaceSearchResult,
        route: OfflineRoute,
        nowMs: Long = System.currentTimeMillis()
    ) {
        _pendingRecoverableTrip.value = null
        lastHeartbeatMs.set(nowMs)
        store.saveActiveTrip(
            RecoverableTripSnapshot(
                destinationId = dest.id,
                destinationName = dest.name,
                destinationAddress = dest.formattedAddress,
                destLat = dest.lat,
                destLon = dest.lon,
                travelMode = route.travelMode,
                routingPackCode = route.routingPackCode,
                startedAtMs = nowMs,
                lastActiveAtMs = nowMs
            )
        )
    }

    /** Refreshes `lastActiveAtMs` at most once per [HEARTBEAT_INTERVAL_MS] during long drives. */
    fun onNavigationProgress(nowMs: Long = System.currentTimeMillis()) {
        val prev = lastHeartbeatMs.get()
        if (nowMs - prev < HEARTBEAT_INTERVAL_MS) return
        if (lastHeartbeatMs.compareAndSet(prev, nowMs)) {
            store.touchActiveTrip(nowMs)
        }
    }

    fun onNavigationStoppedIntentionally() {
        lastHeartbeatMs.set(0L)
        _pendingRecoverableTrip.value = null
        store.clearActiveTrip()
    }

    fun onNavigationArrived() {
        lastHeartbeatMs.set(0L)
        _pendingRecoverableTrip.value = null
        store.clearActiveTrip()
    }

    /**
     * Evaluates whether a valid persisted trip exists after process death.
     * Returns `null` without disturbing the live trip whenever [isCurrentlyNavigating] is `true`.
     */
    fun evaluatePendingRecoveryOnStartup(
        currentLoc: LatLon?,
        installedRoutingPackCodes: Set<String>,
        isCurrentlyNavigating: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): RecoverableTripSnapshot? {
        if (isCurrentlyNavigating) {
            _pendingRecoverableTrip.value = null
            return null
        }
        val validation = store.loadValidRecoverableTrip(currentLoc = currentLoc, nowMs = nowMs)
        val snapshot = when (validation) {
            is TripRecoveryValidation.Rejected -> {
                _pendingRecoverableTrip.value = null
                return null
            }
            is TripRecoveryValidation.Valid -> validation.snapshot
        }

        if (!hasOfflineRoutingCoverage(snapshot, currentLoc, installedRoutingPackCodes)) {
            store.clearActiveTrip()
            _pendingRecoverableTrip.value = null
            return null
        }

        _pendingRecoverableTrip.value = snapshot
        return snapshot
    }

    /** Consumes the pending recovery prompt so caller can recalculate offline from current GPS. */
    fun consumeForResume(): RecoverableTripSnapshot? {
        val snap = _pendingRecoverableTrip.value ?: return null
        _pendingRecoverableTrip.value = null
        return snap
    }

    fun dismissRecovery() {
        lastHeartbeatMs.set(0L)
        _pendingRecoverableTrip.value = null
        store.clearActiveTrip()
    }

    private fun hasOfflineRoutingCoverage(
        snapshot: RecoverableTripSnapshot,
        currentLoc: LatLon?,
        installedRoutingPackCodes: Set<String>
    ): Boolean {
        if (installedRoutingPackCodes.isEmpty()) return false
        val destPoint = LatLon(snapshot.destLat, snapshot.destLon)
        if (currentLoc != null && LocationTracker.isValidCoordinate(currentLoc.lat, currentLoc.lon)) {
            val sel = RoutingPackSelector.selectPack(
                origin = currentLoc,
                destination = destPoint,
                installedPackCodes = installedRoutingPackCodes,
                preferredPackCode = snapshot.routingPackCode
            )
            return sel is RoutingPackSelector.SelectionResult.Selected
        }
        val preferred = snapshot.routingPackCode?.lowercase()
        if (preferred != null && preferred in installedRoutingPackCodes) return true
        return UsStatesCatalog.allPackEntries.any { state ->
            state.code in installedRoutingPackCodes &&
                destPoint.lat in state.minLat..state.maxLat &&
                destPoint.lon in state.minLon..state.maxLon
        }
    }

    companion object {
        const val HEARTBEAT_INTERVAL_MS = 60_000L
    }
}

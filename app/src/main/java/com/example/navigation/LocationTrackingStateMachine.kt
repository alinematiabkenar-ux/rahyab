package com.example.navigation

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.example.i18n.AppStrings

/**
 * Explicit GPS / location readiness state shown when no usable fix is available yet.
 */
enum class LocationReadinessState {
    READY,
    WAITING_FOR_GPS,
    PERMISSION_NEEDED,
    LOCATION_OFF
}

/**
 * Pure, thread-safe subscription controller for [LocationTracker].
 *
 * Guarantees:
 * - [isTracking] is ONLY set to `true` after at least one location request succeeds.
 * - If permission is missing or location requests throw/fail, [isTracking] stays `false`
 *   and [lastFailureReason] is recorded for diagnostics so a subsequent call can retry.
 * - Repeated start / profile-refresh calls remove any active subscription before re-requesting,
 *   ensuring callbacks are never registered more than once.
 */
class LocationSubscriptionController(
    private val hasLocationPermission: () -> Boolean,
    private val isLocationEnabled: () -> Boolean,
    private val requestFused: (LocationRequestSpec) -> Result<Unit>,
    private val removeFused: () -> Unit,
    private val requestGpsFallback: (LocationRequestSpec) -> Result<Unit>,
    private val removeGpsFallback: () -> Unit,
    private val onFailureRecorded: (String) -> Unit = {}
) {
    private val lock = Any()

    @Volatile
    var isTracking: Boolean = false
        private set

    @Volatile
    var isFusedSubscribed: Boolean = false
        private set

    @Volatile
    var isGpsFallbackActive: Boolean = false
        private set

    @Volatile
    var lastFailureReason: String? = null
        private set

    fun startOrApply(spec: LocationRequestSpec, forceRefresh: Boolean): Boolean = synchronized(lock) {
        if (!forceRefresh && isTracking) return true

        if (!hasLocationPermission()) {
            teardownSubscriptionsLocked()
            isTracking = false
            recordFailureLocked("permission_denied")
            return false
        }

        // Remove any prior subscriptions before re-registering so duplicates can never accumulate.
        teardownSubscriptionsLocked()

        val fusedResult = runCatching { requestFused(spec) }.getOrElse { Result.failure(it) }
        if (fusedResult.isSuccess) {
            isFusedSubscribed = true
            isTracking = true
            lastFailureReason = null
            return true
        }

        val fusedError = fusedResult.exceptionOrNull()?.let {
            it.message?.takeIf { msg -> msg.isNotBlank() } ?: it.javaClass.simpleName
        } ?: "unknown_fused_error"

        // If fused failed synchronously, try raw GPS fallback if location services are enabled.
        if (isLocationEnabled()) {
            val gpsResult = runCatching { requestGpsFallback(spec) }.getOrElse { Result.failure(it) }
            if (gpsResult.isSuccess) {
                isGpsFallbackActive = true
                isTracking = true
                recordFailureLocked("fused_failed_fallback_gps: $fusedError")
                return true
            }
            val gpsError = gpsResult.exceptionOrNull()?.let {
                it.message?.takeIf { msg -> msg.isNotBlank() } ?: it.javaClass.simpleName
            } ?: "unknown_gps_error"
            isTracking = false
            recordFailureLocked("fused_and_gps_failed: $fusedError; $gpsError")
            return false
        }

        isTracking = false
        recordFailureLocked("fused_failed: $fusedError")
        return false
    }

    fun activateFallbackIfNeeded(spec: LocationRequestSpec): Boolean = synchronized(lock) {
        if (!isTracking || !spec.enableFallbackWatchdog || isGpsFallbackActive) return false
        if (!hasLocationPermission()) {
            recordFailureLocked("fallback_permission_denied")
            return false
        }
        if (!isLocationEnabled()) {
            recordFailureLocked("fallback_location_off")
            return false
        }
        val gpsResult = runCatching { requestGpsFallback(spec) }.getOrElse { Result.failure(it) }
        if (gpsResult.isSuccess) {
            isGpsFallbackActive = true
            return true
        }
        isGpsFallbackActive = false
        val err = gpsResult.exceptionOrNull()?.let {
            it.message?.takeIf { msg -> msg.isNotBlank() } ?: it.javaClass.simpleName
        } ?: "unknown_gps_error"
        recordFailureLocked("gps_fallback_failed: $err")
        return false
    }

    fun markFusedAsyncFailure(reason: String, fallbackSpec: LocationRequestSpec? = null) = synchronized(lock) {
        isFusedSubscribed = false
        if (!isGpsFallbackActive && fallbackSpec != null && hasLocationPermission() && isLocationEnabled()) {
            val gpsResult = runCatching { requestGpsFallback(fallbackSpec) }.getOrElse { Result.failure(it) }
            if (gpsResult.isSuccess) {
                isGpsFallbackActive = true
                isTracking = true
                recordFailureLocked("fused_async_failed_fallback_gps: $reason")
                return@synchronized
            }
        }
        if (!isGpsFallbackActive) {
            isTracking = false
        }
        recordFailureLocked("fused_async_failed: $reason")
    }

    fun stopGpsFallback() = synchronized(lock) {
        if (isGpsFallbackActive) {
            isGpsFallbackActive = false
            runCatching { removeGpsFallback() }
        }
    }

    fun stopTracking() = synchronized(lock) {
        teardownSubscriptionsLocked()
        isTracking = false
    }

    private fun teardownSubscriptionsLocked() {
        if (isFusedSubscribed) {
            isFusedSubscribed = false
            runCatching { removeFused() }
        }
        if (isGpsFallbackActive) {
            isGpsFallbackActive = false
            runCatching { removeGpsFallback() }
        }
    }

    private fun recordFailureLocked(reason: String) {
        lastFailureReason = reason
        onFailureRecorded(reason)
    }
}

object LocationReadinessResolver {

    fun resolve(
        hasPermission: Boolean,
        isLocationEnabled: Boolean,
        currentFix: GpsFix?,
        nowMs: Long = System.currentTimeMillis()
    ): LocationReadinessState = when {
        !hasPermission -> LocationReadinessState.PERMISSION_NEEDED
        !isLocationEnabled -> LocationReadinessState.LOCATION_OFF
        NavigationOriginResolver.isValidRouteOriginFix(currentFix, nowMs) -> LocationReadinessState.READY
        else -> LocationReadinessState.WAITING_FOR_GPS
    }

    fun formatWaitingLabel(state: LocationReadinessState, strings: AppStrings): String = when (state) {
        LocationReadinessState.PERMISSION_NEEDED -> strings.locationPermissionNeeded
        LocationReadinessState.LOCATION_OFF -> strings.locationServicesOff
        LocationReadinessState.WAITING_FOR_GPS,
        LocationReadinessState.READY -> strings.waitingForGps
    }

    fun hasLocationPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (fine) return true
        return ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun isLocationEnabled(locationManager: LocationManager): Boolean =
        runCatching { LocationManagerCompat.isLocationEnabled(locationManager) }.getOrElse {
            runCatching {
                locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            }.getOrDefault(false)
        }
}

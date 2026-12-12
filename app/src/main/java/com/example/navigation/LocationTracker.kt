package com.example.navigation

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class GpsFix(
    val lat: Double,
    val lon: Double,
    val bearing: Float,
    val speedMps: Float,
    val accuracyMeters: Float,
    val timestampMs: Long,
    val hasBearing: Boolean = false,
    val bearingTimestampMs: Long = 0L,
    val provider: String = "",
    val elapsedRealtimeMs: Long = 0L
)

/**
 * Pure offline GPS location tracker with strict freshness/accuracy guards and B7 safe tracking state:
 * `isTrackingActive` is true only after a location request succeeds; failures keep it false and
 * record diagnostics so permission grant or Location Services toggle retries cleanly.
 */
class LocationTracker(context: Context) {
    private val appContext = context.applicationContext
    private val fusedClient = LocationServices.getFusedLocationProviderClient(appContext)
    private val locationManager = appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _currentFix = MutableStateFlow<GpsFix?>(null)
    val currentFix: StateFlow<GpsFix?> = _currentFix.asStateFlow()

    private val _lastTrackingFailureReason = MutableStateFlow<String?>(null)
    val lastTrackingFailureReason: StateFlow<String?> = _lastTrackingFailureReason.asStateFlow()

    private val _locationReadiness = MutableStateFlow(computeReadiness())
    val locationReadiness: StateFlow<LocationReadinessState> = _locationReadiness.asStateFlow()

    private var isActiveNavigationMode = false
    private val holdRegistry = GpsHoldRegistry()
    private var providersReceiverRegistered = false
    private var lastAcceptedElapsedMs: Long = 0L
    private var lastAcceptedFixElapsedMs: Long = 0L
    private var lastAcceptedAccuracyMeters: Float = Float.MAX_VALUE

    private val fusedFallbackRunnable = Runnable { activateGpsFallbackIfNeeded() }

    private val fusedCallback: LocationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            if (subscriptions.isGpsFallbackActive) stopGpsFallback()
            if (subscriptions.isTracking && (isActiveNavigationMode || holdRegistry.hasAnyHold())) {
                rescheduleFusedFallbackWatchdog()
            }
            emitLocation(loc)
        }
    }

    private val gpsListener: LocationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            if (!subscriptions.isGpsFallbackActive) return
            emitLocation(location)
        }

        @Deprecated("Deprecated in Android API")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    private val providersChangedReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != LocationManager.PROVIDERS_CHANGED_ACTION) return
            refreshReadiness()
            if (hasLocationPermission() && isLocationServicesEnabled()) {
                if (subscriptions.isTracking) applyLocationRequestProfile(forceRefresh = true) else startTracking()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private val subscriptions: LocationSubscriptionController = LocationSubscriptionController(
        hasLocationPermission = { hasLocationPermission() },
        isLocationEnabled = { isLocationServicesEnabled() },
        requestFused = { spec ->
            runCatching {
                val req = LocationRequest.Builder(spec.priority, spec.intervalMs)
                    .setMinUpdateIntervalMillis(spec.minIntervalMs)
                    .setMinUpdateDistanceMeters(spec.minDistanceMeters)
                    .build()
                fusedClient.requestLocationUpdates(req, fusedCallback, Looper.getMainLooper())
                    .addOnFailureListener { err: Exception ->
                        subscriptions.markFusedAsyncFailure(
                            reason = err.message ?: err.javaClass.simpleName,
                            fallbackSpec = spec
                        )
                        refreshReadiness()
                    }
                Unit
            }
        },
        removeFused = { runCatching { fusedClient.removeLocationUpdates(fusedCallback) } },
        requestGpsFallback = { spec ->
            runCatching {
                if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                    throw IllegalStateException("gps_provider_disabled")
                }
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, spec.intervalMs, 0f, gpsListener, Looper.getMainLooper()
                )
            }
        },
        removeGpsFallback = { runCatching { locationManager.removeUpdates(gpsListener) } },
        onFailureRecorded = { reason ->
            _lastTrackingFailureReason.value = reason
            CarSyncDiagnosticsStore.recordLocationTrackingError(reason)
        }
    )

    val isTrackingActive: Boolean get() = subscriptions.isTracking

    @SuppressLint("MissingPermission")
    fun startTracking() {
        registerProvidersReceiverIfNeeded()
        refreshReadiness()
        if (subscriptions.isTracking) return
        if (hasLocationPermission()) {
            runCatching {
                val lastGps = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                if (lastGps != null && isUsableLastKnownLocation(lastGps)) emitLocation(lastGps)
            }
            runCatching {
                fusedClient.lastLocation.addOnSuccessListener { loc ->
                    if (loc != null && _currentFix.value == null && isUsableLastKnownLocation(loc)) emitLocation(loc)
                }
            }
        }
        applyLocationRequestProfile(forceRefresh = false)
    }

    @SuppressLint("MissingPermission")
    fun onPermissionGranted() {
        refreshReadiness()
        if (subscriptions.isTracking) applyLocationRequestProfile(forceRefresh = true) else startTracking()
    }

    fun refreshReadiness(): LocationReadinessState = computeReadiness().also { _locationReadiness.value = it }

    @SuppressLint("MissingPermission")
    fun setNavigationMode(active: Boolean) {
        if (isActiveNavigationMode == active && subscriptions.isTracking) return
        isActiveNavigationMode = active
        if (subscriptions.isTracking) applyLocationRequestProfile(forceRefresh = true)
    }

    @SuppressLint("MissingPermission")
    fun setForegroundHold(reason: GpsForegroundHold, held: Boolean) {
        val changed = holdRegistry.setHold(reason, held)
        if (held && !subscriptions.isTracking && hasLocationPermission() && isLocationServicesEnabled()) {
            startTracking(); return
        }
        if (changed && subscriptions.isTracking) applyLocationRequestProfile(forceRefresh = true)
    }

    @SuppressLint("MissingPermission")
    fun setAppInForeground(inForeground: Boolean) = setForegroundHold(GpsForegroundHold.PHONE_UI, inForeground)

    fun currentLocationProfile(): LocationRequestSpec = holdRegistry.resolveProfile(isActiveNavigationMode)

    @SuppressLint("MissingPermission")
    fun refreshTrackingProfile() {
        refreshReadiness()
        if (subscriptions.isTracking) applyLocationRequestProfile(forceRefresh = true) else startTracking()
    }

    @SuppressLint("MissingPermission")
    private fun applyLocationRequestProfile(forceRefresh: Boolean) {
        cancelFusedFallbackWatchdog()
        val holds = holdRegistry.snapshot()
        val spec = resolveLocationProfile(isActiveNavigationMode, holds)
        CarSyncDiagnosticsStore.recordGpsProfile(spec.label, spec.intervalMs, holds)
        if (subscriptions.startOrApply(spec, forceRefresh = forceRefresh)) {
            _lastTrackingFailureReason.value = subscriptions.lastFailureReason
            if (spec.enableFallbackWatchdog && !subscriptions.isGpsFallbackActive) rescheduleFusedFallbackWatchdog()
        }
        refreshReadiness()
    }

    private fun rescheduleFusedFallbackWatchdog() {
        mainHandler.removeCallbacks(fusedFallbackRunnable)
        mainHandler.postDelayed(fusedFallbackRunnable, FUSED_FALLBACK_TIMEOUT_MS)
    }

    private fun cancelFusedFallbackWatchdog() = mainHandler.removeCallbacks(fusedFallbackRunnable)
    private fun activateGpsFallbackIfNeeded() { subscriptions.activateFallbackIfNeeded(holdRegistry.resolveProfile(isActiveNavigationMode)) }
    private fun stopGpsFallback() = subscriptions.stopGpsFallback()

    fun stopTracking() {
        cancelFusedFallbackWatchdog(); subscriptions.stopTracking(); unregisterProvidersReceiverIfNeeded(); refreshReadiness()
    }

    private fun registerProvidersReceiverIfNeeded() {
        if (providersReceiverRegistered) return
        runCatching {
            ContextCompat.registerReceiver(appContext, providersChangedReceiver, IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED)
            providersReceiverRegistered = true
        }
    }

    private fun unregisterProvidersReceiverIfNeeded() {
        if (!providersReceiverRegistered) return
        providersReceiverRegistered = false
        runCatching { appContext.unregisterReceiver(providersChangedReceiver) }
    }

    private fun hasLocationPermission(): Boolean = LocationReadinessResolver.hasLocationPermission(appContext)
    private fun isLocationServicesEnabled(): Boolean = LocationReadinessResolver.isLocationEnabled(locationManager)
    private fun computeReadiness(): LocationReadinessState = LocationReadinessResolver.resolve(hasLocationPermission(), isLocationServicesEnabled(), _currentFix.value)
    internal fun setFixForTesting(fix: GpsFix?) { _currentFix.value = fix; refreshReadiness() }

    private fun isUsableLastKnownLocation(loc: Location): Boolean {
        if (!isValidCoordinate(loc.latitude, loc.longitude)) return false
        if (!loc.hasAccuracy() || loc.accuracy <= 0f || loc.accuracy > MAX_LAST_KNOWN_ACCURACY_M) return false
        val ageMs = when {
            loc.elapsedRealtimeNanos > 0L -> (SystemClock.elapsedRealtimeNanos() - loc.elapsedRealtimeNanos) / 1_000_000L
            loc.time > 0L -> System.currentTimeMillis() - loc.time
            else -> Long.MAX_VALUE
        }
        return ageMs in 0L..MAX_LAST_KNOWN_AGE_MS
    }

    internal fun emitLocation(loc: Location) {
        if (!isValidCoordinate(loc.latitude, loc.longitude)) return
        val prev = _currentFix.value
        val nowElapsed = SystemClock.elapsedRealtime()
        val fixElapsedMs = if (loc.elapsedRealtimeNanos > 0L) loc.elapsedRealtimeNanos / 1_000_000L else nowElapsed
        if (prev != null && loc.elapsedRealtimeNanos > 0L && lastAcceptedFixElapsedMs > 0L && fixElapsedMs <= lastAcceptedFixElapsedMs) {
            return
        }
        val incomingAccuracy = if (loc.hasAccuracy() && loc.accuracy > 0f && loc.accuracy.isFinite()) loc.accuracy else Float.MAX_VALUE
        if (prev != null) {
            val elapsedSinceLast = nowElapsed - lastAcceptedElapsedMs
            if (elapsedSinceLast in 0L..RECENT_FIX_WINDOW_MS && incomingAccuracy > lastAcceptedAccuracyMeters &&
                (incomingAccuracy > BAD_ACCURACY_THRESHOLD_M || (incomingAccuracy > lastAcceptedAccuracyMeters * 2f && incomingAccuracy > 25f))
            ) return
        }
        val nowWallMs = loc.time.takeIf { it > 0 } ?: System.currentTimeMillis()
        val speedMps = if (loc.hasSpeed() && loc.speed.isFinite()) loc.speed.coerceAtLeast(0f) else 0f
        val hasValidBearing = loc.hasBearing() && loc.bearing.isFinite()
        val locHasRealBearing = hasValidBearing && speedMps > MIN_BEARING_SPEED_MPS
        val bearing = when {
            locHasRealBearing || (hasValidBearing && speedMps > 0.5f) -> ((loc.bearing % 360f) + 360f) % 360f
            else -> prev?.bearing ?: 0f
        }
        val bearingTimestampMs = when {
            locHasRealBearing -> nowWallMs
            prev?.hasBearing == true -> prev.bearingTimestampMs
            else -> 0L
        }
        lastAcceptedElapsedMs = nowElapsed
        if (loc.elapsedRealtimeNanos > 0L) lastAcceptedFixElapsedMs = fixElapsedMs
        lastAcceptedAccuracyMeters = incomingAccuracy
        _currentFix.value = GpsFix(
            lat = loc.latitude, lon = loc.longitude, bearing = bearing, speedMps = speedMps,
            accuracyMeters = if (loc.hasAccuracy() && loc.accuracy.isFinite()) loc.accuracy.coerceAtLeast(0f) else 0f,
            timestampMs = nowWallMs, hasBearing = hasValidBearing, bearingTimestampMs = bearingTimestampMs,
            provider = loc.provider?.takeIf { it.isNotBlank() } ?: if (subscriptions.isGpsFallbackActive) "gps" else "fused",
            elapsedRealtimeMs = fixElapsedMs
        )
        refreshReadiness()
    }

    companion object {
        const val MAX_LAST_KNOWN_AGE_MS = 2 * 60 * 1000L
        const val MAX_LAST_KNOWN_ACCURACY_M = 100f
        const val BAD_ACCURACY_THRESHOLD_M = 50f
        const val RECENT_FIX_WINDOW_MS = 5_000L
        const val FUSED_FALLBACK_TIMEOUT_MS = 3_000L
        const val NAV_INTERVAL_MS = 1_000L; const val FOREGROUND_MAP_INTERVAL_MS = 2_000L; const val BACKGROUND_LOW_POWER_INTERVAL_MS = 10_000L
        const val MIN_BEARING_SPEED_MPS = 1.34112f; const val MAX_ROUTING_BEARING_AGE_MS = 10_000L

        fun isValidCoordinate(lat: Double, lon: Double): Boolean =
            lat.isFinite() && lon.isFinite() &&
                lat in -90.0..90.0 && lon in -180.0..180.0 &&
                !(lat == 0.0 && lon == 0.0)

        fun resolveRoutingHeadingDegrees(fix: GpsFix?, nowMs: Long = System.currentTimeMillis()): Float? {
            if (fix == null || !fix.hasBearing || fix.speedMps <= MIN_BEARING_SPEED_MPS) return null
            val ageMs = nowMs - fix.bearingTimestampMs
            if (fix.bearingTimestampMs <= 0L || ageMs < 0L || ageMs >= MAX_ROUTING_BEARING_AGE_MS) return null
            return ((fix.bearing % 360f) + 360f) % 360f
        }
    }
}

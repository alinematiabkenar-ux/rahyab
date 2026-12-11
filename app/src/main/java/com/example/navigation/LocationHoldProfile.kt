package com.example.navigation

import com.google.android.gms.location.Priority

/**
 * S2: Independent hold reasons keeping GPS in high-accuracy mode so phone backgrounding
 * (`PHONE_UI = false`) never lowers GPS while Android Auto (`CAR_SESSION = true`) is connected.
 */
enum class GpsForegroundHold {
    PHONE_UI,
    CAR_SESSION
}

data class LocationRequestSpec(
    val priority: Int,
    val intervalMs: Long,
    val minIntervalMs: Long,
    val minDistanceMeters: Float,
    val enableFallbackWatchdog: Boolean,
    val label: String
)

/**
 * Pure thread-safe registry of active foreground GPS holds, plus deterministic profile resolution.
 */
class GpsHoldRegistry(
    initialHolds: Set<GpsForegroundHold> = setOf(GpsForegroundHold.PHONE_UI)
) {
    private val lock = Any()
    private val holds = initialHolds.toMutableSet()

    fun setHold(reason: GpsForegroundHold, held: Boolean): Boolean = synchronized(lock) {
        if (held) holds.add(reason) else holds.remove(reason)
    }

    fun isHeld(reason: GpsForegroundHold): Boolean = synchronized(lock) { reason in holds }

    fun hasAnyHold(): Boolean = synchronized(lock) { holds.isNotEmpty() }

    fun snapshot(): Set<GpsForegroundHold> = synchronized(lock) { holds.toSet() }

    fun resolveProfile(isActiveNavigation: Boolean): LocationRequestSpec =
        resolveLocationProfile(isActiveNavigation, snapshot())
}

fun resolveLocationProfile(
    isActiveNavigation: Boolean,
    holds: Set<GpsForegroundHold>
): LocationRequestSpec = when {
    isActiveNavigation -> LocationRequestSpec(
        priority = Priority.PRIORITY_HIGH_ACCURACY,
        intervalMs = LocationTracker.NAV_INTERVAL_MS,
        minIntervalMs = 500L,
        minDistanceMeters = 0f,
        enableFallbackWatchdog = true,
        label = "HIGH_ACCURACY 1s (NAV)"
    )
    GpsForegroundHold.CAR_SESSION in holds -> LocationRequestSpec(
        priority = Priority.PRIORITY_HIGH_ACCURACY,
        intervalMs = LocationTracker.NAV_INTERVAL_MS,
        minIntervalMs = 500L,
        minDistanceMeters = 0f,
        enableFallbackWatchdog = true,
        label = "HIGH_ACCURACY 1s (CAR)"
    )
    GpsForegroundHold.PHONE_UI in holds -> LocationRequestSpec(
        priority = Priority.PRIORITY_HIGH_ACCURACY,
        intervalMs = LocationTracker.FOREGROUND_MAP_INTERVAL_MS,
        minIntervalMs = 1_000L,
        minDistanceMeters = 0f,
        enableFallbackWatchdog = true,
        label = "HIGH_ACCURACY 2s (PHONE)"
    )
    else -> LocationRequestSpec(
        priority = Priority.PRIORITY_LOW_POWER,
        intervalMs = LocationTracker.BACKGROUND_LOW_POWER_INTERVAL_MS,
        minIntervalMs = 5_000L,
        minDistanceMeters = 25f,
        enableFallbackWatchdog = false,
        label = "LOW_POWER 10s (BG)"
    )
}

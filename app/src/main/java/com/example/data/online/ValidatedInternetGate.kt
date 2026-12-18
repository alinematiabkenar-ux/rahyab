package com.example.data.online

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.util.concurrent.ConcurrentHashMap

/**
 * K4: Centralized gate for optional online fetches (weather alerts, imagery manifest,
 * map-pack update checks, extra voice manifest, optional online search fallback).
 *
 * - Checks [NetworkCapabilities.NET_CAPABILITY_VALIDATED] (plus [NET_CAPABILITY_INTERNET])
 *   before any optional HTTP call.
 * - When internet is not validated, callers skip silently (0 HTTP calls, 0 error logs) and
 *   mark their key pending.
 * - When a [ConnectivityManager.NetworkCallback] reports validated internet, deferred/background
 *   fetches are eligible to retry at most once per [MIN_RETRY_INTERVAL_MS] (30 minutes).
 * - Nothing offline ever blocks or waits on these fetches.
 */
object ValidatedInternetGate {

    const val MIN_RETRY_INTERVAL_MS: Long = 30L * 60_000L

    const val KEY_WEATHER = "weather"
    const val KEY_IMAGERY_MANIFEST = "imagery_manifest"
    const val KEY_ENHANCEMENT_MANIFEST = "enhancement_manifest"
    const val KEY_MAP_UPDATES = "map_updates"
    const val KEY_EXTRA_VOICES = "extra_voices"

    private val lock = Any()
    private val pendingKeys = LinkedHashSet<String>()
    private val lastValidatedRetryMs = ConcurrentHashMap<String, Long>()

    @Volatile
    var testValidatedOverride: Boolean? = null

    @Volatile
    var clockMs: () -> Long = { System.currentTimeMillis() }

    fun hasValidatedInternet(context: Context): Boolean {
        testValidatedOverride?.let { return it }
        return runCatching {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching false
            val active = cm.activeNetwork ?: return@runCatching false
            val caps = cm.getNetworkCapabilities(active) ?: return@runCatching false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.getOrDefault(false)
    }

    fun hasValidatedWifi(context: Context): Boolean {
        if (!hasValidatedInternet(context)) return false
        if (testValidatedOverride != null) return true
        return runCatching {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching false
            val active = cm.activeNetwork ?: return@runCatching false
            val caps = cm.getNetworkCapabilities(active) ?: return@runCatching false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        }.getOrDefault(false)
    }

    /**
     * Returns true iff validated internet is currently available.
     * Otherwise records [key] as deferred and returns false so the caller skips silently.
     */
    fun allowFetchOrDefer(context: Context, key: String): Boolean {
        if (!hasValidatedInternet(context)) {
            synchronized(lock) { pendingKeys.add(key) }
            return false
        }
        synchronized(lock) { pendingKeys.remove(key) }
        return true
    }

    fun markDeferred(key: String) {
        synchronized(lock) { pendingKeys.add(key) }
    }

    fun pendingKeysSnapshot(): Set<String> = synchronized(lock) { pendingKeys.toSet() }

    /**
     * Called when connectivity becomes validated (via [ConnectivityManager.NetworkCallback]).
     * Returns keys due for retry, enforcing at most one retry per [MIN_RETRY_INTERVAL_MS] (30 min)
     * per key.
     */
    fun consumeDueRetriesOnValidated(
        alwaysEligibleKeys: Set<String> = emptySet(),
        nowMs: Long = clockMs()
    ): Set<String> = synchronized(lock) {
        val candidates = LinkedHashSet<String>(pendingKeys.size + alwaysEligibleKeys.size)
        candidates.addAll(pendingKeys)
        candidates.addAll(alwaysEligibleKeys)
        val due = LinkedHashSet<String>()
        for (key in candidates) {
            val last = lastValidatedRetryMs[key]
            if (last == null || nowMs - last >= MIN_RETRY_INTERVAL_MS) {
                lastValidatedRetryMs[key] = nowMs
                pendingKeys.remove(key)
                due.add(key)
            }
        }
        due
    }

    /**
     * Registers a [ConnectivityManager.NetworkCallback] that invokes [onDueRetries] when a
     * network gains [NetworkCapabilities.NET_CAPABILITY_VALIDATED], throttled to at most once
     * per 30 minutes per key.
     */
    fun registerValidatedRetryCallback(
        context: Context,
        alwaysEligibleKeys: () -> Set<String> = { emptySet() },
        onDueRetries: (Set<String>) -> Unit
    ): ConnectivityManager.NetworkCallback? {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (validated) {
                    val due = consumeDueRetriesOnValidated(alwaysEligibleKeys())
                    if (due.isNotEmpty()) onDueRetries(due)
                }
            }
        }
        return runCatching {
            cm.registerDefaultNetworkCallback(cb)
            cb
        }.getOrNull()
    }

    fun clearForTest() {
        synchronized(lock) {
            pendingKeys.clear()
            lastValidatedRetryMs.clear()
        }
        testValidatedOverride = null
        clockMs = { System.currentTimeMillis() }
    }
}

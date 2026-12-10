package com.example.navigation

import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import kotlin.math.roundToInt

/**
 * C3: Consistent navigation speech templates, clean distance rounding, and non-maneuver
 * utterance throttling (max 1 non-maneuver utterance per 4 seconds; maneuvers never blocked).
 */
object ConsistentSpeechPolicy {
    const val MIN_NON_MANEUVER_INTERVAL_MS = 4_000L

    fun roundNiceDistanceMeters(meters: Double): Int {
        val m = meters.coerceAtLeast(0.0)
        return when {
            m < 15.0 -> 10
            m <= 75.0 -> ((m / 10.0).roundToInt() * 10).coerceAtLeast(10)
            m <= 300.0 -> ((m / 50.0).roundToInt() * 50).coerceAtLeast(50)
            m <= 950.0 -> ((m / 100.0).roundToInt() * 100).coerceAtLeast(100)
            else -> ((m / 100.0).roundToInt() * 100)
        }
    }

    fun roundNiceDistanceFeet(feet: Double): Int {
        val ft = feet.coerceAtLeast(0.0)
        return when {
            ft < 75.0 -> 50
            ft <= 250.0 -> ((ft / 50.0).roundToInt() * 50).coerceAtLeast(50)
            ft <= 1000.0 -> ((ft / 100.0).roundToInt() * 100).coerceAtLeast(100)
            else -> ((ft / 250.0).roundToInt() * 250)
        }
    }

    fun formatConsistentLead(
        distanceMeters: Double,
        unit: DistanceUnit,
        language: AppLanguage
    ): String {
        return when (unit) {
            DistanceUnit.IMPERIAL -> {
                val miles = distanceMeters / 1609.344
                when {
                    miles >= 1.75 -> if (language == AppLanguage.PERSIAN) "در دو مایلی،" else "In 2 miles,"
                    miles >= 0.85 -> if (language == AppLanguage.PERSIAN) "در یک مایلی،" else "In 1 mile,"
                    miles >= 0.40 -> if (language == AppLanguage.PERSIAN) "در نیم مایلی،" else "In half a mile,"
                    miles >= 0.22 -> if (language == AppLanguage.PERSIAN) "در یک چهارم مایلی،" else "In a quarter mile,"
                    else -> {
                        val ft = roundNiceDistanceFeet(distanceMeters * 3.28084)
                        if (language == AppLanguage.PERSIAN) "در $ft فوتی،" else "In $ft feet,"
                    }
                }
            }
            DistanceUnit.METRIC -> {
                if (distanceMeters >= 950.0) {
                    val kmTenths = ((distanceMeters / 1000.0) * 10.0).roundToInt() / 10.0
                    val kmText = if (kmTenths % 1.0 == 0.0) kmTenths.toInt().toString() else kmTenths.toString()
                    if (language == AppLanguage.PERSIAN) "در $kmText کیلومتری،" else "In $kmText kilometers,"
                } else {
                    val m = roundNiceDistanceMeters(distanceMeters)
                    if (language == AppLanguage.PERSIAN) "در $m متری،" else "In $m meters,"
                }
            }
        }
    }

    fun isNonManeuverPriority(priority: SpeechPriority): Boolean =
        priority == SpeechPriority.CRITICAL_ALERT || priority == SpeechPriority.LOW_PRIORITY_ALERT
}

/**
 * Enforces max 1 non-maneuver utterance per [minIntervalMs] (4 s). Maneuvers, lane cues,
 * and reroutes are never throttled.
 */
class NonManeuverSpeechThrottler(
    private val minIntervalMs: Long = ConsistentSpeechPolicy.MIN_NON_MANEUVER_INTERVAL_MS
) {
    private val lock = Any()
    private var lastNonManeuverSpokenAtMs: Long = Long.MIN_VALUE

    fun shouldAllow(priority: SpeechPriority, nowMs: Long): Boolean {
        if (!ConsistentSpeechPolicy.isNonManeuverPriority(priority)) return true
        synchronized(lock) {
            val prev = lastNonManeuverSpokenAtMs
            if (prev == Long.MIN_VALUE) return true
            return (nowMs - prev) >= minIntervalMs
        }
    }

    fun recordSpoken(priority: SpeechPriority, nowMs: Long) {
        if (!ConsistentSpeechPolicy.isNonManeuverPriority(priority)) return
        synchronized(lock) {
            lastNonManeuverSpokenAtMs = nowMs
        }
    }

    fun reset() {
        synchronized(lock) { lastNonManeuverSpokenAtMs = Long.MIN_VALUE }
    }
}

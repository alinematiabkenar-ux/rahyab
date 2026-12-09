package com.example.navigation

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

data class SolarDayTimes(
    val sunriseUtcMinutes: Double,
    val sunsetUtcMinutes: Double,
    val solarNoonUtcMinutes: Double
)

/**
 * M9: Offline astronomical sunrise/sunset calculator implementing the official NOAA Solar
 * Calculations algorithm (Julian Century, Equation of Time, Solar Declination, and 90.833°
 * atmospheric-refraction zenith angle). Accuracy is within ~1 minute for mid-latitudes.
 */
object NoaaSolarCalculator {

    private const val ZENITH_DEG = 90.833
    private const val TWILIGHT_HALF_WINDOW_MINUTES = 12.0

    /**
     * Computes sunrise, sunset, and solar noon in UTC minutes from 00:00 UTC of the given
     * Gregorian date (`year`, `month` 1..12, `day` 1..31). Note: for western longitudes (e.g. US
     * West Coast), `sunsetUtcMinutes` may exceed 1440.0 (meaning it occurs shortly after 00:00 UTC
     * the following UTC day).
     */
    fun computeSunriseSunsetUtcMinutes(
        lat: Double,
        lon: Double,
        year: Int,
        month: Int,
        day: Int
    ): SolarDayTimes {
        val clampedLat = lat.coerceIn(-66.0, 66.0)
        // Evaluate at local solar noon (UTC = 12:00 - lon/15h) for highest accuracy across all longitudes
        val jdMidnight = gregorianToJulianDay(year, month, day)
        val jdLocalNoon = jdMidnight + (12.0 - lon / 15.0) / 24.0
        val t = (jdLocalNoon - 2451545.0) / 36525.0

        val geomMeanLongSunDeg = (280.46646 + t * (36000.76983 + t * 0.0003032)).mod(360.0)
        val geomMeanAnomSunDeg = 357.52911 + t * (35999.05029 - 0.0001537 * t)
        val eccentEarthOrbit = 0.016708634 - t * (0.000042037 + 0.0000001267 * t)

        val anomRad = Math.toRadians(geomMeanAnomSunDeg)
        val sunEqOfCtr = sin(anomRad) * (1.914602 - t * (0.004817 + 0.000014 * t)) +
            sin(2.0 * anomRad) * (0.019993 - 0.000101 * t) +
            sin(3.0 * anomRad) * 0.000289

        val sunTrueLongDeg = geomMeanLongSunDeg + sunEqOfCtr
        val sunAppLongDeg = sunTrueLongDeg - 0.00569 - 0.00478 * sin(Math.toRadians(125.04 - 1934.136 * t))

        val meanObliqEclipticDeg = 23.0 + (26.0 + (21.448 - t * (46.815 + t * (0.00059 - t * 0.001813))) / 60.0) / 60.0
        val obliqCorrDeg = meanObliqEclipticDeg + 0.00256 * cos(Math.toRadians(125.04 - 1934.136 * t))

        val obliqCorrRad = Math.toRadians(obliqCorrDeg)
        val sunAppLongRad = Math.toRadians(sunAppLongDeg)
        val sunDeclinRad = asin(sin(obliqCorrRad) * sin(sunAppLongRad))

        val varY = tan(obliqCorrRad / 2.0).let { it * it }
        val geomMeanLongRad = Math.toRadians(geomMeanLongSunDeg)
        val eqOfTimeMin = 4.0 * Math.toDegrees(
            varY * sin(2.0 * geomMeanLongRad) -
                2.0 * eccentEarthOrbit * sin(anomRad) +
                4.0 * eccentEarthOrbit * varY * sin(anomRad) * cos(2.0 * geomMeanLongRad) -
                0.5 * varY * varY * sin(4.0 * geomMeanLongRad) -
                1.25 * eccentEarthOrbit * eccentEarthOrbit * sin(2.0 * anomRad)
        )

        val latRad = Math.toRadians(clampedLat)
        val cosHa = (cos(Math.toRadians(ZENITH_DEG)) / (cos(latRad) * cos(sunDeclinRad)) -
            tan(latRad) * tan(sunDeclinRad)).coerceIn(-0.9999, 0.9999)
        val haDeg = Math.toDegrees(acos(cosHa))

        val solarNoonUtcMin = 720.0 - 4.0 * lon - eqOfTimeMin
        val sunriseUtcMin = solarNoonUtcMin - haDeg * 4.0
        val sunsetUtcMin = solarNoonUtcMin + haDeg * 4.0

        return SolarDayTimes(
            sunriseUtcMinutes = sunriseUtcMin,
            sunsetUtcMinutes = sunsetUtcMin,
            solarNoonUtcMinutes = solarNoonUtcMin
        )
    }

    /**
     * Returns true when the sun is below the horizon at `(lat, lon)` for the given UTC epoch millis.
     */
    fun isNightTime(lat: Double, lon: Double, epochMillis: Long = System.currentTimeMillis()): Boolean {
        return computeTwilightNightFactor(lat, lon, epochMillis) >= 0.5f
    }

    /**
     * Smooth 0f (full day) .. 1f (full night) factor across a 24-minute twilight transition
     * centered at NOAA sunrise and sunset, enabling smooth AUTO theme twilight crossfade without
     * per-frame MapLibre style reloads.
     */
    fun computeTwilightNightFactor(
        lat: Double,
        lon: Double,
        epochMillis: Long = System.currentTimeMillis()
    ): Float {
        // Compute local solar date by offsetting UTC by longitude/15h so sunset after 00:00 UTC
        // stays attached to the same local solar day.
        val approxLocalOffsetMs = (lon / 15.0 * 3600_000.0).toLong()
        val localCal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = epochMillis + approxLocalOffsetMs
        }
        val year = localCal.get(Calendar.YEAR)
        val month = localCal.get(Calendar.MONTH) + 1
        val day = localCal.get(Calendar.DAY_OF_MONTH)

        val times = computeSunriseSunsetUtcMinutes(lat, lon, year, month, day)

        // Express current instant in minutes relative to 00:00 UTC of that local solar date
        val utcDayStart = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(year, month - 1, day, 0, 0, 0)
        }.timeInMillis
        val nowUtcMin = (epochMillis - utcDayStart) / 60_000.0

        val w = TWILIGHT_HALF_WINDOW_MINUTES
        return when {
            nowUtcMin <= times.sunriseUtcMinutes - w -> 1f
            nowUtcMin < times.sunriseUtcMinutes + w -> {
                val t = (nowUtcMin - (times.sunriseUtcMinutes - w)) / (2.0 * w)
                (1.0 - smoothStep(t)).toFloat()
            }
            nowUtcMin <= times.sunsetUtcMinutes - w -> 0f
            nowUtcMin < times.sunsetUtcMinutes + w -> {
                val t = (nowUtcMin - (times.sunsetUtcMinutes - w)) / (2.0 * w)
                smoothStep(t).toFloat()
            }
            else -> 1f
        }
    }

    private fun smoothStep(t: Double): Double {
        val x = t.coerceIn(0.0, 1.0)
        return x * x * (3.0 - 2.0 * x)
    }

    /**
     * Converts a Gregorian calendar date at 00:00 UTC to Julian Day Number.
     */
    internal fun gregorianToJulianDay(year: Int, month: Int, day: Int): Double {
        var y = year
        var m = month
        if (m <= 2) {
            y -= 1
            m += 12
        }
        val a = y / 100
        val b = 2 - a + a / 4
        return kotlin.math.floor(365.25 * (y + 4716)) +
            kotlin.math.floor(30.6001 * (m + 1)) +
            day + b - 1524.5
    }
}

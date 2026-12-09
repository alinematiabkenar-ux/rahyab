package com.example.navigation

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * G1: Single authoritative geodesic & local tangent-plane math utility for RahYab.
 *
 * Uses:
 * - Mean Earth radius R = 6,371,008.8 m (IUGG WGS84 mean radius) for spherical haversine & great-circle ops.
 * - Exact WGS84 ellipsoid curvature radii M(lat) and N(lat) for local east/north meters-per-degree projections.
 */
object GeoMath {

    /** IUGG mean Earth radius in meters on the WGS84 ellipsoid. */
    const val EARTH_RADIUS_METERS = 6_371_008.8

    private const val WGS84_A = 6_378_137.0
    private const val WGS84_F = 1.0 / 298.257223563
    private const val WGS84_E2 = WGS84_F * (2.0 - WGS84_F)
    private const val DEG_TO_RAD = Math.PI / 180.0
    private const val RAD_TO_DEG = 180.0 / Math.PI

    data class LocalEastNorth(
        val eastMeters: Double,
        val northMeters: Double
    )

    /** Great-circle distance in meters using R = 6,371,008.8 m. */
    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        if (lat1 == lat2 && lon1 == lon2) return 0.0
        val dLat = (lat2 - lat1) * DEG_TO_RAD
        val dLon = (lon2 - lon1) * DEG_TO_RAD
        val sinDLat = sin(dLat * 0.5)
        val sinDLon = sin(dLon * 0.5)
        val a = sinDLat * sinDLat +
            cos(lat1 * DEG_TO_RAD) * cos(lat2 * DEG_TO_RAD) * sinDLon * sinDLon
        val clamped = a.coerceIn(0.0, 1.0)
        return 2.0 * EARTH_RADIUS_METERS * asin(sqrt(clamped))
    }

    fun haversineMeters(a: LatLon, b: LatLon): Double =
        haversineMeters(a.lat, a.lon, b.lat, b.lon)

    /** Initial great-circle bearing from [from] to [to] in degrees [0, 360). */
    fun initialBearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val phi1 = lat1 * DEG_TO_RAD
        val phi2 = lat2 * DEG_TO_RAD
        val dLon = (lon2 - lon1) * DEG_TO_RAD
        val y = sin(dLon) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLon)
        return normalizeBearingDegrees(atan2(y, x) * RAD_TO_DEG)
    }

    fun initialBearingDegrees(from: LatLon, to: LatLon): Double =
        initialBearingDegrees(from.lat, from.lon, to.lat, to.lon)

    /** Normalizes any angle in degrees to [0, 360). */
    fun normalizeBearingDegrees(degrees: Double): Double =
        ((degrees % 360.0) + 360.0) % 360.0

    /** Smallest unsigned angular difference in degrees in [0, 180]. */
    fun angleDiffDegrees(b1: Double, b2: Double): Double {
        val diff = abs(normalizeBearingDegrees(b1) - normalizeBearingDegrees(b2))
        return if (diff > 180.0) 360.0 - diff else diff
    }

    /** Signed shortest turn from [fromDeg] to [toDeg] in (-180, 180], positive clockwise. */
    fun signedAngleDiffDegrees(fromDeg: Double, toDeg: Double): Double {
        val diff = ((toDeg - fromDeg) % 360.0 + 540.0) % 360.0 - 180.0
        return if (diff <= -180.0) 180.0 else diff
    }

    /**
     * Exact WGS84 ellipsoid meters per degree of latitude at [latDeg]:
     * M(phi) = a * (1 - e^2) / (1 - e^2 * sin^2(phi))^(3/2)
     */
    fun metersPerDegreeLat(latDeg: Double): Double {
        val sinPhi = sin(latDeg * DEG_TO_RAD)
        val denom = 1.0 - WGS84_E2 * sinPhi * sinPhi
        val m = WGS84_A * (1.0 - WGS84_E2) / denom.pow(1.5)
        return m * DEG_TO_RAD
    }

    /**
     * Exact WGS84 ellipsoid meters per degree of longitude at [latDeg]:
     * N(phi) * cos(phi) = a * cos(phi) / sqrt(1 - e^2 * sin^2(phi))
     */
    fun metersPerDegreeLon(latDeg: Double): Double {
        val phi = latDeg * DEG_TO_RAD
        val sinPhi = sin(phi)
        val n = WGS84_A / sqrt(1.0 - WGS84_E2 * sinPhi * sinPhi)
        val cosPhi = abs(cos(phi)).coerceAtLeast(1e-6)
        return n * cosPhi * DEG_TO_RAD
    }

    /** Projects [lat]/[lon] onto a local tangent plane (East, North) in meters relative to [originLat]/[originLon]. */
    fun toLocalEastNorth(
        originLat: Double,
        originLon: Double,
        lat: Double,
        lon: Double
    ): LocalEastNorth {
        val east = (lon - originLon) * metersPerDegreeLon(originLat)
        val north = (lat - originLat) * metersPerDegreeLat(originLat)
        return LocalEastNorth(eastMeters = east, northMeters = north)
    }

    fun toLocalEastNorth(origin: LatLon, point: LatLon): LocalEastNorth =
        toLocalEastNorth(origin.lat, origin.lon, point.lat, point.lon)

    /** Inverse of [toLocalEastNorth]: converts local (East, North) meters back to WGS84 [LatLon]. */
    fun fromLocalEastNorth(
        originLat: Double,
        originLon: Double,
        eastMeters: Double,
        northMeters: Double
    ): LatLon {
        val lat = originLat + northMeters / metersPerDegreeLat(originLat)
        val lon = originLon + eastMeters / metersPerDegreeLon(originLat)
        return LatLon(lat = lat, lon = lon)
    }

    fun fromLocalEastNorth(origin: LatLon, eastMeters: Double, northMeters: Double): LatLon =
        fromLocalEastNorth(origin.lat, origin.lon, eastMeters, northMeters)

    /** Great-circle destination point given [origin], [bearingDegrees], and [distanceMeters]. */
    fun destinationPoint(origin: LatLon, bearingDegrees: Double, distanceMeters: Double): LatLon {
        val angularDist = distanceMeters / EARTH_RADIUS_METERS
        val bearingRad = bearingDegrees * DEG_TO_RAD
        val lat1 = origin.lat * DEG_TO_RAD
        val lon1 = origin.lon * DEG_TO_RAD
        val lat2 = asin(
            (sin(lat1) * cos(angularDist) + cos(lat1) * sin(angularDist) * cos(bearingRad))
                .coerceIn(-1.0, 1.0)
        )
        val lon2 = lon1 + atan2(
            sin(bearingRad) * sin(angularDist) * cos(lat1),
            cos(angularDist) - sin(lat1) * sin(lat2)
        )
        return LatLon(lat = lat2 * RAD_TO_DEG, lon = lon2 * RAD_TO_DEG)
    }

    /** Shortest distance in meters from point (lat, lon) to segment (a -> b) on the local WGS84 plane. */
    fun pointToSegmentDistanceMeters(
        lat: Double,
        lon: Double,
        a: LatLon,
        b: LatLon
    ): Double {
        val pa = toLocalEastNorth(lat, lon, a.lat, a.lon)
        val pb = toLocalEastNorth(lat, lon, b.lat, b.lon)
        val abx = pb.eastMeters - pa.eastMeters
        val aby = pb.northMeters - pa.northMeters
        val lenSq = abx * abx + aby * aby
        if (lenSq < 1e-9) return sqrt(pa.eastMeters * pa.eastMeters + pa.northMeters * pa.northMeters)
        val t = (-(pa.eastMeters * abx + pa.northMeters * aby) / lenSq).coerceIn(0.0, 1.0)
        val cx = pa.eastMeters + t * abx
        val cy = pa.northMeters + t * aby
        return sqrt(cx * cx + cy * cy)
    }
}

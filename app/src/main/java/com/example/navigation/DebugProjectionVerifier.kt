package com.example.navigation

import com.example.BuildConfig
import com.example.car.CarViewDiagnosticsStore
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import kotlin.math.cos
import kotlin.math.sin

/**
 * V1: Debug-only runtime projection parity check comparing [NavigationViewportFraming.projectLatLonToScreen]
 * against MapLibre's live `map.projection.toScreenLocation(...)` across the vehicle, +50 m, +150 m,
 * +300 m ahead, upcoming junction, and outgoing road. Throttled to avoid overhead and never runs
 * in release builds.
 */
object DebugProjectionVerifier {
    private const val MIN_VERIFY_INTERVAL_MS = 1_500L
    @Volatile
    private var lastPhoneVerifyMs: Long = 0L
    @Volatile
    private var lastCarVerifyMs: Long = 0L

    fun maybeVerify(
        map: MapLibreMap?,
        vehicleLoc: LatLon,
        bearingDeg: Double,
        viewport: MapViewportMetrics,
        isCar: Boolean,
        nowMs: Long,
        junctionPivot: LatLon? = null,
        outgoingRoadPoint: LatLon? = null
    ) {
        if (!BuildConfig.DEBUG || map == null || !viewport.isValid) return
        val last = if (isCar) lastCarVerifyMs else lastPhoneVerifyMs
        if (nowMs - last < MIN_VERIFY_INTERVAL_MS) return
        if (isCar) lastCarVerifyMs = nowMs else lastPhoneVerifyMs = nowMs

        val cam = map.cameraPosition
        val target = cam.target ?: return
        val padding = cam.padding ?: doubleArrayOf(0.0, 0.0, 0.0, 0.0)
        val proj = map.projection

        val probes = ArrayList<LatLon>(6)
        probes.add(vehicleLoc)
        probes.add(offsetAlongBearing(vehicleLoc, bearingDeg, 50.0))
        probes.add(offsetAlongBearing(vehicleLoc, bearingDeg, 150.0))
        probes.add(offsetAlongBearing(vehicleLoc, bearingDeg, 300.0))
        if (junctionPivot != null) probes.add(junctionPivot)
        if (outgoingRoadPoint != null) probes.add(outgoingRoadPoint)

        for (pt in probes) {
            val predicted = NavigationViewportFraming.projectLatLonToScreen(
                point = pt,
                cameraLat = target.latitude,
                cameraLon = target.longitude,
                zoom = cam.zoom,
                tiltDeg = cam.tilt,
                bearingDeg = cam.bearing,
                padding = padding,
                viewport = viewport
            )
            val actual = runCatching { proj.toScreenLocation(LatLng(pt.lat, pt.lon)) }.getOrNull() ?: continue
            val err = NavigationViewportFraming.screenErrorPx(predicted, ScreenPoint(actual.x, actual.y))
            CarViewDiagnosticsStore.recordProjectionErrorSample(err)
        }
    }

    private fun offsetAlongBearing(origin: LatLon, bearingDeg: Double, meters: Double): LatLon {
        val rad = Math.toRadians(bearingDeg)
        val mLat = GeoMath.metersPerDegreeLat(origin.lat)
        val mLon = GeoMath.metersPerDegreeLon(origin.lat)
        return LatLon(
            lat = origin.lat + (meters * cos(rad)) / mLat,
            lon = origin.lon + (meters * sin(rad)) / mLon
        )
    }
}

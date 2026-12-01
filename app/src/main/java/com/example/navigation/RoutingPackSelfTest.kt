package com.example.navigation

import com.example.data.model.UsStatesCatalog
import java.util.Locale

data class RoutingSelfTestTrip(
    val stateCode: String,
    val labelEn: String,
    val origin: LatLon,
    val destination: LatLon
)

data class RoutingPackSelfTestResult(
    val stateCode: String,
    val isCheckingOpen: Boolean = false,
    val isRunningSelfTest: Boolean = false,
    val openedOk: Boolean? = null,
    val openError: String? = null,
    val routeSucceeded: Boolean? = null,
    val distanceMeters: Double? = null,
    val durationSeconds: Double? = null,
    val usesI5: Boolean = false,
    val usesMotorway: Boolean = false,
    val highwaySummary: String = "",
    val routeError: String? = null
)

/**
 * R5: Fixed per-pack offline routing self-test coordinates and pure-Kotlin route inspection
 * (checks distance, duration, and whether the route uses I-5 or a motorway).
 */
object RoutingPackSelfTest {

    private val I5_REGEX = Regex("\\bI[-\\s]?5\\b", RegexOption.IGNORE_CASE)

    val FIXED_TRIPS: Map<String, RoutingSelfTestTrip> = linkedMapOf(
        "or" to RoutingSelfTestTrip(
            stateCode = "or",
            labelEn = "Eugene → Salem",
            origin = LatLon(44.0462, -123.0236),
            destination = LatLon(44.9429, -123.0351)
        ),
        "wa" to RoutingSelfTestTrip(
            stateCode = "wa",
            labelEn = "Seattle → Tacoma",
            origin = LatLon(47.6062, -122.3321),
            destination = LatLon(47.2529, -122.4443)
        ),
        "ca-north" to RoutingSelfTestTrip(
            stateCode = "ca-north",
            labelEn = "San Francisco → Sacramento",
            origin = LatLon(37.7749, -122.4194),
            destination = LatLon(38.5816, -121.4944)
        ),
        "ca-south" to RoutingSelfTestTrip(
            stateCode = "ca-south",
            labelEn = "Los Angeles → San Diego",
            origin = LatLon(34.0522, -118.2437),
            destination = LatLon(32.7157, -117.1611)
        )
    )

    fun tripForState(stateCode: String): RoutingSelfTestTrip? {
        val code = stateCode.trim().lowercase(Locale.US)
        FIXED_TRIPS[code]?.let { return it }
        val info = UsStatesCatalog.byCode[code] ?: return null
        val latDelta = ((info.maxLat - info.minLat) * 0.12).coerceIn(0.05, 0.25)
        val lonDelta = ((info.maxLon - info.minLon) * 0.12).coerceIn(0.05, 0.25)
        return RoutingSelfTestTrip(
            stateCode = code,
            labelEn = "${info.nameEn} center",
            origin = LatLon(info.centerLat, info.centerLon),
            destination = LatLon(
                (info.centerLat + latDelta).coerceAtMost(info.maxLat - 0.02),
                (info.centerLon + lonDelta).coerceAtMost(info.maxLon - 0.02)
            )
        )
    }

    fun analyzeRoute(stateCode: String, route: OfflineRoute): RoutingPackSelfTestResult {
        val code = stateCode.trim().lowercase(Locale.US)
        var i5Label: String? = null
        var highwayLabel: String? = null

        for (m in route.maneuvers) {
            val candidates = buildList {
                addAll(m.streetNames)
                m.signpost?.exitBranches?.let { addAll(it) }
                if (m.instructionEn.isNotBlank()) add(m.instructionEn)
            }
            for (text in candidates) {
                if (i5Label == null && I5_REGEX.containsMatchIn(text)) {
                    i5Label = m.streetNames.firstOrNull { I5_REGEX.containsMatchIn(it) }
                        ?: m.signpost?.exitBranches?.firstOrNull { I5_REGEX.containsMatchIn(it) }
                        ?: "I-5"
                }
                if (highwayLabel == null && m.isHighwayRoad && m.streetNames.isNotEmpty()) {
                    highwayLabel = m.streetNames.first()
                }
            }
        }

        val hasMotorwayClass = route.roadClassByShapeIndex.values.any { rc ->
            rc.equals("motorway", ignoreCase = true) || rc.equals("motorway_link", ignoreCase = true)
        }
        val usesI5 = i5Label != null
        val usesMotorway = usesI5 || hasMotorwayClass || route.maneuvers.any { it.isHighwayRoad }
        val summary = when {
            i5Label != null -> i5Label
            highwayLabel != null -> highwayLabel
            hasMotorwayClass -> "Motorway"
            else -> ""
        }

        return RoutingPackSelfTestResult(
            stateCode = code,
            openedOk = true,
            routeSucceeded = true,
            distanceMeters = route.distanceMeters,
            durationSeconds = route.durationSeconds,
            usesI5 = usesI5,
            usesMotorway = usesMotorway,
            highwaySummary = summary
        )
    }
}

package com.example.navigation

import com.example.data.search.OfflinePlaceSearchEngine
import kotlin.math.abs

data class WrongExitSuppressionRecord(
    val lat: Double,
    val lon: Double,
    val bearingDegrees: Float,
    val mapVersion: String
)

/**
 * A8: Identifies exit/ramp/fork maneuvers eligible for "Wrong exit" reporting and evaluates
 * 40 m / 30° per-map-version suppression so reported bad exit signage is hidden locally until
 * the map pack is updated.
 */
object WrongExitSuppressionHelper {

    const val DEFAULT_MAX_DISTANCE_METERS = 40.0
    const val DEFAULT_MAX_BEARING_DIFF_DEGREES = 30.0f

    fun isExitForkOrRampManeuver(type: ManeuverType): Boolean = type in setOf(
        ManeuverType.EXIT_RIGHT,
        ManeuverType.EXIT_LEFT,
        ManeuverType.RAMP_RIGHT,
        ManeuverType.RAMP_LEFT,
        ManeuverType.STAY_RIGHT,
        ManeuverType.STAY_LEFT
    )

    fun matchesWrongExitSuppression(
        lat: Double,
        lon: Double,
        bearingDegrees: Float,
        currentMapVersion: String,
        reports: List<WrongExitSuppressionRecord>,
        maxDistanceMeters: Double = DEFAULT_MAX_DISTANCE_METERS,
        maxBearingDiffDegrees: Float = DEFAULT_MAX_BEARING_DIFF_DEGREES
    ): Boolean {
        if (reports.isEmpty()) return false
        for (report in reports) {
            if (report.mapVersion != currentMapVersion) continue
            val dist = OfflinePlaceSearchEngine.haversineMeters(lat, lon, report.lat, report.lon)
            if (dist > maxDistanceMeters) continue
            if (bearingDegrees >= 0f && report.bearingDegrees >= 0f) {
                val diff = abs(((bearingDegrees - report.bearingDegrees + 540f) % 360f) - 180f)
                if (diff > maxBearingDiffDegrees) continue
            }
            return true
        }
        return false
    }

    fun formatExitInfoSummary(maneuver: RouteManeuver): String {
        val sp = maneuver.signpost ?: return ""
        val parts = mutableListOf<String>()
        sp.primaryExitNumber?.let { parts.add("Exit $it") }
        sp.exitBranches.joinToString(" / ").takeIf { it.isNotBlank() }?.let { parts.add(it) }
        sp.primaryDestinations?.let { parts.add(it) }
        return parts.joinToString(" • ")
    }

    fun formatSignpostText(maneuver: RouteManeuver): String {
        val sp = maneuver.signpost ?: return ""
        val parts = mutableListOf<String>()
        if (sp.exitNumbers.isNotEmpty()) parts.add("num=${sp.exitNumbers.joinToString("/")}")
        if (sp.exitBranches.isNotEmpty()) parts.add("br=${sp.exitBranches.joinToString("/")}")
        if (sp.exitTowards.isNotEmpty()) parts.add("tw=${sp.exitTowards.joinToString("/")}")
        if (sp.exitNames.isNotEmpty()) parts.add("nm=${sp.exitNames.joinToString("/")}")
        return parts.joinToString("; ")
    }
}

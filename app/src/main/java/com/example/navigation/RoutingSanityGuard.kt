package com.example.navigation

import com.example.data.search.OfflinePlaceSearchEngine
import java.util.Locale

/**
 * R4: Post-route sanity guard for DRIVE routes.
 *
 * Detects potential graph corruption or missing level-0/level-1 highway tiles: if a DRIVE route
 * spans > 3 km straight-line, yet more than 95% of its routed length uses edges outside
 * motorway/trunk/primary/secondary while such major roads exist near both endpoints, emits a
 * diagnostic warning (`routing_sanity_low_class`) with pack code and version (no user popup).
 */
object RoutingSanityGuard {

    const val WARNING_CODE = "routing_sanity_low_class"
    const val MIN_STRAIGHT_LINE_METERS = 3_000.0
    const val LOW_CLASS_LENGTH_THRESHOLD = 0.95
    const val NEARBY_MAJOR_ROAD_RADIUS_METERS = 3_000.0

    val MAJOR_ROAD_CLASSES: Set<String> = setOf(
        "motorway",
        "trunk",
        "primary",
        "secondary",
        "motorway_link",
        "trunk_link",
        "primary_link",
        "secondary_link"
    )

    data class SanityEvaluation(
        val shouldWarn: Boolean,
        val straightLineMeters: Double,
        val totalRouteMeters: Double,
        val lowClassFraction: Double,
        val hasRoadClassData: Boolean,
        val majorRoadsNearBothEnds: Boolean
    )

    fun isMajorRoadClass(roadClass: String?): Boolean {
        if (roadClass.isNullOrBlank()) return false
        return roadClass.trim().lowercase(Locale.US) in MAJOR_ROAD_CLASSES
    }

    /**
     * Fast pre-check before touching SQLite: computes straight-line distance and low-class fraction.
     * Returns true only when a DRIVE route is > 3 km straight-line, has `road_class` data, and
     * > 95% of its length is outside motorway/trunk/primary/secondary.
     */
    fun computeLowClassMetrics(
        origin: LatLon,
        destination: LatLon,
        route: OfflineRoute
    ): SanityEvaluation {
        val straightMeters = OfflinePlaceSearchEngine.haversineMeters(
            origin.lat, origin.lon, destination.lat, destination.lon
        )
        if (route.travelMode != TravelMode.DRIVE ||
            straightMeters <= MIN_STRAIGHT_LINE_METERS ||
            route.shape.size < 2 ||
            route.roadClassByShapeIndex.isEmpty()
        ) {
            return SanityEvaluation(
                shouldWarn = false,
                straightLineMeters = straightMeters,
                totalRouteMeters = route.distanceMeters,
                lowClassFraction = 0.0,
                hasRoadClassData = route.roadClassByShapeIndex.isNotEmpty(),
                majorRoadsNearBothEnds = false
            )
        }

        var totalMeters = 0.0
        var lowClassMeters = 0.0
        for (i in 0 until route.shape.lastIndex) {
            val segLen = OfflinePlaceSearchEngine.haversineMeters(
                route.shape[i].lat, route.shape[i].lon,
                route.shape[i + 1].lat, route.shape[i + 1].lon
            )
            totalMeters += segLen
            if (!isMajorRoadClass(route.roadClassByShapeIndex[i])) {
                lowClassMeters += segLen
            }
        }
        val fraction = if (totalMeters > 0.0) (lowClassMeters / totalMeters).coerceIn(0.0, 1.0) else 0.0
        return SanityEvaluation(
            shouldWarn = false,
            straightLineMeters = straightMeters,
            totalRouteMeters = if (totalMeters > 0.0) totalMeters else route.distanceMeters,
            lowClassFraction = fraction,
            hasRoadClassData = true,
            majorRoadsNearBothEnds = false
        )
    }

    fun evaluateDriveRoute(
        origin: LatLon,
        destination: LatLon,
        route: OfflineRoute,
        majorRoadsNearOrigin: Boolean,
        majorRoadsNearDestination: Boolean
    ): SanityEvaluation {
        val base = computeLowClassMetrics(origin, destination, route)
        val bothEndsHaveMajor = majorRoadsNearOrigin && majorRoadsNearDestination
        val shouldWarn = route.travelMode == TravelMode.DRIVE &&
            base.hasRoadClassData &&
            base.straightLineMeters > MIN_STRAIGHT_LINE_METERS &&
            base.lowClassFraction > LOW_CLASS_LENGTH_THRESHOLD &&
            bothEndsHaveMajor
        return base.copy(
            shouldWarn = shouldWarn,
            majorRoadsNearBothEnds = bothEndsHaveMajor
        )
    }

    fun formatWarningLogMessage(
        packCode: String?,
        packVersion: String,
        evaluation: SanityEvaluation
    ): String = String.format(
        Locale.US,
        "%s pack=%s version=%s straight=%.2fkm route=%.2fkm lowClass=%.1f%%",
        WARNING_CODE,
        packCode?.lowercase(Locale.US)?.ifBlank { "unknown" } ?: "unknown",
        packVersion.ifBlank { "unknown" },
        evaluation.straightLineMeters / 1000.0,
        evaluation.totalRouteMeters / 1000.0,
        evaluation.lowClassFraction * 100.0
    )
}

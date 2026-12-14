package com.example.navigation

import kotlin.math.abs

enum class TraceMatchMethod(val code: String) {
    EDGE_WALK("edge_walk"),
    MAP_SNAP("map_snap"),
    NONE("none")
}

data class TraceEnrichmentOutcome(
    val route: OfflineRoute,
    val method: TraceMatchMethod,
    val failureCount: Int,
    val lastError: Throwable? = null
)

data class RouteSourceSummary(
    val routeSource: String,
    val speedLimitSource: String,
    val laneSource: String,
    val exitInfoSource: String
)

/**
 * K3: Removes consecutive duplicate route shape points before polyline6 encoding and retries
 * `trace_attributes` once with `shape_match: "map_snap"` (same attributes & filters) whenever
 * `edge_walk` fails. Used by both offline Valhalla and online dev trace paths.
 */
object ValhallaTraceFallbackHelper {

    private const val DUPLICATE_EPSILON_DEG = 1e-7

    fun dedupeConsecutivePoints(shape: List<LatLon>): List<LatLon> {
        if (shape.size <= 1) return shape
        val out = ArrayList<LatLon>(shape.size)
        for (pt in shape) {
            val prev = out.lastOrNull()
            if (prev == null ||
                abs(pt.lat - prev.lat) > DUPLICATE_EPSILON_DEG ||
                abs(pt.lon - prev.lon) > DUPLICATE_EPSILON_DEG
            ) {
                out.add(pt)
            }
        }
        return out
    }

    fun executeWithFallback(
        route: OfflineRoute,
        travelMode: TravelMode = TravelMode.DRIVE,
        includeExtendedAttributes: Boolean = true,
        executeTraceJson: (requestJson: String) -> String
    ): TraceEnrichmentOutcome {
        val cleanedShape = dedupeConsecutivePoints(route.shape)
        if (cleanedShape.size < 2) {
            return TraceEnrichmentOutcome(route = route, method = TraceMatchMethod.NONE, failureCount = 0)
        }
        val encoded = ValhallaResponseParser.encodePolyline6(cleanedShape)
        val edgeWalkReq = ValhallaRequestBuilder.buildTraceAttributesRequestJson(
            encodedPolyline6 = encoded,
            travelMode = travelMode,
            includeExtendedAttributes = includeExtendedAttributes,
            shapeMatch = TraceMatchMethod.EDGE_WALK.code
        )

        var failures = 0
        var lastErr: Throwable? = null

        val firstAttempt = tryRunAndParse(route, edgeWalkReq, executeTraceJson)
        if (firstAttempt.isSuccess) {
            return TraceEnrichmentOutcome(
                route = firstAttempt.getOrThrow(),
                method = TraceMatchMethod.EDGE_WALK,
                failureCount = 0
            )
        }
        failures++
        lastErr = firstAttempt.exceptionOrNull()

        // Retry exactly once with shape_match "map_snap" using the exact same attributes & filters
        val mapSnapReq = ValhallaRequestBuilder.buildTraceAttributesRequestJson(
            encodedPolyline6 = encoded,
            travelMode = travelMode,
            includeExtendedAttributes = includeExtendedAttributes,
            shapeMatch = TraceMatchMethod.MAP_SNAP.code
        )
        val secondAttempt = tryRunAndParse(route, mapSnapReq, executeTraceJson)
        if (secondAttempt.isSuccess) {
            return TraceEnrichmentOutcome(
                route = secondAttempt.getOrThrow(),
                method = TraceMatchMethod.MAP_SNAP,
                failureCount = failures
            )
        }
        failures++
        lastErr = secondAttempt.exceptionOrNull() ?: lastErr

        return TraceEnrichmentOutcome(
            route = route,
            method = TraceMatchMethod.NONE,
            failureCount = failures,
            lastError = lastErr
        )
    }

    private fun tryRunAndParse(
        route: OfflineRoute,
        requestJson: String,
        executeTraceJson: (String) -> String
    ): Result<OfflineRoute> = runCatching {
        val raw = executeTraceJson(requestJson)
        if (raw.isBlank()) throw IllegalStateException("Empty trace_attributes response")
        if (raw.contains("\"error_code\"") || raw.contains("Failed to parse")) {
            throw IllegalStateException("Valhalla trace_attributes error: ${raw.take(220)}")
        }
        ValhallaResponseParser.enrichRouteWithTraceAttributes(route, raw)
    }

    fun summarizeRouteSources(route: OfflineRoute, routingPackCode: String?): RouteSourceSummary {
        val routeSource = when {
            routingPackCode.equals("online", ignoreCase = true) -> "online"
            !routingPackCode.isNullOrBlank() -> "offline:${routingPackCode.lowercase()}"
            else -> "offline"
        }
        val speedSource = when {
            route.speedLimitsByShapeIndex.isNotEmpty() -> "valhalla_trace"
            route.maneuvers.any { it.speedLimitMph != null } -> "maneuver_fallback"
            else -> "none"
        }
        val laneSource = route.maneuvers
            .map { it.laneSource }
            .firstOrNull { it != LaneSource.NONE }
            ?.name ?: "NONE"
        val exitSource = route.maneuvers
            .map { it.exitInfoSource }
            .firstOrNull { it != ExitInfoSource.NONE }
            ?.name ?: "NONE"
        return RouteSourceSummary(routeSource, speedSource, laneSource, exitSource)
    }
}

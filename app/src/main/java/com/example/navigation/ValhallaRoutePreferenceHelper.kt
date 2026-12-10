package com.example.navigation

import android.content.Context
import com.example.data.search.RoadHazardPoint
import com.example.util.CrashLogManager
import com.valhalla.valhalla.Valhalla
import java.util.concurrent.atomic.AtomicBoolean

/**
 * R2/R3/R4 helper for [ValhallaRoutingEngine]:
 * - Logs the bundled Valhalla version once per process.
 * - Executes route & trace_attributes requests with graceful fallback if optional options are unknown.
 * - Orchestrates prefer-main candidate fetching, [RoutePreferenceScorer] ranking, and the single
 *   Strongly-mode `exclude_locations` retry (radius 10 m, `< 1.5 s` budget).
 */
internal object ValhallaRoutePreferenceHelper {

    private val versionLogged = AtomicBoolean(false)

    @Volatile
    var cachedValhallaVersion: String = "unknown"
        private set

    fun logBundledValhallaVersionOnce(context: Context, engine: Valhalla) {
        if (!versionLogged.compareAndSet(false, true)) return
        val version = runCatching {
            val statusMethod = engine.javaClass.methods.firstOrNull {
                it.name.equals("statusRaw", ignoreCase = true) && it.parameterTypes.size == 1
            }
            val rawStatus = statusMethod?.invoke(engine, "{}") as? String
            val match = rawStatus?.let { Regex("\"version\"\\s*:\\s*\"([^\"]+)\"").find(it)?.groupValues?.getOrNull(1) }
            match ?: engine.javaClass.`package`?.implementationVersion ?: "valhalla-mobile-bundled"
        }.getOrDefault("valhalla-mobile-bundled")
        cachedValhallaVersion = version
        CrashLogManager.logError(context, "ValhallaVersion", "Bundled Valhalla version: $version")
    }

    /**
     * R2: Runs `engine.routeRaw` with full preference options; if Valhalla rejects an unknown
     * costing option, retries cleanly without optional preference flags so requests never break.
     */
    fun routeRawSafely(
        engine: Valhalla,
        origin: LatLon,
        destination: LatLon,
        options: RouteOptions,
        headingDegrees: Float?,
        alternatesCount: Int
    ): String {
        val primaryJson = ValhallaResponseParser.buildRouteRequestJson(
            origin = origin,
            destination = destination,
            options = options,
            headingDegrees = headingDegrees,
            alternatesCount = alternatesCount
        )
        return runCatching {
            val raw = engine.routeRaw(primaryJson)
            if (looksLikeUnknownOptionError(raw) && (options.preferMainRoads || options.avoidUnpavedRoads)) {
                val safeJson = ValhallaResponseParser.buildRouteRequestJson(
                    origin = origin,
                    destination = destination,
                    options = options.copy(preferMainRoads = false, avoidUnpavedRoads = false),
                    headingDegrees = headingDegrees,
                    alternatesCount = alternatesCount
                )
                engine.routeRaw(safeJson)
            } else raw
        }.getOrElse { err ->
            if (options.preferMainRoads || options.avoidUnpavedRoads || options.excludeLocationRadiusMeters != null) {
                val safeJson = ValhallaResponseParser.buildRouteRequestJson(
                    origin = origin,
                    destination = destination,
                    options = options.copy(
                        preferMainRoads = false,
                        avoidUnpavedRoads = false,
                        excludeLocationRadiusMeters = null
                    ),
                    headingDegrees = headingDegrees,
                    alternatesCount = alternatesCount
                )
                engine.routeRaw(safeJson)
            } else throw err
        }
    }

    /** R2/R3: Requests extended trace attributes (`edge.surface`, `edge.unpaved`, `node.traffic_signal`) with fallback. */
    fun traceAttributesSafely(
        engine: Valhalla,
        encodedPolyline6: String,
        travelMode: TravelMode
    ): String {
        val extJson = ValhallaResponseParser.buildTraceAttributesRequestJson(
            encodedPolyline6 = encodedPolyline6,
            travelMode = travelMode,
            includeExtendedAttributes = true
        )
        return runCatching {
            val raw = engine.traceAttributesRaw(extJson)
            if (raw.contains("\"error_code\"") || raw.contains("Failed to parse")) {
                val baseJson = ValhallaResponseParser.buildTraceAttributesRequestJson(
                    encodedPolyline6 = encodedPolyline6,
                    travelMode = travelMode,
                    includeExtendedAttributes = false
                )
                engine.traceAttributesRaw(baseJson)
            } else raw
        }.getOrElse {
            val baseJson = ValhallaResponseParser.buildTraceAttributesRequestJson(
                encodedPolyline6 = encodedPolyline6,
                travelMode = travelMode,
                includeExtendedAttributes = false
            )
            engine.traceAttributesRaw(baseJson)
        }
    }

    /**
     * R3 + R4: Collects all candidate routes (including 1 extra prefer-main request when enabled),
     * enriches them, scores them with [RoutePreferenceScorer], and executes at most 1 Strongly-mode
     * retry within a 1.5 s extra time budget.
     */
    fun scoreAndMaybeRetryOffline(
        engine: Valhalla,
        origin: LatLon,
        destination: LatLon,
        options: RouteOptions,
        headingDegrees: Float?,
        selectedCode: String,
        initialEnriched: List<OfflineRoute>,
        enrichRoute: (OfflineRoute) -> OfflineRoute,
        queryHazardsForRoutes: ((List<OfflineRoute>) -> List<RoadHazardPoint>)?
    ): List<OfflineRoute> {
        if (options.travelMode != TravelMode.DRIVE || initialEnriched.isEmpty()) return initialEnriched
        val candidates = ArrayList<OfflineRoute>(initialEnriched)

        // R3: When "Prefer main roads" is ON, run 1 extra prefer-main request if not already covered
        if (options.preferMainRoads) {
            val extra = runCatching {
                val raw = routeRawSafely(
                    engine = engine,
                    origin = origin,
                    destination = destination,
                    options = options.copy(preferShortest = false, preferMainRoads = true),
                    headingDegrees = headingDegrees,
                    alternatesCount = 0
                )
                ValhallaResponseParser.parseRoutes(raw).firstOrNull()
                    ?.copy(travelMode = options.travelMode, routingPackCode = selectedCode, id = "prefer_main_${System.nanoTime()}")
            }.getOrNull()
            if (extra != null && isDistinctCandidate(extra, candidates)) {
                candidates.add(enrichRoute(extra).copy(routingPackCode = selectedCode))
            }
        }

        val hazards = runCatching { queryHazardsForRoutes?.invoke(candidates).orEmpty() }.getOrDefault(emptyList())
        var ranked = RoutePreferenceScorer.rankCandidates(candidates, options, hazards)
        val fastestDuration = candidates.minOf { it.durationSeconds }

        // R4: Strongly mode — max 1 retry excluding first unprotected left intersection (radius 10 m, < 1.5 s)
        val best = ranked.firstOrNull()
        val retryOpts = best?.let { RoutePreferenceScorer.buildStronglyRetryOptions(it, options) }
        if (best != null && retryOpts != null) {
            val retryStartNanos = System.nanoTime()
            val retryRoute = runCatching {
                val raw = routeRawSafely(engine, origin, destination, retryOpts.copy(preferShortest = false), headingDegrees, 0)
                val parsed = ValhallaResponseParser.parseRoutes(raw).firstOrNull()
                    ?.copy(travelMode = options.travelMode, routingPackCode = selectedCode, id = "left_avoid_retry_${System.nanoTime()}")
                val elapsedMs = (System.nanoTime() - retryStartNanos) / 1_000_000L
                if (parsed != null && elapsedMs < RoutePreferenceScorer.STRONGLY_RETRY_TIME_BUDGET_MS) {
                    enrichRoute(parsed).copy(routingPackCode = selectedCode)
                } else null
            }.getOrNull()

            val totalRetryMs = (System.nanoTime() - retryStartNanos) / 1_000_000L
            if (retryRoute != null && totalRetryMs < RoutePreferenceScorer.STRONGLY_RETRY_TIME_BUDGET_MS &&
                isDistinctCandidate(retryRoute, candidates)
            ) {
                val retryEval = RoutePreferenceScorer.evaluateRoute(retryRoute, options, hazards, fastestDuration)
                if (RoutePreferenceScorer.shouldAcceptRetryCandidate(best, retryEval, fastestDuration)) {
                    candidates.add(retryRoute)
                    ranked = RoutePreferenceScorer.rankCandidates(candidates, options, hazards)
                }
            }
        }
        return ranked.map { it.route }
    }

    private fun isDistinctCandidate(candidate: OfflineRoute, existing: List<OfflineRoute>): Boolean {
        return existing.none { other ->
            kotlin.math.abs(other.distanceMeters - candidate.distanceMeters) < 40.0 &&
                kotlin.math.abs(other.durationSeconds - candidate.durationSeconds) < 15.0 &&
                other.maneuvers.size == candidate.maneuvers.size
        }
    }

    private fun looksLikeUnknownOptionError(raw: String): Boolean {
        val lower = raw.lowercase()
        return lower.contains("error_code") && (lower.contains("unknown") || lower.contains("invalid") || lower.contains("costing"))
    }
}

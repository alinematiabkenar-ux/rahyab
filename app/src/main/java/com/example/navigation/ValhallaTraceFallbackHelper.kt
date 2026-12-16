package com.example.navigation

import kotlinx.coroutines.CancellationException

enum class TraceMatchMethod(val code: String) {
    EDGE_WALK("edge_walk"),
    MAP_SNAP("map_snap"),
    NONE("none")
}

enum class TraceEnrichmentStatus {
    ENRICHED_OK,
    VALID_NO_APPLICABLE_ATTRIBUTES,
    EMPTY_RESPONSE,
    MALFORMED_JSON,
    VALHALLA_ERROR,
    GEOMETRY_ALIGNMENT_FAILED,
    UNSUPPORTED_EXTENDED_ATTRIBUTES,
    FAILED
}

data class TraceEnrichmentOutcome(
    val route: OfflineRoute,
    val method: TraceMatchMethod,
    val failureCount: Int,
    val lastError: Throwable? = null,
    val status: TraceEnrichmentStatus = if (method != TraceMatchMethod.NONE) {
        TraceEnrichmentStatus.ENRICHED_OK
    } else {
        TraceEnrichmentStatus.FAILED
    },
    val failureReason: String? = lastError?.message,
    val usedExtendedAttributes: Boolean = true,
    val alignedTraceData: ValhallaResponseParser.TraceAttributesData? = null,
    val chunkCount: Int = 1,
    val chunkSummary: String? = null
) {
    val isSuccess: Boolean
        get() = status == TraceEnrichmentStatus.ENRICHED_OK ||
            status == TraceEnrichmentStatus.VALID_NO_APPLICABLE_ATTRIBUTES
}

data class RouteSourceSummary(
    val routeSource: String,
    val speedLimitSource: String,
    val laneSource: String,
    val exitInfoSource: String
)

/**
 * A3 + A4: Removes consecutive duplicate route shape points with exact bidirectional index mapping
 * before polyline6 encoding, validates trace responses explicitly (never treating empty/malformed
 * payloads as success), aligns `edge_walk` and `map_snap` geometries back onto the original
 * [OfflineRoute.shape], and performs bounded fallback (`edge_walk` -> optional extended-attr
 * downgrade -> single `map_snap` retry) while propagating coroutine cancellation.
 */
object ValhallaTraceFallbackHelper {

    fun dedupeConsecutivePoints(shape: List<LatLon>): List<LatLon> =
        TraceGeometryAligner.dedupeWithMapping(shape).cleanedShape

    fun executeWithFallback(
        route: OfflineRoute,
        travelMode: TravelMode = TravelMode.DRIVE,
        includeExtendedAttributes: Boolean = true,
        executeTraceJson: (requestJson: String) -> String
    ): TraceEnrichmentOutcome {
        val deduped = TraceGeometryAligner.dedupeWithMapping(route.shape)
        if (deduped.cleanedShape.size < 2) {
            return TraceEnrichmentOutcome(
                route = route,
                method = TraceMatchMethod.NONE,
                failureCount = 0,
                status = TraceEnrichmentStatus.VALID_NO_APPLICABLE_ATTRIBUTES,
                failureReason = null,
                usedExtendedAttributes = includeExtendedAttributes
            )
        }
        val encoded = ValhallaResponseParser.encodePolyline6(deduped.cleanedShape)
        var effectiveExtended = includeExtendedAttributes
        var failures = 0
        var lastStatus = TraceEnrichmentStatus.FAILED
        var lastReason: String? = null
        var lastErr: Throwable? = null

        // Phase 1: edge_walk (with at most 1 downgrade retry if extended attributes are unsupported)
        val firstAttempt = runSingleAttempt(
            route = route,
            deduped = deduped,
            encodedPolyline6 = encoded,
            travelMode = travelMode,
            includeExtendedAttributes = effectiveExtended,
            method = TraceMatchMethod.EDGE_WALK,
            executeTraceJson = executeTraceJson
        )
        if (firstAttempt.isSuccess) return firstAttempt

        failures++
        lastStatus = firstAttempt.status
        lastReason = firstAttempt.failureReason
        lastErr = firstAttempt.lastError

        if (firstAttempt.status == TraceEnrichmentStatus.UNSUPPORTED_EXTENDED_ATTRIBUTES && effectiveExtended) {
            effectiveExtended = false
            val baseEdgeWalk = runSingleAttempt(
                route = route,
                deduped = deduped,
                encodedPolyline6 = encoded,
                travelMode = travelMode,
                includeExtendedAttributes = false,
                method = TraceMatchMethod.EDGE_WALK,
                executeTraceJson = executeTraceJson
            )
            if (baseEdgeWalk.isSuccess) {
                return baseEdgeWalk.copy(failureCount = failures)
            }
            failures++
            lastStatus = baseEdgeWalk.status
            lastReason = baseEdgeWalk.failureReason
            lastErr = baseEdgeWalk.lastError ?: lastErr
        }

        // Phase 2: Retry once with map_snap using the same effective filters & attributes
        val mapSnapAttempt = runSingleAttempt(
            route = route,
            deduped = deduped,
            encodedPolyline6 = encoded,
            travelMode = travelMode,
            includeExtendedAttributes = effectiveExtended,
            method = TraceMatchMethod.MAP_SNAP,
            executeTraceJson = executeTraceJson
        )
        if (mapSnapAttempt.isSuccess) {
            return mapSnapAttempt.copy(failureCount = failures)
        }
        failures++
        lastStatus = mapSnapAttempt.status
        lastReason = mapSnapAttempt.failureReason
        lastErr = mapSnapAttempt.lastError ?: lastErr

        if (mapSnapAttempt.status == TraceEnrichmentStatus.UNSUPPORTED_EXTENDED_ATTRIBUTES && effectiveExtended) {
            effectiveExtended = false
            val baseMapSnap = runSingleAttempt(
                route = route,
                deduped = deduped,
                encodedPolyline6 = encoded,
                travelMode = travelMode,
                includeExtendedAttributes = false,
                method = TraceMatchMethod.MAP_SNAP,
                executeTraceJson = executeTraceJson
            )
            if (baseMapSnap.isSuccess) {
                return baseMapSnap.copy(failureCount = failures)
            }
            failures++
            lastStatus = baseMapSnap.status
            lastReason = baseMapSnap.failureReason
            lastErr = baseMapSnap.lastError ?: lastErr
        }

        return TraceEnrichmentOutcome(
            route = route,
            method = TraceMatchMethod.NONE,
            failureCount = failures,
            lastError = lastErr,
            status = lastStatus,
            failureReason = lastReason,
            usedExtendedAttributes = effectiveExtended
        )
    }

    private fun runSingleAttempt(
        route: OfflineRoute,
        deduped: TraceGeometryAligner.DeduplicatedShape,
        encodedPolyline6: String,
        travelMode: TravelMode,
        includeExtendedAttributes: Boolean,
        method: TraceMatchMethod,
        executeTraceJson: (String) -> String
    ): TraceEnrichmentOutcome {
        val requestJson = ValhallaRequestBuilder.buildTraceAttributesRequestJson(
            encodedPolyline6 = encodedPolyline6,
            travelMode = travelMode,
            includeExtendedAttributes = includeExtendedAttributes,
            shapeMatch = method.code
        )
        val raw = try {
            executeTraceJson(requestJson)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return TraceEnrichmentOutcome(
                route = route,
                method = TraceMatchMethod.NONE,
                failureCount = 1,
                lastError = t,
                status = TraceEnrichmentStatus.FAILED,
                failureReason = t.message ?: t.javaClass.simpleName,
                usedExtendedAttributes = includeExtendedAttributes
            )
        }

        return when (val parsed = ValhallaTraceAttributesParser.parseStructuredTraceResponse(raw)) {
            ValhallaTraceAttributesParser.ParsedTracePayload.EmptyResponse -> {
                val msg = "Empty trace_attributes response (${method.code})"
                TraceEnrichmentOutcome(
                    route = route,
                    method = TraceMatchMethod.NONE,
                    failureCount = 1,
                    lastError = IllegalStateException(msg),
                    status = TraceEnrichmentStatus.EMPTY_RESPONSE,
                    failureReason = msg,
                    usedExtendedAttributes = includeExtendedAttributes
                )
            }
            is ValhallaTraceAttributesParser.ParsedTracePayload.MalformedJson -> {
                val msg = "Malformed trace_attributes JSON (${method.code}): ${parsed.reason}"
                TraceEnrichmentOutcome(
                    route = route,
                    method = TraceMatchMethod.NONE,
                    failureCount = 1,
                    lastError = IllegalStateException(msg),
                    status = TraceEnrichmentStatus.MALFORMED_JSON,
                    failureReason = msg,
                    usedExtendedAttributes = includeExtendedAttributes
                )
            }
            is ValhallaTraceAttributesParser.ParsedTracePayload.ValhallaError -> {
                val status = if (includeExtendedAttributes && parsed.isUnsupportedExtendedAttribute) {
                    TraceEnrichmentStatus.UNSUPPORTED_EXTENDED_ATTRIBUTES
                } else {
                    TraceEnrichmentStatus.VALHALLA_ERROR
                }
                val msg = "Valhalla trace_attributes error (${method.code}): ${parsed.reason}"
                TraceEnrichmentOutcome(
                    route = route,
                    method = TraceMatchMethod.NONE,
                    failureCount = 1,
                    lastError = IllegalStateException(msg),
                    status = status,
                    failureReason = msg,
                    usedExtendedAttributes = includeExtendedAttributes
                )
            }
            is ValhallaTraceAttributesParser.ParsedTracePayload.ValidEdges -> {
                alignAndApply(
                    route = route,
                    deduped = deduped,
                    parsed = parsed,
                    method = method,
                    usedExtended = includeExtendedAttributes
                )
            }
        }
    }

    private fun alignAndApply(
        route: OfflineRoute,
        deduped: TraceGeometryAligner.DeduplicatedShape,
        parsed: ValhallaTraceAttributesParser.ParsedTracePayload.ValidEdges,
        method: TraceMatchMethod,
        usedExtended: Boolean
    ): TraceEnrichmentOutcome {
        val indexMapping: List<IntArray> = if (parsed.matchedPolyline6 != null) {
            val matchedShape = ValhallaResponseParser.decodePolyline6(parsed.matchedPolyline6)
            if (parsed.maxEndShapeIndex >= matchedShape.size) {
                val msg = "Edge index ${parsed.maxEndShapeIndex} out of bounds for matched shape size ${matchedShape.size}"
                return TraceEnrichmentOutcome(
                    route = route,
                    method = TraceMatchMethod.NONE,
                    failureCount = 1,
                    lastError = IllegalStateException(msg),
                    status = TraceEnrichmentStatus.GEOMETRY_ALIGNMENT_FAILED,
                    failureReason = msg,
                    usedExtendedAttributes = usedExtended
                )
            }
            when (val alignment = TraceGeometryAligner.alignMatchedShapeToOriginal(route.shape, matchedShape)) {
                is TraceGeometryAligner.AlignmentResult.Failed -> {
                    return TraceEnrichmentOutcome(
                        route = route,
                        method = TraceMatchMethod.NONE,
                        failureCount = 1,
                        lastError = IllegalStateException(alignment.reason),
                        status = TraceEnrichmentStatus.GEOMETRY_ALIGNMENT_FAILED,
                        failureReason = alignment.reason,
                        usedExtendedAttributes = usedExtended
                    )
                }
                is TraceGeometryAligner.AlignmentResult.Aligned -> alignment.sourceIdxToOriginalIndices
            }
        } else {
            // Compact response without `shape`: edges must fit the deduplicated input shape exactly
            if (parsed.maxEndShapeIndex >= deduped.cleanedShape.size) {
                val msg = "Edge index ${parsed.maxEndShapeIndex} out of bounds for deduplicated shape size ${deduped.cleanedShape.size}"
                return TraceEnrichmentOutcome(
                    route = route,
                    method = TraceMatchMethod.NONE,
                    failureCount = 1,
                    lastError = IllegalStateException(msg),
                    status = TraceEnrichmentStatus.GEOMETRY_ALIGNMENT_FAILED,
                    failureReason = msg,
                    usedExtendedAttributes = usedExtended
                )
            }
            deduped.originalIndicesPerCleaned
        }

        val alignedData = TraceGeometryAligner.buildAlignedTraceData(
            edges = parsed.edges,
            sourceIdxToOriginalIndices = indexMapping,
            originalShapeSize = route.shape.size
        )
        val (enrichedRoute, hadApplicableAttributes) =
            ValhallaTraceAttributesParser.applyTraceDataToRoute(route, alignedData)
        val status = if (hadApplicableAttributes) {
            TraceEnrichmentStatus.ENRICHED_OK
        } else {
            TraceEnrichmentStatus.VALID_NO_APPLICABLE_ATTRIBUTES
        }
        return TraceEnrichmentOutcome(
            route = enrichedRoute,
            method = method,
            failureCount = 0,
            lastError = null,
            status = status,
            failureReason = null,
            usedExtendedAttributes = usedExtended,
            alignedTraceData = alignedData
        )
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

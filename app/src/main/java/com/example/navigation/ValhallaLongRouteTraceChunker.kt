package com.example.navigation

import com.example.data.search.OfflinePlaceSearchEngine
import com.valhalla.config.models.ServiceLimits
import com.valhalla.config.models.ServiceLimitsTrace
import com.valhalla.config.models.ValhallaConfig
import kotlinx.coroutines.CancellationException

/**
 * C6: Expands Valhalla `serviceLimits.trace` limits (up to 1,500 km / 100k shape points) and
 * chunks long routes (> 150 km) into `<= 150 km` windows with `1 km` overlap, running `edge_walk`
 * -> `map_snap` per chunk and merging attributes back onto original route indices without
 * duplicating overlap entries.
 */
object ValhallaLongRouteTraceChunker {

    const val TRACE_MAX_DISTANCE_METERS = 1_500_000
    const val TRACE_MAX_SHAPE_POINTS = 100_000
    const val MAX_CHUNK_METERS = 150_000.0
    const val OVERLAP_METERS = 1_000.0

    data class TraceChunk(
        val index: Int,
        val requestStart: Int,
        val requestEnd: Int,
        val ownedStart: Int,
        val ownedEnd: Int
    )

    fun withExpandedTraceLimits(config: ValhallaConfig): ValhallaConfig {
        val existingLimits = config.serviceLimits
            ?: ServiceLimits::class.java.getDeclaredConstructor().newInstance()
        val existingTrace = existingLimits.trace
            ?: ServiceLimitsTrace::class.java.getDeclaredConstructor().newInstance()
        val expandedTrace = existingTrace.copy(
            maxDistance = TRACE_MAX_DISTANCE_METERS,
            maxShape = TRACE_MAX_SHAPE_POINTS
        )
        val expandedLimits = copyReplacingSingleType(existingLimits, ServiceLimitsTrace::class.java, expandedTrace)
        return copyReplacingSingleType(config, ServiceLimits::class.java, expandedLimits)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any, V : Any> copyReplacingSingleType(
        instance: T,
        fieldType: Class<V>,
        newValue: V
    ): T {
        val clazz = instance.javaClass
        val copyMethod = clazz.methods.firstOrNull { it.name == "copy" && it.returnType == clazz }
            ?: return instance
        val paramTypes = copyMethod.parameterTypes
        val targetIndex = paramTypes.indexOfFirst { it == fieldType }
        if (targetIndex < 0) return instance
        val args = Array<Any?>(paramTypes.size) { idx ->
            if (idx == targetIndex) {
                newValue
            } else {
                clazz.getMethod("component${idx + 1}").invoke(instance)
            }
        }
        return copyMethod.invoke(instance, *args) as T
    }

    fun planChunks(
        shape: List<LatLon>,
        maxChunkMeters: Double = MAX_CHUNK_METERS,
        overlapMeters: Double = OVERLAP_METERS
    ): List<TraceChunk> {
        if (shape.size < 2) return emptyList()
        val lastIdx = shape.lastIndex
        val cumDist = DoubleArray(shape.size)
        for (i in 1 until shape.size) {
            cumDist[i] = cumDist[i - 1] + OfflinePlaceSearchEngine.haversineMeters(
                shape[i - 1].lat, shape[i - 1].lon, shape[i].lat, shape[i].lon
            )
        }
        val totalDist = cumDist[lastIdx]
        if (totalDist <= maxChunkMeters) {
            return listOf(TraceChunk(0, 0, lastIdx, 0, lastIdx))
        }

        val chunks = ArrayList<TraceChunk>()
        var coreStart = 0
        var chunkIndex = 0
        while (coreStart < lastIdx) {
            var coreEnd = coreStart + 1
            while (coreEnd < lastIdx && (cumDist[coreEnd + 1] - cumDist[coreStart]) <= maxChunkMeters) {
                coreEnd++
            }
            val isLast = coreEnd >= lastIdx
            val ownedStart = coreStart
            val ownedEnd = if (isLast) lastIdx else (coreEnd - 1).coerceAtLeast(ownedStart)

            var reqStart = coreStart
            while (reqStart > 0 && (cumDist[coreStart] - cumDist[reqStart - 1]) <= overlapMeters) {
                reqStart--
            }
            var reqEnd = coreEnd
            while (reqEnd < lastIdx && (cumDist[reqEnd + 1] - cumDist[coreEnd]) <= overlapMeters) {
                reqEnd++
            }
            if (reqEnd <= reqStart && reqEnd < lastIdx) reqEnd = reqStart + 1

            chunks.add(TraceChunk(chunkIndex++, reqStart, reqEnd, ownedStart, ownedEnd))
            coreStart = coreEnd
        }
        return chunks
    }

    fun executeChunkedOrSingle(
        route: OfflineRoute,
        travelMode: TravelMode = TravelMode.DRIVE,
        includeExtendedAttributes: Boolean = true,
        maxChunkMeters: Double = MAX_CHUNK_METERS,
        overlapMeters: Double = OVERLAP_METERS,
        executeTraceJson: (requestJson: String) -> String
    ): TraceEnrichmentOutcome {
        if (route.shape.size < 2) {
            return TraceEnrichmentOutcome(route, TraceMatchMethod.NONE, 0, chunkCount = 1)
        }
        val chunks = planChunks(route.shape, maxChunkMeters = maxChunkMeters, overlapMeters = overlapMeters)
        if (chunks.size <= 1) {
            val single = ValhallaTraceFallbackHelper.executeWithFallback(
                route = route,
                travelMode = travelMode,
                includeExtendedAttributes = includeExtendedAttributes,
                executeTraceJson = executeTraceJson
            )
            val summary = "1: ${single.method.code}/${single.status.name}"
            return single.copy(chunkCount = 1, chunkSummary = summary)
        }

        val speedLimits = LinkedHashMap<Int, Int>()
        val laneCounts = LinkedHashMap<Int, Int>()
        val gradeSpans = ArrayList<EdgeGradeSpan>()
        val oneWay = LinkedHashMap<Int, Boolean>()
        val wayIds = LinkedHashMap<Int, Long>()
        val rampStarts = LinkedHashSet<Int>()
        val roadClasses = LinkedHashMap<Int, String>()
        val edgeSpeeds = LinkedHashMap<Int, Double>()
        val unpaved = LinkedHashMap<Int, Boolean>()
        val surfaces = LinkedHashMap<Int, String>()
        val signalNodes = LinkedHashSet<Int>()
        val junctionNodes = LinkedHashSet<Int>()
        val edgeUses = LinkedHashMap<Int, String>()

        val perChunkLabels = ArrayList<String>(chunks.size)
        var totalFailures = 0
        var lastErr: Throwable? = null
        var lastFailReason: String? = null
        var lastFailStatus: TraceEnrichmentStatus = TraceEnrichmentStatus.FAILED
        var usedExtendedAny = false
        val succeededMethods = ArrayList<TraceMatchMethod>()

        for (chunk in chunks) {
            val subShape = route.shape.subList(chunk.requestStart, chunk.requestEnd + 1)
            val chunkRoute = OfflineRoute(
                id = "${route.id}_chunk_${chunk.index}",
                summaryLabel = route.summaryLabel,
                distanceMeters = route.distanceMeters,
                durationSeconds = route.durationSeconds,
                shape = subShape,
                maneuvers = emptyList(),
                travelMode = travelMode
            )
            val outcome = try {
                ValhallaTraceFallbackHelper.executeWithFallback(
                    route = chunkRoute,
                    travelMode = travelMode,
                    includeExtendedAttributes = includeExtendedAttributes,
                    executeTraceJson = executeTraceJson
                )
            } catch (ce: CancellationException) {
                throw ce
            }

            totalFailures += outcome.failureCount
            if (outcome.usedExtendedAttributes) usedExtendedAny = true
            perChunkLabels.add("#${chunk.index + 1}:${outcome.method.code}/${outcome.status.name}")

            if (!outcome.isSuccess) {
                lastErr = outcome.lastError ?: lastErr
                lastFailReason = outcome.failureReason ?: lastFailReason
                lastFailStatus = outcome.status
                continue
            }
            succeededMethods.add(outcome.method)

            val data = outcome.alignedTraceData
            val offset = chunk.requestStart
            val owned = chunk.ownedStart..chunk.ownedEnd
            if (data != null) {
                data.speedLimitsByShapeIndex.forEach { (k, v) -> val o = k + offset; if (o in owned) speedLimits[o] = v }
                data.laneCountsByShapeIndex.forEach { (k, v) -> val o = k + offset; if (o in owned) laneCounts[o] = v }
                data.oneWayByShapeIndex.forEach { (k, v) -> val o = k + offset; if (o in owned) oneWay[o] = v }
                data.wayIdsByShapeIndex.forEach { (k, v) -> val o = k + offset; if (o in owned) wayIds[o] = v }
                data.roadClassByShapeIndex.forEach { (k, v) -> val o = k + offset; if (o in owned) roadClasses[o] = v }
                data.edgeSpeedMpsByShapeIndex.forEach { (k, v) -> val o = k + offset; if (o in owned) edgeSpeeds[o] = v }
                data.unpavedByShapeIndex.forEach { (k, v) -> val o = k + offset; if (o in owned) unpaved[o] = v }
                data.surfaceByShapeIndex.forEach { (k, v) -> val o = k + offset; if (o in owned) surfaces[o] = v }
                data.edgeUseByShapeIndex.forEach { (k, v) -> val o = k + offset; if (o in owned) edgeUses[o] = v }
                data.trafficSignalShapeIndices.forEach { k -> val o = k + offset; if (o in owned) signalNodes.add(o) }
                data.junctionShapeIndices.forEach { k -> val o = k + offset; if (o in owned) junctionNodes.add(o) }
                data.rampStartShapeIndices.forEach { k -> val o = k + offset; if (o in owned) rampStarts.add(o) }
                data.gradeSpans.forEach { span ->
                    val b = span.beginShapeIndex + offset
                    val e = span.endShapeIndex + offset
                    if (b in owned) {
                        gradeSpans.add(span.copy(beginShapeIndex = b, endShapeIndex = e.coerceAtMost(route.shape.lastIndex)))
                    }
                }
            }
        }

        val chunkSummary = "${chunks.size}: ${perChunkLabels.joinToString(", ")}"
        if (succeededMethods.isEmpty()) {
            return TraceEnrichmentOutcome(
                route = route,
                method = TraceMatchMethod.NONE,
                failureCount = totalFailures,
                lastError = lastErr,
                status = lastFailStatus,
                failureReason = lastFailReason,
                usedExtendedAttributes = usedExtendedAny,
                chunkCount = chunks.size,
                chunkSummary = chunkSummary
            )
        }

        val mergedData = ValhallaResponseParser.TraceAttributesData(
            speedLimitsByShapeIndex = speedLimits,
            laneCountsByShapeIndex = laneCounts,
            gradeSpans = gradeSpans,
            oneWayByShapeIndex = oneWay,
            wayIdsByShapeIndex = wayIds,
            rampStartShapeIndices = rampStarts,
            roadClassByShapeIndex = roadClasses,
            edgeSpeedMpsByShapeIndex = edgeSpeeds,
            unpavedByShapeIndex = unpaved,
            surfaceByShapeIndex = surfaces,
            trafficSignalShapeIndices = signalNodes,
            junctionShapeIndices = junctionNodes,
            edgeUseByShapeIndex = edgeUses
        )
        val (enrichedRoute, hadApplicable) = ValhallaTraceAttributesParser.applyTraceDataToRoute(route, mergedData)
        val overallMethod = when {
            succeededMethods.all { it == TraceMatchMethod.EDGE_WALK } -> TraceMatchMethod.EDGE_WALK
            succeededMethods.any { it == TraceMatchMethod.MAP_SNAP } -> TraceMatchMethod.MAP_SNAP
            else -> TraceMatchMethod.EDGE_WALK
        }
        val overallStatus = if (hadApplicable) {
            TraceEnrichmentStatus.ENRICHED_OK
        } else {
            TraceEnrichmentStatus.VALID_NO_APPLICABLE_ATTRIBUTES
        }
        return TraceEnrichmentOutcome(
            route = enrichedRoute,
            method = overallMethod,
            failureCount = totalFailures,
            lastError = if (overallStatus == TraceEnrichmentStatus.ENRICHED_OK) null else lastErr,
            status = overallStatus,
            failureReason = if (succeededMethods.size < chunks.size) lastFailReason else null,
            usedExtendedAttributes = usedExtendedAny,
            alignedTraceData = mergedData,
            chunkCount = chunks.size,
            chunkSummary = chunkSummary
        )
    }
}

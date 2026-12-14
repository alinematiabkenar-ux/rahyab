package com.example.navigation

import com.example.data.search.OfflinePlaceSearchEngine
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot

/**
 * A3: Bidirectional, monotonic, direction-aware geometry alignment between Valhalla
 * `trace_attributes` geometries (deduplicated `edge_walk` or resampled `map_snap`) and the
 * original [OfflineRoute.shape].
 */
object TraceGeometryAligner {

    const val DEFAULT_DUPLICATE_EPSILON_DEG = 1e-7
    const val DEFAULT_MAX_SNAP_DISTANCE_METERS = 35.0
    const val DEFAULT_MAX_BEARING_DIFF_DEG = 55.0
    private const val MIN_BEARING_SEGMENT_METERS = 4.0
    private const val MIN_COVERAGE_RATIO = 0.75

    data class DeduplicatedShape(
        val cleanedShape: List<LatLon>,
        val originalIndicesPerCleaned: List<IntArray>,
        val originalToCleaned: IntArray
    )

    data class ParsedTraceEdge(
        val beginShapeIndex: Int,
        val endShapeIndex: Int,
        val speedLimitMph: Int? = null,
        val edgeSpeedMps: Double? = null,
        val laneCount: Int? = null,
        val wayId: Long? = null,
        val isOneWay: Boolean? = null,
        val edgeUse: String? = null,
        val isRampStart: Boolean = false,
        val roadClass: String? = null,
        val surface: String? = null,
        val isUnpaved: Boolean? = null,
        val hasTrafficSignalAtEnd: Boolean = false,
        val hasJunctionAtEnd: Boolean = false,
        val maxUpwardGrade: Double? = null,
        val maxDownwardGrade: Double? = null,
        val weightedGrade: Double? = null
    )

    sealed class AlignmentResult {
        data class Aligned(
            val sourceIdxToOriginalIndices: List<IntArray>,
            val maxErrorMeters: Double
        ) : AlignmentResult()

        data class Failed(val reason: String) : AlignmentResult()
    }

    /**
     * Removes consecutive duplicate vertices while recording the exact 1-to-many mapping from
     * each deduplicated vertex index back to all original vertex indices it represents.
     */
    fun dedupeWithMapping(
        shape: List<LatLon>,
        epsilonDeg: Double = DEFAULT_DUPLICATE_EPSILON_DEG
    ): DeduplicatedShape {
        if (shape.isEmpty()) {
            return DeduplicatedShape(emptyList(), emptyList(), IntArray(0))
        }
        val cleaned = ArrayList<LatLon>(shape.size)
        val groups = ArrayList<MutableList<Int>>(shape.size)
        val origToCleaned = IntArray(shape.size)

        for (origIdx in shape.indices) {
            val pt = shape[origIdx]
            val prev = cleaned.lastOrNull()
            val isDuplicate = prev != null &&
                abs(pt.lat - prev.lat) <= epsilonDeg &&
                abs(pt.lon - prev.lon) <= epsilonDeg
            if (isDuplicate) {
                val cleanedIdx = cleaned.lastIndex
                groups[cleanedIdx].add(origIdx)
                origToCleaned[origIdx] = cleanedIdx
            } else {
                val cleanedIdx = cleaned.size
                cleaned.add(pt)
                groups.add(mutableListOf(origIdx))
                origToCleaned[origIdx] = cleanedIdx
            }
        }
        return DeduplicatedShape(
            cleanedShape = cleaned,
            originalIndicesPerCleaned = groups.map { it.toIntArray() },
            originalToCleaned = origToCleaned
        )
    }

    /**
     * Aligns a `map_snap` returned geometry onto [originalShape] using monotonic route progression,
     * lateral distance limits, and travel-direction bearing checks.
     *
     * Rejects parallel streets (> [maxSnapDistMeters]), opposite carriageways (> [maxBearingDiffDeg]),
     * non-monotonic jumps/loops onto the wrong pass, and insufficient route coverage.
     */
    fun alignMatchedShapeToOriginal(
        originalShape: List<LatLon>,
        matchedShape: List<LatLon>,
        maxSnapDistMeters: Double = DEFAULT_MAX_SNAP_DISTANCE_METERS,
        maxBearingDiffDeg: Double = DEFAULT_MAX_BEARING_DIFF_DEG
    ): AlignmentResult {
        if (originalShape.size < 2 || matchedShape.size < 2) {
            return AlignmentResult.Failed("Shape too short for alignment (orig=${originalShape.size}, matched=${matchedShape.size})")
        }
        val dedupedOrig = dedupeWithMapping(originalShape)
        val orig = dedupedOrig.cleanedShape
        if (orig.size < 2) {
            return AlignmentResult.Failed("Original shape has fewer than 2 unique vertices")
        }

        val origCumDist = computeCumulativeMeters(orig)
        val matchedCumDist = computeCumulativeMeters(matchedShape)
        val totalOrigMeters = origCumDist.last()
        val totalMatchedMeters = matchedCumDist.last()
        if (totalOrigMeters < 1.0 || totalMatchedMeters < 1.0) {
            return AlignmentResult.Failed("Degenerate zero-length geometry")
        }

        // Reject grossly mismatched total matched corridor length (e.g., partial or detached snap)
        val lengthRatio = totalMatchedMeters / totalOrigMeters
        if (lengthRatio < 0.55 || lengthRatio > 1.65) {
            return AlignmentResult.Failed(
                "Matched length ratio out of bounds (${"%.2f".format(lengthRatio)})"
            )
        }

        // Precompute local forward bearings along both shapes
        val origBearings = computeVertexBearings(orig)
        val matchedBearings = computeVertexBearings(matchedShape)

        val alignedGroups = ArrayList<IntArray>(matchedShape.size)
        var cursor = 0
        var alignedCount = 0
        var maxErrMeters = 0.0
        var bearingViolations = 0
        var directionCheckedCount = 0

        for (j in matchedShape.indices) {
            val mPt = matchedShape[j]
            val mProgress = matchedCumDist[j]
            // Allow bounded forward search window along original route so loops stay on the right pass
            val maxLookaheadMeters = maxOf(250.0, totalOrigMeters * 0.25)
            val baseCum = origCumDist[cursor]

            var bestIdx = -1
            var bestScore = Double.POSITIVE_INFINITY
            var bestDist = Double.POSITIVE_INFINITY
            var bestBearingDelta = 0.0

            var k = cursor
            while (k < orig.size) {
                if (k > cursor + 2 && (origCumDist[k] - baseCum) > maxLookaheadMeters) break
                val dist = distanceMetersToOriginalVertexOrSegment(mPt, orig, k)
                val bOrig = origBearings[k]
                val bMatched = matchedBearings[j]
                val bDelta = if (bOrig != null && bMatched != null) {
                    angularDifferenceDeg(bOrig, bMatched)
                } else {
                    0.0
                }
                val progressPenalty = abs(origCumDist[k] - mProgress) * 0.02
                val score = dist + progressPenalty + (if (bDelta > maxBearingDiffDeg) 1_000.0 else bDelta * 0.05)
                if (score < bestScore) {
                    bestScore = score
                    bestIdx = k
                    bestDist = dist
                    bestBearingDelta = bDelta
                }
                k++
            }

            if (bestIdx < 0 || bestDist > maxSnapDistMeters) {
                return AlignmentResult.Failed(
                    "Matched vertex $j exceeded lateral snap limit (${"%.1f".format(bestDist)}m > ${maxSnapDistMeters}m)"
                )
            }
            if (origBearings[bestIdx] != null && matchedBearings[j] != null) {
                directionCheckedCount++
                if (bestBearingDelta > maxBearingDiffDeg) {
                    bearingViolations++
                }
            }

            cursor = bestIdx
            alignedCount++
            if (bestDist > maxErrMeters) maxErrMeters = bestDist
            alignedGroups.add(dedupedOrig.originalIndicesPerCleaned[bestIdx])
        }

        if (directionCheckedCount > 0 && bearingViolations * 3 > directionCheckedCount) {
            return AlignmentResult.Failed(
                "Opposite or misaligned carriageway detected ($bearingViolations/$directionCheckedCount bearing violations)"
            )
        }
        val coverage = alignedCount.toDouble() / matchedShape.size.toDouble()
        if (coverage < MIN_COVERAGE_RATIO) {
            return AlignmentResult.Failed("Insufficient alignment coverage (${"%.2f".format(coverage)})")
        }
        // Verify matched end reaches near the end of the original route (prevents truncated snaps)
        val endDistMeters = OfflinePlaceSearchEngine.haversineMeters(
            matchedShape.last().lat, matchedShape.last().lon,
            orig.last().lat, orig.last().lon
        )
        if (endDistMeters > maxSnapDistMeters * 1.5) {
            return AlignmentResult.Failed("Matched end diverged from route end (${"%.1f".format(endDistMeters)}m)")
        }

        return AlignmentResult.Aligned(
            sourceIdxToOriginalIndices = alignedGroups,
            maxErrorMeters = maxErrMeters
        )
    }

    /**
     * Projects parsed trace edges (indexed in [sourceIdxToOriginalIndices]'s coordinate space)
     * directly onto the original route's exact shape indices, preserving duplicate-vertex coverage,
     * maneuver/ramp start indices, traffic signals, junctions, and grade spans.
     */
    fun buildAlignedTraceData(
        edges: List<ParsedTraceEdge>,
        sourceIdxToOriginalIndices: List<IntArray>,
        originalShapeSize: Int
    ): ValhallaResponseParser.TraceAttributesData {
        if (edges.isEmpty() || sourceIdxToOriginalIndices.isEmpty() || originalShapeSize <= 0) {
            return ValhallaResponseParser.TraceAttributesData(emptyMap(), emptyMap(), emptyList())
        }
        val speedLimits = mutableMapOf<Int, Int>()
        val laneCounts = mutableMapOf<Int, Int>()
        val wayIds = mutableMapOf<Int, Long>()
        val oneWayMap = mutableMapOf<Int, Boolean>()
        val rampStarts = mutableSetOf<Int>()
        val roadClasses = mutableMapOf<Int, String>()
        val edgeSpeedsMps = mutableMapOf<Int, Double>()
        val unpavedMap = mutableMapOf<Int, Boolean>()
        val surfaceMap = mutableMapOf<Int, String>()
        val signalNodes = mutableSetOf<Int>()
        val junctionNodes = mutableSetOf<Int>()
        val edgeUses = mutableMapOf<Int, String>()
        val gradeSpans = mutableListOf<EdgeGradeSpan>()

        val sourceLast = sourceIdxToOriginalIndices.lastIndex
        val origLast = originalShapeSize - 1

        for (edge in edges) {
            if (edge.beginShapeIndex < 0 ||
                edge.endShapeIndex < edge.beginShapeIndex ||
                edge.endShapeIndex > sourceLast
            ) {
                continue
            }
            val beginGroup = sourceIdxToOriginalIndices[edge.beginShapeIndex]
            val endGroup = sourceIdxToOriginalIndices[edge.endShapeIndex]
            if (beginGroup.isEmpty() || endGroup.isEmpty()) continue

            val origBegin = beginGroup.first().coerceIn(0, origLast)
            val origEndNode = endGroup.first().coerceIn(origBegin, origLast)
            val origEndInclusive = endGroup.last().coerceIn(origBegin, origLast)

            val ownedEnd = when {
                edge.endShapeIndex == sourceLast -> origEndInclusive
                origEndNode > origBegin -> origEndNode - 1
                else -> origEndInclusive
            }.coerceIn(origBegin, origLast)

            edge.speedLimitMph?.let { v -> for (i in origBegin..ownedEnd) speedLimits[i] = v }
            edge.edgeSpeedMps?.let { v -> for (i in origBegin..ownedEnd) edgeSpeedsMps[i] = v }
            edge.laneCount?.let { v -> for (i in origBegin..ownedEnd) laneCounts[i] = v }
            edge.wayId?.let { v -> for (i in origBegin..ownedEnd) wayIds[i] = v }
            edge.isOneWay?.let { v -> for (i in origBegin..ownedEnd) oneWayMap[i] = v }
            edge.edgeUse?.let { v -> for (i in origBegin..ownedEnd) edgeUses[i] = v }
            if (edge.isRampStart) rampStarts.add(origBegin)
            edge.roadClass?.let { v -> for (i in origBegin..ownedEnd) roadClasses[i] = v }
            edge.surface?.let { v -> for (i in origBegin..ownedEnd) surfaceMap[i] = v }
            edge.isUnpaved?.let { v -> for (i in origBegin..ownedEnd) unpavedMap[i] = v }

            if (edge.hasTrafficSignalAtEnd) signalNodes.add(origEndNode)
            if (edge.hasJunctionAtEnd) junctionNodes.add(origEndNode)

            val gradeEnd = if (edge.endShapeIndex == sourceLast) origEndInclusive else origEndNode
            if (gradeEnd > origBegin &&
                (edge.maxUpwardGrade != null || edge.maxDownwardGrade != null || edge.weightedGrade != null)
            ) {
                gradeSpans.add(
                    EdgeGradeSpan(
                        beginShapeIndex = origBegin,
                        endShapeIndex = gradeEnd,
                        maxUpwardGrade = edge.maxUpwardGrade,
                        maxDownwardGrade = edge.maxDownwardGrade,
                        weightedGrade = edge.weightedGrade
                    )
                )
            }
        }

        return ValhallaResponseParser.TraceAttributesData(
            speedLimitsByShapeIndex = speedLimits,
            laneCountsByShapeIndex = laneCounts,
            gradeSpans = gradeSpans,
            oneWayByShapeIndex = oneWayMap,
            wayIdsByShapeIndex = wayIds,
            rampStartShapeIndices = rampStarts,
            roadClassByShapeIndex = roadClasses,
            edgeSpeedMpsByShapeIndex = edgeSpeedsMps,
            unpavedByShapeIndex = unpavedMap,
            surfaceByShapeIndex = surfaceMap,
            trafficSignalShapeIndices = signalNodes,
            junctionShapeIndices = junctionNodes,
            edgeUseByShapeIndex = edgeUses
        )
    }

    private fun computeCumulativeMeters(points: List<LatLon>): DoubleArray {
        val out = DoubleArray(points.size)
        for (i in 1 until points.size) {
            out[i] = out[i - 1] + OfflinePlaceSearchEngine.haversineMeters(
                points[i - 1].lat, points[i - 1].lon, points[i].lat, points[i].lon
            )
        }
        return out
    }

    private fun computeVertexBearings(points: List<LatLon>): Array<Double?> {
        val out = arrayOfNulls<Double>(points.size)
        for (i in points.indices) {
            val a = if (i < points.lastIndex) points[i] else points[i - 1]
            val b = if (i < points.lastIndex) points[i + 1] else points[i]
            val d = OfflinePlaceSearchEngine.haversineMeters(a.lat, a.lon, b.lat, b.lon)
            if (d >= MIN_BEARING_SEGMENT_METERS) {
                out[i] = ValhallaResponseParser.bearingDegrees(a, b)
            }
        }
        return out
    }

    private fun distanceMetersToOriginalVertexOrSegment(
        pt: LatLon,
        orig: List<LatLon>,
        idx: Int
    ): Double {
        var best = OfflinePlaceSearchEngine.haversineMeters(pt.lat, pt.lon, orig[idx].lat, orig[idx].lon)
        if (idx > 0) {
            best = minOf(best, pointToSegmentMeters(pt, orig[idx - 1], orig[idx]))
        }
        if (idx < orig.lastIndex) {
            best = minOf(best, pointToSegmentMeters(pt, orig[idx], orig[idx + 1]))
        }
        return best
    }

    private fun pointToSegmentMeters(p: LatLon, a: LatLon, b: LatLon): Double {
        val cosLat = cos(Math.toRadians((a.lat + b.lat) * 0.5)).coerceAtLeast(0.1)
        val ax = a.lon * cosLat * 111_320.0
        val ay = a.lat * 110_574.0
        val bx = b.lon * cosLat * 111_320.0
        val by = b.lat * 110_574.0
        val px = p.lon * cosLat * 111_320.0
        val py = p.lat * 110_574.0
        val dx = bx - ax
        val dy = by - ay
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-6) return hypot(px - ax, py - ay)
        val t = (((px - ax) * dx + (py - ay) * dy) / lenSq).coerceIn(0.0, 1.0)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }

    private fun angularDifferenceDeg(a: Double, b: Double): Double {
        var diff = abs(a - b) % 360.0
        if (diff > 180.0) diff = 360.0 - diff
        return diff
    }
}

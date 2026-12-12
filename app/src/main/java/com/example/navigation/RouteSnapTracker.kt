package com.example.navigation

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * G6: Accuracy-aware stateful map matcher with forward-progress memory.
 *
 * - Searches a bounded forward-progress window:
 *   `[lastProgress - max(30, 2 * accuracy), lastProgress + v * dt * 2 + 150]`
 *   mapped via `route.geoIndex.segmentRangeForProgressWindow`.
 * - Falls back to a whole-route search ONLY after 3 consecutive poor window fixes
 *   (`distanceMeters > max(30, 2.5 * accuracy)`) or on the first fix / after reroute.
 * - Tie-breaker: among candidates within 5 m of the best score, selects the one closest to
 *   the previous route progress so out-and-back streets and loops never jump legs.
 */
class RouteSnapTracker {

    private var trackedRouteId: String? = null
    private var hasSnappedOnce: Boolean = false
    private var lastProgressMeters: Double = 0.0
    private var lastGoodEventTimeMs: Long = 0L
    private var consecutivePoorWindowFixes: Int = 0

    val currentProgressMeters: Double get() = lastProgressMeters
    val poorWindowFixStreak: Int get() = consecutivePoorWindowFixes

    fun reset() {
        trackedRouteId = null
        hasSnappedOnce = false
        lastProgressMeters = 0.0
        lastGoodEventTimeMs = 0L
        consecutivePoorWindowFixes = 0
    }

    fun snap(
        route: OfflineRoute,
        fix: GpsFix,
        speedMps: Float = fix.speedMps,
        nowMs: Long = System.currentTimeMillis()
    ): NavigationSessionController.SnapProjection {
        val shape = route.shape
        if (shape.isEmpty()) {
            return NavigationSessionController.SnapProjection(
                point = LatLon(fix.lat, fix.lon),
                segmentIndex = 0,
                distanceMeters = 0.0,
                roadBearing = fix.bearing
            )
        }
        if (shape.size == 1) {
            val pt = shape[0]
            return NavigationSessionController.SnapProjection(
                point = pt,
                segmentIndex = 0,
                distanceMeters = GeoMath.haversineMeters(fix.lat, fix.lon, pt.lat, pt.lon),
                roadBearing = fix.bearing
            )
        }

        if (trackedRouteId != route.id) {
            reset()
            trackedRouteId = route.id
        }

        val geoIndex = route.geoIndex
        val eventTimeMs = if (fix.timestampMs > 0L) fix.timestampMs else nowMs
        val accuracy = fix.accuracyMeters.takeIf { it.isFinite() && it > 0f }?.toDouble()
            ?: DEFAULT_ACCURACY_METERS
        val effectiveSpeed = maxOf(speedMps, fix.speedMps, 0f)
        val useHeading = effectiveSpeed >= HEADING_MATCH_MIN_SPEED_MPS &&
            fix.bearing.isFinite() &&
            (fix.hasBearing || fix.provider == "simulation")
        val validDistThreshold = max(BASE_VALID_DIST_METERS, 2.0 * accuracy)

        // First fix on this route (or right after reroute): search full route
        if (!hasSnappedOnce) {
            val initial = searchRange(
                geoIndex = geoIndex,
                fix = fix,
                startSeg = 0,
                endSegInclusive = shape.lastIndex - 1,
                useHeading = useHeading,
                validDistThreshold = validDistThreshold,
                preferredProgressMeters = null
            )
            hasSnappedOnce = true
            lastProgressMeters = geoIndex.progressMeters(initial.segmentIndex, initial.point)
            lastGoodEventTimeMs = eventTimeMs
            consecutivePoorWindowFixes = 0
            return initial
        }

        // Subsequent fixes: search forward-progress window
        val dtSec = ((eventTimeMs - lastGoodEventTimeMs) / 1000.0).coerceIn(0.0, MAX_WINDOW_DT_SECONDS)
        val backMargin = max(WINDOW_BACK_MIN_METERS, 2.0 * accuracy)
        val forwardMargin = effectiveSpeed.toDouble() * dtSec * 2.0 + WINDOW_FORWARD_BASE_METERS
        val winMin = (lastProgressMeters - backMargin).coerceAtLeast(0.0)
        val winMax = (lastProgressMeters + forwardMargin).coerceAtMost(geoIndex.totalDistanceMeters)
        val segRange = geoIndex.segmentRangeForProgressWindow(winMin, winMax)

        val windowSnap = searchRange(
            geoIndex = geoIndex,
            fix = fix,
            startSeg = segRange.first,
            endSegInclusive = segRange.last,
            useHeading = useHeading,
            validDistThreshold = validDistThreshold,
            preferredProgressMeters = lastProgressMeters
        )

        val poorThreshold = max(POOR_FIX_MIN_METERS, POOR_FIX_ACCURACY_MULTIPLIER * accuracy)
        if (windowSnap.distanceMeters <= poorThreshold) {
            consecutivePoorWindowFixes = 0
            lastProgressMeters = geoIndex.progressMeters(windowSnap.segmentIndex, windowSnap.point)
            lastGoodEventTimeMs = eventTimeMs
            return windowSnap
        }

        // Forward on-route GPS gap/jump recovery: when a fix lands far beyond the forward progress
        // window (> 100 m from window edge) yet sits directly on the route centerline ahead with
        // compatible heading, recover immediately instead of clamping to a stale window boundary.
        if (windowSnap.distanceMeters > FORWARD_GAP_RECOVERY_MIN_WINDOW_DIST_M &&
            segRange.last < shape.lastIndex - 1
        ) {
            val forwardSnap = searchRange(
                geoIndex = geoIndex,
                fix = fix,
                startSeg = segRange.last + 1,
                endSegInclusive = shape.lastIndex - 1,
                useHeading = useHeading,
                validDistThreshold = validDistThreshold,
                preferredProgressMeters = null
            )
            val forwardProgress = geoIndex.progressMeters(forwardSnap.segmentIndex, forwardSnap.point)
            val headingAligned = !useHeading ||
                GeoMath.angleDiffDegrees(fix.bearing.toDouble(), forwardSnap.roadBearing.toDouble()) <=
                FORWARD_GAP_RECOVERY_MAX_HEADING_DIFF_DEG
            if (forwardSnap.distanceMeters <= minOf(FORWARD_GAP_RECOVERY_MAX_ON_ROUTE_DIST_M, validDistThreshold) &&
                forwardProgress > lastProgressMeters + FORWARD_GAP_RECOVERY_MIN_WINDOW_DIST_M &&
                headingAligned
            ) {
                consecutivePoorWindowFixes = 0
                lastProgressMeters = forwardProgress
                lastGoodEventTimeMs = eventTimeMs
                return forwardSnap
            }
        }

        // Poor window fix: only fall back to whole-route after 3 consecutive poor fixes
        consecutivePoorWindowFixes++
        if (consecutivePoorWindowFixes < WHOLE_ROUTE_FALLBACK_CONSECUTIVE_FIXES) {
            return windowSnap
        }

        val fullSnap = searchRange(
            geoIndex = geoIndex,
            fix = fix,
            startSeg = 0,
            endSegInclusive = shape.lastIndex - 1,
            useHeading = useHeading,
            validDistThreshold = validDistThreshold,
            preferredProgressMeters = lastProgressMeters
        )
        val chosen = if (fullSnap.distanceMeters + 1.0 < windowSnap.distanceMeters) fullSnap else windowSnap
        if (chosen.distanceMeters <= poorThreshold || chosen === fullSnap) {
            lastProgressMeters = geoIndex.progressMeters(chosen.segmentIndex, chosen.point)
            lastGoodEventTimeMs = eventTimeMs
        }
        consecutivePoorWindowFixes = 0
        return chosen
    }

    private fun searchRange(
        geoIndex: RouteGeoIndex,
        fix: GpsFix,
        startSeg: Int,
        endSegInclusive: Int,
        useHeading: Boolean,
        validDistThreshold: Double,
        preferredProgressMeters: Double?
    ): NavigationSessionController.SnapProjection {
        val shape = geoIndex.shape
        val lo = startSeg.coerceIn(0, (shape.lastIndex - 1).coerceAtLeast(0))
        val hi = endSegInclusive.coerceIn(lo, (shape.lastIndex - 1).coerceAtLeast(0))

        // Pass 1: find best candidate in heading-valid tier (if heading is reliable) and overall tier
        var hasHeadingValid = false
        var bestValidScore = Double.MAX_VALUE
        var bestValidIdx = lo
        var bestValidPoint = shape[lo]
        var bestValidDist = Double.MAX_VALUE
        var bestValidBearing = fix.bearing
        var bestValidT = 0.0

        var bestOverallScore = Double.MAX_VALUE
        var bestOverallIdx = lo
        var bestOverallPoint = shape[lo]
        var bestOverallDist = Double.MAX_VALUE
        var bestOverallBearing = fix.bearing
        var bestOverallT = 0.0

        for (i in lo..hi) {
            val a = shape[i]
            val b = shape[i + 1]
            val proj = projectOntoSegment(fix.lat, fix.lon, a, b)
            val segBearing = GeoMath.initialBearingDegrees(a, b)
            val score = if (useHeading) {
                val bearingDiff = GeoMath.angleDiffDegrees(fix.bearing.toDouble(), segBearing)
                val s = proj.distMeters + HEADING_PENALTY_METERS_PER_DEG * bearingDiff
                if (bearingDiff <= HEADING_MAX_DIFF_DEGREES && proj.distMeters <= validDistThreshold) {
                    hasHeadingValid = true
                    val isBetterValid = s < bestValidScore - 0.01 ||
                        (abs(s - bestValidScore) <= 0.01 && bestValidT >= 0.999 && proj.t < 0.999)
                    if (isBetterValid) {
                        bestValidScore = s
                        bestValidIdx = i
                        bestValidPoint = proj.point
                        bestValidDist = proj.distMeters
                        bestValidBearing = segBearing.toFloat()
                        bestValidT = proj.t
                    }
                }
                s
            } else {
                proj.distMeters
            }
            val isBetterAll = score < bestOverallScore - 0.01 ||
                (abs(score - bestOverallScore) <= 0.01 && bestOverallT >= 0.999 && proj.t < 0.999)
            if (isBetterAll) {
                bestOverallScore = score
                bestOverallIdx = i
                bestOverallPoint = proj.point
                bestOverallDist = proj.distMeters
                bestOverallBearing = segBearing.toFloat()
                bestOverallT = proj.t
            }
        }

        val useValidTier = useHeading && hasHeadingValid
        var bestTierScore = if (useValidTier) bestValidScore else bestOverallScore
        var bestIdx = if (useValidTier) bestValidIdx else bestOverallIdx
        var bestPoint = if (useValidTier) bestValidPoint else bestOverallPoint
        var bestDist = if (useValidTier) bestValidDist else bestOverallDist
        var bestBearing = if (useValidTier) bestValidBearing else bestOverallBearing
        var bestT = if (useValidTier) bestValidT else bestOverallT

        // Boundary vertex continuity: if the match sits at the exact end (t >= 0.999) of the window's
        // final segment hi, inspect the immediately adjacent outgoing segment hi + 1 so speed limits
        // and road attributes transition cleanly at segment boundaries.
        if (bestIdx == hi && bestT >= 0.999 && hi < shape.lastIndex - 1) {
            val nextIdx = hi + 1
            val nextProj = projectOntoSegment(fix.lat, fix.lon, shape[nextIdx], shape[nextIdx + 1])
            val nextBearing = GeoMath.initialBearingDegrees(shape[nextIdx], shape[nextIdx + 1])
            val nextHeadingOk = !useHeading ||
                GeoMath.angleDiffDegrees(fix.bearing.toDouble(), nextBearing) <= HEADING_MAX_DIFF_DEGREES
            if (nextProj.t < 0.999 && nextProj.distMeters <= bestDist + 0.05 && nextHeadingOk) {
                val nextScore = if (useHeading) {
                    nextProj.distMeters + HEADING_PENALTY_METERS_PER_DEG *
                        GeoMath.angleDiffDegrees(fix.bearing.toDouble(), nextBearing)
                } else {
                    nextProj.distMeters
                }
                if (nextScore <= bestTierScore + 0.05) {
                    bestTierScore = nextScore
                    bestIdx = nextIdx
                    bestPoint = nextProj.point
                    bestDist = nextProj.distMeters
                    bestBearing = nextBearing.toFloat()
                    bestT = nextProj.t
                }
            }
        }

        if (preferredProgressMeters == null) {
            return NavigationSessionController.SnapProjection(
                point = bestPoint,
                segmentIndex = bestIdx,
                distanceMeters = bestDist,
                roadBearing = bestBearing
            )
        }

        // Pass 2: 5 m tie-breaker across distinct route branches (> 25 m apart in progress, e.g.
        // out-and-back or crossing loop) so normal forward steps on contiguous segments never stick.
        val baseSegLen = geoIndex.cumulativeDistanceMeters[bestIdx + 1] - geoIndex.cumulativeDistanceMeters[bestIdx]
        val baseProgress = geoIndex.cumulativeDistanceMeters[bestIdx] + baseSegLen * bestT
        var bestProgressDelta = abs(baseProgress - preferredProgressMeters)
        var bestTieScore = bestTierScore
        val tieLimit = bestTierScore + TIE_BREAKER_SCORE_METERS

        for (i in lo..hi) {
            val a = shape[i]
            val b = shape[i + 1]
            val proj = projectOntoSegment(fix.lat, fix.lon, a, b)
            val segBearing = GeoMath.initialBearingDegrees(a, b)
            val score = if (useHeading) {
                val bearingDiff = GeoMath.angleDiffDegrees(fix.bearing.toDouble(), segBearing)
                if (useValidTier && (bearingDiff > HEADING_MAX_DIFF_DEGREES || proj.distMeters > validDistThreshold)) {
                    continue
                }
                proj.distMeters + HEADING_PENALTY_METERS_PER_DEG * bearingDiff
            } else {
                proj.distMeters
            }
            if (score > tieLimit) continue
            val segLen = geoIndex.cumulativeDistanceMeters[i + 1] - geoIndex.cumulativeDistanceMeters[i]
            val progress = geoIndex.cumulativeDistanceMeters[i] + segLen * proj.t
            if (abs(progress - baseProgress) <= BRANCH_SEPARATION_METERS) continue
            val progressDelta = abs(progress - preferredProgressMeters)
            val isBetterBranch = progressDelta < bestProgressDelta - 10.0 ||
                (abs(progressDelta - bestProgressDelta) <= 10.0 && score < bestTieScore - 0.01)
            if (isBetterBranch) {
                bestProgressDelta = progressDelta
                bestTieScore = score
                bestPoint = proj.point
                bestIdx = i
                bestDist = proj.distMeters
                bestBearing = segBearing.toFloat()
            }
        }

        return NavigationSessionController.SnapProjection(
            point = bestPoint,
            segmentIndex = bestIdx,
            distanceMeters = bestDist,
            roadBearing = bestBearing
        )
    }

    private data class SegmentProj(
        val point: LatLon,
        val distMeters: Double,
        val t: Double
    )

    private fun projectOntoSegment(lat: Double, lon: Double, a: LatLon, b: LatLon): SegmentProj {
        val localB = GeoMath.toLocalEastNorth(a, b)
        val localP = GeoMath.toLocalEastNorth(a, LatLon(lat, lon))
        val lenSq = localB.eastMeters * localB.eastMeters + localB.northMeters * localB.northMeters
        val t = if (lenSq > 1e-9) {
            ((localP.eastMeters * localB.eastMeters + localP.northMeters * localB.northMeters) / lenSq)
                .coerceIn(0.0, 1.0)
        } else {
            0.0
        }
        val dx = localP.eastMeters - t * localB.eastMeters
        val dy = localP.northMeters - t * localB.northMeters
        val dist = sqrt(dx * dx + dy * dy)
        val projPoint = LatLon(a.lat + t * (b.lat - a.lat), a.lon + t * (b.lon - a.lon))
        return SegmentProj(point = projPoint, distMeters = dist, t = t)
    }

    companion object {
        const val DEFAULT_ACCURACY_METERS = 10.0
        const val WINDOW_BACK_MIN_METERS = 30.0
        const val WINDOW_FORWARD_BASE_METERS = 150.0
        const val MAX_WINDOW_DT_SECONDS = 300.0
        const val POOR_FIX_MIN_METERS = 30.0
        const val POOR_FIX_ACCURACY_MULTIPLIER = 2.5
        const val WHOLE_ROUTE_FALLBACK_CONSECUTIVE_FIXES = 3
        const val TIE_BREAKER_SCORE_METERS = 5.0
        private const val BRANCH_SEPARATION_METERS = 25.0
        private const val HEADING_MATCH_MIN_SPEED_MPS = 3.0f
        private const val HEADING_PENALTY_METERS_PER_DEG = 0.4
        private const val HEADING_MAX_DIFF_DEGREES = 75.0
        private const val BASE_VALID_DIST_METERS = 30.0
        private const val FORWARD_GAP_RECOVERY_MIN_WINDOW_DIST_M = 100.0
        private const val FORWARD_GAP_RECOVERY_MAX_ON_ROUTE_DIST_M = 15.0
        private const val FORWARD_GAP_RECOVERY_MAX_HEADING_DIFF_DEG = 50.0
    }
}

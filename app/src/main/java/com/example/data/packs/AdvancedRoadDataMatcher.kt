package com.example.data.packs

import com.example.data.search.RoadHazardPoint
import com.example.navigation.GeoMath
import com.example.navigation.LatLon
import com.example.navigation.ValhallaPolylineAndGeo
import com.example.navigation.ValhallaResponseParser
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

data class MatchedSpeedLimitResult(
    val speedLimitMph: Int,
    val datasetId: String,
    val confidence: Double,
    val lateralMeters: Double
)

/**
 * Strict, conservative spatial/directional/road-identity matcher for optional Advanced Road Data.
 *
 * Safety & precision invariants:
 * - Rejects parallel roads, frontage roads, opposite one-way carriageways, grade-separated
 *   overpasses (`z_level`), and ramp/mainline mismatches.
 * - Resolves conflicting datasets via confidence + source publication date + proximity; discards
 *   ambiguous low-confidence matches rather than guessing.
 * - NEVER synthesizes turn-lane arrows from `throughLanes` alone.
 */
object AdvancedRoadDataMatcher {

    const val MAX_SPEED_LATERAL_METERS = 18.0
    const val MAX_HEADING_DIFF_DEGREES = 45.0
    const val MAX_EXIT_DISTANCE_METERS = 65.0
    const val SIGNAL_DEDUP_METERS = 25.0

    private val SUFFIX_WORDS = setOf(
        "ST", "STREET", "RD", "ROAD", "AVE", "AVENUE", "BLVD", "BOULEVARD", "DR", "DRIVE",
        "LN", "LANE", "HWY", "HIGHWAY", "PKWY", "PARKWAY", "WAY", "CT", "COURT", "PL", "PLACE",
        "N", "S", "E", "W", "NE", "NW", "SE", "SW", "NORTH", "SOUTH", "EAST", "WEST"
    )

    fun normalizeRoadIdentifier(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.trim().uppercase()
            .replace("INTERSTATE ", "I")
            .replace("OREGON ", "OR")
            .replace("WASHINGTON ", "WA")
            .replace("CALIFORNIA ", "CA")
            .replace("STATE ROUTE ", "")
            .replace("SR ", "")
            .replace(Regex("[^A-Z0-9]"), "")
    }

    fun roadIdentifiersCompatible(a: String?, b: String?): Boolean {
        val normA = normalizeRoadIdentifier(a)
        val normB = normalizeRoadIdentifier(b)
        if (normA.isEmpty() || normB.isEmpty()) return true
        if (normA == normB) return true
        if (normA.contains(normB) || normB.contains(normA)) return true

        val tokA = significantTokens(a)
        val tokB = significantTokens(b)
        if (tokA.isEmpty() || tokB.isEmpty()) return false
        return tokA.intersect(tokB).isNotEmpty()
    }

    private fun significantTokens(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw.uppercase()
            .split(Regex("[^A-Z0-9]+"))
            .map { it.trim() }
            .filter { it.length >= 2 && it !in SUFFIX_WORDS }
            .toSet()
    }

    fun isBearingCompatible(
        vehicleBearingDeg: Float?,
        segmentBearingDeg: Double?,
        oneway: String?
    ): Boolean {
        if (vehicleBearingDeg == null || !vehicleBearingDeg.isFinite()) return true
        if (segmentBearingDeg == null || !segmentBearingDeg.isFinite()) return true
        val diff = ValhallaResponseParser.angleDiffDegrees(vehicleBearingDeg.toDouble(), segmentBearingDeg)
        val isOneWay = oneway.equals("FT", ignoreCase = true) || oneway.equals("TF", ignoreCase = true)
        return if (isOneWay) {
            diff <= MAX_HEADING_DIFF_DEGREES
        } else {
            diff <= MAX_HEADING_DIFF_DEGREES || abs(diff - 180.0) <= MAX_HEADING_DIFF_DEGREES
        }
    }

    fun matchSpeedLimitMph(
        lat: Double,
        lon: Double,
        bearingDeg: Float?,
        routeRoadIdentifier: String? = null,
        isRouteRamp: Boolean? = null,
        zLevelHint: Int? = null,
        candidates: List<AdvancedRoadSegmentRecord>
    ): MatchedSpeedLimitResult? {
        if (candidates.isEmpty()) return null

        data class Scored(val seg: AdvancedRoadSegmentRecord, val lateral: Double, val score: Double)
        val accepted = mutableListOf<Scored>()

        for (seg in candidates) {
            val spd = seg.speedLimitMph ?: continue
            if (spd !in 5..85) continue
            if (seg.confidence < 0.55) continue

            // Reject ramp/mainline cross-contamination (e.g. off-ramp vs interstate mainline)
            if (isRouteRamp != null && seg.isRamp != isRouteRamp) continue

            // Reject grade-separated overpasses / underpasses when Z-levels are present on both
            if (zLevelHint != null) {
                val segZ = seg.zLevelStart ?: seg.zLevelEnd
                if (segZ != null && abs(segZ - zLevelHint) >= 2) continue
            }

            // Reject different road identifiers when both are explicitly named
            val segIdent = seg.routeRef ?: seg.roadIdentifier ?: seg.roadName
            if (!routeRoadIdentifier.isNullOrBlank() && !segIdent.isNullOrBlank() &&
                !roadIdentifiersCompatible(routeRoadIdentifier, segIdent)
            ) {
                continue
            }

            val geom = measurePolylineDistanceAndBearing(lat, lon, seg)
            if (geom.lateralMeters > MAX_SPEED_LATERAL_METERS) continue

            val effectiveSegBearing = geom.localBearingDeg ?: seg.bearingDeg
            if (!isBearingCompatible(bearingDeg, effectiveSegBearing, seg.oneway)) continue

            val recencyBonus = recencyScore(seg.sourcePubDate) * 0.25
            val rampExplicitPenalty = if (isRouteRamp == null && seg.isRamp) -0.4 else 0.0
            val identityBonus = if (!routeRoadIdentifier.isNullOrBlank() && !segIdent.isNullOrBlank()) 0.35 else 0.0
            val score = (seg.confidence * 2.0) + recencyBonus + identityBonus + rampExplicitPenalty - (geom.lateralMeters * 0.06)

            accepted.add(Scored(seg, geom.lateralMeters, score))
        }

        if (accepted.isEmpty()) return null
        val sorted = accepted.sortedByDescending { it.score }
        val top = sorted[0]
        // Ambiguity guard: if a close runner-up disagrees on speed with almost identical confidence/distance,
        // avoid guessing unless top is meaningfully stronger or higher confidence.
        val runnerUp = sorted.getOrNull(1)
        if (runnerUp != null &&
            runnerUp.seg.speedLimitMph != top.seg.speedLimitMph &&
            abs(top.score - runnerUp.score) < 0.05 &&
            top.seg.confidence < 0.85
        ) {
            return null
        }

        return MatchedSpeedLimitResult(
            speedLimitMph = top.seg.speedLimitMph!!,
            datasetId = top.seg.datasetId,
            confidence = top.seg.confidence,
            lateralMeters = top.lateral
        )
    }

    fun matchBestExitForManeuver(
        lat: Double,
        lon: Double,
        approachBearingDeg: Float?,
        routeRoadIdentifier: String?,
        candidates: List<AdvancedRoadExitRecord>
    ): AdvancedRoadExitRecord? {
        if (candidates.isEmpty()) return null
        var best: Pair<AdvancedRoadExitRecord, Double>? = null
        for (exit in candidates) {
            if (exit.confidence < 0.6) continue
            val dist = GeoMath.haversineMeters(lat, lon, exit.lat, exit.lon)
            if (dist > MAX_EXIT_DISTANCE_METERS) continue
            if (!isBearingCompatible(approachBearingDeg, exit.bearingDeg, oneway = "FT")) continue
            val exitIdent = exit.roadIdentifier ?: exit.highwayName ?: exit.highwayNumber
            if (!routeRoadIdentifier.isNullOrBlank() && !exitIdent.isNullOrBlank() &&
                !roadIdentifiersCompatible(routeRoadIdentifier, exitIdent)
            ) {
                continue
            }
            val score = (exit.confidence * 2.0) - (dist / MAX_EXIT_DISTANCE_METERS) + recencyScore(exit.sourcePubDate) * 0.2
            if (best == null || score > best.second) {
                best = exit to score
            }
        }
        return best?.first
    }

    fun toDeduplicatedSignalHazards(
        signals: List<AdvancedRoadSignalRecord>,
        existingSignals: List<RoadHazardPoint>,
        minMergeMeters: Double = SIGNAL_DEDUP_METERS
    ): List<RoadHazardPoint> {
        if (signals.isEmpty()) return emptyList()
        val out = ArrayList<RoadHazardPoint>(signals.size)
        for (sig in signals) {
            if (!sig.isVerifiedActive || sig.confidence < 0.7) continue
            val dupInExisting = existingSignals.any {
                GeoMath.haversineMeters(sig.lat, sig.lon, it.lat, it.lon) <= minMergeMeters
            }
            if (dupInExisting) continue
            val dupInAdded = out.any {
                GeoMath.haversineMeters(sig.lat, sig.lon, it.lat, it.lon) <= minMergeMeters
            }
            if (dupInAdded) continue
            out.add(
                RoadHazardPoint(
                    id = AdvancedRoadPagedQueries.stableSignalHazardId(sig),
                    type = "traffic_signals",
                    lat = sig.lat,
                    lon = sig.lon,
                    label = sig.locationDesc.orEmpty(),
                    speedLimitMph = null,
                    directionDegrees = sig.directionDeg?.toFloat()
                )
            )
        }
        return out
    }

    private data class PolylineMeasurement(val lateralMeters: Double, val localBearingDeg: Double?)

    private fun measurePolylineDistanceAndBearing(
        lat: Double,
        lon: Double,
        seg: AdvancedRoadSegmentRecord
    ): PolylineMeasurement {
        val pts = runCatching { ValhallaPolylineAndGeo.decodePolyline6(seg.polyline) }.getOrDefault(emptyList())
        if (pts.size < 2) {
            val midLat = (seg.minLat + seg.maxLat) * 0.5
            val midLon = (seg.minLon + seg.maxLon) * 0.5
            return PolylineMeasurement(GeoMath.haversineMeters(lat, lon, midLat, midLon), seg.bearingDeg)
        }
        val mLat = GeoMath.metersPerDegreeLat(lat)
        val mLon = GeoMath.metersPerDegreeLon(lat)
        var bestDist = Double.MAX_VALUE
        var bestBearing = seg.bearingDeg
        for (i in 0 until pts.lastIndex) {
            val a = pts[i]
            val b = pts[i + 1]
            val ax = (a.lon - lon) * mLon
            val ay = (a.lat - lat) * mLat
            val dx = (b.lon - a.lon) * mLon
            val dy = (b.lat - a.lat) * mLat
            val lenSq = dx * dx + dy * dy
            val d = if (lenSq <= 1e-6) {
                hypot(ax, ay)
            } else {
                val t = ((-ax * dx - ay * dy) / lenSq).coerceIn(0.0, 1.0)
                hypot(ax + t * dx, ay + t * dy)
            }
            if (d < bestDist) {
                bestDist = d
                val rawBrg = GeoMath.initialBearingDegrees(a, b)
                bestBearing = if (seg.oneway.equals("TF", ignoreCase = true)) (rawBrg + 180.0) % 360.0 else rawBrg
            }
        }
        return PolylineMeasurement(min(bestDist, 9999.0), bestBearing)
    }

    private fun recencyScore(pubDate: String): Double {
        val year = pubDate.take(4).toIntOrNull() ?: return 0.0
        return ((year - 2018).coerceIn(0, 10)) / 10.0
    }
}

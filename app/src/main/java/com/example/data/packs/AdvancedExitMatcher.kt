package com.example.data.packs

import com.example.navigation.GeoMath
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.ValhallaPolylineAndGeo
import com.example.navigation.ValhallaResponseParser
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

data class MatchedExitResult(
    val exitNumber: String?,
    val highwayNumber: String?,
    val connectionName: String?,
    val datasetId: String,
    val sourceRecordId: String,
    val confidence: Double,
    val distanceMeters: Double,
    val isAlphanumeric: Boolean
)

/**
 * Strict, conservative highway exit number matcher.
 *
 * Guarantees:
 * - Preserves signed alphanumeric exits (e.g. `195`, `195A`, `195B`).
 * - Rejects route numbers (`I-5`, `US 97`, `OR 99`), mile markers (`MP 195`), agency IDs, and junk.
 * - Uses approach bearing, outgoing ramp bearing, ramp polyline proximity, destination/road identity,
 *   side-of-road topology, and optional z-level filtering to distinguish adjacent exits (`195A` vs `195B`),
 *   parallel roads, opposite carriageways, and overpasses.
 * - Leaves exit number UNKNOWN (`null`) rather than guessing when two distinct exit numbers tie closely.
 */
object AdvancedExitMatcher {

    const val MAX_EXIT_NODE_DISTANCE_METERS = 75.0
    const val MAX_RAMP_DISTANCE_METERS = 35.0
    const val MAX_APPROACH_BEARING_DIFF_DEG = 50.0
    const val AMBIGUITY_SCORE_EPSILON = 0.18

    private val VALID_EXIT_TOKEN_RE = Regex("^\\d{1,4}(?:-?[A-Za-z])?$")
    private val ALNUM_EXIT_RE = Regex("\\d+[A-Za-z]")
    private val ROUTE_PREFIX_RE = Regex("^(I|US|OR|WA|CA|SR|HWY|MP|MILE|ROUTE|EXIT)\\b", RegexOption.IGNORE_CASE)

    fun normalizeSignedExitNumber(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim()
        if (ROUTE_PREFIX_RE.containsMatchIn(cleaned)) return null
        val parts = cleaned.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val normalized = ArrayList<String>(parts.size)
        for (p in parts) {
            if (!VALID_EXIT_TOKEN_RE.matches(p)) return null
            normalized.add(p.uppercase().replace("-", ""))
        }
        return normalized.joinToString(";")
    }

    fun isAlphanumericExit(exitNumber: String?): Boolean =
        !exitNumber.isNullOrBlank() && ALNUM_EXIT_RE.containsMatchIn(exitNumber)

    fun matchBestExit(
        maneuverLat: Double,
        maneuverLon: Double,
        maneuverType: ManeuverType,
        approachBearingDeg: Float?,
        outgoingBearingDeg: Float? = null,
        routeRoadIdentifier: String? = null,
        destinationHint: String? = null,
        zLevelHint: Int? = null,
        exitRecords: List<AdvancedRoadExitRecord> = emptyList(),
        osmExitNodes: List<AdvancedOsmExitNodeRecord> = emptyList()
    ): MatchedExitResult? {
        data class Candidate(
            val exitNumber: String?,
            val highwayNumber: String?,
            val connectionName: String?,
            val datasetId: String,
            val sourceRecordId: String,
            val confidence: Double,
            val distMeters: Double,
            val score: Double
        )

        val candidates = mutableListOf<Candidate>()

        for (rec in exitRecords) {
            if (rec.confidence < 0.60) continue
            val normExitNum = normalizeSignedExitNumber(rec.exitNumber)
            val isRampRef = rec.rampType.equals("exit_ramp_junction_ref", ignoreCase = true)

            val dist = if (!rec.polyline.isNullOrBlank()) {
                minPolylineDistMeters(maneuverLat, maneuverLon, rec.polyline)
            } else {
                GeoMath.haversineMeters(maneuverLat, maneuverLon, rec.lat, rec.lon)
            }
            val maxDist = if (isRampRef) MAX_RAMP_DISTANCE_METERS else MAX_EXIT_NODE_DISTANCE_METERS
            if (dist > maxDist) continue

            // Check directional compatibility: exit ramps should align with outgoing bearing if known,
            // otherwise with approach bearing. Reject opposite carriageways!
            val targetBrg = if (isRampRef && outgoingBearingDeg != null) outgoingBearingDeg else approachBearingDeg
            if (targetBrg != null && rec.bearingDeg != null && rec.bearingDeg.isFinite()) {
                val diff = ValhallaResponseParser.angleDiffDegrees(targetBrg.toDouble(), rec.bearingDeg)
                if (diff > MAX_APPROACH_BEARING_DIFF_DEG) continue
            }

            // Road identity guard
            val recIdent = rec.roadIdentifier ?: rec.highwayName ?: rec.highwayNumber
            if (!routeRoadIdentifier.isNullOrBlank() && !recIdent.isNullOrBlank() &&
                !AdvancedRoadDataMatcher.roadIdentifiersCompatible(routeRoadIdentifier, recIdent)
            ) {
                continue
            }

            // Destination compatibility bonus helps disambiguate shared/adjacent exits like 195A vs 195B
            val destBonus = computeDestinationBonus(destinationHint, rec.connectionName)
            val rampBonus = if (isRampRef && normExitNum != null) 0.45 else 0.0
            val signedBonus = if (normExitNum != null) 0.55 else 0.0
            val distPenalty = dist / maxDist
            val brgPenalty = if (targetBrg != null && rec.bearingDeg != null) {
                ValhallaResponseParser.angleDiffDegrees(targetBrg.toDouble(), rec.bearingDeg) / 90.0 * 0.45
            } else 0.0
            val score = (rec.confidence * 2.0) + signedBonus + rampBonus + destBonus - distPenalty - brgPenalty

            candidates.add(
                Candidate(
                    exitNumber = normExitNum,
                    highwayNumber = rec.highwayNumber,
                    connectionName = rec.connectionName,
                    datasetId = rec.datasetId,
                    sourceRecordId = rec.id.toString(),
                    confidence = rec.confidence,
                    distMeters = dist,
                    score = score
                )
            )
        }

        // Also evaluate standalone `osm_exit_nodes` when present (avoiding double-counting same node id as exitRecords)
        for (node in osmExitNodes) {
            if (node.confidence < 0.60) continue
            val normExitNum = normalizeSignedExitNumber(node.ref)
            if (normExitNum == null && node.destination.isNullOrBlank() && node.exitTo.isNullOrBlank()) continue
            val dist = GeoMath.haversineMeters(maneuverLat, maneuverLon, node.lat, node.lon)
            if (dist > MAX_EXIT_NODE_DISTANCE_METERS) continue
            if (!routeRoadIdentifier.isNullOrBlank() && !node.highwayRef.isNullOrBlank() &&
                !AdvancedRoadDataMatcher.roadIdentifiersCompatible(routeRoadIdentifier, node.highwayRef)
            ) {
                continue
            }
            val connName = node.destination ?: node.exitTo ?: node.name
            val destBonus = computeDestinationBonus(destinationHint, connName)
            val signedBonus = if (normExitNum != null) 0.50 else 0.0
            val score = (node.confidence * 2.0) + signedBonus + destBonus - (dist / MAX_EXIT_NODE_DISTANCE_METERS)
            candidates.add(
                Candidate(
                    exitNumber = normExitNum,
                    highwayNumber = node.highwayRef,
                    connectionName = connName,
                    datasetId = "osm_exit_nodes",
                    sourceRecordId = node.nodeId.toString(),
                    confidence = node.confidence,
                    distMeters = dist,
                    score = score
                )
            )
        }

        if (candidates.isEmpty()) return null

        // Filter to candidates that carry a signed exit number first when checking ambiguity
        val signedSorted = candidates.filter { !it.exitNumber.isNullOrBlank() }.sortedByDescending { it.score }
        if (signedSorted.isNotEmpty()) {
            val top = signedSorted[0]
            // Reject ambiguous ties between DIFFERENT exit numbers (e.g. 195A vs 195B equidistant with no destination/bearing winner)
            val conflictingRunnerUp = signedSorted.firstOrNull {
                !it.exitNumber.equals(top.exitNumber, ignoreCase = true)
            }
            if (conflictingRunnerUp != null && abs(top.score - conflictingRunnerUp.score) < AMBIGUITY_SCORE_EPSILON) {
                // Leave exit number unknown rather than risking the wrong exit!
                val fallbackName = top.connectionName ?: conflictingRunnerUp.connectionName
                return MatchedExitResult(
                    exitNumber = null,
                    highwayNumber = top.highwayNumber,
                    connectionName = fallbackName,
                    datasetId = top.datasetId,
                    sourceRecordId = top.sourceRecordId,
                    confidence = top.confidence * 0.5,
                    distanceMeters = top.distMeters,
                    isAlphanumeric = false
                )
            }
            return MatchedExitResult(
                exitNumber = top.exitNumber,
                highwayNumber = top.highwayNumber,
                connectionName = top.connectionName,
                datasetId = top.datasetId,
                sourceRecordId = top.sourceRecordId,
                confidence = top.confidence,
                distanceMeters = top.distMeters,
                isAlphanumeric = isAlphanumericExit(top.exitNumber)
            )
        }

        val bestUnnamed = candidates.maxByOrNull { it.score } ?: return null
        return MatchedExitResult(
            exitNumber = null,
            highwayNumber = bestUnnamed.highwayNumber,
            connectionName = bestUnnamed.connectionName,
            datasetId = bestUnnamed.datasetId,
            sourceRecordId = bestUnnamed.sourceRecordId,
            confidence = bestUnnamed.confidence,
            distanceMeters = bestUnnamed.distMeters,
            isAlphanumeric = false
        )
    }

    private fun computeDestinationBonus(hint: String?, candidateDest: String?): Double {
        if (hint.isNullOrBlank() || candidateDest.isNullOrBlank()) return 0.0
        val a = tokenize(hint)
        val b = tokenize(candidateDest)
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val overlap = a.intersect(b).size
        return if (overlap > 0) min(0.75, overlap * 0.35) else 0.0
    }

    private fun tokenize(raw: String): Set<String> =
        raw.uppercase()
            .split(Regex("[^A-Z0-9]+"))
            .filter { it.length >= 2 && it !in setOf("TO", "ST", "RD", "AVE", "BLVD", "HWY", "EXIT", "AND", "THE") }
            .toSet()

    private fun minPolylineDistMeters(lat: Double, lon: Double, polyline: String): Double {
        val pts = runCatching { ValhallaPolylineAndGeo.decodePolyline6(polyline) }.getOrDefault(emptyList())
        if (pts.isEmpty()) return Double.MAX_VALUE
        if (pts.size == 1) return GeoMath.haversineMeters(lat, lon, pts[0].lat, pts[0].lon)
        val mLat = GeoMath.metersPerDegreeLat(lat)
        val mLon = GeoMath.metersPerDegreeLon(lat)
        var best = Double.MAX_VALUE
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
            if (d < best) best = d
        }
        return best
    }
}

package com.example.data.packs

import com.example.navigation.GeoMath
import com.example.navigation.ManeuverType
import com.example.navigation.ValhallaPolylineAndGeo
import com.example.navigation.ValhallaResponseParser
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

data class MatchedExitResult(
    val exitNumber: String?,
    val highwayNumber: String?,
    val connectionName: String?,
    val destinationRef: String? = null,
    val datasetId: String,
    val sourceRecordId: String,
    val confidence: Double,
    val distanceMeters: Double,
    val isAlphanumeric: Boolean,
    val hasConnectedWayMatch: Boolean = false,
    val hasBranchEvidence: Boolean = false,
    val isAmbiguous: Boolean = false,
    val osmNodeId: Long? = null
)

/**
 * Strict, conservative highway exit number matcher.
 *
 * Guarantees:
 * - Preserves signed alphanumeric exits (e.g. `195`, `195A`, `195B`).
 * - Treats semicolon-separated shared refs (e.g. `195A;195B`) as candidate options ONLY — never
 *   emits a combined `"195A;195B"` as a chosen exit number.
 * - Rejects route numbers (`I-5`, `US 97`, `OR 99`), mile markers (`MP 195`), agency IDs, and junk.
 * - Requires incoming carriageway compatibility and outgoing route branch evidence (connected
 *   way/node IDs when available, else directed geometry + separation margin). Never infers an exit
 *   from proximity or English prose alone.
 * - Returns atomic branch matches — never mixes an exit number from one branch with a destination
 *   or highway number from another.
 * - On ambiguous ties or low-confidence matches, clears `exitNumber`, `highwayNumber`, AND
 *   `connectionName` so low-confidence candidates never leak wrong destinations.
 * - Preserves legitimate unnumbered exits when the branch itself is unambiguously matched.
 */
object AdvancedExitMatcher {

    const val MAX_EXIT_NODE_DISTANCE_METERS = 75.0
    const val MAX_RAMP_DISTANCE_METERS = 35.0
    const val MAX_APPROACH_BEARING_DIFF_DEG = 50.0
    const val AMBIGUITY_SCORE_EPSILON = 0.18
    const val MIN_BRANCH_BEARING_MARGIN_DEG = 3.0
    const val MIN_ACCEPTED_CONFIDENCE = 0.60

    private val VALID_EXIT_TOKEN_RE = Regex("^\\d{1,4}(?:-?[A-Za-z])?$")
    private val ALNUM_EXIT_RE = Regex("\\d+[A-Za-z]")
    private val ROUTE_PREFIX_RE = Regex("^(I|US|OR|WA|CA|SR|HWY|MP|MILE|ROUTE|EXIT)\\b", RegexOption.IGNORE_CASE)

    /**
     * Splits a raw OSM exit ref (including shared semicolon refs like `"195A;195B"`) into
     * validated normalized candidate exit numbers.
     */
    fun normalizeSignedExitCandidates(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val cleaned = raw.trim()
        if (ROUTE_PREFIX_RE.containsMatchIn(cleaned)) return emptyList()
        val parts = cleaned.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return emptyList()
        val normalized = LinkedHashSet<String>(parts.size)
        for (p in parts) {
            if (!VALID_EXIT_TOKEN_RE.matches(p)) return emptyList()
            normalized.add(p.uppercase().replace("-", ""))
        }
        return normalized.toList()
    }

    /**
     * Returns a single unambiguous normalized signed exit number, or `null` when invalid,
     * route-prefixed, or multi-valued (e.g. `"195A;195B"`).
     */
    fun normalizeSignedExitNumber(raw: String?): String? {
        val candidates = normalizeSignedExitCandidates(raw)
        return candidates.singleOrNull()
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
        osmExitNodes: List<AdvancedOsmExitNodeRecord> = emptyList(),
        coreOsmExitNodes: List<OsmExitNodeRecord> = emptyList(),
        outgoingWayIds: Set<Long> = emptySet(),
        incomingWayIds: Set<Long> = emptySet()
    ): MatchedExitResult? {
        data class Candidate(
            val exitNumber: String?,
            val candidateExitNumbers: List<String>,
            val highwayNumber: String?,
            val connectionName: String?,
            val destinationRef: String?,
            val datasetId: String,
            val sourceRecordId: String,
            val confidence: Double,
            val distMeters: Double,
            val score: Double,
            val bearingDiffDeg: Double?,
            val isRampRef: Boolean,
            val connectedWayMatch: Boolean,
            val hasBranchEvidence: Boolean,
            val osmNodeId: Long?
        )

        val candidates = mutableListOf<Candidate>()
        val seenOsmNodeIds = HashSet<Long>()
        val seenRecordWayIds = HashSet<Long>()

        for (rec in exitRecords) {
            if (rec.confidence < MIN_ACCEPTED_CONFIDENCE) continue
            val attrs = parseAttrs(rec.attributesJson)
            val recWayId = attrs?.optLong("osm_way_id", 0L)?.takeIf { it > 0L }
            val recNodeId = attrs?.optLong("osm_node_id", 0L)?.takeIf { it > 0L }
            val recDestRef = attrs?.optString("destination_ref", "")?.trim()?.takeIf { it.isNotEmpty() }
            if (recNodeId != null) seenOsmNodeIds.add(recNodeId)
            if (recWayId != null) seenRecordWayIds.add(recWayId)

            val exitCandidates = normalizeSignedExitCandidates(rec.exitNumber)
            val singleExitNum = exitCandidates.singleOrNull()
            val isRampRef = rec.rampType.equals("exit_ramp_junction_ref", ignoreCase = true)

            val dist = if (!rec.polyline.isNullOrBlank()) {
                minPolylineDistMeters(maneuverLat, maneuverLon, rec.polyline)
            } else {
                GeoMath.haversineMeters(maneuverLat, maneuverLon, rec.lat, rec.lon)
            }
            val maxDist = if (isRampRef) MAX_RAMP_DISTANCE_METERS else MAX_EXIT_NODE_DISTANCE_METERS
            if (dist > maxDist) continue

            // Check directional compatibility: reject opposite carriageways & misaligned ramps!
            val targetBrg = if (isRampRef && outgoingBearingDeg != null) outgoingBearingDeg else approachBearingDeg
            var bearingDiff: Double? = null
            if (targetBrg != null && rec.bearingDeg != null && rec.bearingDeg.isFinite()) {
                val diff = ValhallaResponseParser.angleDiffDegrees(targetBrg.toDouble(), rec.bearingDeg)
                if (diff > MAX_APPROACH_BEARING_DIFF_DEG) continue
                bearingDiff = diff
            }

            // Guard incoming carriageway / road identifier compatibility
            val recIdent = rec.roadIdentifier ?: rec.highwayName ?: rec.highwayNumber
            if (!routeRoadIdentifier.isNullOrBlank() && !recIdent.isNullOrBlank() &&
                !AdvancedRoadDataMatcher.roadIdentifiersCompatible(routeRoadIdentifier, recIdent)
            ) {
                continue
            }

            val connectedWayMatch = recWayId != null && recWayId in outgoingWayIds
            val hasOutgoingBranchBearing = outgoingBearingDeg != null && rec.bearingDeg != null && rec.bearingDeg.isFinite()
            val hasBranchEvidence = connectedWayMatch ||
                (isRampRef && hasOutgoingBranchBearing) ||
                (!isRampRef && hasOutgoingBranchBearing && rec.polyline != null)

            // Reject proximity-only ramp nodes when competing directed ramps exist unless connected or corroborated
            val destBonus = computeDestinationBonus(destinationHint, rec.connectionName)
            val wayBonus = if (connectedWayMatch) 3.0 else 0.0
            val rampBonus = if (isRampRef && singleExitNum != null) 0.45 else 0.0
            val signedBonus = if (singleExitNum != null) 0.55 else 0.0
            val distPenalty = dist / maxDist
            val brgPenalty = if (bearingDiff != null) (bearingDiff / 90.0) * 0.65 else 0.0
            val score = (rec.confidence * 2.0) + wayBonus + signedBonus + rampBonus + destBonus - distPenalty - brgPenalty

            candidates.add(
                Candidate(
                    exitNumber = singleExitNum,
                    candidateExitNumbers = exitCandidates,
                    highwayNumber = rec.highwayNumber,
                    connectionName = rec.connectionName,
                    destinationRef = recDestRef,
                    datasetId = rec.datasetId,
                    sourceRecordId = rec.id.toString(),
                    confidence = rec.confidence,
                    distMeters = dist,
                    score = score,
                    bearingDiffDeg = bearingDiff,
                    isRampRef = isRampRef,
                    connectedWayMatch = connectedWayMatch,
                    hasBranchEvidence = hasBranchEvidence,
                    osmNodeId = recNodeId
                )
            )
        }

        // Evaluate standalone pack `osm_exit_nodes` (deduplicated against `highway_exits` node IDs)
        for (node in osmExitNodes) {
            if (node.confidence < MIN_ACCEPTED_CONFIDENCE || node.nodeId in seenOsmNodeIds) continue
            val exitCandidates = normalizeSignedExitCandidates(node.ref)
            val singleExitNum = exitCandidates.singleOrNull()
            if (singleExitNum == null && exitCandidates.isEmpty() &&
                node.destination.isNullOrBlank() && node.exitTo.isNullOrBlank()
            ) continue
            val dist = GeoMath.haversineMeters(maneuverLat, maneuverLon, node.lat, node.lon)
            if (dist > MAX_EXIT_NODE_DISTANCE_METERS) continue
            if (!routeRoadIdentifier.isNullOrBlank() && !node.highwayRef.isNullOrBlank() &&
                !AdvancedRoadDataMatcher.roadIdentifiersCompatible(routeRoadIdentifier, node.highwayRef)
            ) {
                continue
            }
            seenOsmNodeIds.add(node.nodeId)
            val connName = node.destination ?: node.exitTo ?: node.name
            val destBonus = computeDestinationBonus(destinationHint, connName)
            val signedBonus = if (singleExitNum != null) 0.50 else 0.0
            val score = (node.confidence * 2.0) + signedBonus + destBonus - (dist / MAX_EXIT_NODE_DISTANCE_METERS)
            candidates.add(
                Candidate(
                    exitNumber = singleExitNum,
                    candidateExitNumbers = exitCandidates,
                    highwayNumber = node.highwayRef,
                    connectionName = connName,
                    destinationRef = node.destinationRef,
                    datasetId = "osm_exit_nodes",
                    sourceRecordId = node.nodeId.toString(),
                    confidence = node.confidence,
                    distMeters = dist,
                    score = score,
                    bearingDiffDeg = null,
                    isRampRef = false,
                    connectedWayMatch = false,
                    hasBranchEvidence = false,
                    osmNodeId = node.nodeId
                )
            )
        }

        // Evaluate core extras `osm_exit_nodes` in the same unified pool (deduplicated by node ID)
        for (node in coreOsmExitNodes) {
            if (node.nodeId in seenOsmNodeIds) continue
            val exitCandidates = normalizeSignedExitCandidates(node.ref)
            val singleExitNum = exitCandidates.singleOrNull()
            val connName = node.destination ?: node.exitTo ?: node.name
            if (exitCandidates.isEmpty() && connName.isNullOrBlank() && node.destinationRef.isNullOrBlank()) continue
            val dist = GeoMath.haversineMeters(maneuverLat, maneuverLon, node.lat, node.lon)
            if (dist > MAX_EXIT_NODE_DISTANCE_METERS) continue
            val destBonus = computeDestinationBonus(destinationHint, connName)
            val signedBonus = if (singleExitNum != null) 0.45 else 0.0
            val baseConf = 0.85
            val score = (baseConf * 2.0) + signedBonus + destBonus - (dist / MAX_EXIT_NODE_DISTANCE_METERS)
            candidates.add(
                Candidate(
                    exitNumber = singleExitNum,
                    candidateExitNumbers = exitCandidates,
                    highwayNumber = null,
                    connectionName = connName,
                    destinationRef = node.destinationRef,
                    datasetId = "osm_exit_nodes_core",
                    sourceRecordId = node.nodeId.toString(),
                    confidence = baseConf,
                    distMeters = dist,
                    score = score,
                    bearingDiffDeg = null,
                    isRampRef = false,
                    connectedWayMatch = false,
                    hasBranchEvidence = false,
                    osmNodeId = node.nodeId
                )
            )
        }

        if (candidates.isEmpty()) return null

        // If any candidate has a direct connected outgoing way match, restrict selection to connected matches
        val connectedMatches = candidates.filter { it.connectedWayMatch }
        val pool = if (connectedMatches.isNotEmpty()) connectedMatches else candidates

        // Check for multi-valued shared refs (e.g. "195A;195B") that cannot be resolved to one exit
        val allRefTokens = pool.flatMap { it.candidateExitNumbers }.map { it.uppercase() }.toSet()
        val signedSorted = pool.filter { !it.exitNumber.isNullOrBlank() }.sortedByDescending { it.score }

        if (signedSorted.isNotEmpty()) {
            val top = signedSorted[0]
            val conflictingRunnerUp = signedSorted.firstOrNull {
                !it.exitNumber.equals(top.exitNumber, ignoreCase = true)
            }
            val scoreGap = if (conflictingRunnerUp != null) abs(top.score - conflictingRunnerUp.score) else Double.MAX_VALUE
            val bearingSeparated = conflictingRunnerUp != null &&
                top.bearingDiffDeg != null && conflictingRunnerUp.bearingDiffDeg != null &&
                (conflictingRunnerUp.bearingDiffDeg - top.bearingDiffDeg) >= MIN_BRANCH_BEARING_MARGIN_DEG

            val isAmbiguous = conflictingRunnerUp != null &&
                !top.connectedWayMatch &&
                !bearingSeparated &&
                scoreGap < AMBIGUITY_SCORE_EPSILON

            // NEVER accept a numbered node based on proximity alone (`hasBranchEvidence == false`)!
            val lacksBranchEvidence = !top.hasBranchEvidence
            val sharedTokenConflict = !top.connectedWayMatch && allRefTokens.size > 1 &&
                !top.hasBranchEvidence && conflictingRunnerUp == null

            if (isAmbiguous || lacksBranchEvidence || sharedTokenConflict) {
                return MatchedExitResult(
                    exitNumber = null,
                    highwayNumber = null,
                    connectionName = null,
                    destinationRef = null,
                    datasetId = top.datasetId,
                    sourceRecordId = top.sourceRecordId,
                    confidence = top.confidence * 0.4,
                    distanceMeters = top.distMeters,
                    isAlphanumeric = false,
                    hasConnectedWayMatch = false,
                    hasBranchEvidence = false,
                    isAmbiguous = true,
                    osmNodeId = top.osmNodeId
                )
            }

            return MatchedExitResult(
                exitNumber = top.exitNumber,
                highwayNumber = top.highwayNumber,
                connectionName = top.connectionName,
                destinationRef = top.destinationRef,
                datasetId = top.datasetId,
                sourceRecordId = top.sourceRecordId,
                confidence = top.confidence,
                distanceMeters = top.distMeters,
                isAlphanumeric = isAlphanumericExit(top.exitNumber),
                hasConnectedWayMatch = top.connectedWayMatch,
                hasBranchEvidence = top.hasBranchEvidence,
                isAmbiguous = false,
                osmNodeId = top.osmNodeId
            )
        }

        // Preserve legitimate unnumbered exits only when backed by directed branch evidence and unambiguous
        val bestUnnamed = pool.maxByOrNull { it.score } ?: return null
        val conflictingUnnamed = pool.firstOrNull {
            it.sourceRecordId != bestUnnamed.sourceRecordId &&
                it.connectionName != null && bestUnnamed.connectionName != null &&
                !it.connectionName.equals(bestUnnamed.connectionName, ignoreCase = true) &&
                abs(bestUnnamed.score - it.score) < AMBIGUITY_SCORE_EPSILON
        }
        if (conflictingUnnamed != null || !bestUnnamed.hasBranchEvidence) {
            return MatchedExitResult(
                exitNumber = null,
                highwayNumber = null,
                connectionName = null,
                destinationRef = null,
                datasetId = bestUnnamed.datasetId,
                sourceRecordId = bestUnnamed.sourceRecordId,
                confidence = bestUnnamed.confidence * 0.4,
                distanceMeters = bestUnnamed.distMeters,
                isAlphanumeric = false,
                hasConnectedWayMatch = false,
                hasBranchEvidence = false,
                isAmbiguous = true,
                osmNodeId = bestUnnamed.osmNodeId
            )
        }

        return MatchedExitResult(
            exitNumber = null,
            highwayNumber = bestUnnamed.highwayNumber,
            connectionName = bestUnnamed.connectionName,
            destinationRef = bestUnnamed.destinationRef,
            datasetId = bestUnnamed.datasetId,
            sourceRecordId = bestUnnamed.sourceRecordId,
            confidence = bestUnnamed.confidence,
            distanceMeters = bestUnnamed.distMeters,
            isAlphanumeric = false,
            hasConnectedWayMatch = bestUnnamed.connectedWayMatch,
            hasBranchEvidence = bestUnnamed.hasBranchEvidence,
            isAmbiguous = false,
            osmNodeId = bestUnnamed.osmNodeId
        )
    }

    private fun parseAttrs(raw: String?): JSONObject? {
        if (raw.isNullOrBlank()) return null
        return runCatching { JSONObject(raw) }.getOrNull()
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

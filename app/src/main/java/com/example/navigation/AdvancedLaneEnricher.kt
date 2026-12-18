package com.example.navigation

import com.example.data.packs.AdvancedOsmLaneWayRecord
import com.example.data.packs.AdvancedRoadDataMatcher
import com.example.data.packs.OsmLaneWayRecord
import kotlin.math.abs
import kotlin.math.hypot

data class MatchedOsmLaneWay(
    val record: AdvancedOsmLaneWayRecord,
    val lateralMeters: Double,
    val effectiveBearingDeg: Double?,
    val isReversedOneway: Boolean,
    val score: Double
)

/**
 * Unified, conservative lane enrichment combining Valhalla maneuver lanes with optional
 * Advanced Road Data Pack `osm_lane_ways` (and DOT counts strictly as non-arrow counts).
 *
 * Guarantees:
 * - Correctly handles reversed OSM ways (`oneway=-1`): swaps bearing +180° and reads `:backward` tags.
 * - Rejects parallel roads, opposite one-way carriageways, ramps vs mainline, and grade-separated overpasses (`z_level`).
 * - Never synthesizes turn arrows from lane counts or widths alone.
 * - Never double-counts duplicate OSM lane data: when Valhalla already supplies explicit turn lanes,
 *   the pack record is used only for restricted-lane filtering and cross-checking — never inflating confidence.
 * - Excludes car-restricted lanes (`hov`, `bus`, `psv`, `taxi`, `no`) from passenger-car recommendations.
 */
object AdvancedLaneEnricher {

    const val MAX_LANE_WAY_LATERAL_METERS = 18.0
    const val MAX_HEADING_DIFF_DEG = 42.0

    fun matchApproachOsmLaneWay(
        approachLat: Double,
        approachLon: Double,
        approachBearingDeg: Float?,
        isRouteRamp: Boolean? = null,
        zLevelHint: Int? = null,
        routeRoadIdentifier: String? = null,
        candidates: List<AdvancedOsmLaneWayRecord>
    ): MatchedOsmLaneWay? {
        if (candidates.isEmpty()) return null
        var best: MatchedOsmLaneWay? = null

        for (way in candidates) {
            if (way.confidence < 0.55) continue
            if (isRouteRamp != null && way.isRamp != isRouteRamp) continue
            if (zLevelHint != null && way.zLevel != null && abs(way.zLevel - zLevelHint) >= 2) continue

            if (!routeRoadIdentifier.isNullOrBlank()) {
                val hasAnyIdent = !way.ref.isNullOrBlank() || !way.name.isNullOrBlank()
                if (hasAnyIdent) {
                    val refOk = !way.ref.isNullOrBlank() &&
                        AdvancedRoadDataMatcher.roadIdentifiersCompatible(routeRoadIdentifier, way.ref)
                    val nameOk = !way.name.isNullOrBlank() &&
                        AdvancedRoadDataMatcher.roadIdentifiersCompatible(routeRoadIdentifier, way.name)
                    if (!refOk && !nameOk) continue
                }
            }

            val geom = measurePolyline(approachLat, approachLon, way)
            if (geom.lateralMeters > MAX_LANE_WAY_LATERAL_METERS) continue

            val isReversed = way.oneway.trim() == "-1"
            val isOneWay = isReversed || way.oneway.equals("FT", ignoreCase = true) ||
                way.oneway.equals("yes", ignoreCase = true) || way.oneway == "1"
            val effectiveWayBrg = geom.localBearingDeg ?: way.bearingDeg

            if (approachBearingDeg != null && approachBearingDeg.isFinite() && effectiveWayBrg != null) {
                val diff = ValhallaResponseParser.angleDiffDegrees(approachBearingDeg.toDouble(), effectiveWayBrg)
                val compatible = if (isOneWay) {
                    diff <= MAX_HEADING_DIFF_DEG
                } else {
                    diff <= MAX_HEADING_DIFF_DEG || abs(diff - 180.0) <= MAX_HEADING_DIFF_DEG
                }
                if (!compatible) continue
            }

            val hasTurns = !way.turnLanes.isNullOrBlank() ||
                !way.turnLanesFwd.isNullOrBlank() || !way.turnLanesBwd.isNullOrBlank()
            val hasRestr = !way.restrictedLanes.isNullOrBlank()
            val score = (way.confidence * 2.0) +
                (if (hasTurns) 0.55 else 0.0) +
                (if (hasRestr) 0.25 else 0.0) -
                (geom.lateralMeters * 0.06)

            if (best == null || score > best.score) {
                best = MatchedOsmLaneWay(way, geom.lateralMeters, effectiveWayBrg, isReversed, score)
            }
        }
        return best
    }

    /**
     * Converts a pack [AdvancedOsmLaneWayRecord] into the existing [OsmLaneWayRecord] model
     * so [OsmLaneTagParser] and [LaneGuidanceValidator] apply identical directional & restriction rules.
     */
    fun toOsmLaneWayRecord(way: AdvancedOsmLaneWayRecord): OsmLaneWayRecord {
        val pts = runCatching { ValhallaPolylineAndGeo.decodePolyline6(way.polyline) }.getOrDefault(emptyList())
        val first = pts.firstOrNull()
        val last = pts.lastOrNull()
        // For reversed ways (`oneway=-1`), OsmLaneTagParser computes wayBearing from first->last
        // and picks `:backward` tags when travel bearing opposes wayBearing.
        val rawFirst = first?.let { it.lat to it.lon } ?: (way.minLat to way.minLon)
        val rawLast = last?.let { it.lat to it.lon } ?: (way.maxLat to way.maxLon)
        return OsmLaneWayRecord(
            wayId = way.wayId,
            highway = way.highway,
            ref = way.ref,
            name = way.name,
            oneway = way.oneway,
            lanes = way.lanes,
            lanesFwd = way.lanesFwd,
            lanesBwd = way.lanesBwd,
            turnLanes = way.turnLanes,
            turnLanesFwd = way.turnLanesFwd,
            turnLanesBwd = way.turnLanesBwd,
            destinationLanes = way.destinationLanes,
            restrictedLanes = way.restrictedLanes,
            changeLanes = way.changeLanes,
            firstLat = rawFirst.first,
            firstLon = rawFirst.second,
            lastLat = rawLast.first,
            lastLon = rawLast.second
        )
    }

    /**
     * Enriches a single maneuver's lanes using a matched [AdvancedOsmLaneWayRecord] without
     * ever synthesizing arrows from lane counts or double-counting existing Valhalla lanes.
     */
    fun enrichManeuverLanes(
        maneuver: RouteManeuver,
        matched: MatchedOsmLaneWay,
        approachBearingDeg: Double?
    ): RouteManeuver {
        val way = toOsmLaneWayRecord(matched.record)
        val turnLanesStr = OsmLaneTagParser.resolveDirectionalTurnLanes(way, approachBearingDeg)
            ?: return maneuver
        val slots = OsmLaneTagParser.parseTurnLanesSlots(turnLanesStr)
        if (slots.size < 2) return maneuver

        val restrictedMask = OsmLaneTagParser.resolveRestrictedLaneFlags(way, approachBearingDeg, slots.size)
            ?.takeUnless { flags -> flags.isNotEmpty() && flags.all { it } }
            ?: emptyList()
        val hasExistingValhallaLanes = maneuver.lanes.size >= 2 && maneuver.lanes.any { it.directions.isNotEmpty() }

        if (hasExistingValhallaLanes) {
            // Do NOT double-count or override Valhalla's valid lane topology — apply ONLY verified
            // passenger-car restriction masks when lane counts match exactly!
            if (restrictedMask.size != maneuver.lanes.size || restrictedMask.none { it }) {
                return maneuver
            }
            val updated = maneuver.lanes.mapIndexed { idx, lane ->
                if (restrictedMask[idx] && !lane.isRestrictedForCars) {
                    lane.copy(
                        isRestrictedForCars = true,
                        isActive = false,
                        isValid = false,
                        isRecommended = false,
                        activeDirections = emptyList(),
                        level = LaneHighlightTier.INACTIVE
                    )
                } else {
                    lane
                }
            }
            return if (updated != maneuver.lanes) maneuver.copy(lanes = updated) else maneuver
        }

        // No explicit turn lanes from Valhalla -> build conservative lanes directly from verified OSM `turn:lanes*`
        val compatible = compatibleDirectionsFor(maneuver.type)
        val rawHasRealArrow = slots.any { it.isNotEmpty() }
        if (!rawHasRealArrow) return maneuver

        val built = slots.mapIndexed { idx, dirsSet ->
            val isRestricted = restrictedMask.getOrElse(idx) { false }
            val dirs = dirsSet.toList()
            val matchedDirs = if (isRestricted) emptyList() else dirs.filter { it in compatible }
            val isValid = !isRestricted && matchedDirs.isNotEmpty()
            LaneInfo(
                directions = dirs,
                activeDirections = matchedDirs,
                isActive = false,
                isValid = isValid,
                isRecommended = isValid,
                isUnmarkedSlot = dirs.isEmpty(),
                isRestrictedForCars = isRestricted,
                level = if (isValid) LaneHighlightTier.VALID else LaneHighlightTier.INACTIVE
            )
        }
        // Refuse to invent guidance when all non-restricted lanes are inactive/mismatched
        if (built.none { it.isValid }) return maneuver
        return maneuver.copy(
            lanes = built,
            laneSource = LaneSource.EDGE_APPROACH
        )
    }

    private fun compatibleDirectionsFor(type: ManeuverType): Set<LaneDirection> = when (type) {
        ManeuverType.LEFT -> setOf(LaneDirection.LEFT, LaneDirection.SLIGHT_LEFT, LaneDirection.SHARP_LEFT)
        ManeuverType.SLIGHT_LEFT -> setOf(LaneDirection.SLIGHT_LEFT, LaneDirection.LEFT, LaneDirection.THROUGH)
        ManeuverType.SHARP_LEFT -> setOf(LaneDirection.SHARP_LEFT, LaneDirection.LEFT, LaneDirection.U_TURN_LEFT)
        ManeuverType.U_TURN_LEFT -> setOf(LaneDirection.U_TURN_LEFT, LaneDirection.SHARP_LEFT, LaneDirection.LEFT)
        ManeuverType.EXIT_LEFT, ManeuverType.RAMP_LEFT ->
            setOf(LaneDirection.LEFT, LaneDirection.SLIGHT_LEFT, LaneDirection.SHARP_LEFT, LaneDirection.MERGE_LEFT)
        ManeuverType.RIGHT -> setOf(LaneDirection.RIGHT, LaneDirection.SLIGHT_RIGHT, LaneDirection.SHARP_RIGHT)
        ManeuverType.SLIGHT_RIGHT -> setOf(LaneDirection.SLIGHT_RIGHT, LaneDirection.RIGHT, LaneDirection.THROUGH)
        ManeuverType.SHARP_RIGHT -> setOf(LaneDirection.SHARP_RIGHT, LaneDirection.RIGHT, LaneDirection.U_TURN_RIGHT)
        ManeuverType.U_TURN_RIGHT -> setOf(LaneDirection.U_TURN_RIGHT, LaneDirection.SHARP_RIGHT, LaneDirection.RIGHT)
        ManeuverType.EXIT_RIGHT, ManeuverType.RAMP_RIGHT ->
            setOf(LaneDirection.RIGHT, LaneDirection.SLIGHT_RIGHT, LaneDirection.SHARP_RIGHT, LaneDirection.MERGE_RIGHT)
        ManeuverType.STAY_LEFT -> setOf(LaneDirection.THROUGH, LaneDirection.SLIGHT_LEFT, LaneDirection.MERGE_LEFT)
        ManeuverType.STAY_RIGHT -> setOf(LaneDirection.THROUGH, LaneDirection.SLIGHT_RIGHT, LaneDirection.MERGE_RIGHT)
        else -> setOf(LaneDirection.THROUGH, LaneDirection.SLIGHT_LEFT, LaneDirection.SLIGHT_RIGHT)
    }

    private data class PolyResult(val lateralMeters: Double, val localBearingDeg: Double?)

    private fun measurePolyline(lat: Double, lon: Double, way: AdvancedOsmLaneWayRecord): PolyResult {
        val pts = runCatching { ValhallaPolylineAndGeo.decodePolyline6(way.polyline) }.getOrDefault(emptyList())
        if (pts.size < 2) {
            return PolyResult(
                GeoMath.haversineMeters(lat, lon, (way.minLat + way.maxLat) * 0.5, (way.minLon + way.maxLon) * 0.5),
                way.bearingDeg
            )
        }
        val mLat = GeoMath.metersPerDegreeLat(lat)
        val mLon = GeoMath.metersPerDegreeLon(lat)
        var bestDist = Double.MAX_VALUE
        var bestBrg = way.bearingDeg
        val isReversed = way.oneway.trim() == "-1"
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
                bestBrg = if (isReversed) (rawBrg + 180.0) % 360.0 else rawBrg
            }
        }
        return PolyResult(bestDist, bestBrg)
    }
}

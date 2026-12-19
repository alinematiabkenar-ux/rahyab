package com.example.navigation

import com.example.data.packs.AdvancedExitMatcher
import com.example.data.packs.AdvancedRoadDataReader
import com.example.data.packs.ExtrasDbReader
import com.example.data.packs.OsmLaneRepository
import com.example.data.packs.RouteOsmLaneData
import com.example.data.search.RoadHazardPoint

/**
 * Enriches routes and runtime navigation lookups using optional installed
 * Advanced Road Data SQLite packs.
 *
 * Uses per-maneuver R*Tree lookups for exits/lanes and windowed corridor chunks
 * for speed limits & traffic signals so long routes NEVER silently drop later exits,
 * lanes, speed limits, or signals due to route-wide LIMIT truncation.
 */
object AdvancedRoadRouteEnricher {

    const val DEFAULT_APPROACH_SAMPLE_BACK_METERS = 20.0
    private const val EXIT_MANEUVER_PAD_LAT = 0.0022
    private const val EXIT_MANEUVER_PAD_LON = 0.0030
    private const val LANE_MANEUVER_PAD_DEG = 0.0012

    data class ApproachSample(
        val lat: Double,
        val lon: Double,
        val edgeShapeIndex: Int,
        val bearingDeg: Double?
    )

    /**
     * Walks backward [targetMetersBack] meters along `route.shape` from [maneuver.beginShapeIndex],
     * interpolating linearly inside the enclosing segment and capping at the preceding maneuver's
     * `beginShapeIndex` (or index `0`) so the sample never crosses an earlier decision boundary.
     */
    fun sampleApproachPoint(
        route: OfflineRoute,
        maneuver: RouteManeuver,
        targetMetersBack: Double = DEFAULT_APPROACH_SAMPLE_BACK_METERS
    ): ApproachSample? {
        val shape = route.shape
        if (shape.size < 2) return null
        val pivot = maneuver.beginShapeIndex.coerceIn(0, shape.lastIndex)
        if (pivot <= 0) return null
        val prevIdx = route.maneuvers.indexOfFirst { it.index == maneuver.index } - 1
        val minIdx = if (prevIdx >= 0) {
            route.maneuvers[prevIdx].beginShapeIndex.coerceIn(0, pivot - 1)
        } else {
            0
        }

        var remaining = targetMetersBack.coerceAtLeast(1.0)
        for (i in pivot - 1 downTo minIdx) {
            val a = shape[i]
            val b = shape[i + 1]
            val segLen = GeoMath.haversineMeters(a.lat, a.lon, b.lat, b.lon)
            if (segLen <= 0.05) continue
            val segBrg = ValhallaResponseParser.bearingDegrees(a, b)
            if (segLen >= remaining) {
                val fracFromB = (remaining / segLen).coerceIn(0.0, 1.0)
                val lat = b.lat + (a.lat - b.lat) * fracFromB
                val lon = b.lon + (a.lon - b.lon) * fracFromB
                return ApproachSample(lat = lat, lon = lon, edgeShapeIndex = i, bearingDeg = segBrg)
            }
            remaining -= segLen
        }
        val a = shape[minIdx]
        val b = shape[pivot]
        val midLat = (a.lat + b.lat) * 0.5
        val midLon = (a.lon + b.lon) * 0.5
        val brg = if (a.lat != b.lat || a.lon != b.lon) ValhallaResponseParser.bearingDegrees(a, b) else null
        return ApproachSample(lat = midLat, lon = midLon, edgeShapeIndex = minIdx, bearingDeg = brg)
    }

    fun enrichRouteExitsAndSpeedLimits(
        route: OfflineRoute,
        reader: AdvancedRoadDataReader?,
        osmData: RouteOsmLaneData? = null
    ): OfflineRoute {
        if (reader == null || !reader.hasAnyValidPack() || route.shape.size < 2) return route

        val updatedManeuvers = if (route.maneuvers.isNotEmpty()) {
            var mChanged = false
            val mapped = route.maneuvers.map { m ->
                var cur = m
                if (OsmLaneRepository.isExitOrForkManeuver(cur.type)) {
                    cur = enrichSingleExitManeuver(route, cur, reader, osmData)
                }
                if (route.travelMode == TravelMode.DRIVE) {
                    cur = enrichSingleManeuverLanes(route, cur, reader)
                }
                if (cur !== m) mChanged = true
                cur
            }
            if (mChanged) mapped else route.maneuvers
        } else {
            route.maneuvers
        }

        val updatedSpeeds = if (route.travelMode == TravelMode.DRIVE) {
            fillMissingSpeedLimits(route, reader)
        } else {
            route.speedLimitsByShapeIndex
        }

        return if (updatedManeuvers !== route.maneuvers || updatedSpeeds !== route.speedLimitsByShapeIndex) {
            route.copy(maneuvers = updatedManeuvers, speedLimitsByShapeIndex = updatedSpeeds)
        } else {
            route
        }
    }

    private fun enrichSingleExitManeuver(
        route: OfflineRoute,
        m: RouteManeuver,
        reader: AdvancedRoadDataReader,
        osmData: RouteOsmLaneData?
    ): RouteManeuver {
        val existing = m.signpost
        val prov = m.signpostProvenance
        val numIsProvisional = prov.numberSource == ExitFieldSource.OSM_CORE_PROVISIONAL
        val branchIsProvisional = prov.branchSource == ExitFieldSource.OSM_CORE_PROVISIONAL
        val nameIsProvisional = prov.nameSource == ExitFieldSource.OSM_CORE_PROVISIONAL
        val towardsIsProvisional = prov.towardsSource == ExitFieldSource.OSM_CORE_PROVISIONAL

        val canFillNumber = existing?.exitNumbers.isNullOrEmpty() || numIsProvisional
        val canFillBranch = existing?.exitBranches.isNullOrEmpty() || branchIsProvisional
        val canFillName = existing?.exitNames.isNullOrEmpty() || nameIsProvisional
        if (!canFillNumber && !canFillBranch && !canFillName) {
            return if (towardsIsProvisional) ExitSignpostSafety.stripProvisionalSignpostFields(m) else m
        }

        val exits = runCatching {
            reader.queryExitsInBounds(
                m.lat - EXIT_MANEUVER_PAD_LAT, m.lat + EXIT_MANEUVER_PAD_LAT,
                m.lon - EXIT_MANEUVER_PAD_LON, m.lon + EXIT_MANEUVER_PAD_LON,
                limitPerPack = 64
            )
        }.getOrDefault(emptyList())
        val osmExitNodes = runCatching {
            reader.queryOsmExitNodesInBounds(
                m.lat - EXIT_MANEUVER_PAD_LAT, m.lat + EXIT_MANEUVER_PAD_LAT,
                m.lon - EXIT_MANEUVER_PAD_LON, m.lon + EXIT_MANEUVER_PAD_LON,
                limitPerPack = 32
            )
        }.getOrDefault(emptyList())
        val coreCandidates = osmData?.exitCandidatesByManeuverIndex?.get(m.index).orEmpty()
        if (exits.isEmpty() && osmExitNodes.isEmpty() && coreCandidates.isEmpty()) {
            return ExitSignpostSafety.stripProvisionalSignpostFields(m)
        }

        val approachBrg = sampleApproachPoint(route, m)?.bearingDeg?.toFloat()
            ?: OsmLaneTagParser.computeApproachBearingDegrees(route, m)?.toFloat()
        val outgoingBrg = computeOutgoingBearing(route, m)
        val outgoingWayIds = collectOutgoingWayIds(route, m)
        val incomingWayIds = sampleApproachPoint(route, m)?.let { route.edgeWayIdsByShapeIndex[it.edgeShapeIndex] }
            ?.takeIf { it > 0L }?.let { setOf(it) } ?: emptySet()
        // Use incoming road identifier; never pass English instruction prose as destination hint!
        val ident = resolveIncomingStreetName(route, m) ?: m.streetNames.firstOrNull()
        val destHint = existing?.exitTowards?.takeIf { !towardsIsProvisional }?.firstOrNull()
            ?: existing?.exitNames?.takeIf { !nameIsProvisional }?.firstOrNull()

        val match = AdvancedExitMatcher.matchBestExit(
            maneuverLat = m.lat,
            maneuverLon = m.lon,
            maneuverType = m.type,
            approachBearingDeg = approachBrg,
            outgoingBearingDeg = outgoingBrg,
            routeRoadIdentifier = ident,
            destinationHint = destHint,
            exitRecords = exits,
            osmExitNodes = osmExitNodes,
            coreOsmExitNodes = coreCandidates,
            outgoingWayIds = outgoingWayIds,
            incomingWayIds = incomingWayIds
        )
        // Null, ambiguous, or proximity-only matches MUST NOT leak prior provisional OSM fields!
        if (match == null || match.isAmbiguous || !match.hasBranchEvidence ||
            match.confidence < AdvancedExitMatcher.MIN_ACCEPTED_CONFIDENCE
        ) {
            return ExitSignpostSafety.stripProvisionalSignpostFields(m)
        }

        val matchFieldSource = if (match.datasetId.startsWith("osm")) {
            ExitFieldSource.OSM_BRANCH_VERIFIED
        } else {
            ExitFieldSource.ODOT_CONNECTION
        }

        val keepValhallaNum = !existing?.exitNumbers.isNullOrEmpty() && !numIsProvisional
        val keepValhallaBranch = !existing?.exitBranches.isNullOrEmpty() && !branchIsProvisional
        val keepValhallaName = !existing?.exitNames.isNullOrEmpty() && !nameIsProvisional
        val keepValhallaTowards = !existing?.exitTowards.isNullOrEmpty() && !towardsIsProvisional

        // Never attach a conflicting branch's destination/branch onto a trusted exit number!
        val conflictsTrustedNumber = keepValhallaNum &&
            !match.exitNumber.isNullOrBlank() &&
            existing?.exitNumbers.orEmpty().none { it.equals(match.exitNumber, ignoreCase = true) }
        if (conflictsTrustedNumber) {
            return ExitSignpostSafety.stripProvisionalSignpostFields(m)
        }

        // Atomic branch merge: replace any provisional OSM fields with this single winning branch
        val exitNums = if (keepValhallaNum) existing?.exitNumbers.orEmpty() else listOfNotNull(match.exitNumber?.takeIf { it.isNotBlank() })
        val exitBranches = if (keepValhallaBranch) existing?.exitBranches.orEmpty() else listOfNotNull(
            match.highwayNumber?.takeIf { it.isNotBlank() } ?: match.destinationRef?.takeIf { it.isNotBlank() }
        )
        val exitNames = if (keepValhallaName) existing?.exitNames.orEmpty() else listOfNotNull(match.connectionName?.takeIf { it.isNotBlank() })
        val exitTowards = if (keepValhallaTowards) existing?.exitTowards.orEmpty() else emptyList()

        val merged = HighwaySignpost(
            exitNumbers = exitNums,
            exitBranches = exitBranches,
            exitTowards = exitTowards,
            exitNames = exitNames
        )
        if (!merged.hasContent) return ExitSignpostSafety.stripProvisionalSignpostFields(m)

        val hasValhallaField = keepValhallaNum || keepValhallaBranch || keepValhallaName || keepValhallaTowards
        val hasOsmField = (!keepValhallaNum && exitNums.isNotEmpty() && matchFieldSource == ExitFieldSource.OSM_BRANCH_VERIFIED) ||
            (!keepValhallaBranch && exitBranches.isNotEmpty() && matchFieldSource == ExitFieldSource.OSM_BRANCH_VERIFIED) ||
            (!keepValhallaName && exitNames.isNotEmpty() && matchFieldSource == ExitFieldSource.OSM_BRANCH_VERIFIED)
        val updatedSource = when {
            hasValhallaField && hasOsmField -> ExitInfoSource.BOTH
            hasValhallaField -> ExitInfoSource.VALHALLA
            matchFieldSource == ExitFieldSource.OSM_BRANCH_VERIFIED -> ExitInfoSource.OSM
            else -> m.exitInfoSource
        }
        val updatedProv = SignpostProvenance(
            numberSource = when {
                keepValhallaNum -> prov.numberSource
                exitNums.isNotEmpty() -> matchFieldSource
                else -> ExitFieldSource.NONE
            },
            branchSource = when {
                keepValhallaBranch -> prov.branchSource
                exitBranches.isNotEmpty() -> matchFieldSource
                else -> ExitFieldSource.NONE
            },
            towardsSource = if (keepValhallaTowards) prov.towardsSource else ExitFieldSource.NONE,
            nameSource = when {
                keepValhallaName -> prov.nameSource
                exitNames.isNotEmpty() -> matchFieldSource
                else -> ExitFieldSource.NONE
            },
            matchedDatasetId = match.datasetId,
            matchedRecordId = match.sourceRecordId,
            matchedConfidence = match.confidence
        )
        return m.copy(
            signpost = merged,
            exitInfoSource = updatedSource,
            osmExitNodeId = match.osmNodeId ?: m.osmExitNodeId,
            signpostProvenance = updatedProv
        )
    }

    private fun enrichSingleManeuverLanes(
        route: OfflineRoute,
        m: RouteManeuver,
        reader: AdvancedRoadDataReader
    ): RouteManeuver {
        if (m.type == ManeuverType.DEPART || m.type == ManeuverType.ARRIVE) return m
        val sample = sampleApproachPoint(route, m) ?: return m
        val wayCandidates = runCatching {
            reader.queryOsmLaneWaysNear(sample.lat, sample.lon, padDeg = LANE_MANEUVER_PAD_DEG, limitPerPack = 48)
        }.getOrDefault(emptyList())
        if (wayCandidates.isEmpty()) return m

        val incomingWayId = route.edgeWayIdsByShapeIndex[sample.edgeShapeIndex]?.takeIf { it > 0L }
        val isRamp = route.edgeUseByShapeIndex[sample.edgeShapeIndex]?.contains("ramp", ignoreCase = true)
        // Use incoming road name ONLY (not destination street on turn maneuvers!)
        val incomingIdent = resolveIncomingStreetName(route, m)
        val matched = AdvancedLaneEnricher.matchApproachOsmLaneWay(
            approachLat = sample.lat,
            approachLon = sample.lon,
            approachBearingDeg = sample.bearingDeg?.toFloat(),
            isRouteRamp = isRamp,
            routeRoadIdentifier = incomingIdent,
            preferredWayId = incomingWayId,
            candidates = wayCandidates
        ) ?: return m
        return AdvancedLaneEnricher.enrichManeuverLanes(m, matched, sample.bearingDeg)
    }

    private fun resolveIncomingStreetName(route: OfflineRoute, m: RouteManeuver): String? {
        val listIdx = route.maneuvers.indexOfFirst { it.index == m.index }
        if (listIdx > 0) {
            val prevStreet = route.maneuvers[listIdx - 1].streetNames.firstOrNull { it.isNotBlank() }
            if (prevStreet != null) return prevStreet
        }
        return if (m.type == ManeuverType.STRAIGHT) m.streetNames.firstOrNull { it.isNotBlank() } else null
    }

    /**
     * Collects outgoing edge way IDs strictly within the current maneuver boundary (never spilling
     * into a following decision when two maneuvers sit within 3 vertices) and stops if segment
     * geometry diverges sharply from the maneuver's initial outgoing bearing.
     */
    internal fun collectOutgoingWayIds(route: OfflineRoute, m: RouteManeuver): Set<Long> {
        if (route.edgeWayIdsByShapeIndex.isEmpty() || route.shape.isEmpty()) return emptySet()
        val start = m.beginShapeIndex.coerceIn(0, route.shape.lastIndex)
        val listIdx = route.maneuvers.indexOfFirst { it.index == m.index }
        val nextBegin = if (listIdx >= 0) {
            route.maneuvers.getOrNull(listIdx + 1)?.beginShapeIndex
        } else {
            null
        }
        val boundaryEnd = when {
            nextBegin != null && nextBegin > start -> minOf(route.shape.lastIndex, nextBegin - 1)
            nextBegin != null && nextBegin <= start -> start
            else -> minOf(route.shape.lastIndex, m.endShapeIndex.coerceAtLeast(start))
        }
        val end = minOf(boundaryEnd, maxOf(start, m.endShapeIndex.coerceAtLeast(start)))
        val baseBrg = computeOutgoingBearing(route, m)
        val out = LinkedHashSet<Long>()
        for (idx in start..end) {
            if (idx > start && baseBrg != null && idx + 1 < route.shape.size) {
                val segBrg = ValhallaResponseParser.bearingDegrees(route.shape[idx], route.shape[idx + 1])
                if (ValhallaResponseParser.angleDiffDegrees(baseBrg.toDouble(), segBrg) > 60.0) break
            }
            val id = route.edgeWayIdsByShapeIndex[idx]
            if (id != null && id > 0L) out.add(id)
        }
        return out
    }

    private fun computeOutgoingBearing(route: OfflineRoute, m: RouteManeuver): Float? {
        val idx = m.beginShapeIndex.coerceIn(0, route.shape.lastIndex)
        val listIdx = route.maneuvers.indexOfFirst { it.index == m.index }
        val nextBegin = if (listIdx >= 0) {
            route.maneuvers.getOrNull(listIdx + 1)?.beginShapeIndex?.coerceIn(idx, route.shape.lastIndex)
        } else {
            null
        }
        val maxEnd = nextBegin ?: route.shape.lastIndex
        val a = route.shape.getOrNull(idx) ?: return null
        val bIdx = (idx + 1).coerceAtMost(maxEnd)
        if (bIdx == idx) return null
        val b = route.shape.getOrNull(bIdx) ?: return null
        return if (a.lat != b.lat || a.lon != b.lon) {
            ValhallaResponseParser.bearingDegrees(a, b).toFloat()
        } else null
    }

    private fun fillMissingSpeedLimits(
        route: OfflineRoute,
        reader: AdvancedRoadDataReader
    ): Map<Int, Int> = AdvancedRoadCorridorEnricher.fillMissingSpeedLimits(route, reader)

    fun loadCorridorSignals(
        route: OfflineRoute,
        existingHazards: List<RoadHazardPoint>,
        reader: AdvancedRoadDataReader?
    ): List<RoadHazardPoint> = AdvancedRoadCorridorEnricher.loadCorridorSignals(route, existingHazards, reader)

    fun lookupFallbackSpeedMph(
        reader: AdvancedRoadDataReader?,
        extrasDbReader: ExtrasDbReader?,
        lat: Double,
        lon: Double,
        headingDegrees: Float?,
        routeRoadIdentifier: String? = null,
        isRouteRamp: Boolean? = null
    ): Int? = AdvancedRoadCorridorEnricher.lookupFallbackSpeedMph(
        reader, extrasDbReader, lat, lon, headingDegrees, routeRoadIdentifier, isRouteRamp
    )
}

package com.example.navigation

import com.example.data.packs.OsmLaneRepository
import com.example.data.packs.RouteOsmLaneData

/**
 * Core `osm_exit_nodes` helpers extracted from [OsmLaneTagParser] so both files remain concise
 * and easy to audit.
 */
internal object OsmCoreExitHelper {

    /**
     * Records nearest core `osm_exit_nodes` metadata strictly for internal diagnostics and
     * candidate comparison (`osmExitNodeId`, `matchedDatasetId`, `matchedRecordId`) WITHOUT
     * exposing unverified exit numbers, branches, destinations, or names in [RouteManeuver.signpost].
     */
    fun recordCoreOsmExitsInternalOnly(
        route: OfflineRoute,
        osmData: RouteOsmLaneData
    ): OfflineRoute {
        if (route.maneuvers.isEmpty()) return route
        var changed = false
        val updated = route.maneuvers.map { maneuver ->
            val osmExit = if (OsmLaneRepository.isExitOrForkManeuver(maneuver.type)) {
                osmData.exitNodesByManeuverIndex[maneuver.index]
            } else {
                null
            }
            if (osmExit == null) {
                maneuver
            } else {
                val p = maneuver.signpostProvenance
                val updatedProv = if (p.matchedDatasetId == null && p.matchedRecordId == null) {
                    p.copy(
                        matchedDatasetId = "osm_exit_nodes_core",
                        matchedRecordId = osmExit.nodeId.toString()
                    )
                } else {
                    p
                }
                if (maneuver.osmExitNodeId != osmExit.nodeId || updatedProv != p) {
                    changed = true
                    maneuver.copy(
                        osmExitNodeId = osmExit.nodeId,
                        signpostProvenance = updatedProv
                    )
                } else {
                    maneuver
                }
            }
        }
        return if (changed) route.copy(maneuvers = updated) else route
    }

    /**
     * Legacy A4 cross-check: fills ONLY missing fields from core `osm_exit_nodes` marked as
     * [ExitFieldSource.OSM_CORE_PROVISIONAL] (never user-visible unless later branch-verified or
     * explicitly requested by the historical negative-control flag).
     */
    fun enrichRouteWithOsmExitsProvisional(
        route: OfflineRoute,
        osmData: RouteOsmLaneData
    ): OfflineRoute {
        if (route.maneuvers.isEmpty()) return route
        var changed = false
        val updated = route.maneuvers.map { maneuver ->
            val existing = maneuver.signpost
            val hasValhalla = existing?.hasContent == true
            val osmExit = if (OsmLaneRepository.isExitOrForkManeuver(maneuver.type)) {
                osmData.exitNodesByManeuverIndex[maneuver.index]
            } else {
                null
            }
            if (osmExit == null || !osmExit.hasUsefulInfo) {
                val src = if (hasValhalla) ExitInfoSource.VALHALLA else ExitInfoSource.NONE
                if (maneuver.exitInfoSource != src || maneuver.osmExitNodeId != osmExit?.nodeId) {
                    changed = true
                    maneuver.copy(exitInfoSource = src, osmExitNodeId = osmExit?.nodeId)
                } else {
                    maneuver
                }
            } else {
                val mergedSignpost = HighwaySignpost(
                    exitNumbers = existing?.exitNumbers.orEmpty().ifEmpty { splitOsmTag(osmExit.ref) },
                    exitBranches = existing?.exitBranches.orEmpty().ifEmpty { splitOsmTag(osmExit.destinationRef) },
                    exitTowards = existing?.exitTowards.orEmpty().ifEmpty {
                        splitOsmTag(osmExit.destination).ifEmpty { splitOsmTag(osmExit.exitTo) }
                    },
                    exitNames = existing?.exitNames.orEmpty().ifEmpty { splitOsmTag(osmExit.name) }
                )
                val source = when {
                    hasValhalla -> ExitInfoSource.BOTH
                    mergedSignpost.hasContent -> ExitInfoSource.OSM
                    else -> ExitInfoSource.NONE
                }
                val prov = SignpostProvenance(
                    numberSource = when {
                        !existing?.exitNumbers.isNullOrEmpty() -> maneuver.signpostProvenance.numberSource
                            .takeUnless { it == ExitFieldSource.NONE } ?: ExitFieldSource.VALHALLA
                        mergedSignpost.exitNumbers.isNotEmpty() -> ExitFieldSource.OSM_CORE_PROVISIONAL
                        else -> ExitFieldSource.NONE
                    },
                    branchSource = when {
                        !existing?.exitBranches.isNullOrEmpty() -> maneuver.signpostProvenance.branchSource
                            .takeUnless { it == ExitFieldSource.NONE } ?: ExitFieldSource.VALHALLA
                        mergedSignpost.exitBranches.isNotEmpty() -> ExitFieldSource.OSM_CORE_PROVISIONAL
                        else -> ExitFieldSource.NONE
                    },
                    towardsSource = when {
                        !existing?.exitTowards.isNullOrEmpty() -> maneuver.signpostProvenance.towardsSource
                            .takeUnless { it == ExitFieldSource.NONE } ?: ExitFieldSource.VALHALLA
                        mergedSignpost.exitTowards.isNotEmpty() -> ExitFieldSource.OSM_CORE_PROVISIONAL
                        else -> ExitFieldSource.NONE
                    },
                    nameSource = when {
                        !existing?.exitNames.isNullOrEmpty() -> maneuver.signpostProvenance.nameSource
                            .takeUnless { it == ExitFieldSource.NONE } ?: ExitFieldSource.VALHALLA
                        mergedSignpost.exitNames.isNotEmpty() -> ExitFieldSource.OSM_CORE_PROVISIONAL
                        else -> ExitFieldSource.NONE
                    },
                    matchedDatasetId = "osm_exit_nodes_core",
                    matchedRecordId = osmExit.nodeId.toString()
                )
                changed = true
                maneuver.copy(
                    signpost = mergedSignpost.takeIf { it.hasContent },
                    exitInfoSource = source,
                    osmExitNodeId = osmExit.nodeId,
                    signpostProvenance = prov
                )
            }
        }
        return if (changed) route.copy(maneuvers = updated) else route
    }

    private fun splitOsmTag(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(';').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }
}

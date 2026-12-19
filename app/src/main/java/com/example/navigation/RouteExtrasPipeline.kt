package com.example.navigation

import com.example.data.packs.AdvancedRoadDataReader
import com.example.data.packs.RouteOsmLaneData

/**
 * Single production route-extras enrichment pipeline guaranteeing proper exit selection order:
 * 1. Core OSM lane restrictions and lane section profiles run first (without locking in naive
 *    150 m nearest-node exit numbers).
 * 2. When an optional Advanced Road Data pack is installed, unified exit matching evaluates
 *    BOTH core `osm_exit_nodes` candidates AND pack `highway_exits`/`osm_exit_nodes` together
 *    while preserving all authoritative Valhalla signpost fields.
 * 3. With no valid pack (missing, legacy, or corrupt), unverified nearest-node core exit data is
 *    kept STRICTLY INTERNAL (`osmExitNodeId` + `matchedDatasetId` / `matchedRecordId`) and NEVER
 *    exposed in user-visible `signpost`, banners, junction views, Android Auto templates, or speech.
 */
object RouteExtrasPipeline {

    fun enrich(
        route: OfflineRoute,
        osmData: RouteOsmLaneData?,
        hpmsThroughLanesLookup: ((edgeShapeIndex: Int, wayId: Long?) -> Int?)? = null,
        advancedRoadDataReader: AdvancedRoadDataReader? = null,
        legacyNearestNodeFirst: Boolean = false
    ): OfflineRoute {
        val withRestrictionsAndProfiles = if (osmData != null) {
            val restricted = OsmLaneTagParser.enrichRouteWithOsmRestrictions(route, osmData)
            val profiled = LaneSectionProfiler.enrichRouteWithProfiles(restricted, osmData.waysById, hpmsThroughLanesLookup)
            if (legacyNearestNodeFirst) {
                OsmLaneTagParser.enrichRouteWithOsmExits(profiled, osmData)
            } else {
                profiled
            }
        } else {
            LaneSectionProfiler.enrichRouteWithProfiles(route, emptyMap(), hpmsThroughLanesLookup)
        }

        val withInternalCore = if (osmData != null && !legacyNearestNodeFirst) {
            OsmLaneTagParser.recordCoreOsmExitsInternalOnly(withRestrictionsAndProfiles, osmData)
        } else {
            withRestrictionsAndProfiles
        }

        val hasValidAdvPack = advancedRoadDataReader?.hasAnyValidPack() == true
        if (hasValidAdvPack) {
            val enriched = AdvancedRoadRouteEnricher.enrichRouteExitsAndSpeedLimits(
                route = withInternalCore,
                reader = advancedRoadDataReader,
                osmData = osmData
            )
            return if (legacyNearestNodeFirst) enriched else stripAllProvisional(enriched)
        }

        // No valid advanced pack: preserve internal core node linkage without leaking unverified
        // nearest-node exit numbers, names, or destinations into user-visible signposts.
        return if (legacyNearestNodeFirst) withInternalCore else stripAllProvisional(withInternalCore)
    }

    private fun stripAllProvisional(route: OfflineRoute): OfflineRoute {
        var changed = false
        val cleaned = route.maneuvers.map { m ->
            val next = ExitSignpostSafety.stripProvisionalSignpostFields(m)
            if (next !== m) changed = true
            next
        }
        return if (changed) route.copy(maneuvers = cleaned) else route
    }
}

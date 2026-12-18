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
 * 3. Only when NO valid Advanced Road Data pack is installed does the legacy core nearest-node
 *    fallback run (marking those fields as [ExitFieldSource.OSM_CORE_PROVISIONAL]).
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

        val hasValidAdvPack = advancedRoadDataReader?.hasAnyValidPack() == true
        if (hasValidAdvPack) {
            return AdvancedRoadRouteEnricher.enrichRouteExitsAndSpeedLimits(
                route = withRestrictionsAndProfiles,
                reader = advancedRoadDataReader,
                osmData = osmData
            )
        }

        return if (osmData != null && !legacyNearestNodeFirst) {
            OsmLaneTagParser.enrichRouteWithOsmExits(withRestrictionsAndProfiles, osmData)
        } else {
            withRestrictionsAndProfiles
        }
    }
}

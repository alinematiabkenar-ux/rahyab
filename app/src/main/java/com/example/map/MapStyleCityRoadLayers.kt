package com.example.map

import org.json.JSONArray
import org.json.JSONObject

/**
 * M2/M3/M4/M5: Builds road hierarchy layers with casings, tunnels (dashed & translucent),
 * bridges (darker casing), railways (gray line + cross ticks at z15+), one-way arrows (z17+),
 * and mode-specific overlays (semi-transparent satellite roads, dashed brown terrain trails).
 */
internal object MapStyleCityRoadLayers {

    private fun isTunnelExpr(): JSONArray = JSONArray()
        .put("any")
        .put(JSONArray().put("==").put(JSONArray().put("get").put("is_tunnel")).put(true))
        .put(JSONArray().put("==").put(JSONArray().put("get").put("brunnel")).put("tunnel"))

    private fun isBridgeExpr(): JSONArray = JSONArray()
        .put("any")
        .put(JSONArray().put("==").put(JSONArray().put("get").put("is_bridge")).put(true))
        .put(JSONArray().put("==").put(JSONArray().put("get").put("brunnel")).put("bridge"))

    private fun notTunnelNotBridgeExpr(): JSONArray = JSONArray()
        .put("all")
        .put(JSONArray().put("!").put(isTunnelExpr()))
        .put(JSONArray().put("!").put(isBridgeExpr()))

    fun addRoadNetworkLayers(
        layers: JSONArray,
        sourceId: String,
        palette: MapPalette,
        isCar: Boolean,
        displayMode: MapDisplayMode
    ) {
        val roadScale = if (isCar || displayMode == MapDisplayMode.DRIVE_SIMPLE) 1.32 else 1.0
        val isSat = displayMode == MapDisplayMode.SATELLITE
        val isSimple = displayMode == MapDisplayMode.DRIVE_SIMPLE

        // 1. Tunnels (dashed + translucent underneath surface roads)
        if (!isSat) {
            layers.put(JSONObject().apply {
                put("id", "${sourceId}_roads_tunnel")
                put("type", "line")
                put("source", sourceId)
                put("source-layer", "roads")
                put("filter", JSONArray().put("all").put(isTunnelExpr())
                    .put(MapStylePaletteAndExprs.kindInFilter("highway", "major_road", "medium_road", "minor_road", "service")))
                put("layout", JSONObject().put("line-cap", "butt").put("line-join", "round"))
                put("paint", JSONObject().apply {
                    put("line-color", palette.tunnelFill)
                    put("line-opacity", 0.55)
                    put("line-dasharray", JSONArray().put(2.2).put(2.0))
                    put("line-width", zoomWidth(10 to 1.2 * roadScale, 14 to 3.4 * roadScale, 17 to 7.2 * roadScale))
                })
            })
        }

        // 2. Terrain trails (dashed brown at z13+)
        if (displayMode == MapDisplayMode.TERRAIN) {
            layers.put(JSONObject().apply {
                put("id", "${sourceId}_terrain_trails")
                put("type", "line")
                put("source", sourceId)
                put("source-layer", "roads")
                put("minzoom", 13)
                put("filter", MapStylePaletteAndExprs.kindInFilter("path", "footway", "track", "bridleway", "cycleway", "trail"))
                put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
                put("paint", JSONObject().apply {
                    put("line-color", palette.trail)
                    put("line-dasharray", JSONArray().put(2.4).put(1.8))
                    put("line-width", zoomWidth(13 to 1.4, 16 to 2.8))
                })
            })
        }

        // 3. Surface road casings (skip on satellite hybrid so aerial imagery shines through)
        if (!isSat) {
            if (!isSimple) {
                addRoadLine(layers, "${sourceId}_roads_service_casing", sourceId,
                    JSONArray().put("all").put(notTunnelNotBridgeExpr()).put(MapStylePaletteAndExprs.kindInFilter("service", "other")),
                    palette.roadCasing, zoomWidth(14 to 1.4 * roadScale, 17 to 4.4 * roadScale), minZoom = 14)
            }
            addRoadLine(layers, "${sourceId}_roads_minor_casing", sourceId,
                JSONArray().put("all").put(notTunnelNotBridgeExpr()).put(MapStylePaletteAndExprs.kindEqFilter("minor_road")),
                palette.roadCasing, zoomWidth(12 to 1.4 * roadScale, 15 to 4.0 * roadScale, 18 to 8.4 * roadScale))
            addRoadLine(layers, "${sourceId}_roads_medium_casing", sourceId,
                JSONArray().put("all").put(notTunnelNotBridgeExpr()).put(MapStylePaletteAndExprs.kindEqFilter("medium_road")),
                palette.roadCasing, zoomWidth(10 to 1.8 * roadScale, 14 to 5.4 * roadScale, 17 to 10.6 * roadScale))
            addRoadLine(layers, "${sourceId}_roads_major_casing", sourceId,
                JSONArray().put("all").put(notTunnelNotBridgeExpr()).put(MapStylePaletteAndExprs.kindEqFilter("major_road")),
                palette.majorRoadCasing, zoomWidth(8 to 2.0 * roadScale, 13 to 5.8 * roadScale, 17 to 11.8 * roadScale))
            addRoadLine(layers, "${sourceId}_roads_highway_casing", sourceId,
                JSONArray().put("all").put(notTunnelNotBridgeExpr()).put(MapStylePaletteAndExprs.kindEqFilter("highway")),
                palette.highwayCasing, zoomWidth(6 to 2.2 * roadScale, 12 to 6.6 * roadScale, 16 to 12.6 * roadScale))
        }

        // 4. Surface road fills (or semi-transparent roads on SATELLITE hybrid)
        if (isSat) {
            addRoadLine(layers, "${sourceId}_roads_minor", sourceId,
                MapStylePaletteAndExprs.kindInFilter("minor_road", "service", "other"),
                "#FFFFFF", zoomWidth(12 to 0.9 * roadScale, 15 to 2.4 * roadScale, 18 to 5.5 * roadScale), opacity = 0.35)
            addRoadLine(layers, "${sourceId}_roads_major", sourceId,
                MapStylePaletteAndExprs.kindInFilter("major_road", "medium_road", "highway"),
                "#FDE047", zoomWidth(7 to 1.4 * roadScale, 13 to 4.0 * roadScale, 17 to 8.8 * roadScale), opacity = 0.55)
        } else {
            if (!isSimple) {
                addRoadLine(layers, "${sourceId}_roads_service", sourceId,
                    JSONArray().put("all").put(notTunnelNotBridgeExpr()).put(MapStylePaletteAndExprs.kindInFilter("service", "other")),
                    palette.serviceRoad, zoomWidth(14 to 0.8 * roadScale, 17 to 3.0 * roadScale), minZoom = 14)
            }
            addRoadLine(layers, "${sourceId}_roads_minor", sourceId,
                JSONArray().put("all").put(notTunnelNotBridgeExpr()).put(MapStylePaletteAndExprs.kindEqFilter("minor_road")),
                palette.minorRoad, zoomWidth(12 to 0.9 * roadScale, 15 to 2.6 * roadScale, 18 to 6.4 * roadScale))
            addRoadLine(layers, "${sourceId}_roads_medium", sourceId,
                JSONArray().put("all").put(notTunnelNotBridgeExpr()).put(MapStylePaletteAndExprs.kindEqFilter("medium_road")),
                palette.mediumRoad, zoomWidth(10 to 1.1 * roadScale, 14 to 3.6 * roadScale, 17 to 8.0 * roadScale))
            addRoadLine(layers, "${sourceId}_roads_major", sourceId,
                JSONArray().put("all").put(notTunnelNotBridgeExpr()).put(MapStylePaletteAndExprs.kindEqFilter("major_road")),
                palette.majorRoad, zoomWidth(8 to 1.3 * roadScale, 13 to 4.0 * roadScale, 17 to 9.2 * roadScale))
            addRoadLine(layers, "${sourceId}_roads_highway", sourceId,
                JSONArray().put("all").put(notTunnelNotBridgeExpr()).put(MapStylePaletteAndExprs.kindEqFilter("highway")),
                palette.highway, zoomWidth(6 to 1.5 * roadScale, 12 to 4.8 * roadScale, 16 to 10.0 * roadScale))
        }

        // 5. Transit railways (gray line + cross ticks at z15+, controlled by Transit detail toggle)
        layers.put(JSONObject().apply {
            put("id", "${sourceId}_railways")
            put("type", "line")
            put("source", sourceId)
            put("source-layer", "roads")
            put("minzoom", 11)
            put("filter", MapStylePaletteAndExprs.kindInFilter("rail", "railway", "light_rail", "tram", "subway"))
            if (isSat || isSimple) put("layout", JSONObject().put("visibility", "none"))
            put("paint", JSONObject().apply {
                put("line-color", palette.railway)
                put("line-width", zoomWidth(11 to 1.2, 15 to 2.2))
            })
        })
        layers.put(JSONObject().apply {
            put("id", "${sourceId}_railways_ticks")
            put("type", "line")
            put("source", sourceId)
            put("source-layer", "roads")
            put("minzoom", 15)
            put("filter", MapStylePaletteAndExprs.kindInFilter("rail", "railway", "light_rail", "tram", "subway"))
            if (isSat || isSimple) put("layout", JSONObject().put("visibility", "none"))
            put("paint", JSONObject().apply {
                put("line-color", palette.railway)
                put("line-width", 4.5)
                put("line-dasharray", JSONArray().put(0.35).put(2.4))
            })
        })

        // 5b. S4 Biking overlay (cycleways in solid green, shared paths in dashed green, z13+, toggled via visibility only)
        layers.put(JSONObject().apply {
            put("id", "${sourceId}${MapDetailsLayerController.SUFFIX_BIKING_CYCLEWAYS}")
            put("type", "line")
            put("source", sourceId)
            put("source-layer", "roads")
            put("minzoom", 13)
            put("filter", MapStylePaletteAndExprs.kindEqFilter("cycleway"))
            put("layout", JSONObject().apply {
                put("visibility", "none")
                put("line-cap", "round")
                put("line-join", "round")
            })
            put("paint", JSONObject().apply {
                put("line-color", "#16A34A")
                put("line-width", zoomWidth(13 to 2.0, 16 to 3.8))
            })
        })
        layers.put(JSONObject().apply {
            put("id", "${sourceId}${MapDetailsLayerController.SUFFIX_BIKING_SHARED_PATHS}")
            put("type", "line")
            put("source", sourceId)
            put("source-layer", "roads")
            put("minzoom", 13)
            put("filter", MapStylePaletteAndExprs.kindInFilter("path", "footway", "bridleway", "track"))
            put("layout", JSONObject().apply {
                put("visibility", "none")
                put("line-cap", "round")
                put("line-join", "round")
            })
            put("paint", JSONObject().apply {
                put("line-color", "#22C55E")
                put("line-dasharray", JSONArray().put(2.2).put(1.8))
                put("line-width", zoomWidth(13 to 1.6, 16 to 3.0))
            })
        })

        // 6. Bridges (darker casing + fill on top of standard roads and rivers)
        if (!isSat) {
            addRoadLine(layers, "${sourceId}_roads_bridge_casing", sourceId,
                JSONArray().put("all").put(isBridgeExpr())
                    .put(MapStylePaletteAndExprs.kindInFilter("highway", "major_road", "medium_road", "minor_road")),
                palette.bridgeCasing, zoomWidth(10 to 2.6 * roadScale, 14 to 6.8 * roadScale, 17 to 13.0 * roadScale), cap = "butt")
            addRoadLine(layers, "${sourceId}_roads_bridge_fill", sourceId,
                JSONArray().put("all").put(isBridgeExpr())
                    .put(MapStylePaletteAndExprs.kindInFilter("highway", "major_road", "medium_road", "minor_road")),
                palette.majorRoad, zoomWidth(10 to 1.6 * roadScale, 14 to 4.6 * roadScale, 17 to 9.4 * roadScale), cap = "butt")
        }

        // 7. One-way arrows at z17+
        if (!isSat && !isSimple) {
            layers.put(JSONObject().apply {
                put("id", "${sourceId}_roads_oneway_arrows")
                put("type", "symbol")
                put("source", sourceId)
                put("source-layer", "roads")
                put("minzoom", 17)
                put("filter", JSONArray().put("any")
                    .put(JSONArray().put("==").put(JSONArray().put("get").put("oneway")).put(1))
                    .put(JSONArray().put("==").put(JSONArray().put("get").put("oneway")).put("yes"))
                    .put(JSONArray().put("==").put(JSONArray().put("get").put("is_oneway")).put(true)))
                put("layout", JSONObject().apply {
                    put("symbol-placement", "line")
                    put("symbol-spacing", 120)
                    put("icon-image", MapStyleBuilder.IMAGE_ONEWAY_ARROW)
                    put("icon-size", 0.55)
                    put("icon-rotation-alignment", "map")
                    put("icon-allow-overlap", false)
                })
            })
        }
    }

    private fun addRoadLine(
        layers: JSONArray,
        id: String,
        sourceId: String,
        filter: JSONArray,
        color: String,
        widthExpr: JSONArray,
        minZoom: Int? = null,
        opacity: Double? = null,
        cap: String = "round"
    ) {
        layers.put(JSONObject().apply {
            put("id", id)
            put("type", "line")
            put("source", sourceId)
            put("source-layer", "roads")
            if (minZoom != null) put("minzoom", minZoom)
            put("filter", filter)
            put("layout", JSONObject().put("line-cap", cap).put("line-join", "round"))
            put("paint", JSONObject().apply {
                put("line-color", color)
                put("line-width", widthExpr)
                if (opacity != null) put("line-opacity", opacity)
            })
        })
    }

    private fun zoomWidth(vararg stops: Pair<Int, Double>): JSONArray {
        val arr = JSONArray().put("interpolate").put(JSONArray().put("linear")).put(JSONArray().put("zoom"))
        for ((z, w) in stops) {
            arr.put(z).put(w)
        }
        return arr
    }
}

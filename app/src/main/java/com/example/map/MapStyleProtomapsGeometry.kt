package com.example.map

import org.json.JSONArray
import org.json.JSONObject

/**
 * M2/M3/M4/M5: Protomaps v4/v3 geometry layers:
 * - Base landuse fills (13+ kinds in CITY/TERRAIN; water & parks only in DRIVE_SIMPLE)
 * - Water fill, darker outline, and zoom-scaled rivers (`physical_line` + `water` waterways)
 * - 2D buildings from z15 and 3D extruded buildings from z16 (default 6 m, vertical gradient)
 * - Delegates road network hierarchy, casings, bridges, tunnels, railways, and one-way arrows to [MapStyleCityRoadLayers]
 */
internal object MapStyleProtomapsGeometry {

    fun addProtomapsBaseLandAndWaterLayers(
        layers: JSONArray,
        sourceId: String,
        palette: MapPalette,
        displayMode: MapDisplayMode,
        isNightMode: Boolean = false
    ) {
        if (displayMode == MapDisplayMode.SATELLITE) return

        layers.put(JSONObject().apply {
            put("id", "${sourceId}_earth")
            put("type", "fill")
            put("source", sourceId)
            put("source-layer", "earth")
            put("paint", JSONObject().put("fill-color", palette.land))
        })

        val isSimpleNight = displayMode == MapDisplayMode.DRIVE_SIMPLE && isNightMode
        if (displayMode == MapDisplayMode.DRIVE_SIMPLE) {
            if (!isSimpleNight) {
                addLanduseFill(
                    layers, "${sourceId}_landuse_park", sourceId,
                    MapStylePaletteAndExprs.kindInFilter("park", "national_park", "nature_reserve", "forest", "wood", "garden"),
                    palette.park, 0.50
                )
            }
        } else {
            val isTerrain = displayMode == MapDisplayMode.TERRAIN
            val nightBoost = if (isNightMode) 0.12 else 0.0
            val forestOpacity = ((if (isTerrain) 0.78 else 0.62) + nightBoost).coerceAtMost(0.88)
            addLanduseFill(layers, "${sourceId}_landuse_farmland", sourceId,
                MapStylePaletteAndExprs.kindInFilter("farmland", "farmyard", "orchard", "vineyard"), palette.farmland, (0.65 + nightBoost).coerceAtMost(0.85))
            addLanduseFill(layers, "${sourceId}_landuse_industrial", sourceId,
                MapStylePaletteAndExprs.kindInFilter("industrial", "quarry", "military"), palette.industrial, (0.65 + nightBoost).coerceAtMost(0.85))
            addLanduseFill(layers, "${sourceId}_landuse_commercial", sourceId,
                MapStylePaletteAndExprs.kindInFilter("commercial", "retail", "residential"), palette.commercial, (0.58 + nightBoost).coerceAtMost(0.82))
            addLanduseFill(layers, "${sourceId}_landuse_airport", sourceId,
                MapStylePaletteAndExprs.kindInFilter("aerodrome", "airport", "runway", "taxiway"), palette.airport, (0.72 + nightBoost).coerceAtMost(0.88))
            addLanduseFill(layers, "${sourceId}_landuse_education", sourceId,
                MapStylePaletteAndExprs.kindInFilter("school", "college", "university"), palette.education, (0.72 + nightBoost).coerceAtMost(0.88))
            addLanduseFill(layers, "${sourceId}_landuse_hospital", sourceId,
                MapStylePaletteAndExprs.kindInFilter("hospital", "clinic"), palette.hospital, (0.72 + nightBoost).coerceAtMost(0.88))
            addLanduseFill(layers, "${sourceId}_landuse_cemetery", sourceId,
                MapStylePaletteAndExprs.kindEqFilter("cemetery"), palette.cemetery, (0.70 + nightBoost).coerceAtMost(0.85))
            addLanduseFill(layers, "${sourceId}_landuse_beach", sourceId,
                MapStylePaletteAndExprs.kindInFilter("beach", "sand"), palette.beach, (0.75 + nightBoost).coerceAtMost(0.88))
            addLanduseFill(layers, "${sourceId}_landuse_grass", sourceId,
                MapStylePaletteAndExprs.kindInFilter("grass", "meadow", "scrub"), palette.grass, (0.62 + nightBoost).coerceAtMost(0.85))
            addLanduseFill(layers, "${sourceId}_landuse_forest", sourceId,
                MapStylePaletteAndExprs.kindInFilter("forest", "wood"), palette.forest, forestOpacity)
            addLanduseFill(layers, "${sourceId}_landuse_park", sourceId,
                MapStylePaletteAndExprs.kindInFilter("park", "national_park", "nature_reserve", "garden"), palette.park, (0.68 + nightBoost).coerceAtMost(0.88))
            addLanduseFill(layers, "${sourceId}_landuse_golf", sourceId,
                MapStylePaletteAndExprs.kindEqFilter("golf_course"), palette.golf, (0.70 + nightBoost).coerceAtMost(0.85))
            addLanduseFill(layers, "${sourceId}_landuse_pitch", sourceId,
                MapStylePaletteAndExprs.kindInFilter("pitch", "playground", "stadium", "recreation_ground"), palette.pitch, (0.72 + nightBoost).coerceAtMost(0.88))
        }

        // Water polygons + outline (omitted in DRIVE_SIMPLE night for clean dark background)
        layers.put(JSONObject().apply {
            put("id", "${sourceId}_water")
            put("type", "fill")
            put("source", sourceId)
            put("source-layer", "water")
            put("paint", JSONObject().put("fill-color", palette.water))
        })
        if (!isSimpleNight) {
            layers.put(JSONObject().apply {
                put("id", "${sourceId}_water_outline")
                put("type", "line")
                put("source", sourceId)
                put("source-layer", "water")
                put("minzoom", 10)
                put("paint", JSONObject().apply {
                    put("line-color", palette.waterOutline)
                    put("line-width", if (isNightMode) 1.1 else 0.9)
                    put("line-opacity", if (isNightMode) 0.85 else 0.75)
                })
            })
        }

        // Rivers & streams with width scaling by zoom
        layers.put(JSONObject().apply {
            put("id", "${sourceId}_waterway_rivers")
            put("type", "line")
            put("source", sourceId)
            put("source-layer", "physical_line")
            put("minzoom", 8)
            put("filter", MapStylePaletteAndExprs.kindInFilter("river", "stream", "canal", "waterway"))
            put("layout", JSONObject().put("line-cap", "round").put("line-join", "round"))
            put("paint", JSONObject().apply {
                put("line-color", palette.water)
                put("line-width", JSONArray()
                    .put("interpolate").put(JSONArray().put("linear")).put(JSONArray().put("zoom"))
                    .put(8).put(0.8)
                    .put(12).put(2.2)
                    .put(16).put(5.5))
            })
        })
    }

    fun addProtomapsBuildingsAndRoadsLayers(
        layers: JSONArray,
        sourceId: String,
        palette: MapPalette,
        isCar: Boolean = false,
        displayMode: MapDisplayMode = MapDisplayMode.CITY
    ) {
        if (displayMode == MapDisplayMode.CITY || displayMode == MapDisplayMode.TERRAIN) {
            layers.put(JSONObject().apply {
                put("id", "${sourceId}_buildings")
                put("type", "fill")
                put("source", sourceId)
                put("source-layer", "buildings")
                put("minzoom", 15)
                put("paint", JSONObject().apply {
                    put("fill-color", palette.building)
                    put("fill-outline-color", palette.buildingOutline)
                    put("fill-opacity", 0.80)
                })
            })
            layers.put(JSONObject().apply {
                put("id", "${sourceId}${MapStyleBuilder.LAYER_BUILDINGS_3D_SUFFIX}")
                put("type", "fill-extrusion")
                put("source", sourceId)
                put("source-layer", "buildings")
                put("minzoom", 16)
                put("layout", JSONObject().put("visibility", "none"))
                put("paint", JSONObject().apply {
                    put("fill-extrusion-color", palette.building3d)
                    put(
                        "fill-extrusion-height",
                        JSONArray()
                            .put("interpolate").put(JSONArray().put("linear")).put(JSONArray().put("zoom"))
                            .put(16.0).put(0.0)
                            .put(16.5).put(
                                JSONArray()
                                    .put("coalesce")
                                    .put(JSONArray().put("to-number").put(JSONArray().put("get").put("height")))
                                    .put(6.0)
                            )
                    )
                    put(
                        "fill-extrusion-base",
                        JSONArray()
                            .put("coalesce")
                            .put(JSONArray().put("to-number").put(JSONArray().put("get").put("min_height")))
                            .put(0.0)
                    )
                    put(
                        "fill-extrusion-opacity",
                        JSONArray()
                            .put("interpolate").put(JSONArray().put("linear")).put(JSONArray().put("zoom"))
                            .put(16.0).put(0.0)
                            .put(16.6).put(0.84)
                    )
                    put("fill-extrusion-vertical-gradient", true)
                })
            })
        }

        MapStyleCityRoadLayers.addRoadNetworkLayers(layers, sourceId, palette, isCar, displayMode)

        if (displayMode != MapDisplayMode.SATELLITE) {
            layers.put(JSONObject().apply {
                put("id", "${sourceId}_boundaries")
                put("type", "line")
                put("source", sourceId)
                put("source-layer", "boundaries")
                put("paint", JSONObject().apply {
                    put("line-color", palette.boundary)
                    put("line-width", 1.3)
                    put("line-dasharray", JSONArray().put(3).put(2))
                })
            })
        }
    }

    private fun addLanduseFill(
        layers: JSONArray,
        id: String,
        sourceId: String,
        filter: JSONArray,
        color: String,
        opacity: Double
    ) {
        layers.put(JSONObject().apply {
            put("id", id)
            put("type", "fill")
            put("source", sourceId)
            put("source-layer", "landuse")
            put("filter", filter)
            put("paint", JSONObject().apply {
                put("fill-color", color)
                put("fill-opacity", opacity)
            })
        })
    }
}

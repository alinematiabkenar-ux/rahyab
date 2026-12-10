package com.example.map

import com.example.i18n.AppLanguage
import org.json.JSONArray
import org.json.JSONObject

/**
 * M2/M3/M4/M5: Protomaps POI vector icons, landmark labels (z14+), house numbers (z18),
 * terrain peaks, neighbourhood, locality (city/town), and region symbol layers.
 */
internal object MapStyleProtomapsPlaceLabels {

    fun addPlaceAndPoiLabels(
        layers: JSONArray,
        sourceId: String,
        palette: MapPalette,
        language: AppLanguage,
        isCar: Boolean = false,
        displayMode: MapDisplayMode = MapDisplayMode.CITY,
        isNightMode: Boolean = false
    ) {
        val isSimple = displayMode == MapDisplayMode.DRIVE_SIMPLE
        val isSat = displayMode == MapDisplayMode.SATELLITE
        val isTerrain = displayMode == MapDisplayMode.TERRAIN
        val textScale = if (isCar || isSimple) 1.15 else 1.0
        val haloWidth = if (isSat) 2.2 else 1.6
        val localizedName = MapStylePaletteAndExprs.localizedPlaceNameExpr(language)

        val poiIconMatchExpr = JSONArray()
            .put("match")
            .put(MapStylePaletteAndExprs.protomapsKindExpr())
            .put("fuel").put(MapStyleBuilder.IMAGE_POI_GAS)
            .put("charging_station").put(MapStyleBuilder.IMAGE_POI_EV)
            .put("parking").put(MapStyleBuilder.IMAGE_POI_PARKING)
            .put(JSONArray().put("restaurant").put("fast_food")).put(MapStyleBuilder.IMAGE_POI_RESTAURANT)
            .put("cafe").put(MapStyleBuilder.IMAGE_POI_CAFE)
            .put(JSONArray().put("supermarket").put("grocery").put("convenience").put("mall")).put(MapStyleBuilder.IMAGE_POI_GROCERY)
            .put("pharmacy").put(MapStyleBuilder.IMAGE_POI_PHARMACY)
            .put(JSONArray().put("hospital").put("clinic")).put(MapStyleBuilder.IMAGE_POI_HOSPITAL)
            .put(JSONArray().put("school").put("university").put("college")).put(MapStyleBuilder.IMAGE_POI_SCHOOL)
            .put(JSONArray().put("bank").put("atm")).put(MapStyleBuilder.IMAGE_POI_BANK)
            .put(JSONArray().put("hotel").put("motel").put("hostel")).put(MapStyleBuilder.IMAGE_POI_HOTEL)
            .put(JSONArray().put("airport").put("aerodrome")).put(MapStyleBuilder.IMAGE_POI_AIRPORT)
            .put(JSONArray().put("park").put("garden").put("nature_reserve")).put(MapStyleBuilder.IMAGE_POI_PARK)
            .put(JSONArray().put("toilets").put("toilet").put("restroom")).put(MapStyleBuilder.IMAGE_POI_TOILET)
            .put("")

        // 1. Landmarks (university, hospital, stadium, airport, mall) larger with label at z14+
        if (!isSimple) {
            layers.put(JSONObject().apply {
                put("id", "${sourceId}_label_landmarks")
                put("type", "symbol")
                put("source", sourceId)
                put("source-layer", "pois")
                put("minzoom", 14)
                put(
                    "filter",
                    JSONArray()
                        .put("all")
                        .put(JSONArray().put("has").put("name"))
                        .put(MapStylePaletteAndExprs.kindInFilter("university", "hospital", "stadium", "airport", "aerodrome", "mall"))
                )
                put("layout", JSONObject().apply {
                    put("icon-image", poiIconMatchExpr)
                    put("icon-size", 0.85)
                    put("icon-allow-overlap", false)
                    put("icon-padding", 5)
                    put("text-field", localizedName)
                    put("text-font", JSONArray().put(MapStyleBuilder.FONT_MEDIUM))
                    put("text-size", 12.5 * textScale)
                    put("text-anchor", "top")
                    put("text-offset", JSONArray().put(0.0).put(1.05))
                    put("text-max-width", 9)
                    put("text-padding", 6)
                })
                put("paint", JSONObject().apply {
                    put("text-color", palette.cityLabel)
                    put("text-halo-color", palette.labelHalo)
                    put("text-halo-width", haloWidth + 0.3)
                })
            })
        }

        // 2. Standard POIs (DRIVE_SIMPLE night strictly limits POIs to fuel, EV, parking; day also keeps hospital)
        val poiKindsFilter = when {
            isSimple && isNightMode -> MapStylePaletteAndExprs.kindInFilter("fuel", "charging_station", "parking")
            isSimple -> MapStylePaletteAndExprs.kindInFilter("fuel", "charging_station", "parking", "hospital")
            else -> MapStylePaletteAndExprs.kindInFilter(
                "hospital", "clinic", "pharmacy", "fuel", "charging_station",
                "supermarket", "grocery", "convenience", "school", "university", "college",
                "parking", "bank", "atm", "restaurant", "fast_food", "cafe",
                "library", "airport", "aerodrome", "train_station", "bus_station",
                "police", "fire_station", "post_office", "hotel", "motel",
                "museum", "stadium", "mall", "park", "toilets", "toilet"
            )
        }
        layers.put(JSONObject().apply {
            put("id", "${sourceId}_label_pois")
            put("type", "symbol")
            put("source", sourceId)
            put("source-layer", "pois")
            put("minzoom", 15)
            put("filter", JSONArray().put("all").put(JSONArray().put("has").put("name")).put(poiKindsFilter))
            put("layout", JSONObject().apply {
                put("icon-image", poiIconMatchExpr)
                put("icon-size", if (isSimple) 0.72 else 0.65)
                put("icon-allow-overlap", false)
                put("icon-padding", 4)
                put("text-field", localizedName)
                put("text-font", JSONArray().put(MapStyleBuilder.FONT_REGULAR))
                put("text-size", 11.0 * textScale)
                put("text-anchor", "top")
                put("text-offset", JSONArray().put(0.0).put(0.95))
                put("text-max-width", 8)
                put("text-padding", 6)
                put("text-optional", true)
            })
            put("paint", JSONObject().apply {
                put("text-color", palette.poiLabel)
                put("text-halo-color", palette.labelHalo)
                put("text-halo-width", haloWidth)
            })
        })

        // 2b. S4 Transit stations & stops (visibility controlled by Transit detail toggle)
        layers.put(JSONObject().apply {
            put("id", "${sourceId}${MapDetailsLayerController.SUFFIX_TRANSIT_STATIONS}")
            put("type", "symbol")
            put("source", sourceId)
            put("source-layer", "pois")
            put("minzoom", 13)
            put(
                "filter",
                MapStylePaletteAndExprs.kindInFilter(
                    "train_station", "subway_entrance", "station",
                    "bus_station", "bus_stop", "tram_stop", "ferry_terminal", "light_rail"
                )
            )
            put("layout", JSONObject().apply {
                put("visibility", "none")
                put("text-field", localizedName)
                put("text-font", JSONArray().put(MapStyleBuilder.FONT_MEDIUM))
                put("text-size", 11.0 * textScale)
                put("text-max-width", 8)
                put("text-padding", 4)
            })
            put("paint", JSONObject().apply {
                put("text-color", "#0EA5E9")
                put("text-halo-color", palette.labelHalo)
                put("text-halo-width", haloWidth)
            })
        })

        // 2c. S4 Parking POIs (visibility controlled by Parking detail toggle)
        layers.put(JSONObject().apply {
            put("id", "${sourceId}${MapDetailsLayerController.SUFFIX_DETAIL_PARKING_POIS}")
            put("type", "symbol")
            put("source", sourceId)
            put("source-layer", "pois")
            put("minzoom", 14)
            put("filter", MapStylePaletteAndExprs.kindEqFilter("parking"))
            put("layout", JSONObject().apply {
                put("visibility", "none")
                put("icon-image", MapStyleBuilder.IMAGE_POI_PARKING)
                put("icon-size", 0.72)
                put("icon-allow-overlap", false)
                put("icon-padding", 4)
            })
        })

        // 3. Terrain peaks from Protomaps pois (kind == peak)
        if (isTerrain) {
            layers.put(JSONObject().apply {
                put("id", "${sourceId}_label_terrain_peaks")
                put("type", "symbol")
                put("source", sourceId)
                put("source-layer", "pois")
                put("minzoom", 10)
                put(
                    "filter",
                    JSONArray()
                        .put("all")
                        .put(JSONArray().put("has").put("name"))
                        .put(MapStylePaletteAndExprs.kindInFilter("peak", "volcano", "saddle"))
                )
                put("layout", JSONObject().apply {
                    put("icon-image", MapStyleBuilder.IMAGE_PEAK_TRIANGLE)
                    put("icon-size", 0.65)
                    put("text-field", localizedName)
                    put("text-font", JSONArray().put(MapStyleBuilder.FONT_ITALIC))
                    put("text-size", 11.5 * textScale)
                    put("text-anchor", "top")
                    put("text-offset", JSONArray().put(0.0).put(0.75))
                    put("text-max-width", 8)
                })
                put("paint", JSONObject().apply {
                    put("text-color", palette.peakLabel)
                    put("text-halo-color", palette.labelHalo)
                    put("text-halo-width", 1.8)
                })
            })
        }

        // 4. House numbers at z18 (CITY & TERRAIN)
        if (displayMode == MapDisplayMode.CITY || isTerrain) {
            val houseNumberExpr = JSONArray()
                .put("coalesce")
                .put(JSONArray().put("get").put("addr_housenumber"))
                .put(JSONArray().put("get").put("housenumber"))
                .put(JSONArray().put("get").put("house_number"))
            val hasHouseNumber = JSONArray()
                .put("any")
                .put(JSONArray().put("has").put("addr_housenumber"))
                .put(JSONArray().put("has").put("housenumber"))
                .put(JSONArray().put("has").put("house_number"))

            layers.put(JSONObject().apply {
                put("id", "${sourceId}_label_housenumbers")
                put("type", "symbol")
                put("source", sourceId)
                put("source-layer", "buildings")
                put("minzoom", 18)
                put("filter", hasHouseNumber)
                put("layout", JSONObject().apply {
                    put("text-field", houseNumberExpr)
                    put("text-font", JSONArray().put(MapStyleBuilder.FONT_REGULAR))
                    put("text-size", 10.0)
                    put("text-padding", 2)
                })
                put("paint", JSONObject().apply {
                    put("text-color", palette.neighbourhoodLabel)
                    put("text-halo-color", palette.labelHalo)
                    put("text-halo-width", 1.2)
                })
            })
        }

        // 5. Neighbourhoods
        if (!isSimple) {
            layers.put(JSONObject().apply {
                put("id", "${sourceId}_label_places_neighbourhood")
                put("type", "symbol")
                put("source", sourceId)
                put("source-layer", "places")
                put("minzoom", 12)
                put("maxzoom", 16)
                put(
                    "filter",
                    JSONArray()
                        .put("all")
                        .put(JSONArray().put("has").put("name"))
                        .put(MapStylePaletteAndExprs.kindInFilter("neighbourhood", "macrohood", "suburb", "borough"))
                )
                put("layout", JSONObject().apply {
                    put("text-field", localizedName)
                    put("text-font", JSONArray().put(MapStyleBuilder.FONT_REGULAR))
                    put("text-transform", "uppercase")
                    put("text-letter-spacing", 0.08)
                    put("text-size", JSONArray()
                        .put("interpolate").put(JSONArray().put("linear")).put(JSONArray().put("zoom"))
                        .put(12).put(10.0 * textScale)
                        .put(15).put(12.5 * textScale)
                    )
                    put("text-max-width", 9)
                })
                put("paint", JSONObject().apply {
                    put("text-color", palette.neighbourhoodLabel)
                    put("text-halo-color", palette.labelHalo)
                    put("text-halo-width", haloWidth + 0.2)
                })
            })
        }

        // 6. Cities / Towns
        layers.put(JSONObject().apply {
            put("id", "${sourceId}_label_places_locality")
            put("type", "symbol")
            put("source", sourceId)
            put("source-layer", "places")
            put("minzoom", 5)
            put(
                "filter",
                JSONArray()
                    .put("all")
                    .put(JSONArray().put("has").put("name"))
                    .put(MapStylePaletteAndExprs.kindEqFilter("locality"))
            )
            put("layout", JSONObject().apply {
                put("text-field", localizedName)
                put("text-font", JSONArray().put(MapStyleBuilder.FONT_MEDIUM))
                put("text-size", JSONArray()
                    .put("interpolate").put(JSONArray().put("linear")).put(JSONArray().put("zoom"))
                    .put(5).put(
                        JSONArray().put("case")
                            .put(JSONArray().put("==").put(JSONArray().put("get").put("kind_detail")).put("city")).put(13.0 * textScale)
                            .put(10.5 * textScale)
                    )
                    .put(10).put(
                        JSONArray().put("case")
                            .put(JSONArray().put("==").put(JSONArray().put("get").put("kind_detail")).put("city")).put(17.0 * textScale)
                            .put(JSONArray().put("==").put(JSONArray().put("get").put("kind_detail")).put("town")).put(13.5 * textScale)
                            .put(11.5 * textScale)
                    )
                    .put(14).put(
                        JSONArray().put("case")
                            .put(JSONArray().put("==").put(JSONArray().put("get").put("kind_detail")).put("city")).put(20.0 * textScale)
                            .put(JSONArray().put("==").put(JSONArray().put("get").put("kind_detail")).put("town")).put(15.5 * textScale)
                            .put(13.0 * textScale)
                    )
                )
                put("text-max-width", 9)
                put("text-padding", 4)
            })
            put("paint", JSONObject().apply {
                put("text-color", palette.cityLabel)
                put("text-halo-color", palette.labelHalo)
                put("text-halo-width", haloWidth + 0.6)
            })
        })

        // 7. Regions / States
        layers.put(JSONObject().apply {
            put("id", "${sourceId}_label_places_region")
            put("type", "symbol")
            put("source", sourceId)
            put("source-layer", "places")
            put("minzoom", 3)
            put("maxzoom", 8)
            put(
                "filter",
                JSONArray()
                    .put("all")
                    .put(JSONArray().put("has").put("name"))
                    .put(MapStylePaletteAndExprs.kindEqFilter("region"))
            )
            put("layout", JSONObject().apply {
                put("text-field", localizedName)
                put("text-font", JSONArray().put(MapStyleBuilder.FONT_MEDIUM))
                put("text-transform", "uppercase")
                put("text-letter-spacing", 0.12)
                put("text-size", JSONArray()
                    .put("interpolate").put(JSONArray().put("linear")).put(JSONArray().put("zoom"))
                    .put(3).put(10.0 * textScale)
                    .put(7).put(14.0 * textScale)
                )
            })
            put("paint", JSONObject().apply {
                put("text-color", palette.neighbourhoodLabel)
                put("text-halo-color", palette.labelHalo)
                put("text-halo-width", haloWidth + 0.4)
            })
        })
    }
}

package com.example.map

import com.example.data.packs.InstalledImageryPack
import org.json.JSONArray
import org.json.JSONObject

/**
 * M4/M5: Assembles MapLibre raster PMTiles sources & layers for SATELLITE (state base z0-12 +
 * metro high-detail z13-16 overzooming to z19, with night dimming) and TERRAIN (shaded hillshade
 * relief raster under roads & labels + GNIS summit GeoJSON overlay).
 */
internal object MapStyleRasterOverlayHelper {

    const val SATELLITE_NIGHT_BRIGHTNESS_MAX = 0.55
    const val SATELLITE_NIGHT_SATURATION = -0.2
    const val TERRAIN_HILLSHADE_OPACITY_DAY = 0.45
    const val TERRAIN_HILLSHADE_OPACITY_NIGHT = 0.30

    fun addSatelliteRasterSourcesAndLayers(
        sources: JSONObject,
        layers: JSONArray,
        satBasePacks: List<InstalledImageryPack>,
        satMetroPacks: List<InstalledImageryPack>,
        isNightMode: Boolean
    ) {
        for (pack in satBasePacks) {
            val sourceId = "sat_base_${sanitizeId(pack.entry.id)}"
            sources.put(sourceId, buildRasterPmtilesSource(pack))
            layers.put(buildSatelliteRasterLayer(layerId = "${sourceId}_raster", sourceId = sourceId, minZoom = 0, isNightMode = isNightMode))
        }
        for (pack in satMetroPacks) {
            val sourceId = "sat_metro_${sanitizeId(pack.entry.id)}"
            sources.put(sourceId, buildRasterPmtilesSource(pack))
            layers.put(
                buildSatelliteRasterLayer(
                    layerId = "${sourceId}_raster",
                    sourceId = sourceId,
                    minZoom = pack.entry.minzoom.coerceAtLeast(13),
                    isNightMode = isNightMode
                )
            )
        }
    }

    fun addTerrainReliefSourcesAndLayers(
        sources: JSONObject,
        layers: JSONArray,
        reliefPacks: List<InstalledImageryPack>,
        isNightMode: Boolean,
        initiallyVisible: Boolean = true
    ) {
        val opacity = if (isNightMode) TERRAIN_HILLSHADE_OPACITY_NIGHT else TERRAIN_HILLSHADE_OPACITY_DAY
        for (pack in reliefPacks) {
            val sourceId = "relief_${sanitizeId(pack.entry.id)}"
            sources.put(sourceId, buildRasterPmtilesSource(pack))
            layers.put(JSONObject().apply {
                put("id", "${sourceId}_hillshade")
                put("type", "raster")
                put("source", sourceId)
                if (!initiallyVisible) {
                    put("layout", JSONObject().put("visibility", "none"))
                }
                put("paint", JSONObject().apply {
                    put("raster-opacity", opacity)
                    put("raster-resampling", "linear")
                })
            })
        }
    }

    fun addTerrainGnisSummitsOverlay(
        sources: JSONObject,
        layers: JSONArray,
        palette: MapPalette
    ) {
        val emptyFc = JSONObject().apply {
            put("type", "FeatureCollection")
            put("features", JSONArray())
        }
        sources.put(MapStyleBuilder.SOURCE_TERRAIN_SUMMITS, JSONObject().apply {
            put("type", "geojson")
            put("data", emptyFc)
        })
        layers.put(JSONObject().apply {
            put("id", MapStyleBuilder.LAYER_TERRAIN_SUMMITS)
            put("type", "symbol")
            put("source", MapStyleBuilder.SOURCE_TERRAIN_SUMMITS)
            put("minzoom", 9)
            put("layout", JSONObject().apply {
                put("icon-image", MapStyleBuilder.IMAGE_PEAK_TRIANGLE)
                put("icon-size", 0.65)
                put("text-field", JSONArray().put("get").put("name"))
                put("text-font", JSONArray().put(MapStyleBuilder.FONT_ITALIC))
                put("text-size", 11.5)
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

    private fun buildRasterPmtilesSource(pack: InstalledImageryPack): JSONObject =
        JSONObject().apply {
            put("type", "raster")
            put("url", "pmtiles://file://${pack.file.absolutePath}")
            put("tileSize", 256)
            put("minzoom", pack.entry.minzoom)
            put("maxzoom", pack.entry.maxzoom)
            val b = pack.entry.bbox
            put("bounds", JSONArray().put(b.minLon).put(b.minLat).put(b.maxLon).put(b.maxLat))
        }

    private fun buildSatelliteRasterLayer(
        layerId: String,
        sourceId: String,
        minZoom: Int,
        isNightMode: Boolean
    ): JSONObject = JSONObject().apply {
        put("id", layerId)
        put("type", "raster")
        put("source", sourceId)
        if (minZoom > 0) put("minzoom", minZoom)
        put("paint", JSONObject().apply {
            put("raster-resampling", "linear")
            if (isNightMode) {
                put("raster-brightness-max", SATELLITE_NIGHT_BRIGHTNESS_MAX)
                put("raster-saturation", SATELLITE_NIGHT_SATURATION)
            }
        })
    }

    private fun sanitizeId(raw: String): String =
        raw.lowercase().replace(Regex("[^a-z0-9_]"), "_")
}

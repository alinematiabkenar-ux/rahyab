package com.example.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import com.example.data.search.RoadHazardPoint
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point

/**
 * S4/S5: Pure visibility-only controller for all 8 Map Details toggles + viewport Road Alerts
 * hazards overlay (speed cameras, railroad crossings, school zones, traffic signals, stop signs;
 * max 500 features, z14+).
 *
 * Never triggers a style reload — mutates only `PropertyFactory.visibility(...)` on existing layers.
 */
object MapDetailsLayerController {

    const val SOURCE_MAP_DETAIL_ROAD_ALERTS = "rahyab_detail_road_alerts_src"
    const val LAYER_MAP_DETAIL_ROAD_ALERTS = "rahyab_detail_road_alerts_layer"
    const val IMAGE_HAZARD_RAILROAD = "rahyab_hazard_railroad_icon"
    const val IMAGE_HAZARD_SCHOOL = "rahyab_hazard_school_icon"
    const val IMAGE_HAZARD_GENERIC = "rahyab_hazard_generic_icon"
    const val MAX_VIEWPORT_ROAD_ALERTS = 500

    const val SUFFIX_BIKING_CYCLEWAYS = "_biking_cycleways"
    const val SUFFIX_BIKING_SHARED_PATHS = "_biking_shared_paths"
    const val SUFFIX_TRANSIT_STATIONS = "_transit_stations"
    const val SUFFIX_DETAIL_PARKING_POIS = "_detail_parking_pois"

    /**
     * Pure classifier returning:
     * - `true`  -> layer should be [Property.VISIBLE]
     * - `false` -> layer should be [Property.NONE]
     * - `null`  -> layer is not controlled by Map Details (leave untouched, e.g., route, lanes, puck)
     */
    fun resolveLayerVisibility(
        layerId: String,
        displayMode: MapDisplayMode,
        details: MapDetailsState,
        isMapTilted: Boolean = true,
        autoReduced3D: Boolean = false
    ): Boolean? {
        val isSimple = displayMode == MapDisplayMode.DRIVE_SIMPLE

        // 1. 3D buildings (disabled in Simple mode, requires tilted camera & healthy FPS)
        if (layerId.endsWith(MapStyleBuilder.LAYER_BUILDINGS_3D_SUFFIX)) {
            return !isSimple && details.buildings3d && isMapTilted && !autoReduced3D
        }

        // 2. Places (POIs hidden when Places OFF or Simple mode; Landmarks stay visible when Places OFF
        //    ONLY if DRIVE_SIMPLE is NOT selected and Labels are ON)
        if (layerId.endsWith("_label_pois")) {
            return if (isSimple) details.labels else (details.places && details.labels)
        }
        if (layerId.endsWith("_label_landmarks")) {
            return !isSimple && details.labels
        }

        // 3. Transit (railways, cross ticks, train/bus stations & stops)
        if (layerId.endsWith("_railways") ||
            layerId.endsWith("_railways_ticks") ||
            layerId.endsWith(SUFFIX_TRANSIT_STATIONS)
        ) {
            return details.transit
        }

        // 4. Biking (green cycleways & dashed shared paths, z13+)
        if (layerId.endsWith(SUFFIX_BIKING_CYCLEWAYS) ||
            layerId.endsWith(SUFFIX_BIKING_SHARED_PATHS)
        ) {
            return details.biking
        }

        // 5. Road alerts (viewport hazards DB overlay + cameras, traffic lights, speed bumps, stop signs)
        if (layerId == LAYER_MAP_DETAIL_ROAD_ALERTS ||
            layerId == MapStyleBuilder.LAYER_CAMERAS_SYMBOL ||
            layerId == MapStyleBuilder.LAYER_TRAFFIC_LIGHTS_SYMBOL ||
            layerId == MapExtraLayersHelper.LAYER_SPEED_BUMPS_SYMBOL ||
            layerId == MapExtraLayersHelper.LAYER_STOP_SIGNS_SYMBOL
        ) {
            return details.roadAlerts
        }

        // 6. Parking (dedicated parking POIs + destination parking overlay)
        if (layerId.endsWith(SUFFIX_DETAIL_PARKING_POIS) ||
            layerId == ParkingOverlayLayerHelper.LAYER_DEST_PARKING_ICON
        ) {
            return details.parking
        }

        // 7. Relief shading (hillshade raster layer on top of Default or Satellite, or always on in Terrain)
        if (layerId.startsWith("relief_") && layerId.endsWith("_hillshade")) {
            return displayMode == MapDisplayMode.TERRAIN || details.reliefShading
        }

        // 8. Labels (road names, highway shields, place names, water/park/house-number/summit labels)
        if (layerId.contains("_label_roads") ||
            layerId.contains("_label_places") ||
            layerId.contains("_label_highway_shields") ||
            layerId.endsWith("_label_water") ||
            layerId.endsWith("_label_waterway") ||
            layerId.endsWith("_label_parks") ||
            layerId.endsWith("_label_housenumbers") ||
            layerId.endsWith("_label_terrain_peaks") ||
            layerId == MapStyleBuilder.LAYER_TERRAIN_SUMMITS
        ) {
            return details.labels
        }

        return null
    }

    /**
     * Applies [MapDetailsState] to a loaded MapLibre [Style] strictly via layer visibility changes
     * (never reloads the style). Returns the number of layers updated.
     */
    fun applyVisibilityToStyle(
        style: Style?,
        displayMode: MapDisplayMode,
        details: MapDetailsState,
        isMapTilted: Boolean = true,
        autoReduced3D: Boolean = false
    ): Int {
        if (style == null || !style.isFullyLoaded) return 0
        var updatedCount = 0
        runCatching {
            for (layer in style.layers) {
                val visible = resolveLayerVisibility(
                    layerId = layer.id,
                    displayMode = displayMode,
                    details = details,
                    isMapTilted = isMapTilted,
                    autoReduced3D = autoReduced3D
                ) ?: continue
                layer.setProperties(
                    PropertyFactory.visibility(if (visible) Property.VISIBLE else Property.NONE)
                )
                updatedCount++
            }
        }
        return updatedCount
    }

    fun registerRoadAlertsOverlay(style: Style) {
        runCatching {
            style.addImage(IMAGE_HAZARD_RAILROAD, createRailroadBitmap())
            style.addImage(IMAGE_HAZARD_SCHOOL, createSchoolZoneBitmap())
            style.addImage(IMAGE_HAZARD_GENERIC, createGenericHazardBitmap())
            if (style.getSource(SOURCE_MAP_DETAIL_ROAD_ALERTS) == null) {
                style.addSource(GeoJsonSource(SOURCE_MAP_DETAIL_ROAD_ALERTS))
            }
            if (style.getLayer(LAYER_MAP_DETAIL_ROAD_ALERTS) == null) {
                val layer = SymbolLayer(LAYER_MAP_DETAIL_ROAD_ALERTS, SOURCE_MAP_DETAIL_ROAD_ALERTS).apply {
                    minZoom = 14.0f
                    setProperties(
                        PropertyFactory.iconImage(Expression.get("icon")),
                        PropertyFactory.iconSize(0.76f),
                        PropertyFactory.iconPadding(3f),
                        PropertyFactory.iconAllowOverlap(false),
                        PropertyFactory.iconIgnorePlacement(false)
                    )
                }
                if (style.getLayer(MapStyleBuilder.LAYER_DRIVEN_ROUTE_CASING) != null) {
                    style.addLayerBelow(layer, MapStyleBuilder.LAYER_DRIVEN_ROUTE_CASING)
                } else {
                    style.addLayer(layer)
                }
            }
        }
    }

    fun updateRoadAlertsOverlay(style: Style?, hazards: List<RoadHazardPoint>) {
        if (style == null || !style.isFullyLoaded) return
        val capped = hazards.take(MAX_VIEWPORT_ROAD_ALERTS)
        val fc = if (capped.isEmpty()) {
            RouteGeoJsonCache.EMPTY_FEATURE_COLLECTION
        } else {
            FeatureCollection.fromFeatures(
                capped.mapNotNull { h ->
                    val iconId = resolveHazardIconId(h.type) ?: return@mapNotNull null
                    Feature.fromGeometry(Point.fromLngLat(h.lon, h.lat)).apply {
                        addStringProperty("icon", iconId)
                        addStringProperty("type", h.type)
                    }
                }
            )
        }
        runCatching {
            style.getSourceAs<GeoJsonSource>(SOURCE_MAP_DETAIL_ROAD_ALERTS)?.setGeoJson(fc)
        }
    }

    fun resolveHazardIconId(rawType: String): String? = when (rawType.lowercase()) {
        "speed_camera" -> MapStyleBuilder.IMAGE_SPEED_CAMERA
        "red_light_camera" -> MapStyleBuilder.IMAGE_RED_LIGHT_CAMERA
        "railroad", "railway_crossing", "level_crossing" -> IMAGE_HAZARD_RAILROAD
        "school_zone", "school" -> IMAGE_HAZARD_SCHOOL
        "traffic_signal", "traffic_signals" -> MapStyleBuilder.IMAGE_TRAFFIC_LIGHT
        "stop_sign", "stop" -> MapExtraLayersHelper.IMAGE_STOP_SIGN
        else -> null
    }

    private fun createRailroadBitmap(): Bitmap {
        val size = 48
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val cx = size / 2f
        val cy = size / 2f
        c.drawCircle(cx, cy, 20f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FACC15") })
        c.drawCircle(cx, cy, 20f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 3f; color = Color.parseColor("#0F172A")
        })
        val xPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A"); strokeWidth = 3.2f; strokeCap = Paint.Cap.ROUND
        }
        c.drawLine(cx - 11f, cy - 11f, cx + 11f, cy + 11f, xPaint)
        c.drawLine(cx + 11f, cy - 11f, cx - 11f, cy + 11f, xPaint)
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A"); textSize = 11f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); textAlign = Paint.Align.CENTER
        }
        c.drawText("R", cx - 9f, cy + 4f, tp)
        c.drawText("R", cx + 9f, cy + 4f, tp)
        return bmp
    }

    private fun createSchoolZoneBitmap(): Bitmap {
        val size = 48
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val path = Path().apply {
            moveTo(24f, 5f); lineTo(42f, 19f); lineTo(37f, 43f); lineTo(11f, 43f); lineTo(6f, 19f); close()
        }
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#EAB308") })
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 3f; strokeJoin = Paint.Join.ROUND; color = Color.parseColor("#0F172A")
        })
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#0F172A"); textSize = 18f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD); textAlign = Paint.Align.CENTER
        }
        c.drawText("S", 24f, 34f, tp)
        return bmp
    }

    private fun createGenericHazardBitmap(): Bitmap {
        val size = 44
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val path = Path().apply { moveTo(22f, 5f); lineTo(40f, 38f); lineTo(4f, 38f); close() }
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F59E0B") })
        c.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 2.8f; color = Color.parseColor("#0F172A")
        })
        return bmp
    }
}

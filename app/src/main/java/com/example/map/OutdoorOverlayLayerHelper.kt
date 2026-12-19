package com.example.map

import com.example.data.packs.OutdoorAccessStatus
import com.example.data.packs.OutdoorFeatureKind
import com.example.data.packs.OutdoorFeatureRecord
import org.json.JSONArray
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon

/**
 * Advisory-only MapLibre overlay for optional offline Outdoor & Forest pilot packs.
 * - Placed STRICTLY BELOW route lines, lane arrows, GPS puck, and labels.
 * - Automatically hidden when disabled, when no pack is installed, or during active turn-by-turn guidance.
 */
object OutdoorOverlayLayerHelper {

    const val SOURCE_BOUNDARIES = "rahyab_outdoor_boundaries_src"
    const val SOURCE_LINES = "rahyab_outdoor_lines_src"
    const val SOURCE_POINTS = "rahyab_outdoor_points_src"

    const val LAYER_BOUNDARY_FILL = "rahyab_outdoor_boundary_fill"
    const val LAYER_BOUNDARY_LINE = "rahyab_outdoor_boundary_line"
    const val LAYER_LINES_SOLID = "rahyab_outdoor_lines_solid"
    const val LAYER_LINES_DASHED = "rahyab_outdoor_lines_dashed"
    const val LAYER_POINTS = "rahyab_outdoor_points_circle"

    val ANCHOR_LAYERS_BELOW_PRIORITY: List<String> = listOf(
        MapStyleBuilder.LAYER_ROUTE_0,
        MapStyleBuilder.LAYER_ROUTE_1,
        MapStyleBuilder.LAYER_ROUTE_2,
        MapStyleBuilder.LAYER_ROUTE_3,
        MapStyleBuilder.LAYER_PRIMARY_ROUTE_CASING,
        MapStyleBuilder.LAYER_PRIMARY_ROUTE,
        MapStyleBuilder.LAYER_GPS_PUCK
    )

    /** Pure visibility gate used by UI and JVM tests. */
    fun shouldShowOverlay(
        overlayEnabled: Boolean,
        isActiveGuidance: Boolean,
        hasInstalledPack: Boolean
    ): Boolean = overlayEnabled && !isActiveGuidance && hasInstalledPack

    fun resolveAnchorLayerId(style: Style): String? =
        ANCHOR_LAYERS_BELOW_PRIORITY.firstOrNull { style.getLayer(it) != null }

    fun colorHexForStatus(status: OutdoorAccessStatus): String = when (status) {
        OutdoorAccessStatus.MOTOR_DESIGNATED_YEARLONG -> "#15803D" // Forest green
        OutdoorAccessStatus.MOTOR_DESIGNATED_SEASONAL -> "#D97706" // Amber seasonal
        OutdoorAccessStatus.LIMITED_MOTORIZED -> "#CA8A04"         // Ochre limited
        OutdoorAccessStatus.NON_MOTORIZED -> "#78350F"             // Earth brown
        OutdoorAccessStatus.NON_MECHANIZED -> "#57534E"            // Stone gray-brown
        OutdoorAccessStatus.TEMPORARY_CLOSURE_NOTICE -> "#DC2626"  // Alert red
        OutdoorAccessStatus.UNKNOWN_ACCESS -> "#64748B"            // Neutral slate
    }

    fun isDashedStatus(status: OutdoorAccessStatus): Boolean = when (status) {
        OutdoorAccessStatus.MOTOR_DESIGNATED_YEARLONG -> false
        else -> true
    }

    fun registerOutdoorOverlayLayers(style: Style) {
        runCatching {
            if (style.getSource(SOURCE_BOUNDARIES) == null) style.addSource(GeoJsonSource(SOURCE_BOUNDARIES))
            if (style.getSource(SOURCE_LINES) == null) style.addSource(GeoJsonSource(SOURCE_LINES))
            if (style.getSource(SOURCE_POINTS) == null) style.addSource(GeoJsonSource(SOURCE_POINTS))

            val anchorId = resolveAnchorLayerId(style)

            if (style.getLayer(LAYER_BOUNDARY_FILL) == null) {
                val fill = FillLayer(LAYER_BOUNDARY_FILL, SOURCE_BOUNDARIES).apply {
                    minZoom = 7.0f
                    setProperties(
                        PropertyFactory.fillColor("#14532D"),
                        PropertyFactory.fillOpacity(0.06f)
                    )
                }
                insertBelowAnchor(style, fill, anchorId)
            }
            if (style.getLayer(LAYER_BOUNDARY_LINE) == null) {
                val border = LineLayer(LAYER_BOUNDARY_LINE, SOURCE_BOUNDARIES).apply {
                    minZoom = 7.0f
                    setProperties(
                        PropertyFactory.lineColor("#166534"),
                        PropertyFactory.lineWidth(1.5f),
                        PropertyFactory.lineDasharray(arrayOf(4f, 3f)),
                        PropertyFactory.lineOpacity(0.55f)
                    )
                }
                insertBelowAnchor(style, border, anchorId)
            }
            if (style.getLayer(LAYER_LINES_SOLID) == null) {
                val solid = LineLayer(LAYER_LINES_SOLID, SOURCE_LINES).apply {
                    minZoom = 9.0f
                    setFilter(Expression.eq(Expression.get("dashed"), Expression.literal(false)))
                    setProperties(
                        PropertyFactory.lineColor(Expression.get("color")),
                        PropertyFactory.lineWidth(2.4f),
                        PropertyFactory.lineOpacity(0.78f),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                    )
                }
                insertBelowAnchor(style, solid, anchorId)
            }
            if (style.getLayer(LAYER_LINES_DASHED) == null) {
                val dashed = LineLayer(LAYER_LINES_DASHED, SOURCE_LINES).apply {
                    minZoom = 9.0f
                    setFilter(Expression.eq(Expression.get("dashed"), Expression.literal(true)))
                    setProperties(
                        PropertyFactory.lineColor(Expression.get("color")),
                        PropertyFactory.lineWidth(2.0f),
                        PropertyFactory.lineDasharray(arrayOf(2.5f, 2.0f)),
                        PropertyFactory.lineOpacity(0.82f),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                    )
                }
                insertBelowAnchor(style, dashed, anchorId)
            }
            if (style.getLayer(LAYER_POINTS) == null) {
                val pts = CircleLayer(LAYER_POINTS, SOURCE_POINTS).apply {
                    minZoom = 10.0f
                    setProperties(
                        PropertyFactory.circleColor(Expression.get("color")),
                        PropertyFactory.circleRadius(5.2f),
                        PropertyFactory.circleStrokeColor("#FFFFFF"),
                        PropertyFactory.circleStrokeWidth(1.5f),
                        PropertyFactory.circleOpacity(0.90f)
                    )
                }
                insertBelowAnchor(style, pts, anchorId)
            }
        }
    }

    fun updateOutdoorOverlay(
        style: Style,
        visible: Boolean,
        features: List<OutdoorFeatureRecord>
    ) {
        if (!style.isFullyLoaded) return
        if (!visible || features.isEmpty()) {
            val empty = RouteGeoJsonCache.EMPTY_FEATURE_COLLECTION
            runCatching {
                style.getSourceAs<GeoJsonSource>(SOURCE_BOUNDARIES)?.setGeoJson(empty)
                style.getSourceAs<GeoJsonSource>(SOURCE_LINES)?.setGeoJson(empty)
                style.getSourceAs<GeoJsonSource>(SOURCE_POINTS)?.setGeoJson(empty)
            }
            return
        }

        val boundaries = ArrayList<Feature>()
        val lines = ArrayList<Feature>()
        val points = ArrayList<Feature>()

        for (rec in features) {
            val color = colorHexForStatus(rec.accessStatus)
            when (rec.geomType) {
                "Polygon" -> parsePolygon(rec.geometryJson)?.let { poly ->
                    boundaries.add(attachBaseProps(Feature.fromGeometry(poly), rec, color))
                }
                "LineString" -> parseLineString(rec.geometryJson)?.let { line ->
                    lines.add(attachBaseProps(Feature.fromGeometry(line), rec, color))
                }
                "MultiLineString" -> parseMultiLineStrings(rec.geometryJson).forEach { line ->
                    lines.add(attachBaseProps(Feature.fromGeometry(line), rec, color))
                }
                "Point" -> parsePoint(rec.geometryJson)?.let { pt ->
                    points.add(attachBaseProps(Feature.fromGeometry(pt), rec, color))
                }
            }
        }

        runCatching {
            style.getSourceAs<GeoJsonSource>(SOURCE_BOUNDARIES)?.setGeoJson(FeatureCollection.fromFeatures(boundaries))
            style.getSourceAs<GeoJsonSource>(SOURCE_LINES)?.setGeoJson(FeatureCollection.fromFeatures(lines))
            style.getSourceAs<GeoJsonSource>(SOURCE_POINTS)?.setGeoJson(FeatureCollection.fromFeatures(points))
        }
    }

    private fun attachBaseProps(f: Feature, rec: OutdoorFeatureRecord, color: String): Feature = f.apply {
        addNumberProperty("id", rec.id)
        addStringProperty("name", rec.name)
        addStringProperty("kind", rec.featureKind.dbValue)
        addStringProperty("access_status", rec.accessStatus.dbValue)
        addStringProperty("color", color)
        addBooleanProperty("dashed", rec.featureKind == OutdoorFeatureKind.ADMIN_BOUNDARY || isDashedStatus(rec.accessStatus))
    }

    private fun insertBelowAnchor(
        style: Style,
        layer: org.maplibre.android.style.layers.Layer,
        anchorId: String?
    ) {
        if (anchorId != null && style.getLayer(anchorId) != null) {
            style.addLayerBelow(layer, anchorId)
        } else {
            style.addLayer(layer)
        }
    }

    private fun parsePoint(raw: String): Point? = runCatching {
        val arr = JSONArray(raw)
        if (arr.length() >= 2) Point.fromLngLat(arr.getDouble(0), arr.getDouble(1)) else null
    }.getOrNull()

    private fun parseLineString(raw: String): LineString? = runCatching {
        val arr = JSONArray(raw)
        val pts = parseCoordList(arr)
        if (pts.size >= 2) LineString.fromLngLats(pts) else null
    }.getOrNull()

    private fun parseMultiLineStrings(raw: String): List<LineString> = runCatching {
        val outer = JSONArray(raw)
        val out = ArrayList<LineString>(outer.length())
        for (i in 0 until outer.length()) {
            val pts = parseCoordList(outer.getJSONArray(i))
            if (pts.size >= 2) out.add(LineString.fromLngLats(pts))
        }
        out
    }.getOrDefault(emptyList())

    private fun parsePolygon(raw: String): Polygon? = runCatching {
        val outer = JSONArray(raw)
        val rings = ArrayList<List<Point>>(outer.length())
        for (i in 0 until outer.length()) {
            val pts = parseCoordList(outer.getJSONArray(i))
            if (pts.size >= 4) rings.add(pts)
        }
        if (rings.isNotEmpty()) Polygon.fromLngLats(rings) else null
    }.getOrNull()

    private fun parseCoordList(arr: JSONArray): List<Point> {
        val pts = ArrayList<Point>(arr.length())
        for (i in 0 until arr.length()) {
            val pair = arr.optJSONArray(i) ?: continue
            if (pair.length() >= 2) {
                pts.add(Point.fromLngLat(pair.getDouble(0), pair.getDouble(1)))
            }
        }
        return pts
    }
}

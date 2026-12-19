package com.example.map

import com.example.data.packs.TopoContourRecord
import com.example.i18n.DistanceUnit
import org.json.JSONArray
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import kotlin.math.roundToInt

/**
 * Advisory offline Topography contour overlay (TASK 06):
 * - Index contours (z11+) + intermediate contours (z13.5+) + elevation labels (z12+).
 * - Restrained night palette to preserve road/route contrast.
 * - Never adds duplicate hillshade on top of regional relief PMTiles (avoids double shading).
 * - Placed strictly BELOW route lines, lane arrows, and GPS puck.
 */
object TopoOverlayLayerHelper {

    const val SOURCE_CONTOURS = "rahyab_topo_contours_src"
    const val LAYER_CONTOURS_INTERMEDIATE = "rahyab_topo_contours_intermediate"
    const val LAYER_CONTOURS_INDEX = "rahyab_topo_contours_index"
    const val LAYER_CONTOUR_LABELS = "rahyab_topo_contour_labels"

    const val DAY_INDEX_COLOR = "#92400E"
    const val DAY_INTERMEDIATE_COLOR = "#B45309"
    const val DAY_LABEL_COLOR = "#78350F"
    const val DAY_LABEL_HALO = "#F8FAFC"

    const val NIGHT_INDEX_COLOR = "#64748B"
    const val NIGHT_INTERMEDIATE_COLOR = "#475569"
    const val NIGHT_LABEL_COLOR = "#94A3B8"
    const val NIGHT_LABEL_HALO = "#0F172A"

    fun shouldShowTopo(
        topoEnabled: Boolean,
        hasInstalledPack: Boolean,
        coversViewport: Boolean
    ): Boolean = topoEnabled && hasInstalledPack && coversViewport

    /** Prevents double shading whenever regional relief hillshade PMTiles already cover the viewport. */
    fun shouldSuppressExtraHillshade(hasCoveringRelief: Boolean): Boolean = hasCoveringRelief

    fun paletteFor(isNightMode: Boolean): TopoPalette = if (isNightMode) {
        TopoPalette(NIGHT_INDEX_COLOR, NIGHT_INTERMEDIATE_COLOR, NIGHT_LABEL_COLOR, NIGHT_LABEL_HALO, 0.55f, 0.34f)
    } else {
        TopoPalette(DAY_INDEX_COLOR, DAY_INTERMEDIATE_COLOR, DAY_LABEL_COLOR, DAY_LABEL_HALO, 0.68f, 0.38f)
    }

    fun formatElevationLabel(rec: TopoContourRecord, unit: DistanceUnit): String = when (unit) {
        DistanceUnit.IMPERIAL -> "${rec.elevationFt.roundToInt()} ft"
        DistanceUnit.METRIC -> "${rec.elevationM.roundToInt()} m"
    }

    data class TopoPalette(
        val indexColor: String,
        val intermediateColor: String,
        val labelColor: String,
        val labelHalo: String,
        val indexOpacity: Float,
        val intermediateOpacity: Float
    )

    fun registerTopoLayers(style: Style) {
        runCatching {
            if (style.getSource(SOURCE_CONTOURS) == null) style.addSource(GeoJsonSource(SOURCE_CONTOURS))
            val anchorId = OutdoorOverlayLayerHelper.resolveAnchorLayerId(style)
            val p = paletteFor(isNightMode = false)

            if (style.getLayer(LAYER_CONTOURS_INTERMEDIATE) == null) {
                val intermediate = LineLayer(LAYER_CONTOURS_INTERMEDIATE, SOURCE_CONTOURS).apply {
                    minZoom = 13.5f
                    setFilter(Expression.eq(Expression.get("is_index"), Expression.literal(false)))
                    setProperties(
                        PropertyFactory.lineColor(p.intermediateColor),
                        PropertyFactory.lineWidth(0.85f),
                        PropertyFactory.lineOpacity(p.intermediateOpacity),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                    )
                }
                insertBelow(style, intermediate, anchorId)
            }
            if (style.getLayer(LAYER_CONTOURS_INDEX) == null) {
                val index = LineLayer(LAYER_CONTOURS_INDEX, SOURCE_CONTOURS).apply {
                    minZoom = 11.0f
                    setFilter(Expression.eq(Expression.get("is_index"), Expression.literal(true)))
                    setProperties(
                        PropertyFactory.lineColor(p.indexColor),
                        PropertyFactory.lineWidth(1.45f),
                        PropertyFactory.lineOpacity(p.indexOpacity),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                    )
                }
                insertBelow(style, index, anchorId)
            }
            if (style.getLayer(LAYER_CONTOUR_LABELS) == null) {
                val labels = SymbolLayer(LAYER_CONTOUR_LABELS, SOURCE_CONTOURS).apply {
                    minZoom = 12.0f
                    setFilter(Expression.eq(Expression.get("is_index"), Expression.literal(true)))
                    setProperties(
                        PropertyFactory.symbolPlacement(Property.SYMBOL_PLACEMENT_LINE),
                        PropertyFactory.textField(Expression.get("elev_label")),
                        PropertyFactory.textFont(arrayOf(MapStyleBuilder.FONT_REGULAR)),
                        PropertyFactory.textSize(10.0f),
                        PropertyFactory.textColor(p.labelColor),
                        PropertyFactory.textHaloColor(p.labelHalo),
                        PropertyFactory.textHaloWidth(1.4f),
                        PropertyFactory.symbolSpacing(320f)
                    )
                }
                insertBelow(style, labels, anchorId)
            }
        }
    }

    fun updateTopoOverlay(
        style: Style,
        visible: Boolean,
        contours: List<TopoContourRecord>,
        isNightMode: Boolean,
        unit: DistanceUnit
    ) {
        if (!style.isFullyLoaded) return
        val p = paletteFor(isNightMode)
        runCatching {
            style.getLayerAs<LineLayer>(LAYER_CONTOURS_INTERMEDIATE)?.setProperties(
                PropertyFactory.lineColor(p.intermediateColor),
                PropertyFactory.lineOpacity(p.intermediateOpacity)
            )
            style.getLayerAs<LineLayer>(LAYER_CONTOURS_INDEX)?.setProperties(
                PropertyFactory.lineColor(p.indexColor),
                PropertyFactory.lineOpacity(p.indexOpacity)
            )
            style.getLayerAs<SymbolLayer>(LAYER_CONTOUR_LABELS)?.setProperties(
                PropertyFactory.textColor(p.labelColor),
                PropertyFactory.textHaloColor(p.labelHalo)
            )
            if (!visible || contours.isEmpty()) {
                style.getSourceAs<GeoJsonSource>(SOURCE_CONTOURS)?.setGeoJson(RouteGeoJsonCache.EMPTY_FEATURE_COLLECTION)
                return
            }
            val feats = ArrayList<Feature>(contours.size)
            for (c in contours) {
                val line = parseLine(c.geometryJson) ?: continue
                feats.add(
                    Feature.fromGeometry(line).apply {
                        addNumberProperty("id", c.id)
                        addBooleanProperty("is_index", c.isIndex)
                        addStringProperty("elev_label", formatElevationLabel(c, unit))
                    }
                )
            }
            style.getSourceAs<GeoJsonSource>(SOURCE_CONTOURS)?.setGeoJson(FeatureCollection.fromFeatures(feats))
        }
    }

    private fun parseLine(raw: String): LineString? = runCatching {
        val arr = JSONArray(raw)
        val pts = ArrayList<Point>(arr.length())
        for (i in 0 until arr.length()) {
            val pair = arr.optJSONArray(i) ?: continue
            if (pair.length() >= 2) pts.add(Point.fromLngLat(pair.getDouble(0), pair.getDouble(1)))
        }
        if (pts.size >= 2) LineString.fromLngLats(pts) else null
    }.getOrNull()

    private fun insertBelow(style: Style, layer: org.maplibre.android.style.layers.Layer, anchorId: String?) {
        if (anchorId != null && style.getLayer(anchorId) != null) style.addLayerBelow(layer, anchorId)
        else style.addLayer(layer)
    }
}

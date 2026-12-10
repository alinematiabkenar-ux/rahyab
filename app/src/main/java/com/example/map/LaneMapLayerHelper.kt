package com.example.map

import com.example.navigation.LaneConfidence
import com.example.navigation.LaneTierPalette
import com.example.navigation.LaneVisualTier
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

/**
 * LN2 / V2: Registers and updates MapLibre GeoJSON sources & layers for the redesigned
 * on-road multi-lane overlay on BOTH phone and Android Auto.
 *
 * Layer stack (all placed above route chevrons and below maneuver arrow / labels / reports):
 * 1. [LAYER_LANE_ROAD_BASE]    — opaque asphalt band (`#3A3F47` day / `#2A2E35` night) spanning all lanes + outer margins
 * 2. [LAYER_LANE_TARGET]       — V1 tier fills (`STRONG` @ 0.95 / `LIGHT` @ 0.85); inactive lanes show only the asphalt base
 * 3. [LAYER_LANE_OUTER_EDGES]  — solid white outer road edge lines (2 px z16 .. 4 px z19)
 * 4. [LAYER_LANE_SEPARATORS]   — white dashed lane dividers (2 px z16 .. 4 px z19)
 * 5. [LAYER_OUTGOING_RAMP]     — verified outgoing highway ramp continuation
 * 6. [LAYER_LANE_ARROWS]       — painted white arrows in EVERY lane (100% target, 60% inactive, HOV diamond on restricted)
 */
object LaneMapLayerHelper {

    const val SOURCE_LANE_ROAD_BASE = "rahyab_lane_road_base_src"
    const val SOURCE_LANE_STRIPS = "rahyab_lane_strips_src"
    const val SOURCE_LANE_OUTER_EDGES = "rahyab_lane_outer_edges_src"
    const val SOURCE_LANE_SEPARATORS = "rahyab_lane_separators_src"
    const val SOURCE_LANE_ARROWS = "rahyab_lane_arrows_src"
    const val SOURCE_OUTGOING_RAMP = "rahyab_outgoing_ramp_src"
    const val SOURCE_LANE_CONNECTOR = "rahyab_lane_connector_src"
    const val SOURCE_LANE_CENTERLINE_YELLOW = "rahyab_lane_centerline_yellow_src"

    const val LAYER_LANE_ROAD_BASE = "rahyab_lane_road_base_layer"
    const val LAYER_LANE_TARGET = "rahyab_lane_target_layer"
    const val LAYER_LANE_OUTER_EDGES = "rahyab_lane_outer_edges_layer"
    const val LAYER_LANE_CENTERLINE_YELLOW_LEFT = "rahyab_lane_centerline_yellow_left_layer"
    const val LAYER_LANE_CENTERLINE_YELLOW_RIGHT = "rahyab_lane_centerline_yellow_right_layer"
    const val LAYER_LANE_SEPARATORS = "rahyab_lane_separators_layer"
    const val LAYER_LANE_CONNECTOR = "rahyab_lane_connector_layer"
    const val LAYER_OUTGOING_RAMP = "rahyab_outgoing_ramp_layer"
    const val LAYER_LANE_ARROWS = "rahyab_lane_arrows_layer"

    /** L1: Single source of truth for lane overlay minZoom & complementary gap layer maxZoom. */
    const val LANE_OVERLAY_MIN_ZOOM = 15.0f

    const val DOUBLE_YELLOW_DAY_HEX = "#F2C94C"
    const val DOUBLE_YELLOW_NIGHT_HEX = "#C9A43A"
    const val ONE_WAY_OUTER_EDGE_HEX = "#FFFFFF"
    const val DOUBLE_YELLOW_LINE_WIDTH_PX = 1.5f
    const val DOUBLE_YELLOW_SPACING_PX = 3.0f

    fun centerlineColorHex(isOneWay: Boolean, isNightMode: Boolean): String = when {
        isOneWay -> ONE_WAY_OUTER_EDGE_HEX
        isNightMode -> DOUBLE_YELLOW_NIGHT_HEX
        else -> DOUBLE_YELLOW_DAY_HEX
    }

    val ALL_LANE_LAYER_IDS = listOf(
        LAYER_LANE_ROAD_BASE,
        LAYER_LANE_TARGET,
        LAYER_LANE_OUTER_EDGES,
        LAYER_LANE_CENTERLINE_YELLOW_LEFT,
        LAYER_LANE_CENTERLINE_YELLOW_RIGHT,
        LAYER_LANE_SEPARATORS,
        LAYER_LANE_CONNECTOR,
        LAYER_OUTGOING_RAMP,
        LAYER_LANE_ARROWS
    )

    /** Returns true iff all lane overlay layers were successfully added to the loaded [style]. */
    fun areLaneOverlayLayersReady(style: Style?): Boolean {
        if (style == null || !style.isFullyLoaded) return false
        return runCatching {
            ALL_LANE_LAYER_IDS.all { style.getLayer(it) != null }
        }.getOrDefault(false)
    }

    fun registerLaneOverlayLayers(style: Style): Boolean {
        return runCatching {
            LaneMapArrowBitmapFactory.registerBaseIcons(style)

            ensureSource(style, SOURCE_LANE_ROAD_BASE)
            ensureSource(style, SOURCE_LANE_STRIPS)
            ensureSource(style, SOURCE_LANE_OUTER_EDGES)
            ensureSource(style, SOURCE_LANE_CENTERLINE_YELLOW)
            ensureSource(style, SOURCE_LANE_SEPARATORS)
            ensureSource(style, SOURCE_LANE_CONNECTOR)
            ensureSource(style, SOURCE_LANE_ARROWS)
            ensureSource(style, SOURCE_OUTGOING_RAMP)

            val anchorId = findLaneAnchorLayerId(style)
            val laneWidthExpr = buildStopInterpolateExpr(
                exponentialBase = 2.0f,
                stops = RouteOverlaySplitter.LANE_WIDTH_STOPS
            )
            val sepWidthExpr = buildStopInterpolateExpr(
                exponentialBase = null,
                stops = RouteOverlaySplitter.SEPARATOR_WIDTH_STOPS
            )
            val roadBaseWidthExpr = buildRoadBaseWidthExpr()
            // ~70% of the 1.5x lane width (64 px bitmap -> ~16 px @ z18 for 22.8 px lane)
            val scaledArrowSizeExpr = buildScaledArrowSizeExpr()

            if (style.getLayer(LAYER_LANE_ROAD_BASE) == null) {
                val baseLayer = LineLayer(LAYER_LANE_ROAD_BASE, SOURCE_LANE_ROAD_BASE).apply {
                    minZoom = LANE_OVERLAY_MIN_ZOOM
                    setProperties(
                        PropertyFactory.lineColor(Expression.get("color")),
                        PropertyFactory.lineOpacity(1.0f),
                        PropertyFactory.lineWidth(roadBaseWidthExpr),
                        PropertyFactory.lineCap(Property.LINE_CAP_BUTT),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                    )
                }
                addBelowAnchor(style, baseLayer, anchorId)
            }

            if (style.getLayer(LAYER_LANE_TARGET) == null) {
                val targetLayer = LineLayer(LAYER_LANE_TARGET, SOURCE_LANE_STRIPS).apply {
                    minZoom = LANE_OVERLAY_MIN_ZOOM
                    setProperties(
                        PropertyFactory.lineColor(Expression.get("color")),
                        PropertyFactory.lineOpacity(Expression.get("opacity")),
                        PropertyFactory.lineWidth(laneWidthExpr),
                        PropertyFactory.lineCap(Property.LINE_CAP_BUTT),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                    )
                }
                addBelowAnchor(style, targetLayer, anchorId)
            }

            if (style.getLayer(LAYER_LANE_OUTER_EDGES) == null) {
                val outerLayer = LineLayer(LAYER_LANE_OUTER_EDGES, SOURCE_LANE_OUTER_EDGES).apply {
                    minZoom = LANE_OVERLAY_MIN_ZOOM
                    setProperties(
                        PropertyFactory.lineColor("#FFFFFF"),
                        PropertyFactory.lineOpacity(0.95f),
                        PropertyFactory.lineWidth(sepWidthExpr),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                    )
                }
                addBelowAnchor(style, outerLayer, anchorId)
            }

            val halfYellowGap = DOUBLE_YELLOW_SPACING_PX * 0.5f
            if (style.getLayer(LAYER_LANE_CENTERLINE_YELLOW_LEFT) == null) {
                val leftYellow = LineLayer(LAYER_LANE_CENTERLINE_YELLOW_LEFT, SOURCE_LANE_CENTERLINE_YELLOW).apply {
                    minZoom = LANE_OVERLAY_MIN_ZOOM
                    setProperties(
                        PropertyFactory.lineColor(Expression.get("color")), PropertyFactory.lineOpacity(0.96f),
                        PropertyFactory.lineWidth(DOUBLE_YELLOW_LINE_WIDTH_PX), PropertyFactory.lineOffset(-halfYellowGap),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                    )
                }
                addBelowAnchor(style, leftYellow, anchorId)
            }
            if (style.getLayer(LAYER_LANE_CENTERLINE_YELLOW_RIGHT) == null) {
                val rightYellow = LineLayer(LAYER_LANE_CENTERLINE_YELLOW_RIGHT, SOURCE_LANE_CENTERLINE_YELLOW).apply {
                    minZoom = LANE_OVERLAY_MIN_ZOOM
                    setProperties(
                        PropertyFactory.lineColor(Expression.get("color")), PropertyFactory.lineOpacity(0.96f),
                        PropertyFactory.lineWidth(DOUBLE_YELLOW_LINE_WIDTH_PX), PropertyFactory.lineOffset(halfYellowGap),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                    )
                }
                addBelowAnchor(style, rightYellow, anchorId)
            }

            if (style.getLayer(LAYER_LANE_SEPARATORS) == null) {
                val sepLayer = LineLayer(LAYER_LANE_SEPARATORS, SOURCE_LANE_SEPARATORS).apply {
                    minZoom = LANE_OVERLAY_MIN_ZOOM
                    setProperties(
                        PropertyFactory.lineColor("#FFFFFF"),
                        PropertyFactory.lineOpacity(0.94f),
                        PropertyFactory.lineWidth(sepWidthExpr),
                        PropertyFactory.lineDasharray(arrayOf(2.4f, 2.2f))
                    )
                }
                addBelowAnchor(style, sepLayer, anchorId)
            }

            if (style.getLayer(LAYER_LANE_CONNECTOR) == null) {
                val connectorWidthExpr = Expression.interpolate(
                    Expression.linear(), Expression.zoom(),
                    Expression.stop(15, 7.5f), Expression.stop(17, 9.5f), Expression.stop(19, 11.5f)
                )
                val connectorLayer = LineLayer(LAYER_LANE_CONNECTOR, SOURCE_LANE_CONNECTOR).apply {
                    minZoom = LANE_OVERLAY_MIN_ZOOM
                    setProperties(
                        PropertyFactory.lineColor(Expression.get("color")),
                        PropertyFactory.lineOpacity(0.95f),
                        PropertyFactory.lineWidth(connectorWidthExpr),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                    )
                }
                addBelowAnchor(style, connectorLayer, anchorId)
            }

            if (style.getLayer(LAYER_OUTGOING_RAMP) == null) {
                val rampLayer = LineLayer(LAYER_OUTGOING_RAMP, SOURCE_OUTGOING_RAMP).apply {
                    minZoom = LANE_OVERLAY_MIN_ZOOM
                    setProperties(
                        PropertyFactory.lineColor(Expression.get("color")),
                        PropertyFactory.lineOpacity(0.92f),
                        PropertyFactory.lineWidth(laneWidthExpr),
                        PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
                        PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)
                    )
                }
                addBelowAnchor(style, rampLayer, anchorId)
            }

            if (style.getLayer(LAYER_LANE_ARROWS) == null) {
                val arrowLayer = SymbolLayer(LAYER_LANE_ARROWS, SOURCE_LANE_ARROWS).apply {
                    minZoom = LANE_OVERLAY_MIN_ZOOM
                    setProperties(
                        PropertyFactory.iconImage(Expression.get("icon")),
                        PropertyFactory.iconSize(scaledArrowSizeExpr),
                        PropertyFactory.iconRotate(Expression.get("bearing")),
                        PropertyFactory.iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP),
                        PropertyFactory.iconPitchAlignment(Property.ICON_PITCH_ALIGNMENT_MAP),
                        PropertyFactory.iconAllowOverlap(true),
                        PropertyFactory.iconIgnorePlacement(true)
                    )
                }
                addBelowAnchor(style, arrowLayer, anchorId)
            }
            areLaneOverlayLayersReady(style)
        }.getOrDefault(false)
    }

    fun updateLaneOverlay(
        style: Style,
        overlay: LaneOverlayData?,
        highlightColorHex: String = LaneHighlightColor.BLUE.hex,
        laneConfidence: LaneConfidence = LaneConfidence.HIGH,
        isNightMode: Boolean = false
    ) {
        if (!style.isFullyLoaded) return
        val emptyFc = FeatureCollection.fromFeatures(emptyArray())
        if (overlay == null) {
            runCatching {
                style.getSourceAs<GeoJsonSource>(SOURCE_LANE_ROAD_BASE)?.setGeoJson(emptyFc)
                style.getSourceAs<GeoJsonSource>(SOURCE_LANE_STRIPS)?.setGeoJson(emptyFc)
                style.getSourceAs<GeoJsonSource>(SOURCE_LANE_OUTER_EDGES)?.setGeoJson(emptyFc)
                style.getSourceAs<GeoJsonSource>(SOURCE_LANE_CENTERLINE_YELLOW)?.setGeoJson(emptyFc)
                style.getSourceAs<GeoJsonSource>(SOURCE_LANE_SEPARATORS)?.setGeoJson(emptyFc)
                style.getSourceAs<GeoJsonSource>(SOURCE_LANE_CONNECTOR)?.setGeoJson(emptyFc)
                style.getSourceAs<GeoJsonSource>(SOURCE_LANE_ARROWS)?.setGeoJson(emptyFc)
                style.getSourceAs<GeoJsonSource>(SOURCE_OUTGOING_RAMP)?.setGeoJson(emptyFc)
            }
            return
        }

        val asphaltHex = LaneTierPalette.asphaltHex(isNightMode)
        val roadBaseFeatures = if (overlay.roadBasePoints.size >= 2) {
            val pts = overlay.roadBasePoints.map { Point.fromLngLat(it.lon, it.lat) }
            listOf(
                Feature.fromGeometry(LineString.fromLngLats(pts)).apply {
                    addNumberProperty("lane_count", overlay.lanes.size)
                    addStringProperty("color", asphaltHex)
                }
            )
        } else {
            emptyList()
        }

        // Only emit strips that have a V1 tier color fill (STRONG or LIGHT); inactive/restricted
        // lanes show the opaque road base directly, and LOW confidence emits zero blue strips.
        val stripFeatures = if (laneConfidence == LaneConfidence.LOW) {
            emptyList()
        } else {
            overlay.lanes.mapNotNull { lane ->
                if (lane.points.size < 2) return@mapNotNull null
                val styleInfo = LaneTierPalette.styleForHex(
                    visualTier = lane.visualTier,
                    highlightColorHex = highlightColorHex,
                    isNightMode = isNightMode
                )
                if (!styleInfo.hasColorFill || styleInfo.fillHex == null) return@mapNotNull null
                val pts = lane.points.map { Point.fromLngLat(it.lon, it.lat) }
                Feature.fromGeometry(LineString.fromLngLats(pts)).apply {
                    addNumberProperty("lane_index", lane.laneIndex)
                    addStringProperty("color", styleInfo.fillHex)
                    addNumberProperty("opacity", styleInfo.fillOpacity)
                }
            }
        }

        val outerEdgeFeatures = overlay.outerEdgeLines.mapNotNull { edge ->
            if (edge.points.size < 2) return@mapNotNull null
            val pts = edge.points.map { Point.fromLngLat(it.lon, it.lat) }
            Feature.fromGeometry(LineString.fromLngLats(pts))
        }

        val sepFeatures = overlay.separators.mapNotNull { sep ->
            if (sep.points.size < 2) return@mapNotNull null
            val pts = sep.points.map { Point.fromLngLat(it.lon, it.lat) }
            Feature.fromGeometry(LineString.fromLngLats(pts))
        }

        val markersToDraw = overlay.allLaneArrowMarkers.ifEmpty { overlay.arrowMarkers }
        val arrowFeatures = markersToDraw.map { m ->
            val effectiveTarget = laneConfidence != LaneConfidence.LOW && m.isTarget
            val iconKey = LaneMapArrowBitmapFactory.ensureIconRegistered(
                style = style,
                directions = m.directions,
                isTarget = effectiveTarget,
                isRestricted = m.isRestricted
            )
            Feature.fromGeometry(Point.fromLngLat(m.position.lon, m.position.lat)).apply {
                addNumberProperty("lane_index", m.laneIndex)
                addNumberProperty("bearing", m.bearingDegrees)
                addStringProperty("icon", iconKey)
                addBooleanProperty("is_large", m.isLargeArrow)
            }
        }

        val rampFeatures = if (laneConfidence != LaneConfidence.LOW && overlay.outgoingRampPath.size >= 2) {
            val pts = overlay.outgoingRampPath.map { Point.fromLngLat(it.lon, it.lat) }
            listOf(
                Feature.fromGeometry(LineString.fromLngLats(pts)).apply {
                    addStringProperty("color", highlightColorHex)
                }
            )
        } else {
            emptyList()
        }

        val connectorFeatures = if (overlay.laneChangeConnectorPoints.size >= 2) {
            val pts = overlay.laneChangeConnectorPoints.map { Point.fromLngLat(it.lon, it.lat) }
            listOf(
                Feature.fromGeometry(LineString.fromLngLats(pts)).apply {
                    addStringProperty("color", MapStyleBuilder.ROUTE_COLOR_0)
                }
            )
        } else {
            emptyList()
        }

        val yellowCenterlineFeatures = if (!overlay.isOneWay && overlay.centerlineYellowPoints.size >= 2) {
            val pts = overlay.centerlineYellowPoints.map { Point.fromLngLat(it.lon, it.lat) }
            listOf(Feature.fromGeometry(LineString.fromLngLats(pts)).apply {
                addStringProperty("color", centerlineColorHex(isOneWay = false, isNightMode = isNightMode))
            })
        } else emptyList()

        runCatching {
            style.getSourceAs<GeoJsonSource>(SOURCE_LANE_ROAD_BASE)?.setGeoJson(FeatureCollection.fromFeatures(roadBaseFeatures))
            style.getSourceAs<GeoJsonSource>(SOURCE_LANE_STRIPS)?.setGeoJson(FeatureCollection.fromFeatures(stripFeatures))
            style.getSourceAs<GeoJsonSource>(SOURCE_LANE_OUTER_EDGES)?.setGeoJson(FeatureCollection.fromFeatures(outerEdgeFeatures))
            style.getSourceAs<GeoJsonSource>(SOURCE_LANE_CENTERLINE_YELLOW)?.setGeoJson(FeatureCollection.fromFeatures(yellowCenterlineFeatures))
            style.getSourceAs<GeoJsonSource>(SOURCE_LANE_SEPARATORS)?.setGeoJson(FeatureCollection.fromFeatures(sepFeatures))
            style.getSourceAs<GeoJsonSource>(SOURCE_LANE_CONNECTOR)?.setGeoJson(FeatureCollection.fromFeatures(connectorFeatures))
            style.getSourceAs<GeoJsonSource>(SOURCE_LANE_ARROWS)?.setGeoJson(FeatureCollection.fromFeatures(arrowFeatures))
            style.getSourceAs<GeoJsonSource>(SOURCE_OUTGOING_RAMP)?.setGeoJson(FeatureCollection.fromFeatures(rampFeatures))
        }
    }

    private fun ensureSource(style: Style, id: String) {
        if (style.getSource(id) == null) {
            style.addSource(GeoJsonSource(id))
        }
    }

    private fun buildStopInterpolateExpr(
        exponentialBase: Float?,
        stops: List<Pair<Int, Float>>
    ): Expression {
        val interp = if (exponentialBase != null) {
            Expression.exponential(exponentialBase)
        } else {
            Expression.linear()
        }
        val stopExprs = stops.map { (z, w) -> Expression.stop(z, w) }.toTypedArray()
        return Expression.interpolate(interp, Expression.zoom(), *stopExprs)
    }

    internal fun buildRoadBaseWidthExpr(): Expression {
        val marginByZoom = RouteOverlaySplitter.ROAD_BASE_EXTRA_MARGIN_STOPS.toMap()
        val stops = RouteOverlaySplitter.LANE_WIDTH_STOPS.map { (z, laneW) ->
            val marginW = marginByZoom[z] ?: RouteOverlaySplitter.roadBaseExtraMarginAtZoom(z.toDouble())
            Expression.stop(z, Expression.sum(Expression.product(Expression.get("lane_count"), Expression.literal(laneW)), Expression.literal(marginW)))
        }.toTypedArray()
        return Expression.interpolate(Expression.exponential(2.0f), Expression.zoom(), *stops)
    }

    internal fun buildScaledArrowSizeExpr(): Expression {
        val stops = listOf(16 to 0.24f, 17 to 0.34f, 18 to 0.46f, 19 to 0.72f, 20 to 1.15f).map { (z, baseSize) ->
            Expression.stop(z, Expression.switchCase(Expression.eq(Expression.get("is_large"), Expression.literal(true)), Expression.literal(baseSize * 1.28f), Expression.literal(baseSize)))
        }.toTypedArray()
        return Expression.interpolate(Expression.linear(), Expression.zoom(), *stops)
    }

    private fun findLaneAnchorLayerId(style: Style): String? {
        if (style.getLayer(MapExtraLayersHelper.LAYER_MANEUVER_ARROW_CASING) != null) {
            return MapExtraLayersHelper.LAYER_MANEUVER_ARROW_CASING
        }
        val allLayers = style.layers
        val routeIdx = allLayers.indexOfFirst { it.id == MapStyleBuilder.LAYER_ROUTE_CHEVRONS }
        if (routeIdx >= 0) {
            allLayers.drop(routeIdx + 1)
                .firstOrNull { it.id.contains("label", ignoreCase = true) }
                ?.let { return it.id }
        }
        return if (style.getLayer(MapStyleBuilder.LAYER_USER_REPORTS_CIRCLE) != null) {
            MapStyleBuilder.LAYER_USER_REPORTS_CIRCLE
        } else null
    }

    private fun addBelowAnchor(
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
}

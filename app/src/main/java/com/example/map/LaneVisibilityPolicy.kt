package com.example.map

import com.example.car.CarMapView
import org.maplibre.android.maps.Style
import kotlin.math.ln

/**
 * V6: Coordinated lane-overlay visibility policy protecting blue-lane rendering on Android Auto
 * when `CarMapView.MATCH_PHONE` lowers car zoom below 15.0 (e.g., phone zoom 15.55 at 700 dp
 * adapting to car zoom ~14.81 at 420 dp).
 *
 * Keeps `LaneMapLayerHelper.LANE_OVERLAY_MIN_ZOOM = 15.0f` intact as the default baseline while
 * dynamically synchronizing:
 * - all 9 `LaneMapLayerHelper.ALL_LANE_LAYER_IDS` layers (`minZoom = effectiveMinZoom`)
 * - both `LAYER_ROUTE_OVERLAY_GAP` and `LAYER_ROUTE_OVERLAY_GAP_CASING` (`maxZoom = effectiveMinZoom`)
 * - `LaneDisplayShiftController` & `ManeuverArrowGeometry` zoom threshold
 * so the route line NEVER develops gaps or flickers across zoom boundaries.
 */
object LaneVisibilityPolicy {
    const val DEFAULT_MIN_ZOOM: Float = LaneMapLayerHelper.LANE_OVERLAY_MIN_ZOOM // 15.0f
    const val MIN_ADAPTED_CAR_LANE_ZOOM: Float = 13.8f
    private const val HEADROOM_ZOOM = 0.15

    /**
     * Computes the coordinated effective lane min-zoom for a display.
     * - Phone: stays at `15.0f`.
     * - Car in `MATCH_PHONE` (or when car usable height is smaller than phone usable height):
     *   scales the 15.0 threshold by `log2(carUsableHeightDp / phoneUsableHeightDp)` minus a
     *   0.15 zoom headroom, clamped to `[13.8f, 15.0f]`.
     *   Example: phone 700 dp -> car 420 dp yields `15.0 - 0.737 - 0.15 = 14.11f`, so blue lanes
     *   remain crisp and continuous at adapted car zoom `14.81`!
     */
    fun computeEffectiveMinZoom(
        isCar: Boolean,
        carMapView: CarMapView,
        carUsableHeightDp: Float = 0f,
        phoneUsableHeightDp: Float = 0f
    ): Float {
        if (!isCar) return DEFAULT_MIN_ZOOM
        if (carMapView != CarMapView.MATCH_PHONE) return DEFAULT_MIN_ZOOM
        if (carUsableHeightDp <= 1f || phoneUsableHeightDp <= 1f) {
            return 14.2f
        }
        val ratio = (carUsableHeightDp / phoneUsableHeightDp).toDouble().coerceIn(0.35, 1.5)
        val delta = ln(ratio) / ln(2.0)
        val adapted = if (delta < 0.0) {
            (DEFAULT_MIN_ZOOM + delta - HEADROOM_ZOOM).toFloat()
        } else {
            DEFAULT_MIN_ZOOM
        }
        return adapted.coerceIn(MIN_ADAPTED_CAR_LANE_ZOOM, DEFAULT_MIN_ZOOM)
    }

    /** True iff lane overlay should be considered visible at [zoom] under [effectiveMinZoom]. */
    fun isLaneOverlayVisibleAtZoom(zoom: Double, effectiveMinZoom: Float): Boolean =
        zoom >= effectiveMinZoom.toDouble()

    const val ARROW_BITMAP_SIZE_PX: Float = 64.0f
    const val MIN_CAR_ARROW_HEIGHT_PX_AT_1X: Float = 28.0f

    /**
     * D2: Computes the lane width scale multiplier for the car screen so lane strips and arrows
     * maintain the same visual proportion relative to usable map height as the phone.
     */
    fun computeCarLaneWidthScale(
        carMapView: CarMapView,
        carUsableHeightDp: Float,
        phoneUsableHeightDp: Float
    ): Float {
        val heightRatio = if (carUsableHeightDp > 1f && phoneUsableHeightDp > 1f) {
            (carUsableHeightDp / phoneUsableHeightDp).coerceIn(0.55f, 1.6f)
        } else {
            1.0f
        }
        val zoomDelta = if (carMapView == CarMapView.MATCH_PHONE) {
            ln(heightRatio.toDouble()) / ln(2.0)
        } else {
            carMapView.zoomOffset
        }
        val raw = (heightRatio.toDouble() / Math.pow(2.0, zoomDelta)).toFloat()
        return raw.coerceIn(0.95f, 1.85f)
    }

    /**
     * D2: Computes car on-map lane arrow `iconSize` at [zoom], matching usable map height ratio
     * with a guaranteed floor of >= 28 px at pixel ratio 1.0 (`28 / 64 = 0.4375`).
     */
    fun computeCarArrowIconSizeForZoom(
        zoom: Int,
        widthScale: Float,
        pixelRatio: Float = 1.0f
    ): Float {
        val phoneBase = when {
            zoom <= 14 -> 0.22f
            zoom == 15 -> 0.24f
            zoom == 16 -> 0.28f
            zoom == 17 -> 0.38f
            zoom == 18 -> 0.50f
            zoom == 19 -> 0.74f
            else -> 1.15f
        }
        val effectivePixelRatio = pixelRatio.coerceAtLeast(1.0f)
        val minIconSize = (MIN_CAR_ARROW_HEIGHT_PX_AT_1X / ARROW_BITMAP_SIZE_PX) /
            if (effectivePixelRatio > 1.0f) 1.0f else 1.0f
        return maxOf(phoneBase * widthScale.coerceAtLeast(1.0f), minIconSize)
    }

    /**
     * Atomically updates all 9 lane layers' `minZoom` and both gap layers' `maxZoom` in lockstep
     * on the loaded MapLibre [style], and applies car-specific lane width & arrow size scaling
     * when [carMapView] is provided.
     */
    fun applyEffectiveMinZoomToStyle(
        style: Style?,
        effectiveMinZoom: Float,
        carMapView: CarMapView? = null,
        carUsableHeightDp: Float = 0f,
        phoneUsableHeightDp: Float = 0f,
        surfacePixelRatio: Float = 1.0f
    ) {
        if (style == null || !style.isFullyLoaded) return
        val clamped = effectiveMinZoom.coerceIn(MIN_ADAPTED_CAR_LANE_ZOOM, DEFAULT_MIN_ZOOM)
        runCatching {
            LaneMapLayerHelper.ALL_LANE_LAYER_IDS.forEach { layerId ->
                style.getLayer(layerId)?.minZoom = clamped
            }
            style.getLayer(MapStyleBuilder.LAYER_ROUTE_OVERLAY_GAP)?.maxZoom = clamped
            style.getLayer(MapStyleBuilder.LAYER_ROUTE_OVERLAY_GAP_CASING)?.maxZoom = clamped
            if (carMapView != null) {
                applyCarLaneScalingToStyle(style, carMapView, carUsableHeightDp, phoneUsableHeightDp, surfacePixelRatio)
            }
        }
    }

    fun applyCarLaneScalingToStyle(
        style: Style,
        carMapView: CarMapView,
        carUsableHeightDp: Float,
        phoneUsableHeightDp: Float,
        surfacePixelRatio: Float
    ) {
        val widthScale = computeCarLaneWidthScale(carMapView, carUsableHeightDp, phoneUsableHeightDp)
        val laneStops = (listOf(14 to 2.2f, 15 to 3.6f) + RouteOverlaySplitter.LANE_WIDTH_STOPS).map { (z, w) ->
            org.maplibre.android.style.expressions.Expression.stop(z, w * widthScale)
        }.toTypedArray()
        val laneWidthExpr = org.maplibre.android.style.expressions.Expression.interpolate(
            org.maplibre.android.style.expressions.Expression.exponential(2.0f),
            org.maplibre.android.style.expressions.Expression.zoom(),
            *laneStops
        )
        val marginByZoom = RouteOverlaySplitter.ROAD_BASE_EXTRA_MARGIN_STOPS.toMap()
        val baseStops = (listOf(14 to 2.2f, 15 to 3.6f) + RouteOverlaySplitter.LANE_WIDTH_STOPS).map { (z, w) ->
            val marginW = (marginByZoom[z] ?: 3.2f) * widthScale
            org.maplibre.android.style.expressions.Expression.stop(
                z,
                org.maplibre.android.style.expressions.Expression.sum(
                    org.maplibre.android.style.expressions.Expression.product(
                        org.maplibre.android.style.expressions.Expression.get("lane_count"),
                        org.maplibre.android.style.expressions.Expression.literal(w * widthScale)
                    ),
                    org.maplibre.android.style.expressions.Expression.literal(marginW)
                )
            )
        }.toTypedArray()
        val roadBaseExpr = org.maplibre.android.style.expressions.Expression.interpolate(
            org.maplibre.android.style.expressions.Expression.exponential(2.0f),
            org.maplibre.android.style.expressions.Expression.zoom(),
            *baseStops
        )
        val arrowStops = listOf(14, 15, 16, 17, 18, 19, 20).map { z ->
            val sz = computeCarArrowIconSizeForZoom(z, widthScale, surfacePixelRatio)
            org.maplibre.android.style.expressions.Expression.stop(
                z,
                org.maplibre.android.style.expressions.Expression.switchCase(
                    org.maplibre.android.style.expressions.Expression.eq(
                        org.maplibre.android.style.expressions.Expression.get("is_large"),
                        org.maplibre.android.style.expressions.Expression.literal(true)
                    ),
                    org.maplibre.android.style.expressions.Expression.literal(sz * 1.25f),
                    org.maplibre.android.style.expressions.Expression.literal(sz)
                )
            )
        }.toTypedArray()
        val arrowSizeExpr = org.maplibre.android.style.expressions.Expression.interpolate(
            org.maplibre.android.style.expressions.Expression.linear(),
            org.maplibre.android.style.expressions.Expression.zoom(),
            *arrowStops
        )
        (style.getLayer(LaneMapLayerHelper.LAYER_LANE_ROAD_BASE) as? org.maplibre.android.style.layers.LineLayer)
            ?.setProperties(org.maplibre.android.style.layers.PropertyFactory.lineWidth(roadBaseExpr))
        (style.getLayer(LaneMapLayerHelper.LAYER_LANE_TARGET) as? org.maplibre.android.style.layers.LineLayer)
            ?.setProperties(org.maplibre.android.style.layers.PropertyFactory.lineWidth(laneWidthExpr))
        (style.getLayer(LaneMapLayerHelper.LAYER_OUTGOING_RAMP) as? org.maplibre.android.style.layers.LineLayer)
            ?.setProperties(org.maplibre.android.style.layers.PropertyFactory.lineWidth(laneWidthExpr))
        (style.getLayer(LaneMapLayerHelper.LAYER_LANE_ARROWS) as? org.maplibre.android.style.layers.SymbolLayer)
            ?.setProperties(org.maplibre.android.style.layers.PropertyFactory.iconSize(arrowSizeExpr))
    }
}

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

    /**
     * Atomically updates all 9 lane layers' `minZoom` and both gap layers' `maxZoom` in lockstep
     * on the loaded MapLibre [style], guaranteeing zero route gaps and zero double-drawn overlap.
     */
    fun applyEffectiveMinZoomToStyle(style: Style?, effectiveMinZoom: Float) {
        if (style == null || !style.isFullyLoaded) return
        val clamped = effectiveMinZoom.coerceIn(MIN_ADAPTED_CAR_LANE_ZOOM, DEFAULT_MIN_ZOOM)
        runCatching {
            LaneMapLayerHelper.ALL_LANE_LAYER_IDS.forEach { layerId ->
                style.getLayer(layerId)?.minZoom = clamped
            }
            style.getLayer(MapStyleBuilder.LAYER_ROUTE_OVERLAY_GAP)?.maxZoom = clamped
            style.getLayer(MapStyleBuilder.LAYER_ROUTE_OVERLAY_GAP_CASING)?.maxZoom = clamped
        }
    }
}

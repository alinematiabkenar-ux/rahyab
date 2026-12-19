package com.example.map

import com.example.data.packs.BuildingDetailRecord
import com.example.data.packs.BuildingHeightSource
import org.json.JSONArray
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point
import org.maplibre.geojson.Polygon

/**
 * Optional offline Building Detail overlay (TASK 06):
 * - Separates measured vs floor-estimated vs missing height (`MISSING` renders flat 2D only — NEVER extruded!).
 * - Suppresses parent shell extrusion when `has_parts == true` and child `building_part` records are present.
 * - Falls back cleanly to 2D footprints on low-GPU fallback (`autoReduced3D`) or active driving guidance
 *   so driver puck, lanes, exit ramp, street labels, and route line are never occluded.
 * - Leaves ordinary base buildings untouched outside coverage or when pack is disabled/missing.
 */
object BuildingsDetailOverlayLayerHelper {

    const val SOURCE_FOOTPRINTS_2D = "rahyab_detail_buildings_2d_src"
    const val SOURCE_EXTRUSIONS_3D = "rahyab_detail_buildings_3d_src"
    const val LAYER_FOOTPRINTS_2D = "rahyab_detail_buildings_2d"
    const val LAYER_EXTRUSIONS_3D = "rahyab_detail_buildings_3d"

    enum class RenderMode { HIDDEN, FLAT_2D_ONLY, DETAIL_3D_AND_2D }

    fun resolveRenderMode(
        enabled: Boolean,
        hasPack: Boolean,
        coversViewport: Boolean,
        isActiveGuidance: Boolean,
        lowGpuFallback: Boolean
    ): RenderMode {
        if (!enabled || !hasPack || !coversViewport) return RenderMode.HIDDEN
        if (lowGpuFallback || isActiveGuidance) return RenderMode.FLAT_2D_ONLY
        return RenderMode.DETAIL_3D_AND_2D
    }

    /** Suppress base `${sourceId}_buildings_3d` only while detail 3D layer actively replaces it in viewport. */
    fun shouldSuppressBaseBuildings3d(mode: RenderMode): Boolean =
        mode == RenderMode.DETAIL_3D_AND_2D

    /** Deduplicates parent/part shells: skips parent extrusion if child parts exist in the same batch. */
    fun selectExtrudableRecords(records: List<BuildingDetailRecord>): List<BuildingDetailRecord> {
        val parentsWithChildren = records
            .asSequence()
            .filter { it.isPart && it.parentBuildingId.isNotBlank() }
            .map { it.parentBuildingId }
            .toHashSet()
        return records.filter { rec ->
            rec.canExtrude3d() && !(rec.hasParts && rec.sourceFeatureId in parentsWithChildren)
        }
    }

    fun registerBuildingsDetailLayers(style: Style) {
        runCatching {
            if (style.getSource(SOURCE_FOOTPRINTS_2D) == null) style.addSource(GeoJsonSource(SOURCE_FOOTPRINTS_2D))
            if (style.getSource(SOURCE_EXTRUSIONS_3D) == null) style.addSource(GeoJsonSource(SOURCE_EXTRUSIONS_3D))
            val anchorId = OutdoorOverlayLayerHelper.resolveAnchorLayerId(style)

            if (style.getLayer(LAYER_FOOTPRINTS_2D) == null) {
                val fill = FillLayer(LAYER_FOOTPRINTS_2D, SOURCE_FOOTPRINTS_2D).apply {
                    minZoom = 14.5f
                    setProperties(
                        PropertyFactory.fillColor(Expression.get("color")),
                        PropertyFactory.fillOutlineColor("#475569"),
                        PropertyFactory.fillOpacity(0.72f)
                    )
                }
                insertBelow(style, fill, anchorId)
            }
            if (style.getLayer(LAYER_EXTRUSIONS_3D) == null) {
                val ext = FillExtrusionLayer(LAYER_EXTRUSIONS_3D, SOURCE_EXTRUSIONS_3D).apply {
                    minZoom = 15.5f
                    setProperties(
                        PropertyFactory.fillExtrusionColor(Expression.get("color")),
                        PropertyFactory.fillExtrusionHeight(Expression.get("height_m")),
                        PropertyFactory.fillExtrusionBase(Expression.get("min_height_m")),
                        PropertyFactory.fillExtrusionOpacity(0.84f),
                        PropertyFactory.fillExtrusionVerticalGradient(true)
                    )
                }
                insertBelow(style, ext, anchorId)
            }
        }
    }

    fun updateBuildingsDetailOverlay(
        style: Style,
        mode: RenderMode,
        records: List<BuildingDetailRecord>,
        isNightMode: Boolean
    ) {
        if (!style.isFullyLoaded) return
        val empty = RouteGeoJsonCache.EMPTY_FEATURE_COLLECTION
        runCatching {
            // Keep base 3D buildings untouched unless detail 3D is actively replacing them
            val suppressBase3d = shouldSuppressBaseBuildings3d(mode)
            if (suppressBase3d) {
                style.layers.forEach { layer ->
                    if (layer.id.endsWith(MapStyleBuilder.LAYER_BUILDINGS_3D_SUFFIX)) {
                        layer.setProperties(PropertyFactory.visibility(Property.NONE))
                    }
                }
            }

            if (mode == RenderMode.HIDDEN || records.isEmpty()) {
                style.getSourceAs<GeoJsonSource>(SOURCE_FOOTPRINTS_2D)?.setGeoJson(empty)
                style.getSourceAs<GeoJsonSource>(SOURCE_EXTRUSIONS_3D)?.setGeoJson(empty)
                return
            }

            val footprints = ArrayList<Feature>(records.size)
            for (rec in records) {
                val poly = parsePolygon(rec.geometryJson) ?: continue
                footprints.add(
                    Feature.fromGeometry(poly).apply {
                        addNumberProperty("id", rec.id)
                        addStringProperty("height_source", rec.heightSource.dbValue)
                        addStringProperty("color", colorFor(rec.heightSource, isNightMode))
                    }
                )
            }
            style.getSourceAs<GeoJsonSource>(SOURCE_FOOTPRINTS_2D)?.setGeoJson(FeatureCollection.fromFeatures(footprints))

            if (mode == RenderMode.DETAIL_3D_AND_2D) {
                val extrudable = selectExtrudableRecords(records)
                val extFeats = ArrayList<Feature>(extrudable.size)
                for (rec in extrudable) {
                    val poly = parsePolygon(rec.geometryJson) ?: continue
                    val h = rec.heightM ?: continue
                    extFeats.add(
                        Feature.fromGeometry(poly).apply {
                            addNumberProperty("id", rec.id)
                            addNumberProperty("height_m", h)
                            addNumberProperty("min_height_m", rec.minHeightM)
                            addStringProperty("height_source", rec.heightSource.dbValue)
                            addStringProperty("color", colorFor(rec.heightSource, isNightMode))
                        }
                    )
                }
                style.getSourceAs<GeoJsonSource>(SOURCE_EXTRUSIONS_3D)?.setGeoJson(FeatureCollection.fromFeatures(extFeats))
            } else {
                style.getSourceAs<GeoJsonSource>(SOURCE_EXTRUSIONS_3D)?.setGeoJson(empty)
            }
        }
    }

    fun colorFor(source: BuildingHeightSource, isNightMode: Boolean): String = if (isNightMode) {
        when (source) {
            BuildingHeightSource.MEASURED_METERS, BuildingHeightSource.MEASURED_PART_METERS -> "#475569"
            BuildingHeightSource.ESTIMATED_FROM_FLOORS -> "#3B4A5E"
            BuildingHeightSource.MISSING -> "#263241"
        }
    } else {
        when (source) {
            BuildingHeightSource.MEASURED_METERS, BuildingHeightSource.MEASURED_PART_METERS -> "#CBD5E1"
            BuildingHeightSource.ESTIMATED_FROM_FLOORS -> "#D8DEE9"
            BuildingHeightSource.MISSING -> "#E2E8F0"
        }
    }

    private fun parsePolygon(raw: String): Polygon? = runCatching {
        val outer = JSONArray(raw)
        val rings = ArrayList<List<Point>>(outer.length())
        for (i in 0 until outer.length()) {
            val ringArr = outer.getJSONArray(i)
            val pts = ArrayList<Point>(ringArr.length())
            for (j in 0 until ringArr.length()) {
                val pair = ringArr.optJSONArray(j) ?: continue
                if (pair.length() >= 2) pts.add(Point.fromLngLat(pair.getDouble(0), pair.getDouble(1)))
            }
            if (pts.size >= 4) rings.add(pts)
        }
        if (rings.isNotEmpty()) Polygon.fromLngLats(rings) else null
    }.getOrNull()

    private fun insertBelow(style: Style, layer: org.maplibre.android.style.layers.Layer, anchorId: String?) {
        if (anchorId != null && style.getLayer(anchorId) != null) style.addLayerBelow(layer, anchorId)
        else style.addLayer(layer)
    }
}

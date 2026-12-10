package com.example.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import com.example.navigation.CountedTrafficSignal
import com.example.navigation.ManeuverReference
import com.example.navigation.RouteReferencePoints
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.Point

/**
 * L4: Renders numbered traffic-light badges (`1`, `2`, `3`) and highlighted landmark markers
 * on the map during the final 400 m approach to a city maneuver.
 */
object RouteReferenceMapLayerHelper {

    const val SOURCE_COUNTED_SIGNALS = "rahyab_counted_signals_src"
    const val LAYER_COUNTED_SIGNALS = "rahyab_counted_signals_layer"
    const val SOURCE_LANDMARK_HIGHLIGHT = "rahyab_landmark_highlight_src"
    const val LAYER_LANDMARK_HIGHLIGHT = "rahyab_landmark_highlight_layer"

    const val IMG_SIGNAL_1 = "rahyab_sig_badge_1"
    const val IMG_SIGNAL_2 = "rahyab_sig_badge_2"
    const val IMG_SIGNAL_3 = "rahyab_sig_badge_3"
    const val IMG_LANDMARK_PIN = "rahyab_landmark_highlight_pin"

    fun registerLayers(style: Style) {
        runCatching {
            style.addImage(IMG_SIGNAL_1, createNumberedSignalBadgeBitmap(1))
            style.addImage(IMG_SIGNAL_2, createNumberedSignalBadgeBitmap(2))
            style.addImage(IMG_SIGNAL_3, createNumberedSignalBadgeBitmap(3))
            style.addImage(IMG_LANDMARK_PIN, createLandmarkHighlightBitmap())

            if (style.getSource(SOURCE_COUNTED_SIGNALS) == null) {
                style.addSource(GeoJsonSource(SOURCE_COUNTED_SIGNALS))
            }
            if (style.getLayer(LAYER_COUNTED_SIGNALS) == null) {
                val layer = SymbolLayer(LAYER_COUNTED_SIGNALS, SOURCE_COUNTED_SIGNALS).apply {
                    minZoom = 13.0f
                    setProperties(
                        PropertyFactory.iconImage(Expression.get("icon")),
                        PropertyFactory.iconSize(1.0f),
                        PropertyFactory.iconAllowOverlap(true),
                        PropertyFactory.iconIgnorePlacement(true)
                    )
                }
                style.addLayer(layer)
            }

            if (style.getSource(SOURCE_LANDMARK_HIGHLIGHT) == null) {
                style.addSource(GeoJsonSource(SOURCE_LANDMARK_HIGHLIGHT))
            }
            if (style.getLayer(LAYER_LANDMARK_HIGHLIGHT) == null) {
                val layer = SymbolLayer(LAYER_LANDMARK_HIGHLIGHT, SOURCE_LANDMARK_HIGHLIGHT).apply {
                    minZoom = 14.0f
                    setProperties(
                        PropertyFactory.iconImage(IMG_LANDMARK_PIN),
                        PropertyFactory.iconSize(1.0f),
                        PropertyFactory.iconAllowOverlap(true),
                        PropertyFactory.iconIgnorePlacement(true),
                        PropertyFactory.textField(Expression.get("label")),
                        PropertyFactory.textSize(12.0f),
                        PropertyFactory.textColor("#FFFFFF"),
                        PropertyFactory.textHaloColor("#0F172A"),
                        PropertyFactory.textHaloWidth(1.8f),
                        PropertyFactory.textOffset(arrayOf(0f, 1.8f)),
                        PropertyFactory.textAllowOverlap(true)
                    )
                }
                style.addLayer(layer)
            }
        }
    }

    fun updateReferenceOverlays(
        style: Style,
        distanceToManeuverMeters: Double,
        reference: ManeuverReference?,
        countedSignals: List<CountedTrafficSignal>
    ) {
        if (!style.isFullyLoaded) return
        val withinWindow = distanceToManeuverMeters <= RouteReferencePoints.REFERENCE_CUE_MAX_DISTANCE_M
        val emptyFc = FeatureCollection.fromFeatures(emptyArray())

        val signalFc = if (withinWindow && countedSignals.isNotEmpty()) {
            FeatureCollection.fromFeatures(
                countedSignals.mapNotNull { sig ->
                    val img = when (sig.ordinal) {
                        1 -> IMG_SIGNAL_1
                        2 -> IMG_SIGNAL_2
                        3 -> IMG_SIGNAL_3
                        else -> return@mapNotNull null
                    }
                    Feature.fromGeometry(Point.fromLngLat(sig.location.lon, sig.location.lat)).apply {
                        addStringProperty("icon", img)
                    }
                }
            )
        } else {
            emptyFc
        }

        val landmarkFc = if (withinWindow && reference is ManeuverReference.Landmark) {
            FeatureCollection.fromFeature(
                Feature.fromGeometry(Point.fromLngLat(reference.location.lon, reference.location.lat)).apply {
                    addStringProperty("label", reference.displayName)
                }
            )
        } else {
            emptyFc
        }

        runCatching {
            style.getSourceAs<GeoJsonSource>(SOURCE_COUNTED_SIGNALS)?.setGeoJson(signalFc)
            style.getSourceAs<GeoJsonSource>(SOURCE_LANDMARK_HIGHLIGHT)?.setGeoJson(landmarkFc)
        }
    }

    private fun createNumberedSignalBadgeBitmap(ordinal: Int): Bitmap {
        val size = 56
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = size / 2f
        val cy = size / 2f
        canvas.drawCircle(cx, cy, 24f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        canvas.drawCircle(cx, cy, 20f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0F766E") })
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 26f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val ty = cy - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(ordinal.toString(), cx, ty, textPaint)
        return bmp
    }

    private fun createLandmarkHighlightBitmap(): Bitmap {
        val size = 58
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = size / 2f
        val cy = size / 2f
        canvas.drawCircle(cx, cy, 25f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        canvas.drawCircle(cx, cy, 20f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#D97706") })
        canvas.drawCircle(cx, cy, 8f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        return bmp
    }
}

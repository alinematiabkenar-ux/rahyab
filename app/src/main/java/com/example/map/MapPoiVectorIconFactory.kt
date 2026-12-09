package com.example.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import org.maplibre.android.maps.Style

/**
 * M2: Draws original crisp offline Canvas vector POI icons (no letter badges except P and Hospital H,
 * no brand logos), plus one-way road arrows and terrain peak triangles.
 */
internal object MapPoiVectorIconFactory {

    private const val SIZE = 48

    fun registerAllPoiAndMapIcons(style: Style, isNightMode: Boolean) {
        style.addImage(MapStyleBuilder.IMAGE_POI_GAS, buildIcon("#0284C7", ::drawFuelPump))
        style.addImage(MapStyleBuilder.IMAGE_POI_EV, buildIcon("#059669", ::drawEvPlug))
        style.addImage(MapStyleBuilder.IMAGE_POI_PARKING, buildIcon("#2563EB") { c, cx, cy, p -> drawBoldLetter(c, cx, cy, "P") })
        style.addImage(MapStyleBuilder.IMAGE_POI_RESTAURANT, buildIcon("#EA580C", ::drawForkAndKnife))
        style.addImage(MapStyleBuilder.IMAGE_POI_CAFE, buildIcon("#92400E", ::drawCoffeeCup))
        style.addImage(MapStyleBuilder.IMAGE_POI_GROCERY, buildIcon("#16A34A", ::drawShoppingCart))
        style.addImage(MapStyleBuilder.IMAGE_POI_PHARMACY, buildIcon("#0D9488", ::drawPharmacyCross))
        style.addImage(MapStyleBuilder.IMAGE_POI_HOSPITAL, buildIcon("#DC2626") { c, cx, cy, p -> drawBoldLetter(c, cx, cy, "H") })
        style.addImage(MapStyleBuilder.IMAGE_POI_BANK, buildIcon("#0F766E", ::drawBankBuilding))
        style.addImage(MapStyleBuilder.IMAGE_POI_HOTEL, buildIcon("#4F46E5", ::drawBed))
        style.addImage(MapStyleBuilder.IMAGE_POI_SCHOOL, buildIcon("#7C3AED", ::drawSchoolCap))
        style.addImage(MapStyleBuilder.IMAGE_POI_AIRPORT, buildIcon("#0369A1", ::drawAirplane))
        style.addImage(MapStyleBuilder.IMAGE_POI_PARK, buildIcon("#15803D", ::drawParkTree))
        style.addImage(MapStyleBuilder.IMAGE_POI_TOILET, buildIcon("#475569", ::drawToilet))
        style.addImage(MapStyleBuilder.IMAGE_ONEWAY_ARROW, createOneWayArrowBitmap(isNightMode))
        style.addImage(MapStyleBuilder.IMAGE_PEAK_TRIANGLE, createPeakTriangleBitmap(isNightMode))
    }

    private fun buildIcon(bgHex: String, drawGlyph: (Canvas, Float, Float, Paint) -> Unit): Bitmap {
        val bmp = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = SIZE / 2f
        val cy = SIZE / 2f
        canvas.drawCircle(cx, cy + 1.5f, 20f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(65, 15, 23, 42)
        })
        canvas.drawCircle(cx, cy, 19.5f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(bgHex)
            style = Paint.Style.FILL
        })
        canvas.drawCircle(cx, cy, 19.5f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2.6f
        })
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        drawGlyph(canvas, cx, cy, paint)
        return bmp
    }

    private fun drawBoldLetter(canvas: Canvas, cx: Float, cy: Float, letter: String) {
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 23f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val yOffset = (tp.descent() + tp.ascent()) / 2f
        canvas.drawText(letter, cx, cy - yOffset, tp)
    }

    private fun drawFuelPump(c: Canvas, cx: Float, cy: Float, p: Paint) {
        // Pump body
        c.drawRoundRect(RectF(cx - 9f, cy - 10f, cx + 3f, cy + 10f), 2.5f, 2.5f, p)
        // Base
        c.drawRect(cx - 10.5f, cy + 8.5f, cx + 4.5f, cy + 11f, p)
        // Screen cutout
        val cutout = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0284C7") }
        c.drawRoundRect(RectF(cx - 6.8f, cy - 7.5f, cx + 0.8f, cy - 2f), 1.2f, 1.2f, cutout)
        // Hose & nozzle
        val stroke = Paint(p).apply { style = Paint.Style.STROKE; strokeWidth = 2.4f }
        val hose = Path().apply {
            moveTo(cx + 3f, cy - 5f)
            lineTo(cx + 7.5f, cy - 5f)
            lineTo(cx + 7.5f, cy + 5.5f)
            quadTo(cx + 7.5f, cy + 8.5f, cx + 5f, cy + 8.5f)
        }
        c.drawPath(hose, stroke)
        c.drawLine(cx + 6.5f, cy - 9f, cx + 10f, cy - 5.5f, stroke)
    }

    private fun drawEvPlug(c: Canvas, cx: Float, cy: Float, p: Paint) {
        // Plug head & prongs
        val stroke = Paint(p).apply { style = Paint.Style.STROKE; strokeWidth = 2.4f }
        c.drawLine(cx - 3.5f, cy - 11f, cx - 3.5f, cy - 6.5f, stroke)
        c.drawLine(cx + 3.5f, cy - 11f, cx + 3.5f, cy - 6.5f, stroke)
        c.drawRoundRect(RectF(cx - 7f, cy - 6.5f, cx + 7f, cy + 1f), 3f, 3f, p)
        // Lower lightning bolt / cable
        val bolt = Path().apply {
            moveTo(cx + 1f, cy + 0.5f)
            lineTo(cx - 4.5f, cy + 6.5f)
            lineTo(cx, cy + 6.5f)
            lineTo(cx - 1.5f, cy + 11.5f)
            lineTo(cx + 4.5f, cy + 5f)
            lineTo(cx + 0.5f, cy + 5f)
            close()
        }
        c.drawPath(bolt, p)
    }

    private fun drawForkAndKnife(c: Canvas, cx: Float, cy: Float, p: Paint) {
        val stroke = Paint(p).apply { style = Paint.Style.STROKE; strokeWidth = 2.2f }
        // Fork left
        c.drawLine(cx - 5.5f, cy - 10f, cx - 5.5f, cy + 10.5f, stroke)
        c.drawLine(cx - 8.5f, cy - 10f, cx - 8.5f, cy - 3.5f, stroke)
        c.drawLine(cx - 2.5f, cy - 10f, cx - 2.5f, cy - 3.5f, stroke)
        c.drawLine(cx - 8.5f, cy - 3.5f, cx - 2.5f, cy - 3.5f, stroke)
        // Knife right
        c.drawLine(cx + 5.5f, cy - 10f, cx + 5.5f, cy + 10.5f, stroke)
        val blade = Path().apply {
            moveTo(cx + 5.5f, cy - 10.5f)
            quadTo(cx + 10f, cy - 6f, cx + 8.5f, cy + 0.5f)
            lineTo(cx + 5.5f, cy + 0.5f)
            close()
        }
        c.drawPath(blade, p)
    }

    private fun drawCoffeeCup(c: Canvas, cx: Float, cy: Float, p: Paint) {
        // Cup body
        val cup = Path().apply {
            moveTo(cx - 8.5f, cy - 3.5f)
            lineTo(cx + 5.5f, cy - 3.5f)
            lineTo(cx + 4f, cy + 6.5f)
            quadTo(cx - 1.5f, cy + 8.5f, cx - 7f, cy + 6.5f)
            close()
        }
        c.drawPath(cup, p)
        // Handle & saucer
        val stroke = Paint(p).apply { style = Paint.Style.STROKE; strokeWidth = 2.2f }
        c.drawArc(RectF(cx + 2.5f, cy - 2f, cx + 10f, cy + 4.5f), -90f, 180f, false, stroke)
        c.drawLine(cx - 9.5f, cy + 9.5f, cx + 7.5f, cy + 9.5f, stroke)
        // Steam wisps
        stroke.strokeWidth = 1.6f
        c.drawLine(cx - 4f, cy - 6.5f, cx - 4f, cy - 10.5f, stroke)
        c.drawLine(cx + 0.5f, cy - 6.5f, cx + 0.5f, cy - 11f, stroke)
    }

    private fun drawShoppingCart(c: Canvas, cx: Float, cy: Float, p: Paint) {
        val stroke = Paint(p).apply { style = Paint.Style.STROKE; strokeWidth = 2.3f }
        val cart = Path().apply {
            moveTo(cx - 10.5f, cy - 7.5f)
            lineTo(cx - 6.5f, cy - 7.5f)
            lineTo(cx - 3.5f, cy + 4f)
            lineTo(cx + 7.5f, cy + 4f)
            lineTo(cx + 10f, cy - 4.5f)
            lineTo(cx - 5.5f, cy - 4.5f)
        }
        c.drawPath(cart, stroke)
        c.drawCircle(cx - 2.5f, cy + 8.5f, 2.2f, p)
        c.drawCircle(cx + 6.5f, cy + 8.5f, 2.2f, p)
    }

    private fun drawPharmacyCross(c: Canvas, cx: Float, cy: Float, p: Paint) {
        c.drawRoundRect(RectF(cx - 3.6f, cy - 10.5f, cx + 3.6f, cy + 10.5f), 2f, 2f, p)
        c.drawRoundRect(RectF(cx - 10.5f, cy - 3.6f, cx + 10.5f, cy + 3.6f), 2f, 2f, p)
    }

    private fun drawBankBuilding(c: Canvas, cx: Float, cy: Float, p: Paint) {
        val roof = Path().apply {
            moveTo(cx, cy - 11f)
            lineTo(cx + 11f, cy - 4f)
            lineTo(cx - 11f, cy - 4f)
            close()
        }
        c.drawPath(roof, p)
        c.drawRect(cx - 8f, cy - 2.5f, cx - 5f, cy + 6.5f, p)
        c.drawRect(cx - 1.5f, cy - 2.5f, cx + 1.5f, cy + 6.5f, p)
        c.drawRect(cx + 5f, cy - 2.5f, cx + 8f, cy + 6.5f, p)
        c.drawRect(cx - 11f, cy + 7.5f, cx + 11f, cy + 10.5f, p)
    }

    private fun drawBed(c: Canvas, cx: Float, cy: Float, p: Paint) {
        c.drawRect(cx - 10.5f, cy - 6.5f, cx - 8f, cy + 9f, p)
        c.drawRect(cx - 10.5f, cy + 1.5f, cx + 10.5f, cy + 5.5f, p)
        c.drawRect(cx + 8f, cy + 1.5f, cx + 10.5f, cy + 9f, p)
        c.drawCircle(cx - 4.5f, cy - 2f, 2.5f, p)
        c.drawRoundRect(RectF(cx - 1f, cy - 3.5f, cx + 9.5f, cy + 1.5f), 2.5f, 2.5f, p)
    }

    private fun drawSchoolCap(c: Canvas, cx: Float, cy: Float, p: Paint) {
        val mortar = Path().apply {
            moveTo(cx, cy - 9.5f)
            lineTo(cx + 11.5f, cy - 3.5f)
            lineTo(cx, cy + 2.5f)
            lineTo(cx - 11.5f, cy - 3.5f)
            close()
        }
        c.drawPath(mortar, p)
        val capBody = Path().apply {
            moveTo(cx - 6.5f, cy + 0.5f)
            lineTo(cx - 6.5f, cy + 6.5f)
            quadTo(cx, cy + 10f, cx + 6.5f, cy + 6.5f)
            lineTo(cx + 6.5f, cy + 0.5f)
            close()
        }
        c.drawPath(capBody, p)
        val stroke = Paint(p).apply { style = Paint.Style.STROKE; strokeWidth = 2f }
        c.drawLine(cx + 10f, cy - 2.5f, cx + 10f, cy + 6f, stroke)
    }

    private fun drawAirplane(c: Canvas, cx: Float, cy: Float, p: Paint) {
        val plane = Path().apply {
            moveTo(cx, cy - 11.5f)
            lineTo(cx + 2.4f, cy - 3f)
            lineTo(cx + 11f, cy + 2f)
            lineTo(cx + 11f, cy + 4.5f)
            lineTo(cx + 2.2f, cy + 2f)
            lineTo(cx + 2f, cy + 8f)
            lineTo(cx + 5.5f, cy + 10.5f)
            lineTo(cx + 5.5f, cy + 12f)
            lineTo(cx, cy + 10.5f)
            lineTo(cx - 5.5f, cy + 12f)
            lineTo(cx - 5.5f, cy + 10.5f)
            lineTo(cx - 2f, cy + 8f)
            lineTo(cx - 2.2f, cy + 2f)
            lineTo(cx - 11f, cy + 4.5f)
            lineTo(cx - 11f, cy + 2f)
            lineTo(cx - 2.4f, cy - 3f)
            close()
        }
        c.drawPath(plane, p)
    }

    private fun drawParkTree(c: Canvas, cx: Float, cy: Float, p: Paint) {
        c.drawCircle(cx, cy - 4.5f, 6f, p)
        c.drawCircle(cx - 4.5f, cy - 0.5f, 4.8f, p)
        c.drawCircle(cx + 4.5f, cy - 0.5f, 4.8f, p)
        c.drawRect(cx - 2f, cy + 3f, cx + 2f, cy + 11f, p)
    }

    private fun drawToilet(c: Canvas, cx: Float, cy: Float, p: Paint) {
        // Vertical divider
        val stroke = Paint(p).apply { style = Paint.Style.STROKE; strokeWidth = 1.8f }
        c.drawLine(cx, cy - 9.5f, cx, cy + 10f, stroke)
        // Left figure
        c.drawCircle(cx - 6f, cy - 7f, 2.4f, p)
        c.drawRoundRect(RectF(cx - 8.5f, cy - 3.5f, cx - 3.5f, cy + 9f), 2f, 2f, p)
        // Right figure
        c.drawCircle(cx + 6f, cy - 7f, 2.4f, p)
        val skirt = Path().apply {
            moveTo(cx + 4f, cy - 3.5f)
            lineTo(cx + 8f, cy - 3.5f)
            lineTo(cx + 9.5f, cy + 5f)
            lineTo(cx + 2.5f, cy + 5f)
            close()
        }
        c.drawPath(skirt, p)
        c.drawRect(cx + 4.2f, cy + 5f, cx + 7.8f, cy + 9f, p)
    }

    private fun createOneWayArrowBitmap(isNightMode: Boolean): Bitmap {
        val w = 32
        val h = 20
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val color = if (isNightMode) Color.parseColor("#CBD5E1") else Color.parseColor("#475569")
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = 2.6f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        c.drawLine(4f, h / 2f, w - 6f, h / 2f, p)
        val tip = Path().apply {
            moveTo(w - 12f, 4f)
            lineTo(w - 4f, h / 2f)
            lineTo(w - 12f, h - 4f)
        }
        c.drawPath(tip, p)
        return bmp
    }

    private fun createPeakTriangleBitmap(isNightMode: Boolean): Bitmap {
        val size = 28
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val tri = Path().apply {
            moveTo(size / 2f, 4f)
            lineTo(size - 4f, size - 5f)
            lineTo(4f, size - 5f)
            close()
        }
        c.drawPath(tri, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isNightMode) Color.parseColor("#D6C7B2") else Color.parseColor("#5C4033")
            style = Paint.Style.FILL
        })
        c.drawPath(tri, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isNightMode) Color.parseColor("#0F172A") else Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 2f
        })
        return bmp
    }
}

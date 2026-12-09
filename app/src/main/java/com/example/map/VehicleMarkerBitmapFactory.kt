package com.example.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import org.maplibre.android.maps.Style

/**
 * M9: Original top-down Canvas-drawn vehicle markers (`arrow`, `sedan` / legacy `car`, `suv`,
 * `motorcycle`) with day/night shading, night headlight glow, and poor-GPS gray variants.
 */
object VehicleMarkerBitmapFactory {

    val ALLOWED_STYLES: Set<String> = setOf("arrow", "car", "sedan", "suv", "motorcycle")

    fun normalizeStyle(raw: String?): String =
        raw?.trim()?.lowercase()?.takeIf { it in ALLOWED_STYLES } ?: "arrow"

    fun resolveIconId(style: String, isPoorGps: Boolean): String {
        val key = normalizeStyle(style)
        return when (key) {
            "car", "sedan" -> if (isPoorGps) MapStyleBuilder.IMAGE_USER_CAR_GRAY else MapStyleBuilder.IMAGE_USER_CAR
            "suv" -> if (isPoorGps) MapStyleBuilder.IMAGE_USER_SUV_GRAY else MapStyleBuilder.IMAGE_USER_SUV
            "motorcycle" -> if (isPoorGps) MapStyleBuilder.IMAGE_USER_MOTO_GRAY else MapStyleBuilder.IMAGE_USER_MOTO
            else -> if (isPoorGps) MapStyleBuilder.IMAGE_USER_ARROW_GRAY else MapStyleBuilder.IMAGE_USER_ARROW
        }
    }

    fun registerAllVehicleMarkers(style: Style, isNightMode: Boolean) {
        style.addImage(MapStyleBuilder.IMAGE_USER_ARROW, createArrowBitmap(isNightMode, isPoorGps = false))
        style.addImage(MapStyleBuilder.IMAGE_USER_ARROW_GRAY, createArrowBitmap(isNightMode, isPoorGps = true))
        style.addImage(MapStyleBuilder.IMAGE_USER_CAR, createSedanBitmap(isNightMode, isPoorGps = false))
        style.addImage(MapStyleBuilder.IMAGE_USER_CAR_GRAY, createSedanBitmap(isNightMode, isPoorGps = true))
        style.addImage(MapStyleBuilder.IMAGE_USER_SUV, createSuvBitmap(isNightMode, isPoorGps = false))
        style.addImage(MapStyleBuilder.IMAGE_USER_SUV_GRAY, createSuvBitmap(isNightMode, isPoorGps = true))
        style.addImage(MapStyleBuilder.IMAGE_USER_MOTO, createMotorcycleBitmap(isNightMode, isPoorGps = false))
        style.addImage(MapStyleBuilder.IMAGE_USER_MOTO_GRAY, createMotorcycleBitmap(isNightMode, isPoorGps = true))
    }

    fun createArrowBitmap(isNightMode: Boolean, isPoorGps: Boolean): Bitmap {
        val size = 112
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val cx = size / 2f
        val cy = size / 2f

        drawGroundShadow(c, cx, cy + 4f, 34f, 34f, isNightMode)
        if (isNightMode && !isPoorGps) drawHeadlightCone(c, cx, 14f, 18f, 22f)

        val leftColor = when {
            isPoorGps -> Color.parseColor("#94A3B8")
            isNightMode -> Color.parseColor("#38BDF8")
            else -> Color.parseColor("#0EA5E9")
        }
        val rightColor = when {
            isPoorGps -> Color.parseColor("#64748B")
            isNightMode -> Color.parseColor("#0284C7")
            else -> Color.parseColor("#0369A1")
        }
        val left = Path().apply {
            moveTo(cx, 12f); lineTo(cx, cy + 16f); lineTo(cx - 30f, size - 20f); close()
        }
        val right = Path().apply {
            moveTo(cx, 12f); lineTo(cx + 30f, size - 20f); lineTo(cx, cy + 16f); close()
        }
        val outline = Path().apply {
            moveTo(cx, 12f); lineTo(cx + 30f, size - 20f); lineTo(cx, cy + 16f); lineTo(cx - 30f, size - 20f); close()
        }
        c.drawPath(left, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = leftColor })
        c.drawPath(right, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = rightColor })
        c.drawPath(outline, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5.5f
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        })
        return bmp
    }

    fun createSedanBitmap(isNightMode: Boolean, isPoorGps: Boolean): Bitmap {
        val size = 112
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val cx = size / 2f
        val cy = size / 2f

        if (isNightMode && !isPoorGps) {
            drawHeadlightCone(c, cx - 12f, 20f, 14f, 24f)
            drawHeadlightCone(c, cx + 12f, 20f, 14f, 24f)
        }
        drawGroundShadow(c, cx, cy + 4f, 28f, 44f, isNightMode)

        val bodyTop = when {
            isPoorGps -> Color.parseColor("#94A3B8")
            isNightMode -> Color.parseColor("#EF4444")
            else -> Color.parseColor("#DC2626")
        }
        val bodyBottom = when {
            isPoorGps -> Color.parseColor("#64748B")
            isNightMode -> Color.parseColor("#B91C1C")
            else -> Color.parseColor("#991B1B")
        }
        val bodyRect = RectF(cx - 21f, 18f, cx + 21f, size - 16f)

        // Side mirrors
        val mirrorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bodyBottom }
        c.drawRoundRect(RectF(cx - 27f, 41f, cx - 19f, 49f), 3f, 3f, mirrorPaint)
        c.drawRoundRect(RectF(cx + 19f, 41f, cx + 27f, 49f), 3f, 3f, mirrorPaint)

        // Sleek sedan body with vertical metallic gradient
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(cx, bodyRect.top, cx, bodyRect.bottom, bodyTop, bodyBottom, Shader.TileMode.CLAMP)
        }
        c.drawRoundRect(bodyRect, 15f, 15f, bodyPaint)
        c.drawRoundRect(bodyRect, 15f, 15f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 3.5f; color = Color.WHITE
        })

        // Front & rear windshields
        val glassColor = if (isNightMode) Color.parseColor("#0F172A") else Color.parseColor("#1E293B")
        val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = glassColor }
        c.drawRoundRect(RectF(cx - 14.5f, 35f, cx + 14.5f, 51f), 6f, 6f, glassPaint)
        c.drawRoundRect(RectF(cx - 13.5f, 70f, cx + 13.5f, 82f), 5f, 5f, glassPaint)

        // Roof panel highlight
        val roofPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isPoorGps) Color.parseColor("#CBD5E1") else Color.parseColor("#F87171")
            alpha = if (isNightMode) 140 else 175
        }
        c.drawRoundRect(RectF(cx - 12f, 51f, cx + 12f, 69f), 5f, 5f, roofPaint)

        // Headlights & taillights
        val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FEF08A") }
        c.drawRoundRect(RectF(cx - 15f, 20f, cx - 7f, 24f), 2f, 2f, headPaint)
        c.drawRoundRect(RectF(cx + 7f, 20f, cx + 15f, 24f), 2f, 2f, headPaint)
        val tailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FCA5A5") }
        c.drawRoundRect(RectF(cx - 15f, size - 21f, cx - 7f, size - 18f), 2f, 2f, tailPaint)
        c.drawRoundRect(RectF(cx + 7f, size - 21f, cx + 15f, size - 18f), 2f, 2f, tailPaint)
        return bmp
    }

    fun createSuvBitmap(isNightMode: Boolean, isPoorGps: Boolean): Bitmap {
        val size = 112
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val cx = size / 2f
        val cy = size / 2f

        if (isNightMode && !isPoorGps) {
            drawHeadlightCone(c, cx - 14f, 18f, 16f, 24f)
            drawHeadlightCone(c, cx + 14f, 18f, 16f, 24f)
        }
        drawGroundShadow(c, cx, cy + 4f, 32f, 47f, isNightMode)

        val bodyTop = when {
            isPoorGps -> Color.parseColor("#94A3B8")
            isNightMode -> Color.parseColor("#14B8A6")
            else -> Color.parseColor("#0F766E")
        }
        val bodyBottom = when {
            isPoorGps -> Color.parseColor("#64748B")
            isNightMode -> Color.parseColor("#0D9488")
            else -> Color.parseColor("#115E59")
        }
        val bodyRect = RectF(cx - 24f, 14f, cx + 24f, size - 12f)

        val mirrorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bodyBottom }
        c.drawRoundRect(RectF(cx - 30f, 36f, cx - 22f, 45f), 3f, 3f, mirrorPaint)
        c.drawRoundRect(RectF(cx + 22f, 36f, cx + 30f, 45f), 3f, 3f, mirrorPaint)

        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(cx, bodyRect.top, cx, bodyRect.bottom, bodyTop, bodyBottom, Shader.TileMode.CLAMP)
        }
        c.drawRoundRect(bodyRect, 12f, 12f, bodyPaint)
        c.drawRoundRect(bodyRect, 12f, 12f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 3.5f; color = Color.WHITE
        })

        // Windshield + long boxy SUV roof + rear glass
        val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isNightMode) Color.parseColor("#0F172A") else Color.parseColor("#1E293B")
        }
        c.drawRoundRect(RectF(cx - 17f, 31f, cx + 17f, 46f), 5f, 5f, glassPaint)
        c.drawRoundRect(RectF(cx - 16f, 83f, cx + 16f, 93f), 4f, 4f, glassPaint)

        // Sunroof + roof rails
        c.drawRoundRect(
            RectF(cx - 13f, 50f, cx + 13f, 77f), 4f, 4f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1E293B"); alpha = 165 }
        )
        val railPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E2E8F0"); strokeWidth = 2.4f; strokeCap = Paint.Cap.ROUND
        }
        c.drawLine(cx - 16.5f, 48f, cx - 16.5f, 82f, railPaint)
        c.drawLine(cx + 16.5f, 48f, cx + 16.5f, 82f, railPaint)

        // Headlights & taillights
        val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FEF08A") }
        c.drawRoundRect(RectF(cx - 18f, 16f, cx - 9f, 20f), 2f, 2f, headPaint)
        c.drawRoundRect(RectF(cx + 9f, 16f, cx + 18f, 20f), 2f, 2f, headPaint)
        val tailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F87171") }
        c.drawRoundRect(RectF(cx - 18f, size - 17f, cx - 9f, size - 14f), 2f, 2f, tailPaint)
        c.drawRoundRect(RectF(cx + 9f, size - 17f, cx + 18f, size - 14f), 2f, 2f, tailPaint)
        return bmp
    }

    fun createMotorcycleBitmap(isNightMode: Boolean, isPoorGps: Boolean): Bitmap {
        val size = 112
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val cx = size / 2f
        val cy = size / 2f

        if (isNightMode && !isPoorGps) drawHeadlightCone(c, cx, 16f, 15f, 24f)
        drawGroundShadow(c, cx, cy + 4f, 20f, 42f, isNightMode)

        val tirePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0F172A") }
        c.drawRoundRect(RectF(cx - 5f, 14f, cx + 5f, 34f), 4f, 4f, tirePaint)
        c.drawRoundRect(RectF(cx - 6f, 76f, cx + 6f, 96f), 4f, 4f, tirePaint)

        // Handlebars
        val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; strokeWidth = 5f; strokeCap = Paint.Cap.ROUND
        }
        c.drawLine(cx - 21f, 38f, cx + 21f, 38f, barPaint)
        val gripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1E293B"); strokeWidth = 3f; strokeCap = Paint.Cap.ROUND
        }
        c.drawLine(cx - 20f, 38f, cx - 12f, 38f, gripPaint)
        c.drawLine(cx + 12f, 38f, cx + 20f, 38f, gripPaint)

        // Fairing & fuel tank
        val bodyColor = when {
            isPoorGps -> Color.parseColor("#94A3B8")
            isNightMode -> Color.parseColor("#F59E0B")
            else -> Color.parseColor("#EA580C")
        }
        val bodyRect = RectF(cx - 11f, 24f, cx + 11f, 84f)
        c.drawRoundRect(bodyRect, 11f, 11f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = bodyColor })
        c.drawRoundRect(bodyRect, 11f, 11f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 3f; color = Color.WHITE
        })

        // Rider shoulders + helmet
        val jacketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isPoorGps) Color.parseColor("#64748B") else Color.parseColor("#1E293B")
        }
        c.drawOval(RectF(cx - 16f, 46f, cx + 16f, 68f), jacketPaint)
        val helmetColor = if (isPoorGps) Color.parseColor("#CBD5E1") else Color.WHITE
        c.drawCircle(cx, 54f, 10.5f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = helmetColor })
        c.drawArc(
            RectF(cx - 8f, 45f, cx + 8f, 57f), 200f, 140f, false,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeWidth = 3f; color = Color.parseColor("#0F172A")
            }
        )

        // Headlamp
        c.drawCircle(cx, 25f, 3.5f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FEF08A") })
        return bmp
    }

    private fun drawGroundShadow(c: Canvas, cx: Float, cy: Float, rx: Float, ry: Float, isNightMode: Boolean) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(if (isNightMode) 115 else 72, 15, 23, 42)
        }
        c.drawOval(RectF(cx - rx, cy - ry, cx + rx, cy + ry), paint)
    }

    private fun drawHeadlightCone(c: Canvas, x: Float, y: Float, radiusX: Float, height: Float) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                x, y, height,
                intArrayOf(Color.argb(145, 254, 249, 195), Color.argb(0, 254, 249, 195)),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        c.drawOval(RectF(x - radiusX, y - height, x + radiusX, y + 4f), paint)
    }
}

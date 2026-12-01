package com.example.map

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import com.example.navigation.LaneDirection
import com.example.navigation.LaneTierPalette
import org.maplibre.android.maps.Style

/**
 * V2: Generates crisp road-painted lane arrow bitmaps for MapLibre symbol layers.
 * Supports single and multi-direction lane arrows (e.g., THROUGH + RIGHT), target (100% white)
 * vs inactive (60% white) alpha, and restricted HOV/bus lane diamond markings.
 */
internal object LaneMapArrowBitmapFactory {

    private const val BITMAP_SIZE = 64

    private fun canonicalize(dir: LaneDirection): String = when (dir) {
        LaneDirection.LEFT, LaneDirection.SHARP_LEFT -> "L"
        LaneDirection.RIGHT, LaneDirection.SHARP_RIGHT -> "R"
        LaneDirection.SLIGHT_LEFT, LaneDirection.MERGE_LEFT -> "SL"
        LaneDirection.SLIGHT_RIGHT, LaneDirection.MERGE_RIGHT -> "SR"
        LaneDirection.U_TURN_LEFT, LaneDirection.U_TURN_RIGHT -> "U"
        LaneDirection.THROUGH -> "T"
    }

    fun iconKey(
        directions: List<LaneDirection>,
        isTarget: Boolean,
        isRestricted: Boolean
    ): String {
        val codes = directions.ifEmpty { listOf(LaneDirection.THROUGH) }
            .map { canonicalize(it) }
            .distinct()
            .sorted()
            .joinToString("_")
        val tierTag = if (isTarget) "hi" else "lo"
        val resTag = if (isRestricted) "_hov" else ""
        return "rahyab_v2_arrow_${codes}_${tierTag}$resTag"
    }

    fun ensureIconRegistered(
        style: Style,
        directions: List<LaneDirection>,
        isTarget: Boolean,
        isRestricted: Boolean
    ): String {
        val key = iconKey(directions, isTarget, isRestricted)
        if (style.getImage(key) == null) {
            val bmp = createArrowBitmap(
                directions = directions.ifEmpty { listOf(LaneDirection.THROUGH) },
                isTarget = isTarget,
                isRestricted = isRestricted
            )
            style.addImage(key, bmp)
        }
        return key
    }

    fun registerBaseIcons(style: Style) {
        val commonDirections = listOf(
            listOf(LaneDirection.THROUGH),
            listOf(LaneDirection.LEFT),
            listOf(LaneDirection.RIGHT),
            listOf(LaneDirection.SLIGHT_LEFT),
            listOf(LaneDirection.SLIGHT_RIGHT),
            listOf(LaneDirection.U_TURN_LEFT),
            listOf(LaneDirection.THROUGH, LaneDirection.LEFT),
            listOf(LaneDirection.THROUGH, LaneDirection.RIGHT),
            listOf(LaneDirection.THROUGH, LaneDirection.SLIGHT_RIGHT),
            listOf(LaneDirection.THROUGH, LaneDirection.SLIGHT_LEFT)
        )
        for (dirs in commonDirections) {
            ensureIconRegistered(style, dirs, isTarget = true, isRestricted = false)
            ensureIconRegistered(style, dirs, isTarget = false, isRestricted = false)
        }
        ensureIconRegistered(style, listOf(LaneDirection.THROUGH), isTarget = false, isRestricted = true)
    }

    fun createArrowBitmap(
        directions: List<LaneDirection>,
        isTarget: Boolean,
        isRestricted: Boolean
    ): Bitmap {
        val size = BITMAP_SIZE
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val alphaFloat = if (isTarget) LaneTierPalette.TARGET_ARROW_ALPHA else LaneTierPalette.INACTIVE_ARROW_ALPHA
        val alphaInt = (alphaFloat * 255f).toInt().coerceIn(0, 255)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(alphaInt, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 6.2f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        val uniqueCodes = directions.map { canonicalize(it) }.distinct()
        val cx = size / 2f
        val baseY = size - 8f
        val splitY = size * 0.56f

        if (isRestricted) {
            // Draw crisp HOV diamond in upper-center alongside/over lane marking
            val dPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb((alphaInt * 0.95f).toInt().coerceIn(0, 255), 255, 255, 255)
                style = Paint.Style.STROKE
                strokeWidth = 4.4f
                strokeJoin = Paint.Join.MITER
            }
            val dPath = Path().apply {
                moveTo(cx, 8f)
                lineTo(cx + 12f, 24f)
                lineTo(cx, 40f)
                lineTo(cx - 12f, 24f)
                close()
            }
            canvas.drawPath(dPath, dPaint)
            return bmp
        }

        val path = Path()
        if (uniqueCodes.size == 1) {
            drawSingleDirection(path, uniqueCodes.first(), size, cx, baseY)
        } else {
            // Shared vertical stem + each branch clearly separated
            path.moveTo(cx, baseY)
            path.lineTo(cx, splitY)
            for (code in uniqueCodes) {
                drawBranchDirection(path, code, size, cx, splitY)
            }
        }
        canvas.drawPath(path, paint)
        return bmp
    }

    private fun drawSingleDirection(path: Path, code: String, size: Int, cx: Float, baseY: Float) {
        when (code) {
            "L" -> {
                path.moveTo(cx + 8f, baseY)
                path.lineTo(cx + 8f, 26f)
                path.lineTo(12f, 26f)
                path.moveTo(23f, 15f)
                path.lineTo(12f, 26f)
                path.lineTo(23f, 37f)
            }
            "R" -> {
                path.moveTo(cx - 8f, baseY)
                path.lineTo(cx - 8f, 26f)
                path.lineTo(size - 12f, 26f)
                path.moveTo(size - 23f, 15f)
                path.lineTo(size - 12f, 26f)
                path.lineTo(size - 23f, 37f)
            }
            "SL" -> {
                path.moveTo(cx + 7f, baseY)
                path.lineTo(cx + 3f, 34f)
                path.lineTo(16f, 12f)
                path.moveTo(15f, 27f)
                path.lineTo(16f, 12f)
                path.lineTo(30f, 16f)
            }
            "SR" -> {
                path.moveTo(cx - 7f, baseY)
                path.lineTo(cx - 3f, 34f)
                path.lineTo(size - 16f, 12f)
                path.moveTo(size - 15f, 27f)
                path.lineTo(size - 16f, 12f)
                path.lineTo(size - 30f, 16f)
            }
            "U" -> {
                path.moveTo(cx + 11f, baseY)
                path.lineTo(cx + 11f, 20f)
                path.quadTo(cx + 11f, 9f, cx, 9f)
                path.quadTo(cx - 11f, 9f, cx - 11f, 20f)
                path.lineTo(cx - 11f, 38f)
                path.moveTo(cx - 20f, 29f)
                path.lineTo(cx - 11f, 38f)
                path.lineTo(cx - 2f, 29f)
            }
            else -> {
                path.moveTo(cx, baseY)
                path.lineTo(cx, 11f)
                path.moveTo(cx - 12f, 24f)
                path.lineTo(cx, 11f)
                path.lineTo(cx + 12f, 24f)
            }
        }
    }

    private fun drawBranchDirection(path: Path, code: String, size: Int, cx: Float, splitY: Float) {
        when (code) {
            "T" -> {
                path.moveTo(cx, splitY)
                path.lineTo(cx, 10f)
                path.moveTo(cx - 9f, 20f)
                path.lineTo(cx, 10f)
                path.lineTo(cx + 9f, 20f)
            }
            "L" -> {
                path.moveTo(cx, splitY)
                path.lineTo(cx, 30f)
                path.lineTo(10f, 30f)
                path.moveTo(19f, 21f)
                path.lineTo(10f, 30f)
                path.lineTo(19f, 39f)
            }
            "R" -> {
                path.moveTo(cx, splitY)
                path.lineTo(cx, 30f)
                path.lineTo(size - 10f, 30f)
                path.moveTo(size - 19f, 21f)
                path.lineTo(size - 10f, 30f)
                path.lineTo(size - 19f, 39f)
            }
            "SL" -> {
                path.moveTo(cx, splitY)
                path.lineTo(13f, 16f)
                path.moveTo(13f, 28f)
                path.lineTo(13f, 16f)
                path.lineTo(25f, 18f)
            }
            "SR" -> {
                path.moveTo(cx, splitY)
                path.lineTo(size - 13f, 16f)
                path.moveTo(size - 13f, 28f)
                path.lineTo(size - 13f, 16f)
                path.lineTo(size - 25f, 18f)
            }
            "U" -> {
                path.moveTo(cx, splitY)
                path.quadTo(cx - 10f, 24f, 12f, 38f)
                path.moveTo(7f, 29f)
                path.lineTo(12f, 38f)
                path.lineTo(21f, 34f)
            }
        }
    }
}

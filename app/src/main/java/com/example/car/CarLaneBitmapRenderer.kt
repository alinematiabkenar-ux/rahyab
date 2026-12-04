package com.example.car

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import androidx.car.app.model.CarIcon
import androidx.core.graphics.drawable.IconCompat
import com.example.map.LaneHighlightColor
import com.example.navigation.LaneConfidence
import com.example.navigation.LaneDirection
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LaneTierPalette
import com.example.navigation.LaneVisualTier

/**
 * AA6: Draws a high-contrast Android Auto lane guidance strip bitmap (`Step.Builder.setLanesImage`)
 * synchronized with [LaneGuidanceDecision].
 *
 * - Keeps all lanes in strict physical Left-to-Right order with visible dashed dividers.
 * - Highlights recommended (`ACTIVE`) lanes in bright blue with a crisp white outline and bold white arrow.
 * - Renders secondary (`VALID`) lanes in softer blue tint and neighboring (`INACTIVE`) lanes in neutral gray.
 * - Preserves unmarked/unknown slots in their physical position without fabricating a straight arrow.
 */
object CarLaneBitmapRenderer {

    fun renderLanesIcon(
        lanes: List<LaneInfo>,
        confidence: LaneConfidence = LaneConfidence.HIGH,
        decision: LaneGuidanceDecision? = null,
        highlightColor: LaneHighlightColor = LaneHighlightColor.BLUE,
        isNightMode: Boolean = true,
        wideningLabel: String? = null
    ): CarIcon? {
        val bmp = renderLanesBitmap(lanes, confidence, decision, highlightColor, isNightMode, wideningLabel) ?: return null
        return CarIcon.Builder(IconCompat.createWithBitmap(bmp)).build()
    }

    fun renderLanesBitmap(
        lanes: List<LaneInfo>,
        confidence: LaneConfidence = LaneConfidence.HIGH,
        decision: LaneGuidanceDecision? = null,
        highlightColor: LaneHighlightColor = LaneHighlightColor.BLUE,
        isNightMode: Boolean = true,
        wideningLabel: String? = null
    ): Bitmap? {
        if (lanes.isEmpty() || confidence == LaneConfidence.LOW) return null
        if (decision != null && (
                decision.shouldSkipLaneChangeInstruction ||
                    !decision.hasActionableLaneGuidance ||
                    decision.confidence == LaneConfidence.LOW
                )
        ) {
            return null
        }

        val visible = lanes.take(8)
        val effectiveLanes = visible.mapIndexed { idx, lane ->
            val slot = decision?.slots?.getOrNull(idx)
            if (slot != null) {
                lane.copy(
                    level = slot.tier,
                    isActive = slot.tier == LaneHighlightTier.ACTIVE,
                    isValid = slot.tier == LaneHighlightTier.ACTIVE || slot.tier == LaneHighlightTier.VALID,
                    isRestrictedForCars = lane.isRestrictedForCars || slot.isRestrictedForCars
                )
            } else lane
        }
        val styles = LaneTierPalette.resolveStylesForLanes(
            lanes = effectiveLanes,
            confidence = confidence,
            highlightColor = highlightColor,
            isNightMode = isNightMode
        )

        val hasWidening = !wideningLabel.isNullOrBlank()
        val labelBandH = if (hasWidening) 26 else 0
        val laneW = 54
        val laneH = 72
        val totalH = laneH + labelBandH
        val pad = 6
        val minWidth = if (hasWidening) 190 else (laneW + pad * 2)
        val width = (visible.size * laneW + pad * 2).coerceAtLeast(minWidth)
        val bmp = Bitmap.createBitmap(width, totalH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val backdropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = LaneTierPalette.asphaltArgb(isNightMode)
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), totalH.toFloat()), 12f, 12f, backdropPaint)

        if (hasWidening) {
            val wRect = RectF(6f, 4f, width - 6f, labelBandH.toFloat())
            val wBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(80, 245, 158, 11) }
            val wTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 13f
                isFakeBoldText = true
                textAlign = Paint.Align.CENTER
            }
            canvas.drawRoundRect(wRect, 6f, 6f, wBg)
            canvas.drawText(wideningLabel!!, width * 0.5f, wRect.bottom - 5f, wTextPaint)
        }

        val laneTopOffset = labelBandH.toFloat()
        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(175, 255, 255, 255)
            strokeWidth = 2f
            style = Paint.Style.STROKE
            pathEffect = DashPathEffect(floatArrayOf(6f, 5f), 0f)
        }
        val unmarkedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = LaneTierPalette.INACTIVE_ARROW_ARGB
            style = Paint.Style.FILL
        }
        val restrictedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = LaneTierPalette.RESTRICTED_BADGE_ARGB
            style = Paint.Style.STROKE
            strokeWidth = 1.8f
        }

        val lanesStartPad = (width - visible.size * laneW) * 0.5f
        visible.forEachIndexed { idx, lane ->
            val left = lanesStartPad + idx * laneW.toFloat()
            val cx = left + laneW / 2f
            if (idx > 0) {
                canvas.drawLine(left, laneTopOffset + 8f, left, laneTopOffset + laneH - 8f, dividerPaint)
            }

            val laneStyle = styles[idx]
            val slotRect = RectF(left + 4f, laneTopOffset + 6f, left + laneW - 4f, laneTopOffset + laneH - 6f)
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = laneStyle.fillArgb
                style = Paint.Style.FILL
            }
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = laneStyle.borderArgb
                style = Paint.Style.STROKE
                strokeWidth = when (laneStyle.visualTier) {
                    LaneVisualTier.STRONG -> 2.6f
                    LaneVisualTier.LIGHT -> 1.8f
                    LaneVisualTier.ASPHALT, LaneVisualTier.RESTRICTED -> 1.1f
                }
            }
            canvas.drawRoundRect(slotRect, 8f, 8f, fillPaint)
            canvas.drawRoundRect(slotRect, 8f, 8f, borderPaint)

            if (lane.isUnmarkedSlot || lane.directions.isEmpty()) {
                canvas.drawCircle(cx, laneTopOffset + laneH * 0.5f, 4f, unmarkedPaint)
            } else {
                val scale = when (laneStyle.visualTier) {
                    LaneVisualTier.STRONG -> 1.0f
                    LaneVisualTier.LIGHT -> 0.86f
                    LaneVisualTier.ASPHALT, LaneVisualTier.RESTRICTED -> 0.68f
                }
                val primaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = laneStyle.arrowArgb
                    style = Paint.Style.STROKE
                    strokeWidth = if (laneStyle.isTarget) 5.2f else 3.6f
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                val secondaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = laneStyle.secondaryArrowArgb
                    style = Paint.Style.STROKE
                    strokeWidth = 3.6f
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                val sorted = lane.directions.sortedBy { d ->
                    laneStyle.isTarget && (lane.activeDirections.isEmpty() || d in lane.activeDirections)
                }
                for (dir in sorted) {
                    val isRecDir = laneStyle.isTarget &&
                        (lane.activeDirections.isEmpty() || dir in lane.activeDirections)
                    drawArrowCentered(canvas, cx, laneTopOffset + laneH * 0.5f, laneH.toFloat(), dir, scale, if (isRecDir) primaryPaint else secondaryPaint)
                }
            }

            if (laneStyle.isRestricted) {
                val dy = laneTopOffset + laneH - 13f
                val dPath = Path().apply {
                    moveTo(cx, dy - 4.5f)
                    lineTo(cx + 4f, dy)
                    lineTo(cx, dy + 4.5f)
                    lineTo(cx - 4f, dy)
                    close()
                }
                canvas.drawPath(dPath, restrictedPaint)
            }
        }

        return bmp
    }

    private fun drawArrow(
        canvas: Canvas,
        cx: Float,
        height: Float,
        dir: LaneDirection,
        scale: Float,
        paint: Paint
    ) = drawArrowCentered(canvas, cx, height * 0.5f, height, dir, scale, paint)

    internal fun drawArrowCentered(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        boxHeight: Float,
        dir: LaneDirection,
        scale: Float,
        paint: Paint
    ) {
        val halfSpan = (boxHeight * 0.36f) * scale
        val bottomY = cy + halfSpan
        val topY = cy - halfSpan
        val midY = cy + halfSpan * 0.04f
        val armX = (boxHeight * 0.195f) * scale
        val head = (boxHeight * 0.105f) * scale
        val path = Path()

        when (dir) {
            LaneDirection.THROUGH -> {
                path.moveTo(cx, bottomY)
                path.lineTo(cx, topY)
                path.moveTo(cx - head, topY + head)
                path.lineTo(cx, topY)
                path.lineTo(cx + head, topY + head)
            }
            LaneDirection.LEFT, LaneDirection.SHARP_LEFT -> {
                val tipX = cx - armX
                val tipY = if (dir == LaneDirection.SHARP_LEFT) midY + 7f * scale else midY - 6f * scale
                path.moveTo(cx, bottomY)
                path.lineTo(cx, midY)
                path.lineTo(tipX, tipY)
                path.moveTo(tipX + head * 0.9f, tipY - head * 0.8f)
                path.lineTo(tipX, tipY)
                path.lineTo(tipX + head * 0.9f, tipY + head * 0.8f)
            }
            LaneDirection.RIGHT, LaneDirection.SHARP_RIGHT -> {
                val tipX = cx + armX
                val tipY = if (dir == LaneDirection.SHARP_RIGHT) midY + 7f * scale else midY - 6f * scale
                path.moveTo(cx, bottomY)
                path.lineTo(cx, midY)
                path.lineTo(tipX, tipY)
                path.moveTo(tipX - head * 0.9f, tipY - head * 0.8f)
                path.lineTo(tipX, tipY)
                path.lineTo(tipX - head * 0.9f, tipY + head * 0.8f)
            }
            LaneDirection.SLIGHT_LEFT, LaneDirection.MERGE_LEFT -> {
                val tipX = cx - armX * 0.85f
                val tipY = topY + 3f * scale
                path.moveTo(cx, bottomY)
                path.lineTo(cx, midY + 3f * scale)
                path.lineTo(tipX, tipY)
                path.moveTo(tipX + head * 0.2f, tipY + head)
                path.lineTo(tipX, tipY)
                path.lineTo(tipX + head, tipY + head * 0.25f)
            }
            LaneDirection.SLIGHT_RIGHT, LaneDirection.MERGE_RIGHT -> {
                val tipX = cx + armX * 0.85f
                val tipY = topY + 3f * scale
                path.moveTo(cx, bottomY)
                path.lineTo(cx, midY + 3f * scale)
                path.lineTo(tipX, tipY)
                path.moveTo(tipX - head * 0.2f, tipY + head)
                path.lineTo(tipX, tipY)
                path.lineTo(tipX - head, tipY + head * 0.25f)
            }
            LaneDirection.U_TURN_LEFT -> {
                path.moveTo(cx + 5f * scale, bottomY)
                path.lineTo(cx + 5f * scale, topY + 9f * scale)
                path.quadTo(cx + 5f * scale, topY, cx - 4f * scale, topY)
                path.quadTo(cx - 11f * scale, topY, cx - 11f * scale, topY + 11f * scale)
                path.lineTo(cx - 11f * scale, midY + 6f * scale)
                path.moveTo(cx - 16f * scale, midY)
                path.lineTo(cx - 11f * scale, midY + 6f * scale)
                path.lineTo(cx - 6f * scale, midY)
            }
            LaneDirection.U_TURN_RIGHT -> {
                path.moveTo(cx - 5f * scale, bottomY)
                path.lineTo(cx - 5f * scale, topY + 9f * scale)
                path.quadTo(cx - 5f * scale, topY, cx + 4f * scale, topY)
                path.quadTo(cx + 11f * scale, topY, cx + 11f * scale, topY + 11f * scale)
                path.lineTo(cx + 11f * scale, midY + 6f * scale)
                path.moveTo(cx + 6f * scale, midY)
                path.lineTo(cx + 11f * scale, midY + 6f * scale)
                path.lineTo(cx + 16f * scale, midY)
            }
        }
        canvas.drawPath(path, paint)
    }
}

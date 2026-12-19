package com.example.car

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import androidx.car.app.model.CarIcon
import androidx.core.graphics.drawable.IconCompat
import com.example.i18n.AppLanguage
import com.example.i18n.BilingualFormatter
import com.example.i18n.DistanceUnit
import com.example.i18n.stringsFor
import com.example.map.LaneHighlightColor
import com.example.navigation.ActiveNavigationState
import com.example.navigation.LaneConfidence
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LaneTargetSide
import com.example.navigation.LaneTierPalette
import com.example.navigation.LaneVisualTier
import com.example.navigation.TravelMode

/**
 * Pure-Kotlin snapshot describing the Android Auto Turn Focus lane panel bitmap sent via
 * `RoutingInfo.Builder.setJunctionImage(...)` whenever no highway Junction View image is shown.
 */
data class CarLanePanelSpec(
    val maneuverIndex: Int,
    val lanes: List<LaneInfo>,
    val confidence: LaneConfidence,
    val distanceText: String,
    val exitBadgeText: String?,
    val streetLabel: String?,
    val footerText: String?,
    val isLowConfidence: Boolean,
    val wideningLabel: String? = null
)

/**
 * V4: Renders the full multi-lane top panel as a crisp 500x260 px bitmap for Android Auto's
 * `RoutingInfo.setJunctionImage` during Turn Focus when no Highway Junction View is displayed.
 *
 * Uses the exact same [LaneTierPalette] tiers (`STRONG`, `LIGHT`, `ASPHALT`, `RESTRICTED` w/ HOV
 * diamond) and physical Left-to-Right lane order as the phone top panel and on-map overlay.
 */
object CarLanePanelBitmapRenderer {

    const val PANEL_WIDTH_PX = 500
    const val PANEL_HEIGHT_PX = 260
    const val CITY_LANE_PANEL_DISTANCE_METERS = 400.0
    const val HIGHWAY_LANE_PANEL_DISTANCE_METERS = 2000.0

    fun shouldShowTurnFocusLanePanel(
        nav: ActiveNavigationState,
        junctionPreviewEnabled: Boolean = true
    ): Boolean = shouldShowLanePanel(nav, junctionPreviewEnabled)

    fun shouldShowLanePanel(
        nav: ActiveNavigationState,
        junctionPreviewEnabled: Boolean = true
    ): Boolean {
        if (!junctionPreviewEnabled) return false
        if (!nav.isNavigating || nav.hasArrived || nav.isRerouting) return false
        if (nav.effectiveTravelMode != TravelMode.DRIVE) return false
        val maneuver = nav.displayedManeuver ?: return false
        if (maneuver.lanes.size < 2) return false
        val decision = nav.laneDecision?.takeIf { it.maneuverIndex == maneuver.index }
            ?: LaneGuidanceDecision.evaluate(maneuver)
        if (decision.shouldSkipLaneChangeInstruction || decision.slots.size < 2) return false
        if (nav.turnFocusActive) return true

        val effectiveConfidence = if (nav.laneConfidence == LaneConfidence.LOW ||
            decision.confidence == LaneConfidence.LOW ||
            !decision.hasActionableLaneGuidance
        ) LaneConfidence.LOW else decision.confidence
        if (effectiveConfidence != LaneConfidence.HIGH && effectiveConfidence != LaneConfidence.MEDIUM) {
            return false
        }
        val hasLaneDistinction = decision.slots.any { it.tier == LaneHighlightTier.INACTIVE } ||
            maneuver.lanes.any { !it.isValid && !it.isActive && !it.isRecommended } ||
            (decision.preferredIndices.isNotEmpty() && decision.otherValidIndices.isNotEmpty())
        if (!hasLaneDistinction) return false
        val maxDist = if (maneuver.isHighwayExitOrSplit || maneuver.isHighwayRoad) {
            HIGHWAY_LANE_PANEL_DISTANCE_METERS
        } else {
            CITY_LANE_PANEL_DISTANCE_METERS
        }
        val dist = nav.displayedManeuverDistanceMeters
        return dist >= 0.0 && dist <= maxDist
    }

    fun buildPanelSpec(
        nav: ActiveNavigationState,
        unit: DistanceUnit,
        language: AppLanguage,
        junctionPreviewEnabled: Boolean = true
    ): CarLanePanelSpec? {
        if (!shouldShowLanePanel(nav, junctionPreviewEnabled)) return null
        val maneuver = nav.displayedManeuver ?: return null
        val decision = nav.laneDecision?.takeIf { it.maneuverIndex == maneuver.index }
            ?: LaneGuidanceDecision.evaluate(maneuver)
        val effectiveConfidence = if (nav.laneConfidence == LaneConfidence.LOW ||
            decision.confidence == LaneConfidence.LOW ||
            !decision.hasActionableLaneGuidance
        ) {
            LaneConfidence.LOW
        } else {
            decision.confidence
        }
        val isLow = effectiveConfidence == LaneConfidence.LOW
        val visibleLanes = maneuver.lanes.take(8).mapIndexed { idx, lane ->
            val slot = decision.slots.getOrNull(idx)
            if (slot != null) {
                lane.copy(
                    level = slot.tier,
                    isActive = slot.tier == LaneHighlightTier.ACTIVE,
                    isValid = slot.tier == LaneHighlightTier.ACTIVE || slot.tier == LaneHighlightTier.VALID,
                    isRestrictedForCars = lane.isRestrictedForCars || slot.isRestrictedForCars
                )
            } else lane
        }
        val strings = stringsFor(language)
        val distText = BilingualFormatter.formatDistance(nav.displayedManeuverDistanceMeters, unit, language)
        val signpost = if (nav.isCurrentExitSuppressed) null else com.example.navigation.ExitSignpostSafety.userVisibleSignpost(maneuver)
        val exitBadge = signpost?.primaryExitNumber?.takeIf { it.isNotBlank() }?.let { "${strings.exitLabel} $it" }
        val street = signpost?.primaryDestinations?.takeIf { it.isNotBlank() }
            ?: maneuver.streetNames.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: com.example.navigation.ExitSignpostSafety.safeFallbackInstructionEn(maneuver).takeIf { it.isNotBlank() }
        val footer = if (isLow) {
            val side = nav.laneSideHint ?: decision.suggestedSide ?: LaneTargetSide.MIDDLE
            when (side) {
                LaneTargetSide.LEFT -> strings.laneHintUseLeftLanes
                LaneTargetSide.RIGHT -> strings.laneHintUseRightLanes
                LaneTargetSide.MIDDLE -> strings.laneHintUseMiddleLanes
            }
        } else {
            decision.positionText(language)
        }
        val wideningLabel = com.example.navigation.LaneWideningVoiceHelper.formatWideningPanelLabel(
            profile = nav.route?.laneSectionProfilesByManeuverIndex?.get(maneuver.index),
            distanceToManeuverMeters = nav.displayedManeuverDistanceMeters,
            unit = unit,
            language = language
        )
        return CarLanePanelSpec(
            maneuverIndex = maneuver.index,
            lanes = visibleLanes,
            confidence = effectiveConfidence,
            distanceText = distText,
            exitBadgeText = exitBadge,
            streetLabel = street,
            footerText = footer,
            isLowConfidence = isLow,
            wideningLabel = wideningLabel
        )
    }

    fun renderPanelIcon(
        spec: CarLanePanelSpec,
        highlightColor: LaneHighlightColor = LaneHighlightColor.BLUE,
        isNightMode: Boolean = true
    ): CarIcon? {
        val bmp = renderPanelBitmap(spec, highlightColor, isNightMode) ?: return null
        return CarIcon.Builder(IconCompat.createWithBitmap(bmp)).build()
    }

    fun renderPanelBitmap(
        spec: CarLanePanelSpec,
        highlightColor: LaneHighlightColor = LaneHighlightColor.BLUE,
        isNightMode: Boolean = true,
        widthPx: Int = PANEL_WIDTH_PX,
        heightPx: Int = PANEL_HEIGHT_PX
    ): Bitmap? {
        if (spec.lanes.size < 2) return null
        val bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val w = widthPx.toFloat()
        val h = heightPx.toFloat()

        // Road-asphalt backdrop + subtle frame border
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = LaneTierPalette.asphaltArgb(isNightMode)
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(RectF(0f, 0f, w, h), 18f, 18f, bgPaint)
        val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(if (isNightMode) 80 else 115, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
        }
        canvas.drawRoundRect(RectF(1.5f, 1.5f, w - 1.5f, h - 1.5f), 17f, 17f, framePaint)

        // Header row: distance pill + optional exit badge + road/street label
        var headerX = 16f
        val headerTop = 12f
        val headerH = 34f
        val pillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(44, 255, 255, 255) }
        val headerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 20f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        if (spec.distanceText.isNotBlank()) {
            val tw = headerTextPaint.measureText(spec.distanceText)
            val pillRect = RectF(headerX, headerTop, headerX + tw + 22f, headerTop + headerH)
            canvas.drawRoundRect(pillRect, 10f, 10f, pillBg)
            canvas.drawText(spec.distanceText, headerX + 11f, headerTop + 24f, headerTextPaint)
            headerX = pillRect.right + 10f
        }
        if (!spec.exitBadgeText.isNullOrBlank()) {
            val exitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#0F172A")
                textSize = 18f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            val exitBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFD54F") }
            val tw = exitPaint.measureText(spec.exitBadgeText)
            val rect = RectF(headerX, headerTop + 2f, headerX + tw + 18f, headerTop + headerH - 2f)
            canvas.drawRoundRect(rect, 8f, 8f, exitBg)
            canvas.drawText(spec.exitBadgeText, headerX + 9f, headerTop + 23f, exitPaint)
            headerX = rect.right + 10f
        }
        if (!spec.streetLabel.isNullOrBlank()) {
            val avail = (w - headerX - 16f).coerceAtLeast(40f)
            val label = ellipsizeText(spec.streetLabel, headerTextPaint, avail)
            canvas.drawText(label, headerX, headerTop + 24f, headerTextPaint)
        }

        val hasWideningBanner = !spec.wideningLabel.isNullOrBlank()
        if (hasWideningBanner) {
            val wRect = RectF(16f, 52f, w - 16f, 80f)
            val wBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(72, 245, 158, 11) }
            val wBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(190, 251, 191, 36)
                style = Paint.Style.STROKE
                strokeWidth = 1.6f
            }
            val wTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 18f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            canvas.drawRoundRect(wRect, 8f, 8f, wBg)
            canvas.drawRoundRect(wRect, 8f, 8f, wBorder)
            canvas.drawText(ellipsizeText(spec.wideningLabel!!, wTextPaint, wRect.width() - 16f), w * 0.5f, wRect.bottom - 7f, wTextPaint)
        }

        // Lane boxes row (strict physical Left-to-Right order)
        val styles = LaneTierPalette.resolveStylesForLanes(
            lanes = spec.lanes,
            confidence = spec.confidence,
            highlightColor = highlightColor,
            isNightMode = isNightMode
        )
        val laneCount = spec.lanes.size
        val laneAreaTop = if (hasWideningBanner) 88f else 58f
        val laneAreaBottom = if (spec.footerText.isNullOrBlank()) h - 18f else h - 54f
        val laneH = laneAreaBottom - laneAreaTop
        val sidePad = 16f
        val dividerGap = if (laneCount >= 6) 6f else 10f
        val slotW = ((w - sidePad * 2f - dividerGap * (laneCount - 1)) / laneCount).coerceAtLeast(36f)
        val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 255, 255, 255)
            strokeWidth = 2.6f
            style = Paint.Style.STROKE
            pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
        }
        val unmarkedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = LaneTierPalette.INACTIVE_ARROW_ARGB
            style = Paint.Style.FILL
        }
        val restrictedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = LaneTierPalette.RESTRICTED_BADGE_ARGB
            style = Paint.Style.STROKE
            strokeWidth = 2.4f
        }

        spec.lanes.forEachIndexed { idx, lane ->
            val left = sidePad + idx * (slotW + dividerGap)
            val cx = left + slotW * 0.5f
            if (idx > 0) {
                val divX = left - dividerGap * 0.5f
                canvas.drawLine(divX, laneAreaTop + 6f, divX, laneAreaBottom - 6f, dividerPaint)
            }
            val laneStyle = styles[idx]
            val slotRect = RectF(left, laneAreaTop, left + slotW, laneAreaBottom)
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = laneStyle.fillArgb
                style = Paint.Style.FILL
            }
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = laneStyle.borderArgb
                style = Paint.Style.STROKE
                strokeWidth = when (laneStyle.visualTier) {
                    LaneVisualTier.STRONG -> 3.6f
                    LaneVisualTier.LIGHT -> 2.4f
                    LaneVisualTier.ASPHALT, LaneVisualTier.RESTRICTED -> 1.4f
                }
            }
            canvas.drawRoundRect(slotRect, 12f, 12f, fillPaint)
            canvas.drawRoundRect(slotRect, 12f, 12f, borderPaint)

            val arrowCenterY = laneAreaTop + laneH * 0.50f
            val arrowBoxH = laneH * 0.94f
            if (lane.isUnmarkedSlot || lane.directions.isEmpty()) {
                canvas.drawCircle(cx, arrowCenterY, 6f, unmarkedPaint)
            } else {
                val scale = when (laneStyle.visualTier) {
                    LaneVisualTier.STRONG -> 1.0f
                    LaneVisualTier.LIGHT -> 0.92f
                    LaneVisualTier.ASPHALT, LaneVisualTier.RESTRICTED -> 0.80f
                }
                val primaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = laneStyle.arrowArgb
                    style = Paint.Style.STROKE
                    strokeWidth = if (laneStyle.isTarget) 9.0f else 6.0f
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                val secondaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = laneStyle.secondaryArrowArgb
                    style = Paint.Style.STROKE
                    strokeWidth = 5.6f
                    strokeCap = Paint.Cap.ROUND
                    strokeJoin = Paint.Join.ROUND
                }
                val sorted = lane.directions.sortedBy { d ->
                    laneStyle.isTarget && (lane.activeDirections.isEmpty() || d in lane.activeDirections)
                }
                for (dir in sorted) {
                    val isRec = laneStyle.isTarget && (lane.activeDirections.isEmpty() || dir in lane.activeDirections)
                    CarLaneBitmapRenderer.drawArrowCentered(
                        canvas = canvas,
                        cx = cx,
                        cy = arrowCenterY,
                        boxHeight = arrowBoxH,
                        dir = dir,
                        scale = scale,
                        paint = if (isRec) primaryPaint else secondaryPaint,
                        maxHalfWidth = slotW * 0.36f
                    )
                }
            }

            if (laneStyle.isRestricted) {
                val dy = laneAreaBottom - 16f
                val dPath = Path().apply {
                    moveTo(cx, dy - 7f)
                    lineTo(cx + 6.5f, dy)
                    lineTo(cx, dy + 7f)
                    lineTo(cx - 6.5f, dy)
                    close()
                }
                canvas.drawPath(dPath, restrictedPaint)
            }
        }

        // Footer bar: position text or LOW-confidence side hint
        if (!spec.footerText.isNullOrBlank()) {
            val footerRect = RectF(16f, h - 44f, w - 16f, h - 10f)
            val tierColors = LaneTierPalette.colorsFor(highlightColor)
            val footerBgColor = if (spec.isLowConfidence) {
                Color.argb(38, 255, 255, 255)
            } else {
                LaneTierPalette.argbWithAlpha(tierColors.strongRgb, 0.30f)
            }
            val footerBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = footerBgColor }
            canvas.drawRoundRect(footerRect, 10f, 10f, footerBgPaint)

            val footerTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 20f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            val clipped = ellipsizeText(spec.footerText, footerTextPaint, footerRect.width() - 20f)
            canvas.drawText(clipped, w * 0.5f, footerRect.bottom - 9f, footerTextPaint)
        }

        return bmp
    }

    private fun ellipsizeText(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "…") > maxWidth) {
            end--
        }
        return text.substring(0, end).trimEnd() + "…"
    }
}

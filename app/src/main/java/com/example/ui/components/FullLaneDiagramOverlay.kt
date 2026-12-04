package com.example.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.i18n.AppLanguage
import com.example.i18n.LocalAppLanguage
import com.example.i18n.LocalAppStrings
import com.example.i18n.stringsFor
import com.example.map.LaneHighlightColor
import com.example.navigation.LaneConfidence
import com.example.navigation.LaneDemoScenarios
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LanePanelVisibilityPolicy
import com.example.navigation.LaneSlotDecision
import com.example.navigation.LaneTargetSide
import com.example.navigation.LaneTierPalette
import com.example.navigation.LaneVisualTier
import com.example.navigation.RouteManeuver
import com.example.ui.components.LaneArrowCanvasDrawer.drawDashedLaneDivider
import com.example.ui.components.LaneArrowCanvasDrawer.drawLaneSlotArrows
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.RahYabTheme

/**
 * V3: Large, high-contrast top lane-guidance panel driven by [LaneGuidanceDecision].
 *
 * Guarantees:
 * - Shows ALL known lanes traveling in the driver's direction side-by-side in strict physical
 *   Left-to-Right order (`LayoutDirection.Ltr`) in both English and Persian RTL modes.
 * - Uses shared [LaneTierPalette] tiers (`STRONG`, `LIGHT`, `ASPHALT`, `RESTRICTED` with `◆ HOV`).
 * - In [LaneConfidence.LOW], still displays ALL lanes and arrows with ZERO blue fill plus
 *   the side-hint text ("Use the right lanes" / "از خطوط سمت راست بروید", or left/middle).
 * - Shows distance countdown and street name or exit number; scales up (~26% portrait height,
 *   ~38% landscape width) and smoothly compacts when paired with Highway Junction View.
 */
@Composable
fun FullLaneDiagramOverlay(
    decision: LaneGuidanceDecision,
    isNightMode: Boolean,
    modifier: Modifier = Modifier,
    highlightColor: LaneHighlightColor = LaneHighlightColor.BLUE,
    compact: Boolean = false,
    pulseTriggerKey: Int = 0,
    laneChangeCuePulseKey: Long = 0L,
    maneuverLabel: String? = null,
    distanceText: String? = null,
    exitNumber: String? = null,
    streetLabel: String? = null,
    wideningLabel: String? = null
) {
    if (decision.slots.isEmpty() || decision.shouldSkipLaneChangeInstruction) return

    val language = LocalAppLanguage.current
    val strings = LocalAppStrings.current
    val isLowConfidence = decision.confidence == LaneConfidence.LOW || !decision.hasActionableLaneGuidance

    if (decision.slots.size < 2) {
        if (isLowConfidence) {
            LaneSideHintBanner(
                side = decision.suggestedSide ?: LaneTargetSide.MIDDLE,
                isNightMode = isNightMode,
                modifier = modifier
            )
        }
        return
    }

    val pulseScale = remember { Animatable(1f) }
    val cueDimFactor = remember { Animatable(0f) }

    LaunchedEffect(pulseTriggerKey) {
        if (pulseTriggerKey > 0) {
            pulseScale.snapTo(1f)
            pulseScale.animateTo(1.06f, animationSpec = tween(220, easing = FastOutSlowInEasing))
            pulseScale.animateTo(1f, animationSpec = tween(320, easing = FastOutSlowInEasing))
        }
    }

    LaunchedEffect(laneChangeCuePulseKey) {
        if (laneChangeCuePulseKey > 0L) {
            cueDimFactor.snapTo(1f)
            repeat(4) {
                pulseScale.animateTo(1.06f, animationSpec = tween(160, easing = FastOutSlowInEasing))
                pulseScale.animateTo(1f, animationSpec = tween(160, easing = FastOutSlowInEasing))
            }
            cueDimFactor.animateTo(0f, animationSpec = tween(240))
        }
    }

    val effectiveConfidence = if (isLowConfidence) LaneConfidence.LOW else decision.confidence
    val tierColors = LaneTierPalette.colorsFor(highlightColor)
    val accentBase = Color(LaneTierPalette.argbWithAlpha(tierColors.strongRgb, 1f))
    val roadBg = Color(LaneTierPalette.asphaltArgb(isNightMode))
    val roadBorder = if (isNightMode) Color.White.copy(alpha = 0.28f) else Color.White.copy(alpha = 0.42f)
    val dividerColor = if (isNightMode) Color.White.copy(alpha = 0.62f) else Color.White.copy(alpha = 0.78f)
    val slotStyles = remember(decision.slots, effectiveConfidence, highlightColor, isNightMode) {
        LaneTierPalette.resolveStylesForSlots(
            slots = decision.slots,
            confidence = effectiveConfidence,
            highlightColor = highlightColor,
            isNightMode = isNightMode
        )
    }
    val activeBorder = Color(LaneTierPalette.STRONG_BORDER_ARGB)
    val positionLabel = if (isLowConfidence) null else decision.positionText(language)
    val sideHintText = if (isLowConfidence) {
        formatLaneSideHint(decision.suggestedSide ?: LaneTargetSide.MIDDLE, strings)
    } else null
    val headerLabel = streetLabel?.takeIf { it.isNotBlank() } ?: maneuverLabel?.takeIf { it.isNotBlank() }

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val sizing = LanePanelVisibilityPolicy.computeSizing(
            availableWidthDp = maxWidth.value,
            laneCount = decision.slots.size,
            compact = compact
        )
        val panelWidthMod = if (sizing.maxPanelWidthDp != null) {
            Modifier.widthIn(max = sizing.maxPanelWidthDp.dp).fillMaxWidth()
        } else {
            Modifier.fillMaxWidth()
        }

        Surface(
            shape = RoundedCornerShape(18.dp),
            color = roadBg,
            border = BorderStroke(1.5.dp, roadBorder),
            shadowElevation = 8.dp,
            modifier = panelWidthMod
                .testTag("lane_guidance_strip")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("full_lane_diagram_overlay")
                    .padding(horizontal = 8.dp, vertical = if (compact) 6.dp else 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (!distanceText.isNullOrBlank() || !exitNumber.isNullOrBlank() || !headerLabel.isNullOrBlank()) {
                    LanePanelHeaderRow(
                        distanceText = distanceText,
                        exitNumber = exitNumber,
                        headerLabel = headerLabel,
                        compact = compact,
                        language = language
                    )
                    Spacer(modifier = Modifier.height(if (compact) 4.dp else 8.dp))
                }
                if (!wideningLabel.isNullOrBlank()) {
                    LanePanelFooterPill(
                        text = wideningLabel,
                        containerColor = Color(0xFFF59E0B).copy(alpha = if (isNightMode) 0.24f else 0.30f),
                        borderColor = Color(0xFFFBBF24).copy(alpha = 0.75f),
                        compact = compact,
                        textTag = "lane_panel_widening_label"
                    )
                    Spacer(modifier = Modifier.height(if (compact) 4.dp else 6.dp))
                }

                // CRITICAL: Always render lanes in physical Left-to-Right windshield order,
                // never mirrored even when LocalLayoutDirection is RTL in Persian.
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    BoxWithConstraints(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center
                    ) {
                        val slots = decision.slots
                        val laneCount = slots.size
                        val dividerWidth: Dp = when {
                            laneCount >= 8 -> 2.dp
                            laneCount >= 6 -> 4.dp
                            else -> 6.dp
                        }
                        val totalDividersWidth = dividerWidth * (laneCount - 1).coerceAtLeast(0)
                        val availablePerLane = (maxWidth - totalDividersWidth) / laneCount
                        val useEvenFit = availablePerLane < 56.dp || laneCount >= 6
                        val slotWidth: Dp = if (useEvenFit) availablePerLane else minOf(84.dp, availablePerLane)
                        val baseHeight: Dp = sizing.laneHeightDp.dp

                        Row(
                            modifier = if (useEvenFit) Modifier.fillMaxWidth() else Modifier,
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            slots.forEachIndexed { index, slot ->
                                if (index > 0) {
                                    Canvas(
                                        modifier = Modifier
                                            .width(dividerWidth)
                                            .height(baseHeight)
                                            .testTag("full_lane_divider_$index")
                                    ) {
                                        drawDashedLaneDivider(dividerColor)
                                    }
                                }

                                val slotStyle = slotStyles[index]
                                val vTier = slotStyle.visualTier
                                val isStrong = vTier == LaneVisualTier.STRONG
                                val isHighlighted = slotStyle.isTarget
                                val arrowHeightFraction = when (vTier) {
                                    LaneVisualTier.STRONG -> ACTIVE_ARROW_HEIGHT_FRACTION
                                    LaneVisualTier.LIGHT -> VALID_ARROW_HEIGHT_FRACTION
                                    LaneVisualTier.ASPHALT, LaneVisualTier.RESTRICTED -> INACTIVE_ARROW_HEIGHT_FRACTION
                                }
                                val slotAlpha = if (!isHighlighted && cueDimFactor.value > 0.05f) {
                                    1f - 0.42f * cueDimFactor.value
                                } else 1f
                                val slotScale = if (isStrong) pulseScale.value else 1f
                                val slotShape = RoundedCornerShape(if (laneCount >= 7) 7.dp else 12.dp)
                                val slotBorderWidth = when (vTier) {
                                    LaneVisualTier.STRONG -> 3.dp
                                    LaneVisualTier.LIGHT -> 2.dp
                                    LaneVisualTier.ASPHALT, LaneVisualTier.RESTRICTED -> 1.dp
                                }
                                val slotDesc = buildLaneSlotContentDescription(index, laneCount, slot)
                                val widthMod = if (useEvenFit) Modifier.weight(1f) else Modifier.width(slotWidth)

                                Box(
                                    modifier = widthMod
                                        .height(baseHeight)
                                        .graphicsLayer {
                                            scaleX = slotScale
                                            scaleY = slotScale
                                            alpha = slotAlpha
                                        }
                                        .clip(slotShape)
                                        .background(Color(slotStyle.fillArgb))
                                        .border(slotBorderWidth, Color(slotStyle.borderArgb), slotShape)
                                        .testTag("lane_box_$index")
                                        .semantics { contentDescription = slotDesc },
                                    contentAlignment = Alignment.Center
                                ) {
                                    val arrowBoxHeight = baseHeight * arrowHeightFraction
                                    Canvas(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(arrowBoxHeight)
                                            .padding(horizontal = if (laneCount >= 7) 2.dp else 5.dp)
                                            .testTag("full_lane_arrow_$index")
                                    ) {
                                        drawLaneSlotArrows(
                                            slot = slot,
                                            primaryColor = Color(slotStyle.arrowArgb),
                                            dimmedColor = Color(slotStyle.secondaryArrowArgb),
                                            heightFraction = 1.0f
                                        )
                                    }
                                    if (slotStyle.isRestricted && slotWidth >= 34.dp) {
                                        Text(
                                            text = if (slotWidth >= 48.dp) "◆ HOV" else "◆",
                                            color = Color(LaneTierPalette.RESTRICTED_BADGE_ARGB),
                                            fontSize = if (compact) 8.sp else 9.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            modifier = Modifier
                                                .align(Alignment.BottomCenter)
                                                .padding(bottom = 2.dp)
                                                .testTag("lane_restricted_badge_$index")
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (!sideHintText.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(if (compact) 5.dp else 8.dp))
                    LanePanelFooterPill(
                        text = sideHintText,
                        containerColor = Color.White.copy(alpha = 0.12f),
                        borderColor = Color.White.copy(alpha = 0.34f),
                        compact = compact,
                        textTag = "full_lane_side_hint_text",
                        containerTag = "lane_side_hint_banner"
                    )
                } else if (!positionLabel.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(if (compact) 5.dp else 8.dp))
                    LanePanelFooterPill(
                        text = positionLabel,
                        containerColor = accentBase.copy(alpha = if (isNightMode) 0.24f else 0.28f),
                        borderColor = activeBorder.copy(alpha = 0.55f),
                        compact = compact,
                        textTag = "full_lane_position_text"
                    )
                }
            }
        }
    }
}

@Composable
fun FullLaneDiagramOverlay(
    maneuver: RouteManeuver,
    isNightMode: Boolean,
    modifier: Modifier = Modifier,
    highlightColor: LaneHighlightColor = LaneHighlightColor.BLUE,
    compact: Boolean = false,
    pulseTriggerKey: Int = 0,
    laneChangeCuePulseKey: Long = 0L,
    maneuverLabel: String? = null,
    distanceText: String? = null,
    exitNumber: String? = null,
    streetLabel: String? = null,
    wideningLabel: String? = null
) {
    val decision = remember(maneuver) { LaneGuidanceDecision.evaluate(maneuver) }
    FullLaneDiagramOverlay(
        decision = decision,
        isNightMode = isNightMode,
        modifier = modifier,
        highlightColor = highlightColor,
        compact = compact,
        pulseTriggerKey = pulseTriggerKey,
        laneChangeCuePulseKey = laneChangeCuePulseKey,
        maneuverLabel = maneuverLabel,
        distanceText = distanceText,
        exitNumber = exitNumber,
        streetLabel = streetLabel,
        wideningLabel = wideningLabel
    )
}

internal const val ACTIVE_ARROW_HEIGHT_FRACTION = 0.87f
internal const val VALID_ARROW_HEIGHT_FRACTION = 0.70f
internal const val INACTIVE_ARROW_HEIGHT_FRACTION = 0.58f

@Preview(showBackground = true, backgroundColor = 0xFF0F172A, widthDp = 360)
@Composable
private fun FullLaneDiagramFourLanePreview() {
    val demoManeuver = remember { LaneDemoScenarios.buildFourLaneSecondFromRightRoute().maneuvers[1] }
    RahYabTheme(darkTheme = true) {
        CompositionLocalProvider(
            LocalAppLanguage provides AppLanguage.ENGLISH,
            LocalAppStrings provides stringsFor(AppLanguage.ENGLISH)
        ) {
            FullLaneDiagramOverlay(
                maneuver = demoManeuver,
                isNightMode = true,
                distanceText = "0.3 mi",
                exitNumber = "194B",
                streetLabel = "I-105 West",
                modifier = Modifier.padding(12.dp)
            )
        }
    }
}

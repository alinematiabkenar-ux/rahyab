package com.example.navigation

import com.example.i18n.AppLanguage
import com.example.i18n.stringsFor
import com.example.map.LaneHighlightColor

/**
 * V5: Resolves the optional short spoken lane cue played after Turn Focus beeps.
 *
 * Rules:
 * - Only emits a phrase when "Short phrase after beeps" (`shortPhraseEnabled`) is ON.
 * - When `confidence == LOW` (or guidance is non-actionable), keeps the side-hint phrase
 *   (e.g., "Use the right lanes." / "از خطوط سمت راست بروید.") or maneuver fallback, and NEVER
 *   says "blue lane(s)".
 * - When blue highlight lanes are visibly shown on the active phone display:
 *     - > 1 highlighted blue lane (`STRONG` + `LIGHT` or multiple `STRONG`):
 *       "Get in the blue lanes." (EN) / "به خطوط آبی بروید." (FA).
 *     - 1 highlighted blue lane:
 *       "Get in the blue lane." (EN) / "به خط آبی بروید." (FA).
 * - On Android Auto (host color controlled), screen off, or non-blue highlight color, falls back
 *   to self-contained physical lane position guidance via [LaneGuidanceDecision.resolveVoiceCue].
 */
object LaneVoicePhraseResolver {

    const val BLUE_LANE_SINGULAR_EN = "Get in the blue lane."
    const val BLUE_LANES_PLURAL_EN = "Get in the blue lanes."
    const val BLUE_LANE_SINGULAR_FA = "به خط آبی بروید."
    const val BLUE_LANES_PLURAL_FA = "به خطوط آبی بروید."

    fun formatBlueLanePhrase(highlightedBlueCount: Int, language: AppLanguage): String =
        if (highlightedBlueCount > 1) {
            if (language == AppLanguage.PERSIAN) BLUE_LANES_PLURAL_FA else BLUE_LANES_PLURAL_EN
        } else {
            if (language == AppLanguage.PERSIAN) BLUE_LANE_SINGULAR_FA else BLUE_LANE_SINGULAR_EN
        }

    fun formatLowConfidenceSideHintPhrase(
        side: LaneTargetSide?,
        language: AppLanguage
    ): String? {
        if (side == null) return null
        val strings = stringsFor(language)
        val raw = when (side) {
            LaneTargetSide.LEFT -> strings.laneHintUseLeftLanes
            LaneTargetSide.RIGHT -> strings.laneHintUseRightLanes
            LaneTargetSide.MIDDLE -> strings.laneHintUseMiddleLanes
        }
        return if (raw.endsWith(".")) raw else "$raw."
    }

    fun resolveTurnFocusShortPhrase(
        decision: LaneGuidanceDecision,
        surface: LaneDisplaySurface,
        isDiagramVisibleOnActiveDisplay: Boolean,
        highlightColor: LaneHighlightColor,
        isCarHostColorControlled: Boolean,
        shortPhraseEnabled: Boolean,
        language: AppLanguage
    ): String? {
        if (!shortPhraseEnabled) return null
        if (decision.shouldSkipLaneChangeInstruction) return null

        if (!decision.hasActionableLaneGuidance || decision.confidence == LaneConfidence.LOW) {
            return formatLowConfidenceSideHintPhrase(decision.suggestedSide, language)
                ?: decision.fallbackManeuverCue(language)
        }

        val blueCount = LaneTierPalette.countHighlightedSlots(decision.slots, decision.confidence)
        val canReferenceBlueTarget = surface == LaneDisplaySurface.PHONE_SCREEN &&
            isDiagramVisibleOnActiveDisplay &&
            highlightColor == LaneHighlightColor.BLUE &&
            !isCarHostColorControlled

        if (canReferenceBlueTarget && blueCount >= 1) {
            return formatBlueLanePhrase(blueCount, language)
        }

        return decision.resolveVoiceCue(
            surface = surface,
            isDiagramVisibleOnActiveDisplay = isDiagramVisibleOnActiveDisplay,
            highlightColor = highlightColor,
            isCarHostColorControlled = isCarHostColorControlled,
            language = language
        )
    }
}

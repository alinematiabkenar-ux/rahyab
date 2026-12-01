package com.example.navigation

/**
 * V3: Pure-Kotlin visibility & sizing policy for the dedicated top lane panel
 * ([com.example.ui.components.FullLaneDiagramOverlay] inside [com.example.ui.components.TurnByTurnTopHud]).
 *
 * Rules:
 * - Visible for the entire Turn Focus window (3 beeps until ~30 m after maneuver / release)
 *   for every maneuver with >= 2 lanes (both city turns and highway exits), INCLUDING LOW confidence.
 * - Also visible when the lane strip setting is enabled and a maneuver with >= 2 lanes is within 600 m.
 * - Hidden when rerouting, outside DRIVE mode, < 2 lanes, or when all lanes are equally suitable
 *   for a non-turn continuation ([LaneGuidanceDecision.shouldSkipLaneChangeInstruction]).
 * - In LOW confidence, the panel still shows ALL lanes + arrows with ZERO blue fill and displays
 *   the side-hint text ("Use the right lanes" / "از خطوط سمت راست بروید", or left/middle).
 */
data class LanePanelVisibilityResult(
    val visible: Boolean,
    val showBlueFill: Boolean,
    val showSideHint: Boolean,
    val sideHint: LaneTargetSide?
)

data class LanePanelSizingMetrics(
    val laneHeightDp: Float,
    val isLandscapeConstrained: Boolean,
    val maxPanelWidthDp: Float?
)

object LanePanelVisibilityPolicy {

    const val LANE_STRIP_ONLY_WINDOW_METERS = 600.0
    const val POST_MANEUVER_HOLD_METERS = 30.0
    const val LANDSCAPE_WIDTH_THRESHOLD_DP = 560f
    const val LANDSCAPE_WIDTH_FRACTION = 0.38f
    const val LANDSCAPE_MIN_PANEL_WIDTH_DP = 320f

    fun evaluate(
        isRerouting: Boolean,
        isDriveMode: Boolean,
        decision: LaneGuidanceDecision?,
        turnFocusActive: Boolean,
        showLaneStrip: Boolean,
        laneStripSettingEnabled: Boolean = true,
        distanceToManeuverMeters: Double = Double.POSITIVE_INFINITY,
        distancePastManeuverMeters: Double = 0.0
    ): LanePanelVisibilityResult {
        if (isRerouting || !isDriveMode || decision == null) {
            return LanePanelVisibilityResult(false, showBlueFill = false, showSideHint = false, sideHint = null)
        }
        if (decision.slots.size < 2 || decision.shouldSkipLaneChangeInstruction) {
            return LanePanelVisibilityResult(false, showBlueFill = false, showSideHint = false, sideHint = null)
        }
        val withinLaneStripOnlyWindow = laneStripSettingEnabled &&
            distanceToManeuverMeters <= LANE_STRIP_ONLY_WINDOW_METERS &&
            distancePastManeuverMeters <= POST_MANEUVER_HOLD_METERS
        val inActiveWindow = turnFocusActive || showLaneStrip || withinLaneStripOnlyWindow
        if (!inActiveWindow) {
            return LanePanelVisibilityResult(false, showBlueFill = false, showSideHint = false, sideHint = null)
        }
        val isLowConfidence = decision.confidence == LaneConfidence.LOW || !decision.hasActionableLaneGuidance
        return LanePanelVisibilityResult(
            visible = true,
            showBlueFill = !isLowConfidence,
            showSideHint = isLowConfidence,
            sideHint = if (isLowConfidence) (decision.suggestedSide ?: LaneTargetSide.MIDDLE) else null
        )
    }

    /**
     * Computes responsive height/width metrics:
     * - Portrait (normal): tall glanceable lane boxes (~26% portrait screen height including header & footer).
     * - Landscape (`availableWidthDp >= 560`): caps width to ~38% of screen width (min 320 dp for 6-8 lanes).
     * - Compact (with Junction View): slimmer 60 dp lane boxes so both cards fit cleanly.
     */
    fun computeSizing(
        availableWidthDp: Float,
        laneCount: Int,
        compact: Boolean
    ): LanePanelSizingMetrics {
        val laneHeight = when {
            compact -> 60f
            laneCount >= 8 -> 76f
            laneCount >= 6 -> 92f
            else -> 114f
        }
        val isLandscape = availableWidthDp >= LANDSCAPE_WIDTH_THRESHOLD_DP
        val maxWidth = if (isLandscape) {
            maxOf(LANDSCAPE_MIN_PANEL_WIDTH_DP, availableWidthDp * LANDSCAPE_WIDTH_FRACTION)
        } else {
            null
        }
        return LanePanelSizingMetrics(
            laneHeightDp = laneHeight,
            isLandscapeConstrained = isLandscape,
            maxPanelWidthDp = maxWidth
        )
    }

    /** Helper for keeping `showLaneStrip` true during Turn Focus even on LOW confidence maneuvers. */
    fun shouldForceLaneStripDuringFocus(
        turnFocusActive: Boolean,
        maneuver: RouteManeuver?,
        decision: LaneGuidanceDecision?
    ): Boolean {
        if (!turnFocusActive) return false
        val laneCount = decision?.slots?.size ?: maneuver?.lanes?.size ?: 0
        if (laneCount < 2) return false
        return decision?.shouldSkipLaneChangeInstruction != true
    }
}

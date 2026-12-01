package com.example.navigation

import com.example.map.LaneHighlightColor

/**
 * V1: Single shared visual tier palette for lane guidance across the on-map lane overlay,
 * top lane panel, small lane banner, highway junction view, and Android Auto lane strip.
 *
 * Pure Kotlin (no Compose or Android graphics imports) so all UI surfaces and JVM tests
 * resolve identical colors, opacities, and restricted-lane behavior.
 */
enum class LaneVisualTier {
    /** Best lane (ACTIVE), or VALID when no lane in the maneuver is ACTIVE. */
    STRONG,
    /** Allowed secondary lane (VALID) when at least one ACTIVE lane exists. */
    LIGHT,
    /** Non-target lane (INACTIVE) or any non-restricted lane under LOW confidence. */
    ASPHALT,
    /** Car-restricted lane (HOV / BUS / PSV / TAXI / private): asphalt only, never a target. */
    RESTRICTED
}

data class LaneTierColors(
    val strongHex: String,
    val lightHex: String,
    val strongRgb: Int,
    val lightRgb: Int
)

data class LaneVisualStyle(
    val visualTier: LaneVisualTier,
    val hasColorFill: Boolean,
    val fillHex: String?,
    val fillOpacity: Float,
    val fillArgb: Int,
    val asphaltHex: String,
    val asphaltArgb: Int,
    val arrowAlpha: Float,
    val arrowArgb: Int,
    val secondaryArrowArgb: Int,
    val borderArgb: Int,
    val isTarget: Boolean,
    val isRestricted: Boolean
)

object LaneTierPalette {

    const val ASPHALT_DAY_HEX = "#3A3F47"
    const val ASPHALT_NIGHT_HEX = "#2A2E35"
    const val ASPHALT_DAY_ARGB: Int = 0xFF3A3F47.toInt()
    const val ASPHALT_NIGHT_ARGB: Int = 0xFF2A2E35.toInt()

    const val BLUE_STRONG_HEX = "#1E88E5"
    const val BLUE_LIGHT_HEX = "#64B5F6"
    const val RED_STRONG_HEX = "#E53935"
    const val RED_LIGHT_HEX = "#E57373"
    const val GREEN_STRONG_HEX = "#43A047"
    const val GREEN_LIGHT_HEX = "#81C784"

    const val ACTIVE_OPACITY = 0.95f
    const val VALID_OPACITY = 0.85f
    const val TARGET_ARROW_ALPHA = 1.0f
    const val INACTIVE_ARROW_ALPHA = 0.60f

    const val TARGET_ARROW_ARGB: Int = 0xFFFFFFFF.toInt()
    const val INACTIVE_ARROW_ARGB: Int = 0x99FFFFFF.toInt() // 60% white
    const val SECONDARY_ARROW_ON_TARGET_ARGB: Int = 0x66FFFFFF.toInt()
    const val STRONG_BORDER_ARGB: Int = 0xFFFFFFFF.toInt()
    const val LIGHT_BORDER_ARGB: Int = 0xD9FFFFFF.toInt()
    const val ASPHALT_BORDER_ARGB: Int = 0x38FFFFFF.toInt()
    const val RESTRICTED_BADGE_ARGB: Int = 0xCCF8FAFC.toInt()

    fun asphaltHex(isNightMode: Boolean): String =
        if (isNightMode) ASPHALT_NIGHT_HEX else ASPHALT_DAY_HEX

    fun asphaltArgb(isNightMode: Boolean): Int =
        if (isNightMode) ASPHALT_NIGHT_ARGB else ASPHALT_DAY_ARGB

    fun colorsFor(highlightColor: LaneHighlightColor): LaneTierColors = when (highlightColor) {
        LaneHighlightColor.BLUE -> LaneTierColors(BLUE_STRONG_HEX, BLUE_LIGHT_HEX, 0x1E88E5, 0x64B5F6)
        LaneHighlightColor.RED -> LaneTierColors(RED_STRONG_HEX, RED_LIGHT_HEX, 0xE53935, 0xE57373)
        LaneHighlightColor.GREEN -> LaneTierColors(GREEN_STRONG_HEX, GREEN_LIGHT_HEX, 0x43A047, 0x81C784)
    }

    fun colorsForHex(hex: String): LaneTierColors {
        val clean = hex.trim().uppercase()
        return when (clean) {
            BLUE_STRONG_HEX -> colorsFor(LaneHighlightColor.BLUE)
            RED_STRONG_HEX -> colorsFor(LaneHighlightColor.RED)
            GREEN_STRONG_HEX -> colorsFor(LaneHighlightColor.GREEN)
            else -> {
                val rgb = parseRgbHexOrNull(clean) ?: return colorsFor(LaneHighlightColor.BLUE)
                val lightRgb = lightenRgb(rgb, 0.36f)
                LaneTierColors(
                    strongHex = formatRgbHex(rgb),
                    lightHex = formatRgbHex(lightRgb),
                    strongRgb = rgb,
                    lightRgb = lightRgb
                )
            }
        }
    }

    fun resolveVisualTiersForLanes(
        lanes: List<LaneInfo>,
        confidence: LaneConfidence
    ): List<LaneVisualTier> {
        if (lanes.isEmpty()) return emptyList()
        val rawTiers = lanes.map { lane ->
            when {
                lane.isRestrictedForCars -> LaneHighlightTier.INACTIVE
                lane.isActive || lane.highlightTier == LaneHighlightTier.ACTIVE -> LaneHighlightTier.ACTIVE
                lane.isValid || lane.isRecommended || lane.highlightTier == LaneHighlightTier.VALID -> LaneHighlightTier.VALID
                else -> LaneHighlightTier.INACTIVE
            }
        }
        return resolveVisualTiers(
            tiers = rawTiers,
            restrictedFlags = lanes.map { it.isRestrictedForCars },
            confidence = confidence
        )
    }

    fun resolveVisualTiersForSlots(
        slots: List<LaneSlotDecision>,
        confidence: LaneConfidence
    ): List<LaneVisualTier> {
        if (slots.isEmpty()) return emptyList()
        return resolveVisualTiers(
            tiers = slots.map { it.tier },
            restrictedFlags = slots.map { it.isRestrictedForCars },
            confidence = confidence
        )
    }

    fun resolveVisualTiers(
        tiers: List<LaneHighlightTier>,
        restrictedFlags: List<Boolean>,
        confidence: LaneConfidence
    ): List<LaneVisualTier> {
        if (tiers.isEmpty()) return emptyList()
        if (confidence == LaneConfidence.LOW) {
            return tiers.indices.map { idx ->
                if (restrictedFlags.getOrElse(idx) { false }) LaneVisualTier.RESTRICTED else LaneVisualTier.ASPHALT
            }
        }
        val hasAnyActive = tiers.indices.any { idx ->
            !restrictedFlags.getOrElse(idx) { false } && tiers[idx] == LaneHighlightTier.ACTIVE
        }
        return tiers.indices.map { idx ->
            if (restrictedFlags.getOrElse(idx) { false }) {
                LaneVisualTier.RESTRICTED
            } else {
                when (tiers[idx]) {
                    LaneHighlightTier.ACTIVE -> LaneVisualTier.STRONG
                    LaneHighlightTier.VALID -> if (hasAnyActive) LaneVisualTier.LIGHT else LaneVisualTier.STRONG
                    LaneHighlightTier.INACTIVE -> LaneVisualTier.ASPHALT
                }
            }
        }
    }

    fun styleFor(
        visualTier: LaneVisualTier,
        highlightColor: LaneHighlightColor = LaneHighlightColor.BLUE,
        isNightMode: Boolean = false
    ): LaneVisualStyle = buildStyle(visualTier, colorsFor(highlightColor), isNightMode)

    fun styleForHex(
        visualTier: LaneVisualTier,
        highlightColorHex: String = BLUE_STRONG_HEX,
        isNightMode: Boolean = false
    ): LaneVisualStyle = buildStyle(visualTier, colorsForHex(highlightColorHex), isNightMode)

    fun resolveStylesForLanes(
        lanes: List<LaneInfo>,
        confidence: LaneConfidence,
        highlightColor: LaneHighlightColor = LaneHighlightColor.BLUE,
        isNightMode: Boolean = false
    ): List<LaneVisualStyle> {
        val colors = colorsFor(highlightColor)
        return resolveVisualTiersForLanes(lanes, confidence).map { buildStyle(it, colors, isNightMode) }
    }

    fun resolveStylesForSlots(
        slots: List<LaneSlotDecision>,
        confidence: LaneConfidence,
        highlightColor: LaneHighlightColor = LaneHighlightColor.BLUE,
        isNightMode: Boolean = false
    ): List<LaneVisualStyle> {
        val colors = colorsFor(highlightColor)
        return resolveVisualTiersForSlots(slots, confidence).map { buildStyle(it, colors, isNightMode) }
    }

    fun countHighlightedLanes(lanes: List<LaneInfo>, confidence: LaneConfidence): Int =
        resolveVisualTiersForLanes(lanes, confidence).count {
            it == LaneVisualTier.STRONG || it == LaneVisualTier.LIGHT
        }

    fun countHighlightedSlots(slots: List<LaneSlotDecision>, confidence: LaneConfidence): Int =
        resolveVisualTiersForSlots(slots, confidence).count {
            it == LaneVisualTier.STRONG || it == LaneVisualTier.LIGHT
        }

    fun argbWithAlpha(rgb: Int, alpha: Float): Int {
        val a = (alpha.coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
        return (a shl 24) or (rgb and 0x00FFFFFF)
    }

    private fun buildStyle(
        visualTier: LaneVisualTier,
        colors: LaneTierColors,
        isNightMode: Boolean
    ): LaneVisualStyle {
        val baseHex = asphaltHex(isNightMode)
        val baseArgb = asphaltArgb(isNightMode)
        return when (visualTier) {
            LaneVisualTier.STRONG -> LaneVisualStyle(
                visualTier = visualTier,
                hasColorFill = true,
                fillHex = colors.strongHex,
                fillOpacity = ACTIVE_OPACITY,
                fillArgb = argbWithAlpha(colors.strongRgb, ACTIVE_OPACITY),
                asphaltHex = baseHex,
                asphaltArgb = baseArgb,
                arrowAlpha = TARGET_ARROW_ALPHA,
                arrowArgb = TARGET_ARROW_ARGB,
                secondaryArrowArgb = SECONDARY_ARROW_ON_TARGET_ARGB,
                borderArgb = STRONG_BORDER_ARGB,
                isTarget = true,
                isRestricted = false
            )
            LaneVisualTier.LIGHT -> LaneVisualStyle(
                visualTier = visualTier,
                hasColorFill = true,
                fillHex = colors.lightHex,
                fillOpacity = VALID_OPACITY,
                fillArgb = argbWithAlpha(colors.lightRgb, VALID_OPACITY),
                asphaltHex = baseHex,
                asphaltArgb = baseArgb,
                arrowAlpha = TARGET_ARROW_ALPHA,
                arrowArgb = TARGET_ARROW_ARGB,
                secondaryArrowArgb = SECONDARY_ARROW_ON_TARGET_ARGB,
                borderArgb = LIGHT_BORDER_ARGB,
                isTarget = true,
                isRestricted = false
            )
            LaneVisualTier.ASPHALT -> LaneVisualStyle(
                visualTier = visualTier,
                hasColorFill = false,
                fillHex = null,
                fillOpacity = 0f,
                fillArgb = baseArgb,
                asphaltHex = baseHex,
                asphaltArgb = baseArgb,
                arrowAlpha = INACTIVE_ARROW_ALPHA,
                arrowArgb = INACTIVE_ARROW_ARGB,
                secondaryArrowArgb = INACTIVE_ARROW_ARGB,
                borderArgb = ASPHALT_BORDER_ARGB,
                isTarget = false,
                isRestricted = false
            )
            LaneVisualTier.RESTRICTED -> LaneVisualStyle(
                visualTier = visualTier,
                hasColorFill = false,
                fillHex = null,
                fillOpacity = 0f,
                fillArgb = baseArgb,
                asphaltHex = baseHex,
                asphaltArgb = baseArgb,
                arrowAlpha = INACTIVE_ARROW_ALPHA,
                arrowArgb = INACTIVE_ARROW_ARGB,
                secondaryArrowArgb = INACTIVE_ARROW_ARGB,
                borderArgb = ASPHALT_BORDER_ARGB,
                isTarget = false,
                isRestricted = true
            )
        }
    }

    private fun parseRgbHexOrNull(hex: String): Int? {
        val raw = hex.removePrefix("#")
        if (raw.length != 6) return null
        return raw.toIntOrNull(16)
    }

    private fun lightenRgb(rgb: Int, factorTowardWhite: Float): Int {
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        val lr = (r + (255 - r) * factorTowardWhite).toInt().coerceIn(0, 255)
        val lg = (g + (255 - g) * factorTowardWhite).toInt().coerceIn(0, 255)
        val lb = (b + (255 - b) * factorTowardWhite).toInt().coerceIn(0, 255)
        return (lr shl 16) or (lg shl 8) or lb
    }

    private fun formatRgbHex(rgb: Int): String =
        "#%06X".format(rgb and 0x00FFFFFF)
}

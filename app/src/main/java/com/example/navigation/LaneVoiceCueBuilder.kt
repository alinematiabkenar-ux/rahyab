package com.example.navigation

import com.example.i18n.AppLanguage

enum class LaneVoiceVerb {
    STAY_IN,
    MOVE_TO,
    USE
}

/**
 * S1 & S3: Single pure-Kotlin source of truth for ALL spoken lane instructions across
 * staged distance announcements ([VoicePhraseBuilder]), dedicated lane-change cues
 * ([VoiceGuidanceManager.playLaneChangeCue]), Turn Focus, and Android Auto.
 *
 * Strict guarantees:
 * - Consumes ONLY validated [LaneGuidanceDecision] (targets after restricted-lane removal,
 *   tiers, and confidence) — never raw unvalidated maneuver lanes.
 * - NEVER says "blue" or "آبی" in voice.
 * - Never names a specific lane when confidence is LOW or lane data is missing; uses side hint
 *   ("Keep right." / "سمت راست بمانید.") only when the maneuver side is known.
 * - Returns null (silent on lanes) when all lanes are equally fine.
 */
object LaneVoiceCueBuilder {

    fun resolveUsableTargetIndices(decision: LaneGuidanceDecision): List<Int> {
        if (decision.slots.isEmpty()) return emptyList()
        val preferred = decision.preferredIndices
            .distinct()
            .sorted()
            .filter { idx -> idx in decision.slots.indices && !decision.slots[idx].isRestrictedForCars }
        val allUsable = (decision.preferredIndices + decision.otherValidIndices)
            .distinct()
            .sorted()
            .filter { idx -> idx in decision.slots.indices && !decision.slots[idx].isRestrictedForCars }
        return if (allUsable.size >= decision.slots.size &&
            preferred.isNotEmpty() &&
            preferred.size < decision.slots.size
        ) {
            preferred
        } else {
            allUsable
        }
    }

    fun resolveFallbackSide(
        maneuverType: ManeuverType?,
        suggestedSide: LaneTargetSide?
    ): LaneTargetSide? {
        return when (maneuverType) {
            ManeuverType.RIGHT, ManeuverType.SHARP_RIGHT, ManeuverType.SLIGHT_RIGHT,
            ManeuverType.EXIT_RIGHT, ManeuverType.RAMP_RIGHT, ManeuverType.STAY_RIGHT -> LaneTargetSide.RIGHT
            ManeuverType.LEFT, ManeuverType.SHARP_LEFT, ManeuverType.SLIGHT_LEFT,
            ManeuverType.EXIT_LEFT, ManeuverType.RAMP_LEFT, ManeuverType.STAY_LEFT -> LaneTargetSide.LEFT
            else -> suggestedSide?.takeIf { it == LaneTargetSide.LEFT || it == LaneTargetSide.RIGHT }
        }
    }

    fun buildLowConfidenceSideHint(
        decision: LaneGuidanceDecision?,
        maneuverType: ManeuverType?,
        language: AppLanguage
    ): String? {
        if (decision?.shouldSkipLaneChangeInstruction == true) return null
        val side = resolveFallbackSide(maneuverType ?: decision?.maneuverType, decision?.suggestedSide)
            ?: return null
        return formatSideKeepSentence(side, language)
    }

    fun buildStandaloneCue(
        decision: LaneGuidanceDecision?,
        maneuverType: ManeuverType? = decision?.maneuverType,
        language: AppLanguage,
        assumedLane: AssumedLane
    ): String? {
        val verb = if (decision != null && decision.slots.size >= 2) {
            AssumedLaneTracker.resolveVerb(
                assumedLane = assumedLane,
                targetIndices = resolveUsableTargetIndices(decision),
                totalLanes = decision.slots.size
            )
        } else {
            LaneVoiceVerb.USE
        }
        return buildStandaloneCue(decision, maneuverType, language, verb)
    }

    /**
     * D5: A lane voice cue is useful ONLY when confidence is MEDIUM or HIGH, the approach has
     * at least 2 lanes in the travel direction, and at least one lane is NOT valid for the maneuver.
     */
    fun isUsefulLaneDecision(decision: LaneGuidanceDecision?): Boolean {
        if (decision == null || decision.shouldSkipLaneChangeInstruction) return false
        if (decision.confidence != LaneConfidence.MEDIUM && decision.confidence != LaneConfidence.HIGH) return false
        if (!decision.hasActionableLaneGuidance) return false
        val totalLanes = decision.slots.size
        if (totalLanes < 2) return false
        val targets = resolveUsableTargetIndices(decision)
        return targets.isNotEmpty() && targets.size < totalLanes
    }

    /**
     * Builds a standalone spoken lane sentence (e.g. "Use the right lane.", "Move to the left lane.",
     * "Stay in the right two lanes.", "Keep left."). Returns null unless [isUsefulLaneDecision] holds.
     */
    fun buildStandaloneCue(
        decision: LaneGuidanceDecision?,
        maneuverType: ManeuverType? = decision?.maneuverType,
        language: AppLanguage,
        verb: LaneVoiceVerb = LaneVoiceVerb.USE
    ): String? {
        if (!isUsefulLaneDecision(decision)) return null
        val activeDecision = decision!!
        val totalLanes = activeDecision.slots.size
        val targets = resolveUsableTargetIndices(activeDecision)

        // >= 3 target lanes out of >= 4 total -> side-only hint ("Keep left." / "سمت چپ بمانید.").
        if (targets.size >= 3 && totalLanes >= 4) {
            val side = resolveTargetBlockSide(targets, totalLanes)
                ?: resolveFallbackSide(maneuverType ?: activeDecision.maneuverType, activeDecision.suggestedSide)
            return side?.let { formatSideKeepSentence(it, language) }
        }

        // All-but-1 lanes are targets on a 3-lane road (e.g., 2 of 3 lanes when 1 lane is excluded):
        // - If the excluded lane is the middle lane, always say "Use any lane except the middle lane."
        // - If continuing straight/merging past an exit-only or restricted outer lane with UNKNOWN assumed lane,
        //   say "Use any lane except the right/left lane." / "از هر خطی به جز خط سمت راست/چپ بروید."
        val excludedIndices = (0 until totalLanes).filter { it !in targets }
        if (verb == LaneVoiceVerb.USE && totalLanes == 3 && excludedIndices.size == 1 && targets.size == 2) {
            val excludedIdx = excludedIndices.first()
            val mType = maneuverType ?: decision.maneuverType
            val isThroughOrKeep = mType == ManeuverType.STRAIGHT ||
                mType == ManeuverType.MERGE ||
                mType == ManeuverType.DEPART
            if (excludedIdx == 1 || isThroughOrKeep) {
                val excludedName = formatSingleLaneNoun(excludedIdx, totalLanes, language)
                return if (language == AppLanguage.PERSIAN) {
                    "از هر خطی به جز $excludedName بروید."
                } else {
                    "Use any lane except $excludedName."
                }
            }
        }

        return formatTargetSentence(targets, totalLanes, verb, language)
    }

    /**
     * Merges a standalone S3 lane sentence (or LOW-confidence "Keep right." / "سمت راست بمانید.")
     * cleanly onto an existing maneuver/distance announcement without duplicating it.
     */
    fun appendLaneCueToInstruction(
        baseInstruction: String,
        laneSentence: String?,
        language: AppLanguage
    ): String {
        val base = baseInstruction.trim()
        val lane = laneSentence?.trim().orEmpty()
        if (base.isEmpty()) return lane
        if (lane.isEmpty()) return base
        val laneCore = lane.trimEnd('.', '۔')
        if (base.contains(laneCore, ignoreCase = true)) return base
        // Avoid appending redundant "Keep right." when base already says "keep right" / "سمت راست بمانید"
        if (language == AppLanguage.ENGLISH &&
            (laneCore.equals("Keep right", ignoreCase = true) || laneCore.equals("Keep left", ignoreCase = true)) &&
            base.contains(laneCore, ignoreCase = true)
        ) {
            return base
        }
        val terminatedBase = if (base.endsWith(".") || base.endsWith("۔")) base else "$base."
        val terminatedLane = if (lane.endsWith(".") || lane.endsWith("۔")) lane else "$lane."
        return "$terminatedBase $terminatedLane"
    }

    /**
     * Builds a compact noun clause for embedding inside distance announcements
     * (e.g., EN: "the right lane", "the right two lanes", "the second lane from the right";
     * FA: "خط سمت راست", "دو خط سمت راست", "خط دوم از راست").
     * Returns null when confidence is LOW, all lanes are fine, or >= 3 of >= 4 lanes are targets
     * (caller may append [buildLowConfidenceSideHint] instead).
     */
    fun buildEmbeddedClause(
        decision: LaneGuidanceDecision?,
        language: AppLanguage
    ): String? {
        if (decision == null ||
            decision.shouldSkipLaneChangeInstruction ||
            decision.confidence == LaneConfidence.LOW ||
            !decision.hasActionableLaneGuidance
        ) {
            return null
        }
        val totalLanes = decision.slots.size
        val targets = resolveUsableTargetIndices(decision)
        if (totalLanes < 2 || targets.isEmpty() || targets.size >= totalLanes) return null
        if (targets.size >= 3 && totalLanes >= 4) return null
        return formatTargetNoun(targets, totalLanes, language)
    }

    /**
     * Builds the ultra-short HIGH-confidence reminder (~8 s before maneuver):
     * EN: "Right lane." / "Right two lanes." / "Left lane." / "Middle lane."
     * FA: "خط سمت راست." / "دو خط سمت راست." / "خط سمت چپ." / "خط وسط."
     */
    fun buildShortReminder(
        decision: LaneGuidanceDecision?,
        language: AppLanguage
    ): String? {
        if (decision == null ||
            decision.shouldSkipLaneChangeInstruction ||
            decision.confidence != LaneConfidence.HIGH ||
            !decision.hasActionableLaneGuidance
        ) {
            return null
        }
        val totalLanes = decision.slots.size
        val targets = resolveUsableTargetIndices(decision)
        if (totalLanes < 2 || targets.isEmpty() || targets.size >= totalLanes) return null
        if (targets.size >= 3 && totalLanes >= 4) return null
        val noun = formatTargetNoun(targets, totalLanes, language)
        return if (language == AppLanguage.PERSIAN) {
            "$noun."
        } else {
            val stripped = noun.removePrefix("the ").trim()
            "${stripped.replaceFirstChar { it.uppercase() }}."
        }
    }

    internal fun resolveTargetBlockSide(targets: List<Int>, totalLanes: Int): LaneTargetSide? {
        if (targets.isEmpty() || totalLanes < 2) return null
        val fromLeft = targets.first() == 0
        val fromRight = targets.last() == totalLanes - 1
        return when {
            fromRight && !fromLeft -> LaneTargetSide.RIGHT
            fromLeft && !fromRight -> LaneTargetSide.LEFT
            else -> {
                val center = (totalLanes - 1) / 2.0
                val avg = targets.average()
                when {
                    avg > center + 0.25 -> LaneTargetSide.RIGHT
                    avg < center - 0.25 -> LaneTargetSide.LEFT
                    else -> null
                }
            }
        }
    }

    private fun formatSideKeepSentence(side: LaneTargetSide, language: AppLanguage): String {
        return if (language == AppLanguage.PERSIAN) {
            when (side) {
                LaneTargetSide.LEFT -> "سمت چپ بمانید."
                LaneTargetSide.RIGHT -> "سمت راست بمانید."
                LaneTargetSide.MIDDLE -> "در خط وسط بمانید."
            }
        } else {
            when (side) {
                LaneTargetSide.LEFT -> "Keep left."
                LaneTargetSide.RIGHT -> "Keep right."
                LaneTargetSide.MIDDLE -> "Stay in the middle lane."
            }
        }
    }

    private fun formatTargetSentence(
        targets: List<Int>,
        totalLanes: Int,
        verb: LaneVoiceVerb,
        language: AppLanguage
    ): String {
        val noun = formatTargetNoun(targets, totalLanes, language)
        val isMulti = targets.size >= 2
        return if (language == AppLanguage.PERSIAN) {
            when (verb) {
                LaneVoiceVerb.STAY_IN -> "در $noun بمانید."
                LaneVoiceVerb.MOVE_TO -> if (isMulti) "به یکی از $noun بروید." else "به $noun بروید."
                LaneVoiceVerb.USE -> "از $noun بروید."
            }
        } else {
            when (verb) {
                LaneVoiceVerb.STAY_IN -> "Stay in $noun."
                LaneVoiceVerb.MOVE_TO -> "Move to $noun."
                LaneVoiceVerb.USE -> "Use $noun."
            }
        }
    }

    private fun formatTargetNoun(
        targets: List<Int>,
        totalLanes: Int,
        language: AppLanguage
    ): String {
        if (targets.size == 1) {
            return formatSingleLaneNoun(targets.first(), totalLanes, language)
        }
        val count = targets.size
        val fromLeft = targets.first() == 0
        val fromRight = targets.last() == totalLanes - 1
        return if (language == AppLanguage.PERSIAN) {
            val countWord = LaneGuidanceDecision.persianCount(count)
            when {
                fromRight -> "$countWord خط سمت راست"
                fromLeft -> "$countWord خط سمت چپ"
                else -> "$countWord خط وسط"
            }
        } else {
            val countWord = LaneGuidanceDecision.englishCount(count)
            when {
                fromRight -> "the right $countWord lanes"
                fromLeft -> "the left $countWord lanes"
                else -> "the middle $countWord lanes"
            }
        }
    }

    private fun formatSingleLaneNoun(
        index: Int,
        totalLanes: Int,
        language: AppLanguage
    ): String {
        val posFromLeft = index + 1
        val posFromRight = totalLanes - index
        return when {
            index == 0 ->
                if (language == AppLanguage.PERSIAN) "خط سمت چپ" else "the left lane"
            index == totalLanes - 1 ->
                if (language == AppLanguage.PERSIAN) "خط سمت راست" else "the right lane"
            totalLanes % 2 == 1 && index == totalLanes / 2 ->
                if (language == AppLanguage.PERSIAN) "خط وسط" else "the middle lane"
            posFromRight <= posFromLeft -> {
                if (language == AppLanguage.PERSIAN) {
                    "خط ${LaneGuidanceDecision.persianOrdinal(posFromRight)} از راست"
                } else {
                    "the ${LaneGuidanceDecision.englishOrdinalCap(posFromRight).lowercase()} lane from the right"
                }
            }
            else -> {
                if (language == AppLanguage.PERSIAN) {
                    "خط ${LaneGuidanceDecision.persianOrdinal(posFromLeft)} از چپ"
                } else {
                    "the ${LaneGuidanceDecision.englishOrdinalCap(posFromLeft).lowercase()} lane from the left"
                }
            }
        }
    }
}

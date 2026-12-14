package com.example.navigation

import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import kotlin.math.roundToInt

/**
 * W2 & W3: Pure-Kotlin road-widening voice timing, phrasing (EN/FA, feet/meters),
 * pre-widening side-hint-only suppression, UNKNOWN_BEFORE caps, and panel label formatter.
 */
object LaneWideningVoiceHelper {

    const val CITY_WIDENING_LEAD_METERS = 100.0
    const val HIGHWAY_WIDENING_LEAD_MIN_METERS = 200.0
    const val HIGHWAY_WIDENING_LEAD_MAX_METERS = 350.0
    const val HIGHWAY_WIDENING_LEAD_SECONDS = 8.0
    const val SHORT_POCKET_THRESHOLD_METERS = 60.0
    const val WIDENING_MERGE_TOLERANCE_METERS = 60.0
    const val UNKNOWN_BEFORE_CITY_CAP_METERS = 200.0
    const val UNKNOWN_BEFORE_HIGHWAY_MIN_CAP_METERS = 400.0
    const val PANEL_DISTANCE_QUANTIZE_METERS = 10.0

    fun computeWideningLeadMeters(isHighway: Boolean, speedMps: Float): Double {
        if (!isHighway) return CITY_WIDENING_LEAD_METERS
        val speed = speedMps.coerceAtLeast(0f).toDouble()
        return (speed * HIGHWAY_WIDENING_LEAD_SECONDS)
            .coerceIn(HIGHWAY_WIDENING_LEAD_MIN_METERS, HIGHWAY_WIDENING_LEAD_MAX_METERS)
    }

    fun computeWideningTriggerDistanceBeforeManeuver(
        profile: LaneSectionProfile,
        isHighway: Boolean,
        speedMps: Float,
        language: AppLanguage = AppLanguage.ENGLISH
    ): Double? {
        if (profile.status != LaneWideningStatus.WIDENS) return null
        val wideningDist = profile.wideningDistanceBeforeManeuverMeters ?: return null
        val latencyLead = speedMps.coerceAtLeast(0f).toDouble() * SpeechTimingEstimator.getStartLatencySeconds(language)
        return wideningDist + computeWideningLeadMeters(isHighway, speedMps) + latencyLead
    }

    fun computeUnknownBeforeCapMeters(
        route: OfflineRoute?,
        maneuver: RouteManeuver,
        isHighway: Boolean
    ): Double {
        if (!isHighway) return UNKNOWN_BEFORE_CITY_CAP_METERS
        if (route == null) return UNKNOWN_BEFORE_HIGHWAY_MIN_CAP_METERS
        val approachMeters = LaneGuidanceValidator.computeApproachDrawDistanceMeters(
            shape = route.shape,
            edgeLaneCountsByShapeIndex = route.edgeLaneCountsByShapeIndex,
            pivotIdx = maneuver.beginShapeIndex,
            maneuverLaneCount = maneuver.lanes.size,
            isHighway = true,
            maxStartDistanceMeters = LaneVoiceCueScheduler.HIGHWAY_MAIN_MAX_METERS
        )
        return approachMeters.coerceAtLeast(UNKNOWN_BEFORE_HIGHWAY_MIN_CAP_METERS)
    }

    fun isShortTurnPocket(profile: LaneSectionProfile?): Boolean {
        if (profile == null || profile.status != LaneWideningStatus.WIDENS) return false
        val dist = profile.wideningDistanceBeforeManeuverMeters ?: return false
        return dist < SHORT_POCKET_THRESHOLD_METERS
    }

    fun isBeforeWideningCuePoint(
        profile: LaneSectionProfile?,
        distanceToManeuverMeters: Double,
        isHighway: Boolean,
        speedMps: Float,
        language: AppLanguage = AppLanguage.ENGLISH
    ): Boolean {
        val trigger = profile?.let {
            computeWideningTriggerDistanceBeforeManeuver(it, isHighway, speedMps, language)
        } ?: return false
        return distanceToManeuverMeters > trigger
    }

    /**
     * Returns true when a distance announcement should NOT name specific lane positions/counts
     * because the road widens later or has unknown lane count before the maneuver approach.
     */
    fun shouldSuppressSpecificLanePositions(
        profile: LaneSectionProfile?,
        distanceToManeuverMeters: Double,
        isHighway: Boolean,
        speedMps: Float,
        unknownBeforeApproachDrawMeters: Double? = null
    ): Boolean {
        if (profile == null) return false
        return when (profile.status) {
            LaneWideningStatus.NO_CHANGE -> false
            LaneWideningStatus.WIDENS -> isBeforeWideningCuePoint(
                profile = profile,
                distanceToManeuverMeters = distanceToManeuverMeters,
                isHighway = isHighway,
                speedMps = speedMps
            )
            LaneWideningStatus.UNKNOWN_BEFORE -> {
                val cap = if (isHighway) {
                    (unknownBeforeApproachDrawMeters ?: UNKNOWN_BEFORE_HIGHWAY_MIN_CAP_METERS)
                        .coerceAtLeast(UNKNOWN_BEFORE_HIGHWAY_MIN_CAP_METERS)
                } else {
                    UNKNOWN_BEFORE_CITY_CAP_METERS
                }
                distanceToManeuverMeters > cap
            }
        }
    }

    /**
     * Pre-widening side-hint-only cue:
     * - For an outer-side target (touching leftmost OR rightmost lane exclusively), returns
     *   "Keep left." / "Keep right." (EN) or "سمت چپ بمانید." / "سمت راست بمانید." (FA).
     * - For a middle target (e.g., lane 1 of 3), returns null (silent — never names lane position or count).
     */
    fun buildPreWideningSideHintOnly(
        decision: LaneGuidanceDecision?,
        maneuverType: ManeuverType?,
        language: AppLanguage
    ): String? {
        if (!LaneVoiceCueBuilder.isUsefulLaneDecision(decision)) return null
        val active = decision!!
        val targets = LaneVoiceCueBuilder.resolveUsableTargetIndices(active)
        val fromLeft = targets.first() == 0
        val fromRight = targets.last() == active.slots.lastIndex
        val outerSide = when {
            fromLeft && !fromRight -> LaneTargetSide.LEFT
            fromRight && !fromLeft -> LaneTargetSide.RIGHT
            else -> return null
        }
        return formatSideOnlySentence(outerSide, language)
    }

    /**
     * Builds the widening voice cue spoken before the widening point:
     * - City 2->3 middle target at 100 m (imperial):
     *   "In 300 feet the road becomes three lanes. Move to the middle lane."
     * - City 2->3 middle target at 100 m (metric):
     *   "In 100 meters the road becomes three lanes. Move to the middle lane."
     * - Persian (imperial):
     *   "در ۳۰۰ فوت جلوتر جاده سه خطه می‌شود. به خط وسط بروید."
     * - Highway added exit lane (right):
     *   "In 700 feet, an exit lane opens on the right. Move to the right lane."
     *   "در ۷۰۰ فوت جلوتر خط خروجی سمت راست باز می‌شود. به خط سمت راست بروید."
     */
    fun buildWideningCue(
        profile: LaneSectionProfile,
        decision: LaneGuidanceDecision?,
        maneuverType: ManeuverType,
        distanceToWideningMeters: Double,
        isHighway: Boolean,
        hasAddedExitLane: Boolean,
        unit: DistanceUnit,
        language: AppLanguage,
        speedMps: Float = 0f
    ): String? {
        if (!LaneVoiceCueBuilder.isUsefulLaneDecision(decision)) return null
        val totalLanes = decision!!.slots.size

        val actionSentence = LaneVoiceCueBuilder.buildStandaloneCue(
            decision = decision,
            maneuverType = maneuverType,
            language = language,
            verb = LaneVoiceVerb.MOVE_TO
        ) ?: return null

        val distAtSpeechStart = if (speedMps > 0.5f) {
            SpeechTimingEstimator.expectedDistanceAtSpeechStartMeters(distanceToWideningMeters, speedMps, language)
        } else distanceToWideningMeters
        val distPhrase = formatSpokenWideningDistance(distAtSpeechStart, unit, language)
        val isRightExit = maneuverType == ManeuverType.EXIT_RIGHT || maneuverType == ManeuverType.RAMP_RIGHT
        val isLeftExit = maneuverType == ManeuverType.EXIT_LEFT || maneuverType == ManeuverType.RAMP_LEFT
        val isAddedRightExit = isHighway && isRightExit && (profile.addedSide == AddedLaneSide.RIGHT || hasAddedExitLane)
        val isAddedLeftExit = isHighway && isLeftExit && (profile.addedSide == AddedLaneSide.LEFT || hasAddedExitLane)

        val fullPhrase = when {
            isAddedRightExit -> if (language == AppLanguage.PERSIAN) {
                if (distPhrase != null) "در $distPhrase جلوتر خط خروجی سمت راست باز می‌شود. $actionSentence"
                else "خط خروجی سمت راست باز می‌شود. $actionSentence"
            } else {
                if (distPhrase != null) "In $distPhrase, an exit lane opens on the right. $actionSentence"
                else "An exit lane opens on the right. $actionSentence"
            }
            isAddedLeftExit -> if (language == AppLanguage.PERSIAN) {
                if (distPhrase != null) "در $distPhrase جلوتر خط خروجی سمت چپ باز می‌شود. $actionSentence"
                else "خط خروجی سمت چپ باز می‌شود. $actionSentence"
            } else {
                if (distPhrase != null) "In $distPhrase, an exit lane opens on the left. $actionSentence"
                else "An exit lane opens on the left. $actionSentence"
            }
            else -> {
                val count = profile.targetLaneCount.coerceAtLeast(totalLanes)
                if (language == AppLanguage.PERSIAN) {
                    val countWord = LaneGuidanceDecision.persianCount(count)
                    if (distPhrase != null) "در $distPhrase جلوتر جاده $countWord خطه می‌شود. $actionSentence"
                    else "جاده $countWord خطه می‌شود. $actionSentence"
                } else {
                    val countWord = LaneGuidanceDecision.englishCount(count)
                    if (distPhrase != null) "In $distPhrase the road becomes $countWord lanes. $actionSentence"
                    else "The road becomes $countWord lanes. $actionSentence"
                }
            }
        }
        // G4: If full widening phrase would not finish before reaching the widening point, use short form first.
        if (speedMps > 0.5f &&
            SpeechTimingEstimator.wouldWideningPhraseNotFinishBeforeWidening(distanceToWideningMeters, speedMps, fullPhrase, language)
        ) {
            buildShortWideningCue(decision, language)?.let { return it }
        }
        return fullPhrase
    }

    fun buildShortWideningCue(decision: LaneGuidanceDecision?, language: AppLanguage): String? {
        val base = LaneVoiceCueBuilder.buildShortReminder(decision, language)?.trim()?.trimEnd('.', '۔') ?: return null
        return if (language == AppLanguage.PERSIAN) "$base." else "$base ahead."
    }

    fun formatSpokenWideningDistance(
        distanceMeters: Double,
        unit: DistanceUnit,
        language: AppLanguage
    ): String? {
        if (distanceMeters <= 20.0) return null
        return when (unit) {
            DistanceUnit.IMPERIAL -> {
                val miles = distanceMeters / 1609.344
                if (miles >= 0.85) {
                    val t = (miles * 10.0).roundToInt() / 10.0
                    val s = if (t % 1.0 == 0.0) t.toInt().toString() else String.format(java.util.Locale.US, "%.1f", t)
                    if (language == AppLanguage.PERSIAN) "${toPersianDigits(s)} مایل" else if (s == "1") "1 mile" else "$s miles"
                } else {
                    val feet = distanceMeters * 3.28084
                    val rounded = if (feet >= 250.0) ((feet / 100.0).roundToInt() * 100).coerceAtLeast(100)
                    else ((feet / 50.0).roundToInt() * 50).coerceAtLeast(50)
                    if (language == AppLanguage.PERSIAN) "${toPersianDigits(rounded.toString())} فوت" else "$rounded feet"
                }
            }
            DistanceUnit.METRIC -> {
                if (distanceMeters >= 1000.0) {
                    val t = ((distanceMeters / 1000.0) * 10.0).roundToInt() / 10.0
                    val s = if (t % 1.0 == 0.0) t.toInt().toString() else String.format(java.util.Locale.US, "%.1f", t)
                    if (language == AppLanguage.PERSIAN) "${toPersianDigits(s)} کیلومتر" else if (s == "1") "1 kilometer" else "$s kilometers"
                } else {
                    val rounded = if (distanceMeters >= 75.0) ((distanceMeters / 50.0).roundToInt() * 50).coerceAtLeast(50)
                    else ((distanceMeters / 10.0).roundToInt() * 10).coerceAtLeast(20)
                    if (language == AppLanguage.PERSIAN) "${toPersianDigits(rounded.toString())} متر" else "$rounded meters"
                }
            }
        }
    }

    /**
     * W3 & W4: Compact panel label shown before the widening point, quantized every 10 m:
     * EN: "3 lanes in 300 ft" / "3 lanes in 100 m"
     * FA: "۳ خط در ۳۰۰ فوت جلوتر" / "۳ خط در ۱۰۰ متر جلوتر"
     */
    fun formatWideningPanelLabel(
        profile: LaneSectionProfile?,
        distanceToManeuverMeters: Double,
        unit: DistanceUnit,
        language: AppLanguage
    ): String? {
        if (profile == null || profile.status != LaneWideningStatus.WIDENS) return null
        val wideningDist = profile.wideningDistanceBeforeManeuverMeters ?: return null
        val remainingToWidening = distanceToManeuverMeters - wideningDist
        if (remainingToWidening <= 5.0) return null

        val quantizedMeters = ((remainingToWidening / PANEL_DISTANCE_QUANTIZE_METERS).roundToInt() *
            PANEL_DISTANCE_QUANTIZE_METERS.toInt()).coerceAtLeast(10)
        val count = profile.targetLaneCount.coerceAtLeast(2)

        return when (unit) {
            DistanceUnit.IMPERIAL -> {
                val feet = quantizedMeters * 3.28084
                val displayFeet = if (feet >= 250.0) {
                    ((feet / 100.0).roundToInt() * 100).coerceAtLeast(100)
                } else {
                    ((feet / 50.0).roundToInt() * 50).coerceAtLeast(50)
                }
                if (language == AppLanguage.PERSIAN) {
                    val countFa = toPersianDigits(count.toString())
                    val distFa = toPersianDigits(displayFeet.toString())
                    "$countFa خط در $distFa فوت جلوتر"
                } else {
                    "$count lanes in $displayFeet ft"
                }
            }
            DistanceUnit.METRIC -> {
                if (language == AppLanguage.PERSIAN) {
                    val countFa = toPersianDigits(count.toString())
                    val distFa = toPersianDigits(quantizedMeters.toString())
                    "$countFa خط در $distFa متر جلوتر"
                } else {
                    "$count lanes in $quantizedMeters m"
                }
            }
        }
    }

    data class TurnFocusPhraseResult(
        val phrase: String?,
        val consumesMainCue: Boolean,
        val isWideningCue: Boolean
    )

    /**
     * W2 & W4 shared Turn Focus post-beep phrase resolver:
     * - Before widening cue point (WIDENS): side hint only for outer targets, silent for middle targets;
     *   does NOT consume the widening MAIN cue so it still fires at its proper distance.
     * - At/inside MAIN window: speaks widening cue (if WIDENS and still before widening point) or
     *   standard standalone lane cue, and consumes MAIN cue.
     */
    fun resolveTurnFocusPostBeepPhrase(
        route: OfflineRoute?,
        maneuver: RouteManeuver,
        distanceToManeuverMeters: Double,
        speedMps: Float,
        isHighway: Boolean,
        decision: LaneGuidanceDecision,
        assumedLane: AssumedLane,
        intermediateSignalDistances: List<Double>,
        scheduler: LaneVoiceCueScheduler,
        unit: DistanceUnit,
        language: AppLanguage
    ): TurnFocusPhraseResult {
        if (!LaneVoiceCueBuilder.isUsefulLaneDecision(decision)) {
            return TurnFocusPhraseResult(phrase = null, consumesMainCue = false, isWideningCue = false)
        }
        val prevDist = LaneVoiceCueScheduler.computeDistanceFromPreviousManeuverMeters(route, maneuver)
        if (prevDist != null && prevDist < LaneVoiceCueScheduler.CLOSE_MANEUVER_DISTANCE_METERS) {
            val targets = LaneVoiceCueBuilder.resolveUsableTargetIndices(decision)
            val cross = LaneVoiceCueScheduler.computeLanesToCross(targets, decision.slots.size, assumedLane)
            if (decision.confidence != LaneConfidence.HIGH || cross <= 0) {
                return TurnFocusPhraseResult(phrase = null, consumesMainCue = false, isWideningCue = false)
            }
        }
        val sectionProfile = route?.laneSectionProfilesByManeuverIndex?.get(maneuver.index)
        if (isBeforeWideningCuePoint(sectionProfile, distanceToManeuverMeters, isHighway, speedMps)) {
            return TurnFocusPhraseResult(
                phrase = buildPreWideningSideHintOnly(decision, maneuver.type, language),
                consumesMainCue = false,
                isWideningCue = false
            )
        }
        val unknownCap = if (sectionProfile?.status == LaneWideningStatus.UNKNOWN_BEFORE) {
            computeUnknownBeforeCapMeters(route, maneuver, isHighway)
        } else null
        val mainReached = scheduler.isMainWindowReached(
            maneuverIndex = maneuver.index,
            distanceToManeuverMeters = distanceToManeuverMeters,
            speedMps = speedMps,
            isHighway = isHighway,
            decision = decision,
            assumedLane = assumedLane,
            intermediateIntersectionDistancesBeforeManeuverMeters = intermediateSignalDistances,
            sectionProfile = sectionProfile,
            unknownBeforeApproachDrawMeters = unknownCap
        )
        if (!mainReached) {
            return TurnFocusPhraseResult(phrase = null, consumesMainCue = false, isWideningCue = false)
        }
        val wideningDist = sectionProfile?.takeIf { it.status == LaneWideningStatus.WIDENS }
            ?.wideningDistanceBeforeManeuverMeters
        val distToWidening = wideningDist?.let { distanceToManeuverMeters - it }
        val useWidening = sectionProfile != null && distToWidening != null && distToWidening > 0.0
        val phrase = if (useWidening) {
            val hasAddedExit = route?.let {
                LaneGuidancePrecisionHelper.detectAddedExitLaneWithin700m(it, maneuver)
            } ?: false
            buildWideningCue(
                profile = sectionProfile!!,
                decision = decision,
                maneuverType = maneuver.type,
                distanceToWideningMeters = distToWidening!!,
                isHighway = isHighway,
                hasAddedExitLane = hasAddedExit,
                unit = unit,
                language = language,
                speedMps = speedMps
            )
        } else {
            LaneVoiceCueBuilder.buildStandaloneCue(
                decision = decision,
                maneuverType = maneuver.type,
                language = language,
                assumedLane = assumedLane
            )
        }
        return TurnFocusPhraseResult(
            phrase = phrase,
            consumesMainCue = !phrase.isNullOrBlank(),
            isWideningCue = useWidening && !phrase.isNullOrBlank()
        )
    }

    private fun toPersianDigits(input: String): String = buildString(input.length) {
        for (ch in input) {
            append(if (ch in '0'..'9') ('۰'.code + (ch - '0')).toChar() else ch)
        }
    }

    private fun formatSideOnlySentence(side: LaneTargetSide, language: AppLanguage): String? =
        when (side) {
            LaneTargetSide.LEFT -> if (language == AppLanguage.PERSIAN) "سمت چپ بمانید." else "Keep left."
            LaneTargetSide.RIGHT -> if (language == AppLanguage.PERSIAN) "سمت راست بمانید." else "Keep right."
            LaneTargetSide.MIDDLE -> null
        }
}

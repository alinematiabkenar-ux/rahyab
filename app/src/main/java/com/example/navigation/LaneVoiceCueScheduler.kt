package com.example.navigation

import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import kotlin.math.abs

enum class ScheduledLaneCueKind {
    MERGE_WITH_ANNOUNCEMENT,
    SEPARATE_MAIN,
    REMINDER
}

data class ScheduledLaneCueAction(
    val kind: ScheduledLaneCueKind,
    val maneuverIndex: Int,
    val phrase: String,
    val confidence: LaneConfidence?,
    val assumedLane: AssumedLane,
    val lanesToCross: Int,
    val mainWindowMeters: Double,
    val effectiveTriggerMeters: Double,
    val isWideningCue: Boolean = false,
    val wideningDistanceBeforeManeuverMeters: Double? = null
)

data class LaneVoiceStepInput(
    val routeId: String?,
    val maneuver: RouteManeuver,
    val distanceToManeuverMeters: Double,
    val speedMps: Float,
    val isHighway: Boolean,
    val decision: LaneGuidanceDecision?,
    val assumedLane: AssumedLane,
    val language: AppLanguage,
    val spokenLaneEnabled: Boolean,
    val useShortCloseTurn: Boolean = false,
    val hasAddedExitLane: Boolean = false,
    val stagedAnnouncementStage: String? = null,
    val intermediateIntersectionDistancesBeforeManeuverMeters: List<Double> = emptyList(),
    val nowMs: Long,
    val sectionProfile: LaneSectionProfile? = null,
    val distanceUnit: DistanceUnit = DistanceUnit.IMPERIAL,
    val unknownBeforeApproachDrawMeters: Double? = null,
    val distanceFromPreviousManeuverMeters: Double? = null
)

/**
 * S4 / D5: Pure-Kotlin spoken lane timing scheduler shared by Phone and Android Auto.
 * Gates lane cues on MEDIUM/HIGH confidence + >=2 lanes + >=1 invalid lane, 8 s rate limit,
 * and <150 m close-maneuver suppression (unless HIGH confidence & lane change needed).
 */
class LaneVoiceCueScheduler {

    private var activeRouteId: String? = null
    private val mainSpokenManeuvers = mutableSetOf<Int>()
    private val reminderSpokenManeuvers = mutableSetOf<Int>()
    private var lastPhraseNormalized: String = ""
    private var lastPhraseTimeMs: Long = Long.MIN_VALUE

    fun reset() {
        activeRouteId = null
        mainSpokenManeuvers.clear()
        reminderSpokenManeuvers.clear()
        lastPhraseNormalized = ""
        lastPhraseTimeMs = Long.MIN_VALUE
    }

    fun hasMainSpoken(maneuverIndex: Int): Boolean = maneuverIndex in mainSpokenManeuvers

    fun hasReminderSpoken(maneuverIndex: Int): Boolean = maneuverIndex in reminderSpokenManeuvers

    fun isMainWindowReached(
        maneuverIndex: Int,
        distanceToManeuverMeters: Double,
        speedMps: Float,
        isHighway: Boolean,
        decision: LaneGuidanceDecision?,
        assumedLane: AssumedLane,
        intermediateIntersectionDistancesBeforeManeuverMeters: List<Double> = emptyList(),
        sectionProfile: LaneSectionProfile? = null,
        unknownBeforeApproachDrawMeters: Double? = null
    ): Boolean {
        if (maneuverIndex in mainSpokenManeuvers) return false
        if (distanceToManeuverMeters <= MIN_ACTIVE_DISTANCE_METERS) return false
        val targets = decision?.let { LaneVoiceCueBuilder.resolveUsableTargetIndices(it) }.orEmpty()
        val totalLanes = decision?.slots?.size ?: 0
        val lanesToCross = computeLanesToCross(targets, totalLanes, assumedLane)
        val effectiveTrigger = resolveEffectiveTriggerForProfile(
            isHighway = isHighway,
            speedMps = speedMps,
            lanesToCross = lanesToCross,
            intermediateIntersectionDistancesBeforeManeuverMeters = intermediateIntersectionDistancesBeforeManeuverMeters,
            sectionProfile = sectionProfile,
            unknownBeforeApproachDrawMeters = unknownBeforeApproachDrawMeters,
            language = AppLanguage.ENGLISH
        )
        return distanceToManeuverMeters <= effectiveTrigger
    }

    fun markMainSpokenExternally(maneuverIndex: Int, phrase: String, nowMs: Long) {
        mainSpokenManeuvers.add(maneuverIndex)
        recordSpokenPhrase(phrase, nowMs)
    }

    fun isRateLimited(nowMs: Long): Boolean =
        lastPhraseTimeMs != Long.MIN_VALUE && (nowMs - lastPhraseTimeMs) in 0L until MIN_LANE_CUE_INTERVAL_MS

    fun isDuplicateWithinWindow(phrase: String, nowMs: Long): Boolean {
        val norm = normalizePhrase(phrase)
        if (norm.isEmpty()) return false
        return norm == lastPhraseNormalized &&
            lastPhraseTimeMs != Long.MIN_VALUE &&
            (nowMs - lastPhraseTimeMs) in 0L until DEDUPE_WINDOW_MS
    }

    fun recordSpokenPhrase(phrase: String, nowMs: Long) {
        val norm = normalizePhrase(phrase)
        if (norm.isNotEmpty()) {
            lastPhraseNormalized = norm
            lastPhraseTimeMs = nowMs
        }
    }

    fun evaluateStep(input: LaneVoiceStepInput): ScheduledLaneCueAction? {
        if (!input.spokenLaneEnabled || input.useShortCloseTurn) return null
        if (input.routeId != null && input.routeId != activeRouteId) {
            mainSpokenManeuvers.clear()
            reminderSpokenManeuvers.clear()
            activeRouteId = input.routeId
        }
        val maneuver = input.maneuver
        val decision = input.decision
        if (!LaneVoiceCueBuilder.isUsefulLaneDecision(decision)) return null
        if (isRateLimited(input.nowMs)) return null
        val profile = input.sectionProfile
        val isWidens = profile?.status == LaneWideningStatus.WIDENS &&
            profile.wideningDistanceBeforeManeuverMeters != null
        val wideningDist = if (isWidens) profile!!.wideningDistanceBeforeManeuverMeters!! else null
        val targets = LaneVoiceCueBuilder.resolveUsableTargetIndices(decision!!)
        val totalLanes = decision.slots.size
        val lanesToCross = computeLanesToCross(targets, totalLanes, input.assumedLane)
        val prevDist = input.distanceFromPreviousManeuverMeters
        if (prevDist != null && prevDist < CLOSE_MANEUVER_DISTANCE_METERS) {
            if (decision.confidence != LaneConfidence.HIGH || lanesToCross <= 0) return null
        }
        val mainWindow = computeMainCueDistanceMeters(input.isHighway, input.speedMps, lanesToCross)
        val effectiveTrigger = resolveEffectiveTriggerForProfile(
            isHighway = input.isHighway,
            speedMps = input.speedMps,
            lanesToCross = lanesToCross,
            intermediateIntersectionDistancesBeforeManeuverMeters = input.intermediateIntersectionDistancesBeforeManeuverMeters,
            sectionProfile = profile,
            unknownBeforeApproachDrawMeters = input.unknownBeforeApproachDrawMeters,
            language = input.language
        )

        val stage = input.stagedAnnouncementStage
        val isFinalStage = stage != null && VoicePhraseBuilder.isFinalTurnStage(stage)

        // 1. Merge MAIN into a nearby non-final staged distance announcement:
        //    - WIDENS: within 60 m of widening trigger distance (never pulling cue far upstream)
        //    - UNKNOWN_BEFORE: within cap + 60 m AND normal merge window
        //    - NO_CHANGE: within 150 m or 6 s (unchanged)
        if (stage != null && !isFinalStage && maneuver.index !in mainSpokenManeuvers) {
            val canMerge = when {
                isWidens -> abs(input.distanceToManeuverMeters - effectiveTrigger) <=
                    LaneWideningVoiceHelper.WIDENING_MERGE_TOLERANCE_METERS
                profile?.status == LaneWideningStatus.UNKNOWN_BEFORE ->
                    input.distanceToManeuverMeters <= effectiveTrigger + LaneWideningVoiceHelper.WIDENING_MERGE_TOLERANCE_METERS &&
                        shouldMergeWithStagedAnnouncement(input.distanceToManeuverMeters, effectiveTrigger, input.speedMps)
                else -> shouldMergeWithStagedAnnouncement(input.distanceToManeuverMeters, effectiveTrigger, input.speedMps)
            }
            if (canMerge) {
                val distToWidening = wideningDist?.let { input.distanceToManeuverMeters - it }
                val useWideningPhrase = isWidens && distToWidening != null && distToWidening > 0.0
                val phrase = if (useWideningPhrase) {
                    LaneWideningVoiceHelper.buildWideningCue(
                        profile = profile!!, decision = decision, maneuverType = maneuver.type,
                        distanceToWideningMeters = distToWidening!!, isHighway = input.isHighway,
                        hasAddedExitLane = input.hasAddedExitLane, unit = input.distanceUnit,
                        language = input.language, speedMps = input.speedMps
                    )
                } else {
                    LaneVoiceCueBuilder.buildStandaloneCue(
                        decision = decision,
                        maneuverType = maneuver.type,
                        language = input.language,
                        assumedLane = input.assumedLane
                    )
                }
                if (!phrase.isNullOrBlank() && !isDuplicateWithinWindow(phrase, input.nowMs)) {
                    mainSpokenManeuvers.add(maneuver.index)
                    recordSpokenPhrase(phrase, input.nowMs)
                    return ScheduledLaneCueAction(
                        kind = ScheduledLaneCueKind.MERGE_WITH_ANNOUNCEMENT,
                        maneuverIndex = maneuver.index,
                        phrase = phrase,
                        confidence = decision?.confidence,
                        assumedLane = input.assumedLane,
                        lanesToCross = lanesToCross,
                        mainWindowMeters = mainWindow,
                        effectiveTriggerMeters = effectiveTrigger,
                        isWideningCue = useWideningPhrase,
                        wideningDistanceBeforeManeuverMeters = wideningDist
                    )
                }
            }
        }

        // 2. Short HIGH-confidence REMINDER (~8 s before maneuver; allowed in final stage).
        //    Skipped for short turn pockets (< 60 m) and never fires before the widening point.
        val reminderDist = computeReminderDistanceMeters(input.isHighway, input.speedMps, input.language)
        val allowReminderForWidening = !LaneWideningVoiceHelper.isShortTurnPocket(profile) &&
            (wideningDist == null || input.distanceToManeuverMeters <= wideningDist)
        if (allowReminderForWidening &&
            maneuver.index !in reminderSpokenManeuvers &&
            input.distanceToManeuverMeters <= reminderDist &&
            input.distanceToManeuverMeters > MIN_ACTIVE_DISTANCE_METERS &&
            isReminderEligible(decision, targets, lanesToCross, input.hasAddedExitLane)
        ) {
            val shortPhrase = LaneVoiceCueBuilder.buildShortReminder(decision, input.language)
            if (!shortPhrase.isNullOrBlank() && !isDuplicateWithinWindow(shortPhrase, input.nowMs)) {
                reminderSpokenManeuvers.add(maneuver.index)
                mainSpokenManeuvers.add(maneuver.index)
                recordSpokenPhrase(shortPhrase, input.nowMs)
                return ScheduledLaneCueAction(
                    kind = ScheduledLaneCueKind.REMINDER,
                    maneuverIndex = maneuver.index,
                    phrase = shortPhrase,
                    confidence = decision?.confidence,
                    assumedLane = input.assumedLane,
                    lanesToCross = lanesToCross,
                    mainWindowMeters = mainWindow,
                    effectiveTriggerMeters = reminderDist,
                    isWideningCue = false,
                    wideningDistanceBeforeManeuverMeters = wideningDist
                )
            }
        }

        // 3. Separate MAIN (or widening) cue when inside the effective trigger window (never during final stage).
        if (!isFinalStage &&
            maneuver.index !in mainSpokenManeuvers &&
            input.distanceToManeuverMeters <= effectiveTrigger &&
            input.distanceToManeuverMeters > MIN_SEPARATE_MAIN_DISTANCE_METERS
        ) {
            val distToWidening = wideningDist?.let { input.distanceToManeuverMeters - it }
            val useWideningPhrase = isWidens && distToWidening != null && distToWidening > 0.0
            val phrase = if (useWideningPhrase) {
                LaneWideningVoiceHelper.buildWideningCue(
                    profile = profile!!, decision = decision, maneuverType = maneuver.type,
                    distanceToWideningMeters = distToWidening!!, isHighway = input.isHighway,
                    hasAddedExitLane = input.hasAddedExitLane, unit = input.distanceUnit,
                    language = input.language, speedMps = input.speedMps
                )
            } else {
                LaneVoiceCueBuilder.buildStandaloneCue(
                    decision = decision,
                    maneuverType = maneuver.type,
                    language = input.language,
                    assumedLane = input.assumedLane
                )
            }
            if (!phrase.isNullOrBlank() && !isDuplicateWithinWindow(phrase, input.nowMs)) {
                mainSpokenManeuvers.add(maneuver.index)
                recordSpokenPhrase(phrase, input.nowMs)
                return ScheduledLaneCueAction(
                    kind = ScheduledLaneCueKind.SEPARATE_MAIN,
                    maneuverIndex = maneuver.index,
                    phrase = phrase,
                    confidence = decision?.confidence,
                    assumedLane = input.assumedLane,
                    lanesToCross = lanesToCross,
                    mainWindowMeters = mainWindow,
                    effectiveTriggerMeters = effectiveTrigger,
                    isWideningCue = useWideningPhrase,
                    wideningDistanceBeforeManeuverMeters = wideningDist
                )
            }
        }

        return null
    }

    private fun resolveEffectiveTriggerForProfile(
        isHighway: Boolean,
        speedMps: Float,
        lanesToCross: Int,
        intermediateIntersectionDistancesBeforeManeuverMeters: List<Double>,
        sectionProfile: LaneSectionProfile?,
        unknownBeforeApproachDrawMeters: Double?,
        language: AppLanguage = AppLanguage.ENGLISH
    ): Double {
        if (sectionProfile?.status == LaneWideningStatus.WIDENS) {
            LaneWideningVoiceHelper.computeWideningTriggerDistanceBeforeManeuver(
                profile = sectionProfile, isHighway = isHighway, speedMps = speedMps, language = language
            )?.let { return it }
        }
        val baseTrigger = computeEffectiveMainTriggerDistanceMeters(
            isHighway = isHighway, speedMps = speedMps, lanesToCross = lanesToCross,
            intermediateIntersectionDistancesBeforeManeuverMeters = intermediateIntersectionDistancesBeforeManeuverMeters
        )
        val mainDuration = SpeechTimingEstimator.estimateDurationSecondsForWordCount(SpeechTimingEstimator.TYPICAL_MAIN_LANE_WORDS, language)
        val speechAdjusted = SpeechTimingEstimator.computeScheduledStartDistanceMeters(
            targetDistMeters = baseTrigger, actionDistMeters = 0.0, speedMps = speedMps,
            estimatedDurationSec = mainDuration, language = language
        )
        if (sectionProfile?.status == LaneWideningStatus.UNKNOWN_BEFORE) {
            val cap = if (isHighway) {
                (unknownBeforeApproachDrawMeters ?: LaneWideningVoiceHelper.UNKNOWN_BEFORE_HIGHWAY_MIN_CAP_METERS)
                    .coerceAtLeast(LaneWideningVoiceHelper.UNKNOWN_BEFORE_HIGHWAY_MIN_CAP_METERS)
            } else {
                LaneWideningVoiceHelper.UNKNOWN_BEFORE_CITY_CAP_METERS
            }
            return minOf(speechAdjusted, cap)
        }
        return speechAdjusted
    }

    private fun normalizePhrase(phrase: String): String =
        phrase.trim().lowercase().trimEnd('.', '۔')

    companion object {
        const val HIGHWAY_MAIN_MIN_METERS = 400.0
        const val HIGHWAY_MAIN_MAX_METERS = 1300.0
        const val CITY_MAIN_MIN_METERS = 120.0
        const val CITY_MAIN_MAX_METERS = 400.0
        const val CITY_POST_INTERSECTION_OFFSET_METERS = 10.0
        const val CITY_MIN_REMAINING_FOR_POST_INTERSECTION_METERS = 80.0
        const val MERGE_DISTANCE_TOLERANCE_METERS = 150.0
        const val MERGE_TIME_TOLERANCE_SECONDS = 6.0
        const val REMINDER_LEAD_SECONDS = 8.0
        const val HIGHWAY_REMINDER_MIN_METERS = 120.0
        const val CITY_REMINDER_MIN_METERS = 50.0
        const val DEDUPE_WINDOW_MS = 10_000L
        const val MIN_LANE_CUE_INTERVAL_MS = 8_000L
        const val CLOSE_MANEUVER_DISTANCE_METERS = 150.0
        const val MIN_ACTIVE_DISTANCE_METERS = 8.0
        const val MIN_SEPARATE_MAIN_DISTANCE_METERS = 25.0

        fun computeDistanceFromPreviousManeuverMeters(route: OfflineRoute?, maneuver: RouteManeuver, hintIdx: Int = -1): Double? {
            val r = route ?: return null
            val listIdx = CloseTurnVoicePolicy.resolveManeuverListIndex(r, maneuver, hintIdx)
            if (listIdx <= 0) return null
            val prev = r.maneuvers[listIdx - 1]
            if (prev.type == ManeuverType.DEPART) return null
            if (r.shape.size >= 2 && prev.beginShapeIndex in r.shape.indices &&
                maneuver.beginShapeIndex in r.shape.indices && maneuver.beginShapeIndex > prev.beginShapeIndex
            ) {
                val dist = r.geoIndex.distanceBetweenVertices(prev.beginShapeIndex, maneuver.beginShapeIndex)
                if (dist > 0.1) return dist
            }
            return prev.lengthMeters.takeIf { it > 0.1 }
        }

        fun computeLanesToCross(targets: List<Int>, totalLanes: Int, assumedLane: AssumedLane): Int {
            if (targets.isEmpty() || totalLanes < 2) return 0
            val assumedIdx = assumedLane.laneIndexFor(totalLanes)
            if (assumedIdx != null) return targets.minOf { targetIdx -> abs(assumedIdx - targetIdx) }
            return (0 until totalLanes).maxOf { laneIdx -> targets.minOf { targetIdx -> abs(laneIdx - targetIdx) } }
        }

        fun computeMainCueDistanceMeters(isHighway: Boolean, speedMps: Float, lanesToCross: Int): Double {
            val v = speedMps.coerceAtLeast(0f).toDouble()
            val k = lanesToCross.coerceAtLeast(0)
            return if (isHighway) (v * (8.0 + 6.0 * k)).coerceIn(HIGHWAY_MAIN_MIN_METERS, HIGHWAY_MAIN_MAX_METERS)
            else (v * (6.0 + 4.0 * k)).coerceIn(CITY_MAIN_MIN_METERS, CITY_MAIN_MAX_METERS)
        }

        fun computeEffectiveMainTriggerDistanceMeters(
            isHighway: Boolean, speedMps: Float, lanesToCross: Int,
            intermediateIntersectionDistancesBeforeManeuverMeters: List<Double> = emptyList()
        ): Double {
            val windowDist = computeMainCueDistanceMeters(isHighway, speedMps, lanesToCross)
            if (!isHighway && intermediateIntersectionDistancesBeforeManeuverMeters.isNotEmpty()) {
                val inWindow = intermediateIntersectionDistancesBeforeManeuverMeters.filter { it > 0.0 && it <= windowDist }
                if (inWindow.isNotEmpty()) {
                    val postIntersectionDist = inWindow.min() - CITY_POST_INTERSECTION_OFFSET_METERS
                    if (postIntersectionDist >= CITY_MIN_REMAINING_FOR_POST_INTERSECTION_METERS) return postIntersectionDist
                }
            }
            return windowDist
        }

        fun shouldMergeWithStagedAnnouncement(distanceMeters: Double, mainCueDistanceMeters: Double, speedMps: Float): Boolean {
            val diff = abs(distanceMeters - mainCueDistanceMeters)
            if (diff <= MERGE_DISTANCE_TOLERANCE_METERS) return true
            return speedMps > 0.5f && (diff / speedMps.toDouble()) <= MERGE_TIME_TOLERANCE_SECONDS
        }

        fun computeReminderDistanceMeters(isHighway: Boolean, speedMps: Float, language: AppLanguage = AppLanguage.ENGLISH): Double {
            val minDist = if (isHighway) HIGHWAY_REMINDER_MIN_METERS else CITY_REMINDER_MIN_METERS
            val base = maxOf(speedMps.coerceAtLeast(0f).toDouble() * REMINDER_LEAD_SECONDS, minDist)
            val dur = SpeechTimingEstimator.estimateDurationSecondsForWordCount(SpeechTimingEstimator.TYPICAL_REMINDER_LANE_WORDS, language)
            return SpeechTimingEstimator.computeScheduledStartDistanceMeters(base, 0.0, speedMps, dur, language)
        }

        fun isReminderEligible(decision: LaneGuidanceDecision?, targets: List<Int>, lanesToCross: Int, hasAddedExitLane: Boolean): Boolean {
            if (decision == null || decision.confidence != LaneConfidence.HIGH ||
                !decision.hasActionableLaneGuidance || decision.shouldSkipLaneChangeInstruction
            ) return false
            val totalLanes = decision.slots.size
            if (totalLanes < 2 || targets.isEmpty() || targets.size >= totalLanes) return false
            return hasAddedExitLane || targets.size <= totalLanes / 2 || lanesToCross >= 2
        }
    }
}

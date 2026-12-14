package com.example.ui

import com.example.navigation.ActiveNavigationState
import com.example.navigation.CloseTurnVoicePolicy
import com.example.navigation.LaneGuidancePrecisionHelper
import com.example.navigation.LaneVoiceCueScheduler
import com.example.navigation.LaneVoiceStepInput
import com.example.navigation.RouteManeuver
import com.example.navigation.RouteTrafficSignalMatcher
import com.example.navigation.ScheduledLaneCueKind
import com.example.navigation.SpeechContextTag

/**
 * S4: Evaluates [LaneVoiceCueScheduler] for the phone ViewModel navigation loop.
 * Returns a merged lane sentence if MAIN should be merged into [maneuverToSpeak],
 * or speaks a separate MAIN / HIGH-only REMINDER cue via [VoiceGuidanceManager.speakScheduledLaneCue].
 */
internal fun RahYabViewModel.evaluateScheduledLaneVoiceImpl(
    state: ActiveNavigationState,
    speedMps: Float,
    maneuverToSpeak: Pair<RouteManeuver, String>?
): String? {
    val maneuver = maneuverToSpeak?.first ?: state.currentManeuver ?: return null
    val route = state.route ?: return null
    val s = settings.value
    val useShortCloseTurn = CloseTurnVoicePolicy.shouldUseShortTurnCue(
        route = route,
        maneuver = maneuver,
        hintIdx = state.currentManeuverIndex
    )
    val decision = state.laneDecision?.takeIf { it.maneuverIndex == maneuver.index }
    val timingSpeedMps = if (state.timingLookaheadMeters > 0.0) state.effectiveTimingSpeedMps else speedMps
    val timingDistMeters = state.effectiveTimingDistanceToNextMeters
    val isHighway = maneuver.isHighwayRoad || maneuver.isHighwayExitOrSplit || timingSpeedMps >= 20f
    val hasAddedExitLane = LaneGuidancePrecisionHelper.detectAddedExitLaneWithin700m(
        route = route,
        maneuver = maneuver
    )
    val intermediateSignals = state.turnFocusFinalSignalDistanceBeforeManeuverMeters
        ?.takeIf { it > RouteTrafficSignalMatcher.AT_TARGET_INTERSECTION_RADIUS_METERS }
        ?.let { listOf(it) }
        .orEmpty()

    val sectionProfile = route.laneSectionProfilesByManeuverIndex[maneuver.index]
    val unknownCap = if (sectionProfile?.status == com.example.navigation.LaneWideningStatus.UNKNOWN_BEFORE) {
        com.example.navigation.LaneWideningVoiceHelper.computeUnknownBeforeCapMeters(route, maneuver, isHighway)
    } else null

    val action = laneVoiceCueScheduler.evaluateStep(
        LaneVoiceStepInput(
            routeId = route.id,
            maneuver = maneuver,
            distanceToManeuverMeters = timingDistMeters,
            speedMps = timingSpeedMps,
            isHighway = isHighway,
            decision = decision,
            assumedLane = currentAssumedLane,
            language = s.language,
            spokenLaneEnabled = s.turnFocusShortPhraseEnabled,
            useShortCloseTurn = useShortCloseTurn,
            hasAddedExitLane = hasAddedExitLane,
            stagedAnnouncementStage = maneuverToSpeak?.second,
            intermediateIntersectionDistancesBeforeManeuverMeters = intermediateSignals,
            nowMs = System.currentTimeMillis(),
            sectionProfile = sectionProfile,
            distanceUnit = s.distanceUnit,
            unknownBeforeApproachDrawMeters = unknownCap,
            distanceFromPreviousManeuverMeters = LaneVoiceCueScheduler.computeDistanceFromPreviousManeuverMeters(
                route = route, maneuver = maneuver, hintIdx = state.currentManeuverIndex
            )
        )
    ) ?: return null

    if (action.kind == ScheduledLaneCueKind.MERGE_WITH_ANNOUNCEMENT) {
        com.example.navigation.LaneVoiceLogStore.record(
            maneuverIndex = maneuver.index,
            distanceMeters = state.distanceToNextManeuverMeters,
            speedMps = speedMps,
            phrase = action.phrase,
            confidence = action.confidence,
            assumedLane = action.assumedLane,
            lanesToCross = action.lanesToCross,
            mode = com.example.navigation.LaneVoiceLogStore.MODE_MERGED,
            isWideningCue = action.isWideningCue,
            wideningStatus = sectionProfile?.status,
            wideningDistanceBeforeManeuverMeters = action.wideningDistanceBeforeManeuverMeters
                ?: sectionProfile?.wideningDistanceBeforeManeuverMeters,
            addedSide = sectionProfile?.addedSide,
            plannedStartDistanceMeters = action.effectiveTriggerMeters
        )
        return action.phrase
    }

    val expectedRouteId = route.id
    val expectedManeuverIdx = maneuver.index
    val stageTag = if (action.kind == ScheduledLaneCueKind.REMINDER) "lane_reminder" else "lane_main"
    val spoken = voiceManager.speakScheduledLaneCue(
        phrase = action.phrase,
        language = s.language,
        context = SpeechContextTag(
            routeId = expectedRouteId,
            maneuverIndex = expectedManeuverIdx,
            stage = stageTag
        ),
        isStillValid = {
            val cur = _navigationState.value
            cur.isNavigating &&
                !cur.isRerouting &&
                !cur.isOffRoute &&
                !cur.hasArrived &&
                cur.route?.id == expectedRouteId &&
                cur.currentManeuver?.index == expectedManeuverIdx
        }
    )
    if (spoken) {
        com.example.navigation.LaneVoiceLogStore.record(
            maneuverIndex = maneuver.index,
            distanceMeters = state.distanceToNextManeuverMeters,
            speedMps = speedMps,
            phrase = action.phrase,
            confidence = action.confidence,
            assumedLane = action.assumedLane,
            lanesToCross = action.lanesToCross,
            mode = if (action.kind == ScheduledLaneCueKind.REMINDER) {
                com.example.navigation.LaneVoiceLogStore.MODE_REMINDER
            } else {
                com.example.navigation.LaneVoiceLogStore.MODE_SEPARATE_MAIN
            },
            isWideningCue = action.isWideningCue,
            wideningStatus = sectionProfile?.status,
            wideningDistanceBeforeManeuverMeters = action.wideningDistanceBeforeManeuverMeters
                ?: sectionProfile?.wideningDistanceBeforeManeuverMeters,
            addedSide = sectionProfile?.addedSide,
            plannedStartDistanceMeters = action.effectiveTriggerMeters
        )
        _navigationState.value = _navigationState.value.copy(
            lastSpokenInstruction = action.phrase
        )
    }
    return null
}

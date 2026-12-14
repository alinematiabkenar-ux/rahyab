package com.example.navigation

import com.example.data.preferences.UserSettings
import com.example.data.search.RoadHazardPoint

/**
 * S6: Headless/Android Auto spoken lane & Turn Focus coordinator.
 *
 * Runs the exact same S1–S5 spoken lane pipeline ([LaneVoiceCueBuilder], [AssumedLaneTracker],
 * [LaneVoiceCueScheduler], Turn Focus 3 beeps + immediate MAIN when window reached) whenever
 * navigation runs headlessly in [RahYabNavigationHub] (e.g., Android Auto with phone screen off
 * or MainActivity backgrounded). Never gates voice on phone screen visibility.
 */
class HeadlessLaneVoiceCoordinator(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    val turnFocusTracker = TurnFocusSessionTracker()
    val assumedLaneTracker = AssumedLaneTracker()
    val scheduler = LaneVoiceCueScheduler()
    var currentAssumedLane: AssumedLane = AssumedLane.UNKNOWN
        private set

    data class HeadlessFocusResult(
        val enrichedState: ActiveNavigationState,
        val turnFocusDecision: TurnFocusDecision
    )

    fun reset() {
        turnFocusTracker.reset()
        assumedLaneTracker.reset()
        scheduler.reset()
        currentAssumedLane = AssumedLane.UNKNOWN
    }

    fun evaluateFocusAndLanes(
        state: ActiveNavigationState,
        settings: UserSettings,
        trafficSignals: List<RoadHazardPoint>
    ): HeadlessFocusResult {
        val cfg = TurnFocusConfig(
            enabled = settings.turnFocusModeEnabled,
            beepsEnabled = settings.turnFocusBeepsEnabled,
            cityDistanceMeters = settings.turnFocusCityDistanceMeters.toDouble(),
            highwayDistanceMeters = settings.turnFocusHighwayDistanceMeters.toDouble(),
            wideHighwayEarlierEnabled = settings.turnFocusWideHighwayEarlierEnabled
        )
        val tfDecision = turnFocusTracker.evaluate(
            route = state.route,
            currentManeuverIndex = state.currentManeuverIndex,
            snappedShapeIndex = state.snappedShapeIndex,
            distanceToNextManeuverMeters = state.effectiveTimingDistanceToNextMeters,
            speedMps = state.effectiveTimingSpeedMps,
            travelMode = state.effectiveTravelMode,
            isNavigating = state.isNavigating,
            isOffRoute = state.isOffRoute,
            isRerouting = state.isRerouting,
            hasArrived = state.hasArrived,
            config = cfg,
            snappedLocation = state.snappedLocation,
            gpsAgeMs = state.lastGpsFixAgeMs,
            snappedBearing = state.timingBearingDegrees,
            trafficSignals = trafficSignals,
            timingProgressMeters = state.timingCompensatedProgressMeters.takeIf { state.timingLookaheadMeters > 0.0 }
        )
        val focusM = if (tfDecision.isActive) {
            state.route?.maneuvers?.firstOrNull { it.index == tfDecision.maneuverIndex } ?: state.currentManeuver
        } else null
        val focused = state.copy(
            turnFocusActive = tfDecision.isActive,
            turnFocusCameraActive = tfDecision.isActive,
            turnFocusIsHighway = if (tfDecision.isActive) tfDecision.isHighway else false,
            turnFocusManeuverIndex = if (tfDecision.isActive) tfDecision.maneuverIndex else -1,
            turnFocusTriggerDistanceMeters = if (tfDecision.isActive) tfDecision.triggerDistanceMeters else 0.0,
            turnFocusEnterAnimMs = if (tfDecision.justEntered) tfDecision.recommendedEnterAnimMs else state.turnFocusEnterAnimMs,
            turnFocusClosePair = tfDecision.isActive && tfDecision.closeFollowingTurnDistanceMeters != null,
            turnFocusStage = if (tfDecision.isActive) tfDecision.stage else TurnFocusStage.NONE,
            turnFocusTargetZoom = if (tfDecision.isActive) tfDecision.targetZoom else 0.0,
            turnFocusFinalSignalDistanceBeforeManeuverMeters = if (tfDecision.isActive && tfDecision.matchedSignal.kind != ApproachSignalKind.NONE) {
                tfDecision.matchedSignal.distanceBeforeManeuverMeters
            } else null,
            turnFocusPassedFinalSignal = tfDecision.isActive && tfDecision.matchedSignal.hasPassedSignal
        )
        val displayM = focused.displayedManeuver ?: focusM
        val isDrive = focused.effectiveTravelMode == TravelMode.DRIVE
        val laneDecision = if (focused.isNavigating && isDrive && displayM != null && displayM.lanes.isNotEmpty()) {
            val edgeLanes = focused.route?.let { LaneGuidanceValidator.findApproachEdgeLaneCount(it, displayM) }
            val hasAddedExit = focused.route?.let { LaneGuidancePrecisionHelper.detectAddedExitLaneWithin700m(it, displayM) } ?: false
            LaneGuidanceDecision.evaluate(
                maneuver = displayM,
                edgeLaneCountBeforeManeuver = edgeLanes,
                hasAddedExitLaneWithin700m = hasAddedExit
            )
        } else null
        val enriched = focused.copy(
            showLaneStrip = focused.showLaneStrip ||
                LanePanelVisibilityPolicy.shouldForceLaneStripDuringFocus(focused.turnFocusActive, displayM, laneDecision),
            laneConfidence = laneDecision?.confidence ?: LaneConfidence.HIGH,
            laneConfidenceReasons = laneDecision?.reasons.orEmpty(),
            laneSideHint = laneDecision?.suggestedSide,
            laneDecision = laneDecision
        )
        val curM = enriched.currentManeuver
        val isHwy = isDrive && (curM?.isHighwayRoad == true || curM?.isHighwayExitOrSplit == true || enriched.currentSpeedMps >= 20f)
        currentAssumedLane = if (isDrive) {
            assumedLaneTracker.updateFromNavigationStep(
                route = enriched.route,
                currentManeuverIndex = enriched.currentManeuverIndex,
                snappedShapeIndex = enriched.snappedShapeIndex,
                snappedLocation = enriched.snappedLocation,
                currentDecision = laneDecision,
                isHighway = isHwy,
                isOffRoute = enriched.isOffRoute,
                isRerouting = enriched.isRerouting
            )
        } else AssumedLane.UNKNOWN
        return HeadlessFocusResult(enriched.copy(assumedLane = currentAssumedLane), tfDecision)
    }

    fun dispatchVoiceForStep(
        enriched: ActiveNavigationState,
        tfDecision: TurnFocusDecision,
        maneuverToSpeak: Pair<RouteManeuver, String>?,
        settings: UserSettings,
        voiceManager: VoiceGuidanceManager,
        currentStateProvider: () -> ActiveNavigationState
    ) {
        val route = enriched.route ?: return
        val isDrive = enriched.effectiveTravelMode == TravelMode.DRIVE
        if (tfDecision.justEnded && !tfDecision.isActive) {
            voiceManager.cancelTurnFocusBeeps()
        } else if (tfDecision.justEntered && tfDecision.shouldBeep) {
            val expectedRouteId = route.id
            val expectedMIdx = tfDecision.maneuverIndex
            val isStillValid: () -> Boolean = {
                val cur = currentStateProvider()
                cur.isNavigating && !cur.isRerouting && !cur.isOffRoute && !cur.hasArrived &&
                    cur.route?.id == expectedRouteId &&
                    (cur.activeTurnFocusManeuver?.index ?: cur.currentManeuver?.index) == expectedMIdx
            }
            voiceManager.playTurnFocusBeeps(
                language = settings.language,
                speakShortPhrase = settings.turnFocusShortPhraseEnabled,
                context = SpeechContextTag(expectedRouteId, expectedMIdx, "turn_focus"),
                isStillValid = isStillValid,
                phraseProvider = {
                    val cur = currentStateProvider()
                    val m = cur.activeTurnFocusManeuver ?: cur.currentManeuver
                    if (!settings.turnFocusShortPhraseEnabled || !isStillValid() || m == null ||
                        CloseTurnVoicePolicy.shouldUseShortTurnCue(cur.route, m, cur.currentManeuverIndex)
                    ) {
                        null
                    } else {
                        val dec = cur.laneDecision?.takeIf { it.maneuverIndex == m.index }
                            ?: LaneGuidanceDecision.evaluate(m)
                        val curSpeed = cur.effectiveTimingSpeedMps
                        val curDist = cur.effectiveTimingDistanceToNextMeters
                        val isHwy = cur.turnFocusIsHighway || m.isHighwayRoad || m.isHighwayExitOrSplit || curSpeed >= 20f
                        val signals = cur.turnFocusFinalSignalDistanceBeforeManeuverMeters
                            ?.takeIf { it > RouteTrafficSignalMatcher.AT_TARGET_INTERSECTION_RADIUS_METERS }
                            ?.let { listOf(it) }.orEmpty()
                        val result = LaneWideningVoiceHelper.resolveTurnFocusPostBeepPhrase(
                            route = cur.route,
                            maneuver = m,
                            distanceToManeuverMeters = curDist,
                            speedMps = curSpeed,
                            isHighway = isHwy,
                            decision = dec,
                            assumedLane = currentAssumedLane,
                            intermediateSignalDistances = signals,
                            scheduler = scheduler,
                            unit = settings.distanceUnit,
                            language = settings.language
                        )
                        val phrase = result.phrase
                        if (!phrase.isNullOrBlank() && result.consumesMainCue) {
                            val now = clockMs()
                            scheduler.markMainSpokenExternally(m.index, phrase, now)
                            val targets = LaneVoiceCueBuilder.resolveUsableTargetIndices(dec)
                            val cross = LaneVoiceCueScheduler.computeLanesToCross(targets, dec.slots.size, currentAssumedLane)
                            val prof = cur.route?.laneSectionProfilesByManeuverIndex?.get(m.index)
                            LaneVoiceLogStore.record(
                                m.index, cur.distanceToNextManeuverMeters, cur.currentSpeedMps, phrase,
                                dec.confidence, currentAssumedLane, cross, LaneVoiceLogStore.MODE_TURN_FOCUS, now,
                                isWideningCue = result.isWideningCue,
                                wideningStatus = prof?.status,
                                wideningDistanceBeforeManeuverMeters = prof?.wideningDistanceBeforeManeuverMeters,
                                addedSide = prof?.addedSide
                            )
                        }
                        phrase
                    }
                },
                onAllBeepsFinished = {}
            )
        }

        val targetM = maneuverToSpeak?.first ?: enriched.currentManeuver
        val mergedLaneSentence = if (isDrive && targetM != null) {
            val shortTurn = CloseTurnVoicePolicy.shouldUseShortTurnCue(route, targetM, enriched.currentManeuverIndex)
            val dec = enriched.laneDecision?.takeIf { it.maneuverIndex == targetM.index }
            val timingSpeed = enriched.effectiveTimingSpeedMps
            val timingDist = enriched.effectiveTimingDistanceToNextMeters
            val isHwy = targetM.isHighwayRoad || targetM.isHighwayExitOrSplit || timingSpeed >= 20f
            val hasAddedExit = LaneGuidancePrecisionHelper.detectAddedExitLaneWithin700m(route, targetM)
            val signals = enriched.turnFocusFinalSignalDistanceBeforeManeuverMeters
                ?.takeIf { it > RouteTrafficSignalMatcher.AT_TARGET_INTERSECTION_RADIUS_METERS }
                ?.let { listOf(it) }.orEmpty()
            val profile = route.laneSectionProfilesByManeuverIndex[targetM.index]
            val unknownCap = if (profile?.status == LaneWideningStatus.UNKNOWN_BEFORE) {
                LaneWideningVoiceHelper.computeUnknownBeforeCapMeters(route, targetM, isHwy)
            } else null
            val action = scheduler.evaluateStep(
                LaneVoiceStepInput(
                    routeId = route.id,
                    maneuver = targetM,
                    distanceToManeuverMeters = timingDist,
                    speedMps = timingSpeed,
                    isHighway = isHwy,
                    decision = dec,
                    assumedLane = currentAssumedLane,
                    language = settings.language,
                    spokenLaneEnabled = settings.turnFocusShortPhraseEnabled,
                    useShortCloseTurn = shortTurn,
                    hasAddedExitLane = hasAddedExit,
                    stagedAnnouncementStage = maneuverToSpeak?.second,
                    intermediateIntersectionDistancesBeforeManeuverMeters = signals,
                    nowMs = clockMs(),
                    sectionProfile = profile,
                    distanceUnit = settings.distanceUnit,
                    unknownBeforeApproachDrawMeters = unknownCap,
                    distanceFromPreviousManeuverMeters = LaneVoiceCueScheduler.computeDistanceFromPreviousManeuverMeters(
                        route = route, maneuver = targetM, hintIdx = enriched.currentManeuverIndex
                    )
                )
            )
            when (action?.kind) {
                ScheduledLaneCueKind.MERGE_WITH_ANNOUNCEMENT -> {
                    LaneVoiceLogStore.record(
                        targetM.index, enriched.distanceToNextManeuverMeters, enriched.currentSpeedMps,
                        action.phrase, action.confidence, action.assumedLane, action.lanesToCross,
                        LaneVoiceLogStore.MODE_MERGED, clockMs(),
                        isWideningCue = action.isWideningCue,
                        wideningStatus = profile?.status,
                        wideningDistanceBeforeManeuverMeters = action.wideningDistanceBeforeManeuverMeters
                            ?: profile?.wideningDistanceBeforeManeuverMeters,
                        addedSide = profile?.addedSide,
                        plannedStartDistanceMeters = action.effectiveTriggerMeters
                    )
                    action.phrase
                }
                ScheduledLaneCueKind.SEPARATE_MAIN, ScheduledLaneCueKind.REMINDER -> {
                    val stageTag = if (action.kind == ScheduledLaneCueKind.REMINDER) "lane_reminder" else "lane_main"
                    val spoken = voiceManager.speakScheduledLaneCue(
                        phrase = action.phrase,
                        language = settings.language,
                        context = SpeechContextTag(route.id, targetM.index, stageTag),
                        isStillValid = {
                            val cur = currentStateProvider()
                            cur.isNavigating && !cur.isRerouting && !cur.isOffRoute && !cur.hasArrived &&
                                cur.route?.id == route.id && cur.currentManeuver?.index == targetM.index
                        }
                    )
                    if (spoken) {
                        LaneVoiceLogStore.record(
                            targetM.index, enriched.distanceToNextManeuverMeters, enriched.currentSpeedMps,
                            action.phrase, action.confidence, action.assumedLane, action.lanesToCross,
                            if (action.kind == ScheduledLaneCueKind.REMINDER) LaneVoiceLogStore.MODE_REMINDER else LaneVoiceLogStore.MODE_SEPARATE_MAIN,
                            clockMs(),
                            isWideningCue = action.isWideningCue,
                            wideningStatus = profile?.status,
                            wideningDistanceBeforeManeuverMeters = action.wideningDistanceBeforeManeuverMeters
                                ?: profile?.wideningDistanceBeforeManeuverMeters,
                            addedSide = profile?.addedSide,
                            plannedStartDistanceMeters = action.effectiveTriggerMeters
                        )
                    }
                    null
                }
                null -> null
            }
        } else null

        maneuverToSpeak?.let { (m, stage) ->
            val shortTurn = CloseTurnVoicePolicy.shouldUseShortTurnCue(route, m, enriched.currentManeuverIndex)
            val nextFollowUp = CloseTurnVoicePolicy.filterSpokenFollowUpManeuver(
                route, m, enriched.currentManeuverIndex,
                ManeuverTimingPlanner.findBackToBackFollowUp(route, enriched.currentManeuverIndex, enriched.currentSpeedMps)
            )
            val dec = if (shortTurn) null else enriched.laneDecision?.takeIf { it.maneuverIndex == m.index }
            val mProfile = route.laneSectionProfilesByManeuverIndex[m.index]
            val mIsHwy = m.isHighwayRoad || m.isHighwayExitOrSplit || enriched.currentSpeedMps >= 20f
            val mUnknownCap = if (mProfile?.status == LaneWideningStatus.UNKNOWN_BEFORE) {
                LaneWideningVoiceHelper.computeUnknownBeforeCapMeters(route, m, mIsHwy)
            } else null
            voiceManager.speakManeuver(
                maneuver = m,
                distanceMeters = enriched.distanceToNextManeuverMeters,
                unit = settings.distanceUnit,
                language = settings.language,
                announcementStage = stage,
                includeLaneGuidance = !shortTurn && isDrive && settings.turnFocusShortPhraseEnabled,
                nextManeuver = nextFollowUp,
                laneDecision = dec,
                routeId = route.id,
                useShortCloseTurn = shortTurn,
                isStillValid = {
                    val cur = currentStateProvider()
                    cur.isNavigating && !cur.isRerouting && cur.route?.id == route.id && cur.currentManeuver?.index == m.index
                },
                mergedLaneSentence = mergedLaneSentence,
                sectionProfile = mProfile,
                speedMps = enriched.currentSpeedMps,
                isHighway = mIsHwy,
                unknownBeforeApproachDrawMeters = mUnknownCap
            )
        }
    }
}

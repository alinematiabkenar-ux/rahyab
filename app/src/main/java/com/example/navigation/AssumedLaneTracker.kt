package com.example.navigation

/**
 * S2: Estimated current lane position derived strictly from the previous completed maneuver
 * (never claimed from raw GPS). Used ONLY to choose the spoken verb ("Stay in" / "Move to" / "Use")
 * and to refine `lanesToCross` in [LaneVoiceCueScheduler].
 */
enum class AssumedLane {
    UNKNOWN,
    LEFTMOST,
    RIGHTMOST,
    MIDDLE;

    fun laneIndexFor(totalLanes: Int): Int? {
        if (totalLanes < 2) return null
        return when (this) {
            UNKNOWN -> null
            LEFTMOST -> 0
            RIGHTMOST -> totalLanes - 1
            MIDDLE -> if (totalLanes >= 3) totalLanes / 2 else null
        }
    }
}

class AssumedLaneTracker {

    private var currentAssumed: AssumedLane = AssumedLane.UNKNOWN
    private var setAtProgressMeters: Double = 0.0
    private var setOnHighway: Boolean = false
    private var trackedRouteId: String? = null
    private var lastObservedManeuverIdx: Int = -1
    private var lastObservedDecision: LaneGuidanceDecision? = null

    fun reset() {
        currentAssumed = AssumedLane.UNKNOWN
        setAtProgressMeters = 0.0
        setOnHighway = false
        trackedRouteId = null
        lastObservedManeuverIdx = -1
        lastObservedDecision = null
    }

    fun onReroute() = reset()

    fun current(progressMeters: Double, isHighway: Boolean): AssumedLane {
        if (currentAssumed == AssumedLane.UNKNOWN) return AssumedLane.UNKNOWN
        val traveled = progressMeters - setAtProgressMeters
        val expiryMeters = if (isHighway || setOnHighway) HIGHWAY_EXPIRY_METERS else CITY_EXPIRY_METERS
        if (traveled > expiryMeters || traveled < -25.0) {
            currentAssumed = AssumedLane.UNKNOWN
        }
        return currentAssumed
    }

    /**
     * Records completion of [completedManeuver] at [progressMeters] along the route and updates
     * the estimated current lane according to S2 rules.
     */
    fun onManeuverCompleted(
        completedManeuver: RouteManeuver,
        completedDecision: LaneGuidanceDecision?,
        nextRoadLaneCount: Int?,
        progressMeters: Double,
        isHighway: Boolean
    ): AssumedLane {
        val nextAssumed = resolvePostManeuverAssumedLane(
            completedManeuver = completedManeuver,
            completedDecision = completedDecision,
            nextRoadLaneCount = nextRoadLaneCount
        )
        currentAssumed = nextAssumed
        setAtProgressMeters = progressMeters
        setOnHighway = isHighway
        return currentAssumed
    }

    fun updateFromNavigationStep(
        route: OfflineRoute?,
        currentManeuverIndex: Int,
        snappedShapeIndex: Int,
        snappedLocation: LatLon?,
        currentDecision: LaneGuidanceDecision?,
        isHighway: Boolean,
        isOffRoute: Boolean,
        isRerouting: Boolean
    ): AssumedLane {
        if (route == null || isRerouting || isOffRoute) {
            if (isRerouting || route == null) reset()
            return AssumedLane.UNKNOWN
        }
        if (trackedRouteId != route.id) {
            reset()
            trackedRouteId = route.id
        }
        val progressMeters = if (snappedLocation != null && route.shape.isNotEmpty()) {
            NavigationGeometryHelper.progressAlongRouteMeters(route.shape, snappedLocation, snappedShapeIndex)
        } else {
            NavigationGeometryHelper.vertexProgressMeters(route.shape, snappedShapeIndex)
        }

        if (lastObservedManeuverIdx in route.maneuvers.indices && currentManeuverIndex > lastObservedManeuverIdx) {
            val completed = route.maneuvers[lastObservedManeuverIdx]
            val nextM = route.maneuvers.getOrNull(currentManeuverIndex)
            val nextEdgeCount = route.edgeLaneCountsByShapeIndex[snappedShapeIndex]
                ?: nextM?.lanes?.size?.takeIf { it > 0 }
                ?: nextM?.laneCount?.takeIf { it > 0 }
            onManeuverCompleted(
                completedManeuver = completed,
                completedDecision = lastObservedDecision?.takeIf { it.maneuverIndex == completed.index },
                nextRoadLaneCount = nextEdgeCount,
                progressMeters = progressMeters,
                isHighway = isHighway
            )
            lastObservedDecision = null
        }

        lastObservedManeuverIdx = currentManeuverIndex
        val activeManeuver = route.maneuvers.getOrNull(currentManeuverIndex)
        if (activeManeuver != null && currentDecision != null && currentDecision.maneuverIndex == activeManeuver.index) {
            lastObservedDecision = currentDecision
        }
        return current(progressMeters, isHighway)
    }

    companion object {
        const val HIGHWAY_EXPIRY_METERS = 800.0
        const val CITY_EXPIRY_METERS = 400.0

        fun resolveVerb(
            assumedLane: AssumedLane,
            targetIndices: List<Int>,
            totalLanes: Int
        ): LaneVoiceVerb {
            if (assumedLane == AssumedLane.UNKNOWN || targetIndices.isEmpty() || totalLanes < 2) {
                return LaneVoiceVerb.USE
            }
            val idx = assumedLane.laneIndexFor(totalLanes) ?: return LaneVoiceVerb.USE
            return if (idx in targetIndices) LaneVoiceVerb.STAY_IN else LaneVoiceVerb.MOVE_TO
        }

        fun resolvePostManeuverAssumedLane(
            completedManeuver: RouteManeuver,
            completedDecision: LaneGuidanceDecision?,
            nextRoadLaneCount: Int?
        ): AssumedLane {
            return when (completedManeuver.type) {
                ManeuverType.RIGHT,
                ManeuverType.SHARP_RIGHT,
                ManeuverType.SLIGHT_RIGHT,
                ManeuverType.EXIT_RIGHT,
                ManeuverType.RAMP_RIGHT -> AssumedLane.RIGHTMOST

                ManeuverType.EXIT_LEFT,
                ManeuverType.RAMP_LEFT -> AssumedLane.LEFTMOST

                ManeuverType.LEFT,
                ManeuverType.SHARP_LEFT,
                ManeuverType.SLIGHT_LEFT -> {
                    // Assume leftmost lane only when turning onto a road with 2+ lanes in our direction
                    if (nextRoadLaneCount == null || nextRoadLaneCount >= 2) {
                        AssumedLane.LEFTMOST
                    } else {
                        AssumedLane.UNKNOWN
                    }
                }

                ManeuverType.MERGE -> {
                    assumedFromFollowedAdvice(completedDecision) ?: run {
                        val instr = completedManeuver.instructionEn.lowercase()
                        if (instr.contains("left")) AssumedLane.LEFTMOST else AssumedLane.RIGHTMOST
                    }
                }

                ManeuverType.ROUNDABOUT,
                ManeuverType.U_TURN_LEFT,
                ManeuverType.U_TURN_RIGHT,
                ManeuverType.DEPART,
                ManeuverType.ARRIVE,
                ManeuverType.ARRIVE_LEFT,
                ManeuverType.ARRIVE_RIGHT -> AssumedLane.UNKNOWN

                else -> assumedFromFollowedAdvice(completedDecision) ?: AssumedLane.UNKNOWN
            }
        }

        private fun assumedFromFollowedAdvice(decision: LaneGuidanceDecision?): AssumedLane? {
            if (decision == null ||
                decision.confidence == LaneConfidence.LOW ||
                !decision.hasActionableLaneGuidance ||
                decision.shouldSkipLaneChangeInstruction
            ) {
                return null
            }
            val totalLanes = decision.slots.size
            val targets = LaneVoiceCueBuilder.resolveUsableTargetIndices(decision)
            if (totalLanes < 2 || targets.isEmpty() || targets.size >= totalLanes) return null
            return when {
                targets.first() == 0 && targets.last() < totalLanes - 1 -> AssumedLane.LEFTMOST
                targets.last() == totalLanes - 1 && targets.first() > 0 -> AssumedLane.RIGHTMOST
                targets.size == 1 && totalLanes % 2 == 1 && targets.first() == totalLanes / 2 -> AssumedLane.MIDDLE
                else -> when (LaneVoiceCueBuilder.resolveTargetBlockSide(targets, totalLanes)) {
                    LaneTargetSide.LEFT -> AssumedLane.LEFTMOST
                    LaneTargetSide.RIGHT -> AssumedLane.RIGHTMOST
                    LaneTargetSide.MIDDLE -> AssumedLane.MIDDLE
                    null -> null
                }
            }
        }
    }
}

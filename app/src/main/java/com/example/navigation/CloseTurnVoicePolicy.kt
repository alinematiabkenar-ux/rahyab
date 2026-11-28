package com.example.navigation

import com.example.i18n.AppLanguage

/**
 * Policy for short spoken directions on closely spaced left and right turns.
 *
 * When a qualifying left or right turn follows the preceding turn by at most
 * [MAX_SHORT_TURN_CONNECTING_METERS] (100 m) measured along the active route
 * between the preceding turn and the target turn (NOT live distance to the turn),
 * RahYab speaks one concise turn direction ("به چپ بپیچید", "به راست بپیچید",
 * "Turn left", or "Turn right") omitting street name, distance, lane clause,
 * introductory wording, and back-to-back follow-up wording.
 */
object CloseTurnVoicePolicy {

    const val MAX_SHORT_TURN_CONNECTING_METERS = 100.0

    fun isQualifyingLeftTurn(type: ManeuverType): Boolean = when (type) {
        ManeuverType.LEFT,
        ManeuverType.SLIGHT_LEFT,
        ManeuverType.SHARP_LEFT -> true
        else -> false
    }

    fun isQualifyingRightTurn(type: ManeuverType): Boolean = when (type) {
        ManeuverType.RIGHT,
        ManeuverType.SLIGHT_RIGHT,
        ManeuverType.SHARP_RIGHT -> true
        else -> false
    }

    fun isQualifyingLeftOrRightTurn(maneuver: RouteManeuver): Boolean {
        if (maneuver.isHighwayExitOrSplit) return false
        return isQualifyingLeftTurn(maneuver.type) || isQualifyingRightTurn(maneuver.type)
    }

    /**
     * Finds the preceding turn maneuver before [upcomingManeuverIdx], skipping straight
     * continuations. Returns `null` when no preceding turn exists (e.g. only [ManeuverType.DEPART]
     * precedes the target turn).
     */
    fun findPrecedingTurnIndex(route: OfflineRoute?, upcomingManeuverIdx: Int): Int? {
        if (route == null || upcomingManeuverIdx <= 0 || upcomingManeuverIdx !in route.maneuvers.indices) {
            return null
        }
        var idx = upcomingManeuverIdx - 1
        while (idx >= 0) {
            val candidate = route.maneuvers[idx]
            when (candidate.type) {
                ManeuverType.STRAIGHT -> idx -= 1
                ManeuverType.DEPART -> return null
                else -> return idx
            }
        }
        return null
    }

    /**
     * Measures the connecting street segment distance in meters along the active route
     * from the preceding turn to the target turn at [upcomingManeuverIdx].
     * Returns `null` when there is no preceding turn.
     */
    fun connectingSegmentLengthMeters(route: OfflineRoute?, upcomingManeuverIdx: Int): Double? {
        if (route == null || upcomingManeuverIdx !in route.maneuvers.indices) return null
        val precedingIdx = findPrecedingTurnIndex(route, upcomingManeuverIdx) ?: return null
        val preceding = route.maneuvers[precedingIdx]
        val target = route.maneuvers[upcomingManeuverIdx]

        val shapeDist = if (route.shape.size >= 2 &&
            preceding.beginShapeIndex in route.shape.indices &&
            target.beginShapeIndex in route.shape.indices &&
            target.beginShapeIndex > preceding.beginShapeIndex
        ) {
            TurnFocusPlanner.distanceAlongShape(route.shape, preceding.beginShapeIndex, target.beginShapeIndex)
        } else {
            0.0
        }
        if (shapeDist > 0.1) return shapeDist

        var summedLength = 0.0
        for (i in precedingIdx until upcomingManeuverIdx) {
            summedLength += route.maneuvers[i].lengthMeters.coerceAtLeast(0.0)
        }
        return summedLength.takeIf { it > 0.1 }
    }

    fun resolveManeuverListIndex(route: OfflineRoute?, maneuver: RouteManeuver, hintIdx: Int = -1): Int {
        if (route == null) return -1
        if (hintIdx in route.maneuvers.indices && route.maneuvers[hintIdx].index == maneuver.index) {
            return hintIdx
        }
        val byIndex = route.maneuvers.indexOfFirst { it.index == maneuver.index }
        if (byIndex != -1) return byIndex
        return route.maneuvers.indexOfFirst {
            it.beginShapeIndex == maneuver.beginShapeIndex && it.type == maneuver.type
        }
    }

    /**
     * Returns true iff [upcomingManeuverIdx] is a qualifying left/right turn whose connecting
     * street segment from the preceding turn along the active route is `<= 100.0 m`.
     */
    fun shouldUseShortTurnCue(route: OfflineRoute?, upcomingManeuverIdx: Int): Boolean {
        if (route == null || upcomingManeuverIdx !in route.maneuvers.indices) return false
        val target = route.maneuvers[upcomingManeuverIdx]
        if (!isQualifyingLeftOrRightTurn(target)) return false
        val connectingMeters = connectingSegmentLengthMeters(route, upcomingManeuverIdx) ?: return false
        return connectingMeters <= MAX_SHORT_TURN_CONNECTING_METERS
    }

    fun shouldUseShortTurnCue(route: OfflineRoute?, maneuver: RouteManeuver, hintIdx: Int = -1): Boolean {
        val listIdx = resolveManeuverListIndex(route, maneuver, hintIdx)
        return if (listIdx >= 0) shouldUseShortTurnCue(route, listIdx) else false
    }

    /**
     * Filters a candidate back-to-back follow-up maneuver for spoken instructions.
     * If either the current maneuver OR the follow-up maneuver qualifies for its own
     * short close-turn cue (`<= 100 m` along the active route), returns `null` so the
     * preceding instruction omits the follow-up clause across both advance and final stages.
     */
    fun filterSpokenFollowUpManeuver(
        route: OfflineRoute?,
        currentManeuver: RouteManeuver,
        currentHintIdx: Int,
        candidateFollowUp: RouteManeuver?
    ): RouteManeuver? {
        if (candidateFollowUp == null) return null
        if (shouldUseShortTurnCue(route, currentManeuver, currentHintIdx)) return null
        val followUpHintIdx = if (currentHintIdx >= 0) currentHintIdx + 1 else -1
        if (shouldUseShortTurnCue(route, candidateFollowUp, followUpHintIdx)) return null
        return candidateFollowUp
    }

    /**
     * Returns the exact concise spoken phrase for a closely spaced left or right turn:
     * - Persian: `"به چپ بپیچید"` or `"به راست بپیچید"`
     * - English: `"Turn left"` or `"Turn right"`
     */
    fun formatShortTurnPhrase(type: ManeuverType, language: AppLanguage): String? = when {
        isQualifyingLeftTurn(type) -> if (language == AppLanguage.PERSIAN) "به چپ بپیچید" else "Turn left"
        isQualifyingRightTurn(type) -> if (language == AppLanguage.PERSIAN) "به راست بپیچید" else "Turn right"
        else -> null
    }
}

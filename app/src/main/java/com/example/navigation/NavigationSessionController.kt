package com.example.navigation

import com.example.data.local.UserReportEntity
import com.example.data.preferences.UserSettings
import com.example.data.search.RoadHazardPoint
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import kotlin.math.max

/**
 * Pure turn-by-turn navigation session calculator (map matching, off-route, voice timing,
 * lane & junction preview, speed limit, road alerts, and simulation delegation).
 */
class NavigationSessionController {

    private val missedExitDetector = MissedExitDetector()
    private val lastSpokenAlertIds = mutableSetOf<String>()
    private val spokenFreeDriveCameraIds = mutableSetOf<String>()
    private val spokenStagesByManeuver = mutableMapOf<Int, MutableSet<String>>()
    private val previousDistByManeuver = mutableMapOf<Int, Double>()
    private val previousSignalPassedByManeuver = mutableMapOf<Int, Boolean>()
    private val displayedJunctionManeuverIndices = mutableSetOf<Int>()
    private var trackedRouteId: String? = null
    private var lastSpokenManeuverIndex: Int = -1
    private var lastSpokenManeuverTimeMs: Long = 0L
    private val travelModeEtaAdjuster = TravelModeEtaAdjuster()
    private val routeEtaEstimator = RouteEtaEstimator()
    private val motionState = MotionState()
    private val hazardCorridorCache = RouteHazardCorridorIndex.Cache()
    private val routeSnapTracker = RouteSnapTracker()

    fun reset() {
        missedExitDetector.reset(); ExitGoreCueDiagnosticsStore.clear()
        lastSpokenAlertIds.clear(); spokenFreeDriveCameraIds.clear()
        spokenStagesByManeuver.clear(); previousDistByManeuver.clear(); previousSignalPassedByManeuver.clear()
        displayedJunctionManeuverIndices.clear()
        trackedRouteId = null; lastSpokenManeuverIndex = -1; lastSpokenManeuverTimeMs = 0L
        travelModeEtaAdjuster.reset(); routeEtaEstimator.reset()
        motionState.reset(); hazardCorridorCache.clear(); routeSnapTracker.reset()
    }

    /**
     * Records that an external navigation prompt (such as initial route departure or reroute
     * announcement) was just spoken so an immediate follow-up maneuver prompt waits briefly
     * instead of interrupting it at the exact same moment.
     */
    fun markExternalPromptSpoken(timestampMs: Long = System.currentTimeMillis()) {
        lastSpokenManeuverIndex = EXTERNAL_PROMPT_MANEUVER_INDEX
        lastSpokenManeuverTimeMs = timestampMs
    }

    /**
     * Releases a maneuver stage if TTS failed or was not ready before playback actually started,
     * allowing a timely retry on a subsequent navigation update without permanently consuming it.
     */
    fun releaseUnspokenStage(routeId: String?, maneuverIndex: Int, stage: String) {
        if (routeId != null && trackedRouteId != null && routeId != trackedRouteId) return
        spokenStagesByManeuver[maneuverIndex]?.remove(stage)
    }

    data class UpdateResult(
        val state: ActiveNavigationState,
        val shouldReroute: Boolean,
        val maneuverToSpeak: Pair<RouteManeuver, String>? = null,
        val alertToSpeak: AheadAlert? = null,
        val triggerOverspeedChime: Boolean = false
    )

    data class SnapProjection(
        val point: LatLon,
        val segmentIndex: Int,
        val distanceMeters: Double,
        val roadBearing: Float
    )

    data class SimulationStepBatchResult(
        val state: ActiveNavigationState,
        val shouldReroute: Boolean,
        val latestManeuverToSpeak: Pair<RouteManeuver, String>? = null,
        val latestAlertToSpeak: AheadAlert? = null,
        val triggerOverspeedChime: Boolean = false,
        val finalSimClockMs: Long = 0L,
        val allTriggeredManeuvers: List<Pair<RouteManeuver, String>> = emptyList(),
        val allTriggeredAlerts: List<AheadAlert> = emptyList()
    )

    fun processGpsFix(
        currentState: ActiveNavigationState,
        fix: GpsFix,
        dbHazards: List<RoadHazardPoint>,
        userReports: List<UserReportEntity>,
        unit: DistanceUnit,
        language: AppLanguage,
        speedAudioEnabled: Boolean,
        settings: UserSettings = UserSettings(language = language, distanceUnit = unit, speedWarningAudioEnabled = speedAudioEnabled),
        fraCrossings: List<com.example.data.packs.FraCrossingRecord> = emptyList(),
        hpmsFallbackSpeedMph: Int? = null,
        nowMs: Long = System.currentTimeMillis()
    ): UpdateResult {
        val route = currentState.route ?: return UpdateResult(currentState, shouldReroute = false)
        if (route.shape.isEmpty() || route.maneuvers.isEmpty()) {
            return UpdateResult(currentState, shouldReroute = false)
        }

        if (trackedRouteId != route.id) {
            missedExitDetector.resetTrackersOnly()
            ExitGoreCueDiagnosticsStore.clear()
            spokenStagesByManeuver.clear(); previousDistByManeuver.clear(); previousSignalPassedByManeuver.clear()
            displayedJunctionManeuverIndices.clear()
            trackedRouteId = route.id; lastSpokenManeuverIndex = -1; lastSpokenManeuverTimeMs = 0L
            travelModeEtaAdjuster.reset(); routeEtaEstimator.reset()
            motionState.reset(); hazardCorridorCache.clear(); routeSnapTracker.reset()
        }

        val geoIndex = route.geoIndex
        // 1. Accuracy-aware forward-window map matching (with 3-fix whole-route fallback & 5 m tie-breaker)
        val snap = routeSnapTracker.snap(
            route = route, fix = fix,
            speedMps = currentState.smoothedSpeedMps.takeIf { it > 0f } ?: fix.speedMps, nowMs = nowMs
        )
        val bestIdx = snap.segmentIndex
        val bestDist = snap.distanceMeters

        val mode = currentState.effectiveTravelMode
        val isDrive = mode == TravelMode.DRIVE
        val isWalk = mode == TravelMode.WALK
        val now = nowMs
        val gpsFixAgeMs = if (fix.timestampMs > 0L && now >= fix.timestampMs && (now - fix.timestampMs) <= 30_000L) {
            (now - fix.timestampMs).coerceAtMost(15_000L)
        } else 0L

        // Only snap position/bearing to the route when within 30 meters; otherwise show real GPS position
        val shouldSnapToRoute = bestDist <= 30.0
        val snappedLoc = if (shouldSnapToRoute) snap.point else LatLon(fix.lat, fix.lon)
        val snappedBearing = if (shouldSnapToRoute) snap.roadBearing else fix.bearing

        // 2. Determine upcoming maneuver (with GPS jitter guard so stopped/slow jitter never bounces backward)
        var upcomingManeuverIdx = route.maneuvers.indexOfFirst { it.beginShapeIndex > bestIdx }
        if (upcomingManeuverIdx == -1) {
            upcomingManeuverIdx = route.maneuvers.lastIndex
        }
        if (currentState.route?.id == route.id &&
            upcomingManeuverIdx < currentState.currentManeuverIndex &&
            currentState.currentManeuverIndex in route.maneuvers.indices
        ) {
            val prevActive = route.maneuvers[currentState.currentManeuverIndex]
            val regressDist = if (bestIdx < prevActive.beginShapeIndex) {
                geoIndex.distanceBetweenVertices(bestIdx, prevActive.beginShapeIndex)
            } else 0.0
            if (fix.speedMps < 2.5f || regressDist < 35.0) {
                upcomingManeuverIdx = currentState.currentManeuverIndex
            }
        }
        val upcomingManeuver = route.maneuvers[upcomingManeuverIdx]

        // 3. Off-route & A6 missed-exit / wrong-branch detection (rules a, b, c + 48 m / 30 m fallback + 12 s cooldown)
        val vehicleProgressMeters = geoIndex.progressMeters(bestIdx, snap.point)
        val motion = motionState.update(
            fix = fix,
            rawProgressMeters = vehicleProgressMeters,
            routeBearingDegrees = snap.roadBearing,
            geoIndex = geoIndex,
            nowMs = now
        )
        val timingSpeedMps = motion.smoothedSpeedMps
        val offRouteEval = missedExitDetector.evaluate(
            route = route,
            previousState = currentState,
            fix = fix,
            snap = snap,
            upcomingManeuverIdx = upcomingManeuverIdx,
            vehicleProgressMeters = vehicleProgressMeters,
            mode = mode,
            nowMs = now
        )
        val isOffRouteNow = offRouteEval.isOffRouteNow
        val shouldReroute = offRouteEval.shouldReroute

        // 4. Distance & pace-adjusted RouteGeoIndex ETA (exits/ramps measured to exact gore point)
        val upcomingTargetShapeIdx = ExitGoreTimingHelper.effectiveTargetShapeIndex(upcomingManeuver, route.shape.size)
        val distToNextManeuver = ExitGoreTimingHelper.distanceToManeuverTargetMeters(
            geoIndex, snappedLoc, bestIdx, upcomingManeuver
        )
        val timingDistToNext = motion.compensatedDistanceToVertex(geoIndex, upcomingTargetShapeIdx)
        val remainingDistance = geoIndex.remainingDistanceMeters(bestIdx, snappedLoc)
        val eventTimeMs = if (fix.timestampMs > 0L) fix.timestampMs else now
        val (remainingTime, timeToNext) = if (isDrive) {
            val eta = routeEtaEstimator.update(
                routeId = route.id, geoIndex = geoIndex, progressMeters = vehicleProgressMeters,
                upcomingTargetVertexIdx = upcomingTargetShapeIdx, speedMps = timingSpeedMps, eventTimeMs = eventTimeMs
            )
            eta.remainingTimeSeconds to eta.timeToNextManeuverSeconds
        } else {
            val baselineRem = geoIndex.expectedRemainingTimeSeconds(vehicleProgressMeters)
            val adjRem = max(10.0, travelModeEtaAdjuster.adjustRemainingTimeSeconds(
                mode, baselineRem, route.distanceMeters, route.durationSeconds, timingSpeedMps, eventTimeMs
            ))
            val nextT = geoIndex.expectedTimeBetween(vehicleProgressMeters, geoIndex.vertexProgressMeters(upcomingTargetShapeIdx))
            adjRem to nextT
        }

        // 5. Arrival check (<=15 m WALK, <=20 m BIKE, <35 m DRIVE)
        val destPoint = route.shape.last()
        val distToDest = GeoMath.haversineMeters(
            snappedLoc.lat, snappedLoc.lon, destPoint.lat, destPoint.lon
        )
        val hasArrived = when (mode) {
            TravelMode.WALK -> distToDest <= 15.0
            TravelMode.BIKE -> distToDest <= 20.0
            TravelMode.DRIVE -> distToDest < 35.0 && remainingDistance < 60.0
        }

        // 6. Speed-aware & road-class-aware voice timing using MotionState smoothed speed & latency lookahead
        val upcomingProgressMeters = geoIndex.vertexProgressMeters(upcomingTargetShapeIdx)
        val isUpcomingAlreadyPassed = vehicleProgressMeters > upcomingProgressMeters + 1.0
        val timingIsUpcomingAlreadyPassed = motion.compensatedProgressMeters > upcomingProgressMeters + 1.0
        val isHighway = isDrive && (upcomingManeuver.isHighwayRoad || timingSpeedMps >= 20f)
        val approachManeuver = route.maneuvers.getOrNull(upcomingManeuverIdx - 1)
        val spokenForManeuver = spokenStagesByManeuver.getOrPut(upcomingManeuver.index) { mutableSetOf() }
        val prevDistForManeuver = previousDistByManeuver[upcomingManeuver.index]
        val prevSignalPassed = previousSignalPassedByManeuver[upcomingManeuver.index]
        val voiceTrigger = NavigationVoiceTriggerPolicy.evaluateVoiceTrigger(
            hasArrived = hasArrived || bestDist > 80.0, isWalkingMode = isWalk, speedMps = timingSpeedMps, isHighway = isHighway,
            upcomingManeuver = upcomingManeuver, approachManeuver = approachManeuver,
            distToNextManeuver = timingDistToNext, unit = unit, spokenForManeuver = spokenForManeuver,
            eventTimeMs = eventTimeMs, lastSpokenManeuverIndex = lastSpokenManeuverIndex,
            lastSpokenManeuverTimeMs = lastSpokenManeuverTimeMs, travelMode = mode,
            route = route, upcomingManeuverIdx = upcomingManeuverIdx,
            vehicleProgressMeters = motion.compensatedProgressMeters, isUpcomingAlreadyPassed = timingIsUpcomingAlreadyPassed,
            previousDistMeters = prevDistForManeuver, previousSignalPassed = prevSignalPassed,
            trafficSignals = dbHazards, language = language
        )
        previousDistByManeuver[upcomingManeuver.index] = timingDistToNext
        if (voiceTrigger.matchedSignal.kind != ApproachSignalKind.NONE) {
            previousSignalPassedByManeuver[upcomingManeuver.index] = voiceTrigger.matchedSignal.hasPassedSignal
        }
        lastSpokenManeuverIndex = voiceTrigger.lastSpokenManeuverIndex
        lastSpokenManeuverTimeMs = voiceTrigger.lastSpokenManeuverTimeMs
        val maneuverToSpeak = voiceTrigger.maneuverToSpeak
        if (maneuverToSpeak != null && ExitGoreTimingHelper.isExitOrRampManeuver(maneuverToSpeak.first.type)) {
            ExitGoreCueDiagnosticsStore.record(maneuverToSpeak.first, maneuverToSpeak.second, timingDistToNext, eventTimeMs)
        }

        // 7. Lane guidance visibility (DRIVE only; timing uses smoothed speed & latency-compensated distance)
        val laneWindowMeters = ManeuverTimingPlanner.lanePanelLeadDistanceMeters(
            maneuver = upcomingManeuver, approachManeuver = approachManeuver, speedMps = timingSpeedMps,
            isHighway = isHighway, baseLaneWindowMeters = laneStripWindowMeters(unit)
        )
        val showLaneStrip = isDrive && !hasArrived && !isOffRouteNow && !shouldReroute &&
            !currentState.isRerouting && upcomingManeuver.lanes.isNotEmpty() && timingDistToNext <= laneWindowMeters

        val triggeredHalfMilePulse = isDrive && maneuverToSpeak != null && upcomingManeuver.lanes.isNotEmpty() &&
            maneuverToSpeak.second in setOf(STAGE_HW_500M, STAGE_HW_HALF_MI, STAGE_CITY_HALF_MI, STAGE_CITY_POST_SIGNAL)
        val nextLanePulseManeuverIndex = if (triggeredHalfMilePulse) upcomingManeuver.index else currentState.lanePulseManeuverIndex
        val nextLanePulseTriggerCount = if (triggeredHalfMilePulse) currentState.lanePulseTriggerCount + 1 else currentState.lanePulseTriggerCount

        // 8. Highway Junction View (DRIVE only, 800 m before to 50 m after ONLY if shown on approach)
        val distPastPrevMeters = approachManeuver?.let {
            (vehicleProgressMeters - geoIndex.vertexProgressMeters(it.beginShapeIndex)).coerceAtLeast(0.0)
        }
        val activeJunctionManeuver = JunctionSceneBuilder.resolveActiveJunctionManeuver(
            route, upcomingManeuverIdx, timingDistToNext, snappedLoc,
            isDrive, hasArrived, isOffRouteNow, settings.junctionPreviewEnabled, currentState.dismissedJunctionManeuverIndex,
            displayedOnApproachIndices = displayedJunctionManeuverIndices,
            distancePastPrevMeters = distPastPrevMeters,
            isUpcomingAlreadyPassed = isUpcomingAlreadyPassed
        )
        if (activeJunctionManeuver != null && activeJunctionManeuver.index == upcomingManeuver.index && !isUpcomingAlreadyPassed) {
            displayedJunctionManeuverIndices.add(activeJunctionManeuver.index)
        }
        val showJunctionPreview = activeJunctionManeuver != null

        // 9. Speed limit (DRIVE only — OSM primary, optional HPMS fallback, never guessed)
        val osmSpeedLimitMph = if (!isDrive) null else if (route.speedLimitsByShapeIndex.isNotEmpty()) {
            route.speedLimitsByShapeIndex[bestIdx]
        } else {
            route.maneuvers.getOrNull((upcomingManeuverIdx - 1).coerceAtLeast(0))?.speedLimitMph
        }
        val (speedLimitMph, speedLimitSource) = HpmsSpeedFallbackCache.resolveSpeedLimitWithSource(
            isDrive = isDrive,
            osmSpeedLimitMph = osmSpeedLimitMph,
            hpmsFallbackMph = hpmsFallbackSpeedMph
        )
        val currentMph = fix.speedMps * 2.23694f
        val isOverspeed = isDrive &&
            speedLimitMph != null &&
            currentMph > (speedLimitMph + settings.speedWarningThresholdMph)

        // 10. Ahead Alerts (WALK: none; BIKE: railroad & steep grade only; DRIVE: all enabled via corridor)
        val corridorIndex = if (isWalk) null else hazardCorridorCache.getOrBuild(route, dbHazards)
        val activeAheadAlert = if (isWalk) {
            null
        } else {
            NavigationAlertEvaluator.findNearestAheadAlert(
                fix = fix.copy(lat = snappedLoc.lat, lon = snappedLoc.lon, bearing = motion.bearingDegrees, speedMps = timingSpeedMps),
                routeAlerts = route.roadAlerts, dbHazards = dbHazards, userReports = userReports,
                settings = settings, isHighway = isHighway, travelMode = mode, fraCrossings = fraCrossings,
                corridorIndex = corridorIndex, vehicleProgressMeters = vehicleProgressMeters, geoIndex = geoIndex
            )
        }
        val baseAlertDist = if (activeAheadAlert?.kind == RoadAlertKind.STEEP_GRADE) 1_700.0 else 550.0
        val alertDurSec = SpeechTimingEstimator.estimateDurationSecondsForWordCount(SpeechTimingEstimator.TYPICAL_ALERT_WORDS, language)
        val speakDistanceMax = SpeechTimingEstimator.computeScheduledStartDistanceMeters(baseAlertDist, 0.0, timingSpeedMps, alertDurSec, language)
        val alertToSpeak = if (!isWalk &&
            activeAheadAlert != null &&
            activeAheadAlert.distanceMeters <= speakDistanceMax &&
            lastSpokenAlertIds.add(activeAheadAlert.id)
        ) {
            activeAheadAlert
        } else null

        val nextState = currentState.copy(
            currentManeuverIndex = upcomingManeuverIdx,
            distanceToNextManeuverMeters = distToNextManeuver,
            timeToNextManeuverSeconds = timeToNext,
            remainingDistanceMeters = remainingDistance,
            remainingTimeSeconds = remainingTime,
            currentSpeedMps = fix.speedMps,
            snappedLocation = snappedLoc,
            snappedBearing = snappedBearing,
            snappedShapeIndex = bestIdx,
            snappedRouteProgressMeters = vehicleProgressMeters,
            lastGpsFixAgeMs = gpsFixAgeMs,
            currentSpeedLimitMph = speedLimitMph,
            speedLimitSource = speedLimitSource,
            isOverspeed = isOverspeed,
            isOffRoute = isOffRouteNow,
            isRerouting = shouldReroute || currentState.isRerouting,
            isGpsSignalLost = false,
            hasArrived = hasArrived,
            activeAheadAlert = activeAheadAlert,
            showLaneStrip = showLaneStrip,
            lanePulseManeuverIndex = nextLanePulseManeuverIndex,
            lanePulseTriggerCount = nextLanePulseTriggerCount,
            showJunctionPreview = showJunctionPreview,
            activeJunctionManeuverIndex = activeJunctionManeuver?.index ?: -1,
            smoothedSpeedMps = timingSpeedMps,
            timingBearingDegrees = motion.bearingDegrees,
            timingCompensatedProgressMeters = motion.compensatedProgressMeters,
            timingLookaheadMeters = motion.lookaheadMeters,
            timingDistanceToNextManeuverMeters = timingDistToNext
        )

        return UpdateResult(
            state = nextState,
            shouldReroute = shouldReroute,
            maneuverToSpeak = maneuverToSpeak,
            alertToSpeak = alertToSpeak,
            triggerOverspeedChime = isOverspeed && settings.speedWarningAudioEnabled
        )
    }

    fun advanceDeadReckoning(currentState: ActiveNavigationState, elapsedSeconds: Double): ActiveNavigationState =
        NavigationSimulationEngine.advanceDeadReckoning(currentState, elapsedSeconds)

    fun computeRealistic1xSpeedMps(currentState: ActiveNavigationState): Float =
        NavigationSimulationEngine.computeRealistic1xSpeedMps(currentState)

    fun computeSimulatedFix(
        currentState: ActiveNavigationState,
        elapsedSeconds: Double,
        wrongTurnOffsetMeters: Double = 0.0,
        timestampMs: Long = System.currentTimeMillis()
    ): GpsFix? = NavigationSimulationEngine.computeSimulatedFix(
        currentState, elapsedSeconds, wrongTurnOffsetMeters, timestampMs
    )

    fun advanceSimulationStep(
        currentState: ActiveNavigationState,
        totalSimulatedSeconds: Double,
        startingSimClockMs: Long,
        wrongTurnOffsetMeters: Double,
        dbHazards: List<RoadHazardPoint>,
        userReports: List<UserReportEntity>,
        unit: DistanceUnit,
        language: AppLanguage,
        speedAudioEnabled: Boolean,
        settings: UserSettings,
        fraCrossings: List<com.example.data.packs.FraCrossingRecord> = emptyList(),
        hpmsFallbackSpeedMph: Int? = null
    ): SimulationStepBatchResult = NavigationSimulationEngine.advanceSimulationStep(
        this, currentState, totalSimulatedSeconds, startingSimClockMs, wrongTurnOffsetMeters,
        dbHazards, userReports, unit, language, speedAudioEnabled, settings, fraCrossings, hpmsFallbackSpeedMph
    )

    fun snapToRoute(fix: GpsFix, shape: List<LatLon>, hintIndex: Int = -1): SnapProjection =
        NavigationGeometryHelper.snapToRoute(fix, shape, hintIndex)

    fun evaluateFreeDriveCameraAlert(
        fix: GpsFix,
        cameras: List<RoadHazardPoint>,
        settings: UserSettings
    ): Pair<AheadAlert?, AheadAlert?> = NavigationAlertEvaluator.evaluateFreeDriveCameraAlert(
        fix, cameras, settings, spokenFreeDriveCameraIds
    )

    fun findAheadTrafficLightMeters(fix: GpsFix, trafficLights: List<RoadHazardPoint>): Double? =
        NavigationAlertEvaluator.findAheadTrafficLightMeters(fix, trafficLights)

    companion object {
        const val MIN_VOICE_SPEED_MPS = 0.89408f
        const val MIN_REROUTE_SPEED_MPS = 1.34112f
        const val LANE_STRIP_WINDOW_METERS = 1780.0
        const val LANE_STRIP_WINDOW_METERS_METRIC = 1650.0
        fun laneStripWindowMeters(unit: DistanceUnit): Double =
            if (unit == DistanceUnit.METRIC) LANE_STRIP_WINDOW_METERS_METRIC else LANE_STRIP_WINDOW_METERS

        const val INTER_MANEUVER_COOLDOWN_MS = 3_000L
        const val IMMEDIATE_INTER_MANEUVER_COOLDOWN_MS = 1_500L
        private const val EXTERNAL_PROMPT_MANEUVER_INDEX = -2

        const val CAMERA_WARN_CITY_METERS = 315.0
        const val CAMERA_WARN_HIGHWAY_METERS = 420.0
        const val TRAFFIC_LIGHT_AHEAD_METERS = 95.0

        const val STAGE_ARRIVED = "arrived"
        const val STAGE_HW_2MI = "hw_2mi"
        const val STAGE_HW_1MI = "hw_1mi"
        const val STAGE_HW_500M = "hw_500m"
        const val STAGE_HW_HALF_MI = "hw_half_mi"
        const val STAGE_HW_QUARTER_MI = "hw_quarter_mi"
        const val STAGE_HW_NOW = "hw_now"
        const val STAGE_CITY_1MI = "city_1mi"
        const val STAGE_CITY_1KM = "city_1km"
        const val STAGE_CITY_HALF_MI = "city_half_mi"
        const val STAGE_CITY_POST_SIGNAL = "city_post_signal"
        const val STAGE_CITY_POST_SIGNAL_DIST = "city_post_signal_dist"
        const val STAGE_CITY_PRE_STOP_LINE = "city_pre_stop_line"
        const val STAGE_CITY_1KM_POST_SIGNAL = "city_1km_post_signal"
        const val STAGE_CITY_1000FT = "city_1000ft"
        const val STAGE_CITY_NOW = "city_now"
        const val STAGE_BIKE_100M = "bike_100m"
        const val STAGE_BIKE_30M = "bike_30m"

        private val EARLY_WARNING_MANEUVER_TYPES = setOf(
            ManeuverType.LEFT, ManeuverType.SLIGHT_LEFT, ManeuverType.SHARP_LEFT,
            ManeuverType.RIGHT, ManeuverType.SLIGHT_RIGHT, ManeuverType.SHARP_RIGHT,
            ManeuverType.U_TURN_LEFT, ManeuverType.U_TURN_RIGHT,
            ManeuverType.EXIT_LEFT, ManeuverType.EXIT_RIGHT,
            ManeuverType.RAMP_LEFT, ManeuverType.RAMP_RIGHT,
            ManeuverType.STAY_LEFT, ManeuverType.STAY_RIGHT
        )

        fun isEarlyWarningManeuverType(type: ManeuverType): Boolean = type in EARLY_WARNING_MANEUVER_TYPES
    }
}

package com.example.ui

import androidx.lifecycle.viewModelScope
import com.example.data.local.WrongLaneReportEntity
import com.example.data.model.UsStatesCatalog
import com.example.i18n.stringsFor
import com.example.navigation.ActiveNavigationState
import com.example.navigation.LaneConfidence
import com.example.navigation.LaneGuidanceValidator
import com.example.navigation.TravelMode
import com.example.navigation.WrongLaneSuppressionRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * L4/L5: Evaluates live lane guidance confidence for the active maneuver and manages
 * user-reported "Wrong lane" flags persisted in Room.
 */
internal fun RahYabViewModel.evaluateLaneConfidenceImpl(
    state: ActiveNavigationState
): ActiveNavigationState {
    if (!state.isNavigating || state.effectiveTravelMode != TravelMode.DRIVE) {
        return state.copy(
            laneConfidence = LaneConfidence.HIGH,
            laneConfidenceReasons = emptyList(),
            laneSideHint = null,
            laneDecision = null,
            isCurrentExitSuppressed = false
        )
    }
    val route = state.route ?: return state
    val maneuver = state.activeTurnFocusManeuver ?: state.currentManeuver ?: return state
    val currentMapVersion = resolveCurrentMapVersionImpl(maneuver.lat, maneuver.lon)
    val isExitSuppressed = com.example.navigation.WrongExitSuppressionHelper.isExitForkOrRampManeuver(maneuver.type) &&
        com.example.navigation.WrongExitSuppressionHelper.matchesWrongExitSuppression(
            lat = maneuver.lat,
            lon = maneuver.lon,
            bearingDegrees = state.snappedBearing,
            currentMapVersion = currentMapVersion,
            reports = wrongExitReports.value.map { r ->
                com.example.navigation.WrongExitSuppressionRecord(
                    lat = r.lat,
                    lon = r.lon,
                    bearingDegrees = r.bearingDegrees,
                    mapVersion = r.mapVersion
                )
            }
        )
    if (maneuver.lanes.isEmpty()) {
        return state.copy(
            laneConfidence = LaneConfidence.HIGH,
            laneConfidenceReasons = emptyList(),
            laneSideHint = null,
            laneDecision = null,
            isCurrentExitSuppressed = isExitSuppressed
        )
    }
    val reports = wrongLaneReports.value.map { r ->
        WrongLaneSuppressionRecord(
            lat = r.lat,
            lon = r.lon,
            bearingDegrees = r.bearingDegrees,
            mapVersion = r.mapVersion
        )
    }
    val edgeLaneCount = LaneGuidanceValidator.findApproachEdgeLaneCount(route, maneuver)
    val isReportedWrong = LaneGuidanceValidator.matchesWrongLaneSuppression(
        lat = maneuver.lat,
        lon = maneuver.lon,
        bearingDegrees = state.snappedBearing,
        currentMapVersion = currentMapVersion,
        reports = reports
    )

    val osmData = app.osmLaneRepository.getCachedForRoute(route.id)
    val approachWayId = LaneGuidanceValidator.findApproachEdgeWayId(route, maneuver)
    val osmApproachWay = approachWayId?.let { osmData?.waysById?.get(it) }
    val approachBearing = com.example.navigation.OsmLaneTagParser.computeApproachBearingDegrees(route, maneuver)
    val hasAddedExitLane = com.example.navigation.LaneGuidancePrecisionHelper.detectAddedExitLaneWithin700m(
        route = route,
        maneuver = maneuver,
        osmWaysById = osmData?.waysById.orEmpty()
    )

    val decision = com.example.navigation.LaneGuidanceDecision.evaluate(
        maneuver = maneuver,
        edgeLaneCountBeforeManeuver = edgeLaneCount,
        hpmsThroughLanes = cachedHpmsThroughLanes,
        isReportedWrongByUser = isReportedWrong,
        hasAddedExitLaneWithin700m = hasAddedExitLane,
        osmApproachWay = osmApproachWay,
        approachBearingDeg = approachBearing
    )

    return state.copy(
        laneConfidence = decision.confidence,
        laneConfidenceReasons = decision.reasons,
        laneSideHint = decision.suggestedSide,
        laneDecision = decision,
        isCurrentExitSuppressed = isExitSuppressed
    )
}

internal fun RahYabViewModel.resolveCurrentMapVersionImpl(lat: Double, lon: Double): String {
    val stateCode = UsStatesCatalog.findBestStateForLocation(lat, lon)?.code
    val matchingPack = statePacks.value.firstOrNull {
        stateCode != null && it.stateCode.equals(stateCode, ignoreCase = true)
    } ?: statePacks.value.firstOrNull { it.installedBuildVersion.isNotBlank() || it.installedVersion.isNotBlank() }
    return matchingPack?.installedBuildVersion?.ifBlank { matchingPack.installedVersion }
        ?.ifBlank { "unknown" }
        ?: "unknown"
}

internal fun RahYabViewModel.reportWrongLaneImpl() {
    val cur = _navigationState.value
    val route = cur.route ?: return
    val maneuver = cur.currentManeuver ?: return
    val mapVersion = resolveCurrentMapVersionImpl(maneuver.lat, maneuver.lon)
    val edgeLaneCount = LaneGuidanceValidator.findApproachEdgeLaneCount(route, maneuver) ?: 0
    val wayId = LaneGuidanceValidator.findApproachEdgeWayId(route, maneuver) ?: 0L
    val targets = LaneGuidanceValidator.resolveTargetIndices(maneuver.lanes).joinToString(",")
    val report = WrongLaneReportEntity(
        timestampMs = System.currentTimeMillis(),
        lat = maneuver.lat,
        lon = maneuver.lon,
        bearingDegrees = cur.snappedBearing,
        mapVersion = mapVersion,
        maneuverType = maneuver.type.name,
        instructionText = maneuver.instructionEn,
        roadNames = maneuver.streetNames.joinToString(" / "),
        laneSource = maneuver.laneSource.name,
        confidence = cur.laneConfidence.name,
        confidenceReasons = cur.laneConfidenceReasons.joinToString(","),
        rawLaneJson = maneuver.rawLaneJson,
        computedTargets = targets,
        edgeLaneCount = edgeLaneCount,
        approachWayId = wayId
    )
    viewModelScope.launch(Dispatchers.IO) {
        wrongLaneReportDao.insert(report)
    }
    val suppressedDecision = com.example.navigation.LaneGuidanceDecision.evaluate(
        maneuver = maneuver,
        edgeLaneCountBeforeManeuver = edgeLaneCount.takeIf { it > 0 },
        hpmsThroughLanes = cachedHpmsThroughLanes,
        isReportedWrongByUser = true
    )
    _navigationState.value = cur.copy(
        laneConfidence = LaneConfidence.LOW,
        laneConfidenceReasons = suppressedDecision.reasons,
        laneSideHint = suppressedDecision.suggestedSide,
        laneDecision = suppressedDecision
    )
    _snackbarMessage.value = stringsFor(settings.value.language).wrongLaneSavedMessage
}

internal fun RahYabViewModel.clearWrongLaneReportsImpl() {
    viewModelScope.launch(Dispatchers.IO) {
        wrongLaneReportDao.clearAll()
    }
    _snackbarMessage.value = stringsFor(settings.value.language).diagLaneReportsCleared
}

internal fun RahYabViewModel.reportWrongExitImpl() {
    val cur = _navigationState.value
    val maneuver = cur.displayedManeuver ?: cur.currentManeuver ?: return
    val mapVersion = resolveCurrentMapVersionImpl(maneuver.lat, maneuver.lon)
    val report = com.example.data.local.WrongExitReportEntity(
        timestampMs = System.currentTimeMillis(),
        lat = maneuver.lat,
        lon = maneuver.lon,
        bearingDegrees = cur.snappedBearing,
        mapVersion = mapVersion,
        maneuverType = maneuver.type.name,
        street = maneuver.streetNames.joinToString(" / "),
        exitInfo = com.example.navigation.WrongExitSuppressionHelper.formatExitInfoSummary(maneuver),
        exitInfoSource = maneuver.exitInfoSource.name,
        osmJunctionNodeId = maneuver.osmExitNodeId ?: 0L,
        signpostText = com.example.navigation.WrongExitSuppressionHelper.formatSignpostText(maneuver)
    )
    viewModelScope.launch(Dispatchers.IO) {
        wrongExitReportDao.insert(report)
    }
    _navigationState.value = cur.copy(isCurrentExitSuppressed = true)
    _snackbarMessage.value = stringsFor(settings.value.language).wrongExitSavedMessage
}

internal fun RahYabViewModel.clearWrongExitReportsImpl() {
    viewModelScope.launch(Dispatchers.IO) {
        wrongExitReportDao.clearAll()
    }
    _snackbarMessage.value = stringsFor(settings.value.language).diagExitReportsCleared
}

internal fun RahYabViewModel.refreshHpmsThroughLanesImpl(
    lat: Double,
    lon: Double,
    headingDegrees: Float?,
    isHighway: Boolean
) {
    if (!isHighway) {
        cachedHpmsThroughLanes = null
        return
    }
    val now = System.currentTimeMillis()
    val elapsed = now - lastHpmsLanesLookupMs
    val moved = if (lastHpmsLanesLat != null && lastHpmsLanesLon != null) {
        com.example.data.search.OfflinePlaceSearchEngine.haversineMeters(
            lastHpmsLanesLat!!, lastHpmsLanesLon!!, lat, lon
        )
    } else Double.MAX_VALUE
    if (elapsed < 6_000L && moved < 100.0) return
    lastHpmsLanesLookupMs = now
    lastHpmsLanesLat = lat
    lastHpmsLanesLon = lon
    viewModelScope.launch(Dispatchers.IO) {
        cachedHpmsThroughLanes = runCatching {
            app.extrasDbReader.lookupHpmsThroughLanes(lat, lon, headingDegrees)
        }.getOrNull()
    }
}

internal fun RahYabViewModel.activeOrPreviewRouteImpl(): com.example.navigation.OfflineRoute? =
    _navigationState.value.route
        ?: _candidateRoutes.value.getOrNull(_selectedRouteIndex.value)
        ?: _candidateRoutes.value.firstOrNull()

internal fun RahYabViewModel.computeCurrentRouteCoverageImpl(): com.example.navigation.RouteCoverageSummary? {
    val route = activeOrPreviewRouteImpl() ?: return null
    val osmData = app.osmLaneRepository.getCachedForRoute(route.id)
    return com.example.navigation.RouteAuditExporter.computeCoverageSummary(route, osmData)
}

internal fun RahYabViewModel.buildCurrentRouteAuditTextImpl(): String {
    val route = activeOrPreviewRouteImpl() ?: return ""
    val osmData = app.osmLaneRepository.getCachedForRoute(route.id)
    val anchor = route.shape.firstOrNull()
    val mapVersion = if (anchor != null) resolveCurrentMapVersionImpl(anchor.lat, anchor.lon) else "unknown"
    val dateIso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
        timeZone = java.util.TimeZone.getTimeZone("UTC")
    }.format(java.util.Date())
    return com.example.navigation.RouteAuditExporter.buildAuditText(
        route = route,
        osmData = osmData,
        appVersionName = com.example.BuildConfig.VERSION_NAME,
        mapVersion = mapVersion,
        extrasSchemaVersion = osmData?.extrasSchemaVersion,
        dateIso = dateIso,
        candidateRoutes = _candidateRoutes.value
    )
}

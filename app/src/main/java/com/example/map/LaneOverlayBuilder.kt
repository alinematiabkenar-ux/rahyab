package com.example.map

import com.example.navigation.AssumedLane
import com.example.navigation.LaneConfidence
import com.example.navigation.LaneDirection
import com.example.navigation.LaneGuidanceValidator
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LaneTargetSide
import com.example.navigation.LaneTierPalette
import com.example.navigation.LaneVisualTier
import com.example.navigation.LatLon
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import com.example.navigation.TravelMode

enum class LaneHighlightColor(val code: String, val hex: String) {
    RED("red", "#E53935"),
    BLUE("blue", "#1E88E5"),
    GREEN("green", "#43A047");

    companion object {
        fun fromCode(code: String?): LaneHighlightColor =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: BLUE
    }
}

data class LaneStripFeature(
    val laneIndex: Int,
    val isTarget: Boolean,
    val arrowDirection: LaneDirection,
    val points: List<LatLon>,
    val offsetMeters: Double,
    val visualTier: LaneVisualTier = if (isTarget) LaneVisualTier.STRONG else LaneVisualTier.ASPHALT,
    val isRestrictedForCars: Boolean = false,
    val allDirections: List<LaneDirection> = listOf(arrowDirection)
)

data class LaneSeparatorFeature(
    val points: List<LatLon>,
    val offsetMeters: Double
)

data class LaneArrowMarker(
    val laneIndex: Int,
    val position: LatLon,
    val bearingDegrees: Float,
    val direction: LaneDirection,
    val isLargeArrow: Boolean = false,
    val isTarget: Boolean = true,
    val directions: List<LaneDirection> = listOf(direction),
    val isRestricted: Boolean = false
)

data class LaneOverlayData(
    val maneuverIndex: Int,
    val isOneWay: Boolean,
    val lanes: List<LaneStripFeature>,
    val separators: List<LaneSeparatorFeature>,
    val arrowMarkers: List<LaneArrowMarker>,
    val outgoingRampPath: List<LatLon> = emptyList(),
    val roadBasePoints: List<LatLon> = emptyList(),
    val outerEdgeLines: List<LaneSeparatorFeature> = emptyList(),
    val allLaneArrowMarkers: List<LaneArrowMarker> = arrowMarkers,
    val overlayStartShapeIndex: Int = -1,
    val overlayEndShapeIndex: Int = -1,
    val overlayStartPoint: LatLon? = null,
    val overlayEndPoint: LatLon? = null,
    val laneConfidence: LaneConfidence = LaneConfidence.HIGH,
    val displayLaneIndex: Int = -1,
    val displayLaneOffsetMeters: Double = 0.0,
    val origin: LatLon? = null,
    val overlayStartProgressMeters: Double = 0.0,
    val pivotProgressMeters: Double = 0.0,
    val overlayEndProgressMeters: Double = 0.0,
    val outgoingIsOneWay: Boolean = isOneWay,
    val outgoingLaneCount: Int? = null,
    val outgoingLateralOffsetMeters: Double = 0.0,
    val laneChangeConnectorPoints: List<LatLon> = emptyList(),
    val centerlineYellowPoints: List<LatLon> = emptyList(),
    val targetLaneIndex: Int = displayLaneIndex,
    val targetLaneOffsetMeters: Double = displayLaneOffsetMeters
)

/**
 * LN1 / V2: Pure Kotlin geometric builder for highlighting ALL road lanes directly on the map.
 *
 * Rules:
 * - Active ONLY in [TravelMode.DRIVE] when not off-route and lane data has >= 2 lanes.
 * - Draws an opaque road base band across all lanes, solid white outer edges, white dashed
 *   separators, V1 tier fills (STRONG / LIGHT; inactive lanes show only the asphalt base),
 *   and painted white arrows in EVERY lane (40 m large arrow + every 150 m).
 * - In [LaneConfidence.LOW], still draws the road base, white markings, and 60%-white arrows
 *   with ZERO blue fill.
 * - Records [LaneOverlayData.overlayStartShapeIndex]..[LaneOverlayData.overlayEndShapeIndex]
 *   so the normal route line and chevrons are hidden along the overlay segment.
 */
object LaneOverlayBuilder {

    const val LANE_WIDTH_METERS = 3.6
    const val BEFORE_MANEUVER_METERS = 500.0
    const val MAX_FOCUS_START_METERS = 1600.0
    const val AFTER_MANEUVER_METERS = 30.0
    const val HIGHWAY_SPLIT_AFTER_METERS = 12.0
    const val ARROW_BEFORE_MANEUVER_METERS = 40.0
    const val FOCUS_ARROW_INTERVAL_METERS = 110.0
    const val ALL_LANE_ARROW_INTERVAL_METERS = 150.0
    const val UNCERTAIN_CITY_CAP_METERS = 250.0
    const val UNCERTAIN_HIGHWAY_CAP_METERS = 500.0

    fun computeLaneOffsetsMeters(laneCount: Int, isOneWay: Boolean): List<Double> {
        if (laneCount < 2) return emptyList()
        return List(laneCount) { i ->
            if (isOneWay) {
                (i - (laneCount - 1) / 2.0) * LANE_WIDTH_METERS
            } else {
                (i + 0.5) * LANE_WIDTH_METERS
            }
        }
    }

    fun computeSeparatorOffsetsMeters(laneCount: Int, isOneWay: Boolean): List<Double> {
        val offsets = computeLaneOffsetsMeters(laneCount, isOneWay)
        if (offsets.size < 2) return emptyList()
        return List(offsets.size - 1) { i -> (offsets[i] + offsets[i + 1]) * 0.5 }
    }

    fun isOneWayForManeuver(route: OfflineRoute, maneuver: RouteManeuver): Boolean {
        val pivot = maneuver.beginShapeIndex.coerceIn(0, (route.shape.size - 1).coerceAtLeast(0))
        val probeOrder = listOf(pivot - 1, pivot, pivot - 2, pivot + 1, pivot - 3)
        for (idx in probeOrder) {
            route.oneWayByShapeIndex[idx]?.let { return it }
        }
        return maneuver.isHighwayExitOrSplit || maneuver.isHighwayRoad
    }

    fun hasSupportedRoadLaneGeometry(route: OfflineRoute, maneuver: RouteManeuver): Boolean {
        if (!route.hasRoadLaneGeometry || !maneuver.hasRoadLaneGeometry) return false
        if (maneuver.laneSource == com.example.navigation.LaneSource.CARRIED_ALIGNED &&
            maneuver.carriedLaneHadInterveningIntersection
        ) {
            return false
        }
        val pivotIdx = maneuver.beginShapeIndex.coerceIn(0, route.shape.lastIndex)
        if (pivotIdx <= 0) return false
        val approachLen = route.geoIndex.distanceBetweenVertices(0, pivotIdx)
        return approachLen >= 10.0
    }

    fun build(
        route: OfflineRoute?,
        currentManeuverIndex: Int,
        snappedShapeIndex: Int,
        distanceToNextManeuverMeters: Double,
        travelMode: TravelMode,
        isOffRoute: Boolean = false,
        enabled: Boolean = true,
        startDistanceMeters: Double = BEFORE_MANEUVER_METERS,
        isFocusMode: Boolean = false,
        focusManeuverIndex: Int = -1,
        laneConfidence: LaneConfidence = LaneConfidence.HIGH,
        assumedLane: AssumedLane = AssumedLane.UNKNOWN,
        sideHint: LaneTargetSide? = null,
        showVehicleInRecommendedLane: Boolean = false
    ): LaneOverlayData? {
        if (!enabled || isOffRoute || travelMode != TravelMode.DRIVE) return null
        if (route == null || route.shape.size < 2) return null

        val effectiveStart = startDistanceMeters.coerceIn(100.0, MAX_FOCUS_START_METERS)
        val maneuver = selectEligibleManeuver(
            route = route,
            currentManeuverIndex = currentManeuverIndex,
            snappedShapeIndex = snappedShapeIndex,
            distanceToNextManeuverMeters = distanceToNextManeuverMeters,
            startDistanceMeters = effectiveStart,
            isFocusMode = isFocusMode,
            focusManeuverIndex = focusManeuverIndex
        ) ?: return null

        val lanes = maneuver.lanes
        if (lanes.size < 2) return null
        if (!hasSupportedRoadLaneGeometry(route, maneuver)) return null

        // Resolve V1 visual tiers. In LOW confidence we still draw road base + markings + arrows
        // with zero blue fill. In HIGH/MEDIUM, suppress only when no lane is highlighted or every lane is STRONG.
        val visualTiers = LaneTierPalette.resolveVisualTiersForLanes(lanes, laneConfidence)
        if (laneConfidence != LaneConfidence.LOW) {
            val hasHighlighted = visualTiers.any { it == LaneVisualTier.STRONG || it == LaneVisualTier.LIGHT }
            val allEquallyStrong = visualTiers.all { it == LaneVisualTier.STRONG }
            if (!hasHighlighted || allEquallyStrong) return null
        }
        val targetFlags = visualTiers.map { it == LaneVisualTier.STRONG }

        val pivotIdx = maneuver.beginShapeIndex.coerceIn(0, route.shape.lastIndex)
        val isHighwaySplit = maneuver.isHighwayExitOrSplit || maneuver.isHighwayRoad
        val sectionProfile = route.laneSectionProfilesByManeuverIndex[maneuver.index]
        val baseApproachDrawMeters = computeV2ApproachDrawMeters(
            route = route,
            pivotIdx = pivotIdx,
            maneuverLaneCount = lanes.size,
            isHighway = isHighwaySplit,
            effectiveStart = effectiveStart,
            isFocusMode = isFocusMode
        )
        // W3: Never draw N lanes over an earlier narrower section; start map lane overlay at the widening point.
        val approachDrawMeters = if (sectionProfile?.status == com.example.navigation.LaneWideningStatus.WIDENS &&
            sectionProfile.wideningDistanceBeforeManeuverMeters != null
        ) {
            minOf(baseApproachDrawMeters, sectionProfile.wideningDistanceBeforeManeuverMeters)
        } else {
            baseApproachDrawMeters
        }
        if (approachDrawMeters < 5.0) return null

        val beforeCollected = LaneOverlayGeometryHelper.collectBackwardWithIndex(route.shape, pivotIdx, approachDrawMeters)
        val afterMeters = if (isHighwaySplit) HIGHWAY_SPLIT_AFTER_METERS else AFTER_MANEUVER_METERS
        val afterCollected = LaneOverlayGeometryHelper.collectForwardWithIndex(route.shape, pivotIdx, afterMeters)
        val beforePts = beforeCollected.points
        val afterPts = afterCollected.points
        val centerLine = ArrayList<LatLon>(beforePts.size + afterPts.size + 1).apply {
            addAll(beforePts)
            add(route.shape[pivotIdx])
            addAll(afterPts)
        }
        if (centerLine.size < 2) return null

        val pivotLocalIndex = beforePts.size
        val isOneWay = isOneWayForManeuver(route, maneuver)
        val laneOffsets = computeLaneOffsetsMeters(lanes.size, isOneWay)
        val sepOffsets = computeSeparatorOffsetsMeters(lanes.size, isOneWay)
        val origin = route.shape[pivotIdx]

        val pivotByLaneIndex = HashMap<Int, Int>(lanes.size)
        val laneFeatures = lanes.mapIndexed { i, info ->
            val offsetM = laneOffsets[i]
            val (pts, mappedPivot) = LaneOverlayGeometryHelper.offsetPolylineMetersWithPivot(
                centerLine, origin, offsetM, pivotLocalIndex
            )
            pivotByLaneIndex[i] = mappedPivot
            val vTier = visualTiers[i]
            LaneStripFeature(
                laneIndex = i,
                isTarget = targetFlags[i],
                arrowDirection = primaryArrowDirection(info),
                points = pts,
                offsetMeters = offsetM,
                visualTier = vTier,
                isRestrictedForCars = info.isRestrictedForCars,
                allDirections = info.directions.ifEmpty { listOf(primaryArrowDirection(info)) }
            )
        }

        val roadBaseOffset = (laneOffsets.first() + laneOffsets.last()) * 0.5
        val roadBasePoints = LaneOverlayGeometryHelper.offsetPolylineMeters(centerLine, origin, roadBaseOffset)
        val leftOuterOffset = laneOffsets.first() - LANE_WIDTH_METERS * 0.5
        val rightOuterOffset = laneOffsets.last() + LANE_WIDTH_METERS * 0.5
        val leftOuterPoints = LaneOverlayGeometryHelper.offsetPolylineMeters(centerLine, origin, leftOuterOffset)
        val rightEdge = LaneSeparatorFeature(
            points = LaneOverlayGeometryHelper.offsetPolylineMeters(centerLine, origin, rightOuterOffset),
            offsetMeters = rightOuterOffset
        )
        val centerlineYellowPoints = if (!isOneWay) leftOuterPoints else emptyList()
        val outerEdgeLines = if (isOneWay) {
            listOf(LaneSeparatorFeature(points = leftOuterPoints, offsetMeters = leftOuterOffset), rightEdge)
        } else {
            listOf(rightEdge)
        }

        val separators = sepOffsets.map { sepOffset ->
            LaneSeparatorFeature(
                points = LaneOverlayGeometryHelper.offsetPolylineMeters(centerLine, origin, sepOffset),
                offsetMeters = sepOffset
            )
        }

        val arrowMarkers = laneFeatures.filter { it.isTarget }.flatMap { strip ->
            LaneOverlayGeometryHelper.buildArrowMarkersForStrip(
                strip = strip,
                pivotLocalIndex = pivotByLaneIndex[strip.laneIndex] ?: pivotLocalIndex,
                isFocusMode = isFocusMode,
                intervalMeters = FOCUS_ARROW_INTERVAL_METERS,
                repeatWhenNotFocus = false
            )
        }

        val allLaneArrowMarkers = laneFeatures.flatMap { strip ->
            LaneOverlayGeometryHelper.buildArrowMarkersForStrip(
                strip = strip,
                pivotLocalIndex = pivotLocalIndex,
                isFocusMode = true,
                intervalMeters = ALL_LANE_ARROW_INTERVAL_METERS,
                repeatWhenNotFocus = true
            )
        }

        val outgoingRampPath = if (isFocusMode && isHighwaySplit && laneConfidence != LaneConfidence.LOW) {
            LaneOverlayGeometryHelper.buildOutgoingRampPath(
                shape = route.shape,
                pivotIdx = pivotIdx,
                snappedShapeIndex = snappedShapeIndex
            )
        } else {
            emptyList()
        }

        val displayResult = OwnLanePositionPlanner.resolveDisplayAndConnector(
            route, maneuver, pivotIdx, centerLine, pivotLocalIndex, origin,
            lanes, isOneWay, isHighwaySplit, laneConfidence, assumedLane, sideHint, showVehicleInRecommendedLane
        )
        val pivotProgressMeters = route.geoIndex.vertexProgressMeters(pivotIdx)
        val actualApproachMeters = LaneOverlayGeometryHelper.distanceAlongShape(centerLine, 0, pivotLocalIndex)
        val actualAfterMeters = LaneOverlayGeometryHelper.distanceAlongShape(centerLine, pivotLocalIndex, centerLine.lastIndex)
        val outgoingIsOneWay = DisplayLanePlanner.isOutgoingRoadOneWay(route, maneuver, pivotIdx)
        val outgoingLaneCount = DisplayLanePlanner.outgoingRoadLaneCount(route, pivotIdx)
        val outgoingOffsetMeters = DisplayLanePlanner.computeOutgoingLateralOffsetMeters(outgoingIsOneWay, outgoingLaneCount, maneuver.type)

        return LaneOverlayData(
            maneuverIndex = maneuver.index,
            isOneWay = isOneWay,
            lanes = laneFeatures,
            separators = separators,
            arrowMarkers = arrowMarkers,
            outgoingRampPath = outgoingRampPath,
            roadBasePoints = roadBasePoints,
            outerEdgeLines = outerEdgeLines,
            allLaneArrowMarkers = allLaneArrowMarkers,
            overlayStartShapeIndex = beforeCollected.boundaryShapeIndex,
            overlayEndShapeIndex = afterCollected.boundaryShapeIndex,
            overlayStartPoint = centerLine.first(),
            overlayEndPoint = centerLine.last(),
            laneConfidence = laneConfidence,
            displayLaneIndex = displayResult.displayLaneIndex,
            displayLaneOffsetMeters = displayResult.displayLaneOffsetMeters,
            origin = origin,
            overlayStartProgressMeters = (pivotProgressMeters - actualApproachMeters).coerceAtLeast(0.0),
            pivotProgressMeters = pivotProgressMeters,
            overlayEndProgressMeters = pivotProgressMeters + actualAfterMeters,
            outgoingIsOneWay = outgoingIsOneWay,
            outgoingLaneCount = outgoingLaneCount,
            outgoingLateralOffsetMeters = outgoingOffsetMeters,
            laneChangeConnectorPoints = displayResult.connectorPoints,
            centerlineYellowPoints = centerlineYellowPoints,
            targetLaneIndex = displayResult.targetLaneIndex,
            targetLaneOffsetMeters = displayResult.targetLaneOffsetMeters
        )
    }

    /**
     * V2 approach draw length:
     * - Uses [LaneGuidanceValidator.computeApproachDrawDistanceMeters] when edge lane counts exist.
     * - When Turn Focus is active and edge lane counts are missing or diverge early (uncertain count),
     *   ensures an early-draw fallback capped at 250 m in city / 500 m on highways (never farther when uncertain).
     */
    private fun computeV2ApproachDrawMeters(
        route: OfflineRoute,
        pivotIdx: Int,
        maneuverLaneCount: Int,
        isHighway: Boolean,
        effectiveStart: Double,
        isFocusMode: Boolean
    ): Double {
        val hasEdgeCountsOnApproach = (0 until pivotIdx).any { idx ->
            (route.edgeLaneCountsByShapeIndex[idx] ?: 0) > 0
        }
        val uncertainCap = if (isHighway) UNCERTAIN_HIGHWAY_CAP_METERS else UNCERTAIN_CITY_CAP_METERS
        val availableApproach = route.geoIndex.distanceBetweenVertices(0, pivotIdx)

        if (!hasEdgeCountsOnApproach) {
            val baseCap = if (isFocusMode) uncertainCap else {
                if (isHighway) LaneGuidanceValidator.FALLBACK_HIGHWAY_APPROACH_METERS
                else LaneGuidanceValidator.FALLBACK_CITY_APPROACH_METERS
            }
            return minOf(effectiveStart, baseCap, availableApproach)
        }

        val validatedMeters = LaneGuidanceValidator.computeApproachDrawDistanceMeters(
            shape = route.shape,
            edgeLaneCountsByShapeIndex = route.edgeLaneCountsByShapeIndex,
            pivotIdx = pivotIdx,
            maneuverLaneCount = maneuverLaneCount,
            isHighway = isHighway,
            maxStartDistanceMeters = effectiveStart
        )
        return if (isFocusMode && validatedMeters < uncertainCap) {
            minOf(maxOf(validatedMeters, minOf(uncertainCap, effectiveStart)), availableApproach)
        } else {
            validatedMeters
        }
    }

    private fun selectEligibleManeuver(
        route: OfflineRoute,
        currentManeuverIndex: Int,
        snappedShapeIndex: Int,
        distanceToNextManeuverMeters: Double,
        startDistanceMeters: Double,
        isFocusMode: Boolean,
        focusManeuverIndex: Int
    ): RouteManeuver? {
        if (isFocusMode && focusManeuverIndex >= 0) {
            val focusM = route.maneuvers.firstOrNull { it.index == focusManeuverIndex }
            if (focusM != null) {
                return if (focusM.lanes.size >= 2) focusM else null
            }
        }
        if (currentManeuverIndex > 0) {
            val prev = route.maneuvers.getOrNull(currentManeuverIndex - 1)
            if (prev != null && prev.lanes.size >= 2 && snappedShapeIndex >= prev.beginShapeIndex) {
                val distPast = route.geoIndex.distanceBetweenVertices(prev.beginShapeIndex, snappedShapeIndex)
                if (distPast <= AFTER_MANEUVER_METERS) {
                    return prev
                }
            }
        }
        val cur = route.maneuvers.getOrNull(currentManeuverIndex) ?: return null
        if (cur.lanes.size < 2) return null
        if (snappedShapeIndex > cur.beginShapeIndex) {
            val distPast = route.geoIndex.distanceBetweenVertices(cur.beginShapeIndex, snappedShapeIndex)
            if (distPast > AFTER_MANEUVER_METERS) return null
        } else if (distanceToNextManeuverMeters > startDistanceMeters) {
            return null
        }
        return cur
    }

    private fun primaryArrowDirection(info: LaneInfo): LaneDirection =
        info.activeDirections.firstOrNull()
            ?: info.directions.firstOrNull()
            ?: LaneDirection.THROUGH

    internal fun offsetPolylineMeters(
        points: List<LatLon>,
        origin: LatLon,
        rightOffsetMeters: Double
    ): List<LatLon> = LaneOverlayGeometryHelper.offsetPolylineMeters(points, origin, rightOffsetMeters)
}

package com.example

import com.example.map.DisplayLanePlanner
import com.example.map.LaneDisplayShiftController
import com.example.map.LaneMapLayerHelper
import com.example.map.LaneOverlayBuilder
import com.example.map.ManeuverArrowGeometry
import com.example.navigation.AssumedLane
import com.example.navigation.GeoMath
import com.example.navigation.LaneConfidence
import com.example.navigation.LaneDemoScenarios
import com.example.navigation.LaneDirection
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LaneTargetSide
import com.example.navigation.LaneWideningDemoScenarios
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.TravelMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * P6: Unit tests for RahYab Lane Position Display (P1–P5) and the Eugene Oak Alley right-turn scenario.
 */
class LanePositionDisplayTest {

    private fun lane(
        dirs: List<LaneDirection>,
        active: Boolean = false,
        valid: Boolean = active,
        restricted: Boolean = false
    ): LaneInfo = LaneInfo(
        directions = dirs,
        activeDirections = if (active) dirs else emptyList(),
        isRecommended = active || valid,
        isActive = active,
        isValid = valid,
        level = when {
            active -> LaneHighlightTier.ACTIVE
            valid -> LaneHighlightTier.VALID
            else -> LaneHighlightTier.INACTIVE
        },
        isRestrictedForCars = restricted
    )

    // -------------------------------------------------------------------------
    // P1: DisplayLanePlanner
    // -------------------------------------------------------------------------

    @Test
    fun p1_twoLaneTwoWayRightTurn_selectsLane1AtOneAndHalfWidth() {
        val lanes = listOf(
            lane(listOf(LaneDirection.THROUGH), active = false),
            lane(listOf(LaneDirection.RIGHT), active = true)
        )
        val plan = DisplayLanePlanner.plan(
            lanes = lanes,
            isOneWay = false,
            maneuverType = ManeuverType.RIGHT,
            laneConfidence = LaneConfidence.HIGH
        )
        assertNotNull(plan)
        assertEquals(1, plan!!.displayLaneIndex)
        assertEquals(1.5 * LaneOverlayBuilder.LANE_WIDTH_METERS, plan.lateralOffsetMeters, 1e-6)
    }

    @Test
    fun p1_threeLaneOneWayStraight_selectsMiddleLaneAtZeroOffset() {
        val lanes = listOf(
            lane(listOf(LaneDirection.LEFT), active = false),
            lane(listOf(LaneDirection.THROUGH), active = true),
            lane(listOf(LaneDirection.RIGHT), active = false)
        )
        val plan = DisplayLanePlanner.plan(
            lanes = lanes,
            isOneWay = true,
            maneuverType = ManeuverType.STRAIGHT,
            laneConfidence = LaneConfidence.HIGH
        )
        assertNotNull(plan)
        assertEquals(1, plan!!.displayLaneIndex)
        assertEquals(0.0, plan.lateralOffsetMeters, 1e-6)
    }

    @Test
    fun p1_lowConfidenceWithRightHint_selectsRightmostNonRestrictedLane() {
        val lanes = listOf(
            lane(listOf(LaneDirection.LEFT), active = true), // ignored under LOW confidence
            lane(listOf(LaneDirection.THROUGH), active = false),
            lane(listOf(LaneDirection.RIGHT), active = false)
        )
        val plan = DisplayLanePlanner.plan(
            lanes = lanes,
            isOneWay = false,
            maneuverType = ManeuverType.RIGHT,
            laneConfidence = LaneConfidence.LOW,
            sideHint = LaneTargetSide.RIGHT
        )
        assertNotNull(plan)
        assertEquals(2, plan!!.displayLaneIndex)
        assertEquals(2.5 * LaneOverlayBuilder.LANE_WIDTH_METERS, plan.lateralOffsetMeters, 1e-6)
    }

    @Test
    fun p1_restrictedHovOrBusLane_neverChosenAsDisplayLane() {
        // Case A: Restricted lane is marked active, but must be skipped
        val lanesWithRestrictedTarget = listOf(
            lane(listOf(LaneDirection.THROUGH), active = true, restricted = true),
            lane(listOf(LaneDirection.THROUGH), active = false, valid = true, restricted = false),
            lane(listOf(LaneDirection.RIGHT), active = false, restricted = false)
        )
        val plan = DisplayLanePlanner.plan(
            lanes = lanesWithRestrictedTarget,
            isOneWay = true,
            maneuverType = ManeuverType.STRAIGHT,
            laneConfidence = LaneConfidence.HIGH
        )
        assertNotNull(plan)
        assertEquals(1, plan!!.displayLaneIndex)
        assertFalse(lanesWithRestrictedTarget[plan.displayLaneIndex].isRestrictedForCars)

        // Case B: Rightmost lane is bus-only under LOW confidence right turn -> picks rightmost car-usable lane (1)
        val lanesWithBusRight = listOf(
            lane(listOf(LaneDirection.THROUGH), restricted = false),
            lane(listOf(LaneDirection.RIGHT), restricted = false),
            lane(listOf(LaneDirection.RIGHT), restricted = true)
        )
        val lowPlan = DisplayLanePlanner.plan(
            lanes = lanesWithBusRight,
            isOneWay = false,
            maneuverType = ManeuverType.RIGHT,
            laneConfidence = LaneConfidence.LOW
        )
        assertNotNull(lowPlan)
        assertEquals(1, lowPlan!!.displayLaneIndex)

        // Case C: All lanes restricted -> returns null
        val allRestricted = listOf(
            lane(listOf(LaneDirection.THROUGH), active = true, restricted = true),
            lane(listOf(LaneDirection.RIGHT), active = true, restricted = true)
        )
        assertNull(DisplayLanePlanner.plan(allRestricted, isOneWay = true, maneuverType = ManeuverType.RIGHT))
    }

    @Test
    fun p1_multipleTargets_usesAssumedLaneTrackerAndFallsBackToManeuverSide() {
        val lanes = listOf(
            lane(listOf(LaneDirection.THROUGH), active = false),
            lane(listOf(LaneDirection.RIGHT), active = true),
            lane(listOf(LaneDirection.RIGHT), active = true)
        )
        // Assumed LEFTMOST -> closer to lane 1 than lane 2
        val leftAssumed = DisplayLanePlanner.plan(
            lanes = lanes,
            isOneWay = false,
            maneuverType = ManeuverType.RIGHT,
            laneConfidence = LaneConfidence.HIGH,
            assumedLane = AssumedLane.LEFTMOST
        )
        assertEquals(1, leftAssumed?.displayLaneIndex)

        // Assumed RIGHTMOST -> lane 2
        val rightAssumed = DisplayLanePlanner.plan(
            lanes = lanes,
            isOneWay = false,
            maneuverType = ManeuverType.RIGHT,
            laneConfidence = LaneConfidence.HIGH,
            assumedLane = AssumedLane.RIGHTMOST
        )
        assertEquals(2, rightAssumed?.displayLaneIndex)

        // Unknown assumed lane on RIGHT turn -> rightmost target lane (2)
        val unknownRight = DisplayLanePlanner.plan(
            lanes = lanes,
            isOneWay = false,
            maneuverType = ManeuverType.RIGHT,
            laneConfidence = LaneConfidence.HIGH,
            assumedLane = AssumedLane.UNKNOWN
        )
        assertEquals(2, unknownRight?.displayLaneIndex)

        // No target & no side fallback: 2-lane two-way -> lane 0; 3-lane two-way -> lane 1; 3-lane one-way -> lane 1
        val noTarget2 = listOf(lane(listOf(LaneDirection.THROUGH)), lane(listOf(LaneDirection.THROUGH)))
        val noTarget3 = listOf(
            lane(listOf(LaneDirection.THROUGH)),
            lane(listOf(LaneDirection.THROUGH)),
            lane(listOf(LaneDirection.THROUGH))
        )
        assertEquals(0, DisplayLanePlanner.plan(noTarget2, isOneWay = false, maneuverType = ManeuverType.STRAIGHT)?.displayLaneIndex)
        assertEquals(1, DisplayLanePlanner.plan(noTarget3, isOneWay = false, maneuverType = ManeuverType.STRAIGHT)?.displayLaneIndex)
        assertEquals(1, DisplayLanePlanner.plan(noTarget3, isOneWay = true, maneuverType = ManeuverType.STRAIGHT)?.displayLaneIndex)
    }

    // -------------------------------------------------------------------------
    // P2: Smoothstep transitions, zoom fade, and marker/arrow start coincidence
    // -------------------------------------------------------------------------

    @Test
    fun p2_smoothstepEntryAt0_17_5_35m_andExitReturnAfterManeuver() {
        val fullOffset = 5.4
        val startProg = 100.0
        val pivotProg = 300.0

        assertEquals(0.0, LaneDisplayShiftController.computeAlongRouteLateralOffsetMeters(100.0, startProg, pivotProg, fullOffset), 1e-6)
        assertEquals(2.7, LaneDisplayShiftController.computeAlongRouteLateralOffsetMeters(117.5, startProg, pivotProg, fullOffset), 1e-6)
        assertEquals(5.4, LaneDisplayShiftController.computeAlongRouteLateralOffsetMeters(135.0, startProg, pivotProg, fullOffset), 1e-6)
        assertEquals(5.4, LaneDisplayShiftController.computeAlongRouteLateralOffsetMeters(250.0, startProg, pivotProg, fullOffset), 1e-6)
        assertEquals(5.4, LaneDisplayShiftController.computeAlongRouteLateralOffsetMeters(300.0, startProg, pivotProg, fullOffset), 1e-6)

        // Return to 0 over 25 m after maneuver pivot
        assertEquals(2.7, LaneDisplayShiftController.computeAlongRouteLateralOffsetMeters(312.5, startProg, pivotProg, fullOffset), 1e-6)
        assertEquals(0.0, LaneDisplayShiftController.computeAlongRouteLateralOffsetMeters(325.0, startProg, pivotProg, fullOffset), 1e-6)

        // Two-way outgoing continuation keeps +1.8 m outgoing lane offset
        val outgoingOffset = 1.8
        val atHalfExit = LaneDisplayShiftController.computeAlongRouteLateralOffsetMeters(
            progressMeters = 312.5,
            overlayStartProgressMeters = startProg,
            pivotProgressMeters = pivotProg,
            displayOffsetMeters = fullOffset,
            outgoingOffsetMeters = outgoingOffset,
            keepOutgoingOffset = true,
            overlayEndProgressMeters = 330.0
        )
        val atFullExit = LaneDisplayShiftController.computeAlongRouteLateralOffsetMeters(
            progressMeters = 325.0,
            overlayStartProgressMeters = startProg,
            pivotProgressMeters = pivotProg,
            displayOffsetMeters = fullOffset,
            outgoingOffsetMeters = outgoingOffset,
            keepOutgoingOffset = true,
            overlayEndProgressMeters = 330.0
        )
        assertEquals((fullOffset + outgoingOffset) * 0.5, atHalfExit, 1e-6)
        assertEquals(outgoingOffset, atFullExit, 1e-6)
    }

    @Test
    fun p2_markerAndArrowStartCoincideWithin0_3m() {
        val route = LaneWideningDemoScenarios.buildOakAlleyRightTurnRoute()
        val overlay = LaneOverlayBuilder.build(
            route = route,
            currentManeuverIndex = 1,
            snappedShapeIndex = 37, // 30 m before pivot (idx 40)
            distanceToNextManeuverMeters = 30.0,
            travelMode = TravelMode.DRIVE,
            enabled = true,
            startDistanceMeters = 400.0,
            showVehicleInRecommendedLane = true
        )
        assertNotNull(overlay)
        val ov = overlay!!
        assertEquals(1, ov.displayLaneIndex)
        assertEquals(5.4, ov.displayLaneOffsetMeters, 1e-6)

        // Test vehicle at shape index 37 (30 m before turn, inside 40 m arrow stem)
        val markerCenterline = route.shape[37]
        val markerProg = route.geoIndex.vertexProgressMeters(37)
        val controller = LaneDisplayShiftController()
        val shift = controller.computeShift(
            nowMs = 1000L,
            zoom = 17.5,
            route = route,
            overlay = ov,
            markerLat = markerCenterline.lat,
            markerLon = markerCenterline.lon,
            markerBearingDeg = 0f,
            snappedShapeIndex = 37
        )
        val displayedMarker = LatLon(markerCenterline.lat + shift.dLat, markerCenterline.lon + shift.dLon)

        val arrow = ManeuverArrowGeometry.build(
            route = route,
            currentManeuverIndex = 1,
            snappedShapeIndex = 37,
            distanceToNextManeuverMeters = 30.0,
            travelMode = TravelMode.DRIVE,
            laneOverlay = ov,
            isLaneOverlayVisible = true,
            markerRouteProgressMeters = markerProg
        )
        assertNotNull(arrow)
        val arrowStart = arrow!!.points.first()
        val gapMeters = GeoMath.haversineMeters(displayedMarker.lat, displayedMarker.lon, arrowStart.lat, arrowStart.lon)
        assertTrue(
            "Displayed marker and maneuver arrow start must coincide within 0.3 m (actual=${"%.4f".format(gapMeters)} m)",
            gapMeters <= 0.3
        )
    }

    @Test
    fun p2_noShiftBelowMinZoom_andFadesToZeroWithin0_4s() {
        val route = LaneWideningDemoScenarios.buildOakAlleyRightTurnRoute()
        val overlay = LaneOverlayBuilder.build(
            route = route,
            currentManeuverIndex = 1,
            snappedShapeIndex = 30,
            distanceToNextManeuverMeters = 100.0,
            travelMode = TravelMode.DRIVE,
            showVehicleInRecommendedLane = true
        )!!
        val pt = route.shape[30]

        // 1. Starting below LANE_OVERLAY_MIN_ZOOM -> zero shift
        val belowZoomCtrl = LaneDisplayShiftController()
        val belowShift = belowZoomCtrl.computeShift(
            nowMs = 1000L,
            zoom = LaneMapLayerHelper.LANE_OVERLAY_MIN_ZOOM - 0.1,
            route = route,
            overlay = overlay,
            markerLat = pt.lat,
            markerLon = pt.lon,
            markerBearingDeg = 0f,
            snappedShapeIndex = 30
        )
        assertEquals(0.0, belowShift.appliedOffsetMeters, 1e-6)
        assertEquals(0.0, belowShift.dLat, 1e-9)
        assertEquals(0.0, belowShift.dLon, 1e-9)
        assertFalse(belowShift.isAnimatingFade)

        // 2. Active at z17, then zoom drops below z15 -> fades smoothly to 0 within 400 ms (0.4 s)
        val fadeCtrl = LaneDisplayShiftController()
        val activeShift = fadeCtrl.computeShift(1000L, 17.0, route, overlay, pt.lat, pt.lon, 0f, 30)
        assertEquals(5.4, activeShift.appliedOffsetMeters, 1e-4)

        val midFade = fadeCtrl.computeShift(1200L, 14.2, route, overlay, pt.lat, pt.lon, 0f, 30)
        assertTrue("Expected partial fade at 200 ms, got ${midFade.appliedOffsetMeters}", midFade.appliedOffsetMeters in 1.0..4.5)
        assertTrue(midFade.isAnimatingFade)

        val doneFade = fadeCtrl.computeShift(1400L, 14.2, route, overlay, pt.lat, pt.lon, 0f, 30)
        assertEquals(0.0, doneFade.appliedOffsetMeters, 1e-6)
        assertEquals(0.0, doneFade.dLat, 1e-9)
        assertEquals(0.0, doneFade.dLon, 1e-9)
        assertFalse(doneFade.isAnimatingFade)
    }

    // -------------------------------------------------------------------------
    // P3: Right-turn arrow from right lane never crosses left lane polygon
    // -------------------------------------------------------------------------

    @Test
    fun p3_rightTurnArrowFromRightLane_neverCrossesLeftLanePolygon() {
        val route = LaneWideningDemoScenarios.buildOakAlleyRightTurnRoute()
        val pivot = route.shape[40]
        val overlay = LaneOverlayBuilder.build(
            route = route,
            currentManeuverIndex = 1,
            snappedShapeIndex = 36,
            distanceToNextManeuverMeters = 40.0,
            travelMode = TravelMode.DRIVE,
            enabled = true,
            showVehicleInRecommendedLane = true
        )!!

        val laneArrow = ManeuverArrowGeometry.build(
            route = route,
            currentManeuverIndex = 1,
            snappedShapeIndex = 36,
            distanceToNextManeuverMeters = 40.0,
            travelMode = TravelMode.DRIVE,
            laneOverlay = overlay,
            isLaneOverlayVisible = true,
            markerRouteProgressMeters = route.geoIndex.vertexProgressMeters(36)
        )
        assertNotNull(laneArrow)

        // Left lane (lane 0) on Northbound two-way Oak St occupies local East x in [0.0, 3.6] m, North y in [-400.0, 0.0] m
        val localPts = laneArrow!!.points.map { GeoMath.toLocalEastNorth(pivot, it) }
        for (p in localPts) {
            val insideLeftLane = p.eastMeters >= 0.0 && p.eastMeters <= LaneOverlayBuilder.LANE_WIDTH_METERS && p.northMeters <= 0.0
            assertFalse(
                "Arrow vertex (E=${"%.2f".format(p.eastMeters)}, N=${"%.2f".format(p.northMeters)}) must NEVER enter left lane polygon [0..3.6, y<=0]",
                insideLeftLane
            )
            // Every point on a right turn from right lane (E=5.4) onto Eastbound Oak Alley (N=-1.8) stays East of 3.6 m!
            assertTrue(
                "Right-turn arrow vertex must stay East of lane divider 3.6 m (actual E=${"%.2f".format(p.eastMeters)})",
                p.eastMeters > LaneOverlayBuilder.LANE_WIDTH_METERS + 0.5
            )
        }
        // Check every segment against left lane AABB [0.0..3.6] x [-400.0..0.0]
        for (i in 0 until localPts.lastIndex) {
            val a = localPts[i]
            val b = localPts[i + 1]
            assertFalse(
                "Arrow segment $i must NOT intersect left lane polygon",
                segmentIntersectsBox(a.eastMeters, a.northMeters, b.eastMeters, b.northMeters, 0.0, -400.0, 3.6, 0.0)
            )
        }
        // Outgoing leg tip is in Oak Alley's first outgoing lane (South of centerline by 1.8 m)
        val tipLocal = localPts.last()
        assertEquals(-1.8, tipLocal.northMeters, 0.25)
        assertTrue("Arrow tip should advance East along Oak Alley", tipLocal.eastMeters > 15.0)

        // Below overlay zoom -> arrow remains on centerline (E ≈ 0.0 on approach, N ≈ 0.0 on outgoing)
        val centerlineArrow = ManeuverArrowGeometry.build(
            route = route,
            currentManeuverIndex = 1,
            snappedShapeIndex = 36,
            distanceToNextManeuverMeters = 40.0,
            travelMode = TravelMode.DRIVE,
            laneOverlay = overlay,
            isLaneOverlayVisible = false
        )!!
        val centerStart = GeoMath.toLocalEastNorth(pivot, centerlineArrow.points.first())
        val centerTip = GeoMath.toLocalEastNorth(pivot, centerlineArrow.tip)
        assertEquals(0.0, centerStart.eastMeters, 0.1)
        assertEquals(0.0, centerTip.northMeters, 0.1)
    }

    @Test
    fun p3_outgoingOffsetRules_twoWayAndOneWay() {
        // Two-way outgoing -> +0.5 * W
        assertEquals(1.8, DisplayLanePlanner.computeOutgoingLateralOffsetMeters(false, 1, ManeuverType.RIGHT), 1e-6)
        assertEquals(1.8, DisplayLanePlanner.computeOutgoingLateralOffsetMeters(false, 2, ManeuverType.LEFT), 1e-6)
        // One-way outgoing with unknown count -> 0.0
        assertEquals(0.0, DisplayLanePlanner.computeOutgoingLateralOffsetMeters(true, null, ManeuverType.RIGHT), 1e-6)
        // One-way outgoing with 3 lanes -> rightmost (+3.6) for right turn, leftmost (-3.6) for left turn
        assertEquals(3.6, DisplayLanePlanner.computeOutgoingLateralOffsetMeters(true, 3, ManeuverType.RIGHT), 1e-6)
        assertEquals(-3.6, DisplayLanePlanner.computeOutgoingLateralOffsetMeters(true, 3, ManeuverType.LEFT), 1e-6)
    }

    // -------------------------------------------------------------------------
    // P4: Lane change S-curve connector
    // -------------------------------------------------------------------------

    @Test
    fun p4_laneChangeConnector_flowsFromCenterlineToDisplayLaneOver35m() {
        val route = LaneWideningDemoScenarios.buildOakAlleyRightTurnRoute()
        val pivot = route.shape[40]
        val overlay = LaneOverlayBuilder.build(
            route = route,
            currentManeuverIndex = 1,
            snappedShapeIndex = 15,
            distanceToNextManeuverMeters = 250.0,
            travelMode = TravelMode.DRIVE,
            showVehicleInRecommendedLane = true
        )!!
        val conn = overlay.laneChangeConnectorPoints
        assertTrue("Expected S-curve connector with >= 6 vertices", conn.size >= 6)

        val startLocal = GeoMath.toLocalEastNorth(pivot, conn.first())
        val midLocal = GeoMath.toLocalEastNorth(pivot, conn[conn.size / 2])
        val endLocal = GeoMath.toLocalEastNorth(pivot, conn.last())

        assertEquals("Connector starts on centerline", 0.0, startLocal.eastMeters, 0.05)
        assertEquals("Connector midpoint sits at half display offset", 2.7, midLocal.eastMeters, 0.35)
        assertEquals("Connector ends at display lane center", 5.4, endLocal.eastMeters, 0.05)
        assertEquals("Connector spans 35 m along route", 35.0, abs(endLocal.northMeters - startLocal.northMeters), 0.5)
    }

    // -------------------------------------------------------------------------
    // P5: Two-way US double yellow centerline vs one-way white outer edges
    // -------------------------------------------------------------------------

    @Test
    fun p5_twoWayCenterlineIsDoubleYellowDayAndNight_oneWayKeepsWhiteOuterEdges() {
        assertEquals("#F2C94C", LaneMapLayerHelper.centerlineColorHex(isOneWay = false, isNightMode = false))
        assertEquals("#C9A43A", LaneMapLayerHelper.centerlineColorHex(isOneWay = false, isNightMode = true))
        assertEquals("#FFFFFF", LaneMapLayerHelper.centerlineColorHex(isOneWay = true, isNightMode = false))
        assertEquals("#FFFFFF", LaneMapLayerHelper.centerlineColorHex(isOneWay = true, isNightMode = true))
        assertEquals(1.5f, LaneMapLayerHelper.DOUBLE_YELLOW_LINE_WIDTH_PX, 1e-4f)
        assertEquals(3.0f, LaneMapLayerHelper.DOUBLE_YELLOW_SPACING_PX, 1e-4f)

        // Two-way Oak Alley overlay: offset-0 line is double yellow, outerEdgeLines has ONLY right white edge
        val twoWayRoute = LaneWideningDemoScenarios.buildOakAlleyRightTurnRoute()
        val twoWayOverlay = LaneOverlayBuilder.build(twoWayRoute, 1, 30, 100.0, TravelMode.DRIVE)!!
        assertFalse(twoWayOverlay.isOneWay)
        assertTrue("Two-way overlay must emit centerlineYellowPoints", twoWayOverlay.centerlineYellowPoints.size >= 2)
        assertEquals("Two-way overlay must keep only right white outer edge", 1, twoWayOverlay.outerEdgeLines.size)
        assertEquals(2.0 * LaneOverlayBuilder.LANE_WIDTH_METERS, twoWayOverlay.outerEdgeLines.first().offsetMeters, 1e-6)

        // One-way highway overlay: no yellow centerline, BOTH white outer edges kept
        val oneWayRoute = LaneDemoScenarios.buildFourLaneTwoBlueWithHovRoute()
        val oneWayOverlay = LaneOverlayBuilder.build(
            route = oneWayRoute,
            currentManeuverIndex = 1,
            snappedShapeIndex = 30,
            distanceToNextManeuverMeters = 450.0,
            travelMode = TravelMode.DRIVE,
            startDistanceMeters = 1000.0,
            isFocusMode = true,
            focusManeuverIndex = 1
        )!!
        assertTrue(oneWayOverlay.isOneWay)
        assertTrue("One-way overlay must NOT emit yellow centerline", oneWayOverlay.centerlineYellowPoints.isEmpty())
        assertEquals("One-way overlay must keep white outer edges on both sides", 2, oneWayOverlay.outerEdgeLines.size)
    }

    private fun segmentIntersectsBox(
        x0: Double, y0: Double,
        x1: Double, y1: Double,
        minX: Double, minY: Double,
        maxX: Double, maxY: Double
    ): Boolean {
        var t0 = 0.0
        var t1 = 1.0
        val dx = x1 - x0
        val dy = y1 - y0
        val checks = listOf(
            -dx to (x0 - minX),
            dx to (maxX - x0),
            -dy to (y0 - minY),
            dy to (maxY - y0)
        )
        for ((p, q) in checks) {
            if (abs(p) < 1e-12) {
                if (q < 0.0) return false
            } else {
                val r = q / p
                if (p < 0.0) {
                    if (r > t1) return false
                    if (r > t0) t0 = r
                } else {
                    if (r < t0) return false
                    if (r < t1) t1 = r
                }
            }
        }
        return t0 <= t1
    }
}

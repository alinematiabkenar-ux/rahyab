package com.example

import android.graphics.Color as AndroidColor
import com.example.car.CarLaneBitmapRenderer
import com.example.car.CarLanePanelBitmapRenderer
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.map.LaneHighlightColor
import com.example.map.LaneOverlayBuilder
import com.example.map.RouteOverlaySplitter
import com.example.navigation.ActiveNavigationState
import com.example.navigation.LaneConfidence
import com.example.navigation.LaneDemoScenarios
import com.example.navigation.LaneDirection
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LanePanelVisibilityPolicy
import com.example.navigation.LaneSource
import com.example.navigation.LaneTargetSide
import com.example.navigation.LaneTierPalette
import com.example.navigation.LaneVisualTier
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import com.example.navigation.TravelMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * V7: Comprehensive unit tests for the Big, Clear Lane View redesign (V1–V4 & V6; V5 superseded by LANEVOICE):
 * - V1: Shared LaneTierPalette tiers (ACTIVE->STRONG, VALID->LIGHT or STRONG, RESTRICTED never blue, LOW no blue)
 * - V2: 1.5x lane width stops, arrows in every lane, route split/hide along overlay, LOW confidence road-only,
 *       and Turn Focus uncertain draw cap (250 m city / 500 m highway)
 * - V3: Top lane panel visibility for city 3-lane turn, highway exit, lane-strip-only 600 m window, LOW confidence,
 *       and landscape/portrait sizing
 * - V4: Android Auto CarLaneBitmapRenderer & CarLanePanelBitmapRenderer pixel-level tier differentiation
 * - V6: 4-Lane Demo (2 Blue + HOV) scenario structure
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LaneViewRedesignTest {

    @Test
    fun v1_tierPalette_activePlusValid_validPromotion_restrictedAndLowConfidence() {
        val mixedLanes = listOf(
            LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), isRecommended = false, isRestrictedForCars = true, isActive = true, isValid = true, level = LaneHighlightTier.ACTIVE),
            LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), isRecommended = false, isActive = false, isValid = false, level = LaneHighlightTier.INACTIVE),
            LaneInfo(listOf(LaneDirection.THROUGH, LaneDirection.SLIGHT_RIGHT), listOf(LaneDirection.SLIGHT_RIGHT), isRecommended = true, isActive = false, isValid = true, level = LaneHighlightTier.VALID),
            LaneInfo(listOf(LaneDirection.SLIGHT_RIGHT), listOf(LaneDirection.SLIGHT_RIGHT), isActive = true, isValid = true, isRecommended = true, level = LaneHighlightTier.ACTIVE)
        )
        val styles = LaneTierPalette.resolveStylesForLanes(mixedLanes, LaneConfidence.HIGH, LaneHighlightColor.BLUE, isNightMode = false)
        assertEquals(LaneVisualTier.RESTRICTED, styles[0].visualTier)
        assertFalse(styles[0].hasColorFill)
        assertFalse(styles[0].isTarget)
        assertTrue(styles[0].isRestricted)

        assertEquals(LaneVisualTier.ASPHALT, styles[1].visualTier)
        assertFalse(styles[1].hasColorFill)
        assertEquals(LaneTierPalette.INACTIVE_ARROW_ALPHA, styles[1].arrowAlpha, 0.001f)

        assertEquals(LaneVisualTier.LIGHT, styles[2].visualTier)
        assertTrue(styles[2].hasColorFill)
        assertEquals(LaneTierPalette.BLUE_LIGHT_HEX, styles[2].fillHex)
        assertEquals(LaneTierPalette.VALID_OPACITY, styles[2].fillOpacity, 0.001f)
        assertTrue(styles[2].isTarget)

        assertEquals(LaneVisualTier.STRONG, styles[3].visualTier)
        assertTrue(styles[3].hasColorFill)
        assertEquals(LaneTierPalette.BLUE_STRONG_HEX, styles[3].fillHex)
        assertEquals(LaneTierPalette.ACTIVE_OPACITY, styles[3].fillOpacity, 0.001f)
        assertTrue(styles[3].isTarget)

        // When no ACTIVE lane exists, VALID lanes promote to STRONG
        val validOnly = listOf(
            LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), isRecommended = false, level = LaneHighlightTier.INACTIVE),
            LaneInfo(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), isRecommended = true, isValid = true, level = LaneHighlightTier.VALID),
            LaneInfo(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), isRecommended = true, isValid = true, level = LaneHighlightTier.VALID)
        )
        val promoted = LaneTierPalette.resolveStylesForLanes(validOnly, LaneConfidence.HIGH)
        assertEquals(LaneVisualTier.ASPHALT, promoted[0].visualTier)
        assertEquals(LaneVisualTier.STRONG, promoted[1].visualTier)
        assertEquals(LaneVisualTier.STRONG, promoted[2].visualTier)

        // LOW confidence -> zero blue fill across all lanes
        val lowStyles = LaneTierPalette.resolveStylesForLanes(mixedLanes, LaneConfidence.LOW)
        assertTrue(lowStyles.none { it.hasColorFill || it.isTarget })
        assertEquals(LaneVisualTier.RESTRICTED, lowStyles[0].visualTier)
        assertEquals(LaneVisualTier.ASPHALT, lowStyles[3].visualTier)
        assertEquals(0, LaneTierPalette.countHighlightedLanes(mixedLanes, LaneConfidence.LOW))
    }

    @Test
    fun v2_widthScaling_arrowsInEveryLane_routeSplitAndLowConfidenceRoadOnly() {
        // 1.5x lane width scaling across every zoom stop; z18 >= 22 px
        RouteOverlaySplitter.OLD_LANE_WIDTH_STOPS.forEachIndexed { idx, (z, oldW) ->
            val (newZ, newW) = RouteOverlaySplitter.LANE_WIDTH_STOPS[idx]
            assertEquals(z, newZ)
            assertEquals(oldW * 1.5f, newW, 0.01f)
        }
        assertTrue("Zoom 18 width must be >= 22 px", RouteOverlaySplitter.laneWidthAtZoom(18.0) >= 22.0f)

        // Build V6 4-lane route and inspect on-map overlay at 450 m before exit
        val route = LaneDemoScenarios.buildFourLaneTwoBlueWithHovRoute()
        val overlay = LaneOverlayBuilder.build(
            route = route,
            currentManeuverIndex = 1,
            snappedShapeIndex = 30,
            distanceToNextManeuverMeters = 450.0,
            travelMode = TravelMode.DRIVE,
            enabled = true,
            startDistanceMeters = 1000.0,
            isFocusMode = true,
            focusManeuverIndex = 1,
            laneConfidence = LaneConfidence.HIGH
        )
        assertNotNull(overlay)
        val ov = overlay!!
        assertTrue("Road base polyline must be present", ov.roadBasePoints.size >= 2)
        assertEquals("Both solid white outer edges must be present", 2, ov.outerEdgeLines.size)
        assertEquals("3 dashed separators for 4 lanes", 3, ov.separators.size)
        assertEquals(4, ov.lanes.size)
        assertEquals(LaneVisualTier.RESTRICTED, ov.lanes[0].visualTier)
        assertEquals(LaneVisualTier.ASPHALT, ov.lanes[1].visualTier)
        assertEquals(LaneVisualTier.LIGHT, ov.lanes[2].visualTier)
        assertEquals(LaneVisualTier.STRONG, ov.lanes[3].visualTier)

        // Arrows must appear in EVERY lane (0, 1, 2, 3), including large arrow near 40 m before pivot
        val laneIndicesWithArrows = ov.allLaneArrowMarkers.map { it.laneIndex }.toSet()
        assertEquals(setOf(0, 1, 2, 3), laneIndicesWithArrows)
        assertTrue(ov.allLaneArrowMarkers.any { it.laneIndex == 0 && it.isRestricted && !it.isTarget })
        assertTrue(ov.allLaneArrowMarkers.any { it.laneIndex == 1 && !it.isTarget && it.isLargeArrow })
        assertTrue(ov.allLaneArrowMarkers.any { it.laneIndex == 2 && it.isTarget && it.isLargeArrow })
        assertTrue(ov.allLaneArrowMarkers.any { it.laneIndex == 3 && it.isTarget && it.isLargeArrow })

        // Route split hides remaining route line inside overlay segment and resumes after maneuver
        val splitSegments = RouteOverlaySplitter.splitRemainingRouteExcludingOverlay(
            shape = route.shape,
            snappedShapeIndex = 5,
            overlay = ov
        )
        assertEquals("Expected segment before overlay and segment after overlay", 2, splitSegments.size)
        assertTrue(splitSegments[0].size >= 2)
        assertTrue(splitSegments[1].size >= 2)
        assertEquals(route.shape.last(), splitSegments[1].last())

        // LOW confidence still builds road base, edges, separators & arrows with ZERO blue fills
        val lowOverlay = LaneOverlayBuilder.build(
            route = route,
            currentManeuverIndex = 1,
            snappedShapeIndex = 30,
            distanceToNextManeuverMeters = 450.0,
            travelMode = TravelMode.DRIVE,
            enabled = true,
            startDistanceMeters = 1000.0,
            isFocusMode = true,
            focusManeuverIndex = 1,
            laneConfidence = LaneConfidence.LOW
        )
        assertNotNull(lowOverlay)
        assertTrue(lowOverlay!!.lanes.none { it.visualTier == LaneVisualTier.STRONG || it.visualTier == LaneVisualTier.LIGHT || it.isTarget })
        assertTrue(lowOverlay.outgoingRampPath.isEmpty())
        assertEquals(setOf(0, 1, 2, 3), lowOverlay.allLaneArrowMarkers.map { it.laneIndex }.toSet())
    }

    @Test
    fun v2_turnFocusUncertainDrawDistanceCappedAt250mCityAnd500mHighway() {
        val base = LaneDemoScenarios.buildFourLaneTwoBlueWithHovRoute()
        // Corrupt upstream edge counts right before the split so certain-count stops immediately
        val uncertainCounts = base.shape.indices.associateWith { idx ->
            if (idx < 45) 1 else 2 // diff > 1 vs 4-lane maneuver
        }
        val uncertainHwy = base.copy(edgeLaneCountsByShapeIndex = uncertainCounts)
        val hwyOverlay = LaneOverlayBuilder.build(
            route = uncertainHwy,
            currentManeuverIndex = 1,
            snappedShapeIndex = 10,
            distanceToNextManeuverMeters = 900.0,
            travelMode = TravelMode.DRIVE,
            enabled = true,
            startDistanceMeters = 1000.0,
            isFocusMode = true,
            focusManeuverIndex = 1
        )
        assertNotNull("Uncertain highway Turn Focus must still draw road overlay", hwyOverlay)
        val hwyDrawnLen = polylineMeters(hwyOverlay!!.roadBasePoints)
        assertTrue("Uncertain highway overlay must be capped near <= 550 m, got $hwyDrawnLen", hwyDrawnLen in 200.0..560.0)

        val cityManeuver = base.maneuvers[1].copy(
            type = ManeuverType.RIGHT,
            isHighwayRoad = false,
            isHighwayExitOrSplit = false
        )
        val uncertainCity = uncertainHwy.copy(maneuvers = listOf(base.maneuvers[0], cityManeuver, base.maneuvers[2]))
        val cityOverlay = LaneOverlayBuilder.build(
            route = uncertainCity,
            currentManeuverIndex = 1,
            snappedShapeIndex = 10,
            distanceToNextManeuverMeters = 900.0,
            travelMode = TravelMode.DRIVE,
            enabled = true,
            startDistanceMeters = 1000.0,
            isFocusMode = true,
            focusManeuverIndex = 1
        )
        assertNotNull("Uncertain city Turn Focus must still draw road overlay", cityOverlay)
        val cityDrawnLen = polylineMeters(cityOverlay!!.roadBasePoints)
        assertTrue("Uncertain city overlay must be capped near <= 290 m, got $cityDrawnLen", cityDrawnLen in 120.0..295.0)
    }

    @Test
    fun v3_topPanelVisibility_city3Lane_highwayExit_600mWindow_lowConfidenceAndSizing() {
        val city3Lane = RouteManeuver(
            index = 1, type = ManeuverType.RIGHT, instructionEn = "Turn right on Oak St",
            streetNames = listOf("Oak St"), lengthMeters = 400.0, timeSeconds = 30.0,
            beginShapeIndex = 10, endShapeIndex = 20, lat = 44.05, lon = -123.09,
            lanes = listOf(
                LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), isRecommended = false, level = LaneHighlightTier.INACTIVE),
                LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), isRecommended = false, level = LaneHighlightTier.INACTIVE),
                LaneInfo(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), isRecommended = true, isActive = true, isValid = true, level = LaneHighlightTier.ACTIVE)
            ),
            laneSource = LaneSource.DIRECT
        )
        val cityDecision = LaneGuidanceDecision.evaluate(city3Lane, edgeLaneCountBeforeManeuver = 3)
        // Visible during Turn Focus
        val cityVis = LanePanelVisibilityPolicy.evaluate(
            isRerouting = false, isDriveMode = true, decision = cityDecision,
            turnFocusActive = true, showLaneStrip = false
        )
        assertTrue(cityVis.visible && cityVis.showBlueFill && !cityVis.showSideHint)

        // Visible in lane-strip-only <= 600 m window even when Turn Focus is OFF
        val stripVis = LanePanelVisibilityPolicy.evaluate(
            isRerouting = false, isDriveMode = true, decision = cityDecision,
            turnFocusActive = false, showLaneStrip = false, laneStripSettingEnabled = true,
            distanceToManeuverMeters = 520.0
        )
        assertTrue(stripVis.visible && stripVis.showBlueFill)

        // Highway exit LOW confidence -> panel STILL visible, ZERO blue fill, side hint shown
        val hwyManeuver = LaneDemoScenarios.buildFourLaneTwoBlueWithHovRoute().maneuvers[1]
        val lowDecision = LaneGuidanceDecision.evaluate(hwyManeuver, isReportedWrongByUser = true)
        assertEquals(LaneConfidence.LOW, lowDecision.confidence)
        val lowVis = LanePanelVisibilityPolicy.evaluate(
            isRerouting = false, isDriveMode = true, decision = lowDecision,
            turnFocusActive = true, showLaneStrip = true
        )
        assertTrue("LOW confidence must still show top panel", lowVis.visible)
        assertFalse("LOW confidence must have zero blue fill", lowVis.showBlueFill)
        assertTrue("LOW confidence must show side-hint text", lowVis.showSideHint)
        assertEquals(LaneTargetSide.RIGHT, lowVis.sideHint)

        // Hidden when rerouting
        assertFalse(
            LanePanelVisibilityPolicy.evaluate(
                isRerouting = true, isDriveMode = true, decision = cityDecision,
                turnFocusActive = true, showLaneStrip = true
            ).visible
        )

        // Portrait vs Landscape sizing
        val portrait = LanePanelVisibilityPolicy.computeSizing(availableWidthDp = 390f, laneCount = 4, compact = false)
        assertFalse(portrait.isLandscapeConstrained)
        assertNull(portrait.maxPanelWidthDp)
        assertTrue(portrait.laneHeightDp >= 110f)

        val landscape = LanePanelVisibilityPolicy.computeSizing(availableWidthDp = 900f, laneCount = 4, compact = false)
        assertTrue(landscape.isLandscapeConstrained)
        assertEquals(900f * 0.38f, landscape.maxPanelWidthDp!!, 0.5f)
    }

    @Test
    fun v4_and_v6_carLaneBitmapsDistinguishStrongLightAsphaltAndLowConfidence() {
        val route = LaneDemoScenarios.buildFourLaneTwoBlueWithHovRoute()
        val maneuver = route.maneuvers[1]
        assertEquals(4, maneuver.lanes.size)
        assertTrue(maneuver.lanes[0].isRestrictedForCars)
        assertEquals(LaneHighlightTier.VALID, maneuver.lanes[2].highlightTier)
        assertEquals(LaneHighlightTier.ACTIVE, maneuver.lanes[3].highlightTier)

        val decision = LaneGuidanceDecision.evaluate(maneuver, edgeLaneCountBeforeManeuver = 4)
        assertEquals(LaneConfidence.HIGH, decision.confidence)
        assertEquals(listOf(3), decision.preferredIndices)
        assertEquals(listOf(2), decision.otherValidIndices)

        // Car Step lanes bitmap (CarLaneBitmapRenderer): lane 0/1 asphalt, lane 2 LIGHT blue, lane 3 STRONG blue
        val stripBmp = CarLaneBitmapRenderer.renderLanesBitmap(
            lanes = maneuver.lanes,
            confidence = LaneConfidence.HIGH,
            decision = decision,
            highlightColor = LaneHighlightColor.BLUE,
            isNightMode = true
        )
        assertNotNull(stripBmp)
        val cellW = CarLaneBitmapRenderer.LANE_CELL_WIDTH_PX
        val sampleY = CarLaneBitmapRenderer.LANE_CELL_HEIGHT_PX - 14
        val p0 = stripBmp!!.getPixel(0 * cellW + 6, sampleY) // HOV restricted -> asphalt
        val p2 = stripBmp.getPixel(2 * cellW + 6, sampleY) // VALID -> LIGHT blue (#64B5F6)
        val p3 = stripBmp.getPixel(3 * cellW + 6, sampleY) // ACTIVE -> STRONG blue (#1E88E5)
        assertTrue("Lane 0 (HOV) must be asphalt gray, got #${Integer.toHexString(p0)}", abs(AndroidColor.blue(p0) - AndroidColor.red(p0)) < 40)
        assertTrue("Lane 2 (VALID) must be light blue (B > R + 80), got #${Integer.toHexString(p2)}", AndroidColor.blue(p2) > AndroidColor.red(p2) + 80)
        assertTrue("Lane 3 (ACTIVE) must be strong blue (B > R + 120), got #${Integer.toHexString(p3)}", AndroidColor.blue(p3) > AndroidColor.red(p3) + 120)
        assertTrue("LIGHT blue #${Integer.toHexString(p2)} must have higher R+G luminance than STRONG blue #${Integer.toHexString(p3)}",
            (AndroidColor.red(p2) + AndroidColor.green(p2)) > (AndroidColor.red(p3) + AndroidColor.green(p3)) + 30)

        // Car Turn Focus panel bitmap (CarLanePanelBitmapRenderer) for HIGH & LOW confidence
        val navHigh = ActiveNavigationState(
            isNavigating = true,
            route = route,
            currentManeuverIndex = 1,
            distanceToNextManeuverMeters = 480.0,
            turnFocusActive = true,
            turnFocusManeuverIndex = 1,
            laneConfidence = LaneConfidence.HIGH,
            laneDecision = decision,
            travelMode = TravelMode.DRIVE
        )
        val specHigh = CarLanePanelBitmapRenderer.buildPanelSpec(navHigh, DistanceUnit.IMPERIAL, AppLanguage.ENGLISH)
        assertNotNull(specHigh)
        assertFalse(specHigh!!.isLowConfidence)
        assertEquals("EXIT 194B", specHigh.exitBadgeText)
        val panelHigh = CarLanePanelBitmapRenderer.renderPanelBitmap(specHigh, LaneHighlightColor.BLUE, isNightMode = true)
        assertNotNull(panelHigh)
        assertEquals(CarLanePanelBitmapRenderer.PANEL_WIDTH_PX, panelHigh!!.width)
        assertEquals(CarLanePanelBitmapRenderer.PANEL_HEIGHT_PX, panelHigh.height)

        val navLow = navHigh.copy(
            laneConfidence = LaneConfidence.LOW,
            laneSideHint = LaneTargetSide.RIGHT
        )
        val specLow = CarLanePanelBitmapRenderer.buildPanelSpec(navLow, DistanceUnit.IMPERIAL, AppLanguage.ENGLISH)
        assertNotNull(specLow)
        assertTrue(specLow!!.isLowConfidence)
        assertEquals("Use the right lanes", specLow.footerText)
        val panelLow = CarLanePanelBitmapRenderer.renderPanelBitmap(specLow, LaneHighlightColor.BLUE, isNightMode = true)
        assertNotNull(panelLow)
        // Lane 3 fill inside LOW confidence panel must have zero blue tint
        val lowLane3Px = panelLow!!.getPixel(430, 80)
        assertTrue("LOW confidence car panel must have zero blue fill", abs(AndroidColor.blue(lowLane3Px) - AndroidColor.red(lowLane3Px)) < 35)
    }

    private fun polylineMeters(pts: List<LatLon>): Double {
        var total = 0.0
        for (i in 0 until pts.lastIndex) {
            total += com.example.data.search.OfflinePlaceSearchEngine.haversineMeters(
                pts[i].lat, pts[i].lon, pts[i + 1].lat, pts[i + 1].lon
            )
        }
        return total
    }
}

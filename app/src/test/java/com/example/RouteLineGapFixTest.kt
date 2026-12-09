package com.example

import com.example.data.search.OfflinePlaceSearchEngine
import com.example.map.LaneMapLayerHelper
import com.example.map.LaneOverlayBuilder
import com.example.map.LaneOverlayData
import com.example.map.LaneStripFeature
import com.example.map.MapStyleBuilder
import com.example.map.RouteOverlaySplitter
import com.example.navigation.LaneConfidence
import com.example.navigation.LaneDemoScenarios
import com.example.navigation.LaneDirection
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LaneSource
import com.example.navigation.LaneWideningDemoScenarios
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import com.example.navigation.TravelMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.random.Random

/**
 * L5: Unit tests for the Blue Route Line Gap Fix (ROUTELINE L1–L4):
 * - Randomized and real demo overlays: split route segments + overlay gap cover remaining route within 1 m.
 * - Null overlay yields empty gap and full unsplit remaining route.
 * - L3 guards prevent splitting when lane features/road base/layers/setting are invalid or in preview.
 * - L3 clamp limits hidden span to <= 1000 m highway, <= 600 m city, and <= 60 m after maneuver.
 * - L1/L2/L4 zoom & style consistency across PHONE and CAR profiles.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RouteLineGapFixTest {

    @Test
    fun randomizedOverlays_splitPlusGapCoverRemainingRouteWithin1Meter() {
        val rng = Random(20261204)
        val shape = buildStraightNorthShape(pointCount = 120, stepMeters = 15.0)

        repeat(40) { trial ->
            val ovStart = rng.nextInt(5, 75)
            val ovEnd = rng.nextInt(ovStart + 2, shape.lastIndex - 2)
            val startPt = if (rng.nextBoolean()) lerp(shape[ovStart], shape[ovStart + 1], rng.nextDouble(0.1, 0.9)) else null
            val endPt = if (rng.nextBoolean()) lerp(shape[ovEnd - 1], shape[ovEnd], rng.nextDouble(0.1, 0.9)) else null
            val overlay = sampleOverlay(shape, 1, ovStart, ovEnd, startPt, endPt)

            val snapCandidates = listOf(
                0, (ovStart - 2).coerceAtLeast(0), ovStart, (ovStart + ovEnd) / 2,
                ovEnd - 1, ovEnd, (ovEnd + 3).coerceAtMost(shape.lastIndex - 1)
            ).distinct()

            for (snap in snapCandidates) {
                val expectedRemainingMeters = polylineMeters(shape.subList(snap, shape.size))
                val splitSegments = RouteOverlaySplitter.splitRemainingRouteExcludingOverlay(shape, snap, overlay)
                val gap = RouteOverlaySplitter.extractOverlayGap(shape, snap, overlay)

                val coveredMeters = splitSegments.sumOf { polylineMeters(it) } + polylineMeters(gap)
                assertEquals("Trial $trial snap=$snap ov=[$ovStart..$ovEnd]", expectedRemainingMeters, coveredMeters, 1.0)

                if (gap.size >= 2 && snap < ovStart && splitSegments.isNotEmpty()) {
                    assertTrue(distanceMeters(splitSegments.first().last(), gap.first()) < 0.2)
                }
                if (gap.size >= 2 && splitSegments.isNotEmpty() && ovEnd < shape.lastIndex) {
                    assertTrue(distanceMeters(gap.last(), splitSegments.last().first()) < 0.2)
                }
            }
        }
    }

    @Test
    fun realDemoOverlays_splitPlusGapCoverRemainingRouteWithin1Meter() {
        val routes = listOf(
            LaneDemoScenarios.buildFourLaneTwoBlueWithHovRoute(),
            LaneWideningDemoScenarios.buildCityLeftPocketWideningRoute()
        )
        for (route in routes) {
            val maneuver = route.maneuvers[1]
            val overlay = LaneOverlayBuilder.build(
                route = route, currentManeuverIndex = 1, snappedShapeIndex = 5,
                distanceToNextManeuverMeters = 350.0, travelMode = TravelMode.DRIVE,
                enabled = true, startDistanceMeters = 1000.0, isFocusMode = true,
                focusManeuverIndex = 1, laneConfidence = LaneConfidence.HIGH
            )
            assertNotNull("Demo route ${route.id} should produce a valid lane overlay", overlay)
            val effective = RouteOverlaySplitter.resolveEffectiveOverlayForSplit(
                route = route, overlay = overlay, isNavigating = true,
                laneHighlightEnabled = true, laneLayersReady = true
            )
            assertNotNull(effective)

            val snaps = listOf(
                0, 5, effective!!.overlayStartShapeIndex,
                maneuver.beginShapeIndex - 1, maneuver.beginShapeIndex, effective.overlayEndShapeIndex
            ).map { it.coerceIn(0, route.shape.lastIndex - 1) }.distinct()

            for (snap in snaps) {
                val expected = polylineMeters(route.shape.subList(snap, route.shape.size))
                val split = RouteOverlaySplitter.splitRemainingRouteExcludingOverlay(route.shape, snap, effective)
                val gap = RouteOverlaySplitter.extractOverlayGap(route.shape, snap, effective)
                assertEquals(
                    "Route ${route.id} snap=$snap",
                    expected, split.sumOf { polylineMeters(it) } + polylineMeters(gap), 1.0
                )
            }
        }
    }

    @Test
    fun nullOverlay_returnsEmptyGapAndFullUnsplitRoute() {
        val shape = buildStraightNorthShape(pointCount = 40, stepMeters = 20.0)
        val snap = 7
        val gap = RouteOverlaySplitter.extractOverlayGap(shape, snap, null)
        val segments = RouteOverlaySplitter.splitRemainingRouteExcludingOverlay(shape, snap, null)

        assertTrue("Gap must be empty when overlay is null", gap.isEmpty())
        assertEquals(1, segments.size)
        assertEquals(shape.subList(snap, shape.size), segments.first())
    }

    @Test
    fun l3Guards_keepFullRouteIntactWhenPreconditionsFail() {
        val route = buildLongTestRoute(isHighway = false, pointCount = 120, stepMeters = 15.0, pivotIdx = 80)
        val validOverlay = sampleOverlay(route.shape, maneuverIndex = 1, ovStart = 60, ovEnd = 82)

        assertNotNull(RouteOverlaySplitter.resolveEffectiveOverlayForSplit(route, validOverlay, true, true, true))

        // Empty lane features
        assertNull(RouteOverlaySplitter.resolveEffectiveOverlayForSplit(route, validOverlay.copy(lanes = emptyList()), true, true, true))
        // Lane features with < 2 points
        val degenerate = validOverlay.copy(lanes = validOverlay.lanes.map { it.copy(points = listOf(route.shape[60])) })
        assertNull(RouteOverlaySplitter.resolveEffectiveOverlayForSplit(route, degenerate, true, true, true))
        // Road base < 2 points
        assertNull(RouteOverlaySplitter.resolveEffectiveOverlayForSplit(route, validOverlay.copy(roadBasePoints = listOf(route.shape[60])), true, true, true))
        // Lane layers not ready (style unloaded or registration exception)
        assertNull(RouteOverlaySplitter.resolveEffectiveOverlayForSplit(route, validOverlay, true, true, laneLayersReady = false))
        // Lane highlight disabled
        assertNull(RouteOverlaySplitter.resolveEffectiveOverlayForSplit(route, validOverlay, true, laneHighlightEnabled = false, laneLayersReady = true))
    }

    @Test
    fun routePreviewNotNavigating_neverSplitsRoute() {
        val route = buildLongTestRoute(isHighway = true, pointCount = 100, stepMeters = 20.0, pivotIdx = 70)
        val validOverlay = sampleOverlay(route.shape, maneuverIndex = 1, ovStart = 45, ovEnd = 72)

        val effectivePreview = RouteOverlaySplitter.resolveEffectiveOverlayForSplit(
            route = route, overlay = validOverlay, isNavigating = false,
            laneHighlightEnabled = true, laneLayersReady = true
        )
        assertNull("Route preview (isNavigating = false) must never split route", effectivePreview)

        val segments = RouteOverlaySplitter.splitRemainingRouteExcludingOverlay(route.shape, 0, effectivePreview)
        val gap = RouteOverlaySplitter.extractOverlayGap(route.shape, 0, effectivePreview)
        assertEquals(1, segments.size)
        assertEquals(route.shape, segments.first())
        assertTrue(gap.isEmpty())
    }

    @Test
    fun l3Clamp_limitsHiddenSpanTo1000mHighway600mCityAnd60mAfterManeuver() {
        // Highway: 2000 m route, maneuver at idx 160; oversized overlay 1400 m before + 150 m after
        val hwyRoute = buildLongTestRoute(isHighway = true, pointCount = 201, stepMeters = 10.0, pivotIdx = 160)
        val clampedHwy = RouteOverlaySplitter.resolveEffectiveOverlayForSplit(
            hwyRoute, sampleOverlay(hwyRoute.shape, 1, 20, 175), true, true, true
        )
        assertNotNull(clampedHwy)
        val hwyGap = RouteOverlaySplitter.extractOverlayGap(hwyRoute.shape, 0, clampedHwy)
        val hwyBefore = distanceMeters(hwyGap.first(), hwyRoute.shape[160])
        val hwyAfter = distanceMeters(hwyRoute.shape[160], hwyGap.last())
        assertTrue("Highway before=$hwyBefore", hwyBefore <= RouteOverlaySplitter.MAX_HIDE_BEFORE_HIGHWAY_METERS + 1.5)
        assertTrue("Highway after=$hwyAfter", hwyAfter <= RouteOverlaySplitter.MAX_HIDE_AFTER_MANEUVER_METERS + 1.5)
        val hwySplit = RouteOverlaySplitter.splitRemainingRouteExcludingOverlay(hwyRoute.shape, 0, clampedHwy)
        assertEquals(2, hwySplit.size)
        assertEquals(polylineMeters(hwyRoute.shape), hwySplit.sumOf { polylineMeters(it) } + polylineMeters(hwyGap), 1.0)

        // City: 1500 m route, maneuver at idx 110; oversized overlay 900 m before + 120 m after
        val cityRoute = buildLongTestRoute(isHighway = false, pointCount = 151, stepMeters = 10.0, pivotIdx = 110)
        val clampedCity = RouteOverlaySplitter.resolveEffectiveOverlayForSplit(
            cityRoute, sampleOverlay(cityRoute.shape, 1, 20, 122), true, true, true
        )
        assertNotNull(clampedCity)
        val cityGap = RouteOverlaySplitter.extractOverlayGap(cityRoute.shape, 0, clampedCity)
        val cityBefore = distanceMeters(cityGap.first(), cityRoute.shape[110])
        val cityAfter = distanceMeters(cityRoute.shape[110], cityGap.last())
        assertTrue("City before=$cityBefore", cityBefore <= RouteOverlaySplitter.MAX_HIDE_BEFORE_CITY_METERS + 1.5)
        assertTrue("City after=$cityAfter", cityAfter <= RouteOverlaySplitter.MAX_HIDE_AFTER_MANEUVER_METERS + 1.5)
        val citySplit = RouteOverlaySplitter.splitRemainingRouteExcludingOverlay(cityRoute.shape, 0, clampedCity)
        assertEquals(2, citySplit.size)
        assertEquals(polylineMeters(cityRoute.shape), citySplit.sumOf { polylineMeters(it) } + polylineMeters(cityGap), 1.0)
    }

    @Test
    fun zoomThresholdConsistency_laneOverlayMinZoomMatchesGapLayerMaxZoomOnPhoneAndCar() {
        assertEquals(15.0f, LaneMapLayerHelper.LANE_OVERLAY_MIN_ZOOM, 0.0001f)
        assertTrue(LaneMapLayerHelper.ALL_LANE_LAYER_IDS.size >= 7)
        assertTrue(LaneMapLayerHelper.LAYER_LANE_CONNECTOR in LaneMapLayerHelper.ALL_LANE_LAYER_IDS)

        val expectedZoom = LaneMapLayerHelper.LANE_OVERLAY_MIN_ZOOM.toDouble()
        for (profile in listOf(MapStyleBuilder.StyleProfile.PHONE, MapStyleBuilder.StyleProfile.CAR)) {
            for (night in listOf(false, true)) {
                val root = JSONObject(
                    MapStyleBuilder.buildOfflineStyleJson(
                        installedPmtiles = emptyList(), isNightMode = night,
                        useDevOnlineBasemap = false, styleProfile = profile
                    )
                )
                assertTrue(root.getJSONObject("sources").has(MapStyleBuilder.SOURCE_ROUTE_OVERLAY_GAP))

                val layers = root.getJSONArray("layers")
                val byId = LinkedHashMap<String, Pair<Int, JSONObject>>()
                for (i in 0 until layers.length()) {
                    val layer = layers.getJSONObject(i)
                    byId[layer.getString("id")] = i to layer
                }

                val (primaryCasingIdx, primaryCasing) = byId[MapStyleBuilder.LAYER_PRIMARY_ROUTE_CASING]!!
                val (gapCasingIdx, gapCasing) = byId[MapStyleBuilder.LAYER_ROUTE_OVERLAY_GAP_CASING]!!
                val (primaryIdx, primary) = byId[MapStyleBuilder.LAYER_PRIMARY_ROUTE]!!
                val (gapIdx, gap) = byId[MapStyleBuilder.LAYER_ROUTE_OVERLAY_GAP]!!

                assertEquals(primaryCasingIdx + 1, gapCasingIdx)
                assertEquals(primaryIdx + 1, gapIdx)
                assertEquals(MapStyleBuilder.SOURCE_ROUTE_OVERLAY_GAP, gapCasing.getString("source"))
                assertEquals(MapStyleBuilder.SOURCE_ROUTE_OVERLAY_GAP, gap.getString("source"))
                assertEquals(expectedZoom, gapCasing.getDouble("maxzoom"), 0.0001)
                assertEquals(expectedZoom, gap.getDouble("maxzoom"), 0.0001)
                assertEquals(primary.getJSONObject("paint").getDouble("line-width"), gap.getJSONObject("paint").getDouble("line-width"), 0.0001)
                assertEquals(primaryCasing.getJSONObject("paint").getDouble("line-width"), gapCasing.getJSONObject("paint").getDouble("line-width"), 0.0001)
                assertEquals(primary.getJSONObject("layout").toString(), gap.getJSONObject("layout").toString())
            }
        }

        val helperFile = listOf(
            File("app/src/main/java/com/example/map/LaneMapLayerHelper.kt"),
            File("src/main/java/com/example/map/LaneMapLayerHelper.kt")
        ).firstOrNull { it.exists() }
        assertNotNull("Expected LaneMapLayerHelper.kt on disk", helperFile)
        val helperSource = helperFile!!.readText()
        val minZoomAssignments = Regex("""minZoom\s*=\s*LANE_OVERLAY_MIN_ZOOM""").findAll(helperSource).count()
        assertEquals("All lane overlay layers must use LANE_OVERLAY_MIN_ZOOM", LaneMapLayerHelper.ALL_LANE_LAYER_IDS.size, minZoomAssignments)
        assertTrue(!helperSource.contains("minZoom = 14.5f"))
    }

    private fun buildStraightNorthShape(pointCount: Int, stepMeters: Double): List<LatLon> {
        val degPerStep = stepMeters / 111_195.0
        return List(pointCount) { i -> LatLon(44.05 + i * degPerStep, -123.09) }
    }

    private fun buildLongTestRoute(isHighway: Boolean, pointCount: Int, stepMeters: Double, pivotIdx: Int): OfflineRoute {
        val shape = buildStraightNorthShape(pointCount, stepMeters)
        val lanes = listOf(
            LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), isRecommended = false, level = LaneHighlightTier.INACTIVE),
            LaneInfo(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), isRecommended = true, isActive = true, isValid = true, level = LaneHighlightTier.ACTIVE)
        )
        val maneuvers = listOf(
            RouteManeuver(
                index = 0, type = ManeuverType.DEPART, instructionEn = "Head north",
                streetNames = listOf(if (isHighway) "I-5" else "Oak St"),
                lengthMeters = pivotIdx * stepMeters, timeSeconds = 60.0,
                beginShapeIndex = 0, endShapeIndex = pivotIdx, lat = shape[0].lat, lon = shape[0].lon
            ),
            RouteManeuver(
                index = 1, type = if (isHighway) ManeuverType.EXIT_RIGHT else ManeuverType.RIGHT,
                instructionEn = if (isHighway) "Take exit right" else "Turn right",
                streetNames = listOf("Target Rd"),
                lengthMeters = (pointCount - 1 - pivotIdx) * stepMeters, timeSeconds = 20.0,
                beginShapeIndex = pivotIdx, endShapeIndex = pointCount - 1,
                lat = shape[pivotIdx].lat, lon = shape[pivotIdx].lon,
                lanes = lanes, laneSource = LaneSource.DIRECT,
                isHighwayRoad = isHighway, isHighwayExitOrSplit = isHighway
            )
        )
        return OfflineRoute(
            id = if (isHighway) "test_hwy" else "test_city",
            summaryLabel = if (isHighway) "I-5 Test" else "City Test",
            distanceMeters = (pointCount - 1) * stepMeters,
            durationSeconds = 80.0,
            shape = shape,
            maneuvers = maneuvers
        )
    }

    private fun sampleOverlay(
        shape: List<LatLon>,
        maneuverIndex: Int,
        ovStart: Int,
        ovEnd: Int,
        startPt: LatLon? = null,
        endPt: LatLon? = null
    ): LaneOverlayData {
        val basePts = shape.subList(ovStart, (ovEnd + 1).coerceAtMost(shape.size))
        return LaneOverlayData(
            maneuverIndex = maneuverIndex, isOneWay = true,
            lanes = listOf(
                LaneStripFeature(0, false, LaneDirection.THROUGH, basePts, -1.8),
                LaneStripFeature(1, true, LaneDirection.RIGHT, basePts, 1.8)
            ),
            separators = emptyList(), arrowMarkers = emptyList(), roadBasePoints = basePts,
            overlayStartShapeIndex = ovStart, overlayEndShapeIndex = ovEnd,
            overlayStartPoint = startPt, overlayEndPoint = endPt
        )
    }

    private fun lerp(a: LatLon, b: LatLon, t: Double): LatLon =
        LatLon(a.lat + (b.lat - a.lat) * t, a.lon + (b.lon - a.lon) * t)

    private fun distanceMeters(a: LatLon, b: LatLon): Double =
        OfflinePlaceSearchEngine.haversineMeters(a.lat, a.lon, b.lat, b.lon)

    private fun polylineMeters(pts: List<LatLon>): Double {
        var total = 0.0
        for (i in 0 until pts.lastIndex) total += distanceMeters(pts[i], pts[i + 1])
        return total
    }
}

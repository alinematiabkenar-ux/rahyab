package com.example

import com.example.data.packs.AdvancedExitMatcher
import com.example.data.packs.AdvancedOsmLaneWayRecord
import com.example.data.packs.AdvancedRoadCounts
import com.example.data.packs.AdvancedRoadDataMatcher
import com.example.data.packs.AdvancedRoadDataReader
import com.example.data.packs.AdvancedRoadExitRecord
import com.example.data.packs.AdvancedRoadPackEntry
import com.example.data.packs.AdvancedRoadSegmentRecord
import com.example.data.packs.InstalledAdvancedRoadPack
import com.example.i18n.AppLanguage
import com.example.map.LaneHighlightColor
import com.example.map.LaneOverlayBuilder
import com.example.navigation.AdvancedLaneEnricher
import com.example.navigation.AdvancedRoadRouteEnricher
import com.example.navigation.LaneConfidence
import com.example.navigation.LaneDirection
import com.example.navigation.LaneDisplaySurface
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LaneSectionProfiler
import com.example.navigation.LaneSource
import com.example.navigation.LaneTierPalette
import com.example.navigation.LaneVisualTier
import com.example.navigation.LaneVoiceCueBuilder
import com.example.navigation.LaneWideningStatus
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import com.example.navigation.TravelMode
import com.example.navigation.ValhallaPolylineAndGeo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AdvancedLanesAndExitsTest {

    private fun straightShape(lat0: Double, lon0: Double, points: Int, stepDeg: Double = 0.0005): List<LatLon> =
        List(points) { i -> LatLon(lat0 + i * stepDeg, lon0) }

    private fun lane(
        dirs: List<LaneDirection>,
        activeDirs: List<LaneDirection> = emptyList(),
        tier: LaneHighlightTier = LaneHighlightTier.INACTIVE,
        restricted: Boolean = false
    ) = LaneInfo(
        directions = dirs,
        activeDirections = activeDirs,
        isRecommended = tier != LaneHighlightTier.INACTIVE,
        isActive = tier == LaneHighlightTier.ACTIVE,
        isValid = tier == LaneHighlightTier.VALID,
        level = tier,
        isUnmarkedSlot = dirs.isEmpty(),
        isRestrictedForCars = restricted
    )

    private fun makeManeuver(
        index: Int = 0,
        type: ManeuverType,
        instruction: String,
        lengthMeters: Double = 0.0,
        timeSeconds: Double = 0.0,
        lat: Double = 44.05,
        lon: Double = -123.09,
        streetNames: List<String> = emptyList(),
        lanes: List<LaneInfo> = emptyList(),
        laneSource: LaneSource = if (lanes.isNotEmpty()) LaneSource.DIRECT else LaneSource.NONE,
        beginShapeIndex: Int = 0,
        endShapeIndex: Int = 1,
        hasRoadLaneGeometry: Boolean = true
    ) = RouteManeuver(
        index = index,
        type = type,
        instructionEn = instruction,
        streetNames = streetNames,
        lengthMeters = lengthMeters,
        timeSeconds = timeSeconds,
        beginShapeIndex = beginShapeIndex,
        endShapeIndex = endShapeIndex,
        lat = lat,
        lon = lon,
        lanes = lanes,
        laneSource = laneSource,
        hasRoadLaneGeometry = hasRoadLaneGeometry
    )

    private fun makeRoute(
        id: String,
        distanceMeters: Double,
        durationSeconds: Double,
        shape: List<LatLon>,
        maneuvers: List<RouteManeuver>,
        travelMode: TravelMode = TravelMode.DRIVE,
        hasRoadLaneGeometry: Boolean = true,
        edgeLaneCountsByShapeIndex: Map<Int, Int> = emptyMap()
    ) = OfflineRoute(
        id = id,
        summaryLabel = id,
        distanceMeters = distanceMeters,
        durationSeconds = durationSeconds,
        shape = shape,
        maneuvers = maneuvers,
        travelMode = travelMode,
        hasRoadLaneGeometry = hasRoadLaneGeometry,
        edgeLaneCountsByShapeIndex = edgeLaneCountsByShapeIndex
    )

    // Scenario 1: Three valid lanes with only the rightmost preferred
    @Test
    fun scenario01_threeValidLanesOnlyRightmostPreferred() {
        val lanes = listOf(
            lane(listOf(LaneDirection.THROUGH, LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), LaneHighlightTier.VALID),
            lane(listOf(LaneDirection.THROUGH, LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), LaneHighlightTier.VALID),
            lane(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), LaneHighlightTier.ACTIVE)
        )
        val maneuver = makeManeuver(type = ManeuverType.RIGHT, instruction = "Turn right", lanes = lanes, beginShapeIndex = 5, endShapeIndex = 6)
        val decision = LaneGuidanceDecision.evaluate(maneuver)
        assertEquals(listOf(2), decision.preferredIndices)
        assertEquals(listOf(0, 1), decision.otherValidIndices)
        assertEquals(listOf(2), decision.primaryTargetIndices)
        assertEquals(
            listOf(LaneVisualTier.LIGHT, LaneVisualTier.LIGHT, LaneVisualTier.STRONG),
            LaneTierPalette.resolveVisualTiersForSlots(decision.slots, decision.confidence)
        )
        assertEquals(listOf(2), LaneVoiceCueBuilder.resolveUsableTargetIndices(decision))
        assertEquals("Use the right lane.", LaneVoiceCueBuilder.buildStandaloneCue(decision, ManeuverType.RIGHT, AppLanguage.ENGLISH))
    }

    // Scenario 2: Two equally preferred right lanes
    @Test
    fun scenario02_twoEquallyPreferredRightLanes() {
        val lanes = listOf(
            lane(listOf(LaneDirection.THROUGH)),
            lane(listOf(LaneDirection.THROUGH)),
            lane(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), LaneHighlightTier.ACTIVE),
            lane(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), LaneHighlightTier.ACTIVE)
        )
        val maneuver = makeManeuver(type = ManeuverType.RIGHT, instruction = "Turn right", lanes = lanes)
        val decision = LaneGuidanceDecision.evaluate(maneuver)
        assertEquals(listOf(2, 3), decision.preferredIndices)
        assertEquals("Use either of the two right lanes.", decision.positionText(AppLanguage.ENGLISH))
        assertEquals("از هر یک از دو خط سمت راست استفاده کنید.", decision.positionText(AppLanguage.PERSIAN))
    }

    // Scenario 3: All lanes equally suitable
    @Test
    fun scenario03_allLanesEquallySuitable() {
        val lanes = listOf(
            lane(listOf(LaneDirection.THROUGH), listOf(LaneDirection.THROUGH), LaneHighlightTier.ACTIVE),
            lane(listOf(LaneDirection.THROUGH), listOf(LaneDirection.THROUGH), LaneHighlightTier.ACTIVE),
            lane(listOf(LaneDirection.THROUGH), listOf(LaneDirection.THROUGH), LaneHighlightTier.ACTIVE)
        )
        val maneuver = makeManeuver(type = ManeuverType.STRAIGHT, instruction = "Continue", lengthMeters = 500.0, timeSeconds = 20.0, lanes = lanes, beginShapeIndex = 10, endShapeIndex = 12)
        val decision = LaneGuidanceDecision.evaluate(maneuver)
        assertTrue(decision.shouldSkipLaneChangeInstruction)
        assertNull(decision.resolveVoiceCue(LaneDisplaySurface.PHONE_SCREEN, true, LaneHighlightColor.BLUE, false, AppLanguage.ENGLISH))
        val route = makeRoute("r3", 1000.0, 40.0, straightShape(44.05, -123.09, 15), listOf(maneuver))
        assertNull(LaneOverlayBuilder.build(route, 0, 5, 250.0, TravelMode.DRIVE))
    }

    // Scenario 4: Road with lane counts but no turn information (MUST NOT synthesize arrows)
    @Test
    fun scenario04_laneCountsOnlyWithoutTurnInfoNeverSynthesizesArrows() {
        val unmarked = List(3) { lane(emptyList()) }
        val maneuver = makeManeuver(type = ManeuverType.STRAIGHT, instruction = "Continue", lengthMeters = 400.0, timeSeconds = 15.0, lanes = unmarked, laneSource = LaneSource.NONE)
        val decision = LaneGuidanceDecision.evaluate(maneuver, edgeLaneCountBeforeManeuver = 3)
        assertFalse(decision.hasActionableLaneGuidance)
        assertFalse(decision.shouldShowFullDiagram)
        assertEquals(LaneConfidence.LOW, decision.confidence)
    }

    // Scenario 5: Verified recommendation without map geometry (keeps top diagram, no invented overlay)
    @Test
    fun scenario05_verifiedRecommendationWithoutMapGeometry() {
        val lanes = listOf(
            lane(listOf(LaneDirection.THROUGH)),
            lane(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), LaneHighlightTier.ACTIVE)
        )
        val maneuver = makeManeuver(type = ManeuverType.RIGHT, instruction = "Turn right", lengthMeters = 200.0, timeSeconds = 12.0, lanes = lanes, beginShapeIndex = 8, endShapeIndex = 9, hasRoadLaneGeometry = false)
        val decision = LaneGuidanceDecision.evaluate(maneuver)
        assertTrue(decision.hasActionableLaneGuidance)
        assertTrue(decision.shouldShowFullDiagram)
        val route = makeRoute("r5", 500.0, 25.0, straightShape(44.05, -123.09, 12), listOf(maneuver), hasRoadLaneGeometry = false)
        assertFalse(LaneOverlayBuilder.hasSupportedRoadLaneGeometry(route, maneuver))
        assertNull(LaneOverlayBuilder.build(route, 0, 4, 200.0, TravelMode.DRIVE))
    }

    // Scenario 6: Reversed OSM way direction (oneway=-1)
    @Test
    fun scenario06_reversedOsmWayOnewayMinusOne() {
        // Way vertices go NORTH (44.05 -> 44.06), but oneway=-1 means legal travel is SOUTH (180 deg)
        val poly = ValhallaPolylineAndGeo.encodePolyline6(listOf(LatLon(44.050, -123.090), LatLon(44.060, -123.090)))
        val revWay = AdvancedOsmLaneWayRecord(
            wayId = 9001L, sourcePubDate = "2026-12-18", highway = "motorway", ref = "I-5", name = "Pacific Hwy",
            oneway = "-1", isRamp = false, lanes = 3, lanesFwd = null, lanesBwd = 3, lanesBothWays = null,
            turnLanes = null, turnLanesFwd = "left|through|through", turnLanesBwd = "through|through|slight_right",
            destinationLanes = null, destinationRefLanes = null, restrictedLanes = null, changeLanes = null,
            junctionRef = null, destination = null, destinationRef = null, zLevel = 0, bearingDeg = 180.0,
            polyline = poly, minLat = 44.050, minLon = -123.090, maxLat = 44.060, maxLon = -123.090, confidence = 0.92
        )
        // Northbound driver (0 deg) must be REJECTED
        assertNull(AdvancedLaneEnricher.matchApproachOsmLaneWay(44.055, -123.090, 0f, false, 0, "I-5", listOf(revWay)))
        // Southbound driver (180 deg) must MATCH and read :backward turn lanes
        val matched = AdvancedLaneEnricher.matchApproachOsmLaneWay(44.055, -123.090, 180f, false, 0, "I-5", listOf(revWay))
        assertNotNull(matched)
        assertTrue(matched!!.isReversedOneway)
        val baseM = makeManeuver(type = ManeuverType.EXIT_RIGHT, instruction = "Take exit", lengthMeters = 300.0, timeSeconds = 10.0, lat = 44.050, lon = -123.090)
        val enriched = AdvancedLaneEnricher.enrichManeuverLanes(baseM, matched, 180.0)
        assertEquals(3, enriched.lanes.size)
        assertEquals(listOf(LaneDirection.THROUGH), enriched.lanes[0].directions)
        assertEquals(listOf(LaneDirection.SLIGHT_RIGHT), enriched.lanes[2].directions)
        assertTrue(enriched.lanes[2].isValid)
    }

    // Scenario 7: Restricted HOV or bus lane excluded from recommendations
    @Test
    fun scenario07_restrictedHovOrBusLaneExcluded() {
        val poly = ValhallaPolylineAndGeo.encodePolyline6(listOf(LatLon(44.050, -123.090), LatLon(44.060, -123.090)))
        val way = AdvancedOsmLaneWayRecord(
            wayId = 9002L, sourcePubDate = "2026-12-18", highway = "motorway", ref = "I-5", name = "I-5",
            oneway = "FT", isRamp = false, lanes = 3, lanesFwd = 3, lanesBwd = null, lanesBothWays = null,
            turnLanes = "through|through|right", turnLanesFwd = null, turnLanesBwd = null,
            destinationLanes = null, destinationRefLanes = null,
            restrictedLanes = """{"hov:lanes":"designated||","bus:lanes":"designated||"}""",
            changeLanes = null, junctionRef = null, destination = null, destinationRef = null,
            zLevel = 0, bearingDeg = 0.0, polyline = poly,
            minLat = 44.050, minLon = -123.090, maxLat = 44.060, maxLon = -123.090, confidence = 0.92
        )
        val matched = AdvancedLaneEnricher.matchApproachOsmLaneWay(44.055, -123.090, 0f, false, 0, "I-5", listOf(way))!!
        val existingValhalla = makeManeuver(
            type = ManeuverType.STRAIGHT, instruction = "Continue", lengthMeters = 400.0, timeSeconds = 15.0, lat = 44.060, lon = -123.090,
            lanes = listOf(
                lane(listOf(LaneDirection.THROUGH), listOf(LaneDirection.THROUGH), LaneHighlightTier.ACTIVE),
                lane(listOf(LaneDirection.THROUGH), listOf(LaneDirection.THROUGH), LaneHighlightTier.VALID),
                lane(listOf(LaneDirection.RIGHT))
            )
        )
        val enriched = AdvancedLaneEnricher.enrichManeuverLanes(existingValhalla, matched, 0.0)
        assertTrue(enriched.lanes[0].isRestrictedForCars)
        assertFalse(enriched.lanes[0].isActive)
        assertEquals(LaneVisualTier.RESTRICTED, LaneTierPalette.resolveVisualTiersForLanes(enriched.lanes, LaneConfidence.HIGH)[0])
        assertFalse(LaneVoiceCueBuilder.resolveUsableTargetIndices(LaneGuidanceDecision.evaluate(enriched)).contains(0))
    }

    // Scenario 8: Two adjacent exits with different letter suffixes (195A vs 195B) + strict rejection of route/MP refs
    @Test
    fun scenario08_adjacentExits195AAnd195B() {
        assertNull(AdvancedExitMatcher.normalizeSignedExitNumber("I-5"))
        assertNull(AdvancedExitMatcher.normalizeSignedExitNumber("US 97"))
        assertNull(AdvancedExitMatcher.normalizeSignedExitNumber("MP 195"))
        assertEquals("195A", AdvancedExitMatcher.normalizeSignedExitNumber("195a"))
        assertEquals("195B", AdvancedExitMatcher.normalizeSignedExitNumber("195-b"))

        val polyA = ValhallaPolylineAndGeo.encodePolyline6(listOf(LatLon(44.0850, -123.0450), LatLon(44.0855, -123.0446)))
        val polyB = ValhallaPolylineAndGeo.encodePolyline6(listOf(LatLon(44.0852, -123.0451), LatLon(44.0857, -123.0452)))
        val exA = AdvancedRoadExitRecord(1L, "osm_motorway_junctions", "2026-12-18", 44.0850, -123.0450, "I-5", "I-5", "I-5", "195A", "Beltline East Springfield", "motorway_junction", null, "FT", 30.0, 0.93, polyline = polyA)
        val exB = AdvancedRoadExitRecord(2L, "osm_motorway_junctions", "2026-12-18", 44.0852, -123.0451, "I-5", "I-5", "I-5", "195B", "Beltline West Eugene", "motorway_junction", null, "FT", 350.0, 0.93, polyline = polyB)
        val matchB = AdvancedExitMatcher.matchBestExit(44.08515, -123.04505, ManeuverType.EXIT_RIGHT, 0f, 350f, "I-5", "Beltline West", exitRecords = listOf(exA, exB))
        assertNotNull(matchB)
        assertEquals("195B", matchB!!.exitNumber)
        assertTrue(matchB.isAlphanumeric)

        // Genuinely ambiguous tie (identical distance/bearing, no destination hint) -> MUST leave exit number null!
        val tiedA = exA.copy(lat = 44.0850, lon = -123.0450, bearingDeg = 0.0, connectionName = null)
        val tiedB = exB.copy(lat = 44.0850, lon = -123.0450, bearingDeg = 0.0, connectionName = null)
        val ambiguous = AdvancedExitMatcher.matchBestExit(44.0850, -123.0450, ManeuverType.EXIT_RIGHT, 0f, null, "I-5", null, exitRecords = listOf(tiedA, tiedB))
        assertNotNull(ambiguous)
        assertNull(ambiguous!!.exitNumber)
    }

    // Scenario 9: Parallel roads and opposite carriageways rejected
    @Test
    fun scenario09_parallelRoadsAndOppositeCarriagewaysRejected() {
        val parallelPoly = ValhallaPolylineAndGeo.encodePolyline6(listOf(LatLon(44.050, -123.0904), LatLon(44.060, -123.0904))) // ~32m east
        val oppPoly = ValhallaPolylineAndGeo.encodePolyline6(listOf(LatLon(44.060, -123.0900), LatLon(44.050, -123.0900)))
        val parallelWay = AdvancedOsmLaneWayRecord(1L, "2026-12-18", "secondary", null, "Frontage Rd", "FT", false, 2, 2, null, null, "left|right", null, null, null, null, null, null, null, null, null, 0, 0.0, parallelPoly, 44.050, -123.0904, 44.060, -123.0904, 0.90)
        val oppositeWay = AdvancedOsmLaneWayRecord(2L, "2026-12-18", "motorway", "I-5", "I-5 SB", "FT", false, 3, 3, null, null, "through|through|right", null, null, null, null, null, null, null, null, null, 0, 180.0, oppPoly, 44.050, -123.0900, 44.060, -123.0900, 0.92)
        assertNull(AdvancedLaneEnricher.matchApproachOsmLaneWay(44.055, -123.0900, 0f, false, 0, "I-5", listOf(parallelWay, oppositeWay)))
    }

    // Scenario 10: Highway overpass crossing another road (z_level separation)
    @Test
    fun scenario10_highwayOverpassZLevelSeparation() {
        val poly = ValhallaPolylineAndGeo.encodePolyline6(listOf(LatLon(44.050, -123.0900), LatLon(44.060, -123.0900)))
        val overpassWay = AdvancedOsmLaneWayRecord(10L, "2026-12-18", "motorway", "I-5", "I-5 Overpass", "FT", false, 3, 3, null, null, "through|through|through", null, null, null, null, null, null, null, null, null, 2, 0.0, poly, 44.050, -123.0900, 44.060, -123.0900, 0.95)
        assertNull(AdvancedLaneEnricher.matchApproachOsmLaneWay(44.055, -123.0900, 0f, false, zLevelHint = 0, routeRoadIdentifier = null, candidates = listOf(overpassWay)))
        val overpassSeg = AdvancedRoadSegmentRecord(10L, "odot", "2026-12-18", "I-5", "I-5", "I-5", "1", "motorway", false, "FT", "FT", 0.0, 2, 2, 65, 3, null, poly, 44.050, -123.0900, 44.060, -123.0900, 0.95)
        assertNull(AdvancedRoadDataMatcher.matchSpeedLimitMph(44.055, -123.0900, 0f, zLevelHint = 0, candidates = listOf(overpassSeg)))
    }

    // Scenario 11: Lane widening before an intersection
    @Test
    fun scenario11_laneWideningBeforeIntersection() {
        val shape = straightShape(44.050, -123.090, 20, stepDeg = 0.0004) // ~44 m per segment
        val edgeCounts = mutableMapOf<Int, Int>()
        val edgeWayIds = mutableMapOf<Int, Long>()
        for (i in 0..14) {
            edgeCounts[i] = 2
            edgeWayIds[i] = 100L
        }
        for (i in 15..18) {
            edgeCounts[i] = 3
            edgeWayIds[i] = 200L
        }
        val osmWays = mapOf(
            100L to com.example.data.packs.OsmLaneWayRecord(wayId = 100L, oneway = "yes", lanes = 2, lanesFwd = 2),
            200L to com.example.data.packs.OsmLaneWayRecord(wayId = 200L, oneway = "yes", lanes = 3, lanesFwd = 3, turnLanes = "through|through|right")
        )
        val lanes = listOf(
            lane(listOf(LaneDirection.THROUGH)),
            lane(listOf(LaneDirection.THROUGH)),
            lane(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), LaneHighlightTier.ACTIVE)
        )
        val m = makeManeuver(type = ManeuverType.RIGHT, instruction = "Turn right", lengthMeters = 800.0, timeSeconds = 40.0, lat = shape[18].lat, lon = shape[18].lon, lanes = lanes, beginShapeIndex = 18, endShapeIndex = 19, hasRoadLaneGeometry = true)
        val raw = OfflineRoute(
            id = "r11", summaryLabel = "r11", distanceMeters = 900.0, durationSeconds = 45.0,
            shape = shape, maneuvers = listOf(m), travelMode = TravelMode.DRIVE,
            edgeLaneCountsByShapeIndex = edgeCounts, edgeWayIdsByShapeIndex = edgeWayIds, hasRoadLaneGeometry = true
        )
        val profiled = LaneSectionProfiler.enrichRouteWithProfiles(raw, osmWays)
        val prof = profiled.laneSectionProfilesByManeuverIndex[0]
        assertNotNull(prof)
        assertEquals(LaneWideningStatus.WIDENS, prof!!.status)
        val ov = LaneOverlayBuilder.build(profiled, 0, 14, 180.0, TravelMode.DRIVE)
        assertNotNull(ov)
        assertTrue((ov!!.pivotProgressMeters - ov.overlayStartProgressMeters) <= (prof.wideningDistanceBeforeManeuverMeters!! + 5.0))
    }

    // Scenario 12: Rerouting while lane guidance is visible
    @Test
    fun scenario12_reroutingClearsLaneOverlay() {
        val shape = straightShape(44.050, -123.090, 12)
        val lanes = listOf(lane(listOf(LaneDirection.THROUGH)), lane(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), LaneHighlightTier.ACTIVE))
        val m = makeManeuver(type = ManeuverType.RIGHT, instruction = "Turn right", lengthMeters = 300.0, timeSeconds = 15.0, lat = shape[10].lat, lon = shape[10].lon, lanes = lanes, beginShapeIndex = 10, endShapeIndex = 11, hasRoadLaneGeometry = true)
        val route = makeRoute("r12", 500.0, 25.0, shape, listOf(m))
        assertNotNull(LaneOverlayBuilder.build(route, 0, 6, 200.0, TravelMode.DRIVE, isOffRoute = false))
        assertNull(LaneOverlayBuilder.build(route, 0, 6, 200.0, TravelMode.DRIVE, isOffRoute = true))
    }

    // Scenario 13: GPS jumping beyond an exit
    @Test
    fun scenario13_gpsJumpBeyondExitDropsStaleOverlay() {
        val shape = straightShape(44.050, -123.090, 20, stepDeg = 0.0005) // ~55 m per segment
        val lanes = listOf(lane(listOf(LaneDirection.THROUGH)), lane(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), LaneHighlightTier.ACTIVE))
        val m = makeManeuver(type = ManeuverType.EXIT_RIGHT, instruction = "Exit", lengthMeters = 300.0, timeSeconds = 10.0, lat = shape[8].lat, lon = shape[8].lon, lanes = lanes, beginShapeIndex = 8, endShapeIndex = 9, hasRoadLaneGeometry = true)
        val route = makeRoute("r13", 1000.0, 35.0, shape, listOf(m))
        assertNotNull(LaneOverlayBuilder.build(route, 0, 6, 110.0, TravelMode.DRIVE))
        // Jump far past beginShapeIndex (index 15 is ~385 m beyond exit)
        assertNull(LaneOverlayBuilder.build(route, 0, 15, 0.0, TravelMode.DRIVE))
    }

    // Scenario 14: Persian RTL preserves physical Left-to-Right lane order and never says "آبی"
    @Test
    fun scenario14_persianRtlPreservesPhysicalOrder() {
        val lanes = listOf(
            lane(listOf(LaneDirection.LEFT)),
            lane(listOf(LaneDirection.THROUGH)),
            lane(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), LaneHighlightTier.ACTIVE)
        )
        val m = makeManeuver(type = ManeuverType.RIGHT, instruction = "به راست بپیچید", lengthMeters = 250.0, timeSeconds = 15.0, lat = 44.05, lon = -123.09, lanes = lanes)
        val decision = LaneGuidanceDecision.evaluate(m)
        assertEquals(listOf(0, 1, 2), decision.slots.map { it.index })
        assertEquals(listOf(2), decision.preferredIndices)
        val faVoice = decision.resolveVoiceCue(LaneDisplaySurface.PHONE_SCREEN, true, LaneHighlightColor.BLUE, false, AppLanguage.PERSIAN)
        assertNotNull(faVoice)
        assertFalse("Voice must never say آبی", faVoice!!.contains("آبی"))
        assertTrue(faVoice.contains("راست"))
    }

    // Scenario 15: Offline Android Auto cold start enriches from local SQLite pack with zero network
    @Test
    fun scenario15_offlineAndroidAutoColdStartUsesLocalPack() {
        val tmp = Files.createTempFile("or_cold_", ".db").toFile()
        try {
            buildTestAdvancedRoadDb(tmp, exitCount = 1, startLat = 44.055, startLon = -123.090)
            val driver = RobolectricSqliteTestDriver()
            val entry = AdvancedRoadPackEntry("or_advanced_roads", "or", "Oregon", "اورگن", tmp.name, "2026.12.18", "1", "rahyab_advanced_roads_v1", "", tmp.length(), "", "")
            val installed = InstalledAdvancedRoadPack(entry, tmp, "2026.12.18", "1", "", AdvancedRoadCounts(1, 0, 1, 0), emptyList())
            val reader = AdvancedRoadDataReader(packProvider = { listOf(installed) }, sqliteDriver = driver)
            assertTrue(reader.hasAnyValidPack())
            val shape = listOf(LatLon(44.050, -123.090), LatLon(44.055, -123.090), LatLon(44.060, -123.090))
            val m = makeManeuver(type = ManeuverType.EXIT_RIGHT, instruction = "Take exit", lengthMeters = 500.0, timeSeconds = 20.0, lat = 44.055, lon = -123.090, streetNames = listOf("I-5"), beginShapeIndex = 1, endShapeIndex = 2)
            val enriched = AdvancedRoadRouteEnricher.enrichRouteExitsAndSpeedLimits(makeRoute("aa", 1000.0, 40.0, shape, listOf(m)), reader)
            assertEquals(listOf("195A"), enriched.maneuvers[0].signpost?.exitNumbers)
            assertEquals(listOf("I-5"), enriched.maneuvers[0].signpost?.exitBranches)
        } finally {
            tmp.delete()
        }
    }

    // Scenario 16: Long route containing 750+ highway exits does NOT silently truncate later exits
    @Test
    fun scenario16_longRouteWith750ExitsNoTruncation() {
        val tmp = Files.createTempFile("or_long_", ".db").toFile()
        try {
            buildTestAdvancedRoadDb(tmp, exitCount = 750, startLat = 42.0, startLon = -123.0, stepLat = 0.005)
            val driver = RobolectricSqliteTestDriver()
            val entry = AdvancedRoadPackEntry("or_advanced_roads", "or", "Oregon", "اورگن", tmp.name, "2026.12.18", "1", "rahyab_advanced_roads_v1", "", tmp.length(), "", "")
            val installed = InstalledAdvancedRoadPack(entry, tmp, "2026.12.18", "1", "", AdvancedRoadCounts(1, 0, 750, 0), emptyList())
            val reader = AdvancedRoadDataReader(packProvider = { listOf(installed) }, sqliteDriver = driver)

            val lastIdx = 749
            val lastLat = 42.0 + lastIdx * 0.005
            val shape = listOf(LatLon(42.0, -123.0), LatLon(lastLat - 0.001, -123.0), LatLon(lastLat, -123.0), LatLon(lastLat + 0.001, -123.0))
            val mLast = makeManeuver(type = ManeuverType.EXIT_RIGHT, instruction = "Take final exit", lengthMeters = 500.0, timeSeconds = 20.0, lat = lastLat, lon = -123.0, streetNames = listOf("I-5"), beginShapeIndex = 2, endShapeIndex = 3)
            val enriched = AdvancedRoadRouteEnricher.enrichRouteExitsAndSpeedLimits(makeRoute("long_i5", 400_000.0, 14_000.0, shape, listOf(mLast)), reader)
            assertEquals(listOf("750"), enriched.maneuvers[0].signpost?.exitNumbers)
        } finally {
            tmp.delete()
        }
    }

    private fun buildTestAdvancedRoadDb(file: File, exitCount: Int, startLat: Double, startLon: Double, stepLat: Double = 0.005) {
        val db = android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            db.execSQL("CREATE TABLE datasets (dataset_id TEXT PRIMARY KEY, source_agency TEXT, dataset_name TEXT, source_url TEXT, source_pub_date TEXT, license TEXT, attribution TEXT, records_downloaded INT, records_accepted INT, records_rejected INT, rejection_reasons_json TEXT)")
            db.execSQL("CREATE TABLE road_segments (id INTEGER PRIMARY KEY AUTOINCREMENT, dataset_id TEXT, source_record_id TEXT, source_pub_date TEXT, road_name TEXT, route_ref TEXT, road_identifier TEXT, functional_class TEXT, highway_type TEXT, is_ramp INT, is_divided INT, oneway TEXT, travel_direction TEXT, bearing_deg REAL, z_level_start INT, z_level_end INT, speed_limit_mph INT, through_lanes INT, turn_lanes TEXT, surface TEXT, aadt INT, restrictions_json TEXT, polyline TEXT, min_lat REAL, min_lon REAL, max_lat REAL, max_lon REAL, confidence REAL, attributes_json TEXT)")
            db.execSQL("CREATE TABLE road_segments_rtree (id INTEGER PRIMARY KEY, min_lon REAL, max_lon REAL, min_lat REAL, max_lat REAL)")
            db.execSQL("CREATE TABLE traffic_signals (id INTEGER PRIMARY KEY AUTOINCREMENT, dataset_id TEXT, source_record_id TEXT, source_pub_date TEXT, lat REAL, lon REAL, location_desc TEXT, road_identifier TEXT, signal_type TEXT, control_type TEXT, travel_direction TEXT, direction_deg REAL, is_ramp_terminal INT, is_verified_active INT, confidence REAL, attributes_json TEXT)")
            db.execSQL("CREATE TABLE traffic_signals_rtree (id INTEGER PRIMARY KEY, min_lon REAL, max_lon REAL, min_lat REAL, max_lat REAL)")
            db.execSQL("CREATE TABLE highway_exits (id INTEGER PRIMARY KEY AUTOINCREMENT, dataset_id TEXT, source_record_id TEXT, source_pub_date TEXT, lat REAL, lon REAL, road_identifier TEXT, highway_name TEXT, highway_number TEXT, exit_number TEXT, connection_name TEXT, ramp_type TEXT, milepoint REAL, travel_direction TEXT, bearing_deg REAL, polyline TEXT, confidence REAL, attributes_json TEXT)")
            db.execSQL("CREATE TABLE highway_exits_rtree (id INTEGER PRIMARY KEY, min_lon REAL, max_lon REAL, min_lat REAL, max_lat REAL)")
            db.execSQL("CREATE TABLE road_restrictions (id INTEGER PRIMARY KEY AUTOINCREMENT, dataset_id TEXT, source_record_id TEXT, source_pub_date TEXT, lat REAL, lon REAL, road_identifier TEXT, category TEXT, max_height_meters REAL, max_weight_tons REAL, max_width_meters REAL, is_one_lane INT, description TEXT, confidence REAL, attributes_json TEXT)")
            db.execSQL("CREATE TABLE road_restrictions_rtree (id INTEGER PRIMARY KEY, min_lon REAL, max_lon REAL, min_lat REAL, max_lat REAL)")

            db.execSQL("INSERT INTO meta VALUES ('schema_version','1'),('pack_format','rahyab_advanced_roads_v1'),('region_id','or')")
            val poly = ValhallaPolylineAndGeo.encodePolyline6(listOf(LatLon(startLat, startLon), LatLon(startLat + 0.001, startLon)))
            db.execSQL("INSERT INTO road_segments(id,dataset_id,source_record_id,polyline,min_lat,min_lon,max_lat,max_lon,confidence) VALUES (1,'odot','1','$poly',$startLat,$startLon,${startLat + 0.001},$startLon,0.9)")
            db.execSQL("INSERT INTO road_segments_rtree VALUES (1,$startLon,$startLon,$startLat,${startLat + 0.001})")

            for (i in 0 until exitCount) {
                val lat = startLat + i * stepLat
                val exitNum = if (exitCount == 1) "195A" else "${i + 1}"
                val id = i + 1L
                val exitPoly = ValhallaPolylineAndGeo.encodePolyline6(listOf(LatLon(lat, startLon), LatLon(lat + 0.0005, startLon)))
                db.execSQL("INSERT INTO highway_exits(id,dataset_id,source_record_id,source_pub_date,lat,lon,road_identifier,highway_name,highway_number,exit_number,connection_name,ramp_type,bearing_deg,polyline,confidence) VALUES ($id,'osm_motorway_junctions','$id','2026-12-18',$lat,$startLon,'I-5','I-5','I-5','$exitNum','Test Exit','motorway_junction',0.0,'$exitPoly',0.93)")
                db.execSQL("INSERT INTO highway_exits_rtree VALUES ($id,$startLon,$startLon,$lat,$lat)")
            }
        } finally {
            db.close()
        }
    }
}

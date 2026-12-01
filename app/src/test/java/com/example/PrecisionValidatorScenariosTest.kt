package com.example

import com.example.data.packs.OsmExitNodeRecord
import com.example.data.packs.OsmLaneWayRecord
import com.example.data.packs.RouteOsmLaneData
import com.example.navigation.ExitInfoSource
import com.example.navigation.HighwaySignpost
import com.example.navigation.LaneConfidence
import com.example.navigation.LaneDirection
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LaneSource
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteAuditExporter
import com.example.navigation.RouteManeuver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A9: 12-scenario LaneGuidanceDecision / LaneGuidanceValidator suite
 * plus RouteAuditExporter coverage and < 200 KB export cap verification.
 */
class PrecisionValidatorScenariosTest {

    private fun lane(
        dirs: List<LaneDirection>,
        active: List<LaneDirection> = emptyList(),
        tier: LaneHighlightTier = LaneHighlightTier.INACTIVE,
        unmarked: Boolean = false,
        restricted: Boolean = false
    ) = LaneInfo(
        directions = dirs, activeDirections = active,
        isRecommended = tier != LaneHighlightTier.INACTIVE,
        isActive = tier == LaneHighlightTier.ACTIVE,
        isValid = tier == LaneHighlightTier.ACTIVE || tier == LaneHighlightTier.VALID,
        level = tier, isUnmarkedSlot = unmarked, isRestrictedForCars = restricted
    )

    private fun maneuver(
        type: ManeuverType,
        lanes: List<LaneInfo>,
        laneSource: LaneSource = LaneSource.DIRECT,
        isHighway: Boolean = false,
        carriedDist: Double = 0.0,
        carriedIntersection: Boolean = false
    ) = RouteManeuver(
        index = 1, type = type, instructionEn = "Proceed", streetNames = listOf("Test Rd"),
        lengthMeters = 300.0, timeSeconds = 20.0, beginShapeIndex = 2, endShapeIndex = 4,
        lat = 44.0521, lon = -123.0868, lanes = lanes, laneSource = laneSource,
        isHighwayRoad = isHighway,
        isHighwayExitOrSplit = type in setOf(
            ManeuverType.EXIT_RIGHT, ManeuverType.EXIT_LEFT,
            ManeuverType.RAMP_RIGHT, ManeuverType.RAMP_LEFT,
            ManeuverType.STAY_RIGHT, ManeuverType.STAY_LEFT
        ),
        carriedLaneDistanceMeters = carriedDist,
        carriedLaneHadInterveningIntersection = carriedIntersection
    )

    private fun allTargets(d: LaneGuidanceDecision): List<Int> =
        (d.preferredIndices + d.otherValidIndices).distinct().sorted()

    @Test
    fun scenario01_dualLeftTurn() {
        val m = maneuver(
            ManeuverType.LEFT,
            listOf(
                lane(listOf(LaneDirection.LEFT), listOf(LaneDirection.LEFT), LaneHighlightTier.ACTIVE),
                lane(listOf(LaneDirection.LEFT), listOf(LaneDirection.LEFT), LaneHighlightTier.ACTIVE),
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.THROUGH, LaneDirection.RIGHT))
            )
        )
        val d = LaneGuidanceDecision.evaluate(m, edgeLaneCountBeforeManeuver = 4)
        assertEquals(LaneConfidence.HIGH, d.confidence)
        assertEquals(
            listOf(LaneHighlightTier.ACTIVE, LaneHighlightTier.ACTIVE, LaneHighlightTier.INACTIVE, LaneHighlightTier.INACTIVE),
            d.slots.map { it.tier }
        )
    }

    @Test
    fun scenario02_rightOnlyLane() {
        val m = maneuver(
            ManeuverType.RIGHT,
            listOf(
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), LaneHighlightTier.ACTIVE)
            )
        )
        val d = LaneGuidanceDecision.evaluate(m, edgeLaneCountBeforeManeuver = 3)
        assertEquals(LaneConfidence.HIGH, d.confidence)
        assertEquals(
            listOf(LaneHighlightTier.INACTIVE, LaneHighlightTier.INACTIVE, LaneHighlightTier.ACTIVE),
            d.slots.map { it.tier }
        )
    }

    @Test
    fun scenario03_sharedThroughAndRight() {
        val m = maneuver(
            ManeuverType.RIGHT,
            listOf(
                lane(listOf(LaneDirection.LEFT)),
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.THROUGH, LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), LaneHighlightTier.ACTIVE)
            )
        )
        val d = LaneGuidanceDecision.evaluate(m, edgeLaneCountBeforeManeuver = 3)
        assertEquals(LaneConfidence.HIGH, d.confidence)
        assertEquals(listOf(2), allTargets(d))
        assertEquals(LaneHighlightTier.ACTIVE, d.slots[2].tier)
    }

    @Test
    fun scenario04_addedExitLane() {
        val m = maneuver(
            ManeuverType.EXIT_RIGHT,
            listOf(
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.THROUGH), listOf(LaneDirection.THROUGH), LaneHighlightTier.ACTIVE)
            ),
            isHighway = true
        )
        val d = LaneGuidanceDecision.evaluate(
            maneuver = m, edgeLaneCountBeforeManeuver = 3, hasAddedExitLaneWithin700m = true
        )
        assertEquals(LaneConfidence.HIGH, d.confidence)
        assertEquals(listOf(2), allTargets(d))
        assertEquals(LaneHighlightTier.ACTIVE, d.slots[2].tier)
    }

    @Test
    fun scenario05_hovLeftLaneOnHighway() {
        val m = maneuver(
            ManeuverType.STAY_LEFT,
            listOf(
                lane(listOf(LaneDirection.THROUGH), emptyList(), LaneHighlightTier.INACTIVE, restricted = true),
                lane(listOf(LaneDirection.THROUGH), listOf(LaneDirection.THROUGH), LaneHighlightTier.ACTIVE),
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.SLIGHT_RIGHT))
            ),
            isHighway = true
        )
        val d = LaneGuidanceDecision.evaluate(m, edgeLaneCountBeforeManeuver = 4)
        assertTrue("restricted_lane_removed" in d.reasons)
        assertEquals(LaneHighlightTier.INACTIVE, d.slots[0].tier)
        assertEquals(LaneHighlightTier.ACTIVE, d.slots[1].tier)
        assertEquals(listOf(1), allTargets(d))
    }

    @Test
    fun scenario06_twoLaneExitBothValid() {
        val m = maneuver(
            ManeuverType.EXIT_RIGHT,
            listOf(
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.THROUGH, LaneDirection.SLIGHT_RIGHT), emptyList(), LaneHighlightTier.VALID),
                lane(listOf(LaneDirection.SLIGHT_RIGHT), listOf(LaneDirection.SLIGHT_RIGHT), LaneHighlightTier.ACTIVE)
            ),
            isHighway = true
        )
        val d = LaneGuidanceDecision.evaluate(m, edgeLaneCountBeforeManeuver = 4)
        assertEquals(LaneConfidence.HIGH, d.confidence)
        assertEquals(
            listOf(LaneHighlightTier.INACTIVE, LaneHighlightTier.INACTIVE, LaneHighlightTier.VALID, LaneHighlightTier.ACTIVE),
            d.slots.map { it.tier }
        )
        assertEquals(listOf(2, 3), allTargets(d))
    }

    @Test
    fun scenario07_stayLeftFork() {
        val m = maneuver(
            ManeuverType.STAY_LEFT,
            listOf(
                lane(listOf(LaneDirection.SLIGHT_LEFT), listOf(LaneDirection.SLIGHT_LEFT), LaneHighlightTier.ACTIVE),
                lane(listOf(LaneDirection.SLIGHT_LEFT), listOf(LaneDirection.SLIGHT_LEFT), LaneHighlightTier.ACTIVE),
                lane(listOf(LaneDirection.SLIGHT_RIGHT)),
                lane(listOf(LaneDirection.SLIGHT_RIGHT))
            ),
            isHighway = true
        )
        val d = LaneGuidanceDecision.evaluate(m, edgeLaneCountBeforeManeuver = 4)
        assertEquals(LaneConfidence.HIGH, d.confidence)
        assertEquals(listOf(0, 1), allTargets(d))
    }

    @Test
    fun scenario08_unmarkedRightLane() {
        val m = maneuver(
            ManeuverType.RIGHT,
            listOf(
                lane(listOf(LaneDirection.LEFT)),
                lane(listOf(LaneDirection.THROUGH)),
                lane(emptyList(), emptyList(), LaneHighlightTier.INACTIVE, unmarked = true)
            )
        )
        val d = LaneGuidanceDecision.evaluate(m, edgeLaneCountBeforeManeuver = 3)
        assertEquals(LaneConfidence.MEDIUM, d.confidence)
        assertTrue("unmarked_outer_lane" in d.reasons)
        assertEquals(listOf(2), allTargets(d))
        assertEquals(LaneHighlightTier.VALID, d.slots[2].tier)
    }

    @Test
    fun scenario09_busLaneOnRight() {
        val m = maneuver(
            ManeuverType.RIGHT,
            listOf(
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.THROUGH, LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), LaneHighlightTier.ACTIVE),
                lane(listOf(LaneDirection.RIGHT), emptyList(), LaneHighlightTier.INACTIVE, restricted = true)
            )
        )
        val d = LaneGuidanceDecision.evaluate(m, edgeLaneCountBeforeManeuver = 3)
        assertEquals(LaneConfidence.HIGH, d.confidence)
        assertTrue("restricted_lane_removed" in d.reasons)
        assertEquals(listOf(1), allTargets(d))
        assertEquals(LaneHighlightTier.ACTIVE, d.slots[1].tier)
        assertEquals(LaneHighlightTier.INACTIVE, d.slots[2].tier)
    }

    @Test
    fun scenario10_allLanesValid() {
        val m = maneuver(
            ManeuverType.STRAIGHT,
            listOf(
                lane(listOf(LaneDirection.THROUGH), listOf(LaneDirection.THROUGH), LaneHighlightTier.ACTIVE),
                lane(listOf(LaneDirection.THROUGH), listOf(LaneDirection.THROUGH), LaneHighlightTier.ACTIVE),
                lane(listOf(LaneDirection.THROUGH), listOf(LaneDirection.THROUGH), LaneHighlightTier.ACTIVE)
            )
        )
        val v = com.example.navigation.LaneGuidanceValidator.validate(m.type, m.lanes, m.laneSource, edgeLaneCountBeforeManeuver = 3)
        assertEquals(LaneConfidence.LOW, v.confidence)
        assertTrue("all_lanes_valid" in v.reasons)
        assertFalse(v.hasAdvice)
        val d = LaneGuidanceDecision.evaluate(m, edgeLaneCountBeforeManeuver = 3)
        assertTrue("all_lanes_equally_suitable" in d.reasons)
        assertTrue(d.shouldSkipLaneChangeInstruction)
        assertFalse(d.hasActionableLaneGuidance)
    }

    @Test
    fun scenario11_singleLane() {
        val m = maneuver(
            ManeuverType.RIGHT,
            listOf(lane(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), LaneHighlightTier.ACTIVE))
        )
        val d = LaneGuidanceDecision.evaluate(m, edgeLaneCountBeforeManeuver = 1)
        assertEquals(LaneConfidence.LOW, d.confidence)
        assertTrue("too_few_lanes" in d.reasons)
        assertFalse(d.hasActionableLaneGuidance)
    }

    @Test
    fun scenario12_carriedLanesAcrossIntersection() {
        val m = maneuver(
            ManeuverType.LEFT,
            listOf(
                lane(listOf(LaneDirection.LEFT), listOf(LaneDirection.LEFT), LaneHighlightTier.ACTIVE),
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.THROUGH))
            ),
            laneSource = LaneSource.CARRIED_ALIGNED,
            carriedDist = 150.0,
            carriedIntersection = true
        )
        val d = LaneGuidanceDecision.evaluate(m, edgeLaneCountBeforeManeuver = 3)
        assertEquals(LaneConfidence.LOW, d.confidence)
        assertTrue("carried_across_intersection" in d.reasons)
        assertFalse(d.shouldShowFullDiagram)
    }

    @Test
    fun a9_routeAuditExporterCoverageAndSizeUnder200KB() {
        val shape = listOf(
            LatLon(44.0400, -123.0200), LatLon(44.0450, -123.0200),
            LatLon(44.0500, -123.0200), LatLon(44.0550, -123.0200), LatLon(44.0600, -123.0200)
        )
        val exitManeuver = RouteManeuver(
            index = 1, type = ManeuverType.EXIT_RIGHT,
            instructionEn = "Take exit 194B onto Beltline Rd", streetNames = listOf("Beltline Rd"),
            lengthMeters = 550.0, timeSeconds = 25.0,
            beginShapeIndex = 2, endShapeIndex = 4, goreShapeIndex = 3,
            lat = shape[2].lat, lon = shape[2].lon,
            lanes = listOf(
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.THROUGH)),
                lane(listOf(LaneDirection.SLIGHT_RIGHT), listOf(LaneDirection.SLIGHT_RIGHT), LaneHighlightTier.ACTIVE)
            ),
            laneSource = LaneSource.DIRECT,
            signpost = HighwaySignpost(exitNumbers = listOf("194B"), exitTowards = listOf("Eugene")),
            exitInfoSource = ExitInfoSource.BOTH, osmExitNodeId = 555001L,
            isHighwayExitOrSplit = true, isHighwayRoad = true
        )
        val arriveManeuver = RouteManeuver(
            index = 2, type = ManeuverType.ARRIVE, instructionEn = "Arrive", streetNames = listOf("Beltline Rd"),
            lengthMeters = 0.0, timeSeconds = 0.0, beginShapeIndex = 4, endShapeIndex = 4,
            lat = shape[4].lat, lon = shape[4].lon
        )
        val route = OfflineRoute(
            id = "or_i5_audit", summaryLabel = "I-5 N to Beltline",
            distanceMeters = 2224.0, durationSeconds = 95.0, shape = shape,
            maneuvers = listOf(exitManeuver, arriveManeuver),
            edgeLaneCountsByShapeIndex = mapOf(0 to 3, 1 to 3, 2 to 3, 3 to 1),
            edgeWayIdsByShapeIndex = mapOf(0 to 101L, 1 to 101L, 2 to 202L, 3 to 202L)
        )
        val osmData = RouteOsmLaneData(
            routeId = route.id,
            waysById = mapOf(
                101L to OsmLaneWayRecord(
                    wayId = 101L, highway = "motorway", oneway = "yes",
                    lanes = 3, turnLanes = "through|through|slight_right"
                )
            ),
            exitNodesByManeuverIndex = mapOf(
                1 to OsmExitNodeRecord(nodeId = 555001L, lat = shape[2].lat, lon = shape[2].lon, ref = "194B")
            ),
            extrasSchemaVersion = "3"
        )

        val summary = RouteAuditExporter.computeCoverageSummary(route, osmData)
        assertTrue("Expected ~50% OSM lane coverage, got ${summary.osmLaneCoveragePct}", summary.osmLaneCoveragePct in 45.0..55.0)
        assertEquals(1, summary.highConfidenceCount)
        assertEquals(1, summary.noLaneAdviceCount)
        assertEquals(1, summary.totalExitsCount)
        assertEquals(1, summary.exitsWithOsmNumberCount)

        val auditText = RouteAuditExporter.buildAuditText(
            route = route, osmData = osmData, appVersionName = "51.0",
            mapVersion = "2026-04-01", extrasSchemaVersion = "3",
            dateIso = "2026-04-10T12:00:00Z", hpmsThroughLanesLookup = { 3 }
        )
        assertTrue(auditText.contains("appVersion=51.0"))
        assertTrue(auditText.contains("mapVersion=2026-04-01"))
        assertTrue(auditText.contains("extrasSchema=3"))
        assertTrue(auditText.contains("way_id=101"))
        assertTrue(auditText.contains("turn=through|through|slight_right"))
        assertTrue(auditText.contains("exitSource=BOTH"))
        assertTrue(auditText.contains("osmNode=555001"))
        assertTrue(auditText.toByteArray(Charsets.UTF_8).size < 200_000)

        val hugeManeuvers = (0 until 700).map { idx ->
            exitManeuver.copy(index = idx, streetNames = listOf("Very Long Oregon Highway Corridor Segment Name $idx"))
        }
        val hugeAudit = RouteAuditExporter.buildAuditText(
            route = route.copy(maneuvers = hugeManeuvers), osmData = osmData,
            appVersionName = "51.0", mapVersion = "2026-04-01",
            extrasSchemaVersion = "3", dateIso = "2026-04-10T12:00:00Z"
        )
        val byteLen = hugeAudit.toByteArray(Charsets.UTF_8).size
        assertTrue("Huge route audit must stay under 200 KB, got $byteLen bytes", byteLen < 200_000)
        assertTrue(hugeAudit.contains("TRUNCATED"))
    }
}

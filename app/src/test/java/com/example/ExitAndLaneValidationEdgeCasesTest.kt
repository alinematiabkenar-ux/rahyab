package com.example

import com.example.data.packs.AdvancedExitMatcher
import com.example.data.packs.AdvancedOsmLaneWayRecord
import com.example.data.packs.AdvancedRoadExitRecord
import com.example.data.packs.OsmExitNodeRecord
import com.example.data.packs.OsmLaneWayRecord
import com.example.navigation.AdvancedLaneEnricher
import com.example.navigation.AdvancedRoadRouteEnricher
import com.example.navigation.ExitFieldSource
import com.example.navigation.HighwaySignpost
import com.example.navigation.LaneDirection
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.OsmLaneTagParser
import com.example.navigation.RouteExtrasPipeline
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExitAndLaneValidationEdgeCasesTest {

    private fun exitRec(
        id: Long,
        datasetId: String,
        lat: Double,
        lon: Double,
        exitNumber: String? = null,
        highwayNumber: String? = null,
        connectionName: String? = null,
        rampType: String? = null,
        bearingDeg: Double? = null,
        confidence: Double = 0.9,
        polyline: String? = null,
        attributesJson: String? = null
    ) = AdvancedRoadExitRecord(
        id = id, datasetId = datasetId, sourcePubDate = "2026-12-18",
        lat = lat, lon = lon, roadIdentifier = null, highwayName = null,
        highwayNumber = highwayNumber, exitNumber = exitNumber, connectionName = connectionName,
        rampType = rampType, milepoint = null, travelDirection = null, bearingDeg = bearingDeg,
        confidence = confidence, polyline = polyline, attributesJson = attributesJson
    )

    private fun laneWayRec(
        wayId: Long,
        oneway: String,
        isRamp: Boolean,
        lanes: Int?,
        turnLanes: String?,
        restrictedLanes: String?,
        polyline: String,
        minLat: Double,
        minLon: Double,
        maxLat: Double,
        maxLon: Double,
        confidence: Double = 0.9
    ) = AdvancedOsmLaneWayRecord(
        wayId = wayId, sourcePubDate = "2026-12-18", highway = "primary",
        ref = null, name = null, oneway = oneway, isRamp = isRamp,
        lanes = lanes, lanesFwd = null, lanesBwd = null, lanesBothWays = null,
        turnLanes = turnLanes, turnLanesFwd = null, turnLanesBwd = null,
        destinationLanes = null, destinationRefLanes = null, restrictedLanes = restrictedLanes,
        changeLanes = null, junctionRef = null, destination = null, destinationRef = null,
        zLevel = null, bearingDeg = null, polyline = polyline,
        minLat = minLat, minLon = minLon, maxLat = maxLat, maxLon = maxLon, confidence = confidence
    )

    @Test
    fun semicolonSharedRef_neverEmittedAsCombinedExitNumber() {
        assertEquals(listOf("195A", "195B"), AdvancedExitMatcher.normalizeSignedExitCandidates("195A;195B"))
        assertNull(AdvancedExitMatcher.normalizeSignedExitNumber("195A;195B"))
        val res = AdvancedExitMatcher.matchBestExit(
            maneuverLat = 44.0803, maneuverLon = -123.0467,
            maneuverType = ManeuverType.EXIT_RIGHT,
            approachBearingDeg = 10f, outgoingBearingDeg = 12f,
            exitRecords = listOf(
                exitRec(
                    id = 1L, datasetId = "osm_motorway_junctions",
                    lat = 44.0803, lon = -123.0467, exitNumber = "195A;195B",
                    connectionName = "Beltline", rampType = "motorway_junction", confidence = 0.9
                )
            )
        )
        assertNotNull(res)
        assertTrue("Shared semicolon ref must be flagged ambiguous", res!!.isAmbiguous)
        assertNull("Shared semicolon ref must not emit a combined exit number", res.exitNumber)
        assertNull("Shared semicolon ref must not leak a destination name", res.connectionName)
    }

    @Test
    fun ambiguousTie_leaksNoNumberNoBranchNoDestination() {
        val polyA = ValhallaPolylineAndGeo.encodePolyline6(listOf(LatLon(44.0803, -123.0467), LatLon(44.0813, -123.0465)))
        val polyB = ValhallaPolylineAndGeo.encodePolyline6(listOf(LatLon(44.0803, -123.0467), LatLon(44.0813, -123.0465)))
        val res = AdvancedExitMatcher.matchBestExit(
            maneuverLat = 44.0803, maneuverLon = -123.0467,
            maneuverType = ManeuverType.EXIT_RIGHT,
            approachBearingDeg = 10f, outgoingBearingDeg = 10f,
            exitRecords = listOf(
                exitRec(
                    id = 1L, datasetId = "osm_motorway_junctions",
                    lat = 44.0803, lon = -123.0467, exitNumber = "195A",
                    highwayNumber = "001", connectionName = "Gateway Mall",
                    rampType = "exit_ramp_junction_ref", bearingDeg = 10.0,
                    polyline = polyA, confidence = 0.92
                ),
                exitRec(
                    id = 2L, datasetId = "osm_motorway_junctions",
                    lat = 44.0803, lon = -123.0467, exitNumber = "195B",
                    highwayNumber = "002", connectionName = "Airport Florence",
                    rampType = "exit_ramp_junction_ref", bearingDeg = 10.0,
                    polyline = polyB, confidence = 0.92
                )
            )
        )
        assertNotNull(res)
        assertTrue(res!!.isAmbiguous)
        assertNull("Ambiguous tie must not emit exit number", res.exitNumber)
        assertNull("Ambiguous tie must not leak highway number", res.highwayNumber)
        assertNull("Ambiguous tie must not leak destination name", res.connectionName)
    }

    @Test
    fun opposingCarriagewayAndNearerWrongExit_rejectedByBranchEvidence() {
        val wrongNear = exitRec(
            id = 1L, datasetId = "osm_motorway_junctions",
            lat = 44.0803, lon = -123.0467, exitNumber = "195S",
            connectionName = "Southbound", rampType = "exit_ramp_junction_ref",
            bearingDeg = 190.0, confidence = 0.95
        )
        val rightFar = exitRec(
            id = 2L, datasetId = "osm_motorway_junctions",
            lat = 44.0804, lon = -123.0466, exitNumber = "195A",
            connectionName = "Beltline East", rampType = "exit_ramp_junction_ref",
            bearingDeg = 15.0, confidence = 0.90,
            attributesJson = """{"osm_way_id":1124885805}"""
        )
        val res = AdvancedExitMatcher.matchBestExit(
            maneuverLat = 44.0803, maneuverLon = -123.0467,
            maneuverType = ManeuverType.EXIT_RIGHT,
            approachBearingDeg = 10f, outgoingBearingDeg = 14f,
            exitRecords = listOf(wrongNear, rightFar),
            outgoingWayIds = setOf(1124885805L)
        )
        assertEquals("195A", res?.exitNumber)
        assertTrue(res?.hasConnectedWayMatch == true)
    }

    @Test
    fun legitimateUnnumberedExit_preservedWhenUnambiguous() {
        val res = AdvancedExitMatcher.matchBestExit(
            maneuverLat = 44.0808, maneuverLon = -123.0465,
            maneuverType = ManeuverType.EXIT_RIGHT,
            approachBearingDeg = 20f, outgoingBearingDeg = 25f,
            exitRecords = listOf(
                exitRec(
                    id = 10L, datasetId = "odot_highway_connections",
                    lat = 44.0808, lon = -123.0465, highwayNumber = "001",
                    exitNumber = null, connectionName = "BELTLINE HWY. CONN. NO. 1",
                    rampType = "con", bearingDeg = 26.0,
                    polyline = ValhallaPolylineAndGeo.encodePolyline6(listOf(LatLon(44.0808, -123.0465), LatLon(44.0815, -123.0462))),
                    confidence = 0.85
                )
            )
        )
        assertNotNull(res)
        assertFalse(res!!.isAmbiguous)
        assertNull(res.exitNumber)
        assertEquals("BELTLINE HWY. CONN. NO. 1", res.connectionName)
    }

    @Test
    fun authoritativeValhallaSignpost_preservedWithoutOverwrite() {
        val route = OfflineRoute(
            id = "valhalla_sig", summaryLabel = "v", distanceMeters = 500.0, durationSeconds = 30.0,
            shape = listOf(LatLon(44.0794, -123.0468), LatLon(44.0803, -123.0467), LatLon(44.0810, -123.0465)),
            maneuvers = listOf(
                RouteManeuver(
                    index = 0, type = ManeuverType.EXIT_RIGHT, instructionEn = "Exit",
                    streetNames = listOf("OR 569"), lengthMeters = 300.0, timeSeconds = 15.0,
                    beginShapeIndex = 1, endShapeIndex = 2, lat = 44.0803, lon = -123.0467,
                    signpost = HighwaySignpost(exitNumbers = listOf("195B"), exitTowards = listOf("Airport")),
                    isHighwayExitOrSplit = true, isHighwayRoad = true
                )
            )
        )
        val coreData = com.example.data.packs.RouteOsmLaneData(
            routeId = route.id,
            exitNodesByManeuverIndex = mapOf(0 to OsmExitNodeRecord(838289902L, 44.0803, -123.0467, ref = "195A"))
        )
        val out = RouteExtrasPipeline.enrich(route, coreData, advancedRoadDataReader = null).maneuvers[0]
        assertEquals(listOf("195B"), out.signpost?.exitNumbers)
        assertEquals(ExitFieldSource.VALHALLA, out.signpostProvenance.numberSource)
    }

    @Test
    fun sampleApproachPoint_sparseAndDense_interpolates20mAndCapsAtPreviousManeuver() {
        // Sparse 200 m segment -> sample must land ~20 m back inside [0,1]
        val sparseShape = listOf(LatLon(44.0500, -123.0900), LatLon(44.0518, -123.0900), LatLon(44.0518, -123.0880))
        val sparseRoute = OfflineRoute(
            id = "sparse", summaryLabel = "s", distanceMeters = 400.0, durationSeconds = 30.0,
            shape = sparseShape,
            maneuvers = listOf(
                RouteManeuver(0, ManeuverType.DEPART, "Go", listOf("High St"), 200.0, 15.0, 0, 1, sparseShape[0].lat, sparseShape[0].lon),
                RouteManeuver(1, ManeuverType.RIGHT, "Turn right", listOf("8th Ave"), 200.0, 15.0, 1, 2, sparseShape[1].lat, sparseShape[1].lon)
            )
        )
        val s = AdvancedRoadRouteEnricher.sampleApproachPoint(sparseRoute, sparseRoute.maneuvers[1], 20.0)!!
        val distFromPivot = com.example.navigation.GeoMath.haversineMeters(s.lat, s.lon, sparseShape[1].lat, sparseShape[1].lon)
        assertTrue("Expected ~20 m back on sparse segment, got $distFromPivot", distFromPivot in 18.0..22.0)
        assertEquals(0, s.edgeShapeIndex)

        // Dense 5 m steps with previous maneuver starting at index 2 -> capped at index 2 (~10 m back, never index 0)
        val denseShape = (0..6).map { LatLon(44.0500 + it * 0.000045, -123.0900) }
        val denseRoute = OfflineRoute(
            id = "dense", summaryLabel = "d", distanceMeters = 30.0, durationSeconds = 5.0,
            shape = denseShape,
            maneuvers = listOf(
                RouteManeuver(0, ManeuverType.LEFT, "Prev", listOf("High St"), 10.0, 2.0, 2, 4, denseShape[2].lat, denseShape[2].lon),
                RouteManeuver(1, ManeuverType.RIGHT, "Next", listOf("8th Ave"), 10.0, 2.0, 4, 6, denseShape[4].lat, denseShape[4].lon)
            )
        )
        val d = AdvancedRoadRouteEnricher.sampleApproachPoint(denseRoute, denseRoute.maneuvers[1], 20.0)!!
        assertTrue("Sample must never walk past previous maneuver index 2 (got ${d.edgeShapeIndex})", d.edgeShapeIndex >= 2)
    }

    @Test
    fun restrictionOnlyAndContradictions_handledSafely() {
        val poly = ValhallaPolylineAndGeo.encodePolyline6(listOf(LatLon(44.045, -123.078), LatLon(44.046, -123.078)))
        val existing = listOf(
            LaneInfo(listOf(LaneDirection.THROUGH), listOf(LaneDirection.THROUGH), isRecommended = true, isActive = true, level = LaneHighlightTier.ACTIVE),
            LaneInfo(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), isRecommended = true, isActive = true, level = LaneHighlightTier.ACTIVE)
        )
        val m = RouteManeuver(
            0, ManeuverType.RIGHT, "Right", listOf("13th Ave"), 100.0, 10.0, 0, 1, 44.046, -123.078, lanes = existing
        )

        // 1. All-restricted mask -> must NOT silently clear into unrestricted recommendation
        val allNoRec = laneWayRec(
            wayId = 1L, oneway = "yes", isRamp = false, lanes = 2,
            turnLanes = "through|right", restrictedLanes = """{"access:lanes":"no|no"}""",
            polyline = poly, minLat = 44.045, minLon = -123.078, maxLat = 44.046, maxLon = -123.078, confidence = 0.9
        )
        val allNoMatch = AdvancedLaneEnricher.matchApproachOsmLaneWay(44.0455, -123.078, 0f, candidates = listOf(allNoRec))!!
        val allNoOut = AdvancedLaneEnricher.enrichManeuverLanes(m.copy(lanes = emptyList()), allNoMatch, 0.0)
        assertTrue(allNoOut.hasImplausibleOsmRestrictions)
        assertFalse("All-restricted mask must suppress actionable advice", LaneGuidanceDecision.evaluate(allNoOut).hasActionableLaneGuidance)

        // 2. Conflicting access:lanes=yes vs motor_vehicle:lanes=no -> detected as implausible
        val contraWay = OsmLaneWayRecord(
            wayId = 2L, oneway = "yes", lanes = 2,
            restrictedLanes = """{"access:lanes":"yes|yes","motor_vehicle:lanes":"yes|no"}"""
        )
        assertTrue(OsmLaneTagParser.hasConflictingRestrictionTags(contraWay, 0.0, 2))
        assertTrue(OsmLaneTagParser.isRestrictionDataImplausible(contraWay, 0.0, 2))

        // 3. Valid EmX bus lane (access=no + bus=designated) is NOT a contradiction!
        val emxWay = OsmLaneWayRecord(
            wayId = 3L, oneway = "yes", lanes = 2,
            restrictedLanes = """{"access:lanes":"yes|no","bus:lanes":"yes|designated"}"""
        )
        assertFalse(OsmLaneTagParser.hasConflictingRestrictionTags(emxWay, 0.0, 2))
        val restrictedFlags = OsmLaneTagParser.resolveRestrictedLaneFlags(emxWay, 0.0, 2)
        assertEquals(listOf(false, true), restrictedFlags)
    }
}

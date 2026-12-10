package com.example

import com.example.data.search.PlaceSearchResult
import com.example.data.search.RoadHazardPoint
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.navigation.LandmarkPlacement
import com.example.navigation.LandmarkReferenceResolver
import com.example.navigation.LaneDirection
import com.example.navigation.LaneGuidanceDecision
import com.example.navigation.LaneInfo
import com.example.navigation.LatLon
import com.example.navigation.ManeuverReference
import com.example.navigation.ManeuverType
import com.example.navigation.NavigationSessionController
import com.example.navigation.OfflineRoute
import com.example.navigation.ReferencePhraseFormatter
import com.example.navigation.RouteManeuver
import com.example.navigation.RouteReferencePoints
import com.example.navigation.VoicePhraseBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L5 unit tests covering traffic-light counting, mid-block crossing rejection, Valhalla cross-check,
 * landmark ambiguity & highway gating, priority order, and bilingual EN/FA reference phrasing.
 */
class GuideLandmarkDirectionsTest {

    private fun latAtNorthMeters(baseLat: Double, northMeters: Double): Double =
        baseLat + (northMeters / 111_320.0)

    private fun lonAtEastMeters(baseLat: Double, baseLon: Double, eastMeters: Double): Double =
        baseLon + (eastMeters / (111_320.0 * kotlin.math.cos(Math.toRadians(baseLat))))

    private fun makePlace(
        id: String,
        name: String,
        brand: String,
        category: String,
        lat: Double,
        lon: Double,
        relevanceScore: Double = 100.0
    ) = PlaceSearchResult(
        id = id,
        name = name,
        brand = brand,
        category = category,
        address = "",
        city = "Eugene",
        stateCode = "or",
        postcode = "97401",
        lat = lat,
        lon = lon,
        distanceMeters = 10.0,
        relevanceScore = relevanceScore,
        source = "offline_pack"
    )

    private fun buildNorthboundCityRoute(
        roadClass: String = "secondary",
        valhallaSignalIndices: Set<Int> = emptySet(),
        junctionIndices: Set<Int> = setOf(1, 2, 3)
    ): OfflineRoute {
        val baseLat = 44.0500
        val baseLon = -123.0900
        val shape = listOf(
            LatLon(latAtNorthMeters(baseLat, 0.0), baseLon),
            LatLon(latAtNorthMeters(baseLat, 100.0), baseLon),
            LatLon(latAtNorthMeters(baseLat, 200.0), baseLon),
            LatLon(latAtNorthMeters(baseLat, 300.0), baseLon),
            LatLon(latAtNorthMeters(baseLat, 300.0), lonAtEastMeters(baseLat, baseLon, 50.0))
        )
        val maneuver = RouteManeuver(
            index = 1,
            type = ManeuverType.RIGHT,
            instructionEn = "Turn right onto Coburg Road",
            streetNames = listOf("Coburg Road"),
            lengthMeters = 50.0,
            timeSeconds = 10.0,
            beginShapeIndex = 3,
            endShapeIndex = 4,
            lat = shape[3].lat,
            lon = shape[3].lon
        )
        val roadClasses = shape.indices.associateWith { roadClass }
        return OfflineRoute(
            id = "eugene_test_route",
            summaryLabel = "via Coburg Rd",
            distanceMeters = 350.0,
            durationSeconds = 35.0,
            shape = shape,
            maneuvers = listOf(maneuver),
            roadClassByShapeIndex = roadClasses,
            valhallaTrafficSignalShapeIndices = valhallaSignalIndices,
            junctionShapeIndices = junctionIndices
        )
    }

    @Test
    fun countsFirstSecondAndThirdSignalsOnRoute() {
        val route = buildNorthboundCityRoute()
        val hazards = listOf(
            RoadHazardPoint(1L, "traffic_signals", route.shape[1].lat, route.shape[1].lon, "signal1"),
            RoadHazardPoint(2L, "traffic_signals", route.shape[2].lat, route.shape[2].lon, "signal2"),
            RoadHazardPoint(3L, "traffic_signals", route.shape[3].lat, route.shape[3].lon, "signal3")
        )
        val refPoints = RouteReferencePoints.build(route, hazards)
        assertEquals(3, refPoints.signals.size)

        val res3 = refPoints.resolveForManeuver(route, route.maneuvers[0], 10.0, emptyList(), 12f, false)
        assertTrue(res3.reference is ManeuverReference.TrafficLight)
        assertEquals(3, (res3.reference as ManeuverReference.TrafficLight).ordinal)
        assertEquals(3, res3.countedSignals.size)

        val res2 = refPoints.resolveForManeuver(route, route.maneuvers[0], 120.0, emptyList(), 12f, false)
        assertEquals(2, (res2.reference as ManeuverReference.TrafficLight).ordinal)

        val res1 = refPoints.resolveForManeuver(route, route.maneuvers[0], 220.0, emptyList(), 12f, false)
        assertEquals(1, (res1.reference as ManeuverReference.TrafficLight).ordinal)
    }

    @Test
    fun midBlockPedestrianCrossingIsIgnoredAndNotCounted() {
        val route = buildNorthboundCityRoute(junctionIndices = setOf(2, 3))
        val midBlockPoint = LatLon(latAtNorthMeters(44.0500, 150.0), -123.0900)
        val hazards = listOf(
            RoadHazardPoint(10L, "traffic_signals", route.shape[1].lat, route.shape[1].lon, "crossing=traffic_signals"),
            RoadHazardPoint(11L, "traffic_signals", midBlockPoint.lat, midBlockPoint.lon, "ped_signal"),
            RoadHazardPoint(12L, "traffic_signals", route.shape[3].lat, route.shape[3].lon, "junction_signal")
        )
        val refPoints = RouteReferencePoints.build(route, hazards)
        assertEquals(1, refPoints.signals.size)
        assertEquals(12L, refPoints.signals.first().id)

        val res = refPoints.resolveForManeuver(route, route.maneuvers[0], 10.0, emptyList(), 11f, false)
        assertEquals(1, (res.reference as ManeuverReference.TrafficLight).ordinal)
    }

    @Test
    fun valhallaSourceDisagreementDisablesSignalCounting() {
        val route = buildNorthboundCityRoute(valhallaSignalIndices = setOf(3))
        val hazards = listOf(
            RoadHazardPoint(1L, "traffic_signals", route.shape[1].lat, route.shape[1].lon, "s1"),
            RoadHazardPoint(2L, "traffic_signals", route.shape[3].lat, route.shape[3].lon, "s2")
        )
        val refPoints = RouteReferencePoints.build(route, hazards)
        val res = refPoints.resolveForManeuver(route, route.maneuvers[0], 10.0, emptyList(), 12f, false)
        assertNull(res.reference)
        assertTrue(res.diagnostics.signalCountingDisabledReason?.startsWith("source_disagreement") == true)
    }

    @Test
    fun landmarkAmbiguityWithin120mIsRejected() {
        val route = buildNorthboundCityRoute()
        val p1 = makePlace(
            id = "shell_1", name = "Shell", brand = "Shell", category = "fuel",
            lat = latAtNorthMeters(44.0500, 285.0),
            lon = lonAtEastMeters(44.0500, -123.0900, 12.0),
            relevanceScore = 100.0
        )
        val p2 = makePlace(
            id = "chevron_2", name = "Chevron", brand = "Chevron", category = "fuel",
            lat = latAtNorthMeters(44.0500, 230.0),
            lon = lonAtEastMeters(44.0500, -123.0900, 14.0),
            relevanceScore = 95.0
        )
        val res = LandmarkReferenceResolver.resolve(route, route.maneuvers[0], 300.0, listOf(p1, p2), 11f, false)
        assertNull(res.selected)
        assertTrue(res.diagnostics.any { it.reason == "ambiguous_within_120m" })

        val single = LandmarkReferenceResolver.resolve(route, route.maneuvers[0], 300.0, listOf(p1), 11f, false)
        assertNotNull(single.selected)
        assertEquals("Shell", single.selected!!.displayName)
        assertEquals(LandmarkPlacement.BEFORE_TURN, single.selected!!.placement)
    }

    @Test
    fun highwayAndHighSpeedNeverUseLandmarksOrSignals() {
        val hwyRoute = buildNorthboundCityRoute(roadClass = "motorway")
        val shell = makePlace(
            id = "shell_1", name = "Shell", brand = "Shell", category = "fuel",
            lat = latAtNorthMeters(44.0500, 290.0),
            lon = lonAtEastMeters(44.0500, -123.0900, 12.0)
        )
        val resHwy = LandmarkReferenceResolver.resolve(hwyRoute, hwyRoute.maneuvers[0], 300.0, listOf(shell), 14f, true)
        assertNull(resHwy.selected)

        val cityRoute = buildNorthboundCityRoute(roadClass = "secondary")
        val resFast = LandmarkReferenceResolver.resolve(cityRoute, cityRoute.maneuvers[0], 300.0, listOf(shell), 22f, false)
        assertNull(resFast.selected)
        assertFalse(ReferencePhraseFormatter.isEligibleLastTwoCityStages(NavigationSessionController.STAGE_CITY_1000FT, 200.0, false, 22f))
    }

    @Test
    fun priorityOrderPrefersSignalOverStopSignOverLandmark() {
        val route = buildNorthboundCityRoute()
        val stop = RoadHazardPoint(20L, "stop", route.shape[3].lat, route.shape[3].lon, "stop")
        val signal = RoadHazardPoint(21L, "traffic_signals", route.shape[3].lat, route.shape[3].lon, "signal")
        val shell = makePlace(
            id = "shell_1", name = "Shell", brand = "Shell", category = "fuel",
            lat = latAtNorthMeters(44.0500, 290.0),
            lon = lonAtEastMeters(44.0500, -123.0900, 12.0)
        )

        val withAll = RouteReferencePoints.build(route, listOf(stop, signal))
            .resolveForManeuver(route, route.maneuvers[0], 100.0, listOf(shell), 12f, false)
        assertTrue(withAll.reference is ManeuverReference.TrafficLight)

        val withStop = RouteReferencePoints.build(route, listOf(stop))
            .resolveForManeuver(route, route.maneuvers[0], 100.0, listOf(shell), 12f, false)
        assertTrue(withStop.reference is ManeuverReference.StopSign)

        val withLandmark = RouteReferencePoints.build(route, emptyList())
            .resolveForManeuver(route, route.maneuvers[0], 100.0, listOf(shell), 12f, false)
        assertTrue(withLandmark.reference is ManeuverReference.Landmark)
    }

    @Test
    fun formatsEnglishAndPersianPhrasesAndLaneSentenceFollowsTurn() {
        val maneuver = RouteManeuver(
            index = 1,
            type = ManeuverType.RIGHT,
            instructionEn = "Turn right onto Coburg Road",
            streetNames = listOf("Coburg Road"),
            lengthMeters = 50.0,
            timeSeconds = 10.0,
            beginShapeIndex = 0,
            endShapeIndex = 1,
            lat = 44.05,
            lon = -123.09,
            lanes = listOf(
                LaneInfo(listOf(LaneDirection.THROUGH), emptyList(), isRecommended = false),
                LaneInfo(listOf(LaneDirection.RIGHT), listOf(LaneDirection.RIGHT), isRecommended = true)
            )
        )
        val secondLight = ManeuverReference.TrafficLight(2, LatLon(44.05, -123.09), 300.0)
        val shellBefore = ManeuverReference.Landmark("1", "Shell", "Shell", "fuel", LandmarkPlacement.BEFORE_TURN, LatLon(44.05, -123.09), 285.0)
        val stopSign = ManeuverReference.StopSign(LatLon(44.05, -123.09), 300.0)

        val enLight = VoicePhraseBuilder.formatSpokenInstruction(
            maneuver = maneuver,
            distanceMeters = 250.0,
            unit = DistanceUnit.IMPERIAL,
            language = AppLanguage.ENGLISH,
            includeLaneGuidance = true,
            announcementStage = NavigationSessionController.STAGE_CITY_1000FT,
            laneDecision = LaneGuidanceDecision.evaluate(maneuver),
            speedMps = 12f,
            isHighway = false,
            maneuverReference = secondLight
        )
        assertTrue(enLight.startsWith("At the second traffic light, turn right onto Coburg Road."))
        assertTrue("Lane cue should follow the turn sentence: $enLight", enLight.contains("lane"))

        val faLight = ReferencePhraseFormatter.formatSpokenReferenceTurn(maneuver, secondLight, AppLanguage.PERSIAN, "در خط راست بمانید")
        assertEquals("سر چراغ دوم به راست بپیچید به Coburg Road. در خط راست بمانید.", faLight)

        val enShell = ReferencePhraseFormatter.formatSpokenReferenceTurn(maneuver, shellBefore, AppLanguage.ENGLISH)
        assertEquals("Turn right after the Shell gas station onto Coburg Road.", enShell)

        val faShell = ReferencePhraseFormatter.formatSpokenReferenceTurn(maneuver, shellBefore, AppLanguage.PERSIAN)
        assertEquals("بعد از پمپ بنزین شل به راست بپیچید به Coburg Road.", faShell)

        val enStop = ReferencePhraseFormatter.formatSpokenReferenceTurn(maneuver, stopSign, AppLanguage.ENGLISH)
        assertEquals("At the stop sign, turn right onto Coburg Road.", enStop)

        val faStop = ReferencePhraseFormatter.formatSpokenReferenceTurn(maneuver, stopSign, AppLanguage.PERSIAN)
        assertEquals("سر تابلوی ایست به راست بپیچید به Coburg Road.", faStop)

        val farEn = VoicePhraseBuilder.formatSpokenInstruction(
            maneuver = maneuver,
            distanceMeters = 800.0,
            unit = DistanceUnit.IMPERIAL,
            language = AppLanguage.ENGLISH,
            announcementStage = NavigationSessionController.STAGE_CITY_HALF_MI,
            speedMps = 12f,
            isHighway = false,
            maneuverReference = secondLight
        )
        assertFalse(farEn.contains("second traffic light"))

        val expectedFaCategories = mapOf(
            "fuel" to "پمپ بنزین",
            "restaurant" to "رستوران",
            "coffee" to "کافه",
            "pharmacy" to "داروخانه",
            "supermarket" to "سوپرمارکت",
            "bank" to "بانک",
            "hotel" to "هتل",
            "car_wash" to "کارواش",
            "school" to "مدرسه",
            "hospital" to "بیمارستان",
            "church" to "کلیسا",
            "park" to "پارک"
        )
        expectedFaCategories.forEach { (key, word) ->
            assertEquals(word, ReferencePhraseFormatter.persianCategoryWord(key))
        }
    }
}

package com.example

import com.example.data.search.RoadHazardPoint
import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.i18n.stringsFor
import com.example.navigation.LatLon
import com.example.navigation.LeftTurnAvoidance
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import com.example.navigation.RouteOptions
import com.example.navigation.RoutePreferenceScorer
import com.example.navigation.RouteReferencePoints
import com.example.navigation.TravelMode
import com.example.navigation.ValhallaResponseParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R6 unit tests: scorer math, left-turn classification (signal, all-way stop, residential-residential),
 * 25% / 8 min auto-pick caps, Strongly retry path, preview badges, and request builder options.
 */
class GuideRoutePreferencesTest {

    private fun latNorth(baseLat: Double, meters: Double) = baseLat + meters / 111_320.0

    private fun buildLinearRoute(
        id: String,
        segmentCount: Int = 10,
        segmentMeters: Double = 200.0,
        durationSeconds: Double = 200.0,
        roadClasses: Map<Int, String> = emptyMap(),
        unpaved: Map<Int, Boolean> = emptyMap(),
        surfaces: Map<Int, String> = emptyMap(),
        lanesByIndex: Map<Int, Int> = emptyMap(),
        maneuvers: List<RouteManeuver> = emptyList()
    ): OfflineRoute {
        val baseLat = 44.0500
        val baseLon = -123.0900
        val shape = (0..segmentCount).map { i -> LatLon(latNorth(baseLat, i * segmentMeters), baseLon) }
        return OfflineRoute(
            id = id,
            summaryLabel = id,
            distanceMeters = segmentCount * segmentMeters,
            durationSeconds = durationSeconds,
            shape = shape,
            maneuvers = maneuvers,
            roadClassByShapeIndex = roadClasses,
            unpavedByShapeIndex = unpaved,
            surfaceByShapeIndex = surfaces,
            edgeLaneCountsByShapeIndex = lanesByIndex
        )
    }

    @Test
    fun scorerMathAppliesMinorRoadsUnpavedAndUnprotectedLeftPenalties() {
        val baseLat = 44.0500
        val baseLon = -123.0900
        val leftManeuver = RouteManeuver(
            index = 1, type = ManeuverType.LEFT, instructionEn = "Turn left onto Main St",
            streetNames = listOf("Main St"), lengthMeters = 200.0, timeSeconds = 20.0,
            beginShapeIndex = 5, endShapeIndex = 6,
            lat = latNorth(baseLat, 1000.0), lon = baseLon
        )
        // 2000m route: interior is [400m..1600m] (segments 2..7 = 1200m).
        // Put 2 segments (400m) residential & 1 segment (200m) gravel unpaved; entered road is secondary.
        val classes = (0 until 10).associateWith { idx ->
            when (idx) {
                2, 3 -> "residential"
                else -> "secondary"
            }
        }
        val route = buildLinearRoute(
            id = "scored",
            durationSeconds = 200.0,
            roadClasses = classes,
            surfaces = mapOf(6 to "gravel"),
            maneuvers = listOf(leftManeuver)
        )
        val optsSome = RouteOptions(
            preferMainRoads = true,
            avoidUnpavedRoads = true,
            avoidUnprotectedLeftTurns = LeftTurnAvoidance.SOME
        )
        val evalSome = RoutePreferenceScorer.evaluateRoute(route, optsSome)
        assertEquals(1, evalSome.metrics.unprotectedLeftCount)
        assertEquals(200.0, evalSome.metrics.unpavedMeters, 5.0)
        assertEquals(400.0 / 1200.0, evalSome.metrics.minorRoadShare, 0.03)
        // Expected score = 200 + 0.6*minorSec + 300*(0.2) + 45
        val expectedScore = 200.0 + 0.6 * evalSome.metrics.minorRoadSeconds + 60.0 + 45.0
        assertEquals(expectedScore, evalSome.metrics.effectiveScoreSeconds, 2.0)

        val evalStrongly = RoutePreferenceScorer.evaluateRoute(route, optsSome.copy(avoidUnprotectedLeftTurns = LeftTurnAvoidance.STRONGLY))
        assertEquals(evalSome.metrics.effectiveScoreSeconds + 105.0, evalStrongly.metrics.effectiveScoreSeconds, 0.5)
    }

    @Test
    fun leftTurnClassificationRespectsSignalsAllWayStopsAndResidentialOnlyTurns() {
        val baseLat = 44.0500
        val baseLon = -123.0900
        fun leftAt(idx: Int) = RouteManeuver(
            index = idx, type = ManeuverType.LEFT, instructionEn = "Turn left",
            streetNames = listOf("Street $idx"), lengthMeters = 200.0, timeSeconds = 20.0,
            beginShapeIndex = idx, endShapeIndex = idx + 1,
            lat = latNorth(baseLat, idx * 200.0), lon = baseLon
        )

        val route = buildLinearRoute(
            id = "lefts",
            roadClasses = mapOf(
                1 to "residential", 2 to "residential", // residential -> residential (NOT counted)
                3 to "secondary", 4 to "secondary",     // signalized (NOT counted)
                5 to "tertiary", 6 to "tertiary",       // all-way stop (NOT counted)
                7 to "residential", 8 to "secondary"    // unprotected onto arterial (COUNTED)
            ),
            maneuvers = listOf(leftAt(2), leftAt(4), leftAt(6), leftAt(8))
        )
        val hazards = listOf(
            RoadHazardPoint(1L, "traffic_signals", route.shape[4].lat, route.shape[4].lon, "signal"),
            RoadHazardPoint(2L, "stop", route.shape[6].lat, route.shape[6].lon, "all_way_stop")
        )
        val refPoints = RouteReferencePoints.build(route, hazards)
        val unprotected = RoutePreferenceScorer.findUnprotectedLeftTurns(route, refPoints)
        assertEquals(1, unprotected.size)
        assertEquals(8, unprotected.first().maneuverIndex)
    }

    @Test
    fun autoPickNeverExceeds25PercentOr8MinutesSlowerThanFastest() {
        val baseLat = 44.0500
        val baseLon = -123.0900
        val left1 = RouteManeuver(1, ManeuverType.LEFT, "Left", listOf("Coburg Rd"), 200.0, 20.0, 4, 5, latNorth(baseLat, 800.0), baseLon)
        val left2 = RouteManeuver(2, ManeuverType.LEFT, "Left", listOf("Franklin Blvd"), 200.0, 20.0, 6, 7, latNorth(baseLat, 1200.0), baseLon)

        // Fast route (600 s) with 2 unprotected lefts -> Strongly score = 600 + 300 = 900
        val fastRoute = buildLinearRoute(
            id = "fast",
            durationSeconds = 600.0,
            roadClasses = (0 until 10).associateWith { "secondary" },
            maneuvers = listOf(left1, left2)
        )
        // Too slow (> 25%: 760 > 750) even though zero lefts -> MUST NOT be auto-picked
        val tooSlowPct = buildLinearRoute(
            id = "too_slow_pct",
            durationSeconds = 760.0,
            roadClasses = (0 until 10).associateWith { "secondary" }
        )
        // Eligible (700 <= 750) with zero lefts -> score 700 < 900 -> SHOULD be auto-picked
        val goodAlt = buildLinearRoute(
            id = "good_alt",
            durationSeconds = 700.0,
            roadClasses = (0 until 10).associateWith { "secondary" }
        )
        val opts = RouteOptions(avoidUnprotectedLeftTurns = LeftTurnAvoidance.STRONGLY)
        val rankedWithoutGood = RoutePreferenceScorer.rankCandidates(listOf(fastRoute, tooSlowPct), opts)
        assertEquals("fast", rankedWithoutGood.first().route.id)
        assertTrue(rankedWithoutGood[1].metrics.wasCappedByTimeLimit)

        val rankedWithGood = RoutePreferenceScorer.rankCandidates(listOf(fastRoute, tooSlowPct, goodAlt), opts)
        assertEquals("good_alt", rankedWithGood.first().route.id)
        assertEquals(3, rankedWithGood.size)

        // 8-minute (480 s) cap test on long trip (3600 s fastest -> 25% is 900 s, but 8 min cap is 480 s!)
        assertFalse(RoutePreferenceScorer.isWithinAutoPickLimits(3600.0 + 500.0, 3600.0))
        assertTrue(RoutePreferenceScorer.isWithinAutoPickLimits(3600.0 + 470.0, 3600.0))
    }

    @Test
    fun stronglyRetryBuildsExcludeLocationWithRadius10AndRespectsLimits() {
        val baseLat = 44.0500
        val baseLon = -123.0900
        val leftM = RouteManeuver(1, ManeuverType.LEFT, "Left", listOf("Willamette St"), 200.0, 20.0, 4, 5, latNorth(baseLat, 800.0), baseLon)
        val route = buildLinearRoute(
            id = "best",
            durationSeconds = 400.0,
            roadClasses = (0 until 10).associateWith { "secondary" },
            maneuvers = listOf(leftM)
        )
        val opts = RouteOptions(avoidUnprotectedLeftTurns = LeftTurnAvoidance.STRONGLY)
        val eval = RoutePreferenceScorer.evaluateRoute(route, opts)
        val retryOpts = RoutePreferenceScorer.buildStronglyRetryOptions(eval, opts)
        assertNotNull(retryOpts)
        assertEquals(10, retryOpts!!.excludeLocationRadiusMeters)
        assertEquals(1, retryOpts.avoidLocations.size)

        val json = ValhallaResponseParser.buildRouteRequestJson(LatLon(44.05, -123.09), LatLon(44.06, -123.08), retryOpts)
        assertTrue(json.contains("\"exclude_locations\""))
        assertTrue(json.contains("\"radius\":10"))

        val cleanRetry = buildLinearRoute(id = "retry_clean", durationSeconds = 450.0, roadClasses = (0 until 10).associateWith { "secondary" })
        val retryEval = RoutePreferenceScorer.evaluateRoute(cleanRetry, opts, fastestDurationSeconds = 400.0)
        assertTrue(RoutePreferenceScorer.shouldAcceptRetryCandidate(eval, retryEval, 400.0))

        val tooSlowRetry = buildLinearRoute(id = "retry_slow", durationSeconds = 520.0, roadClasses = (0 until 10).associateWith { "secondary" })
        val slowEval = RoutePreferenceScorer.evaluateRoute(tooSlowRetry, opts, fastestDurationSeconds = 400.0)
        assertFalse(RoutePreferenceScorer.shouldAcceptRetryCandidate(eval, slowEval, 400.0))
    }

    @Test
    fun requestBuilderIncludesOptionalValhallaOptionsOnlyWhenEnabledAndFormatsBadges() {
        val o = LatLon(44.05, -123.09)
        val d = LatLon(44.08, -123.07)

        val offJson = ValhallaResponseParser.buildRouteRequestJson(
            o, d, RouteOptions(travelMode = TravelMode.DRIVE, preferMainRoads = false, avoidUnpavedRoads = false)
        )
        assertFalse(offJson.contains("exclude_unpaved"))
        assertFalse(offJson.contains("use_tracks"))
        assertFalse(offJson.contains("use_living_streets"))
        assertFalse(offJson.contains("service_penalty"))

        val onJson = ValhallaResponseParser.buildRouteRequestJson(
            o, d, RouteOptions(travelMode = TravelMode.DRIVE, preferMainRoads = true, avoidUnpavedRoads = true)
        )
        assertTrue(onJson.contains("\"exclude_unpaved\":true"))
        assertTrue(onJson.contains("\"use_tracks\":0.0"))
        assertTrue(onJson.contains("\"use_living_streets\":0.1"))
        assertTrue(onJson.contains("\"service_penalty\":35"))

        val route = buildLinearRoute(
            id = "b",
            durationSeconds = 300.0,
            roadClasses = (0 until 10).associateWith { "secondary" },
            surfaces = mapOf(2 to "gravel", 3 to "gravel", 4 to "gravel")
        )
        val evaluated = RoutePreferenceScorer.evaluateRoute(route, RouteOptions()).route
        val badgesEn = RoutePreferenceScorer.formatPreviewBadges(evaluated, DistanceUnit.IMPERIAL, AppLanguage.ENGLISH, stringsFor(AppLanguage.ENGLISH))
        val badgesFa = RoutePreferenceScorer.formatPreviewBadges(evaluated, DistanceUnit.IMPERIAL, AppLanguage.PERSIAN, stringsFor(AppLanguage.PERSIAN))
        assertTrue(badgesEn.any { it.contains("Unpaved") })
        assertTrue(badgesEn.any { it == "Mostly main roads" })
        assertTrue(badgesFa.any { it.contains("جادهٔ خاکی") })
        assertTrue(badgesFa.any { it == "بیشتر جاده‌های اصلی" })
    }
}

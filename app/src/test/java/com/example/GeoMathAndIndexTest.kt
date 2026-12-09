package com.example

import com.example.data.search.OfflinePlaceSearchEngine
import com.example.navigation.GeoMath
import com.example.navigation.LatLon
import com.example.navigation.ValhallaResponseParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G1 & G2 unit tests: shared GeoMath (R=6371008.8 m, WGS84 local projections, bearings)
 * and RouteGeoIndex (O(1) distance/time/road-class queries on a 300 km synthetic route).
 */
class GeoMathAndIndexTest {

    @Test
    fun g1_geoMath_haversineBearingAngleDiffAndWgs84Projection() {
        assertEquals(6_371_008.8, GeoMath.EARTH_RADIUS_METERS, 0.0001)

        // 1 degree of latitude on a sphere of R = 6,371,008.8 m
        val expectedOneDegSphere = GeoMath.EARTH_RADIUS_METERS * Math.toRadians(1.0)
        assertEquals(expectedOneDegSphere, GeoMath.haversineMeters(0.0, 0.0, 1.0, 0.0), 1e-4)
        // OfflinePlaceSearchEngine delegates directly to GeoMath
        assertEquals(
            GeoMath.haversineMeters(44.0521, -123.0868, 45.5152, -122.6784),
            OfflinePlaceSearchEngine.haversineMeters(44.0521, -123.0868, 45.5152, -122.6784),
            1e-9
        )

        // Initial bearings & angle diffs
        val origin = LatLon(44.0521, -123.0868)
        val north = GeoMath.destinationPoint(origin, 0.0, 1000.0)
        val east = GeoMath.destinationPoint(origin, 90.0, 1000.0)
        assertEquals(0.0, GeoMath.angleDiffDegrees(0.0, GeoMath.initialBearingDegrees(origin, north)), 0.05)
        assertEquals(90.0, GeoMath.initialBearingDegrees(origin, east), 0.1)
        assertEquals(ValhallaResponseParser.bearingDegrees(origin, east), GeoMath.initialBearingDegrees(origin, east), 1e-9)
        assertEquals(10.0, GeoMath.angleDiffDegrees(355.0, 5.0), 1e-9)
        assertEquals(180.0, GeoMath.angleDiffDegrees(0.0, 180.0), 1e-9)
        assertEquals(10.0, GeoMath.signedAngleDiffDegrees(355.0, 5.0), 1e-9)
        assertEquals(-10.0, GeoMath.signedAngleDiffDegrees(5.0, 355.0), 1e-9)

        // WGS84 ellipsoid meters per degree at equator vs 45N vs 60N
        assertEquals(110_574.3, GeoMath.metersPerDegreeLat(0.0), 1.0)
        assertEquals(111_131.7, GeoMath.metersPerDegreeLat(45.0), 1.0)
        assertEquals(111_412.2, GeoMath.metersPerDegreeLat(60.0), 1.0)
        assertEquals(111_319.5, GeoMath.metersPerDegreeLon(0.0), 1.0)
        assertEquals(78_846.8, GeoMath.metersPerDegreeLon(45.0), 1.0)

        // Round-trip local East/North projection accurate to sub-millimeter
        val shifted = GeoMath.fromLocalEastNorth(origin, eastMeters = 250.0, northMeters = -180.0)
        val back = GeoMath.toLocalEastNorth(origin, shifted)
        assertEquals(250.0, back.eastMeters, 1e-6)
        assertEquals(-180.0, back.northMeters, 1e-6)

        // Point-to-segment distance
        val segA = origin
        val segB = GeoMath.fromLocalEastNorth(origin, eastMeters = 0.0, northMeters = 200.0)
        val sidePt = GeoMath.fromLocalEastNorth(origin, eastMeters = 12.5, northMeters = 100.0)
        val d = GeoMath.pointToSegmentDistanceMeters(sidePt.lat, sidePt.lon, segA, segB)
        assertEquals(12.5, d, 0.05)
        assertTrue(GeoMath.haversineMeters(origin, origin) == 0.0)
    }

    @Test
    fun g2_routeGeoIndex_300kmSyntheticRouteMatchesLegacyWithinHalfMeter() {
        // Build a 300 km route with 15,000 segments (~20 m each) with slight curves
        val segmentCount = 15_000
        val shape = ArrayList<LatLon>(segmentCount + 1)
        var cur = LatLon(44.0521, -123.0868)
        shape.add(cur)
        for (i in 0 until segmentCount) {
            // Gently curve north-northeast so lat/lon both vary
            val bearingDeg = if (i < 12_000) 5.0 + (i % 100) * 0.05 else 35.0
            cur = GeoMath.destinationPoint(cur, bearingDeg, 20.0)
            shape.add(cur)
        }

        // Two maneuvers: 240 km motorway at 30 m/s (8000 s), then 60 km city at 12 m/s (5000 s)
        val m0 = com.example.navigation.RouteManeuver(
            index = 0,
            type = com.example.navigation.ManeuverType.DEPART,
            instructionEn = "Drive north on I-5",
            streetNames = listOf("I-5"),
            lengthMeters = 240_000.0,
            timeSeconds = 8_000.0,
            beginShapeIndex = 0,
            endShapeIndex = 12_000,
            lat = shape[0].lat,
            lon = shape[0].lon,
            isHighwayRoad = true
        )
        val m1 = com.example.navigation.RouteManeuver(
            index = 1,
            type = com.example.navigation.ManeuverType.EXIT_RIGHT,
            instructionEn = "Take exit toward city",
            streetNames = listOf("Oak St"),
            lengthMeters = 60_000.0,
            timeSeconds = 5_000.0,
            beginShapeIndex = 12_000,
            endShapeIndex = segmentCount,
            lat = shape[12_000].lat,
            lon = shape[12_000].lon,
            isHighwayExitOrSplit = true
        )
        val roadClasses = HashMap<Int, String>(4)
        roadClasses[0] = "motorway"
        roadClasses[12_000] = "secondary"

        val route = com.example.navigation.OfflineRoute(
            id = "test_300km",
            summaryLabel = "300 km synthetic",
            distanceMeters = 300_000.0,
            durationSeconds = 13_000.0,
            shape = shape,
            maneuvers = listOf(m0, m1),
            roadClassByShapeIndex = roadClasses
        )

        val idx = route.geoIndex
        assertEquals(300_000.0, idx.totalDistanceMeters, 1.0)
        assertEquals(13_000.0, idx.totalExpectedTimeSeconds, 1.0)
        assertEquals("motorway", idx.roadClassAt(6_000))
        assertEquals("secondary", idx.roadClassAt(13_500))

        // Sample points across the entire 300 km route and verify <= 0.5 m agreement with legacy O(n) helpers
        val sampleSegments = listOf(0, 17, 500, 3_333, 7_500, 11_999, 12_000, 14_500, 14_999)
        var maxErrorMeters = 0.0
        for (seg in sampleSegments) {
            val a = shape[seg]
            val b = shape[seg + 1]
            val mid = LatLon((a.lat + b.lat) * 0.5, (a.lon + b.lon) * 0.5)

            val oldProg = com.example.navigation.NavigationGeometryHelper.progressAlongRouteMeters(shape, mid, seg)
            val newProg = idx.progressMeters(seg, mid)
            val progErr = kotlin.math.abs(oldProg - newProg)
            if (progErr > maxErrorMeters) maxErrorMeters = progErr
            assertTrue("progress error $progErr > 0.5 m at seg $seg", progErr <= 0.5)

            val oldRem = com.example.navigation.NavigationGeometryHelper.polylineDistanceFromPoint(shape, mid, seg, shape.lastIndex)
            val newRem = idx.remainingDistanceMeters(newProg)
            val remErr = kotlin.math.abs(oldRem - newRem)
            if (remErr > maxErrorMeters) maxErrorMeters = remErr
            assertTrue("remaining error $remErr > 0.5 m at seg $seg", remErr <= 0.5)

            if (seg < 12_000) {
                val oldToExit = com.example.navigation.NavigationGeometryHelper.polylineDistanceFromPoint(shape, mid, seg, 12_000)
                val newToExit = idx.distanceToVertex(newProg, 12_000)
                val exitErr = kotlin.math.abs(oldToExit - newToExit)
                if (exitErr > maxErrorMeters) maxErrorMeters = exitErr
                assertTrue("distanceToVertex error $exitErr > 0.5 m at seg $seg", exitErr <= 0.5)
            }
        }
        assertTrue("max error $maxErrorMeters should be <= 0.5 m", maxErrorMeters <= 0.5)

        // Expected time between highway half-point and exit (120 km @ 30 m/s = 4000 s)
        assertEquals(4_000.0, idx.expectedTimeBetween(6_000, 12_000), 2.0)
        // Expected time across city leg (60 km @ 12 m/s = 5000 s)
        assertEquals(5_000.0, idx.expectedTimeBetween(12_000, segmentCount), 2.0)
    }

    @Test
    fun g2_edgeSpeedMapFeedsRouteGeoIndexTime() {
        // Build 4 segments of 300 m each: first 600 m @ 30 m/s = 20 s, next 600 m @ 10 m/s = 60 s
        val pts = mutableListOf(LatLon(44.0, -123.0))
        repeat(4) { pts.add(GeoMath.destinationPoint(pts.last(), 0.0, 300.0)) }
        val route = com.example.navigation.OfflineRoute(
            id = "trace_speed",
            summaryLabel = "trace speed",
            distanceMeters = 1200.0,
            durationSeconds = 80.0,
            shape = pts,
            maneuvers = emptyList(),
            roadClassByShapeIndex = mapOf(0 to "motorway", 1 to "motorway", 2 to "residential", 3 to "residential"),
            edgeSpeedMpsByShapeIndex = mapOf(0 to 30.0, 1 to 30.0, 2 to 10.0, 3 to 10.0)
        )
        assertEquals(20.0, route.geoIndex.expectedTimeBetween(0, 2), 0.5)
        assertEquals(60.0, route.geoIndex.expectedTimeBetween(2, 4), 0.5)
        assertEquals(80.0, route.geoIndex.totalExpectedTimeSeconds, 1.0)
        assertEquals("motorway", route.geoIndex.roadClassAt(1))
        assertEquals("residential", route.geoIndex.roadClassAt(3))
        // Progress-based expected time halfway through first leg (300 m @ 30 m/s = 10 s)
        assertEquals(10.0, route.geoIndex.expectedTimeAtProgress(300.0), 0.5)
        assertEquals(70.0, route.geoIndex.expectedRemainingTimeSeconds(300.0), 0.5)
    }
}

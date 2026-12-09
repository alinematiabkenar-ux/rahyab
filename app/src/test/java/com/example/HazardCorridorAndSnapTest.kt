package com.example

import com.example.data.preferences.UserSettings
import com.example.data.search.RoadHazardPoint
import com.example.navigation.GeoMath
import com.example.navigation.GpsFix
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.NavigationAlertEvaluator
import com.example.navigation.NavigationGeometryHelper
import com.example.navigation.OfflineRoute
import com.example.navigation.RoadAlertKind
import com.example.navigation.RouteHazardCorridorIndex
import com.example.navigation.RouteManeuver
import com.example.navigation.TravelMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for G5 (precomputed on-route DB hazard corridor & free-drive speed gate)
 * and G6 (accuracy-aware route snapping & MissedExitDetector).
 */
class HazardCorridorAndSnapTest {

    private val origin = LatLon(44.0500, -123.0900)

    private fun offsetPoint(origin: LatLon, eastM: Double, northM: Double): LatLon =
        GeoMath.fromLocalEastNorth(origin, eastM, northM)

    private fun buildLShapedRoute(): OfflineRoute {
        // 300 m due North, then 300 m due East (total 600 m)
        val p0 = origin
        val p1 = offsetPoint(origin, 0.0, 300.0)
        val p2 = offsetPoint(origin, 300.0, 300.0)
        return OfflineRoute(
            id = "route_l_shape",
            summaryLabel = "L-Route",
            distanceMeters = 600.0,
            durationSeconds = 60.0,
            shape = listOf(p0, p1, p2),
            maneuvers = listOf(
                RouteManeuver(0, ManeuverType.DEPART, "North", listOf("Main St"), 300.0, 30.0, 0, 1, p0.lat, p0.lon),
                RouteManeuver(1, ManeuverType.RIGHT, "East", listOf("Oak Ave"), 300.0, 30.0, 1, 2, p1.lat, p1.lon),
                RouteManeuver(2, ManeuverType.ARRIVE, "Arrive", emptyList(), 0.0, 0.0, 2, 2, p2.lat, p2.lon)
            )
        )
    }

    @Test
    fun g5_corridorFiltersLateralThresholdsAndDirectionalCrossStreetStopSigns() {
        val route = buildLShapedRoute()
        val settings = UserSettings(
            alertStopSignEnabled = true,
            alertSchoolZoneEnabled = true,
            alertRailroadEnabled = true,
            alertSpeedCameraEnabled = true
        )

        // 1. On-route stop sign 8 m lateral on northbound leg, direction 0 deg (aligned) -> INCLUDED
        val onRouteStop = offsetPoint(origin, 8.0, 180.0)
        val hOnRouteStop = RoadHazardPoint(1L, "stop_sign", onRouteStop.lat, onRouteStop.lon, "Main Stop", directionDegrees = 5f)

        // 2. Cross-street stop sign 6 m lateral at same intersection, direction 90 deg (> 50 deg diff) -> EXCLUDED
        val crossStop = offsetPoint(origin, 6.0, 160.0)
        val hCrossStop = RoadHazardPoint(2L, "stop_sign", crossStop.lat, crossStop.lon, "Cross Stop", directionDegrees = 90f)

        // 3. Parallel-street stop sign 18 m lateral (> 12 m) -> EXCLUDED
        val parallelStop = offsetPoint(origin, 18.0, 140.0)
        val hParallelStop = RoadHazardPoint(3L, "stop_sign", parallelStop.lat, parallelStop.lon, "Parallel Stop")

        // 4. School zone 25 m lateral (<= 30 m) -> INCLUDED
        val schoolPt = offsetPoint(origin, 25.0, 220.0)
        val hSchool = RoadHazardPoint(4L, "school_zone", schoolPt.lat, schoolPt.lon, "Elm School")

        // 5. Railroad crossing 10 m lateral (<= 12 m) -> INCLUDED; 16 m lateral (> 12 m) -> EXCLUDED
        val railIn = offsetPoint(origin, 10.0, 260.0)
        val railOut = offsetPoint(origin, 16.0, 250.0)
        val hRailIn = RoadHazardPoint(5L, "railroad", railIn.lat, railIn.lon, "UP Crossing")
        val hRailOut = RoadHazardPoint(6L, "railroad", railOut.lat, railOut.lon, "Far Crossing")

        // 6. Stop sign around the 90 deg bend on eastbound leg (at 300 m + 120 m = 420 m along route)
        val aroundCornerStop = offsetPoint(origin, 120.0, 305.0) // 5 m north of eastbound leg
        val hCornerStop = RoadHazardPoint(7L, "stop_sign", aroundCornerStop.lat, aroundCornerStop.lon, "Oak Stop", directionDegrees = 88f)

        val dbHazards = listOf(hOnRouteStop, hCrossStop, hParallelStop, hSchool, hRailIn, hRailOut, hCornerStop)
        val corridor = RouteHazardCorridorIndex.build(route, dbHazards)

        val matchedIds = corridor.hazards.map { it.hazard.id }.toSet()
        assertTrue("On-route stop sign must be included", 1L in matchedIds)
        assertFalse("Cross-street stop sign (90 deg bearing) must be excluded", 2L in matchedIds)
        assertFalse("Parallel-street stop sign (18 m lateral) must be excluded", 3L in matchedIds)
        assertTrue("School zone at 25 m lateral must be included", 4L in matchedIds)
        assertTrue("Railroad at 10 m lateral must be included", 5L in matchedIds)
        assertFalse("Railroad at 16 m lateral must be excluded", 6L in matchedIds)
        assertTrue("Eastbound stop sign around bend must be included", 7L in matchedIds)

        // Around-the-corner hazard distance must be along-route (~370 m from progress 50 m), NOT straight-line (~282 m)!
        val cornerEntry = corridor.hazards.first { it.hazard.id == 7L }
        assertEquals(420.0, cornerEntry.alongRouteProgressMeters, 2.0)
        val fixAt50m = GpsFix(
            lat = offsetPoint(origin, 0.0, 50.0).lat,
            lon = offsetPoint(origin, 0.0, 50.0).lon,
            bearing = 0f, hasBearing = true, speedMps = 12f, accuracyMeters = 5f, timestampMs = 1_000L
        )
        val nearest = NavigationAlertEvaluator.findNearestAheadAlert(
            fix = fixAt50m,
            routeAlerts = emptyList(),
            dbHazards = dbHazards,
            userReports = emptyList(),
            settings = settings,
            travelMode = TravelMode.DRIVE,
            corridorIndex = corridor,
            vehicleProgressMeters = 50.0,
            geoIndex = route.geoIndex
        )
        assertNotNull(nearest)
        assertEquals("db_hazard_1", nearest!!.id)
        assertEquals(130.0, nearest.distanceMeters, 2.0)

        // Behind vehicle: progress = 270 m -> hOnRouteStop (180 m), hSchool (220 m), hRailIn (260 m) are behind!
        // Only hCornerStop at 420 m (150 m along route ahead) should trigger.
        val fixAt270m = GpsFix(
            lat = offsetPoint(origin, 0.0, 270.0).lat,
            lon = offsetPoint(origin, 0.0, 270.0).lon,
            bearing = 0f, hasBearing = true, speedMps = 12f, accuracyMeters = 5f, timestampMs = 2_000L
        )
        val afterPass = NavigationAlertEvaluator.findNearestAheadAlert(
            fix = fixAt270m,
            routeAlerts = emptyList(),
            dbHazards = dbHazards,
            userReports = emptyList(),
            settings = settings,
            travelMode = TravelMode.DRIVE,
            corridorIndex = corridor,
            vehicleProgressMeters = 270.0,
            geoIndex = route.geoIndex
        )
        assertNotNull(afterPass)
        assertEquals("db_hazard_7", afterPass!!.id)
        assertEquals(150.0, afterPass.distanceMeters, 2.5)
    }

    @Test
    fun g5_freeDriveConeDisabledWhenStoppedAndActiveAbove3Mps() {
        val hazardPt = offsetPoint(origin, 0.0, 120.0)
        val stopHazard = RoadHazardPoint(10L, "stop_sign", hazardPt.lat, hazardPt.lon, "Stop")
        val camHazard = RoadHazardPoint(11L, "speed_camera", hazardPt.lat, hazardPt.lon, "Cam")
        val settings = UserSettings(alertStopSignEnabled = true, alertSpeedCameraEnabled = true)

        val stoppedFix = GpsFix(origin.lat, origin.lon, bearing = 0f, hasBearing = true, speedMps = 0.5f, accuracyMeters = 5f, timestampMs = 1_000L)
        assertFalse("Stopped vehicle must not match isRoughlyAhead", NavigationGeometryHelper.isRoughlyAhead(stoppedFix, hazardPt.lat, hazardPt.lon))
        val stoppedAlert = NavigationAlertEvaluator.findNearestAheadAlert(
            fix = stoppedFix,
            routeAlerts = emptyList(),
            dbHazards = listOf(stopHazard, camHazard),
            userReports = emptyList(),
            settings = settings
        )
        assertNull("Stopped free-drive must emit no new hazard alerts", stoppedAlert)
        val (freeCamStopped, speakCamStopped) = NavigationAlertEvaluator.evaluateFreeDriveCameraAlert(
            stoppedFix, listOf(camHazard), settings, mutableSetOf()
        )
        assertNull(freeCamStopped)
        assertNull(speakCamStopped)

        val movingFix = stoppedFix.copy(speedMps = 10.0f)
        assertTrue(NavigationGeometryHelper.isRoughlyAhead(movingFix, hazardPt.lat, hazardPt.lon))
        val movingAlert = NavigationAlertEvaluator.findNearestAheadAlert(
            fix = movingFix,
            routeAlerts = emptyList(),
            dbHazards = listOf(stopHazard),
            userReports = emptyList(),
            settings = settings
        )
        assertNotNull(movingAlert)
        assertEquals(RoadAlertKind.STOP_SIGN, movingAlert!!.kind)
    }

    @Test
    fun g6_outAndBackRoute_neverJumpsToReturnLegEvenWithStopsAndNoisyHeading() {
        // 500 m due North (20 segments of 25 m), then U-turn and 500 m due South on identical centerline
        val pts = mutableListOf<LatLon>()
        for (i in 0..20) pts.add(offsetPoint(origin, 0.0, i * 25.0))
        for (i in 19 downTo 0) pts.add(offsetPoint(origin, 0.0, i * 25.0))
        val route = OfflineRoute(
            id = "route_out_and_back",
            summaryLabel = "Out-and-back",
            distanceMeters = 1000.0,
            durationSeconds = 100.0,
            shape = pts,
            maneuvers = listOf(
                RouteManeuver(0, ManeuverType.DEPART, "North", listOf("1st Ave"), 500.0, 50.0, 0, 20, pts[0].lat, pts[0].lon),
                RouteManeuver(1, ManeuverType.U_TURN_LEFT, "U-turn", listOf("1st Ave"), 500.0, 50.0, 20, 40, pts[20].lat, pts[20].lon),
                RouteManeuver(2, ManeuverType.ARRIVE, "Arrive", emptyList(), 0.0, 0.0, 40, 40, pts[40].lat, pts[40].lon)
            )
        )

        val tracker = com.example.navigation.RouteSnapTracker()
        val geoIndex = route.geoIndex
        var prevProgress = -1.0
        var trackerJumps = 0
        var legacyJumps = 0
        var legacyPrevProgress = -1.0

        // Drive outbound from 25 m to 450 m with occasional noisy 180-deg bearing flips & 1-fix GPS glitches
        for (step in 1..18) {
            val y = step * 25.0
            val noisyFlip = (step == 5 || step == 10 || step == 14)
            val singleSpike = (step == 8)
            val eastJitter = if (singleSpike) 42.0 else if (noisyFlip) 1.5 else 0.0
            val pt = offsetPoint(origin, eastJitter, y)
            val fix = GpsFix(
                lat = pt.lat,
                lon = pt.lon,
                bearing = if (noisyFlip) 180f else 0f,
                hasBearing = true,
                speedMps = if (noisyFlip) 1.2f else 12.0f,
                accuracyMeters = 6f,
                timestampMs = step * 2_000L
            )
            val snap = tracker.snap(route, fix, speedMps = 12.0f, nowMs = step * 2_000L)
            val prog = geoIndex.progressMeters(snap.segmentIndex, snap.point)
            if (prevProgress >= 0.0 && kotlin.math.abs(prog - prevProgress) > 60.0) {
                trackerJumps++
            }
            assertTrue("Must stay on outbound leg (progress=$prog at step=$step)", prog <= 505.0)
            prevProgress = prog

            // Legacy stateless snapToRoute comparison on same noisy flip at speed 4 m/s (or whole route)
            val legacyFix = fix.copy(speedMps = if (noisyFlip) 4.0f else 12.0f)
            val legacySnap = NavigationGeometryHelper.snapToRoute(legacyFix, pts)
            val legacyProg = geoIndex.progressMeters(legacySnap.segmentIndex, legacySnap.point)
            if (legacyPrevProgress >= 0.0 && kotlin.math.abs(legacyProg - legacyPrevProgress) > 60.0) {
                legacyJumps++
            }
            legacyPrevProgress = legacyProg
        }
        assertEquals("RouteSnapTracker must have 0 leg jumps on out-and-back route", 0, trackerJumps)
        assertTrue("Legacy stateless snapping jumps to return leg on noisy heading ($legacyJumps jumps)", legacyJumps > 0)
    }

    @Test
    fun g6_loopAroundBlock_advancesMonotonicallyWithoutCornerJump() {
        // 200 m square loop (total 800 m): North -> East -> South -> West back to origin
        val pts = mutableListOf<LatLon>()
        for (i in 0..10) pts.add(offsetPoint(origin, 0.0, i * 20.0)) // 0..200 m N
        for (i in 1..10) pts.add(offsetPoint(origin, i * 20.0, 200.0)) // 200..400 m E
        for (i in 1..10) pts.add(offsetPoint(origin, 200.0, 200.0 - i * 20.0)) // 400..600 m S
        for (i in 1..10) pts.add(offsetPoint(origin, 200.0 - i * 20.0, 0.0)) // 600..800 m W
        val route = OfflineRoute(
            id = "route_loop",
            summaryLabel = "Loop",
            distanceMeters = 800.0,
            durationSeconds = 80.0,
            shape = pts,
            maneuvers = listOf(
                RouteManeuver(0, ManeuverType.DEPART, "North", listOf("Loop Rd"), 200.0, 20.0, 0, 10, pts[0].lat, pts[0].lon),
                RouteManeuver(1, ManeuverType.RIGHT, "East", listOf("Loop Rd"), 200.0, 20.0, 10, 20, pts[10].lat, pts[10].lon),
                RouteManeuver(2, ManeuverType.RIGHT, "South", listOf("Loop Rd"), 200.0, 20.0, 20, 30, pts[20].lat, pts[20].lon),
                RouteManeuver(3, ManeuverType.RIGHT, "West", listOf("Loop Rd"), 200.0, 20.0, 30, 40, pts[30].lat, pts[30].lon),
                RouteManeuver(4, ManeuverType.ARRIVE, "Arrive", emptyList(), 0.0, 0.0, 40, 40, pts[40].lat, pts[40].lon)
            )
        )

        val tracker = com.example.navigation.RouteSnapTracker()
        val geoIndex = route.geoIndex
        var prevProg = 0.0
        // Traverse vertices 1..39 (20 m to 780 m); near vertex 1 (20 m) and vertex 39 (780 m) we are close to the closing corner
        for (idx in 1..39) {
            val pt = pts[idx]
            val bearing = GeoMath.initialBearingDegrees(pts[idx - 1], pt).toFloat()
            val fix = GpsFix(
                lat = pt.lat,
                lon = pt.lon,
                bearing = bearing,
                hasBearing = true,
                speedMps = if (idx == 1 || idx == 39) 1.0f else 10.0f, // slow near closing corner
                accuracyMeters = 8f,
                timestampMs = idx * 2_000L
            )
            val snap = tracker.snap(route, fix, speedMps = 10.0f, nowMs = idx * 2_000L)
            val prog = geoIndex.progressMeters(snap.segmentIndex, snap.point)
            assertTrue("Loop progress must advance monotonically (prev=$prevProg, now=$prog at idx=$idx)", prog >= prevProg - 1.0)
            assertTrue("Loop progress must not jump > 45 m per 20 m step (prev=$prevProg, now=$prog)", prog - prevProg <= 45.0)
            prevProg = prog
        }
        assertTrue("Should finish near end of loop ($prevProg m)", prevProg >= 760.0)
    }

    @Test
    fun g6_downtown25mJitter_zeroFalseReroutes_andAccuracyOver50mIgnored() {
        val route = buildLShapedRoute()
        val detector = com.example.navigation.MissedExitDetector()
        val prevState = com.example.navigation.ActiveNavigationState(
            isNavigating = true,
            route = route,
            currentManeuverIndex = 1
        )

        // 8 fixes with 25 m GPS accuracy and 25 m lateral jitter across the maneuver -> 0 false reroutes
        for (i in 1..8) {
            val lateral = if (i % 2 == 0) 25.0 else 28.0
            val snap = com.example.navigation.NavigationSessionController.SnapProjection(
                point = offsetPoint(origin, 0.0, 260.0 + i * 10.0),
                segmentIndex = 0,
                distanceMeters = lateral,
                roadBearing = 0f
            )
            val fix = GpsFix(
                lat = offsetPoint(origin, lateral, 260.0 + i * 10.0).lat,
                lon = offsetPoint(origin, lateral, 260.0 + i * 10.0).lon,
                bearing = 0f, hasBearing = true, speedMps = 10f,
                accuracyMeters = 25f, timestampMs = 20_000L + i * 1_000L
            )
            val eval = detector.evaluate(
                route = route, previousState = prevState, fix = fix, snap = snap,
                upcomingManeuverIdx = 1, vehicleProgressMeters = 260.0 + i * 10.0,
                mode = TravelMode.DRIVE, nowMs = 20_000L + i * 1_000L
            )
            assertFalse("25 m downtown jitter must not trigger reroute (fix $i)", eval.shouldReroute)
        }

        // Fix with accuracy > 50 m (65 m) and huge 120 m offset -> completely ignored, never triggers reroute
        for (i in 1..4) {
            val badSnap = com.example.navigation.NavigationSessionController.SnapProjection(
                point = offsetPoint(origin, 0.0, 100.0),
                segmentIndex = 0,
                distanceMeters = 120.0,
                roadBearing = 0f
            )
            val badFix = GpsFix(
                lat = offsetPoint(origin, 120.0, 100.0).lat,
                lon = offsetPoint(origin, 120.0, 100.0).lon,
                bearing = 90f, hasBearing = true, speedMps = 15f,
                accuracyMeters = 65f, timestampMs = 40_000L + i * 1_000L
            )
            val eval = detector.evaluate(
                route = route, previousState = prevState, fix = badFix, snap = badSnap,
                upcomingManeuverIdx = 1, vehicleProgressMeters = 100.0,
                mode = TravelMode.DRIVE, nowMs = 40_000L + i * 1_000L
            )
            assertFalse("Fixes with accuracy > 50 m must never trigger reroute", eval.shouldReroute)
        }
    }

    @Test
    fun g6_missedHighwayExitAt3mAccuracy_triggersRerouteWithin3Fixes() {
        // Highway route northbound 300 m, then exit ramp angling NE (45 deg)
        val p0 = origin
        val p1 = offsetPoint(origin, 0.0, 300.0)
        val p2 = offsetPoint(origin, 200.0, 500.0)
        val route = OfflineRoute(
            id = "route_hw_exit",
            summaryLabel = "I-5 Exit",
            distanceMeters = 583.0,
            durationSeconds = 22.0,
            shape = listOf(p0, p1, p2),
            maneuvers = listOf(
                RouteManeuver(0, ManeuverType.DEPART, "I-5 North", listOf("I-5"), 300.0, 11.0, 0, 1, p0.lat, p0.lon, isHighwayRoad = true),
                RouteManeuver(1, ManeuverType.EXIT_RIGHT, "Take exit 194", listOf("OR-126"), 283.0, 11.0, 1, 2, p1.lat, p1.lon, isHighwayRoad = true, isHighwayExitOrSplit = true),
                RouteManeuver(2, ManeuverType.ARRIVE, "Arrive", emptyList(), 0.0, 0.0, 2, 2, p2.lat, p2.lon)
            )
        )
        val detector = com.example.navigation.MissedExitDetector()
        val prevState = com.example.navigation.ActiveNavigationState(
            isNavigating = true, route = route, currentManeuverIndex = 1
        )

        // Driver stays on I-5 straight past exit with crisp 3 m GPS accuracy; lateral distance grows 27 -> 34 -> 42 m
        val lateralOffsets = listOf(27.0, 34.0, 42.0)
        var reroutedAtFix = -1
        for ((idx, latOffset) in lateralOffsets.withIndex()) {
            val snap = com.example.navigation.NavigationSessionController.SnapProjection(
                point = offsetPoint(origin, 30.0 + idx * 15.0, 330.0 + idx * 15.0),
                segmentIndex = 1,
                distanceMeters = latOffset,
                roadBearing = 45f
            )
            val fix = GpsFix(
                lat = offsetPoint(origin, 0.0, 340.0 + idx * 25.0).lat,
                lon = offsetPoint(origin, 0.0, 340.0 + idx * 25.0).lon,
                bearing = 0f, hasBearing = true, speedMps = 28f,
                accuracyMeters = 3f, timestampMs = 20_000L + idx * 1_000L
            )
            val eval = detector.evaluate(
                route = route, previousState = prevState, fix = fix, snap = snap,
                upcomingManeuverIdx = 1, vehicleProgressMeters = 320.0 + idx * 20.0,
                mode = TravelMode.DRIVE, nowMs = 20_000L + idx * 1_000L
            )
            if (eval.shouldReroute) {
                reroutedAtFix = idx + 1
                break
            }
        }
        assertTrue("Missed highway exit at 3 m accuracy must reroute within 3 fixes (actual=$reroutedAtFix)", reroutedAtFix in 1..3)
    }
}

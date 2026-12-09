package com.example

import com.example.navigation.GeoMath
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteEtaEstimator
import com.example.navigation.RouteManeuver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Unit tests for G7 (pace-adjusted RouteGeoIndex ETA) and G8 (lane overlay miter/round joins).
 */
class EtaAndLaneJoinTest {

    private val origin = LatLon(44.0500, -123.0900)

    /**
     * Synthetic 72 km route:
     * - 60 km highway at 30 m/s (expected 2000 s), 60 segments of 1000 m
     * - 12 km city at 10 m/s (expected 1200 s), 12 segments of 1000 m
     * Total expected duration = 3200 s (53.33 min).
     */
    private fun buildHighwayThenCityRoute(): OfflineRoute {
        val pts = mutableListOf<LatLon>()
        val edgeSpeeds = mutableMapOf<Int, Double>()
        for (i in 0..72) {
            pts.add(GeoMath.destinationPoint(origin, 0.0, i * 1000.0))
        }
        for (s in 0 until 60) edgeSpeeds[s] = 30.0
        for (s in 60 until 72) edgeSpeeds[s] = 10.0

        val hwStart = pts[0]
        val cityStart = pts[60]
        val endPt = pts[72]
        return OfflineRoute(
            id = "route_hw_then_city",
            summaryLabel = "I-5 then City",
            distanceMeters = 72_000.0,
            durationSeconds = 3_200.0,
            shape = pts,
            maneuvers = listOf(
                RouteManeuver(0, ManeuverType.DEPART, "I-5 North", listOf("I-5"), 60_000.0, 2_000.0, 0, 60, hwStart.lat, hwStart.lon, isHighwayRoad = true),
                RouteManeuver(1, ManeuverType.EXIT_RIGHT, "Exit to Main St", listOf("Main St"), 12_000.0, 1_200.0, 60, 72, cityStart.lat, cityStart.lon),
                RouteManeuver(2, ManeuverType.ARRIVE, "Arrive", emptyList(), 0.0, 0.0, 72, 72, endPt.lat, endPt.lon)
            ),
            edgeSpeedMpsByShapeIndex = edgeSpeeds
        )
    }

    @Test
    fun g7_highwayThenCity_eliminatesUniformSpeedEtaError() {
        val route = buildHighwayThenCityRoute()
        val geoIndex = route.geoIndex
        val estimator = RouteEtaEstimator()

        // Drive the full 60 km highway at 30 m/s (10 s steps = 300 m/step)
        var tMs = 1_000L
        var midHwNewEta = 0.0
        var exitNewEta = 0.0
        var prevEta = Double.MAX_VALUE

        for (step in 0..200) {
            val prog = step * 300.0 // 0 .. 60_000 m
            val est = estimator.update(
                routeId = route.id,
                geoIndex = geoIndex,
                progressMeters = prog,
                upcomingTargetVertexIdx = 60,
                speedMps = 30.0f,
                eventTimeMs = tMs
            )
            // Monotonic decrease within 10 s noise
            if (step > 0) {
                assertTrue("ETA must decrease monotonically on steady drive (prev=$prevEta, now=${est.remainingTimeSeconds})", est.remainingTimeSeconds <= prevEta + 10.0)
            }
            prevEta = est.remainingTimeSeconds
            if (step == 100) midHwNewEta = est.remainingTimeSeconds // 30 km driven -> true remaining = 2200 s
            if (step == 200) exitNewEta = est.remainingTimeSeconds  // 60 km driven -> true remaining = 1200 s
            tMs += 10_000L
        }

        // Continue onto 12 km city at 10 m/s (10 s steps = 100 m/step)
        var midCityNewEta = 0.0
        for (step in 1..120) {
            val prog = 60_000.0 + step * 100.0
            val est = estimator.update(
                routeId = route.id,
                geoIndex = geoIndex,
                progressMeters = prog,
                upcomingTargetVertexIdx = 72,
                speedMps = 10.0f,
                eventTimeMs = tMs
            )
            assertTrue("ETA must decrease monotonically in city (prev=$prevEta, now=${est.remainingTimeSeconds})", est.remainingTimeSeconds <= prevEta + 10.0)
            prevEta = est.remainingTimeSeconds
            if (step == 60) midCityNewEta = est.remainingTimeSeconds // 6 km city left -> true remaining = 600 s
            tMs += 10_000L
        }

        // Verify new ETA matches exact remaining expected time (within 2 s)
        assertEquals(2200.0, midHwNewEta, 2.0)
        assertEquals(1200.0, exitNewEta, 2.0)
        assertEquals(600.0, midCityNewEta, 2.0)

        // Contrast against old uniform-speed 65/35 formula at highway exit (12 km city left, speed 30 m/s):
        // oldBaseline = 3200 * (12000/72000) = 533.3 s, live = 12000 / 30 = 400 s -> 486.7 s (error = -713.3 s!)
        val oldExitEta = (3200.0 * (12_000.0 / 72_000.0)) * 0.65 + (12_000.0 / 30.0) * 0.35
        val oldExitError = abs(1200.0 - oldExitEta)
        val newExitError = abs(1200.0 - exitNewEta)
        assertTrue("Old ETA error at highway exit was > 700 s ($oldExitError s)", oldExitError > 700.0)
        assertTrue("New ETA error at highway exit is < 2 s ($newExitError s)", newExitError < 2.0)

        // Minimum ETA clamp = 10 s near destination
        val nearEnd = estimator.update(route.id, geoIndex, 71_980.0, 72, 10f, tMs)
        assertEquals(10.0, nearEnd.remainingTimeSeconds, 0.01)
    }

    @Test
    fun g7_redLight60sDoesNotSpikeEta_andStopOver90sPausesPace() {
        val route = buildHighwayThenCityRoute()
        val geoIndex = route.geoIndex
        val estimator = RouteEtaEstimator()

        // Start in city at 60 km (1200 s remaining) driving at expected 10 m/s for 30 s
        var tMs = 1_000L
        var prog = 60_000.0
        for (i in 0..30) {
            estimator.update(route.id, geoIndex, prog, 72, 10f, tMs)
            prog += 10.0
            tMs += 1_000L
        }
        val etaBeforeRedLight = estimator.update(route.id, geoIndex, prog, 72, 10f, tMs).remainingTimeSeconds
        assertEquals(1169.0, etaBeforeRedLight, 3.0)

        // Sit at a 60 s red light (speed = 0 m/s, no progress)
        for (sec in 1..60) {
            tMs += 1_000L
            val stoppedEst = estimator.update(route.id, geoIndex, prog, 72, 0f, tMs)
            assertFalse("60 s stop must not yet trigger > 90 s pause", stoppedEst.isPacePausedForStop)
            assertEquals("ETA must remain steady during 60 s red light", etaBeforeRedLight, stoppedEst.remainingTimeSeconds, 1.0)
        }

        // Resume driving at 10 m/s for 10 s after red light
        var maxJumpAfterRedLight = 0.0
        for (sec in 1..10) {
            tMs += 1_000L
            prog += 10.0
            val est = estimator.update(route.id, geoIndex, prog, 72, 10f, tMs)
            maxJumpAfterRedLight = maxOf(maxJumpAfterRedLight, est.remainingTimeSeconds - etaBeforeRedLight)
        }
        assertTrue("60 s red light must not cause an artificial > 40 s ETA spike (jump=$maxJumpAfterRedLight s)", maxJumpAfterRedLight < 40.0)

        // Now test a 120 s stop (> 90 s): pace must pause and stay frozen after resuming
        val paceBeforeLongStop = estimator.currentPaceFactor
        var sawPaused = false
        for (sec in 1..120) {
            tMs += 1_000L
            val est = estimator.update(route.id, geoIndex, prog, 72, 0f, tMs)
            if (est.isPacePausedForStop) sawPaused = true
        }
        assertTrue("Stop > 90 s must enter paused state", sawPaused)
        assertEquals("Pace must remain unchanged during > 90 s stop", paceBeforeLongStop, estimator.currentPaceFactor, 1e-6)

        // Resume driving at expected 10 m/s: pace must NOT spike from the 120 s parked time
        tMs += 1_000L
        prog += 10.0
        val afterLongStop = estimator.update(route.id, geoIndex, prog, 72, 10f, tMs)
        assertFalse(afterLongStop.isPacePausedForStop)
        assertEquals("Resuming after > 90 s stop must not inflate pace", paceBeforeLongStop, afterLongStop.paceFactor, 0.02)
    }

    @Test
    fun g7_paceClampedTo06To16AndScalesTimeToNextManeuver() {
        val route = buildHighwayThenCityRoute()
        val geoIndex = route.geoIndex

        // Very slow traffic (10 m/s on 30 m/s highway -> raw ratio 3.0 -> clamped to 1.6)
        val slowEst = RouteEtaEstimator()
        var tMs = 1_000L
        var prog = 0.0
        for (i in 0..600) {
            slowEst.update(route.id, geoIndex, prog, 60, 10f, tMs)
            prog += 10.0
            tMs += 1_000L
        }
        val slowSnap = slowEst.update(route.id, geoIndex, prog, 60, 10f, tMs)
        assertTrue("Slow traffic pace should approach 1.6 and never exceed 1.6 (${slowSnap.paceFactor})", slowSnap.paceFactor in 1.45..1.6001)
        val expectedToNext = geoIndex.expectedTimeBetween(prog, geoIndex.vertexProgressMeters(60))
        assertEquals(expectedToNext * slowSnap.paceFactor, slowSnap.timeToNextManeuverSeconds, 0.5)

        // Very fast driver (60 m/s on 30 m/s highway -> raw ratio 0.5 -> clamped to 0.6)
        val fastEst = RouteEtaEstimator()
        tMs = 1_000L
        prog = 0.0
        for (i in 0..400) {
            fastEst.update(route.id, geoIndex, prog, 60, 60f, tMs)
            prog += 60.0
            tMs += 1_000L
        }
        val fastSnap = fastEst.update(route.id, geoIndex, prog, 60, 60f, tMs)
        assertTrue("Fast pace should approach 0.6 and never drop below 0.6 (${fastSnap.paceFactor})", fastSnap.paceFactor in 0.5999..0.70)
    }

    @Test
    fun g8_90DegreeBend_perpendicularLaneWidthWithin5PercentAcrossBend() {
        val laneWidth = 3.6
        val p0 = origin
        val p1 = GeoMath.fromLocalEastNorth(origin, 0.0, 100.0)
        val p2 = GeoMath.fromLocalEastNorth(origin, 100.0, 100.0)
        val centerLine = listOf(p0, p1, p2)

        val leftLane = com.example.map.LaneOverlayGeometryHelper.offsetPolylineMeters(centerLine, p1, -laneWidth / 2.0)
        val rightLane = com.example.map.LaneOverlayGeometryHelper.offsetPolylineMeters(centerLine, p1, +laneWidth / 2.0)

        assertEquals(3, leftLane.size)
        assertEquals(3, rightLane.size)

        // Check perpendicular distance from rightLane's incoming & outgoing segments to leftLane's incoming & outgoing segments
        val leftXY = leftLane.map { GeoMath.toLocalEastNorth(p1, it) }
        val rightXY = rightLane.map { GeoMath.toLocalEastNorth(p1, it) }

        // Incoming segment: left should be x = -1.8, right should be x = +1.8 -> perpendicular width = 3.6 m
        assertEquals(-1.8, leftXY[1].eastMeters, 0.02)
        assertEquals(+1.8, leftXY[1].northMeters, 0.02)
        assertEquals(+1.8, rightXY[1].eastMeters, 0.02)
        assertEquals(-1.8, rightXY[1].northMeters, 0.02)

        // Sample points along both incoming and outgoing legs of rightLane and check distance to leftLane polyline
        for (frac in listOf(0.0, 0.25, 0.5, 0.75, 0.95, 1.0)) {
            val sx = rightXY[0].eastMeters + frac * (rightXY[1].eastMeters - rightXY[0].eastMeters)
            val sy = rightXY[0].northMeters + frac * (rightXY[1].northMeters - rightXY[0].northMeters)
            val distToLeft = minDistPointToPolylineXY(sx, sy, leftXY)
            val pctError = abs(distToLeft - laneWidth) / laneWidth
            // On the incoming straight (frac <= 0.95), perpendicular width is exact 3.6 m (0% error);
            // at the inner corner vertex (frac == 1.0), distance to the closest point on the outer lane is exact 3.6 m!
            assertTrue(
                "Lane width at 90 deg bend incoming frac=$frac must stay within 5% of $laneWidth m (actual=$distToLeft m)",
                pctError <= 0.05
            )
        }
        for (frac in listOf(0.0, 0.25, 0.5, 0.75, 1.0)) {
            val sx = rightXY[1].eastMeters + frac * (rightXY[2].eastMeters - rightXY[1].eastMeters)
            val sy = rightXY[1].northMeters + frac * (rightXY[2].northMeters - rightXY[1].northMeters)
            val distToLeft = minDistPointToPolylineXY(sx, sy, leftXY)
            val pctError = abs(distToLeft - laneWidth) / laneWidth
            assertTrue(
                "Lane width at 90 deg bend outgoing frac=$frac must stay within 5% of $laneWidth m (actual=$distToLeft m)",
                pctError <= 0.05
            )
        }
        assertFalse("Adjacent lanes on 90 deg bend must never cross", polylinesIntersectXY(leftXY, rightXY))
    }

    @Test
    fun g8_150DegreeSharpBend_emitsRoundJoinAndNeverCrossesAdjacentLanes() {
        val p0 = origin
        val p1 = GeoMath.fromLocalEastNorth(origin, 0.0, 100.0)
        // 150 deg right hairpin turn: outgoing heading 150 deg (sin=0.5, cos=-0.866025) for 100 m
        val p2 = GeoMath.fromLocalEastNorth(p1, 50.0, -86.60254)
        val centerLine = listOf(p0, p1, p2)

        val outerLane = com.example.map.LaneOverlayGeometryHelper.offsetPolylineMeters(centerLine, p1, -3.6)
        val midOuterLane = com.example.map.LaneOverlayGeometryHelper.offsetPolylineMeters(centerLine, p1, -1.8)
        val centerOffset = com.example.map.LaneOverlayGeometryHelper.offsetPolylineMeters(centerLine, p1, 0.0)
        val midInnerLane = com.example.map.LaneOverlayGeometryHelper.offsetPolylineMeters(centerLine, p1, +1.8)
        val innerLane = com.example.map.LaneOverlayGeometryHelper.offsetPolylineMeters(centerLine, p1, +3.6)

        // Outer offsets on >120 deg bend must emit 3-5 round-join points (total size = 2 endpoints + 5 arc pts = 7)
        val outerArcPoints = outerLane.size - 2
        assertTrue("Outer 150 deg bend must emit 3..5 round join points (actual=$outerArcPoints)", outerArcPoints in 3..5)
        val midOuterArcPoints = midOuterLane.size - 2
        assertTrue("Mid-outer 150 deg bend must emit 3..5 round join points (actual=$midOuterArcPoints)", midOuterArcPoints in 3..5)

        val allXY = listOf(outerLane, midOuterLane, centerOffset, midInnerLane, innerLane).map { poly ->
            poly.map { GeoMath.toLocalEastNorth(p1, it) }
        }
        for (i in 0 until allXY.lastIndex) {
            assertFalse(
                "Adjacent lanes $i and ${i + 1} must never cross on 150 deg hairpin bend",
                polylinesIntersectXY(allXY[i], allXY[i + 1])
            )
        }
    }

    private fun minDistPointToPolylineXY(
        px: Double,
        py: Double,
        poly: List<GeoMath.LocalEastNorth>
    ): Double {
        var best = Double.MAX_VALUE
        for (i in 0 until poly.lastIndex) {
            val a = poly[i]
            val b = poly[i + 1]
            val abx = b.eastMeters - a.eastMeters
            val aby = b.northMeters - a.northMeters
            val lenSq = abx * abx + aby * aby
            val t = if (lenSq > 1e-9) {
                (((px - a.eastMeters) * abx + (py - a.northMeters) * aby) / lenSq).coerceIn(0.0, 1.0)
            } else 0.0
            val cx = a.eastMeters + t * abx
            val cy = a.northMeters + t * aby
            val d = kotlin.math.hypot(px - cx, py - cy)
            if (d < best) best = d
        }
        return best
    }

    private fun polylinesIntersectXY(
        a: List<GeoMath.LocalEastNorth>,
        b: List<GeoMath.LocalEastNorth>
    ): Boolean {
        for (i in 0 until a.lastIndex) {
            for (j in 0 until b.lastIndex) {
                if (segmentsIntersect(a[i], a[i + 1], b[j], b[j + 1])) return true
            }
        }
        return false
    }

    private fun segmentsIntersect(
        p1: GeoMath.LocalEastNorth,
        p2: GeoMath.LocalEastNorth,
        q1: GeoMath.LocalEastNorth,
        q2: GeoMath.LocalEastNorth
    ): Boolean {
        fun orient(a: GeoMath.LocalEastNorth, b: GeoMath.LocalEastNorth, c: GeoMath.LocalEastNorth): Double =
            (b.eastMeters - a.eastMeters) * (c.northMeters - a.northMeters) -
                (b.northMeters - a.northMeters) * (c.eastMeters - a.eastMeters)
        val o1 = orient(p1, p2, q1)
        val o2 = orient(p1, p2, q2)
        val o3 = orient(q1, q2, p1)
        val o4 = orient(q1, q2, p2)
        return (o1 * o2 < -1e-9) && (o3 * o4 < -1e-9)
    }
}

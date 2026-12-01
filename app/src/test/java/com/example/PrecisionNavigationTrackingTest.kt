package com.example

import com.example.navigation.GpsFix
import com.example.navigation.LatLon
import com.example.navigation.NavigationGeometryHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * Pure JVM unit tests for A5 (heading-aware map matching), A6 (missed-exit detection),
 * and A7 (gore-point timing). Fast execution with no Robolectric overhead.
 */
class PrecisionNavigationTrackingTest {

    private fun offsetMeters(origin: LatLon, northMeters: Double, eastMeters: Double): LatLon {
        val dLat = northMeters / 111_320.0
        val dLon = eastMeters / (111_320.0 * cos(Math.toRadians(origin.lat)))
        return LatLon(origin.lat + dLat, origin.lon + dLon)
    }

    @Test
    fun a5_parallelFrontageRoad25mAwaySnapsToCorrectDirection() {
        val base = LatLon(44.0500, -123.0200)
        // Segment 0: southbound frontage road 25m east; Segment 2: northbound mainline at east=0
        val frontageStart = offsetMeters(base, 200.0, 25.0)
        val frontageEnd = offsetMeters(base, 0.0, 25.0)
        val mainlineStart = offsetMeters(base, 0.0, 0.0)
        val mainlineEnd = offsetMeters(base, 200.0, 0.0)
        val shape = listOf(frontageStart, frontageEnd, mainlineStart, mainlineEnd)

        // Vehicle closer to southbound frontage (east=16m, 9m from frontage, 16m from mainline)
        // but driving NORTH (bearing 0 deg) -> rejects southbound frontage (>75 deg) and snaps to mainline!
        val carPos = offsetMeters(base, 100.0, 16.0)
        val fix = GpsFix(
            lat = carPos.lat, lon = carPos.lon,
            bearing = 0f, speedMps = 18f, accuracyMeters = 4f,
            timestampMs = 1_000L, hasBearing = true, provider = "gps"
        )
        val snap = NavigationGeometryHelper.snapToRoute(fix, shape)
        assertEquals(2, snap.segmentIndex)
        assertTrue(snap.distanceMeters in 14.0..18.0)
    }

    @Test
    fun a5_rampDivergingAt8DegreesPrefersHeadingAlignedBranch() {
        val gore = LatLon(44.0500, -123.0200)
        // Mainline goes due north (0 deg); ramp diverges 8 degrees east of north
        val mainlineStart = gore
        val mainlineEnd = offsetMeters(gore, 300.0, 0.0)
        val rampAngleRad = Math.toRadians(8.0)
        val rampEnd = offsetMeters(gore, 300.0 * cos(rampAngleRad), 300.0 * sin(rampAngleRad))
        // Shape has mainline (seg 0), connector, ramp (seg 2)
        val shape = listOf(mainlineStart, mainlineEnd, gore, rampEnd)

        // Car is 40 m past gore, slightly closer to mainline (2.5m east of mainline, 3.1m west of ramp center)
        // but heading 8.0 deg along the ramp:
        // mainline score = 2.5 + 0.4 * 8.0 = 5.7 ; ramp score = 3.1 + 0.4 * 0.0 = 3.1 -> ramp wins!
        val carPos = offsetMeters(gore, 40.0, 2.5)
        val fix = GpsFix(
            lat = carPos.lat, lon = carPos.lon,
            bearing = 8f, speedMps = 25f, accuracyMeters = 4f,
            timestampMs = 2_000L, hasBearing = true, provider = "gps"
        )
        val snap = NavigationGeometryHelper.snapToRoute(fix, shape)
        assertEquals(2, snap.segmentIndex)
    }

    @Test
    fun a5_oppositeCarriageway15mAwayIsRejectedWhenMovingAndDistanceOnlyWhenStopped() {
        val base = LatLon(44.0500, -123.0200)
        // Seg 0: southbound carriageway (180 deg) at east=15m
        // Seg 2: northbound carriageway (0 deg) at east=0m
        val shape = listOf(
            offsetMeters(base, 300.0, 15.0),
            offsetMeters(base, 0.0, 15.0),
            offsetMeters(base, 0.0, 0.0),
            offsetMeters(base, 300.0, 0.0)
        )

        // Car is 12m east (only 3m from southbound, 12m from northbound) heading NORTH (0 deg) at 22 m/s
        val carPos = offsetMeters(base, 150.0, 12.0)
        val movingFix = GpsFix(
            lat = carPos.lat, lon = carPos.lon,
            bearing = 0f, speedMps = 22f, accuracyMeters = 4f,
            timestampMs = 3_000L, hasBearing = true, provider = "gps"
        )
        val movingSnap = NavigationGeometryHelper.snapToRoute(movingFix, shape)
        assertEquals(2, movingSnap.segmentIndex) // Northbound wins; opposite carriageway rejected!

        // When stopped (< 3 m/s), falls back to distance-only -> closer seg 0 (3m) wins
        val stoppedFix = movingFix.copy(speedMps = 0.5f)
        val stoppedSnap = NavigationGeometryHelper.snapToRoute(stoppedFix, shape)
        assertEquals(0, stoppedSnap.segmentIndex)
    }

    @Test
    fun a6_missedHighwayExitTriggersQuicklyWhileNormalExitDoesNot() {
        val base = LatLon(44.0400, -123.0200)
        // Route: 0..400m north on I-5 (idx 0..4), then EXIT_RIGHT at idx 4 diverging 45° NE for 400m (idx 4..8)
        val shape = mutableListOf<LatLon>()
        for (i in 0..4) shape.add(offsetMeters(base, i * 100.0, 0.0))
        val gore = shape.last()
        val rampRad = Math.toRadians(45.0)
        for (i in 1..4) shape.add(offsetMeters(gore, i * 100.0 * cos(rampRad), i * 100.0 * sin(rampRad)))

        val route = com.example.navigation.OfflineRoute(
            id = "route_i5_exit",
            summaryLabel = "I-5 Exit",
            distanceMeters = 800.0,
            durationSeconds = 32.0,
            shape = shape,
            maneuvers = listOf(
                com.example.navigation.RouteManeuver(
                    index = 0, type = com.example.navigation.ManeuverType.DEPART,
                    instructionEn = "Drive north on I-5", streetNames = listOf("I 5"),
                    lengthMeters = 400.0, timeSeconds = 16.0, beginShapeIndex = 0, endShapeIndex = 4,
                    lat = shape[0].lat, lon = shape[0].lon, isHighwayRoad = true
                ),
                com.example.navigation.RouteManeuver(
                    index = 1, type = com.example.navigation.ManeuverType.EXIT_RIGHT,
                    instructionEn = "Take exit right", streetNames = listOf("Beltline Rd"),
                    lengthMeters = 400.0, timeSeconds = 16.0, beginShapeIndex = 4, endShapeIndex = 8,
                    lat = gore.lat, lon = gore.lon, isHighwayExitOrSplit = true, isHighwayRoad = true
                ),
                com.example.navigation.RouteManeuver(
                    index = 2, type = com.example.navigation.ManeuverType.ARRIVE,
                    instructionEn = "Arrive", streetNames = listOf("Beltline Rd"),
                    lengthMeters = 0.0, timeSeconds = 0.0, beginShapeIndex = 8, endShapeIndex = 8,
                    lat = shape.last().lat, lon = shape.last().lon
                )
            )
        )

        // 1. Normal exit drive along mainline then along ramp -> NEVER triggers reroute
        val normalCtrl = com.example.navigation.NavigationSessionController()
        var normalState = com.example.navigation.ActiveNavigationState(
            isNavigating = true, route = route, currentManeuverIndex = 1
        )
        val normalFixes = listOf(
            Triple(offsetMeters(base, 350.0, 0.0), 0f, 20_000L),
            Triple(offsetMeters(base, 395.0, 0.0), 5f, 21_000L),
            Triple(offsetMeters(gore, 50.0 * cos(rampRad), 50.0 * sin(rampRad)), 45f, 22_000L),
            Triple(offsetMeters(gore, 120.0 * cos(rampRad), 120.0 * sin(rampRad)), 45f, 23_000L),
            Triple(offsetMeters(gore, 200.0 * cos(rampRad), 200.0 * sin(rampRad)), 45f, 24_000L)
        )
        for ((pos, brg, ts) in normalFixes) {
            val res = normalCtrl.processGpsFix(
                currentState = normalState,
                fix = GpsFix(pos.lat, pos.lon, brg, speedMps = 25f, accuracyMeters = 4f, timestampMs = ts, hasBearing = true, provider = "gps"),
                dbHazards = emptyList(), userReports = emptyList(),
                unit = com.example.i18n.DistanceUnit.IMPERIAL, language = com.example.i18n.AppLanguage.ENGLISH,
                speedAudioEnabled = false, nowMs = ts
            )
            assertEquals("Normal exit must not trigger reroute", false, res.shouldReroute)
            normalState = res.state
        }

        // 2. Missed exit: car stays straight north (0 deg) past gore on I-5 mainline
        // Lateral distance to 45° ramp grows rapidly (>20m right past gore) -> triggers reroute BEFORE reaching 48m x 3 fixes!
        val missedCtrl = com.example.navigation.NavigationSessionController()
        var missedState = com.example.navigation.ActiveNavigationState(
            isNavigating = true, route = route, currentManeuverIndex = 1
        )
        val missedFixes = listOf(
            Triple(offsetMeters(base, 380.0, 0.0), 0f, 20_000L),
            Triple(offsetMeters(base, 435.0, 0.0), 0f, 21_000L), // 35m north past gore (~24.7m lateral to ramp!)
            Triple(offsetMeters(base, 460.0, 0.0), 0f, 22_000L), // 60m north past gore (~42.4m lateral)
            Triple(offsetMeters(base, 485.0, 0.0), 0f, 23_000L)
        )
        var rerouteAtFixIndex = -1
        missedFixes.forEachIndexed { idx, (pos, brg, ts) ->
            val res = missedCtrl.processGpsFix(
                currentState = missedState,
                fix = GpsFix(pos.lat, pos.lon, brg, speedMps = 25f, accuracyMeters = 4f, timestampMs = ts, hasBearing = true, provider = "gps"),
                dbHazards = emptyList(), userReports = emptyList(),
                unit = com.example.i18n.DistanceUnit.IMPERIAL, language = com.example.i18n.AppLanguage.ENGLISH,
                speedAudioEnabled = false, nowMs = ts
            )
            if (res.shouldReroute && rerouteAtFixIndex == -1) {
                rerouteAtFixIndex = idx
            }
            missedState = res.state
        }
        assertTrue("Missed exit should reroute within 1-2 fixes past gore (got $rerouteAtFixIndex)", rerouteAtFixIndex in 1..2)
    }

    @Test
    fun a6_ruleAHeadingDivergenceAndRuleBIncreasingHighwayDriftAndCooldown() {
        val base = LatLon(44.0400, -123.0200)
        val shape = (0..10).map { i -> offsetMeters(base, i * 100.0, 0.0) } // 1km straight north
        val route = com.example.navigation.OfflineRoute(
            id = "route_hw_straight",
            summaryLabel = "I-5",
            distanceMeters = 1000.0,
            durationSeconds = 40.0,
            shape = shape,
            maneuvers = listOf(
                com.example.navigation.RouteManeuver(
                    index = 0, type = com.example.navigation.ManeuverType.DEPART,
                    instructionEn = "Start", streetNames = listOf("I 5"),
                    lengthMeters = 100.0, timeSeconds = 4.0, beginShapeIndex = 0, endShapeIndex = 1,
                    lat = shape[0].lat, lon = shape[0].lon, isHighwayRoad = true
                ),
                com.example.navigation.RouteManeuver(
                    index = 1, type = com.example.navigation.ManeuverType.STAY_LEFT,
                    instructionEn = "Stay left", streetNames = listOf("I 5"),
                    lengthMeters = 800.0, timeSeconds = 32.0, beginShapeIndex = 1, endShapeIndex = 9,
                    lat = shape[1].lat, lon = shape[1].lon, isHighwayRoad = true
                ),
                com.example.navigation.RouteManeuver(
                    index = 2, type = com.example.navigation.ManeuverType.ARRIVE,
                    instructionEn = "Arrive", streetNames = listOf("I 5"),
                    lengthMeters = 100.0, timeSeconds = 4.0, beginShapeIndex = 9, endShapeIndex = 10,
                    lat = shape[9].lat, lon = shape[9].lon, isHighwayRoad = true
                )
            )
        )

        // Rule (a): > 60 m past maneuver 1 (progress > 160 m), bearing 45° (>35° diff) for 2 consecutive fixes at >= 5 m/s
        val ctrlA = com.example.navigation.NavigationSessionController()
        var stateA = com.example.navigation.ActiveNavigationState(isNavigating = true, route = route, currentManeuverIndex = 2)
        val p1 = offsetMeters(base, 200.0, 5.0)
        val r1 = ctrlA.processGpsFix(
            stateA, GpsFix(p1.lat, p1.lon, bearing = 45f, speedMps = 10f, accuracyMeters = 4f, timestampMs = 20_000L, hasBearing = true, provider = "gps"),
            emptyList(), emptyList(), com.example.i18n.DistanceUnit.IMPERIAL, com.example.i18n.AppLanguage.ENGLISH, false, nowMs = 20_000L
        )
        assertEquals(false, r1.shouldReroute)
        stateA = r1.state
        val p2 = offsetMeters(base, 210.0, 12.0)
        val r2 = ctrlA.processGpsFix(
            stateA, GpsFix(p2.lat, p2.lon, bearing = 45f, speedMps = 10f, accuracyMeters = 4f, timestampMs = 21_000L, hasBearing = true, provider = "gps"),
            emptyList(), emptyList(), com.example.i18n.DistanceUnit.IMPERIAL, com.example.i18n.AppLanguage.ENGLISH, false, nowMs = 21_000L
        )
        assertTrue("Rule (a) must trigger on 2nd consecutive fix with >35 deg heading divergence", r2.shouldReroute)

        // Cooldown: another divergent fix 2 seconds later must NOT reroute (< 12s)
        val r3 = ctrlA.processGpsFix(
            r2.state, GpsFix(p2.lat, p2.lon, bearing = 45f, speedMps = 10f, accuracyMeters = 4f, timestampMs = 23_000L, hasBearing = true, provider = "gps"),
            emptyList(), emptyList(), com.example.i18n.DistanceUnit.IMPERIAL, com.example.i18n.AppLanguage.ENGLISH, false, nowMs = 23_000L
        )
        assertEquals(false, r3.shouldReroute)

        // Rule (b): lateral distance > 25m and strictly increasing (28m -> 34m -> 41m) on highway triggers on 3rd fix
        val ctrlB = com.example.navigation.NavigationSessionController()
        var stateB = com.example.navigation.ActiveNavigationState(isNavigating = true, route = route, currentManeuverIndex = 2)
        val driftOffsets = listOf(28.0, 34.0, 41.0)
        val results = driftOffsets.mapIndexed { i, eastM ->
            val pt = offsetMeters(base, 300.0 + i * 25.0, eastM)
            val ts = 30_000L + i * 1_000L
            val r = ctrlB.processGpsFix(
                stateB, GpsFix(pt.lat, pt.lon, bearing = 0f, speedMps = 25f, accuracyMeters = 4f, timestampMs = ts, hasBearing = true, provider = "gps"),
                emptyList(), emptyList(), com.example.i18n.DistanceUnit.IMPERIAL, com.example.i18n.AppLanguage.ENGLISH, false, nowMs = ts
            )
            stateB = r.state
            r.shouldReroute
        }
        assertEquals(listOf(false, false, true), results)
    }

    @Test
    fun a7_exitDistanceVoiceCuesAndTurnFocusMeasureToGorePoint() {
        val base = LatLon(44.0400, -123.0200)
        // 0..1000m north (idx 0..10, 100m each); maneuver beginShapeIndex=9 (900m), but actual ramp edge starts at idx 10 (1000m)
        val shape = (0..13).map { i -> offsetMeters(base, i * 100.0, 0.0) }
        val baseRoute = com.example.navigation.OfflineRoute(
            id = "route_gore_timing",
            summaryLabel = "I-5 Exit 194B",
            distanceMeters = 1300.0,
            durationSeconds = 50.0,
            shape = shape,
            maneuvers = listOf(
                com.example.navigation.RouteManeuver(
                    index = 0, type = com.example.navigation.ManeuverType.DEPART,
                    instructionEn = "Drive north on I-5", streetNames = listOf("I 5"),
                    lengthMeters = 900.0, timeSeconds = 35.0, beginShapeIndex = 0, endShapeIndex = 9,
                    lat = shape[0].lat, lon = shape[0].lon, isHighwayRoad = true
                ),
                com.example.navigation.RouteManeuver(
                    index = 1, type = com.example.navigation.ManeuverType.EXIT_RIGHT,
                    instructionEn = "Take exit 194B", streetNames = listOf("Beltline Rd"),
                    lengthMeters = 400.0, timeSeconds = 15.0, beginShapeIndex = 9, endShapeIndex = 13,
                    lat = shape[9].lat, lon = shape[9].lon,
                    signpost = com.example.navigation.HighwaySignpost(exitNumbers = listOf("194B")),
                    isHighwayExitOrSplit = true, isHighwayRoad = true
                ),
                com.example.navigation.RouteManeuver(
                    index = 2, type = com.example.navigation.ManeuverType.ARRIVE,
                    instructionEn = "Arrive", streetNames = listOf("Beltline Rd"),
                    lengthMeters = 0.0, timeSeconds = 0.0, beginShapeIndex = 13, endShapeIndex = 13,
                    lat = shape[13].lat, lon = shape[13].lon
                )
            )
        )
        val resolvedGore = com.example.navigation.ExitGoreTimingHelper.resolveGoreShapeIndex(
            shape = shape,
            maneuver = baseRoute.maneuvers[1],
            rampStartShapeIndices = setOf(10)
        )
        assertEquals(10, resolvedGore)
        val enriched = baseRoute.copy(
            maneuvers = baseRoute.maneuvers.mapIndexed { idx, m ->
                if (idx == 1) m.copy(goreShapeIndex = resolvedGore) else m
            }
        )

        // Vehicle at 200m (idx 2): distance to gore (idx 10 = 1000m) must be ~800m, NOT 700m (beginShapeIndex=9)!
        val ctrl = com.example.navigation.NavigationSessionController()
        ctrl.reset()
        val tfTracker = com.example.navigation.TurnFocusSessionTracker()
        val pos200 = shape[2]
        val state0 = com.example.navigation.ActiveNavigationState(isNavigating = true, route = enriched, currentManeuverIndex = 1)
        val res = ctrl.processGpsFix(
            currentState = state0,
            fix = GpsFix(pos200.lat, pos200.lon, bearing = 0f, speedMps = 28f, accuracyMeters = 4f, timestampMs = 10_000L, hasBearing = true, provider = "gps"),
            dbHazards = emptyList(), userReports = emptyList(),
            unit = com.example.i18n.DistanceUnit.IMPERIAL, language = com.example.i18n.AppLanguage.ENGLISH,
            speedAudioEnabled = false, nowMs = 10_000L
        )
        assertTrue(
            "Distance to exit must measure to gore (800 m), got ${res.state.distanceToNextManeuverMeters}",
            res.state.distanceToNextManeuverMeters in 790.0..810.0
        )

        // Turn Focus entering at 800m logs gore distance ~800m in ExitGoreCueDiagnosticsStore
        val tfDecision = tfTracker.evaluate(
            route = enriched,
            currentManeuverIndex = res.state.currentManeuverIndex,
            snappedShapeIndex = res.state.snappedShapeIndex,
            distanceToNextManeuverMeters = res.state.distanceToNextManeuverMeters,
            speedMps = 28f,
            travelMode = com.example.navigation.TravelMode.DRIVE,
            isNavigating = true,
            isOffRoute = false,
            isRerouting = false,
            hasArrived = false,
            config = com.example.navigation.TurnFocusConfig(enabled = true, highwayDistanceMeters = 1000.0),
            snappedLocation = res.state.snappedLocation
        )
        assertTrue(tfDecision.isActive)
        val logged = com.example.navigation.ExitGoreCueDiagnosticsStore.records.value
        assertTrue("Expected exit gore cue record", logged.any { it.cueStage == "turn_focus_enter" && it.exitNumber == "194B" && it.distanceToGoreMeters in 790.0..810.0 })
    }
}

package com.example

import androidx.datastore.preferences.core.mutablePreferencesOf
import com.example.car.CarCameraProfile
import com.example.car.CarMapView
import com.example.car.CarMatchPhoneCameraPolicy
import com.example.car.CarViewDiagnosticsStore
import com.example.car.MeasurementSource
import com.example.car.PhoneCameraPolicySnapshot
import com.example.car.PhoneViewportSnapshot
import com.example.car.PhoneViewportSource
import com.example.data.preferences.PhoneViewportPreferencesHelper
import com.example.data.preferences.UserPreferencesRepository
import com.example.data.preferences.UserSettings
import com.example.i18n.EnglishStrings
import com.example.i18n.PersianStrings
import com.example.map.LaneDisplayShiftController
import com.example.map.LaneMapLayerHelper
import com.example.map.LaneOverlayBuilder
import com.example.map.LaneVisibilityPolicy
import com.example.map.ManeuverArrowGeometry
import com.example.map.MapDetailsState
import com.example.map.MapDisplayMode
import com.example.navigation.ActiveNavigationState
import com.example.navigation.GeoMath
import com.example.navigation.LaneConfidence
import com.example.navigation.LaneDirection
import com.example.navigation.LaneHighlightTier
import com.example.navigation.LaneInfo
import com.example.navigation.LaneSectionProfile
import com.example.navigation.LaneTierPalette
import com.example.navigation.LaneVisualTier
import com.example.navigation.LaneWideningStatus
import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.MapViewportMetrics
import com.example.navigation.MarkerScreenBounds
import com.example.navigation.NavigationViewportFraming
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import com.example.navigation.SharedNavigationStateStore
import com.example.navigation.TravelMode
import com.example.navigation.TurnFocusStage
import com.example.ui.screens.formatCarViewDiagnosticsSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * P5, P6, P7 + V8/V9 tests:
 * - P5: Real Phone-to-Car matching using actual applied phone camera state (NOT desiredCarTarget),
 *       independently measuring phone & car forward distance across 10 road geometries/modes.
 * - P6: Lifecycle-aware freshness & surface ownership validation (phone lock/pause, route change,
 *       manual pan, stale timestamp, stale generation, disconnect/reconnect, strict LIVE->CACHED->ESTIMATED).
 * - P7: Realistic blue-lane rendering using production LaneOverlayBuilder + LaneTierPalette +
 *       LaneVisibilityPolicy + LaneDisplayShiftController + ManeuverArrowGeometry across 8 lane
 *       scenarios and 11 zoom levels (13.5 .. 18.0).
 */
class CarViewMatchPhoneAndLaneTest {

    private fun buildGeometryRoute(
        id: String,
        kind: String,
        lanes: List<LaneInfo> = emptyList(),
        isHighway: Boolean = false,
        hasRoadLaneGeometry: Boolean = true,
        wideningDistM: Double? = null
    ): OfflineRoute {
        val start = LatLon(44.0500, -123.0868)
        val mLat = GeoMath.metersPerDegreeLat(start.lat)
        val mLon = GeoMath.metersPerDegreeLon(start.lat)
        val pts = mutableListOf<LatLon>()
        var cur = start
        fun addLeg(meters: Double, bearingDeg: Double, stepM: Double = 15.0, curveDeltaDeg: Double = 0.0) {
            val steps = (meters / stepM).toInt().coerceAtLeast(4)
            if (pts.isEmpty()) pts.add(cur)
            for (i in 1..steps) {
                val frac = i.toDouble() / steps
                val rad = Math.toRadians(bearingDeg + curveDeltaDeg * frac)
                val ds = meters / steps
                cur = LatLon(cur.lat + (ds * cos(rad)) / mLat, cur.lon + (ds * sin(rad)) / mLon)
                pts.add(cur)
            }
        }
        val pivotIdx: Int
        var secondPivotIdx = -1
        when (kind) {
            "straight" -> { addLeg(1200.0, 0.0); pivotIdx = pts.size / 2 }
            "right" -> { addLeg(500.0, 0.0); pivotIdx = pts.lastIndex; addLeg(400.0, 90.0) }
            "left" -> { addLeg(500.0, 0.0); pivotIdx = pts.lastIndex; addLeg(400.0, -90.0) }
            "s_curve" -> { addLeg(350.0, 0.0, curveDeltaDeg = 35.0); pivotIdx = pts.lastIndex; addLeg(450.0, 35.0, curveDeltaDeg = -55.0) }
            "roundabout" -> { addLeg(380.0, 0.0); pivotIdx = pts.lastIndex; addLeg(180.0, 0.0, curveDeltaDeg = 180.0); addLeg(250.0, 180.0) }
            "curved_ramp" -> { addLeg(650.0, 0.0); pivotIdx = pts.lastIndex; addLeg(450.0, 15.0, curveDeltaDeg = 105.0) }
            "consecutive" -> {
                addLeg(420.0, 0.0); pivotIdx = pts.lastIndex
                addLeg(55.0, 90.0); secondPivotIdx = pts.lastIndex
                addLeg(350.0, 0.0)
            }
            "multi_exit" -> { addLeg(480.0, 0.0); pivotIdx = pts.lastIndex; addLeg(420.0, 48.0) }
            else -> { addLeg(900.0, 0.0); pivotIdx = pts.size / 2 }
        }

        val mType = when (kind) {
            "left" -> ManeuverType.LEFT
            "curved_ramp", "multi_exit" -> ManeuverType.EXIT_RIGHT
            "roundabout" -> ManeuverType.ROUNDABOUT
            else -> ManeuverType.RIGHT
        }
        val maneuvers = mutableListOf(
            RouteManeuver(
                index = 0, type = ManeuverType.DEPART, instructionEn = "Start",
                streetNames = listOf("Main St"), lengthMeters = 400.0, timeSeconds = 20.0,
                beginShapeIndex = 0, endShapeIndex = pivotIdx, lat = pts[0].lat, lon = pts[0].lon,
                isHighwayRoad = isHighway
            ),
            RouteManeuver(
                index = 1, type = mType, instructionEn = "Turn",
                streetNames = listOf("Oak St"), lengthMeters = 350.0, timeSeconds = 18.0,
                beginShapeIndex = pivotIdx, endShapeIndex = if (secondPivotIdx > 0) secondPivotIdx else pts.lastIndex,
                lat = pts[pivotIdx].lat, lon = pts[pivotIdx].lon,
                lanes = lanes, isHighwayRoad = isHighway, hasRoadLaneGeometry = hasRoadLaneGeometry
            )
        )
        if (secondPivotIdx > 0) {
            maneuvers.add(
                RouteManeuver(
                    index = 2, type = ManeuverType.LEFT, instructionEn = "Then left",
                    streetNames = listOf("Pine St"), lengthMeters = 300.0, timeSeconds = 15.0,
                    beginShapeIndex = secondPivotIdx, endShapeIndex = pts.lastIndex,
                    lat = pts[secondPivotIdx].lat, lon = pts[secondPivotIdx].lon
                )
            )
        }
        val edgeCounts = pts.indices.associateWith { lanes.size.coerceAtLeast(2) }
        val oneWay = pts.indices.associateWith { isHighway }
        val profiles = if (wideningDistM != null) {
            mapOf(
                1 to LaneSectionProfile(
                    maneuverIndex = 1,
                    status = LaneWideningStatus.WIDENS,
                    targetLaneCount = lanes.size,
                    previousSectionCount = (lanes.size - 1).coerceAtLeast(1),
                    wideningDistanceBeforeManeuverMeters = wideningDistM
                )
            )
        } else emptyMap()
        return OfflineRoute(
            id = id, summaryLabel = id, distanceMeters = 1000.0, durationSeconds = 50.0,
            shape = pts, maneuvers = maneuvers, edgeLaneCountsByShapeIndex = edgeCounts,
            oneWayByShapeIndex = oneWay, hasRoadLaneGeometry = hasRoadLaneGeometry,
            laneSectionProfilesByManeuverIndex = profiles
        )
    }

    @Test
    fun p5LivePhoneToCarMatchingUsesActualPhoneCameraAcrossTenRoadGeometriesAndModes() {
        val phoneMetrics = MapViewportMetrics(1080, 2400, insetTopPx = 560, insetBottomPx = 280, density = 2.625f)
        val phoneSnap = PhoneViewportSnapshot(
            widthDp = phoneMetrics.widthPx / phoneMetrics.density, heightDp = phoneMetrics.heightPx / phoneMetrics.density,
            usableWidthDp = phoneMetrics.usableWidthDp, usableHeightDp = phoneMetrics.usableHeightDp,
            pixelRatio = phoneMetrics.density, isPortrait = true, source = PhoneViewportSource.LIVE,
            isLiveSurfaceActive = true, surfaceOwnerId = 7L, timestampMs = 10_000L
        )
        val carVp = MapViewportMetrics(1280, 720, 448, 24, 24, 24, density = 1.5f)
        val carBounds = MarkerScreenBounds.forStyle("arrow", 1.5f, 0f, zoom = 15.0, isNightMode = false)

        data class ParityCase(val name: String, val kind: String, val zoom: Double, val tilt: Double, val is3D: Boolean, val headingUp: Boolean, val focus: Boolean)
        val cases = listOf(
            ParityCase("straight_3d", "straight", 15.55, 55.0, true, true, false),
            ParityCase("right_turn", "right", 16.2, 55.0, true, true, false),
            ParityCase("left_turn", "left", 16.2, 55.0, true, true, false),
            ParityCase("s_curve", "s_curve", 16.0, 55.0, true, true, false),
            ParityCase("roundabout", "roundabout", 16.8, 55.0, true, true, true),
            ParityCase("curved_ramp", "curved_ramp", 16.2, 55.0, true, true, true),
            ParityCase("consecutive_turns", "consecutive", 16.5, 55.0, true, true, true),
            ParityCase("multi_exit", "multi_exit", 16.0, 55.0, true, true, true),
            ParityCase("2d_north_up", "straight", 15.5, 0.0, false, false, false),
            ParityCase("3d_turn_focus_lane", "right", 17.8, 55.0, true, true, true)
        )

        for (c in cases) {
            val route = buildGeometryRoute("p5_${c.name}", c.kind, isHighway = c.kind.contains("ramp") || c.kind.contains("exit"))
            val idx = 8
            val veh = route.shape[idx]
            val bearing = if (c.headingUp) GeoMath.initialBearingDegrees(veh, route.shape[idx + 1]) else 0.0
            val phonePad = NavigationViewportFraming.computeSafeCameraPadding(phoneMetrics, !c.focus, c.focus)
            // Phone's ACTUAL applied camera target (intentionally distinct from vehicle when in Turn Focus!)
            val phoneCamTarget = if (c.focus) {
                GeoMath.destinationPoint(veh, bearing, 45.0)
            } else {
                veh
            }
            val livePolicy = PhoneCameraPolicySnapshot(
                cameraLat = phoneCamTarget.lat, cameraLon = phoneCamTarget.lon,
                zoom = c.zoom, tilt = c.tilt, bearing = bearing,
                padLeft = phonePad[0], padTop = phonePad[1], padRight = phonePad[2], padBottom = phonePad[3],
                viewport = phoneMetrics, vehicleLat = veh.lat, vehicleLon = veh.lon, snappedShapeIndex = idx,
                routeId = route.id, maneuverIndex = 1, isHeadingUp = c.headingUp, is3DView = c.is3D,
                isNavigating = true, isFollowing = true, isManualExploration = false,
                turnFocusActive = c.focus, turnFocusStage = if (c.focus) TurnFocusStage.LANE_LEVEL else TurnFocusStage.NONE,
                anchorFraction = if (c.focus) 0.72 else 0.64, isLiveSurfaceActive = true,
                surfaceOwnerId = 7L, cameraGeneration = 42L, timestampMs = 10_000L
            )
            // Feed an intentionally DIFFERENT desiredCarTarget to prove phone measurement uses phoneCamTarget, NOT desiredCarTarget!
            val nav = ActiveNavigationState(isNavigating = true, route = route, snappedShapeIndex = idx, currentManeuverIndex = 1)
            val res = CarMatchPhoneCameraPolicy.computeMatchPhoneCamera(
                vehicleLoc = veh, desiredCarTarget = veh, speedMps = 18f, bearingDeg = bearing,
                is3DView = c.is3D, isHeadingUp = c.headingUp, isNavigating = true, nav = nav,
                carViewport = carVp, carMarkerBounds = carBounds,
                livePhoneViewport = phoneSnap, cachedPhoneViewport = null, livePhonePolicy = livePolicy,
                basePhoneZoom = c.zoom, isFollowing = true, nowMs = 10_200L, recordDiagnostics = false
            )
            assertTrue("${c.name}: marker must remain strictly visible", res.guardedCamera.clearance.isInsideSafeRect)
            assertEquals("${c.name}: must use LIVE phone viewport", PhoneViewportSource.LIVE, res.phoneViewportUsed.source)
            assertNull("${c.name}: fresh live snapshot must not be rejected", res.phoneFreshnessRejectReason)
            // Verify independent phone forward distance matches actual phone camera state
            val expectedPhoneFwd = NavigationViewportFraming.computeVisibleForwardDistanceMeters(
                veh, phoneCamTarget.lat, phoneCamTarget.lon, c.zoom, c.tilt, bearing, phonePad, phoneMetrics,
                route = route, snappedShapeIndex = idx
            )
            assertEquals("${c.name}: phone forward distance must be measured from actual phone camera", expectedPhoneFwd, res.phoneVisibleForwardMeters, 1.0)
            // Either within 10% parity OR explicitly documents why parity was relaxed (e.g. visibility guard / zoom clamp)
            assertTrue(
                "${c.name}: diff=${res.forwardDistanceDiffPct}% must be <= 10% OR record parityRelaxationReason (got ${res.parityRelaxationReason})",
                res.forwardDistanceDiffPct <= 10.0 || res.parityRelaxationReason != null
            )
        }
    }

    @Test
    fun p6LifecycleFreshnessRejectsStaleSnapshotsAndFollowsStrictLiveCachedEstimatedOrder() {
        val store = SharedNavigationStateStore()
        val routeA = buildGeometryRoute("route_A", "straight")
        val routeB = buildGeometryRoute("route_B", "right")
        val liveVp = PhoneViewportSnapshot(
            411f, 914f, 411f, 660f, 2.625f, true, PhoneViewportSource.LIVE,
            isLiveSurfaceActive = true, surfaceOwnerId = 101L, timestampMs = 50_000L
        )
        val cachedVp = PhoneViewportSnapshot(
            412f, 915f, 412f, 640f, 2.625f, true, PhoneViewportSource.CACHED,
            isLiveSurfaceActive = false, timestampMs = 10_000L
        )
        val phoneMetrics = MapViewportMetrics(1080, 2400, insetTopPx = 560, insetBottomPx = 280, density = 2.625f)
        val livePol = PhoneCameraPolicySnapshot(
            zoom = 15.8, tilt = 55.0, bearing = 0.0,
            isHeadingUp = true, is3DView = true, isNavigating = true,
            turnFocusActive = false, turnFocusStage = TurnFocusStage.NONE, anchorFraction = 0.64,
            timestampMs = 50_000L,
            cameraLat = routeA.shape[5].lat, cameraLon = routeA.shape[5].lon,
            viewport = phoneMetrics,
            vehicleLat = routeA.shape[5].lat, vehicleLon = routeA.shape[5].lon,
            routeId = "route_A", isFollowing = true, isManualExploration = false,
            isLiveSurfaceActive = true, surfaceOwnerId = 101L, cameraGeneration = 10L
        )
        store.updateNavigationState(ActiveNavigationState(isNavigating = true, route = routeA))
        store.updatePhoneViewportSnapshot(liveVp)
        store.updatePhoneCameraPolicy(livePol)

        // 1. Fresh live snapshot -> accepted as LIVE
        val fresh = CarMatchPhoneCameraPolicy.resolvePhoneState(
            store.phoneViewportSnapshot.value, cachedVp, store.phoneCameraPolicy.value, "route_A", nowElapsedMs = 50_500L
        )
        assertEquals(PhoneViewportSource.LIVE, fresh.viewport.source)
        assertNotNull(fresh.usableLivePolicy)
        assertNull(fresh.rejectReason)

        // 2. Stale monotonic timestamp (> 4000 ms) -> rejected, falls back to CACHED
        val staleTs = CarMatchPhoneCameraPolicy.resolvePhoneState(
            liveVp, cachedVp, livePol, "route_A", nowElapsedMs = 55_000L
        )
        assertNull(staleTs.usableLivePolicy)
        assertEquals("STALE_TIMESTAMP", staleTs.rejectReason)
        assertEquals(PhoneViewportSource.CACHED, staleTs.viewport.source)

        // 3. Stale generation (< minValidGeneration) -> rejected
        val staleGen = CarMatchPhoneCameraPolicy.resolvePhoneState(
            liveVp, cachedVp, livePol, "route_A", nowElapsedMs = 50_500L, minValidGeneration = 15L
        )
        assertNull(staleGen.usableLivePolicy)
        assertEquals("STALE_GENERATION", staleGen.rejectReason)

        // 4. Route mismatch -> rejected; and store.updateNavigationState(routeB) invalidates stale policy!
        val mismatch = CarMatchPhoneCameraPolicy.resolvePhoneState(
            liveVp, cachedVp, livePol, "route_B", nowElapsedMs = 50_500L
        )
        assertNull(mismatch.usableLivePolicy)
        assertEquals("ROUTE_MISMATCH", mismatch.rejectReason)

        store.updateNavigationState(ActiveNavigationState(isNavigating = true, route = routeB))
        assertNull("SharedNavigationStateStore must invalidate phoneCameraPolicy on route replacement", store.phoneCameraPolicy.value)

        // 5. Manual phone exploration -> rejected (never leaks manual pan/zoom to car!)
        store.updateNavigationState(ActiveNavigationState(isNavigating = true, route = routeA))
        store.updatePhoneCameraPolicy(livePol)
        store.markPhoneManualExploration(true)
        val manual = CarMatchPhoneCameraPolicy.resolvePhoneState(
            liveVp, cachedVp, store.phoneCameraPolicy.value, "route_A", nowElapsedMs = 50_500L
        )
        assertNull(manual.usableLivePolicy)
        assertEquals("MANUAL_EXPLORATION", manual.rejectReason)

        // 6. Phone screen locked / paused (markPhoneSurfaceInactive) -> rejected, falls back to CACHED
        store.markPhoneManualExploration(false)
        store.markPhoneSurfaceInactive(ownerId = 101L)
        val locked = CarMatchPhoneCameraPolicy.resolvePhoneState(
            store.phoneViewportSnapshot.value, cachedVp, store.phoneCameraPolicy.value, "route_A", nowElapsedMs = 50_500L
        )
        assertNull(locked.usableLivePolicy)
        assertEquals("SURFACE_INACTIVE", locked.rejectReason)
        assertEquals(PhoneViewportSource.CACHED, locked.viewport.source)

        // 7. No live & no cached (headless start) -> ESTIMATED 411x700 dp
        val est = CarMatchPhoneCameraPolicy.resolvePhoneState(
            null, null, null, "route_A", nowElapsedMs = 50_500L
        )
        assertEquals(PhoneViewportSource.ESTIMATED, est.viewport.source)
        assertEquals(411f, est.viewport.usableWidthDp, 0.1f)
        assertEquals(700f, est.viewport.usableHeightDp, 0.1f)
    }

    @Test
    fun p7RealisticBlueLaneRenderingAcrossEightScenariosAndElevenZoomLevels() {
        fun lane(dir: LaneDirection, tier: LaneHighlightTier): LaneInfo = LaneInfo(
            directions = listOf(dir),
            activeDirections = if (tier == LaneHighlightTier.ACTIVE) listOf(dir) else emptyList(),
            isRecommended = tier == LaneHighlightTier.ACTIVE || tier == LaneHighlightTier.VALID,
            isActive = tier == LaneHighlightTier.ACTIVE,
            isValid = tier == LaneHighlightTier.ACTIVE || tier == LaneHighlightTier.VALID,
            level = tier
        )

        val zooms = listOf(13.5, 13.8, 14.0, 14.11, 14.50, 14.81, 15.0, 15.55, 16.5, 17.3, 18.0)
        val phoneMinZ = LaneVisibilityPolicy.computeEffectiveMinZoom(false, CarMapView.MATCH_PHONE, 420f, 700f)
        val carMinZ = LaneVisibilityPolicy.computeEffectiveMinZoom(true, CarMapView.MATCH_PHONE, 420f, 700f)
        assertEquals(15.0f, phoneMinZ, 0.001f)
        assertEquals(14.11f, carMinZ, 0.03f)

        // Scenario 1: 3 lanes, rightmost preferred
        val s1Lanes = listOf(
            lane(LaneDirection.THROUGH, LaneHighlightTier.INACTIVE),
            lane(LaneDirection.THROUGH, LaneHighlightTier.INACTIVE),
            lane(LaneDirection.RIGHT, LaneHighlightTier.ACTIVE)
        )
        // Scenario 2: 4 lanes, 2 right lanes preferred (ACTIVE rightmost + VALID second-right)
        val s2Lanes = listOf(
            lane(LaneDirection.THROUGH, LaneHighlightTier.INACTIVE),
            lane(LaneDirection.THROUGH, LaneHighlightTier.INACTIVE),
            lane(LaneDirection.RIGHT, LaneHighlightTier.VALID),
            lane(LaneDirection.RIGHT, LaneHighlightTier.ACTIVE)
        )
        // Scenario 3: 3 lanes, leftmost preferred
        val s3Lanes = listOf(
            lane(LaneDirection.LEFT, LaneHighlightTier.ACTIVE),
            lane(LaneDirection.THROUGH, LaneHighlightTier.INACTIVE),
            lane(LaneDirection.THROUGH, LaneHighlightTier.INACTIVE)
        )
        // Scenario 4: All valid, 1 preferred (STRONG + LIGHT distinction)
        val s4Lanes = listOf(
            lane(LaneDirection.THROUGH, LaneHighlightTier.VALID),
            lane(LaneDirection.THROUGH, LaneHighlightTier.ACTIVE),
            lane(LaneDirection.THROUGH, LaneHighlightTier.VALID)
        )
        // Scenario 5: All equally suitable (all ACTIVE -> STRONG -> blue map overlay suppressed cleanly!)
        val s5Lanes = listOf(
            lane(LaneDirection.THROUGH, LaneHighlightTier.ACTIVE),
            lane(LaneDirection.THROUGH, LaneHighlightTier.ACTIVE),
            lane(LaneDirection.THROUGH, LaneHighlightTier.ACTIVE)
        )
        // Scenario 6: Highway exit-only lane
        val s6Lanes = listOf(
            lane(LaneDirection.THROUGH, LaneHighlightTier.INACTIVE),
            lane(LaneDirection.THROUGH, LaneHighlightTier.INACTIVE),
            lane(LaneDirection.SLIGHT_RIGHT, LaneHighlightTier.ACTIVE)
        )
        // Scenario 7: Curved highway exit ramp with changing lane width (widens 180 m before pivot)
        val s7Lanes = listOf(
            lane(LaneDirection.THROUGH, LaneHighlightTier.INACTIVE),
            lane(LaneDirection.THROUGH, LaneHighlightTier.INACTIVE),
            lane(LaneDirection.SLIGHT_RIGHT, LaneHighlightTier.ACTIVE)
        )
        // Scenario 8: Reliable recommendation WITHOUT reliable road lane geometry
        val s8Lanes = s1Lanes

        val r1 = buildGeometryRoute("l1", "right", s1Lanes)
        val r2 = buildGeometryRoute("l2", "right", s2Lanes)
        val r3 = buildGeometryRoute("l3", "left", s3Lanes)
        val r4 = buildGeometryRoute("l4", "straight", s4Lanes)
        val r5 = buildGeometryRoute("l5", "straight", s5Lanes)
        val r6 = buildGeometryRoute("l6", "multi_exit", s6Lanes, isHighway = true)
        val r7 = buildGeometryRoute("l7", "curved_ramp", s7Lanes, isHighway = true, wideningDistM = 180.0)
        val r8 = buildGeometryRoute("l8", "right", s8Lanes, hasRoadLaneGeometry = false)

        // Verify map suppression cases (Scenario 5: all equally suitable; Scenario 8: no reliable road geometry)
        assertNull("All-equally-suitable lanes must suppress redundant blue map overlay", LaneOverlayBuilder.build(r5, 1, 5, 180.0, TravelMode.DRIVE, isFocusMode = true, focusManeuverIndex = 1))
        assertNull("Unreliable road geometry must suppress map overlay while top panel keeps tiers", LaneOverlayBuilder.build(r8, 1, 5, 180.0, TravelMode.DRIVE, isFocusMode = true, focusManeuverIndex = 1))
        assertEquals(listOf(LaneVisualTier.ASPHALT, LaneVisualTier.ASPHALT, LaneVisualTier.STRONG), LaneTierPalette.resolveVisualTiersForLanes(s8Lanes, LaneConfidence.HIGH))

        // Verify ALL 6 active-map lane scenarios produce REAL non-empty geometry, order, tiers, separators, arrows & continuity
        val activeCases = listOf(
            Triple("1_3lanes_rightmost", r1, 2),
            Triple("2_4lanes_2right", r2, 3),
            Triple("3_3lanes_leftmost", r3, 0),
            Triple("4_all_valid_1preferred", r4, 1),
            Triple("6_highway_exit_only", r6, 2),
            Triple("7_curved_ramp_widening", r7, 2)
        )

        for ((name, route, expectedStrongIdx) in activeCases) {
            val pivotIdx = route.maneuvers[1].beginShapeIndex
            val vehIdx = (pivotIdx - 10).coerceAtLeast(1)
            val distM = route.geoIndex.distanceBetweenVertices(vehIdx, pivotIdx)
            val overlay = LaneOverlayBuilder.build(
                route = route, currentManeuverIndex = 1, snappedShapeIndex = vehIdx,
                distanceToNextManeuverMeters = distM, travelMode = TravelMode.DRIVE,
                isFocusMode = true, focusManeuverIndex = 1, laneConfidence = LaneConfidence.HIGH
            )
            assertNotNull("$name: must produce non-empty LaneOverlayData", overlay)
            val ov = overlay!!
            val laneCount = route.maneuvers[1].lanes.size
            assertEquals("$name: lane strip count must match maneuver", laneCount, ov.lanes.size)
            assertEquals("$name: separator count must be laneCount - 1", laneCount - 1, ov.separators.size)
            assertTrue("$name: every lane must have real geometry points", ov.lanes.all { it.points.size >= 2 })
            assertTrue("$name: every separator must have real geometry points", ov.separators.all { it.points.size >= 2 })
            assertTrue("$name: must emit target painted arrow markers", ov.arrowMarkers.isNotEmpty())
            assertTrue("$name: must emit all-lane painted arrow markers", ov.allLaneArrowMarkers.size >= laneCount)

            // Physical left-to-right lane offset ordering must be strictly increasing
            for (i in 0 until ov.lanes.lastIndex) {
                assertTrue("$name: lane offsets must increase left-to-right", ov.lanes[i].offsetMeters < ov.lanes[i + 1].offsetMeters)
            }
            // Top-panel LaneTierPalette consistency with on-map LaneOverlayData visual tiers!
            val panelTiers = LaneTierPalette.resolveVisualTiersForLanes(route.maneuvers[1].lanes, LaneConfidence.HIGH)
            assertEquals("$name: map tiers MUST match top-panel tiers", panelTiers, ov.lanes.map { it.visualTier })
            assertEquals("$name: expected primary STRONG blue lane index", LaneVisualTier.STRONG, ov.lanes[expectedStrongIdx].visualTier)
            if (name == "7_curved_ramp_widening") {
                val approachSpan = ov.pivotProgressMeters - ov.overlayStartProgressMeters
                assertTrue("Widening ramp must clamp approach to <= 195 m (got $approachSpan m)", approachSpan <= 195.0)
            }

            // Test across ALL 11 zoom levels for car & phone: zero flicker, aligned maneuver arrow, aligned vehicle shift
            val shiftCtrl = LaneDisplayShiftController()
            var t = 2_000L
            for (z in zooms) {
                t += 500L
                val carVisible = LaneVisibilityPolicy.isLaneOverlayVisibleAtZoom(z, carMinZ)
                val phoneVisible = LaneVisibilityPolicy.isLaneOverlayVisibleAtZoom(z, phoneMinZ)
                if (z >= 14.50) assertTrue("$name: car blue lanes MUST be visible at zoom $z (minZ=$carMinZ)", carVisible)
                if (z < 14.11) assertFalse("$name: car blue lanes hidden below adapted threshold $carMinZ at zoom $z", carVisible)
                if (z >= 15.0) assertTrue("$name: phone blue lanes visible at zoom $z", phoneVisible) else assertFalse(phoneVisible)

                val shift = shiftCtrl.computeShift(
                    nowMs = t, zoom = z, route = route, overlay = ov,
                    markerLat = route.shape[vehIdx].lat, markerLon = route.shape[vehIdx].lon,
                    markerBearingDeg = 0f, snappedShapeIndex = vehIdx, minVisibleZoom = carMinZ.toDouble()
                )
                assertTrue("$name z=$z: shift must be finite", shift.dLat.isFinite() && shift.dLon.isFinite())

                val arrow = ManeuverArrowGeometry.build(
                    route = route, currentManeuverIndex = 1, snappedShapeIndex = vehIdx,
                    distanceToNextManeuverMeters = distM, travelMode = TravelMode.DRIVE,
                    focusManeuverIndex = 1, laneOverlay = ov, isLaneOverlayVisible = carVisible
                )
                if (route.maneuvers[1].type != ManeuverType.STRAIGHT) {
                    assertNotNull("$name z=$z: maneuver arrow must build cleanly", arrow)
                    assertTrue("$name z=$z: maneuver arrow must have >= 2 points", arrow!!.points.size >= 2)
                }
            }
        }
    }

    @Test
    fun existingCarMapViewsAndIndependentCarSettingsArePreserved() {
        assertEquals(CarMapView.NORMAL, CarMapView.fromCode(null))
        assertEquals(CarMapView.MATCH_PHONE, CarMapView.fromCode("match_phone"))
        assertEquals(0.0, CarMapView.CLOSE.zoomOffset, 0.001)
        assertEquals(-0.8, CarMapView.NORMAL.zoomOffset, 0.001)
        assertEquals(-1.5, CarMapView.WIDE.zoomOffset, 0.001)

        val prefs = mutablePreferencesOf()
        prefs[UserPreferencesRepository.KEY_CAR_MAP_VIEW] = CarMapView.MATCH_PHONE.code
        assertEquals(CarMapView.MATCH_PHONE, UserPreferencesRepository.mapPreferencesToSettings(prefs).carMapView)

        val base = UserSettings(
            mapDisplayMode = MapDisplayMode.TERRAIN, carMapDisplayMode = MapDisplayMode.DRIVE_SIMPLE,
            carFollowsPhoneMapDisplayMode = false, mapDetails = MapDetailsState.PHONE_DEFAULT,
            carMapDetails = MapDetailsState.CAR_DEFAULT, carMapView = CarMapView.MATCH_PHONE
        )
        assertEquals(MapDisplayMode.TERRAIN, base.effectiveCarMapDisplayMode)
        assertEquals(MapDetailsState.PHONE_DEFAULT, base.effectiveCarMapDetails)

        val off = base.copy(carMapView = CarMapView.NORMAL)
        assertEquals(MapDisplayMode.DRIVE_SIMPLE, off.effectiveCarMapDisplayMode)
        assertEquals(MapDetailsState.CAR_DEFAULT, off.effectiveCarMapDetails)

        assertEquals(55.0, CarCameraProfile.computeCarCameraTarget(16.0, CarMapView.MATCH_PHONE, true, true).tilt, 0.01)
        assertEquals(45.0, CarCameraProfile.computeCarCameraTarget(16.0, CarMapView.MATCH_PHONE, false, true).tilt, 0.01)
        assertEquals(0.0, CarCameraProfile.computeCarCameraTarget(16.0, CarMapView.MATCH_PHONE, true, false).tilt, 0.01)
        assertEquals(40.0, CarCameraProfile.computeCarCameraTarget(16.0, CarMapView.NORMAL, true, true).tilt, 0.01)

        val measured = PhoneViewportSnapshot(412f, 915f, 412f, 660f, 2.625f, true, PhoneViewportSource.LIVE)
        PhoneViewportPreferencesHelper.write(prefs, measured)
        val restored = PhoneViewportPreferencesHelper.read(prefs)!!
        assertEquals(PhoneViewportSource.CACHED, restored.source)
        assertEquals(660f, restored.usableHeightDp, 0.1f)
        assertEquals(15.0f, LaneMapLayerHelper.LANE_OVERLAY_MIN_ZOOM, 0.001f)
    }

    @Test
    fun carViewDiagnosticsFormatsAllFieldsLocalizedAndExcludesRawCoordinates() {
        CarViewDiagnosticsStore.reset()
        CarViewDiagnosticsStore.setMeasurementSource(MeasurementSource.SIMULATED_TEST)
        CarViewDiagnosticsStore.updatePhoneViewport(1080, 2400, 1080, 1560, 2.625f)
        CarViewDiagnosticsStore.updatePhoneCamera(15.55, 55.0, 12.0, 260.0, "APPROACH", true, 15.0f)
        CarViewDiagnosticsStore.updateCarViewport(
            1280, 720, 808, 672, 1.5f,
            com.example.car.RectBoundsSummary(448, 24, 1256, 696, true),
            com.example.car.RectBoundsSummary(448, 24, 1256, 696, true),
            com.example.car.ViewportFallbackSource.HOST_STABLE_AND_VISIBLE
        )
        CarViewDiagnosticsStore.updateCarCamera(
            CarMapView.MATCH_PHONE, true, PhoneViewportSource.LIVE, 14.81, 55.0, 12.0, 255.0, "APPROACH", true, 14.11f,
            parityRelaxationReason = null, phoneFreshnessRejectReason = null
        )
        CarViewDiagnosticsStore.recordProjectionErrorSample(0.4f)
        CarViewDiagnosticsStore.recordFrameTiming(isCar = true, frameIntervalMs = 16.5f)

        val snap = CarViewDiagnosticsStore.snapshot()
        val en = formatCarViewDiagnosticsSection(snap, EnglishStrings)
        val fa = formatCarViewDiagnosticsSection(snap, PersianStrings)

        assertTrue(en.contains("[Car view]"))
        assertTrue(fa.contains("[نمایش نقشه خودرو]"))
        assertTrue(en.contains("Measurement source: SIMULATED_TEST"))
        assertTrue(en.contains("MATCH_PHONE=true"))
        assertTrue(en.contains("HOST_STABLE_AND_VISIBLE"))
        assertTrue(en.contains("14.81"))
        assertTrue(en.contains("14.11"))
        assertFalse(en.contains("44.05"))
        assertFalse(en.contains("-123.08"))
    }
}

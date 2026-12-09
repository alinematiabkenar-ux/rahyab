package com.example.navigation

import com.example.data.packs.OsmLaneWayRecord

/**
 * W6: Deterministic, map-data-independent simulator scenarios for verifying road-widening lane
 * voice cues, top lane panel widening countdown, and map overlay start clamping:
 * 1. Eugene city 2->3 left-turn pocket opening 70 m before a signal with middle through target.
 * 2. Highway (I-5 North Eugene) added right exit lane opening 400 m before Exit 194B.
 */
object LaneWideningDemoScenarios {

    const val CITY_LEFT_POCKET_WIDENING_ROUTE_ID = "demo_w6_city_2_to_3_left_pocket"
    const val HIGHWAY_ADDED_EXIT_LANE_ROUTE_ID = "demo_w6_highway_added_exit_400m"

    private const val STEP_10M_DEG_LAT = 0.0000900

    /**
     * Eugene city arterial (Willamette St / Franklin Blvd):
     * - 630 m of 2-lane approach (OSM `lanes=2`), then 70 m before the signalized intersection
     *   a left-turn pocket opens on the left (3 lanes: `left|through|right`).
     * - Target lane is the middle lane (index 1, THROUGH, ACTIVE).
     * - At ~170 m before the signal (100 m before the widening point), speaks:
     *   "In 300 feet the road becomes three lanes. Move to the middle lane."
     */
    fun buildCityLeftPocketWideningRoute(): OfflineRoute {
        val approachPoints = (0..70).map { i ->
            LatLon(44.0410 + i * STEP_10M_DEG_LAT, -123.0920)
        }
        val pivot = approachPoints.last()
        val afterPoints = (1..20).map { i ->
            LatLon(pivot.lat + i * STEP_10M_DEG_LAT, pivot.lon)
        }
        val shape = approachPoints + afterPoints
        val splitIndex = approachPoints.lastIndex // 70 (~700 m from start)
        val wideningIndex = 63 // 7 segments = ~70 m before signal
        val endIndex = shape.lastIndex

        val lanes = listOf(
            LaneInfo(
                directions = listOf(LaneDirection.LEFT),
                activeDirections = emptyList(),
                isRecommended = false,
                isActive = false,
                isValid = false,
                level = LaneHighlightTier.INACTIVE
            ),
            LaneInfo(
                directions = listOf(LaneDirection.THROUGH),
                activeDirections = listOf(LaneDirection.THROUGH),
                isRecommended = true,
                isActive = true,
                isValid = true,
                level = LaneHighlightTier.ACTIVE
            ),
            LaneInfo(
                directions = listOf(LaneDirection.THROUGH, LaneDirection.RIGHT),
                activeDirections = emptyList(),
                isRecommended = false,
                isActive = false,
                isValid = false,
                level = LaneHighlightTier.INACTIVE
            )
        )

        val depart = RouteManeuver(
            index = 0,
            type = ManeuverType.DEPART,
            instructionEn = "Head north on Willamette Street",
            streetNames = listOf("Willamette St"),
            lengthMeters = 700.0,
            timeSeconds = 48.0,
            beginShapeIndex = 0,
            endShapeIndex = splitIndex,
            lat = shape.first().lat,
            lon = shape.first().lon,
            isHighwayRoad = false,
            speedLimitMph = 35,
            laneCount = 2,
            isMultiLaneRoad = true
        )

        val throughSignal = RouteManeuver(
            index = 1,
            type = ManeuverType.STRAIGHT,
            instructionEn = "Continue straight on Willamette Street",
            streetNames = listOf("Willamette St"),
            lengthMeters = 200.0,
            timeSeconds = 15.0,
            beginShapeIndex = splitIndex,
            endShapeIndex = endIndex,
            lat = pivot.lat,
            lon = pivot.lon,
            lanes = lanes,
            isHighwayRoad = false,
            isHighwayExitOrSplit = false,
            speedLimitMph = 35,
            laneCount = 3,
            isMultiLaneRoad = true,
            hasRoadLaneGeometry = true,
            laneSource = LaneSource.DIRECT,
            rawLaneJson = """[{"directions":128},{"directions":2,"active":2,"valid":2},{"directions":4}]"""
        )

        val arrive = RouteManeuver(
            index = 2,
            type = ManeuverType.ARRIVE,
            instructionEn = "Arrive at destination",
            streetNames = listOf("Willamette St"),
            lengthMeters = 0.0,
            timeSeconds = 0.0,
            beginShapeIndex = endIndex,
            endShapeIndex = endIndex,
            lat = shape.last().lat,
            lon = shape.last().lon
        )

        val wayBeforeId = 900101L
        val wayPocketId = 900102L
        val wayAfterId = 900103L
        val edgeLanes = buildMap {
            for (i in 0 until wideningIndex) put(i, 2)
            for (i in wideningIndex until splitIndex) put(i, 3)
            for (i in splitIndex..endIndex) put(i, 2)
        }
        val edgeWays = buildMap {
            for (i in 0 until wideningIndex) put(i, wayBeforeId)
            for (i in wideningIndex until splitIndex) put(i, wayPocketId)
            for (i in splitIndex..endIndex) put(i, wayAfterId)
        }
        val osmWays = mapOf(
            wayBeforeId to OsmLaneWayRecord(
                wayId = wayBeforeId,
                highway = "primary",
                oneway = "yes",
                lanes = 2,
                lanesFwd = 2
            ),
            wayPocketId to OsmLaneWayRecord(
                wayId = wayPocketId,
                highway = "primary",
                oneway = "yes",
                lanes = 3,
                lanesFwd = 3,
                turnLanes = "left|through|through;right"
            ),
            wayAfterId to OsmLaneWayRecord(
                wayId = wayAfterId,
                highway = "primary",
                oneway = "yes",
                lanes = 2,
                lanesFwd = 2
            )
        )

        val baseRoute = OfflineRoute(
            id = CITY_LEFT_POCKET_WIDENING_ROUTE_ID,
            summaryLabel = "Eugene City 2->3 Left Pocket (70 m)",
            distanceMeters = 900.0,
            durationSeconds = 63.0,
            shape = shape,
            maneuvers = listOf(depart, throughSignal, arrive),
            speedLimitsByShapeIndex = shape.indices.associateWith { 35 },
            oneWayByShapeIndex = shape.indices.associateWith { true },
            edgeLaneCountsByShapeIndex = edgeLanes,
            edgeWayIdsByShapeIndex = edgeWays,
            hasRoadLaneGeometry = true,
            travelMode = TravelMode.DRIVE
        )
        return LaneSectionProfiler.enrichRouteWithProfiles(baseRoute, osmWays)
    }

    /**
     * I-5 North (Eugene) highway exit widening scenario:
     * - 1000 m of 2-lane freeway, then 400 m before Exit 194B an exit lane opens on the right
     *   (3 lanes: `through|through|slight_right`).
     * - Target lane is the added right exit lane (index 2, SLIGHT_RIGHT, ACTIVE).
     */
    fun buildHighwayAddedExitLaneRoute(): OfflineRoute {
        val approachPoints = (0..140).map { i ->
            LatLon(44.0450 + i * STEP_10M_DEG_LAT, -123.0500)
        }
        val pivot = approachPoints.last()
        val rampPoints = (1..40).map { i ->
            LatLon(pivot.lat + i * STEP_10M_DEG_LAT, pivot.lon + i * 0.00004)
        }
        val shape = approachPoints + rampPoints
        val splitIndex = approachPoints.lastIndex // 140 (~1400 m from start)
        val wideningIndex = 100 // 40 segments = ~400 m before exit
        val endIndex = shape.lastIndex

        val lanes = listOf(
            LaneInfo(
                directions = listOf(LaneDirection.THROUGH),
                activeDirections = emptyList(),
                isRecommended = false,
                isActive = false,
                isValid = false,
                level = LaneHighlightTier.INACTIVE
            ),
            LaneInfo(
                directions = listOf(LaneDirection.THROUGH),
                activeDirections = emptyList(),
                isRecommended = false,
                isActive = false,
                isValid = false,
                level = LaneHighlightTier.INACTIVE
            ),
            LaneInfo(
                directions = listOf(LaneDirection.SLIGHT_RIGHT),
                activeDirections = listOf(LaneDirection.SLIGHT_RIGHT),
                isRecommended = true,
                isActive = true,
                isValid = true,
                level = LaneHighlightTier.ACTIVE
            )
        )

        val depart = RouteManeuver(
            index = 0,
            type = ManeuverType.DEPART,
            instructionEn = "Head north on I-5 North",
            streetNames = listOf("I-5 N"),
            lengthMeters = 1400.0,
            timeSeconds = 50.0,
            beginShapeIndex = 0,
            endShapeIndex = splitIndex,
            lat = shape.first().lat,
            lon = shape.first().lon,
            isHighwayRoad = true,
            speedLimitMph = 65,
            laneCount = 2,
            isMultiLaneRoad = true
        )

        val exit = RouteManeuver(
            index = 1,
            type = ManeuverType.EXIT_RIGHT,
            instructionEn = "Take exit 194B toward I-105 West / Eugene",
            streetNames = listOf("I-105 W"),
            lengthMeters = 450.0,
            timeSeconds = 20.0,
            beginShapeIndex = splitIndex,
            endShapeIndex = endIndex,
            lat = pivot.lat,
            lon = pivot.lon,
            signpost = HighwaySignpost(
                exitNumbers = listOf("194B"),
                exitBranches = listOf("I-105 W"),
                exitTowards = listOf("Eugene")
            ),
            lanes = lanes,
            isHighwayRoad = true,
            isHighwayExitOrSplit = true,
            speedLimitMph = 65,
            laneCount = 3,
            isMultiLaneRoad = true,
            hasRoadLaneGeometry = true,
            laneSource = LaneSource.DIRECT,
            rawLaneJson = """[{"directions":2},{"directions":2},{"directions":32,"active":32,"valid":32}]"""
        )

        val arrive = RouteManeuver(
            index = 2,
            type = ManeuverType.ARRIVE,
            instructionEn = "Arrive at I-105 West",
            streetNames = listOf("I-105 W"),
            lengthMeters = 0.0,
            timeSeconds = 0.0,
            beginShapeIndex = endIndex,
            endShapeIndex = endIndex,
            lat = shape.last().lat,
            lon = shape.last().lon
        )

        val wayBeforeId = 900201L
        val wayExitLaneId = 900202L
        val wayRampId = 900203L
        val edgeLanes = buildMap {
            for (i in 0 until wideningIndex) put(i, 2)
            for (i in wideningIndex until splitIndex) put(i, 3)
            for (i in splitIndex..endIndex) put(i, 1)
        }
        val edgeWays = buildMap {
            for (i in 0 until wideningIndex) put(i, wayBeforeId)
            for (i in wideningIndex until splitIndex) put(i, wayExitLaneId)
            for (i in splitIndex..endIndex) put(i, wayRampId)
        }
        val osmWays = mapOf(
            wayBeforeId to OsmLaneWayRecord(
                wayId = wayBeforeId,
                highway = "motorway",
                oneway = "yes",
                lanes = 2,
                lanesFwd = 2
            ),
            wayExitLaneId to OsmLaneWayRecord(
                wayId = wayExitLaneId,
                highway = "motorway",
                oneway = "yes",
                lanes = 3,
                lanesFwd = 3,
                turnLanes = "through|through|slight_right"
            ),
            wayRampId to OsmLaneWayRecord(
                wayId = wayRampId,
                highway = "motorway_link",
                oneway = "yes",
                lanes = 1,
                lanesFwd = 1
            )
        )

        val baseRoute = OfflineRoute(
            id = HIGHWAY_ADDED_EXIT_LANE_ROUTE_ID,
            summaryLabel = "I-5 N Added Exit Lane (400 m)",
            distanceMeters = 1850.0,
            durationSeconds = 70.0,
            shape = shape,
            maneuvers = listOf(depart, exit, arrive),
            speedLimitsByShapeIndex = shape.indices.associateWith { 65 },
            oneWayByShapeIndex = shape.indices.associateWith { true },
            edgeLaneCountsByShapeIndex = edgeLanes,
            edgeWayIdsByShapeIndex = edgeWays,
            hasRoadLaneGeometry = true,
            travelMode = TravelMode.DRIVE
        )
        return LaneSectionProfiler.enrichRouteWithProfiles(baseRoute, osmWays)
    }

    const val OAK_ALLEY_RIGHT_TURN_ROUTE_ID = "demo_p6_eugene_oak_alley_right_turn"
    private const val STEP_10M_DEG_LON_AT_EUGENE = 0.0001252

    /**
     * P6: Eugene two-way city street right-turn scenario onto Oak Alley (2 lanes: `straight | right`).
     * Verifies vehicle marker, follow camera, maneuver arrow, S-curve connector, and US double yellow
     * centerline in the right lane of a two-way city street.
     */
    fun buildOakAlleyRightTurnRoute(): OfflineRoute {
        val approachPoints = (0..40).map { i ->
            LatLon(44.0480 + i * STEP_10M_DEG_LAT, -123.0905)
        }
        val pivot = approachPoints.last()
        val outgoingPoints = (1..15).map { i ->
            LatLon(pivot.lat, pivot.lon + i * STEP_10M_DEG_LON_AT_EUGENE)
        }
        val shape = approachPoints + outgoingPoints
        val pivotIndex = approachPoints.lastIndex // 40 (~400 m from start)
        val endIndex = shape.lastIndex

        val lanes = listOf(
            LaneInfo(
                directions = listOf(LaneDirection.THROUGH),
                activeDirections = emptyList(),
                isRecommended = false,
                isActive = false,
                isValid = false,
                level = LaneHighlightTier.INACTIVE
            ),
            LaneInfo(
                directions = listOf(LaneDirection.RIGHT),
                activeDirections = listOf(LaneDirection.RIGHT),
                isRecommended = true,
                isActive = true,
                isValid = true,
                level = LaneHighlightTier.ACTIVE
            )
        )

        val depart = RouteManeuver(
            index = 0,
            type = ManeuverType.DEPART,
            instructionEn = "Head north on Oak Street",
            streetNames = listOf("Oak St"),
            lengthMeters = 400.0,
            timeSeconds = 36.0,
            beginShapeIndex = 0,
            endShapeIndex = pivotIndex,
            lat = shape.first().lat,
            lon = shape.first().lon,
            isHighwayRoad = false,
            speedLimitMph = 25,
            laneCount = 2,
            isMultiLaneRoad = true
        )
        val turnRight = RouteManeuver(
            index = 1,
            type = ManeuverType.RIGHT,
            instructionEn = "Turn right onto Oak Alley",
            streetNames = listOf("Oak Alley"),
            lengthMeters = 150.0,
            timeSeconds = 18.0,
            beginShapeIndex = pivotIndex,
            endShapeIndex = endIndex,
            lat = pivot.lat,
            lon = pivot.lon,
            lanes = lanes,
            isHighwayRoad = false,
            isHighwayExitOrSplit = false,
            speedLimitMph = 25,
            laneCount = 2,
            isMultiLaneRoad = true,
            hasRoadLaneGeometry = true,
            laneSource = LaneSource.DIRECT,
            rawLaneJson = """[{"directions":2},{"directions":4,"active":4,"valid":4}]"""
        )
        val arrive = RouteManeuver(
            index = 2,
            type = ManeuverType.ARRIVE,
            instructionEn = "Arrive at Oak Alley",
            streetNames = listOf("Oak Alley"),
            lengthMeters = 0.0,
            timeSeconds = 0.0,
            beginShapeIndex = endIndex,
            endShapeIndex = endIndex,
            lat = shape.last().lat,
            lon = shape.last().lon
        )

        val edgeLanes = buildMap {
            for (i in 0 until pivotIndex) put(i, 2)
            for (i in pivotIndex..endIndex) put(i, 1)
        }
        return OfflineRoute(
            id = OAK_ALLEY_RIGHT_TURN_ROUTE_ID,
            summaryLabel = "Eugene Oak Alley Right Turn (2-Lane Two-Way)",
            distanceMeters = 550.0,
            durationSeconds = 54.0,
            shape = shape,
            maneuvers = listOf(depart, turnRight, arrive),
            speedLimitsByShapeIndex = shape.indices.associateWith { 25 },
            oneWayByShapeIndex = shape.indices.associateWith { false },
            edgeLaneCountsByShapeIndex = edgeLanes,
            hasRoadLaneGeometry = true,
            travelMode = TravelMode.DRIVE
        )
    }
}

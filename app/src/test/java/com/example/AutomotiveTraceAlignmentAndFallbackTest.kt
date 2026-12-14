package com.example

import com.example.navigation.LatLon
import com.example.navigation.ManeuverType
import com.example.navigation.OfflineRoute
import com.example.navigation.RouteManeuver
import com.example.navigation.TraceEnrichmentStatus
import com.example.navigation.TraceGeometryAligner
import com.example.navigation.TraceMatchMethod
import com.example.navigation.TravelMode
import com.example.navigation.ValhallaResponseParser
import com.example.navigation.ValhallaTraceFallbackHelper
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutomotiveTraceAlignmentAndFallbackTest {

    private fun buildRoute(
        shape: List<LatLon>,
        maneuvers: List<RouteManeuver> = emptyList(),
        mode: TravelMode = TravelMode.DRIVE
    ): OfflineRoute = OfflineRoute(
        id = "test_route",
        summaryLabel = "Test Route",
        distanceMeters = 1_500.0,
        durationSeconds = 100.0,
        shape = shape,
        maneuvers = maneuvers,
        travelMode = mode
    )

    @Test
    fun a3_duplicateShapePoints_A_A_B_B_C_D_D_E_remapsEveryAttributeToExactOriginalIndices() {
        val a = LatLon(44.0500, -123.0900)
        val b = LatLon(44.0520, -123.0900)
        val c = LatLon(44.0540, -123.0900)
        val d = LatLon(44.0560, -123.0900)
        val e = LatLon(44.0580, -123.0900)
        // Indices: 0:A, 1:A, 2:B, 3:B, 4:C, 5:D, 6:D, 7:E
        val shape = listOf(a, a, b, b, c, d, d, e)
        val maneuverAtB = RouteManeuver(
            index = 1,
            type = ManeuverType.EXIT_RIGHT,
            instructionEn = "Take exit",
            streetNames = listOf("Exit 194"),
            lengthMeters = 400.0,
            timeSeconds = 20.0,
            beginShapeIndex = 2,
            endShapeIndex = 4,
            lat = b.lat,
            lon = b.lon
        )
        val route = buildRoute(shape, listOf(maneuverAtB))

        // Cleaned indices: 0:A, 1:B, 2:C, 3:D, 4:E
        val traceJson = """
            {
              "edges": [
                {
                  "begin_shape_index": 0, "end_shape_index": 1,
                  "speed_limit": 105, "speed": 100, "lane_count": 3, "way_id": 1001,
                  "traversability": "forward", "road_class": "motorway", "surface": "asphalt",
                  "end_node": {"traffic_signal": false, "intersecting_edges": [{"way_id": 99}]}
                },
                {
                  "begin_shape_index": 1, "end_shape_index": 2,
                  "speed_limit": 56, "speed": 55, "lane_count": 2, "way_id": 1002,
                  "traversability": "forward", "use": "ramp", "road_class": "motorway_link", "surface": "asphalt",
                  "max_downward_grade": -8.0, "weighted_grade": -7.5,
                  "end_node": {"traffic_signal": true}
                },
                {
                  "begin_shape_index": 2, "end_shape_index": 3,
                  "speed_limit": 40, "speed": 40, "lane_count": 2, "way_id": 1003,
                  "traversability": "both", "road_class": "primary", "surface": "paved_rough"
                },
                {
                  "begin_shape_index": 3, "end_shape_index": 4,
                  "speed_limit": 32, "speed": 30, "lane_count": 1, "way_id": 1004,
                  "traversability": "both", "road_class": "residential", "surface": "gravel", "unpaved": true
                }
              ]
            }
        """.trimIndent()

        val outcome = ValhallaTraceFallbackHelper.executeWithFallback(route, TravelMode.DRIVE) { traceJson }
        assertEquals(TraceEnrichmentStatus.ENRICHED_OK, outcome.status)
        assertEquals(TraceMatchMethod.EDGE_WALK, outcome.method)
        assertEquals(shape.size, outcome.route.shape.size)

        val r = outcome.route
        // Exact original indices: 0,1 -> edge 0 (65 mph, 3 lanes, way 1001, motorway)
        assertEquals(65, r.speedLimitsByShapeIndex[0])
        assertEquals(65, r.speedLimitsByShapeIndex[1])
        assertEquals(3, r.edgeLaneCountsByShapeIndex[0])
        assertEquals(3, r.edgeLaneCountsByShapeIndex[1])
        assertEquals(1001L, r.edgeWayIdsByShapeIndex[0])
        assertEquals(1001L, r.edgeWayIdsByShapeIndex[1])
        assertEquals(true, r.oneWayByShapeIndex[1])

        // 2,3 -> edge 1 (35 mph, 2 lanes, way 1002, ramp)
        assertEquals(35, r.speedLimitsByShapeIndex[2])
        assertEquals(35, r.speedLimitsByShapeIndex[3])
        assertEquals(2, r.edgeLaneCountsByShapeIndex[2])
        assertEquals(2, r.edgeLaneCountsByShapeIndex[3])
        assertEquals(1002L, r.edgeWayIdsByShapeIndex[2])
        assertEquals("ramp", r.edgeUseByShapeIndex[2])
        assertEquals(2, r.maneuvers.first().goreShapeIndex)

        // 4 -> edge 2 (25 mph, way 1003, two-way)
        assertEquals(25, r.speedLimitsByShapeIndex[4])
        assertEquals(1003L, r.edgeWayIdsByShapeIndex[4])
        assertEquals(false, r.oneWayByShapeIndex[4])

        // 5,6,7 -> edge 3 (20 mph, way 1004, unpaved gravel)
        assertEquals(20, r.speedLimitsByShapeIndex[5])
        assertEquals(20, r.speedLimitsByShapeIndex[6])
        assertEquals(20, r.speedLimitsByShapeIndex[7])
        assertEquals(1004L, r.edgeWayIdsByShapeIndex[7])
        assertEquals(true, r.unpavedByShapeIndex[6])
        assertEquals("gravel", r.surfaceByShapeIndex[7])

        // Node attributes remapped to exact original vertices (B=2 for junction, C=4 for signal)
        assertTrue(2 in r.junctionShapeIndices)
        assertTrue(4 in r.valhallaTrafficSignalShapeIndices)
    }

    @Test
    fun a3_mapSnapDifferentGeometryLengths_extraAndFewerVertices_alignsAccurately() {
        val origShape = listOf(
            LatLon(44.0500, -123.0900),
            LatLon(44.0510, -123.0900),
            LatLon(44.0520, -123.0900),
            LatLon(44.0530, -123.0900),
            LatLon(44.0540, -123.0900)
        )
        val route = buildRoute(origShape)

        // Case 1: map_snap returns EXTRA intermediate vertices (7 vertices instead of 5)
        val denseMatched = listOf(
            LatLon(44.0500, -123.0900),
            LatLon(44.0505, -123.0900),
            LatLon(44.0510, -123.0900),
            LatLon(44.0520, -123.0900),
            LatLon(44.0525, -123.0900),
            LatLon(44.0530, -123.0900),
            LatLon(44.0540, -123.0900)
        )
        val densePolyline = ValhallaResponseParser.encodePolyline6(denseMatched)
        var calls = 0
        val denseOutcome = ValhallaTraceFallbackHelper.executeWithFallback(route) {
            calls++
            if (calls == 1) {
                """{"error_code":443,"error":"edge_walk failed"}"""
            } else {
                """
                {
                  "shape": "$densePolyline",
                  "edges": [
                    {"begin_shape_index": 0, "end_shape_index": 3, "speed_limit": 105, "lane_count": 3},
                    {"begin_shape_index": 3, "end_shape_index": 6, "speed_limit": 56, "lane_count": 2}
                  ]
                }
                """.trimIndent()
            }
        }
        assertEquals(TraceEnrichmentStatus.ENRICHED_OK, denseOutcome.status)
        assertEquals(TraceMatchMethod.MAP_SNAP, denseOutcome.method)
        assertEquals(65, denseOutcome.route.speedLimitsByShapeIndex[0])
        assertEquals(65, denseOutcome.route.speedLimitsByShapeIndex[1])
        assertEquals(35, denseOutcome.route.speedLimitsByShapeIndex[2])
        assertEquals(35, denseOutcome.route.speedLimitsByShapeIndex[4])

        // Case 2: map_snap returns FEWER vertices (3 vertices covering the full 5-vertex route)
        val sparseMatched = listOf(origShape[0], origShape[2], origShape[4])
        val sparsePolyline = ValhallaResponseParser.encodePolyline6(sparseMatched)
        var calls2 = 0
        val sparseOutcome = ValhallaTraceFallbackHelper.executeWithFallback(route) {
            calls2++
            if (calls2 == 1) """{"error_code":443,"error":"edge_walk failed"}"""
            else """
                {
                  "shape": "$sparsePolyline",
                  "edges": [
                    {"begin_shape_index": 0, "end_shape_index": 1, "speed_limit": 89},
                    {"begin_shape_index": 1, "end_shape_index": 2, "speed_limit": 48}
                  ]
                }
            """.trimIndent()
        }
        assertEquals(TraceEnrichmentStatus.ENRICHED_OK, sparseOutcome.status)
        assertEquals(55, sparseOutcome.route.speedLimitsByShapeIndex[0])
        assertEquals(55, sparseOutcome.route.speedLimitsByShapeIndex[1])
        assertEquals(30, sparseOutcome.route.speedLimitsByShapeIndex[2])
        assertEquals(30, sparseOutcome.route.speedLimitsByShapeIndex[3])
        assertEquals(30, sparseOutcome.route.speedLimitsByShapeIndex[4])
    }

    @Test
    fun a3_mapSnapRejectsParallelStreet_oppositeCarriageway_andOutOfBoundsIndices() {
        val origShape = listOf(
            LatLon(44.0500, -123.0900),
            LatLon(44.0520, -123.0900),
            LatLon(44.0540, -123.0900),
            LatLon(44.0560, -123.0900)
        )
        val route = buildRoute(origShape)

        // 1. Parallel street ~80m east (lon delta +0.0010 deg ~ 80m at lat 44) -> MUST REJECT
        val parallelStreet = origShape.map { LatLon(it.lat, it.lon + 0.0010) }
        val parallelPoly = ValhallaResponseParser.encodePolyline6(parallelStreet)
        val parallelRes = ValhallaTraceFallbackHelper.executeWithFallback(route) {
            """{"shape":"$parallelPoly","edges":[{"begin_shape_index":0,"end_shape_index":3,"speed_limit":56}]}"""
        }
        assertEquals(TraceEnrichmentStatus.GEOMETRY_ALIGNMENT_FAILED, parallelRes.status)
        assertEquals(TraceMatchMethod.NONE, parallelRes.method)
        assertTrue(parallelRes.route.speedLimitsByShapeIndex.isEmpty())

        // 2. Opposite carriageway (10m east, reversed Southbound vs Northbound) -> MUST REJECT
        val oppositeCarriageway = origShape.reversed().map { LatLon(it.lat, it.lon + 0.00012) }
        val oppAlign = TraceGeometryAligner.alignMatchedShapeToOriginal(origShape, oppositeCarriageway)
        assertTrue("Opposite carriageway must fail alignment", oppAlign is TraceGeometryAligner.AlignmentResult.Failed)

        // 3. Out-of-bounds edge indices -> MUST REJECT
        val oobRes = ValhallaTraceFallbackHelper.executeWithFallback(route) {
            """{"edges":[{"begin_shape_index":0,"end_shape_index":99,"speed_limit":56}]}"""
        }
        assertEquals(TraceEnrichmentStatus.GEOMETRY_ALIGNMENT_FAILED, oobRes.status)
        assertEquals(TraceMatchMethod.NONE, oobRes.method)
    }

    @Test
    fun a3_loopRouteMonotonicAlignment_mapsFirstAndSecondPassDistinctly() {
        // Loop going north, turning east, turning south, turning west
        val loop = listOf(
            LatLon(44.0500, -123.0900),
            LatLon(44.0520, -123.0900),
            LatLon(44.0520, -123.0880),
            LatLon(44.0500, -123.0880),
            LatLon(44.0502, -123.0898)
        )
        val align = TraceGeometryAligner.alignMatchedShapeToOriginal(loop, loop)
        assertTrue("Monotonic loop should align cleanly", align is TraceGeometryAligner.AlignmentResult.Aligned)
        val groups = (align as TraceGeometryAligner.AlignmentResult.Aligned).sourceIdxToOriginalIndices
        for (i in 0 until groups.lastIndex) {
            assertTrue("Alignment must be monotonic", groups[i].first() <= groups[i + 1].first())
        }
        assertEquals(0, groups.first().first())
        assertEquals(4, groups.last().last())
    }

    @Test
    fun a4_explicitResultStates_rejectsEmptyMalformedEmptyEdgesAndDistinguishesValidNoAttributes() {
        val route = buildRoute(
            listOf(LatLon(44.0500, -123.0900), LatLon(44.0520, -123.0900), LatLon(44.0540, -123.0900))
        )

        // 1. Blank response -> EMPTY_RESPONSE (never ENRICHED_OK)
        val emptyOut = ValhallaTraceFallbackHelper.executeWithFallback(route) { "   " }
        assertEquals(TraceEnrichmentStatus.EMPTY_RESPONSE, emptyOut.status)
        assertEquals(TraceMatchMethod.NONE, emptyOut.method)
        assertFalse(emptyOut.isSuccess)

        // 2. Empty object `{}` -> MALFORMED_JSON (never false success!)
        val emptyObjOut = ValhallaTraceFallbackHelper.executeWithFallback(route) { "{}" }
        assertEquals(TraceEnrichmentStatus.MALFORMED_JSON, emptyObjOut.status)
        assertEquals(TraceMatchMethod.NONE, emptyObjOut.method)

        // 3. Empty edges `{"edges":[]}` -> MALFORMED_JSON (never false success!)
        val emptyEdgesOut = ValhallaTraceFallbackHelper.executeWithFallback(route) { """{"edges":[]}""" }
        assertEquals(TraceEnrichmentStatus.MALFORMED_JSON, emptyEdgesOut.status)
        assertEquals(TraceMatchMethod.NONE, emptyEdgesOut.method)

        // 4. Truncated/broken JSON -> MALFORMED_JSON
        val brokenJsonOut = ValhallaTraceFallbackHelper.executeWithFallback(route) { """{"edges":[{"begin_shape_index":0""" }
        assertEquals(TraceEnrichmentStatus.MALFORMED_JSON, brokenJsonOut.status)
        assertEquals(TraceMatchMethod.NONE, brokenJsonOut.method)

        // 5. Valid edges with NO applicable attributes -> VALID_NO_APPLICABLE_ATTRIBUTES
        val validNoAttrsOut = ValhallaTraceFallbackHelper.executeWithFallback(route) {
            """{"edges":[{"begin_shape_index":0,"end_shape_index":2}]}"""
        }
        assertEquals(TraceEnrichmentStatus.VALID_NO_APPLICABLE_ATTRIBUTES, validNoAttrsOut.status)
        assertEquals(TraceMatchMethod.EDGE_WALK, validNoAttrsOut.method)
        assertTrue(validNoAttrsOut.isSuccess)
    }

    @Test
    fun a4_extendedAttributesUnsupported_downgradesBoundedlyToBaseAttributes() {
        val route = buildRoute(
            listOf(LatLon(44.0500, -123.0900), LatLon(44.0520, -123.0900), LatLon(44.0540, -123.0900))
        )
        val seenRequests = mutableListOf<String>()
        val outcome = ValhallaTraceFallbackHelper.executeWithFallback(route, TravelMode.DRIVE, includeExtendedAttributes = true) { req ->
            seenRequests += req
            if (req.contains("edge.surface")) {
                """{"error_code":170,"error":"Unknown attribute edge.surface in filter"}"""
            } else {
                """{"edges":[{"begin_shape_index":0,"end_shape_index":2,"speed_limit":72,"lane_count":2}]}"""
            }
        }
        assertEquals("Should downgrade edge_walk extended -> base in 2 bounded calls", 2, seenRequests.size)
        assertEquals(TraceEnrichmentStatus.ENRICHED_OK, outcome.status)
        assertEquals(TraceMatchMethod.EDGE_WALK, outcome.method)
        assertFalse(outcome.usedExtendedAttributes)
        assertEquals(45, outcome.route.speedLimitsByShapeIndex[0])
        assertTrue(JSONObject(seenRequests[0]).getJSONObject("filters").toString().contains("edge.surface"))
        assertFalse(JSONObject(seenRequests[1]).getJSONObject("filters").toString().contains("edge.surface"))
    }

    @Test
    fun a4_coroutineCancellation_propagatesImmediatelyWithoutRetrying() {
        val route = buildRoute(
            listOf(LatLon(44.0500, -123.0900), LatLon(44.0520, -123.0900))
        )
        val attempts = AtomicInteger(0)
        try {
            ValhallaTraceFallbackHelper.executeWithFallback(route) {
                attempts.incrementAndGet()
                throw CancellationException("Route superseded")
            }
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            assertEquals("Must not retry map_snap after coroutine cancellation", 1, attempts.get())
        }
    }
}

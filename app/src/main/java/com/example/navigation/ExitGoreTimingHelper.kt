package com.example.navigation

import com.example.data.search.OfflinePlaceSearchEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

data class GoreCueTimingRecord(
    val maneuverIndex: Int,
    val exitNumber: String?,
    val cueStage: String,
    val distanceToGoreMeters: Double,
    val timestampMs: Long
) {
    fun formatCompact(): String {
        val exitTag = exitNumber?.takeIf { it.isNotBlank() }?.let { "Exit $it" } ?: "M$maneuverIndex"
        return "$exitTag [$cueStage]: ${distanceToGoreMeters.roundToInt()} m"
    }
}

/**
 * A7: Gore-point resolution and cue-timing recorder for highway exits and ramps.
 * Ensures exit distance, Turn Focus triggers, and voice cues measure to the exact start of the
 * ramp edge (the gore point) rather than an earlier mainline edge vertex.
 */
object ExitGoreTimingHelper {

    private const val MAX_GORE_SHIFT_METERS = 250.0

    fun isExitOrRampManeuver(type: ManeuverType): Boolean = type in setOf(
        ManeuverType.EXIT_RIGHT,
        ManeuverType.EXIT_LEFT,
        ManeuverType.RAMP_RIGHT,
        ManeuverType.RAMP_LEFT
    )

    /**
     * Resolves the gore shape index for [maneuver] given the set of shape indices where
     * Valhalla `trace_attributes` reports `edge.use == "ramp"` (or `"turn_channel"`).
     */
    fun resolveGoreShapeIndex(
        shape: List<LatLon>,
        maneuver: RouteManeuver,
        rampStartShapeIndices: Set<Int>
    ): Int {
        val baseIdx = maneuver.beginShapeIndex.coerceIn(0, (shape.size - 1).coerceAtLeast(0))
        if (!isExitOrRampManeuver(maneuver.type) || rampStartShapeIndices.isEmpty() || shape.size < 2) {
            return baseIdx
        }
        val endIdx = maneuver.endShapeIndex.coerceIn(baseIdx, shape.lastIndex)
        if (baseIdx in rampStartShapeIndices) return baseIdx
        val candidate = rampStartShapeIndices
            .filter { it in baseIdx..endIdx }
            .minOrNull()
            ?: return baseIdx
        val shiftMeters = NavigationGeometryHelper.polylineDistanceMeters(shape, baseIdx, candidate)
        return if (shiftMeters <= MAX_GORE_SHIFT_METERS) candidate else baseIdx
    }

    /**
     * Returns the target shape index to measure distance to: the gore point for exit/ramp
     * maneuvers, and [RouteManeuver.beginShapeIndex] for all other maneuvers.
     */
    fun effectiveTargetShapeIndex(maneuver: RouteManeuver, shapeSize: Int): Int {
        if (shapeSize <= 0) return 0
        val maxIdx = shapeSize - 1
        return if (isExitOrRampManeuver(maneuver.type) && maneuver.goreShapeIndex in 0..maxIdx) {
            maneuver.goreShapeIndex
        } else {
            maneuver.beginShapeIndex.coerceIn(0, maxIdx)
        }
    }

    fun distanceToManeuverTargetMeters(
        geoIndex: RouteGeoIndex,
        snappedLoc: LatLon,
        snappedSegIdx: Int,
        maneuver: RouteManeuver
    ): Double {
        if (geoIndex.vertexCount < 2) return 0.0
        val targetIdx = effectiveTargetShapeIndex(maneuver, geoIndex.vertexCount)
        val targetPt = geoIndex.shape[targetIdx]
        return geoIndex.distanceToVertex(snappedSegIdx, snappedLoc, targetIdx)
            .coerceAtLeast(GeoMath.haversineMeters(snappedLoc, targetPt))
    }

    fun distanceToManeuverTargetMeters(
        shape: List<LatLon>,
        snappedLoc: LatLon,
        snappedSegIdx: Int,
        maneuver: RouteManeuver
    ): Double {
        if (shape.size < 2) return 0.0
        val targetIdx = effectiveTargetShapeIndex(maneuver, shape.size)
        val targetPt = shape[targetIdx]
        return NavigationGeometryHelper
            .polylineDistanceFromPoint(shape, snappedLoc, snappedSegIdx, targetIdx)
            .coerceAtLeast(GeoMath.haversineMeters(snappedLoc, targetPt))
    }
}

/**
 * Thread-safe ring buffer of recent exit-cue distances to gore, displayed in Diagnostics.
 */
object ExitGoreCueDiagnosticsStore {
    private const val MAX_RECORDS = 16
    private val lock = Any()
    private val _records = MutableStateFlow<List<GoreCueTimingRecord>>(emptyList())
    val records: StateFlow<List<GoreCueTimingRecord>> = _records.asStateFlow()

    fun clear() {
        synchronized(lock) {
            _records.value = emptyList()
        }
    }

    fun record(
        maneuver: RouteManeuver,
        cueStage: String,
        distanceToGoreMeters: Double,
        timestampMs: Long = System.currentTimeMillis()
    ) {
        if (!ExitGoreTimingHelper.isExitOrRampManeuver(maneuver.type)) return
        synchronized(lock) {
            val next = _records.value + GoreCueTimingRecord(
                maneuverIndex = maneuver.index,
                exitNumber = ExitSignpostSafety.userVisibleSignpost(maneuver)?.primaryExitNumber,
                cueStage = cueStage,
                distanceToGoreMeters = distanceToGoreMeters.coerceAtLeast(0.0),
                timestampMs = timestampMs
            )
            _records.value = if (next.size > MAX_RECORDS) next.takeLast(MAX_RECORDS) else next
        }
    }
}

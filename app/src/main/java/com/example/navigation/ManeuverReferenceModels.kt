package com.example.navigation

enum class LandmarkPlacement {
    BEFORE_TURN,
    AT_CORNER
}

sealed class ManeuverReference {
    data class TrafficLight(
        val ordinal: Int,
        val signalLocation: LatLon,
        val signalProgressMeters: Double
    ) : ManeuverReference()

    data class StopSign(
        val stopLocation: LatLon,
        val stopProgressMeters: Double,
        val isAllWay: Boolean = false
    ) : ManeuverReference()

    data class Landmark(
        val placeId: String,
        val displayName: String,
        val brand: String,
        val categoryKey: String,
        val placement: LandmarkPlacement,
        val location: LatLon,
        val alongRouteProgressMeters: Double
    ) : ManeuverReference()
}

data class CountedTrafficSignal(
    val ordinal: Int,
    val signalId: Long,
    val location: LatLon,
    val progressMeters: Double,
    val isAtTargetManeuver: Boolean
)

data class OnRouteSignal(
    val id: Long,
    val location: LatLon,
    val progressMeters: Double,
    val lateralMeters: Double,
    val segmentIndex: Int,
    val isAtRealJunction: Boolean
)

data class OnRouteStopSign(
    val id: Long,
    val location: LatLon,
    val progressMeters: Double,
    val lateralMeters: Double,
    val segmentIndex: Int,
    val isAllWay: Boolean
)

data class ReferenceCandidateDiagnostic(
    val kind: String,
    val label: String,
    val distanceMeters: Double,
    val accepted: Boolean,
    val reason: String
)

data class ManeuverReferenceDiagnostics(
    val maneuverIndex: Int,
    val maneuverStreet: String,
    val chosenSummary: String,
    val signalCountingDisabledReason: String? = null,
    val candidates: List<ReferenceCandidateDiagnostic> = emptyList()
)

data class ManeuverReferenceResolution(
    val reference: ManeuverReference?,
    val countedSignals: List<CountedTrafficSignal>,
    val diagnostics: ManeuverReferenceDiagnostics
)

/** In-memory store for L5 Diagnostics showing chosen references, candidates, and rejection reasons per maneuver. */
object ManeuverReferenceDiagnosticsStore {
    private val lock = Any()
    private val entries = LinkedHashMap<Int, ManeuverReferenceDiagnostics>()

    fun record(diag: ManeuverReferenceDiagnostics) {
        synchronized(lock) { entries[diag.maneuverIndex] = diag }
    }

    fun snapshot(): List<ManeuverReferenceDiagnostics> = synchronized(lock) {
        entries.values.sortedBy { it.maneuverIndex }
    }

    fun clear() {
        synchronized(lock) { entries.clear() }
    }
}

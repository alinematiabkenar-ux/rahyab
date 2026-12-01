package com.example.navigation

import com.example.data.model.UsStateInfo
import com.example.data.model.UsStatesCatalog

/**
 * Pure-Kotlin per-state routing pack selector.
 *
 * Because each state pack's Valhalla graph is built independently from its own buffered PBF
 * (+0.55 deg longitude / +0.45 deg latitude, matching the map pipeline), a single trip must
 * be routed on ONE isolated state pack whose buffered bounding box contains BOTH origin and
 * destination. Tiles from different states are never mixed.
 *
 * Regional packs such as `ca-north` and `ca-south` are separate packs with their own bounding
 * boxes and follow the exact same rules.
 */
object RoutingPackSelector {

    const val BUFFER_LON_DEGREES = 0.55
    const val BUFFER_LAT_DEGREES = 0.45

    sealed class SelectionResult {
        data class Selected(val pack: UsStateInfo) : SelectionResult()
        data class MissingStates(val missingStates: List<UsStateInfo>) : SelectionResult()
        data class CrossStateTooLong(
            val originPack: UsStateInfo?,
            val destinationPack: UsStateInfo?
        ) : SelectionResult()
    }

    fun containsUnbuffered(pack: UsStateInfo, point: LatLon): Boolean =
        point.lat in pack.minLat..pack.maxLat && point.lon in pack.minLon..pack.maxLon

    fun containsBuffered(pack: UsStateInfo, point: LatLon): Boolean =
        point.lat in (pack.minLat - BUFFER_LAT_DEGREES)..(pack.maxLat + BUFFER_LAT_DEGREES) &&
            point.lon in (pack.minLon - BUFFER_LON_DEGREES)..(pack.maxLon + BUFFER_LON_DEGREES)

    fun bboxArea(pack: UsStateInfo): Double =
        (pack.maxLat - pack.minLat).coerceAtLeast(0.0) *
            (pack.maxLon - pack.minLon).coerceAtLeast(0.0)

    /**
     * Selects the single isolated installed pack to route between [origin] and [destination].
     *
     * Preference order among installed packs whose buffered bbox contains BOTH endpoints:
     * 1. [preferredPackCode] (if non-null and still valid for both endpoints, e.g. active route reroute)
     * 2. Pack whose unbuffered bbox contains [origin]
     * 3. Pack whose unbuffered bbox contains [destination]
     * 4. Smallest unbuffered bbox area
     * 5. Lexicographical pack code tiebreaker
     */
    fun selectPack(
        origin: LatLon,
        destination: LatLon,
        installedPackCodes: Set<String>,
        preferredPackCode: String? = null
    ): SelectionResult {
        val normalizedInstalled = installedPackCodes
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()

        val installedInfos = normalizedInstalled.mapNotNull { UsStatesCatalog.byCode[it] }
        val candidates = installedInfos.filter { pack ->
            containsBuffered(pack, origin) && containsBuffered(pack, destination)
        }

        if (candidates.isNotEmpty()) {
            val normalizedPreferred = preferredPackCode?.trim()?.lowercase()
            if (!normalizedPreferred.isNullOrEmpty()) {
                val pinned = candidates.firstOrNull { it.code == normalizedPreferred }
                if (pinned != null) {
                    return SelectionResult.Selected(pinned)
                }
            }

            val best = candidates.minWith(
                compareByDescending<UsStateInfo> { containsUnbuffered(it, origin) }
                    .thenByDescending { containsUnbuffered(it, destination) }
                    .thenBy { bboxArea(it) }
                    .thenBy { it.code }
            )
            return SelectionResult.Selected(best)
        }

        val missingStates = UsStatesCatalog.findMissingStatesForCorridor(
            origin = origin,
            destination = destination,
            installedCodes = normalizedInstalled
        )
        if (missingStates.isNotEmpty()) {
            return SelectionResult.MissingStates(missingStates)
        }

        val originPack = installedInfos
            .filter { containsBuffered(it, origin) }
            .minWithOrNull(
                compareByDescending<UsStateInfo> { containsUnbuffered(it, origin) }
                    .thenBy { bboxArea(it) }
            )
        val destPack = installedInfos
            .filter { containsBuffered(it, destination) }
            .minWithOrNull(
                compareByDescending<UsStateInfo> { containsUnbuffered(it, destination) }
                    .thenBy { bboxArea(it) }
            )

        return SelectionResult.CrossStateTooLong(
            originPack = originPack,
            destinationPack = destPack
        )
    }
}

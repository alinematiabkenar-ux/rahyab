package com.example.navigation

import com.example.data.search.PlaceSearchResult
import com.example.data.search.RoadHazardPoint
import kotlin.math.abs
import kotlin.math.sqrt


/**
 * L1: Precomputed per-route index of traffic signals and stop signs strictly ON the route
 * (`<= 12 m` corridor via [RouteGeoIndex]), filtering mid-block pedestrian crossings and verifying
 * real junctions (`<= 20 m`) plus Valhalla `node.traffic_signal` cross-check.
 */
class RouteReferencePoints private constructor(
    val routeId: String,
    val signals: List<OnRouteSignal>,
    val stopSigns: List<OnRouteStopSign>,
    val valhallaSignalProgresses: List<Double>,
    val rejectedSignalReasons: List<ReferenceCandidateDiagnostic>
) {
    fun hasSignalAtManeuver(maneuverProgressMeters: Double, maneuverPoint: LatLon, radiusMeters: Double = AT_MANEUVER_RADIUS_METERS): Boolean {
        val dbHit = signals.any { s ->
            abs(s.progressMeters - maneuverProgressMeters) <= radiusMeters ||
                GeoMath.haversineMeters(s.location, maneuverPoint) <= radiusMeters
        }
        if (dbHit) return true
        return valhallaSignalProgresses.any { p -> abs(p - maneuverProgressMeters) <= radiusMeters }
    }

    fun findStopSignAtManeuver(maneuverProgressMeters: Double, maneuverPoint: LatLon, radiusMeters: Double = AT_MANEUVER_RADIUS_METERS): OnRouteStopSign? {
        return stopSigns
            .filter { s ->
                abs(s.progressMeters - maneuverProgressMeters) <= radiusMeters ||
                    GeoMath.haversineMeters(s.location, maneuverPoint) <= radiusMeters
            }
            .minByOrNull { abs(it.progressMeters - maneuverProgressMeters) }
    }

    /**
     * Resolves the highest-priority visual/spoken reference for [maneuver] given current vehicle
     * progress, speed, nearby places, and road class.
     */
    fun resolveForManeuver(
        route: OfflineRoute,
        maneuver: RouteManeuver,
        vehicleProgressMeters: Double,
        nearbyPlaces: List<PlaceSearchResult>,
        speedMps: Float,
        isHighway: Boolean
    ): ManeuverReferenceResolution {
        val geoIndex = route.geoIndex
        val pivotIdx = maneuver.beginShapeIndex.coerceIn(0, (route.shape.size - 1).coerceAtLeast(0))
        val maneuverProgress = geoIndex.vertexProgressMeters(pivotIdx)
        val maneuverPoint = route.shape.getOrNull(pivotIdx) ?: LatLon(maneuver.lat, maneuver.lon)
        val street = maneuver.streetNames.firstOrNull().orEmpty()
        val diagCandidates = ArrayList<ReferenceCandidateDiagnostic>()

        val distToManeuver = (maneuverProgress - vehicleProgressMeters).coerceAtLeast(0.0)
        val approachRoadClass = route.roadClassByShapeIndex[(pivotIdx - 1).coerceAtLeast(0)]
            ?: route.roadClassByShapeIndex[pivotIdx]
        val isCityAllowed = LandmarkReferenceResolver.isCityRoadAllowed(maneuver, approachRoadClass, speedMps, isHighway)

        if (!isCityAllowed) {
            diagCandidates.add(
                ReferenceCandidateDiagnostic("gate", street, distToManeuver, false, "highway_or_high_speed")
            )
            return ManeuverReferenceResolution(
                reference = null,
                countedSignals = emptyList(),
                diagnostics = ManeuverReferenceDiagnostics(maneuver.index, street, "none (highway/high speed)", null, diagCandidates)
            )
        }

        // 1. Traffic lights ahead up to and including this maneuver
        val signalsAhead = signals.filter { sig ->
            sig.progressMeters > vehicleProgressMeters + SIGNAL_PASSED_MARGIN_M &&
                sig.progressMeters <= maneuverProgress + AT_MANEUVER_RADIUS_METERS
        }
        val targetSignal = signalsAhead.lastOrNull { sig ->
            abs(sig.progressMeters - maneuverProgress) <= AT_MANEUVER_RADIUS_METERS ||
                GeoMath.haversineMeters(sig.location, maneuverPoint) <= AT_MANEUVER_RADIUS_METERS
        }

        var countingDisabledReason: String? = null
        var signalRef: ManeuverReference.TrafficLight? = null
        val countedSignals = mutableListOf<CountedTrafficSignal>()

        if (targetSignal != null) {
            val dbCount = signalsAhead.size
            // Valhalla node traffic_signal cross-check when bundled Valhalla reports signals on this route
            if (valhallaSignalProgresses.isNotEmpty()) {
                val valhallaAhead = valhallaSignalProgresses.count { p ->
                    p > vehicleProgressMeters + SIGNAL_PASSED_MARGIN_M &&
                        p <= maneuverProgress + AT_MANEUVER_RADIUS_METERS
                }
                if (valhallaAhead != dbCount) {
                    countingDisabledReason = "source_disagreement:db=$dbCount,valhalla=$valhallaAhead"
                    diagCandidates.add(
                        ReferenceCandidateDiagnostic(
                            kind = "traffic_light",
                            label = "signal#$dbCount",
                            distanceMeters = distToManeuver,
                            accepted = false,
                            reason = countingDisabledReason
                        )
                    )
                }
            }
            if (countingDisabledReason == null) {
                if (dbCount in 1..MAX_COUNTED_SIGNALS) {
                    signalsAhead.forEachIndexed { idx, sig ->
                        countedSignals.add(
                            CountedTrafficSignal(
                                ordinal = idx + 1,
                                signalId = sig.id,
                                location = sig.location,
                                progressMeters = sig.progressMeters,
                                isAtTargetManeuver = (sig.id == targetSignal.id)
                            )
                        )
                    }
                    signalRef = ManeuverReference.TrafficLight(
                        ordinal = dbCount,
                        signalLocation = targetSignal.location,
                        signalProgressMeters = targetSignal.progressMeters
                    )
                    diagCandidates.add(
                        ReferenceCandidateDiagnostic(
                            kind = "traffic_light",
                            label = "signal#$dbCount",
                            distanceMeters = distToManeuver,
                            accepted = true,
                            reason = "selected_ordinal_$dbCount"
                        )
                    )
                } else {
                    countingDisabledReason = "too_many_signals_ahead:$dbCount"
                    diagCandidates.add(
                        ReferenceCandidateDiagnostic(
                            kind = "traffic_light",
                            label = "signal#$dbCount",
                            distanceMeters = distToManeuver,
                            accepted = false,
                            reason = countingDisabledReason
                        )
                    )
                }
            }
        }

        // 2. Stop sign on our approach at the maneuver
        val stopAtManeuver = findStopSignAtManeuver(maneuverProgress, maneuverPoint)
        val stopRef = stopAtManeuver?.let {
            diagCandidates.add(
                ReferenceCandidateDiagnostic(
                    kind = "stop_sign",
                    label = if (it.isAllWay) "all_way_stop" else "stop_sign",
                    distanceMeters = abs(it.progressMeters - maneuverProgress),
                    accepted = signalRef == null,
                    reason = if (signalRef == null) "selected_stop_sign" else "lower_priority_than_signal"
                )
            )
            ManeuverReference.StopSign(
                stopLocation = it.location,
                stopProgressMeters = it.progressMeters,
                isAllWay = it.isAllWay
            )
        }

        // 3. Landmark near maneuver (only evaluated in city)
        val landmarkResolution = LandmarkReferenceResolver.resolve(
            route = route,
            maneuver = maneuver,
            maneuverProgressMeters = maneuverProgress,
            nearbyPlaces = nearbyPlaces,
            speedMps = speedMps,
            isHighway = isHighway
        )
        diagCandidates.addAll(landmarkResolution.diagnostics)
        val landmarkRef = landmarkResolution.selected

        val chosen: ManeuverReference? = when {
            signalRef != null -> signalRef
            stopRef != null -> stopRef
            landmarkRef != null -> landmarkRef
            else -> null
        }

        val chosenSummary = when (chosen) {
            is ManeuverReference.TrafficLight -> "traffic_light#${chosen.ordinal}"
            is ManeuverReference.StopSign -> if (chosen.isAllWay) "stop_sign(all_way)" else "stop_sign"
            is ManeuverReference.Landmark -> "landmark:${chosen.displayName}(${chosen.placement.name.lowercase()})"
            null -> "none"
        }

        val diag = ManeuverReferenceDiagnostics(
            maneuverIndex = maneuver.index,
            maneuverStreet = street,
            chosenSummary = chosenSummary,
            signalCountingDisabledReason = countingDisabledReason,
            candidates = rejectedSignalReasons + diagCandidates
        )
        return ManeuverReferenceResolution(chosen, if (chosen is ManeuverReference.TrafficLight) countedSignals else emptyList(), diag)
    }

    companion object {
        const val CORRIDOR_MAX_LATERAL_M = 12.0
        const val JUNCTION_MAX_DISTANCE_M = 20.0
        const val AT_MANEUVER_RADIUS_METERS = 18.0
        const val SIGNAL_DEDUP_METERS = 25.0
        const val SIGNAL_PASSED_MARGIN_M = 6.0
        const val MAX_COUNTED_SIGNALS = 3
        const val REFERENCE_CUE_MAX_DISTANCE_M = 400.0
        private const val DIRECTION_MAX_DIFF_DEG = 50.0

        fun build(
            route: OfflineRoute,
            dbHazards: List<RoadHazardPoint>,
            intersectingRoadPoints: List<LatLon> = emptyList()
        ): RouteReferencePoints {
            if (route.shape.size < 2) {
                return RouteReferencePoints(route.id, emptyList(), emptyList(), emptyList(), emptyList())
            }
            val geoIndex = route.geoIndex
            val maneuverPoints = route.maneuvers.map { m ->
                val idx = m.beginShapeIndex.coerceIn(0, route.shape.lastIndex)
                route.shape[idx] to geoIndex.vertexProgressMeters(idx)
            }
            val junctionPoints = ArrayList<LatLon>(route.junctionShapeIndices.size + intersectingRoadPoints.size)
            route.junctionShapeIndices.forEach { idx ->
                route.shape.getOrNull(idx)?.let { junctionPoints.add(it) }
            }
            junctionPoints.addAll(intersectingRoadPoints)
            val hasJunctionDataset = junctionPoints.isNotEmpty()

            val rawSignals = mutableListOf<OnRouteSignal>()
            val rawStops = mutableListOf<OnRouteStopSign>()
            val rejected = mutableListOf<ReferenceCandidateDiagnostic>()

            for (hazard in dbHazards) {
                val typeLower = hazard.type.lowercase()
                val labelLower = hazard.label.lowercase()
                val isSignal = typeLower == "traffic_signals" || typeLower == "traffic_light" ||
                    typeLower == "crossing_traffic_signals"
                val isStop = typeLower == "stop" || typeLower == "stop_sign"
                if (!isSignal && !isStop) continue

                val proj = projectOntoRoute(route, hazard.lat, hazard.lon, hazard.directionDegrees?.toDouble())
                    ?: continue
                if (proj.lateralMeters > CORRIDOR_MAX_LATERAL_M) continue

                if (isSignal) {
                    if (isMidBlockPedestrianCrossing(typeLower, labelLower, hazard.osmId)) {
                        rejected.add(
                            ReferenceCandidateDiagnostic(
                                kind = "traffic_light",
                                label = hazard.label.ifBlank { hazard.type },
                                distanceMeters = proj.progressMeters,
                                accepted = false,
                                reason = "mid_block_pedestrian_crossing"
                            )
                        )
                        continue
                    }
                    val sigLoc = LatLon(hazard.lat, hazard.lon)
                    val nearManeuver = maneuverPoints.any { (mp, mProg) ->
                        abs(mProg - proj.progressMeters) <= AT_MANEUVER_RADIUS_METERS ||
                            GeoMath.haversineMeters(sigLoc, mp) <= AT_MANEUVER_RADIUS_METERS
                    }
                    val nearJunction = !hasJunctionDataset || nearManeuver || junctionPoints.any { jp ->
                        GeoMath.haversineMeters(sigLoc, jp) <= JUNCTION_MAX_DISTANCE_M
                    }
                    if (!nearJunction) {
                        rejected.add(
                            ReferenceCandidateDiagnostic(
                                kind = "traffic_light",
                                label = hazard.label.ifBlank { "signal_${hazard.id}" },
                                distanceMeters = proj.progressMeters,
                                accepted = false,
                                reason = "no_junction_within_20m"
                            )
                        )
                        continue
                    }
                    rawSignals.add(
                        OnRouteSignal(
                            id = hazard.id,
                            location = sigLoc,
                            progressMeters = proj.progressMeters,
                            lateralMeters = proj.lateralMeters,
                            segmentIndex = proj.segmentIndex,
                            isAtRealJunction = true
                        )
                    )
                } else {
                    val isAllWay = labelLower.contains("all_way") || labelLower.contains("all-way") ||
                        labelLower.contains("4-way") || labelLower.contains("4 way") ||
                        labelLower.contains("four-way") || labelLower.contains("all way")
                    rawStops.add(
                        OnRouteStopSign(
                            id = hazard.id,
                            location = LatLon(hazard.lat, hazard.lon),
                            progressMeters = proj.progressMeters,
                            lateralMeters = proj.lateralMeters,
                            segmentIndex = proj.segmentIndex,
                            isAllWay = isAllWay
                        )
                    )
                }
            }

            val dedupSignals = deduplicateSignals(rawSignals)
            val dedupStops = deduplicateStops(rawStops)
            val valhallaSignals = deduplicateProgresses(
                route.valhallaTrafficSignalShapeIndices
                    .mapNotNull { idx -> idx.takeIf { it in route.shape.indices }?.let { geoIndex.vertexProgressMeters(it) } }
                    .sorted()
            )
            return RouteReferencePoints(route.id, dedupSignals, dedupStops, valhallaSignals, rejected)
        }

        private fun isMidBlockPedestrianCrossing(typeLower: String, labelLower: String, osmId: String?): Boolean {
            if (typeLower.contains("crossing") || typeLower.contains("pedestrian")) return true
            if (labelLower.contains("crossing=traffic_signals") || labelLower.contains("crossing") ||
                labelLower.contains("pedestrian") || labelLower.contains("hawk") || labelLower.contains("pelican")
            ) return true
            if (osmId != null && osmId.lowercase().contains("crossing")) return true
            return false
        }

        private fun deduplicateSignals(raw: List<OnRouteSignal>): List<OnRouteSignal> {
            if (raw.size <= 1) return raw
            val sorted = raw.sortedBy { it.progressMeters }
            val out = ArrayList<OnRouteSignal>(sorted.size)
            for (item in sorted) {
                val prev = out.lastOrNull()
                if (prev != null && abs(item.progressMeters - prev.progressMeters) <= SIGNAL_DEDUP_METERS) {
                    if (item.lateralMeters < prev.lateralMeters) out[out.lastIndex] = item
                } else {
                    out.add(item)
                }
            }
            return out
        }

        private fun deduplicateStops(raw: List<OnRouteStopSign>): List<OnRouteStopSign> {
            if (raw.size <= 1) return raw
            val sorted = raw.sortedBy { it.progressMeters }
            val out = ArrayList<OnRouteStopSign>(sorted.size)
            for (item in sorted) {
                val prev = out.lastOrNull()
                if (prev != null && abs(item.progressMeters - prev.progressMeters) <= SIGNAL_DEDUP_METERS) {
                    if (item.isAllWay && !prev.isAllWay) out[out.lastIndex] = item
                    else if (item.lateralMeters < prev.lateralMeters && prev.isAllWay == item.isAllWay) out[out.lastIndex] = item
                } else {
                    out.add(item)
                }
            }
            return out
        }

        private fun deduplicateProgresses(sorted: List<Double>): List<Double> {
            if (sorted.size <= 1) return sorted
            val out = ArrayList<Double>(sorted.size)
            for (p in sorted) {
                if (out.isEmpty() || abs(p - out.last()) > SIGNAL_DEDUP_METERS) out.add(p)
            }
            return out
        }

        private data class RouteProj(val segmentIndex: Int, val progressMeters: Double, val lateralMeters: Double)

        private fun projectOntoRoute(
            route: OfflineRoute,
            lat: Double,
            lon: Double,
            directionDeg: Double?
        ): RouteProj? {
            val shape = route.shape
            val cumDist = route.geoIndex.cumulativeDistanceMeters
            var best: RouteProj? = null
            val target = LatLon(lat, lon)
            for (i in 0 until shape.lastIndex) {
                val a = shape[i]
                val b = shape[i + 1]
                val bearing = GeoMath.initialBearingDegrees(a, b)
                if (directionDeg != null && directionDeg.isFinite() &&
                    GeoMath.angleDiffDegrees(directionDeg, bearing) > DIRECTION_MAX_DIFF_DEG
                ) continue
                val localB = GeoMath.toLocalEastNorth(a, b)
                val localP = GeoMath.toLocalEastNorth(a, target)
                val lenSq = localB.eastMeters * localB.eastMeters + localB.northMeters * localB.northMeters
                val t = if (lenSq > 1e-9) {
                    ((localP.eastMeters * localB.eastMeters + localP.northMeters * localB.northMeters) / lenSq).coerceIn(0.0, 1.0)
                } else 0.0
                val dx = localP.eastMeters - t * localB.eastMeters
                val dy = localP.northMeters - t * localB.northMeters
                val lateral = sqrt(dx * dx + dy * dy)
                if (best == null || lateral < best.lateralMeters) {
                    val segLen = cumDist[i + 1] - cumDist[i]
                    best = RouteProj(i, cumDist[i] + segLen * t, lateral)
                }
            }
            return best
        }
    }
}


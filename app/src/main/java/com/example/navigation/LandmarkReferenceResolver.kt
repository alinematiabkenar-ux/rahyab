package com.example.navigation

import com.example.data.search.PlaceSearchResult
import kotlin.math.abs
import kotlin.math.hypot

data class LandmarkResolutionResult(
    val selected: ManeuverReference.Landmark?,
    val diagnostics: List<ReferenceCandidateDiagnostic>
)

/**
 * L2: Selects a single unambiguous visual landmark from offline `places` near a city maneuver.
 *
 * Rules:
 * - City only (`speed < 20 m/s` and road class not motorway/trunk).
 * - Within `35 m` of the maneuver point, along-route relative position in `[-60 m, +15 m]`.
 * - On the turn side or at the corner.
 * - Restricted to 14 clearly visible categories; known brands & higher popularity preferred.
 * - Rejected if another place of the same category or same brand lies within `120 m` along the route.
 */
object LandmarkReferenceResolver {

    const val MAX_DISTANCE_FROM_MANEUVER_M = 35.0
    const val MIN_ALONG_ROUTE_REL_M = -60.0
    const val MAX_ALONG_ROUTE_REL_M = 15.0
    const val AMBIGUITY_WINDOW_ALONG_M = 120.0
    const val CORNER_THRESHOLD_BEFORE_M = -8.0
    const val CORNER_LATERAL_TOLERANCE_M = 18.0
    const val CITY_MAX_SPEED_MPS = 20.0f

    private val HIGHWAY_ROAD_CLASSES = setOf("motorway", "trunk", "motorway_link", "trunk_link")

    private val KNOWN_BRANDS = setOf(
        "shell", "chevron", "arco", "76", "exxon", "mobil", "bp", "sinclair", "maverik", "valero", "texaco", "phillips 66",
        "mcdonald's", "mcdonalds", "burger king", "wendy's", "wendys", "taco bell", "subway", "chick-fil-a", "kfc", "dairy queen", "in-n-out", "jack in the box", "carl's jr", "popeyes", "chipotle", "panda express",
        "starbucks", "dutch bros", "peet's", "dunkin", "dunkin'",
        "walgreens", "cvs", "rite aid",
        "safeway", "fred meyer", "kroger", "albertsons", "trader joe's", "whole foods", "walmart", "target", "costco", "winco", "grocery outlet", "market of choice",
        "7-eleven", "circle k", "plaid pantry", "ampm",
        "chase", "bank of america", "wells fargo", "u.s. bank", "us bank", "umpqua", "keybank", "citibank", "pnc",
        "hilton", "marriott", "holiday inn", "best western", "hyatt", "hampton inn", "la quinta", "motel 6"
    )

    fun isCityRoadAllowed(
        maneuver: RouteManeuver,
        approachRoadClass: String?,
        speedMps: Float,
        isHighway: Boolean
    ): Boolean {
        if (isHighway || speedMps >= CITY_MAX_SPEED_MPS) return false
        if (maneuver.isHighwayRoad || maneuver.isHighwayExitOrSplit) return false
        val rc = approachRoadClass?.trim()?.lowercase().orEmpty()
        if (rc in HIGHWAY_ROAD_CLASSES) return false
        return true
    }

    fun normalizeCategoryKey(rawCategory: String, name: String = "", brand: String = ""): String? {
        val cat = rawCategory.trim().lowercase()
        val combined = "$cat ${name.lowercase()} ${brand.lowercase()}"
        return when {
            cat.contains("fuel") || cat.contains("gas_station") || cat.contains("gas station") || cat == "gas" -> "fuel"
            cat.contains("fast_food") || cat.contains("fast food") -> "fast_food"
            cat.contains("coffee") || cat.contains("cafe") -> "coffee"
            cat.contains("restaurant") || cat.contains("diner") || cat.contains("pizza") || cat.contains("burger") -> "restaurant"
            cat.contains("pharmacy") || cat.contains("drugstore") -> "pharmacy"
            cat.contains("supermarket") || cat.contains("grocery") -> "supermarket"
            cat.contains("convenience") -> "convenience"
            cat.contains("bank") || cat.contains("credit_union") -> "bank"
            cat.contains("hotel") || cat.contains("motel") || cat.contains("inn") -> "hotel"
            cat.contains("car_wash") || cat.contains("car wash") -> "car_wash"
            cat.contains("school") || cat.contains("university") || cat.contains("college") -> "school"
            cat.contains("hospital") || cat.contains("clinic") || cat.contains("medical") -> "hospital"
            cat.contains("church") || cat.contains("place_of_worship") || cat.contains("mosque") || cat.contains("temple") -> "church"
            cat.contains("park") && !cat.contains("parking") -> "park"
            combined.contains("shell") || combined.contains("chevron") || combined.contains("arco") -> "fuel"
            combined.contains("starbucks") || combined.contains("dutch bros") -> "coffee"
            combined.contains("walgreens") || combined.contains("cvs") -> "pharmacy"
            else -> null
        }
    }

    fun isKnownBrand(brand: String, name: String): Boolean {
        val b = brand.trim().lowercase()
        val n = name.trim().lowercase()
        if (b.isNotEmpty() && KNOWN_BRANDS.any { b == it || b.contains(it) }) return true
        return KNOWN_BRANDS.any { n == it || n.startsWith("$it ") || n.contains(" $it ") || n.endsWith(" $it") }
    }

    fun resolve(
        route: OfflineRoute,
        maneuver: RouteManeuver,
        maneuverProgressMeters: Double,
        nearbyPlaces: List<PlaceSearchResult>,
        speedMps: Float,
        isHighway: Boolean
    ): LandmarkResolutionResult {
        if (route.shape.size < 2 || nearbyPlaces.isEmpty()) {
            return LandmarkResolutionResult(null, emptyList())
        }
        val pivotIdx = maneuver.beginShapeIndex.coerceIn(0, route.shape.lastIndex)
        val approachRoadClass = route.roadClassByShapeIndex[(pivotIdx - 1).coerceAtLeast(0)]
            ?: route.roadClassByShapeIndex[pivotIdx]
        if (!isCityRoadAllowed(maneuver, approachRoadClass, speedMps, isHighway)) {
            return LandmarkResolutionResult(
                null,
                listOf(ReferenceCandidateDiagnostic("landmark", "gate", 0.0, false, "highway_or_high_speed"))
            )
        }
        val maneuverPoint = route.shape[pivotIdx]
        val diagnostics = ArrayList<ReferenceCandidateDiagnostic>()

        data class ProjectedPlace(
            val place: PlaceSearchResult,
            val categoryKey: String,
            val normalizedBrand: String,
            val distFromManeuver: Double,
            val alongRelMeters: Double,
            val signedRightMeters: Double,
            val score: Double
        )

        val projectedAllAllowed = ArrayList<ProjectedPlace>()
        for (place in nearbyPlaces) {
            val catKey = normalizeCategoryKey(place.category, place.name, place.brand) ?: continue
            val displayName = place.brand.ifBlank { place.name }.trim()
            if (displayName.isBlank()) continue
            val proj = projectPlaceNearManeuver(route, pivotIdx, maneuverProgressMeters, place.lat, place.lon) ?: continue
            val distToManeuver = GeoMath.haversineMeters(maneuverPoint, LatLon(place.lat, place.lon))
            val normBrand = place.brand.trim().lowercase().ifBlank {
                KNOWN_BRANDS.firstOrNull { place.name.lowercase().contains(it) }.orEmpty()
            }
            val knownBrand = isKnownBrand(place.brand, place.name)
            val popularityScore = place.relevanceScore.coerceIn(0.0, 200.0)
            val closenessScore = (MAX_DISTANCE_FROM_MANEUVER_M - distToManeuver).coerceAtLeast(0.0)
            val totalScore = (if (knownBrand) 120.0 else 0.0) + popularityScore + closenessScore
            projectedAllAllowed.add(
                ProjectedPlace(
                    place = place,
                    categoryKey = catKey,
                    normalizedBrand = normBrand,
                    distFromManeuver = distToManeuver,
                    alongRelMeters = proj.alongRelMeters,
                    signedRightMeters = proj.signedRightMeters,
                    score = totalScore
                )
            )
        }

        val eligible = ArrayList<ProjectedPlace>()
        for (cand in projectedAllAllowed) {
            val label = cand.place.brand.ifBlank { cand.place.name }
            if (cand.distFromManeuver > MAX_DISTANCE_FROM_MANEUVER_M) {
                continue
            }
            if (cand.alongRelMeters < MIN_ALONG_ROUTE_REL_M || cand.alongRelMeters > MAX_ALONG_ROUTE_REL_M) {
                diagnostics.add(ReferenceCandidateDiagnostic("landmark", label, cand.distFromManeuver, false, "outside_along_route_window"))
                continue
            }
            if (!isOnTurnSideOrCorner(maneuver.type, cand.signedRightMeters, cand.alongRelMeters, cand.distFromManeuver)) {
                diagnostics.add(ReferenceCandidateDiagnostic("landmark", label, cand.distFromManeuver, false, "wrong_side_of_road"))
                continue
            }
            val ambiguous = projectedAllAllowed.any { other ->
                other.place.id != cand.place.id &&
                    GeoMath.haversineMeters(cand.place.lat, cand.place.lon, other.place.lat, other.place.lon) > 8.0 &&
                    abs(other.alongRelMeters) <= AMBIGUITY_WINDOW_ALONG_M &&
                    (other.categoryKey == cand.categoryKey ||
                        (cand.normalizedBrand.isNotEmpty() && other.normalizedBrand == cand.normalizedBrand))
            }
            if (ambiguous) {
                diagnostics.add(ReferenceCandidateDiagnostic("landmark", label, cand.distFromManeuver, false, "ambiguous_within_120m"))
                continue
            }
            eligible.add(cand)
        }

        val winner = eligible.maxByOrNull { it.score } ?: return LandmarkResolutionResult(null, diagnostics)
        for (cand in eligible) {
            val label = cand.place.brand.ifBlank { cand.place.name }
            diagnostics.add(
                ReferenceCandidateDiagnostic(
                    kind = "landmark",
                    label = label,
                    distanceMeters = cand.distFromManeuver,
                    accepted = cand.place.id == winner.place.id,
                    reason = if (cand.place.id == winner.place.id) "selected_score_${winner.score.toInt()}" else "lower_rank"
                )
            )
        }

        val placement = if (winner.alongRelMeters < CORNER_THRESHOLD_BEFORE_M) {
            LandmarkPlacement.BEFORE_TURN
        } else {
            LandmarkPlacement.AT_CORNER
        }
        val landmark = ManeuverReference.Landmark(
            placeId = winner.place.id,
            displayName = winner.place.brand.ifBlank { winner.place.name }.trim(),
            brand = winner.place.brand.trim(),
            categoryKey = winner.categoryKey,
            placement = placement,
            location = LatLon(winner.place.lat, winner.place.lon),
            alongRouteProgressMeters = maneuverProgressMeters + winner.alongRelMeters
        )
        return LandmarkResolutionResult(landmark, diagnostics)
    }

    private fun isOnTurnSideOrCorner(
        maneuverType: ManeuverType,
        signedRightMeters: Double,
        alongRelMeters: Double,
        distFromManeuver: Double
    ): Boolean {
        val isAtCorner = alongRelMeters >= CORNER_THRESHOLD_BEFORE_M && distFromManeuver <= CORNER_LATERAL_TOLERANCE_M
        if (isAtCorner) return true
        return when (maneuverType) {
            ManeuverType.RIGHT, ManeuverType.SHARP_RIGHT, ManeuverType.SLIGHT_RIGHT -> signedRightMeters >= -4.0
            ManeuverType.LEFT, ManeuverType.SHARP_LEFT, ManeuverType.SLIGHT_LEFT, ManeuverType.U_TURN_LEFT -> signedRightMeters <= 4.0
            else -> abs(signedRightMeters) <= MAX_DISTANCE_FROM_MANEUVER_M
        }
    }

    private data class PlaceProj(val alongRelMeters: Double, val signedRightMeters: Double, val lateralMeters: Double)

    private fun projectPlaceNearManeuver(
        route: OfflineRoute,
        pivotIdx: Int,
        maneuverProgress: Double,
        lat: Double,
        lon: Double
    ): PlaceProj? {
        val geoIndex = route.geoIndex
        val shape = route.shape
        val cumDist = geoIndex.cumulativeDistanceMeters
        val range = geoIndex.segmentRangeForProgressWindow(
            minProgressMeters = (maneuverProgress - AMBIGUITY_WINDOW_ALONG_M - 30.0).coerceAtLeast(0.0),
            maxProgressMeters = maneuverProgress + AMBIGUITY_WINDOW_ALONG_M + 30.0
        )
        val target = LatLon(lat, lon)
        var best: PlaceProj? = null
        for (i in range) {
            if (i >= shape.lastIndex) break
            val a = shape[i]
            val b = shape[i + 1]
            val localB = GeoMath.toLocalEastNorth(a, b)
            val localP = GeoMath.toLocalEastNorth(a, target)
            val lenSq = localB.eastMeters * localB.eastMeters + localB.northMeters * localB.northMeters
            if (lenSq <= 1e-9) continue
            val t = ((localP.eastMeters * localB.eastMeters + localP.northMeters * localB.northMeters) / lenSq).coerceIn(0.0, 1.0)
            val projE = t * localB.eastMeters
            val projN = t * localB.northMeters
            val errE = localP.eastMeters - projE
            val errN = localP.northMeters - projN
            val lateral = hypot(errE, errN)
            val segLenXY = hypot(localB.eastMeters, localB.northMeters).coerceAtLeast(1e-6)
            // Right-hand perpendicular vector in East-North frame is (+N, -E)
            val signedRight = (errE * localB.northMeters - errN * localB.eastMeters) / segLenXY
            val segLen = cumDist[i + 1] - cumDist[i]
            val alongRel = (cumDist[i] + segLen * t) - maneuverProgress
            if (best == null || lateral < best.lateralMeters) {
                best = PlaceProj(alongRel, signedRight, lateral)
            }
        }
        return best
    }
}

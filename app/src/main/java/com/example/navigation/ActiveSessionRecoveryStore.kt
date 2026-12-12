package com.example.navigation

import android.content.Context
import com.example.data.search.PlaceSearchResult

/**
 * Minimal persisted active-trip metadata for safe post-process-kill recovery (DRIVE-READY D12).
 *
 * Stores ONLY destination metadata and monotonic/wall timestamps — never raw GPS trails or
 * credentials. Rejects stale, expired, invalid, or already-arrived trips automatically so
 * RahYab never unexpectedly resumes an old drive.
 */
data class RecoverableTripSnapshot(
    val destinationId: String,
    val destinationName: String,
    val destinationAddress: String,
    val destLat: Double,
    val destLon: Double,
    val travelMode: TravelMode = TravelMode.DRIVE,
    val routingPackCode: String? = null,
    val startedAtMs: Long,
    val lastActiveAtMs: Long
) {
    fun toPlaceSearchResult(referenceLoc: LatLon? = null): PlaceSearchResult {
        val dist = if (referenceLoc != null) {
            GeoMath.haversineMeters(referenceLoc.lat, referenceLoc.lon, destLat, destLon)
        } else 0.0
        return PlaceSearchResult(
            id = destinationId.ifBlank { "recovered_dest" },
            name = destinationName,
            brand = "",
            category = "",
            address = destinationAddress,
            city = "",
            stateCode = routingPackCode.orEmpty(),
            postcode = "",
            lat = destLat,
            lon = destLon,
            distanceMeters = dist,
            relevanceScore = 1.0,
            source = "recovered_trip"
        )
    }
}

sealed class TripRecoveryValidation {
    data class Valid(val snapshot: RecoverableTripSnapshot) : TripRecoveryValidation()
    data class Rejected(val reason: String) : TripRecoveryValidation()
}

class ActiveSessionRecoveryStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun saveActiveTrip(snapshot: RecoverableTripSnapshot) {
        if (!LocationTracker.isValidCoordinate(snapshot.destLat, snapshot.destLon)) return
        prefs.edit()
            .putString(KEY_DEST_ID, snapshot.destinationId)
            .putString(KEY_DEST_NAME, snapshot.destinationName)
            .putString(KEY_DEST_ADDR, snapshot.destinationAddress)
            .putString(KEY_DEST_LAT, snapshot.destLat.toString())
            .putString(KEY_DEST_LON, snapshot.destLon.toString())
            .putString(KEY_TRAVEL_MODE, snapshot.travelMode.name)
            .putString(KEY_PACK_CODE, snapshot.routingPackCode.orEmpty())
            .putLong(KEY_STARTED_AT, snapshot.startedAtMs)
            .putLong(KEY_LAST_ACTIVE_AT, snapshot.lastActiveAtMs)
            .apply()
    }

    fun touchActiveTrip(nowMs: Long = System.currentTimeMillis()) {
        if (!prefs.contains(KEY_LAST_ACTIVE_AT)) return
        prefs.edit().putLong(KEY_LAST_ACTIVE_AT, nowMs).apply()
    }

    fun clearActiveTrip() {
        prefs.edit().clear().apply()
    }

    fun readRawSnapshot(): RecoverableTripSnapshot? {
        if (!prefs.contains(KEY_DEST_LAT) || !prefs.contains(KEY_DEST_LON)) return null
        val lat = prefs.getString(KEY_DEST_LAT, null)?.toDoubleOrNull() ?: return null
        val lon = prefs.getString(KEY_DEST_LON, null)?.toDoubleOrNull() ?: return null
        val modeName = prefs.getString(KEY_TRAVEL_MODE, TravelMode.DRIVE.name) ?: TravelMode.DRIVE.name
        val mode = runCatching { TravelMode.valueOf(modeName) }.getOrDefault(TravelMode.DRIVE)
        return RecoverableTripSnapshot(
            destinationId = prefs.getString(KEY_DEST_ID, "").orEmpty(),
            destinationName = prefs.getString(KEY_DEST_NAME, "").orEmpty(),
            destinationAddress = prefs.getString(KEY_DEST_ADDR, "").orEmpty(),
            destLat = lat,
            destLon = lon,
            travelMode = mode,
            routingPackCode = prefs.getString(KEY_PACK_CODE, "")?.takeIf { it.isNotBlank() },
            startedAtMs = prefs.getLong(KEY_STARTED_AT, 0L),
            lastActiveAtMs = prefs.getLong(KEY_LAST_ACTIVE_AT, 0L)
        )
    }

    fun loadValidRecoverableTrip(
        currentLoc: LatLon? = null,
        nowMs: Long = System.currentTimeMillis()
    ): TripRecoveryValidation {
        val raw = readRawSnapshot() ?: return TripRecoveryValidation.Rejected("no_saved_trip")
        val verdict = validate(raw, currentLoc, nowMs)
        if (verdict is TripRecoveryValidation.Rejected) {
            clearActiveTrip()
        }
        return verdict
    }

    companion object {
        private const val PREFS_NAME = "rahyab_active_trip_recovery"
        private const val KEY_DEST_ID = "dest_id"
        private const val KEY_DEST_NAME = "dest_name"
        private const val KEY_DEST_ADDR = "dest_addr"
        private const val KEY_DEST_LAT = "dest_lat"
        private const val KEY_DEST_LON = "dest_lon"
        private const val KEY_TRAVEL_MODE = "travel_mode"
        private const val KEY_PACK_CODE = "pack_code"
        private const val KEY_STARTED_AT = "started_at_ms"
        private const val KEY_LAST_ACTIVE_AT = "last_active_at_ms"

        const val MAX_SESSION_AGE_MS = 2 * 60 * 60_000L
        const val MAX_FUTURE_SKEW_MS = 60_000L
        const val ALREADY_ARRIVED_RADIUS_METERS = 80.0
        const val MAX_RECOVERY_DISTANCE_METERS = 1_500_000.0

        fun validate(
            snapshot: RecoverableTripSnapshot,
            currentLoc: LatLon? = null,
            nowMs: Long = System.currentTimeMillis()
        ): TripRecoveryValidation {
            if (!LocationTracker.isValidCoordinate(snapshot.destLat, snapshot.destLon)) {
                return TripRecoveryValidation.Rejected("invalid_destination_coordinates")
            }
            if (snapshot.destinationName.isBlank() && snapshot.destinationAddress.isBlank()) {
                return TripRecoveryValidation.Rejected("empty_destination_metadata")
            }
            if (snapshot.lastActiveAtMs <= 0L) {
                return TripRecoveryValidation.Rejected("missing_timestamp")
            }
            if (snapshot.lastActiveAtMs > nowMs + MAX_FUTURE_SKEW_MS) {
                return TripRecoveryValidation.Rejected("future_timestamp_skew")
            }
            val ageMs = nowMs - snapshot.lastActiveAtMs
            if (ageMs > MAX_SESSION_AGE_MS) {
                return TripRecoveryValidation.Rejected("session_expired")
            }
            if (currentLoc != null && LocationTracker.isValidCoordinate(currentLoc.lat, currentLoc.lon)) {
                val distMeters = GeoMath.haversineMeters(
                    currentLoc.lat, currentLoc.lon, snapshot.destLat, snapshot.destLon
                )
                if (distMeters <= ALREADY_ARRIVED_RADIUS_METERS) {
                    return TripRecoveryValidation.Rejected("already_near_destination")
                }
                if (distMeters > MAX_RECOVERY_DISTANCE_METERS) {
                    return TripRecoveryValidation.Rejected("destination_too_far")
                }
            }
            return TripRecoveryValidation.Valid(snapshot)
        }
    }
}

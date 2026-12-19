package com.example.data.packs

import com.example.navigation.LatLon
import java.io.File
import java.time.Instant

/**
 * Explicit access designation statuses for optional offline Outdoor & Forest pilot data.
 * Never infers motor access from road presence or public land ownership.
 */
enum class OutdoorAccessStatus(val dbValue: String) {
    MOTOR_DESIGNATED_YEARLONG("motor_designated_yearlong"),
    MOTOR_DESIGNATED_SEASONAL("motor_designated_seasonal"),
    LIMITED_MOTORIZED("limited_motorized"),
    NON_MOTORIZED("non_motorized"),
    NON_MECHANIZED("non_mechanized"),
    TEMPORARY_CLOSURE_NOTICE("temporary_closure_notice"),
    UNKNOWN_ACCESS("unknown_access");

    companion object {
        fun fromDbValue(raw: String?): OutdoorAccessStatus {
            val norm = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.dbValue == norm } ?: UNKNOWN_ACCESS
        }
    }
}

enum class OutdoorFeatureKind(val dbValue: String) {
    FOREST_ROAD("forest_road"),
    MVUM_TRAIL("mvum_trail"),
    NFS_TRAIL("nfs_trail"),
    BLM_ROAD("blm_road"),
    BLM_TRAIL("blm_trail"),
    RECREATION_SITE("recreation_site"),
    TRAILHEAD("trailhead"),
    ADMIN_BOUNDARY("admin_boundary");

    companion object {
        fun fromDbValue(raw: String?): OutdoorFeatureKind? {
            val norm = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.dbValue == norm }
        }
    }
}

data class OutdoorSampleArea(
    val zoneId: String,
    val labelEn: String,
    val labelFa: String,
    val minLon: Double,
    val minLat: Double,
    val maxLon: Double,
    val maxLat: Double,
    val isSample: Boolean = true
) {
    fun containsPoint(lat: Double, lon: Double): Boolean =
        lat in minLat..maxLat && lon in minLon..maxLon

    fun intersectsBounds(qMinLat: Double, qMaxLat: Double, qMinLon: Double, qMaxLon: Double): Boolean =
        qMaxLon >= minLon && qMinLon <= maxLon && qMaxLat >= minLat && qMinLat <= maxLat
}

data class OutdoorSourceInfo(
    val sourceId: String,
    val agency: String,
    val serviceUrl: String,
    val layerId: Int?,
    val layerName: String,
    val license: String,
    val termsUrl: String,
    val attribution: String,
    val retrievedAtUtc: String,
    val sourceDate: String,
    val recordsDownloaded: Int,
    val recordsAccepted: Int,
    val recordsRejected: Int,
    val status: String,
    val exclusionReason: String
)

data class OutdoorFeatureRecord(
    val id: Long,
    val sourceId: String,
    val sourceFeatureId: String,
    val globalId: String,
    val featureKind: OutdoorFeatureKind,
    val name: String,
    val routeRef: String,
    val accessStatus: OutdoorAccessStatus,
    val isMotorDesignated: Boolean?,
    val vehicleClasses: Map<String, String>,
    val seasonalRule: String,
    val surfaceType: String,
    val maintLevel: String,
    val ownerAgency: String,
    val districtName: String,
    val restrictionsText: String,
    val sourceDate: String,
    val sourceScale: String,
    val isAmbiguous: Boolean,
    val geomType: String,
    val geometryJson: String,
    val minLat: Double,
    val minLon: Double,
    val maxLat: Double,
    val maxLon: Double,
    val attribution: String
) {
    /**
     * Evaluate whether [vehicleClass] has a documented designation on this feature.
     * Unrecognized or unsupported vehicle classes strictly return [OutdoorAccessStatus.UNKNOWN_ACCESS].
     */
    fun evaluateAccessForVehicle(vehicleClass: String): OutdoorAccessStatus {
        val norm = vehicleClass.trim().lowercase()
        if (norm.isEmpty()) return OutdoorAccessStatus.UNKNOWN_ACCESS
        if (featureKind == OutdoorFeatureKind.ADMIN_BOUNDARY) return OutdoorAccessStatus.UNKNOWN_ACCESS
        if (accessStatus == OutdoorAccessStatus.TEMPORARY_CLOSURE_NOTICE) {
            return OutdoorAccessStatus.TEMPORARY_CLOSURE_NOTICE
        }
        val explicit = vehicleClasses[norm]?.lowercase()
        if (explicit != null) {
            return when {
                explicit.contains("closed") || explicit.contains("no") || explicit.contains("prohibited") ->
                    OutdoorAccessStatus.NON_MOTORIZED
                explicit.contains("open") || explicit.contains("allowed") || explicit.contains("yes") ->
                    accessStatus
                Regex("""\d{1,2}/\d{1,2}\s*-\s*\d{1,2}/\d{1,2}""").containsMatchIn(explicit) ->
                    OutdoorAccessStatus.MOTOR_DESIGNATED_SEASONAL
                else -> OutdoorAccessStatus.UNKNOWN_ACCESS
            }
        }
        // Only treat non-motorized / non-mechanized closures as definitively restrictive for motorized queries
        val isMotorQuery = norm in MOTOR_VEHICLE_CLASSES
        if (isMotorQuery && (accessStatus == OutdoorAccessStatus.NON_MOTORIZED || accessStatus == OutdoorAccessStatus.NON_MECHANIZED)) {
            return accessStatus
        }
        // Unsupported/missing vehicle class entry -> NEVER assume open!
        return OutdoorAccessStatus.UNKNOWN_ACCESS
    }

    fun centroid(): LatLon = LatLon((minLat + maxLat) / 2.0, (minLon + maxLon) / 2.0)

    companion object {
        private val MOTOR_VEHICLE_CLASSES = setOf(
            "passenger_vehicle", "high_clearance", "fourwd_gt50", "twowd_gt50",
            "atv", "motorcycle", "truck", "bus", "motorhome", "motorized",
            "e_bike_class1", "e_bike_class2", "e_bike_class3"
        )
    }
}

data class OutdoorPackCatalogEntry(
    val packId: String,
    val regionId: String,
    val titleEn: String,
    val titleFa: String,
    val previewSizeBytes: Long,
    val isSample: Boolean = true,
    val sampleNoteEn: String,
    val sampleNoteFa: String
)

data class InstalledOutdoorPack(
    val packId: String,
    val regionId: String,
    val file: File,
    val schemaVersion: String,
    val buildVersion: String,
    val builtAtUtc: String,
    val expiresAtUtc: String,
    val isSample: Boolean,
    val sampleLabelEn: String,
    val sampleLabelFa: String,
    val disclaimerEn: String,
    val disclaimerFa: String,
    val sizeBytes: Long,
    val featureCount: Int,
    val sampleAreas: List<OutdoorSampleArea>,
    val sources: List<OutdoorSourceInfo>
) {
    fun isExpired(nowEpochMs: Long = System.currentTimeMillis()): Boolean {
        if (expiresAtUtc.isBlank()) return true
        val expiryMs = runCatching { Instant.parse(expiresAtUtc).toEpochMilli() }.getOrNull() ?: return true
        return nowEpochMs >= expiryMs
    }

    fun containsPoint(lat: Double, lon: Double): Boolean =
        sampleAreas.any { it.containsPoint(lat, lon) }

    fun intersectsBounds(minLat: Double, maxLat: Double, minLon: Double, maxLon: Double): Boolean =
        sampleAreas.any { it.intersectsBounds(minLat, maxLat, minLon, maxLon) }

    fun includedSources(): List<OutdoorSourceInfo> = sources.filter { it.status == "included" }
}

sealed interface OutdoorQueryOutcome {
    data object NoPackInstalled : OutdoorQueryOutcome
    data object OutsideSampleArea : OutdoorQueryOutcome
    data class Features(
        val pack: InstalledOutdoorPack,
        val items: List<OutdoorFeatureRecord>,
        val isExpired: Boolean,
        val wasCapped: Boolean
    ) : OutdoorQueryOutcome
}

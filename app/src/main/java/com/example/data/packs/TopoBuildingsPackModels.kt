package com.example.data.packs

import java.io.File

/**
 * Models for optional offline Oregon detail packs (TASK 06):
 * 1. Topography (`rahyab_topo_pilot_v1`) — contours, index elevation labels, EPQS validation samples.
 * 2. Building Detail (`rahyab_buildings_pilot_v1`) — footprints & building parts with explicit height provenance.
 */
data class DetailSampleArea(
    val zoneId: String,
    val labelEn: String,
    val labelFa: String,
    val minLon: Double,
    val minLat: Double,
    val maxLon: Double,
    val maxLat: Double
) {
    fun containsPoint(lat: Double, lon: Double): Boolean =
        lat in minLat..maxLat && lon in minLon..maxLon

    fun intersectsBounds(qMinLat: Double, qMaxLat: Double, qMinLon: Double, qMaxLon: Double): Boolean =
        qMaxLon >= minLon && qMinLon <= maxLon && qMaxLat >= minLat && qMinLat <= maxLat
}

data class DetailPackCatalogEntry(
    val packId: String,
    val regionId: String,
    val titleEn: String,
    val titleFa: String,
    val previewSizeBytes: Long,
    val isSample: Boolean = true,
    val sampleNoteEn: String,
    val sampleNoteFa: String
)

// ==================== Topography Models ====================

data class TopoSourceInfo(
    val sourceId: String,
    val agency: String,
    val serviceUrl: String,
    val layerId: Int?,
    val license: String,
    val attribution: String,
    val verticalDatum: String,
    val nativeUnits: String,
    val nativeResolution: String,
    val sourceDate: String,
    val retrievedAtUtc: String,
    val recordsAccepted: Int
)

data class TopoValidationSample(
    val sampleId: String,
    val label: String,
    val lat: Double,
    val lon: Double,
    val epqsElevFt: Double,
    val epqsElevM: Double,
    val nearestContourFt: Double?,
    val absDiffFt: Double?,
    val epqsAcqDate: String,
    val withinInterval: Boolean
)

data class TopoContourRecord(
    val id: Long,
    val sourceId: String,
    val sourceFeatureId: String,
    val elevationFt: Double,
    val elevationM: Double,
    val isIndex: Boolean,
    val isDepression: Boolean,
    val intervalFt: Int,
    val minZoom: Double,
    val nedResolutionM: Double?,
    val geomType: String,
    val geometryJson: String,
    val minLat: Double,
    val minLon: Double,
    val maxLat: Double,
    val maxLon: Double
)

data class InstalledTopoPack(
    val packId: String,
    val regionId: String,
    val file: File,
    val schemaVersion: String,
    val buildVersion: String,
    val builtAtUtc: String,
    val isSample: Boolean,
    val verticalDatum: String,
    val disclaimerEn: String,
    val disclaimerFa: String,
    val sizeBytes: Long,
    val contourCount: Int,
    val indexContourCount: Int,
    val sampleAreas: List<DetailSampleArea>,
    val sources: List<TopoSourceInfo>,
    val validationSamples: List<TopoValidationSample>
) {
    fun containsPoint(lat: Double, lon: Double): Boolean = sampleAreas.any { it.containsPoint(lat, lon) }
    fun intersectsBounds(minLat: Double, maxLat: Double, minLon: Double, maxLon: Double): Boolean =
        sampleAreas.any { it.intersectsBounds(minLat, maxLat, minLon, maxLon) }
}

sealed interface TopoQueryOutcome {
    data object NoPackInstalled : TopoQueryOutcome
    data object OutsideSampleArea : TopoQueryOutcome
    data class Contours(
        val pack: InstalledTopoPack,
        val items: List<TopoContourRecord>,
        val wasCapped: Boolean
    ) : TopoQueryOutcome
}

// ==================== Building Detail Models ====================

enum class BuildingHeightSource(val dbValue: String) {
    MEASURED_METERS("measured_meters"),
    MEASURED_PART_METERS("measured_part_meters"),
    ESTIMATED_FROM_FLOORS("estimated_from_floors"),
    MISSING("missing");

    val isMeasured: Boolean
        get() = this == MEASURED_METERS || this == MEASURED_PART_METERS

    companion object {
        fun fromDbValue(raw: String?): BuildingHeightSource {
            val norm = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.dbValue == norm } ?: MISSING
        }
    }
}

data class BuildingsSourceInfo(
    val sourceId: String,
    val provider: String,
    val serviceUrl: String,
    val releaseVersion: String,
    val license: String,
    val attribution: String,
    val retrievedAtUtc: String,
    val recordsAccepted: Int,
    val notes: String
)

data class BuildingDetailRecord(
    val id: Long,
    val sourceId: String,
    val sourceFeatureId: String,
    val parentBuildingId: String,
    val isPart: Boolean,
    val hasParts: Boolean,
    val name: String,
    val buildingClass: String,
    val ownerGroup: String,
    val floors: Int?,
    val heightM: Double?,
    val minHeightM: Double,
    val heightSource: BuildingHeightSource,
    val isEstimated: Boolean,
    val sourceDate: String,
    val geomType: String,
    val geometryJson: String,
    val minLat: Double,
    val minLon: Double,
    val maxLat: Double,
    val maxLon: Double
) {
    /** True only when a trustworthy non-null height exists (never fabricates a height for MISSING). */
    fun canExtrude3d(): Boolean =
        heightSource != BuildingHeightSource.MISSING && heightM != null && heightM > 0.0 && minHeightM < heightM
}

data class InstalledBuildingsPack(
    val packId: String,
    val regionId: String,
    val file: File,
    val schemaVersion: String,
    val buildVersion: String,
    val builtAtUtc: String,
    val isSample: Boolean,
    val disclaimerEn: String,
    val disclaimerFa: String,
    val sizeBytes: Long,
    val buildingCount: Int,
    val measuredCount: Int,
    val estimatedCount: Int,
    val missingCount: Int,
    val sampleAreas: List<DetailSampleArea>,
    val sources: List<BuildingsSourceInfo>
) {
    fun containsPoint(lat: Double, lon: Double): Boolean = sampleAreas.any { it.containsPoint(lat, lon) }
    fun intersectsBounds(minLat: Double, maxLat: Double, minLon: Double, maxLon: Double): Boolean =
        sampleAreas.any { it.intersectsBounds(minLat, maxLat, minLon, maxLon) }
}

sealed interface BuildingsQueryOutcome {
    data object NoPackInstalled : BuildingsQueryOutcome
    data object OutsideSampleArea : BuildingsQueryOutcome
    data class Buildings(
        val pack: InstalledBuildingsPack,
        val items: List<BuildingDetailRecord>,
        val wasCapped: Boolean
    ) : BuildingsQueryOutcome
}

package com.example.data.packs

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class AdvancedRoadPackPart(
    val partIndex: Int,
    val filename: String,
    val sizeBytes: Long,
    val sha256: String,
    val downloadUrl: String
)

data class AdvancedRoadDatasetInfo(
    val datasetId: String,
    val sourceAgency: String,
    val datasetName: String,
    val sourcePubDate: String,
    val license: String,
    val attribution: String,
    val recordsDownloaded: Int = 0,
    val recordsAccepted: Int = 0,
    val recordsRejected: Int = 0
)

data class AdvancedRoadCounts(
    val roadSegments: Int = 0,
    val trafficSignals: Int = 0,
    val highwayExits: Int = 0,
    val roadRestrictions: Int = 0
)

data class AdvancedRoadPackEntry(
    val id: String,
    val regionId: String,
    val nameEn: String,
    val nameFa: String,
    val filename: String,
    val version: String,
    val schemaVersion: String,
    val packFormat: String,
    val builtAtUtc: String,
    val sizeBytes: Long,
    val sha256: String,
    val downloadUrl: String,
    val parts: List<AdvancedRoadPackPart> = emptyList(),
    val counts: AdvancedRoadCounts = AdvancedRoadCounts(),
    val datasets: List<AdvancedRoadDatasetInfo> = emptyList(),
    val coverageSummaryEn: String = "",
    val coverageSummaryFa: String = ""
) {
    val hasVerifiedManifestEntry: Boolean
        get() = version.isNotBlank() && sha256.isNotBlank()
}

data class InstalledAdvancedRoadPack(
    val entry: AdvancedRoadPackEntry,
    val file: File,
    val installedVersion: String,
    val schemaVersion: String,
    val builtAtUtc: String,
    val counts: AdvancedRoadCounts,
    val datasets: List<AdvancedRoadDatasetInfo>
) {
    val totalRecords: Int
        get() = counts.roadSegments + counts.trafficSignals + counts.highwayExits + counts.roadRestrictions
}

data class AdvancedRoadSegmentRecord(
    val id: Long,
    val datasetId: String,
    val sourcePubDate: String,
    val roadName: String?,
    val routeRef: String?,
    val roadIdentifier: String?,
    val functionalClass: String?,
    val highwayType: String?,
    val isRamp: Boolean,
    val oneway: String?,
    val travelDirection: String?,
    val bearingDeg: Double?,
    val zLevelStart: Int?,
    val zLevelEnd: Int?,
    val speedLimitMph: Int?,
    val throughLanes: Int?,
    val turnLanes: String?,
    val polyline: String,
    val minLat: Double,
    val minLon: Double,
    val maxLat: Double,
    val maxLon: Double,
    val confidence: Double,
    val sourceRecordId: String = "",
    val packRegionId: String = ""
) {
    fun stableIdentityKey(): String =
        "$packRegionId|$datasetId|${sourceRecordId.ifBlank { id.toString() }}"
}

data class AdvancedRoadSignalRecord(
    val id: Long,
    val datasetId: String,
    val sourcePubDate: String,
    val lat: Double,
    val lon: Double,
    val locationDesc: String?,
    val roadIdentifier: String?,
    val signalType: String?,
    val controlType: String?,
    val travelDirection: String?,
    val directionDeg: Double?,
    val isRampTerminal: Boolean,
    val isVerifiedActive: Boolean,
    val confidence: Double,
    val sourceRecordId: String = "",
    val packRegionId: String = ""
) {
    fun stableIdentityKey(): String =
        "$packRegionId|$datasetId|${sourceRecordId.ifBlank { id.toString() }}"
}

data class AdvancedRoadExitRecord(
    val id: Long,
    val datasetId: String,
    val sourcePubDate: String,
    val lat: Double,
    val lon: Double,
    val roadIdentifier: String?,
    val highwayName: String?,
    val highwayNumber: String?,
    val exitNumber: String?,
    val connectionName: String?,
    val rampType: String?,
    val milepoint: Double?,
    val travelDirection: String?,
    val bearingDeg: Double?,
    val confidence: Double,
    val polyline: String? = null,
    val attributesJson: String? = null,
    val sourceRecordId: String = "",
    val packRegionId: String = ""
)

data class AdvancedOsmLaneWayRecord(
    val wayId: Long,
    val sourcePubDate: String,
    val highway: String,
    val ref: String?,
    val name: String?,
    val oneway: String,
    val isRamp: Boolean,
    val lanes: Int?,
    val lanesFwd: Int?,
    val lanesBwd: Int?,
    val lanesBothWays: Int?,
    val turnLanes: String?,
    val turnLanesFwd: String?,
    val turnLanesBwd: String?,
    val destinationLanes: String?,
    val destinationRefLanes: String?,
    val restrictedLanes: String?,
    val changeLanes: String?,
    val junctionRef: String?,
    val destination: String?,
    val destinationRef: String?,
    val zLevel: Int?,
    val bearingDeg: Double?,
    val polyline: String,
    val minLat: Double,
    val minLon: Double,
    val maxLat: Double,
    val maxLon: Double,
    val confidence: Double,
    val packRegionId: String = ""
)

data class AdvancedOsmExitNodeRecord(
    val nodeId: Long,
    val sourcePubDate: String,
    val lat: Double,
    val lon: Double,
    val ref: String?,
    val name: String?,
    val exitTo: String?,
    val destination: String?,
    val destinationRef: String?,
    val highwayRef: String?,
    val isAlphanumericRef: Boolean,
    val confidence: Double,
    val packRegionId: String = ""
)

data class AdvancedRoadRestrictionRecord(
    val id: Long,
    val datasetId: String,
    val lat: Double,
    val lon: Double,
    val roadIdentifier: String?,
    val category: String?,
    val maxHeightMeters: Double?,
    val maxWeightTons: Double?,
    val maxWidthMeters: Double?,
    val isOneLane: Boolean,
    val description: String?,
    val confidence: Double
)

object AdvancedRoadManifestParser {
    const val RELEASE_TAG = "enhancements-latest"
    const val MANIFEST_FILENAME = "enhancements_manifest.json"
    const val PACK_FORMAT_V1 = "rahyab_advanced_roads_v1"

    fun parseManifestJson(jsonText: String): List<AdvancedRoadPackEntry> {
        if (jsonText.isBlank()) return emptyList()
        return runCatching {
            val obj = JSONObject(jsonText.trim())
            val arr = obj.optJSONArray("packs") ?: return@runCatching emptyList()
            val out = ArrayList<AdvancedRoadPackEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                parseEntry(item)?.let { out.add(it) }
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun parseEntry(obj: JSONObject): AdvancedRoadPackEntry? {
        val regionId = obj.optString("region_id", "").trim().lowercase()
        val id = obj.optString("id", "").trim().ifEmpty {
            if (regionId.isNotEmpty()) "${regionId}_advanced_roads" else ""
        }
        val filename = obj.optString("filename", "").trim().ifEmpty {
            if (regionId.isNotEmpty()) "${regionId}_advanced_roads.db" else ""
        }
        if (id.isEmpty() || regionId.isEmpty() || filename.isEmpty()) return null

        val partsArr = obj.optJSONArray("parts") ?: JSONArray()
        val parts = ArrayList<AdvancedRoadPackPart>(partsArr.length())
        for (i in 0 until partsArr.length()) {
            val p = partsArr.optJSONObject(i) ?: continue
            val pFile = p.optString("filename", "").trim()
            val pUrl = p.optString("download_url", "").trim()
            if (pFile.isNotEmpty() && pUrl.isNotEmpty()) {
                parts.add(
                    AdvancedRoadPackPart(
                        partIndex = p.optInt("part_index", i),
                        filename = pFile,
                        sizeBytes = p.optLong("size_bytes", 0L).coerceAtLeast(0L),
                        sha256 = p.optString("sha256", "").trim().lowercase(),
                        downloadUrl = pUrl
                    )
                )
            }
        }

        val countsObj = obj.optJSONObject("counts")
        val counts = AdvancedRoadCounts(
            roadSegments = countsObj?.optInt("road_segments", 0) ?: 0,
            trafficSignals = countsObj?.optInt("traffic_signals", 0) ?: 0,
            highwayExits = countsObj?.optInt("highway_exits", 0) ?: 0,
            roadRestrictions = countsObj?.optInt("road_restrictions", 0) ?: 0
        )

        val dsArr = obj.optJSONArray("datasets") ?: JSONArray()
        val datasets = ArrayList<AdvancedRoadDatasetInfo>(dsArr.length())
        for (i in 0 until dsArr.length()) {
            val d = dsArr.optJSONObject(i) ?: continue
            val dsId = d.optString("dataset_id", "").trim()
            if (dsId.isNotEmpty()) {
                datasets.add(
                    AdvancedRoadDatasetInfo(
                        datasetId = dsId,
                        sourceAgency = d.optString("source_agency", ""),
                        datasetName = d.optString("dataset_name", dsId),
                        sourcePubDate = d.optString("source_pub_date", ""),
                        license = d.optString("license", ""),
                        attribution = d.optString("attribution", ""),
                        recordsDownloaded = d.optInt("records_downloaded", 0),
                        recordsAccepted = d.optInt("records_accepted", 0),
                        recordsRejected = d.optInt("records_rejected", 0)
                    )
                )
            }
        }

        val metaDefault = AdvancedRoadBuiltInCatalog.byRegion(regionId)
        return AdvancedRoadPackEntry(
            id = id,
            regionId = regionId,
            nameEn = obj.optString("name_en", metaDefault?.nameEn ?: regionId.uppercase()),
            nameFa = obj.optString("name_fa", metaDefault?.nameFa ?: regionId.uppercase()),
            filename = filename,
            version = obj.optString("version", "").trim(),
            schemaVersion = obj.optString("schema_version", "1").trim(),
            packFormat = obj.optString("pack_format", PACK_FORMAT_V1).trim(),
            builtAtUtc = obj.optString("built_at_utc", "").trim(),
            sizeBytes = obj.optLong("size_bytes", 0L).coerceAtLeast(0L),
            sha256 = obj.optString("sha256", "").trim().lowercase(),
            downloadUrl = obj.optString("download_url", "").trim(),
            parts = parts.sortedBy { it.partIndex },
            counts = counts,
            datasets = datasets,
            coverageSummaryEn = metaDefault?.coverageSummaryEn ?: "",
            coverageSummaryFa = metaDefault?.coverageSummaryFa ?: ""
        )
    }
}

object AdvancedRoadBuiltInCatalog {
    const val DEFAULT_OWNER = "alinematiabkenar-ux"
    const val DEFAULT_REPO = "rahyab"

    fun buildReleaseUrl(owner: String, repo: String, fileName: String): String {
        val cleanOwner = owner.trim().ifBlank { DEFAULT_OWNER }
        val cleanRepo = repo.trim().ifBlank { DEFAULT_REPO }
        return "https://github.com/$cleanOwner/$cleanRepo/releases/download/${AdvancedRoadManifestParser.RELEASE_TAG}/$fileName"
    }

    fun defaultEntries(
        owner: String = DEFAULT_OWNER,
        repo: String = DEFAULT_REPO
    ): List<AdvancedRoadPackEntry> = listOf(
        entry(
            regionId = "or",
            nameEn = "Oregon Advanced Road Data",
            nameFa = "داده‌های پیشرفته جاده‌های اورگن",
            coverageEn = "ODOT speed limits, signals, state highways & ramps + Eugene & Lane County/Springfield signals, speeds, z-levels, and restrictions",
            coverageFa = "محدودیت سرعت، چراغ‌های راهنمایی، بزرگراه‌ها و خروجی‌های ODOT + داده‌های یوجین، اسپرینگفیلد و لین‌کانتی",
            owner = owner,
            repo = repo
        ),
        entry(
            regionId = "wa",
            nameEn = "Washington Advanced Road Data",
            nameFa = "داده‌های پیشرفته جاده‌های واشینگتن",
            coverageEn = "WSDOT state routes (increasing/decreasing), ramps, collectors, functional classification, and bridge vertical clearances",
            coverageFa = "مسیرهای ایالتی WSDOT، رمپ‌ها، رده‌بندی جاده‌ای و محدودیت ارتفاع پل‌ها",
            owner = owner,
            repo = repo
        ),
        entry(
            regionId = "ca-north",
            nameEn = "Northern California Advanced Road Data",
            nameFa = "داده‌های پیشرفته جاده‌های کالیفرنیای شمالی",
            coverageEn = "Caltrans signalized intersections & ramp terminals, National Highway System, and Truck Network",
            coverageFa = "تقاطع‌های چراغ‌دار و ورودی رمپ‌های Caltrans، شبکه بزرگراهی NHS و مسیرهای کامیون",
            owner = owner,
            repo = repo
        ),
        entry(
            regionId = "ca-south",
            nameEn = "Southern California Advanced Road Data",
            nameFa = "داده‌های پیشرفته جاده‌های کالیفرنیای جنوبی",
            coverageEn = "Caltrans signalized intersections & ramp terminals, National Highway System, and Truck Network",
            coverageFa = "تقاطع‌های چراغ‌دار و ورودی رمپ‌های Caltrans، شبکه بزرگراهی NHS و مسیرهای کامیون",
            owner = owner,
            repo = repo
        )
    )

    fun byRegion(regionId: String): AdvancedRoadPackEntry? =
        defaultEntries().firstOrNull { it.regionId == regionId.trim().lowercase() }

    private fun entry(
        regionId: String,
        nameEn: String,
        nameFa: String,
        coverageEn: String,
        coverageFa: String,
        owner: String,
        repo: String
    ): AdvancedRoadPackEntry {
        val fileName = "${regionId}_advanced_roads.db"
        return AdvancedRoadPackEntry(
            id = "${regionId}_advanced_roads",
            regionId = regionId,
            nameEn = nameEn,
            nameFa = nameFa,
            filename = fileName,
            version = "",
            schemaVersion = "1",
            packFormat = AdvancedRoadManifestParser.PACK_FORMAT_V1,
            builtAtUtc = "",
            sizeBytes = 0L,
            sha256 = "",
            downloadUrl = buildReleaseUrl(owner, repo, fileName),
            coverageSummaryEn = coverageEn,
            coverageSummaryFa = coverageFa
        )
    }
}

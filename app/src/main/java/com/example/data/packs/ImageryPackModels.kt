package com.example.data.packs

import com.example.map.MapDisplayMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * M4/M5/M8: Models, manifest parser, built-in catalog, and viewport coverage resolver
 * for optional offline satellite imagery and shaded terrain relief PMTiles packs.
 */
enum class ImageryPackKind(val code: String) {
    SAT_BASE("sat_base"),
    SAT_METRO("sat_metro"),
    RELIEF("relief");

    companion object {
        fun fromCode(code: String?): ImageryPackKind? =
            entries.find { it.code.equals(code?.trim(), ignoreCase = true) }
    }
}

data class ImageryBbox(
    val minLon: Double,
    val minLat: Double,
    val maxLon: Double,
    val maxLat: Double
) {
    fun contains(lat: Double, lon: Double): Boolean =
        lat in minLat..maxLat && lon in minLon..maxLon
}

data class ImageryPackEntry(
    val id: String,
    val kind: ImageryPackKind,
    val state: String,
    val nameEn: String,
    val nameFa: String,
    val bbox: ImageryBbox,
    val minzoom: Int,
    val maxzoom: Int,
    val sizeBytes: Long,
    val sha256: String,
    val url: String,
    val version: String,
    val attribution: String
) {
    val fileName: String
        get() = when (kind) {
            ImageryPackKind.SAT_BASE -> "${state.lowercase()}_sat_base.pmtiles"
            ImageryPackKind.RELIEF -> "${state.lowercase()}_relief.pmtiles"
            ImageryPackKind.SAT_METRO -> "${id.lowercase().removeSuffix("_sat")}_sat.pmtiles"
        }
}

data class InstalledImageryPack(
    val entry: ImageryPackEntry,
    val file: File
)

data class ImageryViewportStatus(
    val hasCoveringSatBase: Boolean = false,
    val hasCoveringSatMetro: Boolean = false,
    val hasCoveringRelief: Boolean = false,
    val offeredMetroPack: ImageryPackEntry? = null,
    val needsSatelliteFallbackBanner: Boolean = false,
    val needsTerrainFallbackBanner: Boolean = false
)

object ImageryManifestParser {
    const val DEFAULT_SAT_ATTRIBUTION = "Imagery: USDA NAIP / USGS The National Map"
    const val DEFAULT_RELIEF_ATTRIBUTION = "Relief: USGS 3DEP"

    fun parseManifestJson(jsonText: String): List<ImageryPackEntry> {
        if (jsonText.isBlank()) return emptyList()
        return runCatching {
            val trimmed = jsonText.trim()
            val arr: JSONArray = if (trimmed.startsWith("[")) {
                JSONArray(trimmed)
            } else {
                val obj = JSONObject(trimmed)
                obj.optJSONArray("packs") ?: obj.optJSONArray("items") ?: JSONArray()
            }
            val result = ArrayList<ImageryPackEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                parseEntry(item)?.let { result.add(it) }
            }
            result
        }.getOrDefault(emptyList())
    }

    private fun parseEntry(obj: JSONObject): ImageryPackEntry? {
        val id = obj.optString("id", "").trim()
        val kind = ImageryPackKind.fromCode(obj.optString("kind", "")) ?: return null
        val state = obj.optString("state", "").trim().lowercase()
        val bboxArr = obj.optJSONArray("bbox") ?: return null
        if (id.isEmpty() || state.isEmpty() || bboxArr.length() < 4) return null

        val nameObj = obj.optJSONObject("name")
        val nameEn = nameObj?.optString("en", "")?.takeIf { it.isNotBlank() }
            ?: obj.optString("nameEn", id)
        val nameFa = nameObj?.optString("fa", "")?.takeIf { it.isNotBlank() }
            ?: obj.optString("nameFa", nameEn)

        val defaultAttr = if (kind == ImageryPackKind.RELIEF) DEFAULT_RELIEF_ATTRIBUTION else DEFAULT_SAT_ATTRIBUTION
        return ImageryPackEntry(
            id = id,
            kind = kind,
            state = state,
            nameEn = nameEn,
            nameFa = nameFa,
            bbox = ImageryBbox(
                minLon = bboxArr.optDouble(0, 0.0),
                minLat = bboxArr.optDouble(1, 0.0),
                maxLon = bboxArr.optDouble(2, 0.0),
                maxLat = bboxArr.optDouble(3, 0.0)
            ),
            minzoom = obj.optInt("minzoom", if (kind == ImageryPackKind.SAT_METRO) 13 else 0),
            maxzoom = obj.optInt("maxzoom", if (kind == ImageryPackKind.SAT_METRO) 16 else 12),
            sizeBytes = obj.optLong("sizeBytes", 0L).coerceAtLeast(0L),
            sha256 = obj.optString("sha256", "").trim().lowercase(),
            url = obj.optString("url", "").trim(),
            version = obj.optString("version", "").trim(),
            attribution = obj.optString("attribution", defaultAttr).ifBlank { defaultAttr }
        )
    }
}

object ImageryBuiltInCatalog {
    fun buildDefaultUrl(owner: String, repo: String, fileName: String): String =
        "https://github.com/$owner/$repo/releases/download/imagery-latest/$fileName"

    fun defaultMetros(owner: String = "alinematiabkenar-ux", repo: String = "rahyab"): List<ImageryPackEntry> = listOf(
        metro("eugene-springfield", "or", "Eugene - Springfield", "یوجین - اسپرینگفیلد", -123.22, 43.98, -122.90, 44.14, 95_000_000L, owner, repo),
        metro("salem", "or", "Salem", "سیلم", -123.14, 44.86, -122.92, 45.02, 70_000_000L, owner, repo),
        metro("portland", "or", "Portland Metro", "پورتلند", -122.96, 45.32, -122.38, 45.66, 260_000_000L, owner, repo),
        metro("corvallis-albany", "or", "Corvallis - Albany", "کوروالیس - آلبانی", -123.36, 44.52, -123.02, 44.68, 75_000_000L, owner, repo),
        metro("bend", "or", "Bend", "بند", -121.40, 43.99, -121.22, 44.13, 60_000_000L, owner, repo),
        metro("medford", "or", "Medford", "مدفورد", -122.98, 42.26, -122.78, 42.42, 65_000_000L, owner, repo),
        metro("seattle-tacoma", "wa", "Seattle - Tacoma", "سیاتل - تاکوما", -122.56, 47.16, -122.08, 47.82, 340_000_000L, owner, repo),
        metro("spokane", "wa", "Spokane", "اسپوکن", -117.56, 47.58, -117.22, 47.76, 95_000_000L, owner, repo),
        metro("olympia", "wa", "Olympia", "المپیا", -123.02, 46.96, -122.74, 47.12, 70_000_000L, owner, repo),
        metro("sf-bay-area", "ca-north", "SF Bay Area", "منطقه خلیج سان‌فرانسیسکو", -122.56, 37.22, -121.76, 38.04, 420_000_000L, owner, repo),
        metro("sacramento", "ca-north", "Sacramento", "ساکرامنتو", -121.62, 38.44, -121.20, 38.74, 150_000_000L, owner, repo),
        metro("los-angeles", "ca-south", "Los Angeles", "لس‌آنجلس", -118.68, 33.70, -117.74, 34.34, 480_000_000L, owner, repo),
        metro("san-diego", "ca-south", "San Diego", "سن‌دیگو", -117.30, 32.54, -116.90, 33.08, 220_000_000L, owner, repo)
    )

    fun defaultStatePackEntries(
        stateCode: String,
        nameEn: String,
        nameFa: String,
        bbox: ImageryBbox,
        owner: String = "alinematiabkenar-ux",
        repo: String = "rahyab"
    ): List<ImageryPackEntry> {
        val code = stateCode.lowercase()
        return listOf(
            ImageryPackEntry(
                id = "${code}_sat_base",
                kind = ImageryPackKind.SAT_BASE,
                state = code,
                nameEn = "$nameEn Satellite Base",
                nameFa = "پایه ماهواره‌ای $nameFa",
                bbox = bbox,
                minzoom = 0,
                maxzoom = 12,
                sizeBytes = 65_000_000L,
                sha256 = "",
                url = buildDefaultUrl(owner, repo, "${code}_sat_base.pmtiles"),
                version = "",
                attribution = ImageryManifestParser.DEFAULT_SAT_ATTRIBUTION
            ),
            ImageryPackEntry(
                id = "${code}_relief",
                kind = ImageryPackKind.RELIEF,
                state = code,
                nameEn = "$nameEn Shaded Relief",
                nameFa = "پستی‌وبلندی $nameFa",
                bbox = bbox,
                minzoom = 0,
                maxzoom = 12,
                sizeBytes = 42_000_000L,
                sha256 = "",
                url = buildDefaultUrl(owner, repo, "${code}_relief.pmtiles"),
                version = "",
                attribution = ImageryManifestParser.DEFAULT_RELIEF_ATTRIBUTION
            )
        )
    }

    private fun metro(
        id: String,
        state: String,
        nameEn: String,
        nameFa: String,
        minLon: Double,
        minLat: Double,
        maxLon: Double,
        maxLat: Double,
        estBytes: Long,
        owner: String,
        repo: String
    ) = ImageryPackEntry(
        id = id,
        kind = ImageryPackKind.SAT_METRO,
        state = state,
        nameEn = nameEn,
        nameFa = nameFa,
        bbox = ImageryBbox(minLon, minLat, maxLon, maxLat),
        minzoom = 13,
        maxzoom = 16,
        sizeBytes = estBytes,
        sha256 = "",
        url = buildDefaultUrl(owner, repo, "${id}_sat.pmtiles"),
        version = "",
        attribution = ImageryManifestParser.DEFAULT_SAT_ATTRIBUTION
    )
}

object ImageryCoverageResolver {

    const val METRO_PROMPT_MIN_ZOOM = 12.0

    fun selectSatellitePacks(installed: List<InstalledImageryPack>): Pair<List<InstalledImageryPack>, List<InstalledImageryPack>> {
        val bases = installed.filter { it.entry.kind == ImageryPackKind.SAT_BASE && it.file.exists() }
        val metros = installed.filter { it.entry.kind == ImageryPackKind.SAT_METRO && it.file.exists() }
        return bases to metros
    }

    fun selectReliefPacks(installed: List<InstalledImageryPack>): List<InstalledImageryPack> =
        installed.filter { it.entry.kind == ImageryPackKind.RELIEF && it.file.exists() }

    fun resolveForViewport(
        displayMode: MapDisplayMode,
        viewLat: Double,
        viewLon: Double,
        viewZoom: Double,
        installedPacks: List<InstalledImageryPack>,
        catalogPacks: List<ImageryPackEntry>
    ): ImageryViewportStatus {
        val coveringBase = installedPacks.any {
            it.entry.kind == ImageryPackKind.SAT_BASE && it.entry.bbox.contains(viewLat, viewLon)
        }
        val coveringMetro = installedPacks.any {
            it.entry.kind == ImageryPackKind.SAT_METRO && it.entry.bbox.contains(viewLat, viewLon)
        }
        val coveringRelief = installedPacks.any {
            it.entry.kind == ImageryPackKind.RELIEF && it.entry.bbox.contains(viewLat, viewLon)
        }

        val offeredMetro = if (displayMode == MapDisplayMode.SATELLITE && viewZoom > METRO_PROMPT_MIN_ZOOM && coveringBase && !coveringMetro) {
            catalogPacks.firstOrNull {
                it.kind == ImageryPackKind.SAT_METRO && it.bbox.contains(viewLat, viewLon)
            }
        } else {
            null
        }

        return ImageryViewportStatus(
            hasCoveringSatBase = coveringBase,
            hasCoveringSatMetro = coveringMetro,
            hasCoveringRelief = coveringRelief,
            offeredMetroPack = offeredMetro,
            needsSatelliteFallbackBanner = displayMode == MapDisplayMode.SATELLITE && !coveringBase && !coveringMetro,
            needsTerrainFallbackBanner = displayMode == MapDisplayMode.TERRAIN && !coveringRelief
        )
    }
}

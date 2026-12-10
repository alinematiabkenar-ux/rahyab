package com.example.map

import com.example.i18n.AppLanguage
import org.json.JSONArray

/**
 * M2/M3/M4/M5: Rich day/night/drive-simple palettes and shared MapLibre expression builders.
 */
internal data class MapPalette(
    val background: String,
    val land: String,
    val park: String,
    val forest: String,
    val grass: String,
    val cemetery: String,
    val education: String,
    val hospital: String,
    val industrial: String,
    val commercial: String,
    val beach: String,
    val farmland: String,
    val airport: String,
    val golf: String,
    val pitch: String,
    val water: String,
    val waterOutline: String,
    val building: String,
    val buildingOutline: String,
    val building3d: String,
    val serviceRoad: String,
    val minorRoad: String,
    val mediumRoad: String,
    val majorRoad: String,
    val highway: String,
    val roadCasing: String,
    val majorRoadCasing: String,
    val highwayCasing: String,
    val bridgeCasing: String,
    val tunnelFill: String,
    val railway: String,
    val trail: String,
    val boundary: String,
    val minorRoadLabel: String,
    val majorRoadLabel: String,
    val roadHalo: String,
    val cityLabel: String,
    val neighbourhoodLabel: String,
    val waterLabel: String,
    val parkLabel: String,
    val poiLabel: String,
    val peakLabel: String,
    val labelHalo: String,
    val shieldText: String,
    val shieldHalo: String
)

internal object MapStylePaletteAndExprs {

    val DayMapPalette = MapPalette(
        background = "#E6EDF4",
        land = "#F4F5F2",
        park = "#CBE8CB",
        forest = "#B8DFB9",
        grass = "#DCEFD2",
        cemetery = "#D5E2D4",
        education = "#EFE8D8",
        hospital = "#F4DFDF",
        industrial = "#E4E6EB",
        commercial = "#F1E6DF",
        beach = "#F4E9C9",
        farmland = "#EAEEDB",
        airport = "#E2E6EC",
        golf = "#C6E6C0",
        pitch = "#C0E5CC",
        water = "#A4D2F0",
        waterOutline = "#7BB4D9",
        building = "#DFE3E8",
        buildingOutline = "#C8CFD8",
        building3d = "#CDD5DF",
        serviceRoad = "#F8FAFC",
        minorRoad = "#FFFFFF",
        mediumRoad = "#FFF6D1",
        majorRoad = "#FFE08C",
        highway = "#FFAC4A",
        roadCasing = "#CBD5E1",
        majorRoadCasing = "#D9A84E",
        highwayCasing = "#C86D18",
        bridgeCasing = "#64748B",
        tunnelFill = "#CBD5E1",
        railway = "#94A3B8",
        trail = "#8B5E3C",
        boundary = "#94A3B8",
        minorRoadLabel = "#334155",
        majorRoadLabel = "#0F172A",
        roadHalo = "#FFFFFF",
        cityLabel = "#0F172A",
        neighbourhoodLabel = "#475569",
        waterLabel = "#0369A1",
        parkLabel = "#166534",
        poiLabel = "#334155",
        peakLabel = "#5C4033",
        labelHalo = "#FFFFFF",
        shieldText = "#FFFFFF",
        shieldHalo = "#0F172A"
    )

    val NightMapPalette = MapPalette(
        background = "#091022",
        land = "#0F172A",
        park = "#184639",
        forest = "#133C2E",
        grass = "#1A4A3E",
        cemetery = "#1E384A",
        education = "#2E2A52",
        hospital = "#4A233A",
        industrial = "#23304F",
        commercial = "#31294D",
        beach = "#3B3427",
        farmland = "#1C3536",
        airport = "#253452",
        golf = "#164538",
        pitch = "#194C44",
        water = "#0B2952",
        waterOutline = "#2563EB",
        building = "#233357",
        buildingOutline = "#395285",
        building3d = "#2B406E",
        serviceRoad = "#1C2947",
        minorRoad = "#253659",
        mediumRoad = "#334870",
        majorRoad = "#415A87",
        highway = "#D97706",
        roadCasing = "#0A1120",
        majorRoadCasing = "#1E293B",
        highwayCasing = "#92400E",
        bridgeCasing = "#94A3B8",
        tunnelFill = "#334155",
        railway = "#64748B",
        trail = "#B88A63",
        boundary = "#475569",
        minorRoadLabel = "#CBD5E1",
        majorRoadLabel = "#F8FAFC",
        roadHalo = "#091022",
        cityLabel = "#F8FAFC",
        neighbourhoodLabel = "#94A3B8",
        waterLabel = "#7DD3FC",
        parkLabel = "#86EFAC",
        poiLabel = "#CBD5E1",
        peakLabel = "#E2D4C0",
        labelHalo = "#091022",
        shieldText = "#F8FAFC",
        shieldHalo = "#091022"
    )

    val NightCarMapPalette = NightMapPalette.copy(
        minorRoad = "#3E5682",
        mediumRoad = "#4D6799",
        majorRoad = "#5D7AB0"
    )

    val DayDriveSimplePalette = DayMapPalette.copy(
        background = "#E5E9EF",
        land = "#EDF0F4",
        park = "#D5E8D6",
        minorRoad = "#FFFFFF",
        mediumRoad = "#FFF2BF",
        majorRoad = "#FFD466",
        highway = "#F97316",
        roadCasing = "#94A3B8",
        majorRoadCasing = "#B45309",
        highwayCasing = "#9A3412",
        minorRoadLabel = "#0F172A",
        majorRoadLabel = "#020617"
    )

    val NightDriveSimplePalette = NightCarMapPalette.copy(
        background = "#050912",
        land = "#070C17",
        park = "#070C17",
        water = "#071830",
        minorRoad = "#3B527A",
        mediumRoad = "#526FA1",
        majorRoad = "#6C8DC4",
        highway = "#F59E0B",
        roadCasing = "#020617",
        majorRoadCasing = "#0F172A"
    )

    fun resolvePalette(isNightMode: Boolean, isCar: Boolean, displayMode: MapDisplayMode): MapPalette {
        val base = when {
            displayMode == MapDisplayMode.DRIVE_SIMPLE && isNightMode -> NightDriveSimplePalette
            displayMode == MapDisplayMode.DRIVE_SIMPLE -> DayDriveSimplePalette
            isNightMode && isCar -> NightCarMapPalette
            isNightMode -> NightMapPalette
            else -> DayMapPalette
        }
        return when (displayMode) {
            MapDisplayMode.TERRAIN -> base.copy(
                forest = if (isNightMode) "#143D29" else "#9BD4A0",
                park = if (isNightMode) "#17432E" else "#B4E0B6"
            )
            MapDisplayMode.SATELLITE -> base.copy(
                minorRoadLabel = "#F8FAFC",
                majorRoadLabel = "#FFFFFF",
                cityLabel = "#FFFFFF",
                neighbourhoodLabel = "#E2E8F0",
                waterLabel = "#BAE6FD",
                parkLabel = "#BBF7D0",
                poiLabel = "#F8FAFC",
                roadHalo = "#0F172A",
                labelHalo = "#0F172A"
            )
            else -> base
        }
    }

    fun protomapsKindExpr(): JSONArray =
        JSONArray()
            .put("coalesce")
            .put(JSONArray().put("get").put("kind"))
            .put(JSONArray().put("get").put("pmap:kind"))

    fun kindInFilter(vararg kinds: String): JSONArray {
        val lit = JSONArray()
        kinds.forEach { lit.put(it) }
        return JSONArray()
            .put("in")
            .put(protomapsKindExpr())
            .put(JSONArray().put("literal").put(lit))
    }

    fun kindEqFilter(kind: String): JSONArray =
        JSONArray()
            .put("==")
            .put(protomapsKindExpr())
            .put(kind)

    fun englishStreetNameExpr(): JSONArray =
        JSONArray()
            .put("coalesce")
            .put(JSONArray().put("get").put("name:en"))
            .put(JSONArray().put("get").put("name"))

    fun highwayRefExpr(): JSONArray =
        JSONArray()
            .put("coalesce")
            .put(JSONArray().put("get").put("ref"))
            .put(JSONArray().put("get").put("shield_text"))

    fun localizedPlaceNameExpr(language: AppLanguage): JSONArray =
        if (language == AppLanguage.PERSIAN) {
            JSONArray()
                .put("coalesce")
                .put(JSONArray().put("get").put("name:fa"))
                .put(JSONArray().put("get").put("name:en"))
                .put(JSONArray().put("get").put("name"))
        } else {
            JSONArray()
                .put("coalesce")
                .put(JSONArray().put("get").put("name:en"))
                .put(JSONArray().put("get").put("name"))
        }
}

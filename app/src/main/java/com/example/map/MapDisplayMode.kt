package com.example.map

/**
 * M1: Independent map visual display mode (orthogonal to [com.example.i18n.MapThemeMode] day/night).
 *
 * Phone defaults to [CITY]; Android Auto defaults to [DRIVE_SIMPLE].
 */
enum class MapDisplayMode(val code: String) {
    CITY("city"),
    SATELLITE("satellite"),
    TERRAIN("terrain"),
    DRIVE_SIMPLE("drive_simple");

    val requiresImageryPack: Boolean
        get() = this == SATELLITE || this == TERRAIN

    companion object {
        fun fromCode(code: String?, default: MapDisplayMode = CITY): MapDisplayMode {
            if (code.isNullOrBlank()) return default
            return entries.find { it.code.equals(code.trim(), ignoreCase = true) } ?: default
        }
    }
}

/**
 * UI status badge for a [MapDisplayMode] card in the Layers bottom sheet.
 */
data class MapModePackBadge(
    val needsDownload: Boolean = false,
    val estimatedSizeLabel: String = "",
    val packId: String? = null,
    val isDownloading: Boolean = false,
    val downloadProgress: Float = 0f
)

package com.example.data.packs

import java.io.File

/**
 * Per-state Valhalla routing storage helper.
 *
 * Every state pack is built from its own buffered PBF, so level-0/level-1/level-2 tile paths
 * collide across neighboring states. Tiles from different states must NEVER be extracted into
 * the same directory.
 *
 * Primary path: open `<filesDir>/packs/<code>/<code>_valhalla.tar` directly via
 * `ValhallaConfigFactory.usingTileExtract(...)`.
 * Fallback path (only if `usingTileExtract` cannot open a tar): extract that state's tar into
 * its own isolated directory `<filesDir>/valhalla_tiles/<code>/` and open via `usingTilesDir(...)`.
 */
object ValhallaPerStateStorage {

    private const val VALHALLA_TILES_ROOT_DIR = "valhalla_tiles"
    private const val LEGACY_CLEANUP_MARKER = ".valhalla_unified_tiles_cleaned_v1"
    private const val MIN_VALID_TAR_BYTES = 512L

    data class LegacyCleanupResult(
        val ran: Boolean,
        val deleted: Boolean,
        val freedBytes: Long
    )

    fun valhallaTilesRootDir(filesDir: File): File = File(filesDir, VALHALLA_TILES_ROOT_DIR)

    fun valhallaStateTilesDir(filesDir: File, stateCode: String): File {
        val normalized = stateCode.trim().lowercase()
        require(normalized.isNotEmpty() && !normalized.contains('/') && !normalized.contains('\\') && normalized != "..") {
            "Invalid state code for Valhalla tiles directory: '$stateCode'"
        }
        return File(valhallaTilesRootDir(filesDir), normalized)
    }

    fun isValidValhallaTar(tarFile: File): Boolean =
        tarFile.exists() && tarFile.isFile && tarFile.length() > MIN_VALID_TAR_BYTES

    fun hasValidExtractedTilesInDir(dir: File): Boolean {
        if (!dir.exists() || !dir.isDirectory) return false
        return dir.walkTopDown().any { it.isFile && it.name.endsWith(".gph") && it.length() > 0L }
    }

    /**
     * Extracts [tarFile] exclusively into `<filesDir>/valhalla_tiles/<code>/`, clearing any prior
     * contents of that state's directory first. Never writes into the shared `valhalla_tiles/` root.
     */
    fun extractStateTarToOwnDir(filesDir: File, stateCode: String, tarFile: File): File {
        val stateDir = valhallaStateTilesDir(filesDir, stateCode)
        if (stateDir.exists()) {
            stateDir.deleteRecursively()
        }
        stateDir.mkdirs()
        PackArchiveAndValidation.extractTarIntoDirectory(tarFile, stateDir)
        return stateDir
    }

    fun clearStateExtractedTiles(filesDir: File, stateCode: String) {
        val stateDir = valhallaStateTilesDir(filesDir, stateCode)
        if (stateDir.exists()) {
            stateDir.deleteRecursively()
        }
    }

    /**
     * One-time migration on first start after updating from the legacy shared `valhalla_tiles/`
     * layout: deletes the old unified `valhalla_tiles/` directory to free disk space and records
     * a marker file so subsequent startups do not remove per-state fallback directories.
     */
    fun migrateLegacyUnifiedTileDirOnce(
        filesDir: File,
        onLog: (String) -> Unit = {}
    ): LegacyCleanupResult {
        val marker = File(filesDir, LEGACY_CLEANUP_MARKER)
        if (marker.exists()) {
            return LegacyCleanupResult(ran = false, deleted = false, freedBytes = 0L)
        }
        filesDir.mkdirs()
        val legacyDir = valhallaTilesRootDir(filesDir)
        var deleted = false
        var freedBytes = 0L
        if (legacyDir.exists()) {
            freedBytes = PackArchiveAndValidation.folderSizeBytes(legacyDir)
            deleted = legacyDir.deleteRecursively()
            val mb = freedBytes / (1024L * 1024L)
            onLog(
                "One-time routing migration: deleted legacy unified valhalla_tiles " +
                    "(deleted=$deleted, freed=${mb}MB / $freedBytes bytes)"
            )
        } else {
            onLog("One-time routing migration: no legacy unified valhalla_tiles folder found")
        }
        runCatching { marker.writeText("migrated_v1\n", Charsets.UTF_8) }
        return LegacyCleanupResult(ran = true, deleted = deleted, freedBytes = freedBytes)
    }
}

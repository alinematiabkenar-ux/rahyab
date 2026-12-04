package com.example.data.packs

import java.io.File
import java.io.FileInputStream

/**
 * Per-state Valhalla routing storage helper.
 *
 * Every state pack is built from its own buffered PBF, so level-0/level-1/level-2 tile paths
 * collide across neighboring states. Tiles from different states must NEVER be extracted into
 * the same directory.
 *
 * Primary path: open `<filesDir>/packs/<code>/<code>_valhalla.tar` directly via
 * `ValhallaConfigFactory.usingTileExtract(...)`.
 * Fallback path (only if `usingTileExtract` cannot open a tar): atomically extract that state's
 * tar into its own isolated directory `<filesDir>/valhalla_tiles/<code>/` and open via
 * `usingTilesDir(...)`.
 */
object ValhallaPerStateStorage {

    private const val VALHALLA_TILES_ROOT_DIR = "valhalla_tiles"
    private const val LEGACY_CLEANUP_MARKER = ".valhalla_unified_tiles_cleaned_v1"
    private const val MIN_VALID_TAR_BYTES = 512L
    private val LEGACY_UNIFIED_LEVEL_DIRS = setOf("0", "1", "2")

    data class LegacyCleanupResult(
        val ran: Boolean,
        val deleted: Boolean,
        val freedBytes: Long,
        val deferredUntilVerified: Boolean = false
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

    /**
     * Deeper offline check verifying the tar file has a valid non-zero 512-byte POSIX tar header
     * with a readable entry name (catches truncated/zeroed/unreadable tar files without network).
     */
    fun isReadableValhallaTar(tarFile: File): Boolean {
        if (!isValidValhallaTar(tarFile) || !tarFile.canRead()) return false
        return runCatching {
            FileInputStream(tarFile).use { fis ->
                val header = ByteArray(512)
                var total = 0
                while (total < 512) {
                    val n = fis.read(header, total, 512 - total)
                    if (n < 0) break
                    total += n
                }
                if (total < 512) return@use false
                if (header.all { it == 0.toByte() }) return@use false
                var nameEnd = 0
                while (nameEnd < 100 && header[nameEnd] != 0.toByte()) nameEnd++
                val name = String(header, 0, nameEnd, Charsets.UTF_8).trim()
                name.isNotEmpty()
            }
        }.getOrDefault(false)
    }

    fun hasValidExtractedTilesInDir(dir: File): Boolean {
        if (!dir.exists() || !dir.isDirectory) return false
        return dir.walkTopDown().any { it.isFile && it.name.endsWith(".gph") && it.length() > 0L }
    }

    /**
     * Atomically extracts [tarFile] exclusively into `<filesDir>/valhalla_tiles/<code>/`.
     * Extracts to a staging sibling folder first and verifies `.gph` tiles exist before replacing
     * the live per-state directory, so an interrupted extraction never leaves corrupt state.
     * Never writes into the shared `valhalla_tiles/` root.
     */
    fun extractStateTarToOwnDir(filesDir: File, stateCode: String, tarFile: File): File {
        val stateDir = valhallaStateTilesDir(filesDir, stateCode)
        val rootDir = valhallaTilesRootDir(filesDir).apply { mkdirs() }
        val stagingDir = File(rootDir, "${stateDir.name}.staging_tmp")
        if (stagingDir.exists()) stagingDir.deleteRecursively()
        stagingDir.mkdirs()

        try {
            PackArchiveAndValidation.extractTarIntoDirectory(tarFile, stagingDir)
            if (!hasValidExtractedTilesInDir(stagingDir)) {
                throw IllegalStateException("Extracted Valhalla tar for '$stateCode' contained no valid .gph tiles")
            }
            if (stateDir.exists()) {
                stateDir.deleteRecursively()
            }
            if (!stagingDir.renameTo(stateDir)) {
                stateDir.mkdirs()
                stagingDir.copyRecursively(stateDir, overwrite = true)
                stagingDir.deleteRecursively()
            }
            return stateDir
        } catch (t: Throwable) {
            runCatching { stagingDir.deleteRecursively() }
            throw t
        }
    }

    fun clearStateExtractedTiles(filesDir: File, stateCode: String) {
        val stateDir = valhallaStateTilesDir(filesDir, stateCode)
        if (stateDir.exists()) {
            stateDir.deleteRecursively()
        }
    }

    /**
     * Returns true if legacy unified tile directories (`valhalla_tiles/0`, `1`, `2`) or loose
     * root tile files exist directly under `valhalla_tiles/`. Per-state subfolders such as
     * `valhalla_tiles/or/` and `valhalla_tiles/wa/` are NOT considered legacy unified tiles.
     */
    fun hasLegacyUnifiedTiles(filesDir: File): Boolean = findLegacyUnifiedEntries(filesDir).isNotEmpty()

    private fun findLegacyUnifiedEntries(filesDir: File): List<File> {
        val root = valhallaTilesRootDir(filesDir)
        if (!root.exists() || !root.isDirectory) return emptyList()
        return root.listFiles().orEmpty().filter { entry ->
            (entry.isDirectory && entry.name in LEGACY_UNIFIED_LEVEL_DIRS) ||
                (entry.isFile && (entry.name.endsWith(".gph") || entry.name.endsWith(".tar")))
        }
    }

    /**
     * Verifies that every installed state pack directory under `<filesDir>/packs/<code>/` that
     * contains pack assets has readable per-state routing (either a readable `<code>_valhalla.tar`
     * or valid extracted per-state `valhalla_tiles/<code>/`).
     */
    fun verifyInstalledPacksHaveReadablePerStateRouting(filesDir: File): Boolean {
        val packsDir = File(filesDir, "packs")
        if (!packsDir.exists() || !packsDir.isDirectory) return true
        val stateDirs = packsDir.listFiles()?.filter { it.isDirectory }.orEmpty()
        for (dir in stateDirs) {
            val code = dir.name.lowercase()
            val files = dir.listFiles().orEmpty()
            if (files.isEmpty()) continue
            val tar = File(dir, "${code}_valhalla.tar")
            val perStateDir = valhallaStateTilesDir(filesDir, code)
            val ok = isReadableValhallaTar(tar) || hasValidExtractedTilesInDir(perStateDir)
            if (!ok) return false
        }
        return true
    }

    /**
     * Safe, idempotent upgrade migration from legacy shared `valhalla_tiles/{0,1,2}` layout:
     * - NEVER deletes legacy unified tile data until [verifyInstalledGraphsReady] returns true.
     * - Deletes ONLY legacy unified entries (`0/`, `1/`, `2/`, loose root tile files) while
     *   strictly preserving all per-state subdirectories (`valhalla_tiles/<code>/`).
     * - Writes the completion marker ONLY after all legacy unified entries are actually removed,
     *   so an interrupted migration safely retries on next launch.
     */
    fun migrateLegacyUnifiedTileDirOnce(
        filesDir: File,
        verifyInstalledGraphsReady: () -> Boolean = {
            verifyInstalledPacksHaveReadablePerStateRouting(filesDir)
        },
        onLog: (String) -> Unit = {}
    ): LegacyCleanupResult {
        val marker = File(filesDir, LEGACY_CLEANUP_MARKER)
        val legacyEntries = findLegacyUnifiedEntries(filesDir)
        if (marker.exists() && legacyEntries.isEmpty()) {
            return LegacyCleanupResult(ran = false, deleted = false, freedBytes = 0L)
        }
        filesDir.mkdirs()

        if (legacyEntries.isEmpty()) {
            onLog("One-time routing migration: no legacy unified valhalla_tiles folder found")
            runCatching { marker.writeText("migrated_v2\n", Charsets.UTF_8) }
            return LegacyCleanupResult(ran = true, deleted = false, freedBytes = 0L)
        }

        val verified = runCatching { verifyInstalledGraphsReady() }.getOrDefault(false)
        if (!verified) {
            onLog("Routing migration deferred: per-state routing graph not yet verified; keeping legacy valhalla_tiles for recovery")
            return LegacyCleanupResult(
                ran = false,
                deleted = false,
                freedBytes = 0L,
                deferredUntilVerified = true
            )
        }

        var freedBytes = 0L
        var allDeleted = true
        for (entry in legacyEntries) {
            val size = if (entry.isDirectory) PackArchiveAndValidation.folderSizeBytes(entry) else entry.length()
            val ok = if (entry.isDirectory) entry.deleteRecursively() else entry.delete()
            if (ok) {
                freedBytes += size
            } else {
                allDeleted = false
            }
        }

        // Remove empty parent valhalla_tiles/ directory ONLY if no per-state subdirectories remain
        val root = valhallaTilesRootDir(filesDir)
        if (allDeleted && root.exists() && root.listFiles().orEmpty().isEmpty()) {
            root.delete()
        }

        val mb = freedBytes / (1024L * 1024L)
        onLog(
            "One-time routing migration: cleaned legacy unified valhalla_tiles " +
                "(deleted=$allDeleted, freed=${mb}MB / $freedBytes bytes)"
        )
        if (allDeleted && !hasLegacyUnifiedTiles(filesDir)) {
            runCatching { marker.writeText("migrated_v2\n", Charsets.UTF_8) }
        }
        return LegacyCleanupResult(ran = true, deleted = allDeleted, freedBytes = freedBytes)
    }
}

package com.example.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.example.data.packs.InstalledImageryPack
import com.example.i18n.AppLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.snapshotter.MapSnapshotter
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.round

/**
 * S3: Renders real offline map thumbnails for the 4 [MapDisplayMode] tiles using MapLibre
 * [MapSnapshotter] and caches PNGs in `context.cacheDir/map_type_thumbs`.
 *
 * - Uses [MapStyleBuilder.buildOfflineStyleJson] with zero route/puck features.
 * - Uses current map center (or Eugene, OR `44.0521, -123.0868` when unknown).
 * - Zoom 15 for Default/Satellite/Simple; zoom 12 for Terrain.
 * - Pixel size is `3x` dp (`252 x 252 px` for `84.dp` thumbnails).
 * - Returns `null` when required packs are missing or snapshot rendering fails so the UI cleanly
 *   displays original Compose Canvas fallback artwork.
 */
object MapTypeThumbnailGenerator {

    const val DEFAULT_LAT = 44.0521
    const val DEFAULT_LON = -123.0868
    const val THUMBNAIL_DP = 84
    const val THUMBNAIL_PX = THUMBNAIL_DP * 3 // 3x dp = 252 px
    const val ZOOM_STANDARD = 15.0
    const val ZOOM_TERRAIN = 12.0
    private const val CACHE_DIR_NAME = "map_type_thumbs"

    enum class ThumbnailStatus {
        LOADING,
        READY,
        FALLBACK
    }

    data class ThumbnailResult(
        val status: ThumbnailStatus,
        val bitmap: Bitmap? = null,
        val cacheKey: String = ""
    )

    fun zoomForMode(mode: MapDisplayMode): Double =
        if (mode == MapDisplayMode.TERRAIN) ZOOM_TERRAIN else ZOOM_STANDARD

    fun normalizeCenter(lat: Double?, lon: Double?): Pair<Double, Double> {
        val validLat = lat != null && lat.isFinite() && lat in -85.0..85.0 && (lat != 0.0 || (lon ?: 0.0) != 0.0)
        val validLon = lon != null && lon.isFinite() && lon in -180.0..180.0
        return if (validLat && validLon) lat!! to lon!! else DEFAULT_LAT to DEFAULT_LON
    }

    fun roundCoordTo001(value: Double): Double = round(value * 100.0) / 100.0

    fun buildPackVersionsSignature(
        installedPmtiles: List<Pair<String, File>>,
        installedImageryPacks: List<InstalledImageryPack>
    ): String {
        val vecPart = installedPmtiles
            .sortedBy { it.first }
            .joinToString(",") { (code, f) -> "$code:${f.length()}:${f.lastModified()}" }
        val imgPart = installedImageryPacks
            .sortedBy { it.entry.id }
            .joinToString(",") { p -> "${p.entry.id}:${p.entry.version}:${p.file.length()}" }
        return "$vecPart|$imgPart"
    }

    /**
     * Pure deterministic cache key keyed by `mode + theme + packVersions + center rounded to 0.01 deg`.
     */
    fun buildCacheKey(
        mode: MapDisplayMode,
        isNightMode: Boolean,
        packVersionsSignature: String,
        centerLat: Double?,
        centerLon: Double?
    ): String {
        val (lat, lon) = normalizeCenter(centerLat, centerLon)
        val rLat = String.format(Locale.US, "%.2f", roundCoordTo001(lat))
        val rLon = String.format(Locale.US, "%.2f", roundCoordTo001(lon))
        val theme = if (isNightMode) "night" else "day"
        val versionHash = shortSha256(packVersionsSignature)
        return "thumb_${mode.code}_${theme}_${rLat}_${rLon}_$versionHash"
    }

    fun resolveCacheFile(cacheDir: File, cacheKey: String): File {
        val dir = File(cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
        return File(dir, "$cacheKey.png")
    }

    fun shouldUseFallbackInsteadOfSnapshot(
        mode: MapDisplayMode,
        installedPmtiles: List<Pair<String, File>>,
        useDevOnlineBasemap: Boolean,
        missingImageryPack: Boolean
    ): Boolean {
        if (missingImageryPack && mode.requiresImageryPack) return true
        if (installedPmtiles.isEmpty() && !useDevOnlineBasemap) return true
        return false
    }

    /**
     * Loads a cached PNG thumbnail from `context.cacheDir`, or renders one offline via MapLibre
     * [MapSnapshotter] and writes it to disk. Never throws; returns [ThumbnailStatus.FALLBACK] on error.
     */
    suspend fun getOrRenderThumbnail(
        context: Context,
        mode: MapDisplayMode,
        isNightMode: Boolean,
        language: AppLanguage,
        installedPmtiles: List<Pair<String, File>>,
        installedImageryPacks: List<InstalledImageryPack>,
        useDevOnlineBasemap: Boolean,
        centerLat: Double?,
        centerLon: Double?,
        missingImageryPack: Boolean
    ): ThumbnailResult {
        val sig = buildPackVersionsSignature(installedPmtiles, installedImageryPacks)
        val key = buildCacheKey(mode, isNightMode, sig, centerLat, centerLon)

        if (shouldUseFallbackInsteadOfSnapshot(mode, installedPmtiles, useDevOnlineBasemap, missingImageryPack)) {
            return ThumbnailResult(status = ThumbnailStatus.FALLBACK, bitmap = null, cacheKey = key)
        }

        val cacheFile = resolveCacheFile(context.cacheDir, key)
        val cached = withContext(Dispatchers.IO) {
            if (cacheFile.isFile && cacheFile.length() > 0L) {
                runCatching { BitmapFactory.decodeFile(cacheFile.absolutePath) }.getOrNull()
            } else null
        }
        if (cached != null) {
            return ThumbnailResult(status = ThumbnailStatus.READY, bitmap = cached, cacheKey = key)
        }

        val (lat, lon) = normalizeCenter(centerLat, centerLon)
        val styleJson = withContext(Dispatchers.Default) {
            MapStyleBuilder.buildOfflineStyleJson(
                installedPmtiles = installedPmtiles,
                isNightMode = isNightMode,
                useDevOnlineBasemap = useDevOnlineBasemap,
                language = language,
                displayMode = mode,
                installedImageryPacks = installedImageryPacks
            )
        }

        val rendered = renderSnapshotBitmap(
            context = context,
            styleJson = styleJson,
            lat = lat,
            lon = lon,
            zoom = zoomForMode(mode)
        )
        if (rendered == null) {
            return ThumbnailResult(status = ThumbnailStatus.FALLBACK, bitmap = null, cacheKey = key)
        }

        withContext(Dispatchers.IO) {
            runCatching {
                pruneOldThumbnails(cacheFile.parentFile, keepPrefix = "thumb_${mode.code}_", keepFile = cacheFile)
                FileOutputStream(cacheFile).use { out ->
                    rendered.compress(Bitmap.CompressFormat.PNG, 92, out)
                }
            }
        }
        return ThumbnailResult(status = ThumbnailStatus.READY, bitmap = rendered, cacheKey = key)
    }

    private suspend fun renderSnapshotBitmap(
        context: Context,
        styleJson: String,
        lat: Double,
        lon: Double,
        zoom: Double
    ): Bitmap? = withContext(Dispatchers.Main.immediate) {
        runCatching {
            suspendCancellableCoroutine<Bitmap?> { cont ->
                val options = MapSnapshotter.Options(THUMBNAIL_PX, THUMBNAIL_PX)
                    .withStyleJson(styleJson)
                    .withPixelRatio(1f)
                    .withLogo(false)
                    .withCameraPosition(
                        CameraPosition.Builder()
                            .target(LatLng(lat, lon))
                            .zoom(zoom)
                            .tilt(0.0)
                            .bearing(0.0)
                            .build()
                    )
                val snapshotter = MapSnapshotter(context.applicationContext, options)
                cont.invokeOnCancellation { runCatching { snapshotter.cancel() } }
                snapshotter.start(
                    { snapshot ->
                        val bmp = runCatching {
                            snapshot.bitmap.copy(Bitmap.Config.ARGB_8888, false)
                        }.getOrNull()
                        if (cont.isActive) cont.resume(bmp)
                    },
                    { _ ->
                        if (cont.isActive) cont.resume(null)
                    }
                )
            }
        }.getOrNull()
    }

    private fun pruneOldThumbnails(dir: File?, keepPrefix: String, keepFile: File) {
        val files = dir?.listFiles() ?: return
        val matching = files.filter { it.name.startsWith(keepPrefix) && it != keepFile }
            .sortedByDescending { it.lastModified() }
        // Keep up to 4 most recent cached thumbnails per mode (e.g. day/night + 2 locations)
        matching.drop(4).forEach { runCatching { it.delete() } }
    }

    private fun shortSha256(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.take(6).joinToString("") { "%02x".format(it) }
    }
}

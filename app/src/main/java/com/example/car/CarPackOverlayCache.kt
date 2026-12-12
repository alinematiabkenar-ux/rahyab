package com.example.car

import com.example.data.packs.LocalPackHealthHelper
import com.example.data.packs.StatePackManager
import com.example.i18n.AppLanguage
import com.example.i18n.stringsFor
import com.example.navigation.DisplayPose
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Off-main-thread cache for the Android Auto speed/no-pack overlay (STABILITY1 B3).
 *
 * Ensures [CarMapSurfaceRenderer.refreshSpeedOverlay] never performs file I/O on the main thread
 * and never checks pack files per pose; checks run on [Dispatchers.IO] only when packs, imagery,
 * language, or dev-online mode change.
 */
data class CarPackOverlayState(
    val hasPacks: Boolean = true,
    val noPackMsg: String? = null,
    val installedPmtiles: List<Pair<String, java.io.File>> = emptyList(),
    val pmtilesLoaded: Boolean = false
)

data class CarPackOverlayKey(
    val packsTick: Long,
    val imageryTick: Long,
    val language: AppLanguage,
    val devOnlineOregonMode: Boolean
)

class CarPackOverlayCache(
    private val evaluator: (AppLanguage, Boolean) -> CarPackOverlayState
) {
    @Volatile
    private var cachedState: CarPackOverlayState = CarPackOverlayState()

    @Volatile
    private var lastKey: CarPackOverlayKey? = null

    val current: CarPackOverlayState
        get() = cachedState

    fun shouldRefreshOverlayForPose(pose: DisplayPose): Boolean = !pose.isHeadingOnly

    suspend fun refreshIfNeeded(
        key: CarPackOverlayKey,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ): Boolean {
        if (key == lastKey) return false
        val evaluated = withContext(ioDispatcher) {
            evaluator(key.language, key.devOnlineOregonMode)
        }
        cachedState = evaluated
        lastKey = key
        return true
    }

    fun reset() {
        lastKey = null
    }

    companion object {
        fun forPackManager(packManager: StatePackManager): CarPackOverlayCache =
            CarPackOverlayCache { language, devOnline ->
                val pmtiles = packManager.getInstalledPmtilesFiles()
                val hasPacks = pmtiles.isNotEmpty() || devOnline
                val msg = if (!hasPacks) {
                    LocalPackHealthHelper.describeMissingMapMessage(packManager, language)
                        ?: stringsFor(language).carNoOfflineMapMessage
                } else {
                    null
                }
                CarPackOverlayState(
                    hasPacks = hasPacks,
                    noPackMsg = msg,
                    installedPmtiles = pmtiles,
                    pmtilesLoaded = true
                )
            }
    }
}

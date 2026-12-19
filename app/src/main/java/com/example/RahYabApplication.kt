package com.example

import android.app.Application
import android.content.Context
import com.example.data.local.RahYabDatabase
import com.example.data.online.NetworkStatusMonitor
import com.example.data.packs.StatePackManager
import com.example.data.preferences.UserPreferencesRepository
import com.example.data.search.OfflinePlaceSearchEngine
import com.example.data.search.OnlineOregonDevSearchClient
import com.example.navigation.CompassTracker
import com.example.navigation.LocationTracker
import com.example.navigation.ValhallaRoutingEngine
import com.example.navigation.VoiceGuidanceManager
import com.example.util.CrashLogManager
import org.maplibre.android.MapLibre

class RahYabApplication : Application() {

    @Volatile
    var isMapLibreInitialized: Boolean = false
        private set

    private val databaseDelegate = lazy { RahYabDatabase.getInstance(this) }
    val database: RahYabDatabase by databaseDelegate

    private val preferencesDelegate = lazy { UserPreferencesRepository(this) }
    val preferencesRepository: UserPreferencesRepository by preferencesDelegate

    private val packManagerDelegate = lazy { StatePackManager(this, database.installedPackDao()) }
    val packManager: StatePackManager by packManagerDelegate

    private val imageryPackManagerDelegate = lazy { com.example.data.packs.ImageryPackManager(this) }
    val imageryPackManager: com.example.data.packs.ImageryPackManager by imageryPackManagerDelegate

    private val advancedRoadPackManagerDelegate = lazy { com.example.data.packs.AdvancedRoadDataPackManager(this) }
    val advancedRoadPackManager: com.example.data.packs.AdvancedRoadDataPackManager by advancedRoadPackManagerDelegate
    val advancedRoadDataReader: com.example.data.packs.AdvancedRoadDataReader get() = advancedRoadPackManager.reader

    // TASK 05: Optional advisory-only Outdoor & Forest pilot pack manager (NOT wired into routing or voice)
    private val outdoorPackManagerDelegate = lazy { com.example.data.packs.OutdoorPackManager(this) }
    val outdoorPackManager: com.example.data.packs.OutdoorPackManager by outdoorPackManagerDelegate

    // TASK 06: Optional offline Topography & Building Detail pilot pack manager (visual only)
    private val topoBuildingsPackManagerDelegate = lazy { com.example.data.packs.TopoBuildingsPackManager(this) }
    val topoBuildingsPackManager: com.example.data.packs.TopoBuildingsPackManager by topoBuildingsPackManagerDelegate

    private val extrasDbReaderDelegate = lazy { com.example.data.packs.ExtrasDbReader(packManager) }
    val extrasDbReader: com.example.data.packs.ExtrasDbReader by extrasDbReaderDelegate

    private val osmLaneRepositoryDelegate = lazy { com.example.data.packs.OsmLaneRepository(packManager) }
    val osmLaneRepository: com.example.data.packs.OsmLaneRepository by osmLaneRepositoryDelegate

    private val offlineSearchDelegate = lazy { OfflinePlaceSearchEngine(packManager, database.savedPlaceDao()) }
    val offlineSearchEngine: OfflinePlaceSearchEngine by offlineSearchDelegate

    private val onlineSearchDelegate = lazy { OnlineOregonDevSearchClient() }
    val onlineOregonDevSearchClient: OnlineOregonDevSearchClient by onlineSearchDelegate

    private val routingEngineDelegate = lazy {
        ValhallaRoutingEngine(this, packManager, osmLaneRepository, extrasDbReader, advancedRoadDataReader) { routes ->
            val pts = routes.flatMap { it.shape }
            if (pts.isEmpty()) emptyList() else kotlinx.coroutines.runBlocking {
                val minLat = pts.minOf { it.lat } - 0.02
                val maxLat = pts.maxOf { it.lat } + 0.02
                val minLon = pts.minOf { it.lon } - 0.02
                val maxLon = pts.maxOf { it.lon } + 0.02
                offlineSearchEngine.queryRoadHazardsInBounds(minLat, maxLat, minLon, maxLon) +
                    offlineSearchEngine.queryTrafficSignalsInBounds(minLat, maxLat, minLon, maxLon)
            }
        }
    }
    val routingEngine: ValhallaRoutingEngine by routingEngineDelegate

    private val locationTrackerDelegate = lazy { LocationTracker(this) }
    val locationTracker: LocationTracker by locationTrackerDelegate

    private val compassTrackerDelegate = lazy { CompassTracker(this) }
    val compassTracker: CompassTracker by compassTrackerDelegate

    private val voicePackManagerDelegate = lazy { com.example.voice.VoicePackManager(this) }
    val voicePackManager: com.example.voice.VoicePackManager by voicePackManagerDelegate

    private val voiceGuidanceDelegate = lazy { VoiceGuidanceManager(this, voicePackManager = voicePackManager).also { it.setTraceSink(com.example.diagnostics.GuidanceTraceStore.speechTraceSink()) } }
    val voiceGuidanceManager: VoiceGuidanceManager by voiceGuidanceDelegate

    private val networkStatusDelegate = lazy { NetworkStatusMonitor(this) }
    val networkStatusMonitor: NetworkStatusMonitor by networkStatusDelegate

    private val navigationHubDelegate = lazy { com.example.navigation.RahYabNavigationHub(this) }
    val navigationHub: com.example.navigation.RahYabNavigationHub by navigationHubDelegate

    val isPackManagerInitialized: Boolean get() = packManagerDelegate.isInitialized()
    val isCompassTrackerInitialized: Boolean get() = compassTrackerDelegate.isInitialized()
    val isVoiceGuidanceInitialized: Boolean get() = voiceGuidanceDelegate.isInitialized()
    val isRoutingEngineInitialized: Boolean get() = routingEngineDelegate.isInitialized()
    val isNetworkMonitorInitialized: Boolean get() = networkStatusDelegate.isInitialized()
    val isOfflineSearchInitialized: Boolean get() = offlineSearchDelegate.isInitialized()
    val isNavigationHubInitialized: Boolean get() = navigationHubDelegate.isInitialized()

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // Install crash handler as early as possible so even Application.onCreate crashes are captured
        runCatching { CrashLogManager.install(base) }
    }

    override fun onCreate() {
        // Install uncaught exception handler as the very first line before anything else runs
        CrashLogManager.install(this)
        super.onCreate()
        // All heavy subsystems (MapLibre, Room, PackManager, TTS, Compass, Valhalla) are
        // initialized lazily so that if a crash log is pending on next launch, MainActivity
        // can show the safe crash recovery screen without touching any of them.
        if (!android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true)) {
            com.example.util.CrashLoopGuard.onAppStart(this)
            com.example.util.MainThreadStallWatchdog.install(this)
            com.example.util.ProcessExitRecorder.recordAsync(
                context = this,
                onCrashOrAnr = { rec -> com.example.util.CrashLoopGuard.recordCrashEvent(this, rec.reasonName, rec.timestampMs) }
            )
        }
        if (CrashLogManager.readPendingCrashLog(this) == null &&
            !android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
        ) {
            Thread({
                com.example.data.packs.MapUpdateCheckWorker.schedulePeriodic(this)
            }, "rahyab-work-init").apply { isDaemon = true }.start()
        }
    }

    fun ensureMapLibreInitialized() {
        if (isMapLibreInitialized) return
        synchronized(this) {
            if (isMapLibreInitialized) return
            runCatching {
                MapLibre.getInstance(this)
                isMapLibreInitialized = true
            }.onFailure { err ->
                CrashLogManager.logError(this, "MapLibre", "MapLibre initialization failed", err)
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        com.example.util.MemoryPressureManager.onTrimMemory(this, level)
    }

    override fun onTerminate() {
        super.onTerminate()
        if (locationTrackerDelegate.isInitialized()) locationTracker.stopTracking()
        if (compassTrackerDelegate.isInitialized()) compassTracker.stop()
        if (voiceGuidanceDelegate.isInitialized()) voiceGuidanceManager.shutdown()
        if (routingEngineDelegate.isInitialized()) routingEngine.close()
        if (networkStatusDelegate.isInitialized()) networkStatusMonitor.stop()
    }
}

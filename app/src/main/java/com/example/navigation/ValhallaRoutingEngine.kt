package com.example.navigation

import android.content.Context
import com.example.data.model.UsStateInfo
import com.example.data.model.UsStatesCatalog
import com.example.data.online.OnlineHttpConfig
import com.example.data.packs.StatePackManager
import com.example.i18n.AppLanguage
import com.example.i18n.stringsFor
import com.example.util.CrashLogManager
import com.valhalla.valhalla.Valhalla
import com.valhalla.valhalla.config.ValhallaConfigFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

data class LastRouteDiagnostics(
    val maneuverCount: Int,
    val maneuversWithLaneDataCount: Int,
    val shapePointsWithSpeedLimitCount: Int,
    val totalShapePoints: Int,
    val routingTimeMs: Long,
    val traceAttributesEnriched: Boolean,
    val timestampMs: Long = System.currentTimeMillis(),
    val routingPackCode: String? = null,
    val sanityWarning: String? = null
)

/**
 * Offline turn-by-turn routing engine backed by native `valhalla-mobile` (`Valhalla`).
 * Opens each installed state pack in isolation (tar extract or per-state folder) via an LRU pool
 * and enriches routes with offline `trace_attributes` and OSM extras.
 */
class ValhallaRoutingEngine(
    private val context: Context,
    private val packManager: StatePackManager,
    private val osmLaneRepository: com.example.data.packs.OsmLaneRepository? = null,
    private val extrasDbReader: com.example.data.packs.ExtrasDbReader? = null,
    private val hazardQueryForRoutes: ((List<OfflineRoute>) -> List<com.example.data.search.RoadHazardPoint>)? = null
) {
    private val mutex = Mutex()
    private val enginePool = ValhallaEnginePool<Valhalla>(
        maxOpenEngines = ValhallaEnginePool.DEFAULT_MAX_OPEN,
        closeEngine = { it.close() }
    )

    private val _lastRouteDiagnostics = MutableStateFlow<LastRouteDiagnostics?>(null)
    val lastRouteDiagnostics: StateFlow<LastRouteDiagnostics?> = _lastRouteDiagnostics.asStateFlow()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /**
     * Checks whether all US states/regions along the corridor between [origin] and [destination]
     * are installed locally. Returns missing states if any are not installed.
     */
    fun detectMissingStatesForTrip(
        origin: LatLon,
        destination: LatLon,
        installedPackCodes: Set<String> = packManager.getInstalledRoutingPackCodes()
    ): List<UsStateInfo> {
        return UsStatesCatalog.findMissingStatesForCorridor(
            origin = origin,
            destination = destination,
            installedCodes = installedPackCodes
        )
    }

    suspend fun calculateRoutes(
        origin: LatLon,
        destination: LatLon,
        options: RouteOptions,
        headingDegrees: Float? = null,
        allowDevOnlineFallback: Boolean = false,
        preferredPackCode: String? = null,
        language: AppLanguage = AppLanguage.ENGLISH
    ): Result<List<OfflineRoute>> = withContext(Dispatchers.IO) {
        val startNanos = System.nanoTime()
        val fastestRequestJson = ValhallaResponseParser.buildRouteRequestJson(
            origin = origin,
            destination = destination,
            options = options.copy(preferShortest = false),
            headingDegrees = headingDegrees,
            alternatesCount = 2
        )
        val shortestRequestJson = ValhallaResponseParser.buildRouteRequestJson(
            origin = origin,
            destination = destination,
            options = options.copy(preferShortest = true),
            headingDegrees = headingDegrees,
            alternatesCount = 0
        )

        val installedCodes = packManager.getInstalledRoutingPackCodes()

        // 0. Select a single isolated per-state pack whose buffered bbox covers BOTH endpoints.
        val selection = RoutingPackSelector.selectPack(
            origin = origin,
            destination = destination,
            installedPackCodes = installedCodes,
            preferredPackCode = preferredPackCode
        )

        when (selection) {
            is RoutingPackSelector.SelectionResult.MissingStates -> {
                if (!allowDevOnlineFallback) {
                    val names = selection.missingStates.joinToString(", ") { it.nameEn }
                    return@withContext Result.failure(
                        MissingStatesException(
                            missingStates = selection.missingStates,
                            message = "Missing offline map pack(s) required for this route: $names. Download them to route across state lines."
                        )
                    )
                }
            }
            is RoutingPackSelector.SelectionResult.CrossStateTooLong -> {
                if (!allowDevOnlineFallback) {
                    return@withContext Result.failure(
                        MissingStatesException(
                            missingStates = emptyList(),
                            message = stringsFor(language).routingCrossStateTooLong,
                            isCrossStateTooLong = true
                        )
                    )
                }
            }
            is RoutingPackSelector.SelectionResult.Selected -> {
                val selectedCode = selection.pack.code
                val packVersion = packManager.getRoutingPackVersion(selectedCode)
                val localResult = try {
                    mutex.withLock {
                        packManager.cleanupLegacyUnifiedValhallaTilesOnce()
                        val engine = getOrCreateLocalValhallaForState(selectedCode, packVersion)
                            ?: throw IllegalStateException("Valhalla routing engine could not initialize for pack $selectedCode.")
                        ValhallaRoutePreferenceHelper.logBundledValhallaVersionOnce(context, engine)
                        val fastestRaw = ValhallaRoutePreferenceHelper.routeRawSafely(engine, origin, destination, options.copy(preferShortest = false), headingDegrees, 2)
                        val fastestParsed = ValhallaResponseParser.parseRoutes(fastestRaw)
                            .map { it.copy(travelMode = options.travelMode, routingPackCode = selectedCode) }
                        val shortestParsed = if (options.travelMode != TravelMode.DRIVE) null else runCatching {
                            val sRaw = ValhallaRoutePreferenceHelper.routeRawSafely(engine, origin, destination, options.copy(preferShortest = true), headingDegrees, 0)
                            ValhallaResponseParser.parseRoutes(sRaw).firstOrNull()?.copy(travelMode = options.travelMode, routingPackCode = selectedCode)
                        }.getOrNull()
                        val merged = ValhallaResponseParser.mergeFastestAndShortestRoutes(
                            fastestRoutes = fastestParsed, shortestRoute = shortestParsed, preferShortest = options.preferShortest
                        ).map { it.copy(travelMode = options.travelMode, routingPackCode = selectedCode) }
                        if (merged.isEmpty()) throw IllegalStateException("No offline route found between these locations.")
                        var anyTraceSucceeded = false
                        val enriched = merged.map { route ->
                            val traced = enrichRouteOffline(engine, route, options.travelMode).copy(routingPackCode = selectedCode)
                            if (traced.speedLimitsByShapeIndex.size > route.speedLimitsByShapeIndex.size) anyTraceSucceeded = true
                            traced
                        }
                        val scored = ValhallaRoutePreferenceHelper.scoreAndMaybeRetryOffline(
                            engine, origin, destination, options, headingDegrees, selectedCode, enriched,
                            enrichRoute = { r -> enrichRouteOffline(engine, r, options.travelMode) },
                            queryHazardsForRoutes = hazardQueryForRoutes
                        )
                        val elapsedMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)
                        val sanityWarning = evaluateAndLogDriveSanity(origin, destination, scored.first(), selectedCode, packVersion)
                        recordRouteDiagnostics(scored.first(), elapsedMs, anyTraceSucceeded, selectedCode, sanityWarning)
                        Result.success(scored)
                    }
                } catch (ule: UnsatisfiedLinkError) {
                    CrashLogManager.logError(context, "Valhalla", "Native Valhalla library load failed", ule)
                val errMsg = "Native Valhalla routing library failed to load on this device architecture (${ule.message.orEmpty()})."
                Result.failure(IllegalStateException(errMsg))
            } catch (t: Throwable) {
                CrashLogManager.logError(context, "Valhalla", "Offline route calculation failed ($selectedCode)", t)
                Result.failure(IllegalStateException(t.message ?: "Offline Valhalla routing failed."))
            }
                if (localResult.isSuccess || !allowDevOnlineFallback) {
                    return@withContext localResult
                }
            }
        }

        // 2. Temporary Developer Option: Public Valhalla server (FOSSGIS / openstreetmap.de)
        if (allowDevOnlineFallback) {
            return@withContext runCatching {
                val fastestParsed = executeOnlineValhallaRequest(fastestRequestJson)
                    .map { it.copy(travelMode = options.travelMode, routingPackCode = "online") }
                val shortestParsed = if (options.travelMode != TravelMode.DRIVE) null else runCatching {
                    executeOnlineValhallaRequest(shortestRequestJson)
                        .firstOrNull()?.copy(travelMode = options.travelMode, routingPackCode = "online")
                }.getOrNull()
                val merged = ValhallaResponseParser.mergeFastestAndShortestRoutes(
                    fastestRoutes = fastestParsed,
                    shortestRoute = shortestParsed,
                    preferShortest = options.preferShortest
                ).map { it.copy(travelMode = options.travelMode, routingPackCode = "online") }
                if (merged.isEmpty()) {
                    throw IllegalStateException("No route returned from public Valhalla test server.")
                }
                var anyTraceSucceeded = false
                val enriched = merged.map { route ->
                    val traced = enrichRouteOnline(route, options.travelMode)
                        .copy(routingPackCode = "online")
                    if (traced.speedLimitsByShapeIndex.size > route.speedLimitsByShapeIndex.size) {
                        anyTraceSucceeded = true
                    }
                    traced
                }
                val elapsedMs = ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)
                recordRouteDiagnostics(enriched.first(), elapsedMs, anyTraceSucceeded, "online")
                enriched
            }.onFailure { err ->
                CrashLogManager.logError(context, "ValhallaOnline", "Online dev route failed", err)
            }
        }

        Result.failure(
            IllegalStateException(
                "Offline routing tiles are not installed for this area. Download or import a state pack in Download Maps."
            )
        )
    }

    private fun enrichRouteOffline(
        engine: Valhalla,
        route: OfflineRoute,
        travelMode: TravelMode = TravelMode.DRIVE
    ): OfflineRoute {
        if (route.shape.size < 2) return route
        val traced = runCatching {
            val encoded = ValhallaResponseParser.encodePolyline6(route.shape)
            val traceRaw = ValhallaRoutePreferenceHelper.traceAttributesSafely(engine, encoded, travelMode)
            ValhallaResponseParser.enrichRouteWithTraceAttributes(route, traceRaw)
        }.onFailure { err ->
            CrashLogManager.logError(context, "ValhallaTrace", "Offline trace_attributes skipped", err)
        }.getOrDefault(route)
        return enrichRouteWithOsmExtras(traced)
    }

    private fun enrichRouteWithOsmExtras(route: OfflineRoute): OfflineRoute = runCatching {
        val hpmsLookup: ((Int, Long?) -> Int?)? = extrasDbReader?.takeIf { it.hasAnyValidExtrasDb() }?.let { db ->
            { idx, _ -> route.shape.getOrNull(idx)?.let { a -> route.shape.getOrNull(idx + 1)?.let { b ->
                db.lookupHpmsThroughLanes((a.lat + b.lat) * 0.5, (a.lon + b.lon) * 0.5, ValhallaResponseParser.bearingDegrees(a, b).toFloat())
            } } }
        }
        val repo = osmLaneRepository ?: return@runCatching LaneSectionProfiler.enrichRouteWithProfiles(route, emptyMap(), hpmsLookup)
        OsmLaneTagParser.enrichRouteWithOsmData(route, repo.loadForRoute(route), hpmsLookup)
    }.getOrDefault(route)

    private fun enrichRouteOnline(
        route: OfflineRoute,
        travelMode: TravelMode = TravelMode.DRIVE
    ): OfflineRoute {
        if (route.shape.size < 2) return route
        val traced = runCatching {
            val encoded = ValhallaResponseParser.encodePolyline6(route.shape)
            val traceReq = ValhallaResponseParser.buildTraceAttributesRequestJson(encoded, travelMode)
            val mediaType = "application/json; charset=utf-8".toMediaType()
            val req = Request.Builder()
                .url(DEV_PUBLIC_VALHALLA_TRACE_URL)
                .header("User-Agent", OnlineHttpConfig.userAgent())
                .post(traceReq.toRequestBody(mediaType))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful || body.isBlank()) return@use route
                ValhallaResponseParser.enrichRouteWithTraceAttributes(route, body)
            }
        }.onFailure { err ->
            CrashLogManager.logError(context, "ValhallaTraceOnline", "Online trace_attributes skipped", err)
        }.getOrDefault(route)
        return enrichRouteWithOsmExtras(traced)
    }

    private fun evaluateAndLogDriveSanity(
        origin: LatLon,
        destination: LatLon,
        route: OfflineRoute,
        packCode: String?,
        packVersion: String
    ): String? {
        if (route.travelMode != TravelMode.DRIVE) return null
        val pre = RoutingSanityGuard.computeLowClassMetrics(origin, destination, route)
        if (!pre.hasRoadClassData ||
            pre.straightLineMeters <= RoutingSanityGuard.MIN_STRAIGHT_LINE_METERS ||
            pre.lowClassFraction <= RoutingSanityGuard.LOW_CLASS_LENGTH_THRESHOLD
        ) {
            return null
        }
        val repo = osmLaneRepository ?: return null
        val packExtras = packCode?.let { code ->
            packManager.extrasDbFile(code).takeIf { it.exists() && it.length() > 1024L }?.let { listOf(code to it) }
        } ?: packManager.getInstalledExtrasDatabases()
        val majorNearOrigin = repo.hasMajorRoadNear(origin.lat, origin.lon, files = packExtras) == true
        val majorNearDest = repo.hasMajorRoadNear(destination.lat, destination.lon, files = packExtras) == true
        val eval = RoutingSanityGuard.evaluateDriveRoute(
            origin = origin,
            destination = destination,
            route = route,
            majorRoadsNearOrigin = majorNearOrigin,
            majorRoadsNearDestination = majorNearDest
        )
        if (!eval.shouldWarn) return null
        val warningMsg = RoutingSanityGuard.formatWarningLogMessage(packCode, packVersion, eval)
        CrashLogManager.logError(context, RoutingSanityGuard.WARNING_CODE, warningMsg)
        return warningMsg
    }

    private fun recordRouteDiagnostics(
        primaryRoute: OfflineRoute,
        routingTimeMs: Long,
        traceEnriched: Boolean,
        routingPackCode: String?,
        sanityWarning: String? = null
    ) {
        _lastRouteDiagnostics.value = LastRouteDiagnostics(
            maneuverCount = primaryRoute.maneuvers.size,
            maneuversWithLaneDataCount = primaryRoute.maneuvers.count { it.lanes.isNotEmpty() },
            shapePointsWithSpeedLimitCount = primaryRoute.speedLimitsByShapeIndex.size,
            totalShapePoints = primaryRoute.shape.size,
            routingTimeMs = routingTimeMs,
            traceAttributesEnriched = traceEnriched,
            routingPackCode = routingPackCode,
            sanityWarning = sanityWarning
        )
    }

    private fun executeOnlineValhallaRequest(requestJson: String): List<OfflineRoute> {
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val req = Request.Builder()
            .url(DEV_PUBLIC_VALHALLA_URL)
            .header("User-Agent", OnlineHttpConfig.userAgent())
            .post(requestJson.toRequestBody(mediaType))
            .build()

        return httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("Dev online Valhalla returned HTTP ${resp.code}: $body")
            }
            ValhallaResponseParser.parseRoutes(body)
        }
    }

    private fun getOrCreateLocalValhallaForState(
        stateCode: String,
        packVersion: String
    ): Valhalla? {
        val code = stateCode.lowercase()
        val currentTick = packManager.packsChangedTick.value
        return enginePool.getOrCreate(
            stateCode = code,
            packsChangedTick = currentTick,
            packVersion = packVersion
        ) {
            openIsolatedValhallaForState(code)
        }
    }

    private fun openIsolatedValhallaForState(stateCode: String): Valhalla? {
        val code = stateCode.lowercase()
        val tarFile = packManager.valhallaTarFile(code)
        if (tarFile.exists() && tarFile.length() > 512L) {
            val tarOpen = runCatching {
                val config = ValhallaConfigFactory.usingTileExtract(tarFile.absolutePath)
                Valhalla(context.applicationContext, config)
            }
            val instance = tarOpen.getOrNull()
            if (instance != null) return instance
            CrashLogManager.logError(
                context,
                "Valhalla",
                "usingTileExtract failed for $code; falling back to per-state extracted folder",
                tarOpen.exceptionOrNull()
            )
            if (!packManager.hasExtractedValhallaTilesForState(code)) {
                runCatching { packManager.extractStateTarToOwnDir(code) }
            }
        }

        val stateTilesDir = packManager.valhallaTilesDirForState(code)
        if (!packManager.hasExtractedValhallaTilesForState(code)) return null
        val dirConfig = ValhallaConfigFactory.usingTilesDir(stateTilesDir.absolutePath)
        return Valhalla(context.applicationContext, dirConfig)
    }

    suspend fun checkPackOpens(stateCode: String): Result<Unit> = withContext(Dispatchers.IO) {
        val code = stateCode.trim().lowercase()
        val version = packManager.getRoutingPackVersion(code)
        runCatching {
            mutex.withLock {
                packManager.cleanupLegacyUnifiedValhallaTilesOnce()
                getOrCreateLocalValhallaForState(code, version)
                    ?: throw IllegalStateException("No readable Valhalla tiles for $code")
            }
            Unit
        }
    }

    suspend fun runPackSelfTest(stateCode: String): RoutingPackSelfTestResult = withContext(Dispatchers.IO) {
        val code = stateCode.trim().lowercase()
        val trip = RoutingPackSelfTest.tripForState(code) ?: return@withContext RoutingPackSelfTestResult(
            stateCode = code, routeSucceeded = false, routeError = "Unknown state pack: $code"
        )
        val version = packManager.getRoutingPackVersion(code)
        val reqJson = ValhallaResponseParser.buildRouteRequestJson(
            trip.origin, trip.destination, RouteOptions(travelMode = TravelMode.DRIVE), alternatesCount = 0
        )
        var opened = false
        runCatching {
            mutex.withLock {
                packManager.cleanupLegacyUnifiedValhallaTilesOnce()
                val engine = getOrCreateLocalValhallaForState(code, version)
                    ?: throw IllegalStateException("Could not open Valhalla graph for $code")
                opened = true
                val first = ValhallaResponseParser.parseRoutes(engine.routeRaw(reqJson)).firstOrNull()
                    ?.copy(travelMode = TravelMode.DRIVE, routingPackCode = code)
                    ?: throw IllegalStateException("No route returned")
                RoutingPackSelfTest.analyzeRoute(code, enrichRouteOffline(engine, first, TravelMode.DRIVE))
            }
        }.getOrElse { err ->
            RoutingPackSelfTestResult(
                stateCode = code, openedOk = opened, openError = if (!opened) err.message else null,
                routeSucceeded = false, routeError = err.message ?: "Self test failed"
            )
        }
    }

    fun close() { enginePool.closeAll() }

    companion object {
        private const val DEV_PUBLIC_VALHALLA_URL = "https://valhalla1.openstreetmap.de/route"
        private const val DEV_PUBLIC_VALHALLA_TRACE_URL = "https://valhalla1.openstreetmap.de/trace_attributes"
    }
}

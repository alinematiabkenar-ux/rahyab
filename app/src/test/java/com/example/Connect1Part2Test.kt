package com.example

import android.content.Context
import android.os.PowerManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import com.example.data.preferences.UserSettings
import com.example.diagnostics.RouteDiagnosticsHistoryStore
import com.example.i18n.AppLanguage
import com.example.i18n.EnglishStrings
import com.example.i18n.PersianStrings
import com.example.navigation.LastRouteDiagnostics
import com.example.navigation.LatLon
import com.example.navigation.OfflineRoute
import com.example.navigation.TraceEnrichmentStatus
import com.example.navigation.TraceMatchMethod
import com.example.navigation.TravelMode
import com.example.navigation.ValhallaLongRouteTraceChunker
import com.example.navigation.ValhallaRoutePreferenceHelper
import com.example.navigation.ValhallaResponseParser
import com.example.data.packs.StatePackManager
import com.example.i18n.DistanceUnit
import com.example.ui.screens.DiagnosticsFullReportBuilder
import com.example.ui.screens.DiagnosticsPackSnapshot
import com.example.ui.screens.CarBatteryOptimizationHelper
import com.example.ui.screens.formatRoutingSectionForReport
import com.example.util.CrashLogManager
import com.valhalla.config.models.ValhallaConfig
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Connect1Part2Test {

    private lateinit var app: RahYabApplication

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        RouteDiagnosticsHistoryStore.clearForTest()
        RouteDiagnosticsHistoryStore.storageFile(app.filesDir).delete()
        CrashLogManager.clearErrorLog(app)
    }

    @After
    fun tearDown() {
        RouteDiagnosticsHistoryStore.clearForTest()
        RouteDiagnosticsHistoryStore.storageFile(app.filesDir).delete()
        CrashLogManager.clearErrorLog(app)
    }

    @Test
    fun c5_batteryCheckIntentNeverUsesRequestIgnoreAndBilingualHelpHas5Items() {
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        shadowOf(pm).setIgnoringBatteryOptimizations(app.packageName, false)
        assertFalse(CarBatteryOptimizationHelper.isBatteryUnrestricted(app))

        shadowOf(pm).setIgnoringBatteryOptimizations(app.packageName, true)
        assertTrue(CarBatteryOptimizationHelper.isBatteryUnrestricted(app))

        val intent = CarBatteryOptimizationHelper.buildBatteryOptimizationSettingsIntent(app)
        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, intent.action)
        assertFalse(
            "Must never use ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
            intent.action == Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
        )

        assertEquals(5, EnglishStrings.settingsCarHelpItems.size)
        assertEquals(5, PersianStrings.settingsCarHelpItems.size)
        assertTrue(EnglishStrings.settingsBatteryRestricted.contains("restricted", ignoreCase = true))
        assertTrue(EnglishStrings.settingsBatteryUnrestricted.contains("unrestricted", ignoreCase = true))
    }

    @Test
    fun c6_traceLimitsExpandedAnd250KmRouteChunksWithOverlapFallbackAndPersistence() {
        val baseConfig = ValhallaConfig::class.java.getDeclaredConstructor().newInstance()
        val expanded = ValhallaLongRouteTraceChunker.withExpandedTraceLimits(baseConfig)
        assertEquals(1_500_000, expanded.serviceLimits?.trace?.maxDistance)
        assertEquals(100_000, expanded.serviceLimits?.trace?.maxShape)

        // Build ~250 km north-south corridor (2.25 degrees lat ~ 250 km, 500 segments of ~500 m each)
        val shape = (0..500).map { i -> LatLon(42.5 + i * 0.0045, -123.0) }
        val chunks = ValhallaLongRouteTraceChunker.planChunks(shape)
        assertTrue("250 km route must split into >= 2 chunks, got ${chunks.size}", chunks.size >= 2)
        // Verify owned ranges are contiguous and disjoint across all shape points
        assertEquals(0, chunks.first().ownedStart)
        assertEquals(shape.lastIndex, chunks.last().ownedEnd)
        for (i in 1 until chunks.size) {
            assertEquals(chunks[i - 1].ownedEnd + 1, chunks[i].ownedStart)
            assertTrue("Expected overlap before ownedStart", chunks[i].requestStart < chunks[i].ownedStart)
        }

        val route = OfflineRoute(
            id = "long_250km",
            summaryLabel = "I-5 Corridor",
            distanceMeters = 250_000.0,
            durationSeconds = 9_000.0,
            shape = shape,
            maneuvers = emptyList(),
            travelMode = TravelMode.DRIVE
        )

        // Chunk 1 fails edge_walk -> succeeds on map_snap; Chunk 2 succeeds on edge_walk
        var requestCounter = 0
        val outcome = ValhallaLongRouteTraceChunker.executeChunkedOrSingle(route) { reqJson ->
            val obj = JSONObject(reqJson)
            val shapeMatch = obj.optString("shape_match")
            val pts = ValhallaResponseParser.decodePolyline6(obj.getString("encoded_polyline"))
            val idx = requestCounter++
            if (idx == 0 && shapeMatch == "edge_walk") {
                """{"error_code":442,"error":"Exceeds max edge_walk distance"}"""
            } else {
                val edgeJson = (0 until pts.lastIndex).joinToString(",") { e ->
                    """{"begin_shape_index":$e,"end_shape_index":${e + 1},"speed_limit":105,"lane_count":3,"way_id":${7000 + e}}"""
                }
                """{"edges":[$edgeJson]}"""
            }
        }

        assertEquals(TraceEnrichmentStatus.ENRICHED_OK, outcome.status)
        assertEquals(TraceMatchMethod.MAP_SNAP, outcome.method)
        assertEquals(chunks.size, outcome.chunkCount)
        assertTrue(outcome.chunkSummary.orEmpty().contains("#1:${TraceMatchMethod.MAP_SNAP.code}/ENRICHED_OK"))
        assertTrue(outcome.chunkSummary.orEmpty().contains("#2:${TraceMatchMethod.EDGE_WALK.code}/ENRICHED_OK"))
        // Every shape point index 0..lastIndex receives speed limit 65 mph without overlap gaps/duplicates
        for (i in shape.indices) {
            assertEquals("Missing speed limit at shape index $i", 65, outcome.route.speedLimitsByShapeIndex[i])
        }
        assertEquals(shape.size, outcome.route.speedLimitsByShapeIndex.size)

        // Verify persistence and Copy all report formatting
        val diag = LastRouteDiagnostics(
            maneuverCount = 5,
            maneuversWithLaneDataCount = 4,
            shapePointsWithSpeedLimitCount = outcome.route.speedLimitsByShapeIndex.size,
            totalShapePoints = shape.size,
            routingTimeMs = 210L,
            traceAttributesEnriched = true,
            traceMethod = outcome.method.code,
            traceStatus = outcome.status.name,
            traceChunkCount = outcome.chunkCount,
            traceChunkSummary = outcome.chunkSummary
        )
        RouteDiagnosticsHistoryStore.record(app, diag)
        RouteDiagnosticsHistoryStore.clearForTest()
        val reloaded = RouteDiagnosticsHistoryStore.ensureLoaded(app).first()
        assertEquals(outcome.chunkCount, reloaded.traceChunkCount)
        assertEquals(outcome.chunkSummary, reloaded.traceChunkSummary)

        val report = DiagnosticsFullReportBuilder.build(
            DiagnosticsFullReportBuilder.Input(
                strings = EnglishStrings,
                language = AppLanguage.ENGLISH,
                settings = UserSettings(),
                nowMs = System.currentTimeMillis(),
                lastRoute = reloaded.toLastRouteDiagnostics()
            )
        )
        assertTrue(report.contains("Trace chunks (${outcome.chunkCount}): ${outcome.chunkSummary}"))
    }

    @Test
    fun c7_noDuplicatePublicAssetsKtFilesValhallaVersionResolvedAndRoutingNotCheckedYet() {
        val candidateRoots = listOf(File("../public/assets/aistudio"), File("public/assets/aistudio"))
        val dupDir = candidateRoots.firstOrNull { it.exists() }
        if (dupDir != null) {
            val ktFiles = dupDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
            assertTrue("Expected zero duplicate .kt files in public/assets/aistudio, found $ktFiles", ktFiles.isEmpty())
        }

        // Bundled Valhalla version rejects 0.0 / unknown and logs zero error entries
        assertEquals("valhalla-mobile-0.6.4", ValhallaRoutePreferenceHelper.resolveValhallaVersion("0.0"))
        assertEquals("valhalla-mobile-0.6.4", ValhallaRoutePreferenceHelper.resolveValhallaVersion("unknown"))
        assertEquals("valhalla-mobile-0.6.4", ValhallaRoutePreferenceHelper.resolveValhallaVersion(null))
        assertEquals("3.5.1", ValhallaRoutePreferenceHelper.resolveValhallaVersion("3.5.1"))
        assertTrue(CrashLogManager.readLastErrorLines(app).isEmpty())

        // Routing section shows "Not checked yet" (EN & FA) when result is null
        val packs = listOf(
            DiagnosticsPackSnapshot(
                name = "Oregon",
                stateCode = "or",
                buildVersion = "2026-04-01",
                placesSource = "overture",
                fileSizes = StatePackManager.PackFileSizes(0L, 120_000_000L, 0L)
            )
        )
        val enReport = formatRoutingSectionForReport(packs, emptyMap(), DistanceUnit.IMPERIAL, EnglishStrings, AppLanguage.ENGLISH)
        val faReport = formatRoutingSectionForReport(packs, emptyMap(), DistanceUnit.METRIC, PersianStrings, AppLanguage.PERSIAN)
        assertTrue(enReport.contains(EnglishStrings.diagRoutingNotCheckedYet))
        assertTrue(faReport.contains(PersianStrings.diagRoutingNotCheckedYet))
    }
}

package com.example

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.RahYabDatabase
import com.example.data.online.PhotonSearchClient
import com.example.data.online.ValidatedInternetGate
import com.example.data.online.WeatherAlertsClient
import com.example.data.packs.ImageryPackManager
import com.example.data.packs.StatePackManager
import com.example.navigation.LatLon
import com.example.navigation.OfflineRoute
import com.example.navigation.TraceMatchMethod
import com.example.navigation.TravelMode
import com.example.navigation.ValhallaResponseParser
import com.example.navigation.ValhallaTraceFallbackHelper
import com.example.util.CrashLogManager
import com.example.voice.VoicePackManager
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagFixTraceAndOnlineGateTest {

    private lateinit var context: Context
    private lateinit var db: RahYabDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ValidatedInternetGate.clearForTest()
        CrashLogManager.clearErrorLog(context)
        db = Room.inMemoryDatabaseBuilder(context, RahYabDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        ValidatedInternetGate.clearForTest()
        CrashLogManager.clearErrorLog(context)
        db.close()
    }

    private fun sampleRouteWithDuplicates(): OfflineRoute = OfflineRoute(
        id = "r1",
        summaryLabel = "Test",
        distanceMeters = 1_200.0,
        durationSeconds = 90.0,
        shape = listOf(
            LatLon(44.0500, -123.0900),
            LatLon(44.0500, -123.0900), // consecutive duplicate
            LatLon(44.0520, -123.0880),
            LatLon(44.0520, -123.0880), // consecutive duplicate
            LatLon(44.0550, -123.0850)
        ),
        maneuvers = emptyList()
    )

    private val validTraceResponseJson = """
        {
          "edges": [
            {
              "begin_shape_index": 0,
              "end_shape_index": 2,
              "speed_limit": 56,
              "speed": 56,
              "lane_count": 2,
              "way_id": 123456
            }
          ]
        }
    """.trimIndent()

    @Test
    fun k3_dedupesConsecutivePoints_andRetriesExactlyOnceWithMapSnapSameFilters() {
        val route = sampleRouteWithDuplicates()
        val deduped = ValhallaTraceFallbackHelper.dedupeConsecutivePoints(route.shape)
        assertEquals(3, deduped.size)
        val expectedPolyline = ValhallaResponseParser.encodePolyline6(deduped)

        val capturedRequests = mutableListOf<String>()
        val outcome = ValhallaTraceFallbackHelper.executeWithFallback(
            route = route,
            travelMode = TravelMode.DRIVE,
            includeExtendedAttributes = true
        ) { reqJson ->
            capturedRequests += reqJson
            if (capturedRequests.size == 1) {
                """{"error_code":443,"error":"No edge_walk match found"}"""
            } else {
                validTraceResponseJson
            }
        }

        assertEquals("Must attempt edge_walk then exactly 1 map_snap retry", 2, capturedRequests.size)
        val req1 = JSONObject(capturedRequests[0])
        val req2 = JSONObject(capturedRequests[1])

        assertEquals("edge_walk", req1.getString("shape_match"))
        assertEquals("map_snap", req2.getString("shape_match"))
        assertEquals(expectedPolyline, req1.getString("encoded_polyline"))
        assertEquals(expectedPolyline, req2.getString("encoded_polyline"))
        // Exact same filters & attributes
        assertEquals(req1.getJSONObject("filters").toString(), req2.getJSONObject("filters").toString())

        assertEquals(TraceMatchMethod.MAP_SNAP, outcome.method)
        assertEquals(1, outcome.failureCount)
        assertTrue(
            "Enriched route should carry speed limits from map_snap response",
            outcome.route.speedLimitsByShapeIndex.isNotEmpty()
        )
    }

    @Test
    fun k3_bothEdgeWalkAndMapSnapFail_keepsUnenrichedRouteWithMethodNoneAndTwoFailures() {
        val route = sampleRouteWithDuplicates()
        val attempts = AtomicInteger(0)

        val outcome = ValhallaTraceFallbackHelper.executeWithFallback(
            route = route,
            travelMode = TravelMode.DRIVE
        ) {
            attempts.incrementAndGet()
            throw IllegalStateException("Simulated trace failure #${attempts.get()}")
        }

        assertEquals(2, attempts.get())
        assertEquals(TraceMatchMethod.NONE, outcome.method)
        assertEquals(2, outcome.failureCount)
        assertNotNull(outcome.lastError)
        assertTrue(outcome.route.speedLimitsByShapeIndex.isEmpty())
    }

    @Test
    fun k3_edgeWalkSuccess_executesSingleAttemptWithZeroFailures() {
        val route = sampleRouteWithDuplicates()
        val attempts = AtomicInteger(0)

        val outcome = ValhallaTraceFallbackHelper.executeWithFallback(route, TravelMode.DRIVE) {
            attempts.incrementAndGet()
            validTraceResponseJson
        }

        assertEquals(1, attempts.get())
        assertEquals(TraceMatchMethod.EDGE_WALK, outcome.method)
        assertEquals(0, outcome.failureCount)
        assertTrue(outcome.route.speedLimitsByShapeIndex.isNotEmpty())
    }

    private fun setConnectivityCapabilities(hasInternet: Boolean, hasValidated: Boolean, isWifi: Boolean = true) {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowCm = Shadows.shadowOf(cm)
        val activeNetwork = cm.activeNetwork
        if (activeNetwork != null) {
            val caps = ShadowNetworkCapabilities.newInstance()
            val shadowCaps = Shadows.shadowOf(caps)
            if (isWifi) shadowCaps.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            if (hasInternet) shadowCaps.addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (hasValidated) shadowCaps.addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            shadowCm.setNetworkCapabilities(activeNetwork, caps)
        }
    }

    @Test
    fun k4_unvalidatedNetwork_makesZeroHttpRequestsAndZeroErrorLogEntries() = runBlocking {
        // Network has INTERNET capability (e.g., captive portal / offline Wi-Fi) but NOT NET_CAPABILITY_VALIDATED
        setConnectivityCapabilities(hasInternet = true, hasValidated = false, isWifi = true)
        assertFalse(ValidatedInternetGate.hasValidatedInternet(context))

        val httpCount = AtomicInteger(0)
        val countingClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                httpCount.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody())
                    .build()
            })
            .build()

        // 1. WeatherAlertsClient
        val weatherClient = WeatherAlertsClient(context, countingClient)
        val weatherRes = weatherClient.fetchAlertsForPositionAndRoute(44.0521, -123.0868, null)
        assertTrue(weatherRes.isSuccess)
        assertTrue(weatherRes.getOrThrow().isEmpty())

        // 2. StatePackManager.fetchManifest
        val packManager = StatePackManager(context, db.installedPackDao(), countingClient)
        val manifestRes = packManager.fetchManifest("https://example.invalid/packs")
        assertTrue(manifestRes.isSuccess)

        // 3. ImageryPackManager.refreshImageryManifest
        val imageryManager = ImageryPackManager(context)
        val imageryRes = imageryManager.refreshImageryManifest("owner", "repo")
        assertTrue(imageryRes.isSuccess)
        assertEquals(null, imageryManager.manifestError.value)

        // 4. VoicePackManager / ExtraVoiceManifestRepository
        val voiceRoot = File(context.cacheDir, "diagfix_test_voices").apply { mkdirs() }
        val voicePackManager = VoicePackManager(context, voiceRoot, countingClient)
        assertFalse(voicePackManager.isOnWifi())
        voicePackManager.extraManifestRepo.refreshSync()

        // 5. PhotonSearchClient
        val photon = PhotonSearchClient(context)
        val photonRes = photon.search("coffee", 44.05, -123.08)
        assertTrue(photonRes.isSuccess)
        assertTrue(photonRes.getOrThrow().isEmpty())

        assertEquals("Must make ZERO HTTP calls without NET_CAPABILITY_VALIDATED", 0, httpCount.get())
        assertTrue(
            "Must write ZERO error log entries while offline/unvalidated",
            CrashLogManager.readLastErrorLines(context, 50).isEmpty()
        )
        assertTrue(
            "Deferred keys must be queued for retry once validated",
            ValidatedInternetGate.KEY_WEATHER in ValidatedInternetGate.pendingKeysSnapshot() &&
                ValidatedInternetGate.KEY_MAP_UPDATES in ValidatedInternetGate.pendingKeysSnapshot() &&
                ValidatedInternetGate.KEY_IMAGERY_MANIFEST in ValidatedInternetGate.pendingKeysSnapshot()
        )
    }

    @Test
    fun k4_validatedNetworkRetry_firesAtMostOncePer30Minutes() {
        var fakeNowMs = 1_760_300_000_000L
        ValidatedInternetGate.clockMs = { fakeNowMs }
        ValidatedInternetGate.markDeferred(ValidatedInternetGate.KEY_WEATHER)
        ValidatedInternetGate.markDeferred(ValidatedInternetGate.KEY_MAP_UPDATES)

        // First validated transition -> both keys are due
        val firstDue = ValidatedInternetGate.consumeDueRetriesOnValidated(
            alwaysEligibleKeys = setOf(ValidatedInternetGate.KEY_WEATHER, ValidatedInternetGate.KEY_MAP_UPDATES)
        )
        assertEquals(
            setOf(ValidatedInternetGate.KEY_WEATHER, ValidatedInternetGate.KEY_MAP_UPDATES),
            firstDue
        )

        // 5 minutes later, network flaps and becomes validated again -> MUST NOT retry (< 30 min)
        fakeNowMs += 5L * 60_000L
        ValidatedInternetGate.markDeferred(ValidatedInternetGate.KEY_WEATHER)
        val secondDue = ValidatedInternetGate.consumeDueRetriesOnValidated(
            alwaysEligibleKeys = setOf(ValidatedInternetGate.KEY_WEATHER, ValidatedInternetGate.KEY_MAP_UPDATES)
        )
        assertTrue("Retry must be suppressed within 30 minutes", secondDue.isEmpty())

        // 29m59s after first attempt -> still suppressed
        fakeNowMs = 1_760_300_000_000L + (30L * 60_000L) - 1_000L
        assertTrue(
            ValidatedInternetGate.consumeDueRetriesOnValidated(
                alwaysEligibleKeys = setOf(ValidatedInternetGate.KEY_WEATHER)
            ).isEmpty()
        )

        // Exactly 30 minutes later -> retry is allowed again!
        fakeNowMs = 1_760_300_000_000L + (30L * 60_000L)
        val thirdDue = ValidatedInternetGate.consumeDueRetriesOnValidated(
            alwaysEligibleKeys = setOf(ValidatedInternetGate.KEY_WEATHER)
        )
        assertEquals(setOf(ValidatedInternetGate.KEY_WEATHER), thirdDue)
    }
}

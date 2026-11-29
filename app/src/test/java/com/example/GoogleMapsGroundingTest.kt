package com.example

import androidx.test.core.app.ApplicationProvider
import com.example.data.online.FirebaseMapsGroundingService
import com.example.data.online.GroundedMapSource
import com.example.data.online.MapsGroundingClient
import com.example.data.online.MapsGroundingResult
import com.example.data.online.MapsGroundingUiState
import com.example.data.online.NetworkState
import com.example.data.search.PlaceSearchResult
import com.example.i18n.AppLanguage
import com.example.ui.RahYabViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GoogleMapsGroundingTest {

    @Test
    fun modelConfigAndChunkExtraction_deduplicatesAndBuildsFallbackUri() {
        assertEquals("gemini-4-hydrogen", FirebaseMapsGroundingService.MODEL_NAME)
        assertEquals(60_000L, FirebaseMapsGroundingService.REQUEST_TIMEOUT_MS)

        val chunks = listOf(
            FirebaseMapsGroundingService.RawMapsChunk(
                uri = "https://maps.google.com/?cid=111",
                title = "Vero Espresso House",
                placeId = "places/ChIJ111"
            ),
            // Duplicate placeId should be ignored
            FirebaseMapsGroundingService.RawMapsChunk(
                uri = "https://maps.google.com/?cid=111-dup",
                title = "Vero Espresso House Duplicate",
                placeId = "places/ChIJ111"
            ),
            // Missing URI should synthesize a Google Maps URL with query_place_id
            FirebaseMapsGroundingService.RawMapsChunk(
                uri = "",
                title = "Eugene Public Library",
                placeId = "ChIJ222"
            ),
            // Blank title & uri should be skipped
            FirebaseMapsGroundingService.RawMapsChunk(uri = "", title = "", placeId = "")
        )

        val sources = FirebaseMapsGroundingService.extractRawMapSources(chunks)
        assertEquals(2, sources.size)
        assertEquals("Vero Espresso House", sources[0].title)
        assertEquals("https://maps.google.com/?cid=111", sources[0].uri)
        assertEquals("places/ChIJ111", sources[0].placeId)
        assertEquals("Eugene Public Library", sources[1].title)
        assertTrue(sources[1].uri.contains("query_place_id=ChIJ222"))
    }

    @Test
    fun promptsIncludeCoordinatesAndRespectLanguage() {
        val enPrompt = FirebaseMapsGroundingService.buildSearchPrompt(
            query = "best coffee open now",
            refLat = 44.0521,
            refLon = -123.0868,
            language = AppLanguage.ENGLISH
        )
        assertTrue(enPrompt.contains("44.05210, -123.08680"))
        assertTrue(enPrompt.contains("best coffee open now"))

        val faPrompt = FirebaseMapsGroundingService.buildSearchPrompt(
            query = "پمپ بنزین شبانه‌روزی",
            refLat = 44.0521,
            refLon = -123.0868,
            language = AppLanguage.PERSIAN
        )
        assertTrue(faPrompt.contains("پمپ بنزین شبانه‌روزی"))
        assertTrue(faPrompt.contains("44.05210"))
    }

    @Test
    fun viewModelLiveMapsGrounding_respectsOfflineGateAndSurfacesSuccessAndRealErrors() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<RahYabApplication>()
        val vm = RahYabViewModel(app)
        var searchCalls = 0
        var insightCalls = 0
        var nextSearchResult: Result<MapsGroundingResult> = Result.success(
            MapsGroundingResult(
                query = "coffee near Eugene",
                summaryText = "Vero Espresso House is open until 6 PM (4.7★).",
                sources = listOf(
                    GroundedMapSource(
                        title = "Vero Espresso House",
                        uri = "https://maps.google.com/?cid=111",
                        placeId = "ChIJ111"
                    )
                )
            )
        )
        var nextInsightResult: Result<MapsGroundingResult> = Result.success(
            MapsGroundingResult(
                query = "Eugene Public Library",
                summaryText = "Open today 10 AM – 6 PM. Garage parking underneath.",
                sources = listOf(
                    GroundedMapSource(
                        title = "Eugene Public Library",
                        uri = "https://maps.google.com/?cid=222",
                        placeId = "ChIJ222"
                    )
                )
            )
        )

        vm.mapsGroundingClient = object : MapsGroundingClient {
            override suspend fun searchLiveMaps(
                query: String,
                refLat: Double,
                refLon: Double,
                language: AppLanguage
            ): Result<MapsGroundingResult> {
                searchCalls++
                return nextSearchResult
            }

            override suspend fun fetchPlaceLiveInsights(
                place: PlaceSearchResult,
                language: AppLanguage
            ): Result<MapsGroundingResult> {
                insightCalls++
                return nextInsightResult
            }
        }

        // 1. Offline mode: MUST make zero backend calls and emit offline error
        app.networkStatusMonitor.setOverrideStateForTesting(NetworkState(isOnline = false))
        vm.onSearchQueryChanged("coffee near Eugene")
        vm.searchGoogleMapsLive("coffee near Eugene")
        assertEquals(0, searchCalls)
        assertTrue(vm.mapsGroundingSearchState.value is MapsGroundingUiState.Error)

        // 2. Online mode: explicit search succeeds and surfaces grounded sources
        app.networkStatusMonitor.setOverrideStateForTesting(NetworkState(isOnline = true, isWifi = true))
        vm.searchGoogleMapsLive("coffee near Eugene")
        waitUntil { vm.mapsGroundingSearchState.value is MapsGroundingUiState.Success }
        assertEquals(1, searchCalls)
        val searchSuccess = vm.mapsGroundingSearchState.value as MapsGroundingUiState.Success
        assertEquals("Vero Espresso House", searchSuccess.result.sources.single().title)

        // 3. Online failure transparently surfaces real error message
        nextSearchResult = Result.failure(IllegalStateException("App Check attestation failed (HTTP 403)"))
        vm.searchGoogleMapsLive("coffee near Eugene")
        waitUntil { vm.mapsGroundingSearchState.value is MapsGroundingUiState.Error }
        val searchErr = vm.mapsGroundingSearchState.value as MapsGroundingUiState.Error
        assertTrue(searchErr.message.contains("403"))

        // 4. Changing query resets grounding state back to Idle
        vm.onSearchQueryChanged("gas")
        assertTrue(vm.mapsGroundingSearchState.value is MapsGroundingUiState.Idle)

        // 5. Selected place live insights: gated offline, succeeds online, clears when place cleared
        val samplePlace = PlaceSearchResult(
            id = "eugene_lib",
            name = "Eugene Public Library",
            brand = "",
            category = "library",
            address = "100 W 10th Ave",
            city = "Eugene",
            stateCode = "or",
            postcode = "97401",
            lat = 44.0489,
            lon = -123.0937,
            distanceMeters = 450.0,
            relevanceScore = 95.0,
            source = "overture"
        )
        vm.selectPlace(samplePlace)
        assertTrue(vm.placeLiveInsightsState.value is MapsGroundingUiState.Idle)

        app.networkStatusMonitor.setOverrideStateForTesting(NetworkState(isOnline = false))
        vm.fetchSelectedPlaceLiveInsights()
        assertEquals(0, insightCalls)
        assertTrue(vm.placeLiveInsightsState.value is MapsGroundingUiState.Error)

        app.networkStatusMonitor.setOverrideStateForTesting(NetworkState(isOnline = true, isWifi = true))
        vm.fetchSelectedPlaceLiveInsights()
        waitUntil { vm.placeLiveInsightsState.value is MapsGroundingUiState.Success }
        assertEquals(1, insightCalls)
        val insightSuccess = vm.placeLiveInsightsState.value as MapsGroundingUiState.Success
        assertTrue(insightSuccess.result.summaryText.contains("10 AM"))

        vm.clearSelectedPlace()
        assertTrue(vm.placeLiveInsightsState.value is MapsGroundingUiState.Idle)
    }

    private suspend fun waitUntil(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val start = System.currentTimeMillis()
        while (!predicate() && System.currentTimeMillis() - start < timeoutMs) {
            delay(20L)
        }
    }
}

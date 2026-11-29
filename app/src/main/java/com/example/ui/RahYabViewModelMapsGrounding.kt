package com.example.ui

import androidx.lifecycle.viewModelScope
import com.example.data.online.GroundedMapSource
import com.example.data.online.MapsGroundingResult
import com.example.data.online.MapsGroundingUiState
import com.example.data.online.OnlineSourceState
import com.example.data.search.PlaceSearchResult
import com.example.i18n.stringsFor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Live Google Maps Grounding ViewModel operations (Firebase AI Logic + `googleMaps` tool).
 *
 * Strictly opt-in & offline-first:
 * - Never auto-triggered while typing, browsing offline search results, or driving offline.
 * - Cross-matches grounded Google Maps places against downloaded offline state packs so
 *   drivers can immediately calculate offline turn-by-turn routes when local coverage exists.
 */
internal fun RahYabViewModel.clearMapsGroundingSearchImpl() {
    mapsGroundingSearchJob?.cancel()
    _mapsGroundingSearchState.value = MapsGroundingUiState.Idle
}

internal fun RahYabViewModel.clearPlaceLiveInsightsImpl() {
    placeLiveInsightsJob?.cancel()
    _placeLiveInsightsState.value = MapsGroundingUiState.Idle
}

internal fun RahYabViewModel.searchGoogleMapsLiveImpl(rawQuery: String) {
    val query = rawQuery.trim()
    if (query.length < 2) return
    val s = settings.value
    val str = stringsFor(s.language)
    if (!s.onlineFeaturesEnabled || !s.googleMapsOnlineSearchEnabled) {
        _mapsGroundingSearchState.value = MapsGroundingUiState.Error(str.onlineSourceStateOff)
        return
    }
    if (!networkState.value.isOnline) {
        _mapsGroundingSearchState.value = MapsGroundingUiState.Error(str.googleMapsOfflineUnavailable)
        return
    }

    // If optional Google Places API key is also configured, keep existing Places search running too.
    if (googleMapsPlacesClient?.isConfigured == true) {
        searchGoogleMapsOnlineImpl(query)
    }

    mapsGroundingSearchJob?.cancel()
    mapsGroundingSearchJob = viewModelScope.launch {
        _mapsGroundingSearchState.value = MapsGroundingUiState.Loading
        val ref = getEffectiveReferenceLocation()
        try {
            val result = mapsGroundingClient.searchLiveMaps(
                query = query,
                refLat = ref.lat,
                refLon = ref.lon,
                language = s.language
            )
            if (_searchQuery.value.trim() != query) return@launch
            result.onSuccess { raw ->
                val enrichedSources = enrichSourcesWithLocalMatches(raw.sources, ref.lat, ref.lon)
                _mapsGroundingSearchState.value = MapsGroundingUiState.Success(
                    raw.copy(sources = enrichedSources)
                )
                val detail = if (enrichedSources.isNotEmpty()) {
                    "Google Maps Live (${enrichedSources.size})"
                } else {
                    "Google Maps Live"
                }
                updateOnlineSearchSourceStatus(OnlineSourceState.ACTIVE, detail)
            }.onFailure { err ->
                val message = err.localizedMessage?.take(180)?.takeIf { it.isNotBlank() }
                    ?: str.onlineSourceStateUnavailable
                updateOnlineSearchSourceStatus(OnlineSourceState.ERROR, message.take(60))
                _mapsGroundingSearchState.value = MapsGroundingUiState.Error(message)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.localizedMessage?.take(180)?.takeIf { it.isNotBlank() }
                ?: str.onlineSourceStateUnavailable
            updateOnlineSearchSourceStatus(OnlineSourceState.ERROR, message.take(60))
            _mapsGroundingSearchState.value = MapsGroundingUiState.Error(message)
        }
    }
}

internal fun RahYabViewModel.fetchSelectedPlaceLiveInsightsImpl() {
    val place = _selectedPlace.value ?: return
    val s = settings.value
    val str = stringsFor(s.language)
    if (!s.onlineFeaturesEnabled || !s.googleMapsOnlineSearchEnabled) {
        _placeLiveInsightsState.value = MapsGroundingUiState.Error(str.onlineSourceStateOff)
        return
    }
    if (!networkState.value.isOnline) {
        _placeLiveInsightsState.value = MapsGroundingUiState.Error(str.googleMapsOfflineUnavailable)
        return
    }

    placeLiveInsightsJob?.cancel()
    val targetPlaceId = place.id
    placeLiveInsightsJob = viewModelScope.launch {
        _placeLiveInsightsState.value = MapsGroundingUiState.Loading
        try {
            val result = mapsGroundingClient.fetchPlaceLiveInsights(
                place = place,
                language = s.language
            )
            if (_selectedPlace.value?.id != targetPlaceId) return@launch
            result.onSuccess { grounded ->
                _placeLiveInsightsState.value = MapsGroundingUiState.Success(grounded)
                updateOnlineSearchSourceStatus(OnlineSourceState.ACTIVE, "Google Maps Info")
            }.onFailure { err ->
                val message = err.localizedMessage?.take(180)?.takeIf { it.isNotBlank() }
                    ?: str.onlineSourceStateUnavailable
                updateOnlineSearchSourceStatus(OnlineSourceState.ERROR, message.take(60))
                _placeLiveInsightsState.value = MapsGroundingUiState.Error(message)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.localizedMessage?.take(180)?.takeIf { it.isNotBlank() }
                ?: str.onlineSourceStateUnavailable
            updateOnlineSearchSourceStatus(OnlineSourceState.ERROR, message.take(60))
            _placeLiveInsightsState.value = MapsGroundingUiState.Error(message)
        }
    }
}

/**
 * Attempts a fast offline lookup for each grounded Google Maps place title so users with
 * downloaded state packs can route offline to grounded suggestions with one tap.
 */
private suspend fun RahYabViewModel.enrichSourcesWithLocalMatches(
    sources: List<GroundedMapSource>,
    refLat: Double,
    refLon: Double
): List<GroundedMapSource> {
    if (sources.isEmpty() || packManager.getInstalledPlacesDatabases().isEmpty()) {
        return sources
    }
    return sources.map { source ->
        val title = source.title.trim()
        if (title.length < 2) {
            source
        } else {
            val matched: PlaceSearchResult? = runCatching {
                offlineSearch.search(title, refLat, refLon, limit = 1).firstOrNull()
            }.getOrNull()
            source.copy(localMatchedPlace = matched)
        }
    }
}

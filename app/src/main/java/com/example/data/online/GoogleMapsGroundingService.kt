package com.example.data.online

import android.content.Context
import android.util.Log
import com.example.data.search.PlaceSearchResult
import com.example.i18n.AppLanguage
import com.example.i18n.stringsFor
import com.example.util.CrashLogManager
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.GoogleMaps
import com.google.firebase.ai.type.GoogleMapsGroundingChunk
import com.google.firebase.ai.type.LatLng
import com.google.firebase.ai.type.RetrievalConfig
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.ToolConfig
import com.google.firebase.ai.type.content
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.util.Locale

/**
 * A single grounded Google Maps place returned by Gemini Maps Grounding metadata.
 */
data class GroundedMapSource(
    val title: String,
    val uri: String,
    val placeId: String = "",
    val localMatchedPlace: PlaceSearchResult? = null
)

/**
 * Grounded Google Maps answer + place citations returned from Firebase AI Logic (`gemini-4-hydrogen`).
 * Strictly ephemeral in memory (never cached into local offline databases).
 */
data class MapsGroundingResult(
    val query: String,
    val summaryText: String,
    val sources: List<GroundedMapSource>
)

/**
 * UI state for live Google Maps Grounding requests (search or selected-place insights).
 */
sealed interface MapsGroundingUiState {
    data object Idle : MapsGroundingUiState
    data object Loading : MapsGroundingUiState
    data class Success(val result: MapsGroundingResult) : MapsGroundingUiState
    data class Error(val message: String) : MapsGroundingUiState
}

/**
 * Interface for live Google Maps Grounding queries to support deterministic testing.
 */
interface MapsGroundingClient {
    suspend fun searchLiveMaps(
        query: String,
        refLat: Double,
        refLon: Double,
        language: AppLanguage
    ): Result<MapsGroundingResult>

    suspend fun fetchPlaceLiveInsights(
        place: PlaceSearchResult,
        language: AppLanguage
    ): Result<MapsGroundingResult>
}

/**
 * Live Google Maps Grounding powered by Firebase AI Logic (`Firebase.ai`) using `gemini-4-hydrogen`
 * with the `googleMaps` tool and user location context (`RetrievalConfig`).
 *
 * Offline-first & zero-API-key contract:
 * - Lazily resolves `Firebase.ai` on first explicit user request only (never at app startup).
 * - Never called automatically during offline search, typing, routing, or airplane-mode driving.
 * - Uses realistic 60-second coroutine timeout and transparent error propagation.
 */
class FirebaseMapsGroundingService(
    private val context: Context
) : MapsGroundingClient {

    private val firebaseAi by lazy { Firebase.ai }

    override suspend fun searchLiveMaps(
        query: String,
        refLat: Double,
        refLon: Double,
        language: AppLanguage
    ): Result<MapsGroundingResult> {
        val cleaned = query.trim()
        if (cleaned.length < 2) {
            return Result.failure(IllegalArgumentException(stringsFor(language).googleMapsLiveEmptyError))
        }
        val prompt = buildSearchPrompt(cleaned, refLat, refLon, language)
        return executeGroundedQuery(
            displayQuery = cleaned,
            prompt = prompt,
            lat = refLat,
            lon = refLon,
            language = language
        )
    }

    override suspend fun fetchPlaceLiveInsights(
        place: PlaceSearchResult,
        language: AppLanguage
    ): Result<MapsGroundingResult> {
        val prompt = buildPlaceInsightsPrompt(place, language)
        return executeGroundedQuery(
            displayQuery = place.name,
            prompt = prompt,
            lat = place.lat,
            lon = place.lon,
            language = language
        )
    }

    private suspend fun executeGroundedQuery(
        displayQuery: String,
        prompt: String,
        lat: Double,
        lon: Double,
        language: AppLanguage
    ): Result<MapsGroundingResult> {
        val str = stringsFor(language)
        return try {
            val langCode = if (language == AppLanguage.PERSIAN) "fa" else "en"
            val model = firebaseAi.generativeModel(
                modelName = MODEL_NAME,
                tools = listOf(Tool.googleMaps(GoogleMaps())),
                toolConfig = ToolConfig(
                    retrievalConfig = RetrievalConfig.builder()
                        .setLatLng(LatLng(latitude = lat, longitude = lon))
                        .setLanguageCode(langCode)
                        .build()
                ),
                systemInstruction = content {
                    text(buildSystemInstruction(language))
                }
            )

            val response = withTimeout(REQUEST_TIMEOUT_MS) {
                model.generateContent(prompt)
            }

            val summary = response.text.orEmpty().trim()
            val rawChunks = response.candidates
                .firstOrNull()
                ?.groundingMetadata
                ?.groundingChunks
                ?.mapNotNull { it.maps }
                .orEmpty()
            val sources = extractGroundedMapSources(rawChunks)

            if (summary.isBlank() && sources.isEmpty()) {
                Result.failure(IllegalStateException(str.googleMapsLiveEmptyError))
            } else {
                Result.success(
                    MapsGroundingResult(
                        query = displayQuery,
                        summaryText = summary,
                        sources = sources
                    )
                )
            }
        } catch (e: TimeoutCancellationException) {
            Log.e(TAG, "Maps Grounding timed out for query='$displayQuery'", e)
            Result.failure(IllegalStateException(str.googleMapsLiveTimeoutError, e))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Firebase AI Maps Grounding failed for query='$displayQuery'", e)
            CrashLogManager.logError(context, TAG, "Maps Grounding failed", e)
            Result.failure(e)
        }
    }

    internal data class RawMapsChunk(
        val uri: String?,
        val title: String?,
        val placeId: String?
    )

    companion object {
        private const val TAG = "MapsGroundingService"
        const val MODEL_NAME = "gemini-4-hydrogen"
        const val REQUEST_TIMEOUT_MS = 60_000L

        internal fun buildSystemInstruction(language: AppLanguage): String {
            return if (language == AppLanguage.PERSIAN) {
                "شما دستیار زنده گوگل مپ برای اپلیکیشن مسیریابی رهیاب هستید. " +
                    "فقط بر اساس داده‌های به‌روز گوگل مپ پاسخ کوتاه، دقیق و کاربردی برای رانندگان بدهید. " +
                    "ساعات کاری فعلی، وضعیت باز/بسته بودن، امتیاز و نکات کلیدی (مانند پارکینگ یا آدرس کوتاه) را به صورت خلاصه و بدون حاشیه بیان کنید."
            } else {
                "You are a live Google Maps assistant inside the RahYab navigation app. " +
                    "Provide concise, accurate, driver-friendly answers grounded strictly in up-to-date Google Maps data. " +
                    "Highlight current hours, open/closed status, ratings, key highlights, and practical access or parking notes in 3-5 brief bullet points or short sentences."
            }
        }

        internal fun buildSearchPrompt(
            query: String,
            refLat: Double,
            refLon: Double,
            language: AppLanguage
        ): String {
            val coords = String.format(Locale.US, "%.5f, %.5f", refLat, refLon)
            return if (language == AppLanguage.PERSIAN) {
                "کاربر در نزدیکی مختصات ($coords) به دنبال این مورد در گوگل مپ است: «$query». " +
                    "بهترین گزینه‌های به‌روز و نزدیک را همراه با وضعیت ساعات کاری، امتیاز و آدرس کوتاه معرفی کن."
            } else {
                "The driver near coordinates ($coords) searched Google Maps for: \"$query\". " +
                    "List the best up-to-date nearby matches with current hours, rating, short address, and helpful driver highlights."
            }
        }

        internal fun buildPlaceInsightsPrompt(
            place: PlaceSearchResult,
            language: AppLanguage
        ): String {
            val coords = String.format(Locale.US, "%.5f, %.5f", place.lat, place.lon)
            val addrPart = place.formattedAddress.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            return if (language == AppLanguage.PERSIAN) {
                "اطلاعات زنده و به‌روز گوگل مپ برای مکان «${place.name}»$addrPart در مختصات ($coords) را خلاصه کن: " +
                    "ساعات کاری و وضعیت فعلی، امتیاز و خلاصه نظرات، و نکات کاربردی مانند پارکینگ یا ورودی."
            } else {
                "Provide up-to-date Google Maps details for \"${place.name}\"$addrPart at ($coords): " +
                    "current opening hours and status, rating and brief review highlights, and practical parking or arrival tips."
            }
        }

        internal fun extractGroundedMapSources(
            chunks: List<GoogleMapsGroundingChunk>
        ): List<GroundedMapSource> = extractRawMapSources(
            chunks.map { RawMapsChunk(uri = it.uri, title = it.title, placeId = it.placeId) }
        )

        internal fun extractRawMapSources(
            chunks: List<RawMapsChunk>
        ): List<GroundedMapSource> {
            val seenKeys = LinkedHashSet<String>()
            val out = mutableListOf<GroundedMapSource>()
            for (chunk in chunks) {
                val uri = chunk.uri?.trim().orEmpty()
                val title = chunk.title?.trim().orEmpty()
                val placeId = chunk.placeId?.trim().orEmpty()
                if (uri.isBlank() && title.isBlank()) continue
                val dedupeKey = placeId.ifBlank { uri.ifBlank { title.lowercase(Locale.US) } }
                if (!seenKeys.add(dedupeKey)) continue
                val safeUri = uri.ifBlank {
                    val encoded = android.net.Uri.encode(title)
                    if (placeId.isNotBlank()) {
                        "https://www.google.com/maps/search/?api=1&query=$encoded&query_place_id=${android.net.Uri.encode(placeId)}"
                    } else {
                        "https://www.google.com/maps/search/?api=1&query=$encoded"
                    }
                }
                out.add(
                    GroundedMapSource(
                        title = title.ifBlank { "Google Maps" },
                        uri = safeUri,
                        placeId = placeId
                    )
                )
            }
            return out
        }
    }
}

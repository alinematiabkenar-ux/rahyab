package com.example.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class ExtraVoiceManifestEntry(
    val id: String,
    val displayNameEn: String,
    val displayNameFa: String,
    val gender: String,
    val kind: VoiceModelKind,
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
    val hasEspeakData: Boolean,
    val license: String,
    val sampleUrl: String
)

data class ExtraVoiceManifest(
    val version: String,
    val voices: List<ExtraVoiceManifestEntry>
)

sealed class ExtraVoiceManifestState {
    data object Idle : ExtraVoiceManifestState()
    data class Loading(val cachedVoices: List<VoicePackSpec> = emptyList()) : ExtraVoiceManifestState()
    data object EmptyNotPublished : ExtraVoiceManifestState()
    data class Loaded(
        val version: String,
        val voices: List<VoicePackSpec>,
        val fromCache: Boolean
    ) : ExtraVoiceManifestState()
    data class Error(
        val message: String,
        val cachedVoices: List<VoicePackSpec> = emptyList()
    ) : ExtraVoiceManifestState()
}

/**
 * In-memory registry of extra manifest voices so [VoicePackCatalog.allPersianVoices],
 * [VoicePackCatalog.findById], [VoicePackManager], and [OfflineVoiceCoordinator] treat
 * manifest voices identically to built-in catalog voices.
 */
object ExtraVoiceManifestRegistry {
    private val orderedLock = Any()
    private var orderedSpecs: List<VoicePackSpec> = emptyList()
    private val byId = ConcurrentHashMap<String, VoicePackSpec>()

    fun update(specs: List<VoicePackSpec>) {
        synchronized(orderedLock) {
            val builtInIds = VoicePackCatalog.ALL_VOICES.map { it.id.lowercase() }.toSet()
            val filtered = specs.filter { it.id.isNotBlank() && it.id.lowercase() !in builtInIds }
            orderedSpecs = filtered
            byId.clear()
            filtered.forEach { byId[it.id.lowercase()] = it }
        }
    }

    fun currentSpecs(): List<VoicePackSpec> = synchronized(orderedLock) { orderedSpecs }

    fun findById(id: String?): VoicePackSpec? {
        if (id.isNullOrBlank()) return null
        return byId[id.lowercase()]
    }

    fun clearForTest() {
        synchronized(orderedLock) {
            orderedSpecs = emptyList()
            byId.clear()
        }
    }
}

object ExtraVoiceManifestParser {
    const val EXTRA_MANIFEST_URL =
        "https://github.com/alinematiabkenar-ux/rahyab/releases/download/voices-extra/voice_manifest.json"
    const val CACHE_FILE_NAME = "extra_manifest.json"
    const val ERROR_SHA256_MISMATCH = "sha256_mismatch"

    private const val DEFAULT_SAMPLE_FA =
        "در ۳۰۰ متری، در چراغ راهنمایی دوم به راست بپیچید به Oak Street."

    fun parse(jsonText: String): ExtraVoiceManifest {
        val root = JSONObject(jsonText)
        val version = root.optString("version", "").trim()
        val arr = root.optJSONArray("voices")
        val entries = mutableListOf<ExtraVoiceManifestEntry>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                val url = obj.optString("url", "").trim()
                if (id.isEmpty() || url.isEmpty()) continue
                val kindStr = obj.optString("kind", "VITS").trim().uppercase()
                val kind = if (kindStr == "MATCHA") VoiceModelKind.MATCHA else VoiceModelKind.VITS
                entries += ExtraVoiceManifestEntry(
                    id = id,
                    displayNameEn = obj.optString("displayNameEn", id).trim().ifEmpty { id },
                    displayNameFa = obj.optString("displayNameFa", id).trim().ifEmpty { id },
                    gender = obj.optString("gender", "unknown").trim().lowercase().ifEmpty { "unknown" },
                    kind = kind,
                    url = url,
                    sizeBytes = obj.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                    sha256 = obj.optString("sha256", "").trim().lowercase(),
                    hasEspeakData = obj.optBoolean("hasEspeakData", false),
                    license = obj.optString("license", "").trim(),
                    sampleUrl = obj.optString("sampleUrl", "").trim()
                )
            }
        }
        return ExtraVoiceManifest(version = version, voices = entries)
    }

    fun toVoicePackSpecs(manifest: ExtraVoiceManifest): List<VoicePackSpec> {
        val builtInIds = VoicePackCatalog.ALL_VOICES.map { it.id.lowercase() }.toSet()
        return manifest.voices
            .filter { it.id.lowercase() !in builtInIds }
            .map { e ->
                VoicePackSpec(
                    id = e.id,
                    archiveName = e.id,
                    displayNameEn = e.displayNameEn,
                    displayNameFa = e.displayNameFa,
                    descriptionEn = e.license.ifBlank { "Offline Persian voice" },
                    descriptionFa = e.license.ifBlank { "صدای آفلاین فارسی" },
                    language = VoicePackLanguage.PERSIAN,
                    estimatedBytes = e.sizeBytes.coerceAtLeast(1024L * 1024L),
                    sampleTextEn = DEFAULT_SAMPLE_FA,
                    sampleTextFa = DEFAULT_SAMPLE_FA,
                    modelKind = e.kind,
                    customDownloadUrl = e.url,
                    expectedSha256 = e.sha256.takeIf { it.isNotBlank() },
                    hasEspeakData = e.hasEspeakData,
                    gender = e.gender,
                    sampleUrl = e.sampleUrl.takeIf { it.isNotBlank() },
                    license = e.license,
                    isExtraManifestVoice = true
                )
            }
    }

    fun verifyExpectedSha256(actualSha256: String, expectedSha256: String?): Boolean {
        val expected = expectedSha256?.trim()?.lowercase().orEmpty()
        if (expected.isEmpty()) return true
        return actualSha256.trim().lowercase() == expected
    }
}

/**
 * A1: Downloads and caches `filesDir/voices/extra_manifest.json` from the `voices-extra` release
 * on Wi-Fi, falls back to the cached copy offline, and reports [ExtraVoiceManifestState.EmptyNotPublished]
 * on HTTP 404.
 */
class ExtraVoiceManifestRepository(
    private val voicesRootDir: File,
    private val okHttpClient: OkHttpClient,
    private val isOnWifiProvider: () -> Boolean,
    private val manifestUrl: String = ExtraVoiceManifestParser.EXTRA_MANIFEST_URL,
    private val onManifestUpdated: () -> Unit = {}
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheFile: File get() = File(voicesRootDir, ExtraVoiceManifestParser.CACHE_FILE_NAME)

    private val _state = MutableStateFlow<ExtraVoiceManifestState>(ExtraVoiceManifestState.Idle)
    val state: StateFlow<ExtraVoiceManifestState> = _state.asStateFlow()

    init {
        loadCachedIfAvailable()
    }

    fun loadCachedIfAvailable(): ExtraVoiceManifest? {
        if (!cacheFile.isFile) return null
        val parsed = runCatching { ExtraVoiceManifestParser.parse(cacheFile.readText(Charsets.UTF_8)) }.getOrNull()
            ?: return null
        val specs = ExtraVoiceManifestParser.toVoicePackSpecs(parsed)
        ExtraVoiceManifestRegistry.update(specs)
        _state.value = if (specs.isEmpty()) {
            ExtraVoiceManifestState.EmptyNotPublished
        } else {
            ExtraVoiceManifestState.Loaded(parsed.version, specs, fromCache = true)
        }
        return parsed
    }

    fun refreshAsync() {
        scope.launch { refreshSync() }
    }

    fun refreshSync(): ExtraVoiceManifestState {
        val cached = runCatching {
            if (cacheFile.isFile) ExtraVoiceManifestParser.parse(cacheFile.readText(Charsets.UTF_8)) else null
        }.getOrNull()
        val cachedSpecs = cached?.let { ExtraVoiceManifestParser.toVoicePackSpecs(it) }.orEmpty()

        if (!isOnWifiProvider()) {
            com.example.data.online.ValidatedInternetGate.markDeferred(com.example.data.online.ValidatedInternetGate.KEY_EXTRA_VOICES)
            val offlineState = if (cached != null && cachedSpecs.isNotEmpty()) {
                ExtraVoiceManifestRegistry.update(cachedSpecs)
                ExtraVoiceManifestState.Loaded(cached.version, cachedSpecs, fromCache = true)
            } else ExtraVoiceManifestState.EmptyNotPublished
            _state.value = offlineState
            return offlineState
        }

        _state.value = ExtraVoiceManifestState.Loading(cachedSpecs)
        val req = Request.Builder().url(manifestUrl).build()
        return try {
            okHttpClient.newCall(req).execute().use { resp ->
                if (resp.code == 404) {
                    ExtraVoiceManifestRegistry.update(emptyList())
                    _state.value = ExtraVoiceManifestState.EmptyNotPublished
                    return ExtraVoiceManifestState.EmptyNotPublished
                }
                if (!resp.isSuccessful) {
                    val fallback = if (cached != null && cachedSpecs.isNotEmpty()) {
                        ExtraVoiceManifestState.Loaded(cached.version, cachedSpecs, fromCache = true)
                    } else {
                        ExtraVoiceManifestState.Error("HTTP ${resp.code}", cachedSpecs)
                    }
                    _state.value = fallback
                    return fallback
                }
                val bodyText = resp.body?.string().orEmpty()
                val parsed = ExtraVoiceManifestParser.parse(bodyText)
                voicesRootDir.mkdirs()
                cacheFile.writeText(bodyText, Charsets.UTF_8)
                val specs = ExtraVoiceManifestParser.toVoicePackSpecs(parsed)
                ExtraVoiceManifestRegistry.update(specs)
                onManifestUpdated()
                val next = if (specs.isEmpty()) {
                    ExtraVoiceManifestState.EmptyNotPublished
                } else {
                    ExtraVoiceManifestState.Loaded(parsed.version, specs, fromCache = false)
                }
                _state.value = next
                next
            }
        } catch (t: Throwable) {
            val fallback = if (cached != null && cachedSpecs.isNotEmpty()) {
                ExtraVoiceManifestRegistry.update(cachedSpecs)
                ExtraVoiceManifestState.Loaded(cached.version, cachedSpecs, fromCache = true)
            } else {
                ExtraVoiceManifestState.Error(t.message ?: "Network error", cachedSpecs)
            }
            _state.value = fallback
            fallback
        }
    }
}

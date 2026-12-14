package com.example.util

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import com.example.RahYabApplication
import com.example.i18n.AppLanguage
import com.example.i18n.AppStrings
import com.example.i18n.BilingualFormatter
import com.example.voice.TranslitDictionaryHolder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class MemoryTrimEvent(
    val timestampMs: Long,
    val level: Int,
    val levelName: String,
    val releasedItems: List<String>,
    val availMemMb: Long,
    val lowMemory: Boolean
)

/** Testable abstraction of releasable in-memory caches and secondary native engines. */
interface MemoryTrimTargets {
    fun trimVoice(critical: Boolean): List<String>
    fun trimSecondaryValhallaEngines(): List<String>
    fun clearSearchCaches(): Int
    fun dropTranslitDictionaryIfIdle(): Boolean
}

/**
 * R2: Responds to Android memory pressure (`onTrimMemory`) without interrupting active navigation.
 *
 * - `TRIM_MEMORY_RUNNING_LOW` (10) / `TRIM_MEMORY_BACKGROUND` (40) or higher: clears voice
 *   pre-render cache, unloads secondary TTS model (keeping the active voice), closes secondary
 *   Valhalla engine (keeping the active state), and clears in-memory search caches.
 * - `TRIM_MEMORY_RUNNING_CRITICAL` (15) or `TRIM_MEMORY_COMPLETE` (80): also drops the
 *   street-name transliteration dictionary when no Persian utterance is pending.
 * - Logs each trim event (level, released items, available memory) to diagnostics.
 */
object MemoryPressureManager {
    const val MAX_EVENTS = 15

    private val lock = Any()
    private val _events = MutableStateFlow<List<MemoryTrimEvent>>(emptyList())
    val events: StateFlow<List<MemoryTrimEvent>> = _events.asStateFlow()

    fun isLowOrBackground(level: Int): Boolean =
        level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND

    fun isCriticalOrComplete(level: Int): Boolean =
        level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE

    fun onTrimMemory(app: RahYabApplication, level: Int) {
        if (!isLowOrBackground(level)) return
        val memInfo = readMemoryInfo(app)
        val activeStateCode = if (app.isNavigationHubInitialized) {
            app.navigationHub.navigationState.value.route?.routingPackCode
        } else null

        val targets = object : MemoryTrimTargets {
            override fun trimVoice(critical: Boolean): List<String> =
                if (app.isVoiceGuidanceInitialized) app.voiceGuidanceManager.trimMemory(critical) else emptyList()

            override fun trimSecondaryValhallaEngines(): List<String> =
                if (app.isRoutingEngineInitialized) {
                    app.routingEngine.trimSecondaryEngines(activeStateCode).map { "valhalla_engine:$it" }
                } else emptyList()

            override fun clearSearchCaches(): Int =
                if (app.isOfflineSearchInitialized) app.offlineSearchEngine.clearInMemoryCaches() else 0

            override fun dropTranslitDictionaryIfIdle(): Boolean {
                // Only needed if VoiceGuidanceManager wasn't initialized (otherwise trimVoice handled it)
                if (app.isVoiceGuidanceInitialized) return false
                return TranslitDictionaryHolder.dropCachedDictionary()
            }
        }
        handleTrim(
            level = level,
            targets = targets,
            availMemMb = memInfo.first,
            lowMemory = memInfo.second
        )
    }

    fun handleTrim(
        level: Int,
        targets: MemoryTrimTargets,
        availMemMb: Long,
        lowMemory: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): MemoryTrimEvent? {
        if (!isLowOrBackground(level)) return null
        val critical = isCriticalOrComplete(level)
        val released = mutableListOf<String>()

        runCatching { released.addAll(targets.trimVoice(critical)) }
        runCatching { released.addAll(targets.trimSecondaryValhallaEngines()) }
        runCatching {
            val cleared = targets.clearSearchCaches()
            if (cleared > 0) released.add("search_cache($cleared)")
        }
        if (critical && "translit_dictionary" !in released) {
            runCatching {
                if (targets.dropTranslitDictionaryIfIdle()) released.add("translit_dictionary")
            }
        }

        val event = MemoryTrimEvent(
            timestampMs = nowMs,
            level = level,
            levelName = levelName(level),
            releasedItems = released,
            availMemMb = availMemMb.coerceAtLeast(0L),
            lowMemory = lowMemory
        )
        synchronized(lock) {
            _events.value = (listOf(event) + _events.value).take(MAX_EVENTS)
        }
        return event
    }

    private fun readMemoryInfo(context: Context): Pair<Long, Boolean> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return 0L to false
        val info = ActivityManager.MemoryInfo()
        runCatching { am.getMemoryInfo(info) }
        return (info.availMem / (1024L * 1024L)) to info.lowMemory
    }

    fun levelName(level: Int): String = when (level) {
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> "RUNNING_MODERATE"
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW"
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL"
        ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> "UI_HIDDEN"
        ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "BACKGROUND"
        ComponentCallbacks2.TRIM_MEMORY_MODERATE -> "MODERATE"
        ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "COMPLETE"
        else -> "LEVEL($level)"
    }

    fun formatSectionForReport(
        events: List<MemoryTrimEvent>,
        strings: AppStrings,
        language: AppLanguage
    ): String = buildString {
        appendLine("[${strings.diagSectionMemoryTrim}]")
        if (events.isEmpty()) {
            append(strings.diagNoMemoryTrims)
        } else {
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            events.take(MAX_EVENTS).forEachIndexed { idx, e ->
                val ts = BilingualFormatter.localizeDigits(fmt.format(Date(e.timestampMs)), language)
                val released = if (e.releasedItems.isEmpty()) "none" else e.releasedItems.joinToString(", ")
                append("${idx + 1}. $ts | ${e.levelName}(${e.level}) | avail=${e.availMemMb}MB lowMem=${e.lowMemory} | released=$released")
                if (idx < events.take(MAX_EVENTS).lastIndex) appendLine()
            }
        }
    }

    fun resetForTest() {
        synchronized(lock) { _events.value = emptyList() }
    }
}

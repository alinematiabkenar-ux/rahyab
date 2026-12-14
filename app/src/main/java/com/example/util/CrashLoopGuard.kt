package com.example.util

import android.content.Context
import com.example.data.preferences.UserSettings
import com.example.data.preferences.VoiceEngineMode
import com.example.diagnostics.SimpleFlatJson
import com.example.i18n.AppStrings
import com.example.map.MapDisplayMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Feature context active when a crash or ANR occurred (R3). */
enum class CrashFeatureContext(val tag: String) {
    NONE("none"),
    MAP_MODE_IMAGERY("map_mode_imagery"),
    BUILT_IN_VOICE("built_in_voice"),
    TURN_FOCUS_3D("turn_focus_3d"),
    CAR_RENDERER("car_renderer"),
    ROUTE_CALCULATION("route_calculation");

    companion object {
        fun fromTag(tag: String?): CrashFeatureContext =
            entries.find { it.tag.equals(tag?.trim(), ignoreCase = true) } ?: NONE
    }
}

data class CrashEventRecord(
    val timestampMs: Long,
    val reason: String,
    val feature: CrashFeatureContext
)

data class SafeModeState(
    val active: Boolean = false,
    val startedAtMs: Long = 0L,
    val recentCrashCount: Int = 0,
    val triggerFeature: CrashFeatureContext = CrashFeatureContext.NONE,
    val lastCrashReason: String = "",
    val forceDefaultMapMode: Boolean = false,
    val forceSystemVoice: Boolean = false,
    val disableTurnFocus3D: Boolean = false,
    val simplifyCarRenderer: Boolean = false,
    val simplifyRouteExtras: Boolean = false
)

/**
 * R3: Detects crash loops (2 crashes/ANRs within 10 minutes) and activates temporary Safe Mode
 * overrides without modifying the user's persisted DataStore settings.
 *
 * Safe mode NEVER disables offline routing, GPS, the base map, or navigation itself.
 * Auto-clears after 30 crash-free minutes or immediately when the user taps "Restore settings".
 */
object CrashLoopGuard {
    const val CRASH_LOOP_WINDOW_MS = 10 * 60 * 1000L
    const val CRASH_LOOP_THRESHOLD = 2
    const val HEALTHY_AUTO_CLEAR_MS = 30 * 60 * 1000L
    private const val DEDUP_WINDOW_MS = 5_000L
    private const val MAX_HISTORY = 10

    private const val PREFS_NAME = "rahyab_crash_loop_guard"
    private const val KEY_APP_STARTS = "app_starts"
    private const val KEY_CRASH_EVENTS = "crash_events"
    private const val KEY_ACTIVE_FEATURE = "active_feature_tag"
    private const val KEY_SAFE_ACTIVE = "safe_mode_active"
    private const val KEY_SAFE_STARTED_AT = "safe_mode_started_at_ms"
    private const val KEY_SAFE_FEATURE = "safe_mode_trigger_feature"
    private const val KEY_SAFE_REASON = "safe_mode_last_reason"
    private const val KEY_SAFE_COUNT = "safe_mode_crash_count"

    private val lock = Any()
    private val _safeModeState = MutableStateFlow(SafeModeState())
    val safeModeState: StateFlow<SafeModeState> = _safeModeState.asStateFlow()

    @Volatile private var activeFeature: CrashFeatureContext = CrashFeatureContext.NONE
    @Volatile private var healthyCheckFuture: ScheduledFuture<*>? = null
    private val scheduler by lazy {
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "rahyab-safe-mode-timer").apply { isDaemon = true }
        }
    }

    fun currentFeatureContext(): CrashFeatureContext = activeFeature

    fun setActiveFeatureContext(context: Context?, feature: CrashFeatureContext) {
        if (activeFeature == feature) return
        activeFeature = feature
        if (context != null) {
            runCatching {
                context.applicationContext
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_ACTIVE_FEATURE, feature.tag)
                    .apply()
            }
        }
    }

    /** Records an app start and activates or auto-clears Safe Mode based on recent crash history. */
    fun onAppStart(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
        scheduleAutoClear: Boolean = true
    ): SafeModeState {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val state = synchronized(lock) {
            val starts = parseStarts(prefs.getString(KEY_APP_STARTS, null))
            val updatedStarts = (starts + nowMs).takeLast(MAX_HISTORY)
            val crashes = pruneCrashes(parseCrashes(prefs.getString(KEY_CRASH_EVENTS, null)), nowMs)
            val recent = crashes.filter { nowMs - it.timestampMs in 0L..CRASH_LOOP_WINDOW_MS }

            val nextState = if (recent.size >= CRASH_LOOP_THRESHOLD) {
                val latest = recent.maxByOrNull { it.timestampMs }!!
                buildSafeModeState(
                    startedAtMs = nowMs,
                    recentCrashCount = recent.size,
                    triggerFeature = latest.feature,
                    lastCrashReason = latest.reason
                )
            } else {
                val existing = loadSafeModeStateLocked(prefs)
                if (existing.active && nowMs - existing.startedAtMs >= HEALTHY_AUTO_CLEAR_MS) {
                    SafeModeState()
                } else {
                    existing
                }
            }

            prefs.edit()
                .putString(KEY_APP_STARTS, updatedStarts.joinToString(","))
                .putString(KEY_CRASH_EVENTS, encodeCrashes(crashes))
                .applySafeState(nextState)
                .apply()

            _safeModeState.value = nextState
            nextState
        }
        if (scheduleAutoClear && state.active) {
            scheduleHealthyAutoClearCheck(appCtx, state.startedAtMs)
        }
        return state
    }

    /** Records a Java crash synchronously (called from CrashLogManager before process exits). */
    fun recordJavaCrash(
        context: Context,
        throwable: Throwable,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val reason = "JAVA_CRASH:${throwable.javaClass.simpleName}"
        recordCrashEvent(context, reason, nowMs, synchronousCommit = true)
    }

    /**
     * Records a crash or ANR event (from Java uncaught handler or R1 ProcessExitRecorder).
     * Deduplicates within [DEDUP_WINDOW_MS] so a single Java crash is never double-counted
     * when Android's ApplicationExitInfo also reports it on the next launch.
     */
    fun recordCrashEvent(
        context: Context,
        reason: String,
        timestampMs: Long = System.currentTimeMillis(),
        featureOverride: CrashFeatureContext? = null,
        synchronousCommit: Boolean = false
    ): SafeModeState {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val state = synchronized(lock) {
            val persistedFeature = CrashFeatureContext.fromTag(prefs.getString(KEY_ACTIVE_FEATURE, null))
            val feature = featureOverride ?: activeFeature.takeIf { it != CrashFeatureContext.NONE } ?: persistedFeature
            val existing = pruneCrashes(parseCrashes(prefs.getString(KEY_CRASH_EVENTS, null)), timestampMs)

            val isDuplicate = existing.any { kotlin.math.abs(it.timestampMs - timestampMs) <= DEDUP_WINDOW_MS }
            val updated = if (isDuplicate) {
                existing
            } else {
                (existing + CrashEventRecord(timestampMs, reason.take(80), feature))
                    .sortedBy { it.timestampMs }
                    .takeLast(MAX_HISTORY)
            }

            val refNow = maxOf(timestampMs, System.currentTimeMillis())
            val recent = updated.filter { kotlin.math.abs(refNow - it.timestampMs) <= CRASH_LOOP_WINDOW_MS }
            val nextState = if (recent.size >= CRASH_LOOP_THRESHOLD) {
                val latest = recent.maxByOrNull { it.timestampMs }!!
                buildSafeModeState(
                    startedAtMs = if (_safeModeState.value.active) _safeModeState.value.startedAtMs else refNow,
                    recentCrashCount = recent.size,
                    triggerFeature = latest.feature,
                    lastCrashReason = latest.reason
                )
            } else {
                _safeModeState.value
            }

            val editor = prefs.edit()
                .putString(KEY_CRASH_EVENTS, encodeCrashes(updated))
                .applySafeState(nextState)
            if (synchronousCommit) editor.commit() else editor.apply()

            _safeModeState.value = nextState
            nextState
        }
        return state
    }

    /** Auto-clears Safe Mode if the app has run 30 minutes without a crash since Safe Mode started. */
    fun checkAutoClearIfHealthy(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return synchronized(lock) {
            val cur = _safeModeState.value
            if (!cur.active) return@synchronized false
            if (nowMs - cur.startedAtMs < HEALTHY_AUTO_CLEAR_MS) return@synchronized false
            val crashes = parseCrashes(prefs.getString(KEY_CRASH_EVENTS, null))
            val crashedSinceStart = crashes.any { it.timestampMs > cur.startedAtMs }
            if (crashedSinceStart) return@synchronized false
            val cleared = SafeModeState()
            prefs.edit()
                .putString(KEY_CRASH_EVENTS, "[]")
                .applySafeState(cleared)
                .apply()
            _safeModeState.value = cleared
            healthyCheckFuture?.cancel(false)
            healthyCheckFuture = null
            true
        }
    }

    /** Clears Safe Mode immediately when the user taps "Restore settings" without altering saved prefs. */
    fun restoreNormalSettings(context: Context) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        synchronized(lock) {
            val cleared = SafeModeState()
            prefs.edit()
                .putString(KEY_CRASH_EVENTS, "[]")
                .applySafeState(cleared)
                .apply()
            _safeModeState.value = cleared
            healthyCheckFuture?.cancel(false)
            healthyCheckFuture = null
        }
    }

    /**
     * Applies temporary Safe Mode overrides to [saved] settings without changing persisted DataStore.
     * NEVER disables offline routing, GPS, the base map, or navigation itself.
     */
    fun applySafeModeOverrides(saved: UserSettings, state: SafeModeState = _safeModeState.value): UserSettings {
        if (!state.active) return saved
        val safeVoiceConfig = if (state.forceSystemVoice) {
            saved.voiceConfig.copy(
                engineMode = VoiceEngineMode.SYSTEM,
                engineUserSelected = true
            )
        } else saved.voiceConfig

        return saved.copy(
            mapDisplayMode = if (state.forceDefaultMapMode) MapDisplayMode.CITY else saved.mapDisplayMode,
            carMapDisplayMode = if (state.forceDefaultMapMode || state.simplifyCarRenderer) MapDisplayMode.DRIVE_SIMPLE else saved.carMapDisplayMode,
            voiceConfig = safeVoiceConfig,
            turnFocusModeEnabled = if (state.disableTurnFocus3D || state.simplifyCarRenderer) false else saved.turnFocusModeEnabled,
            is3DView = if (state.disableTurnFocus3D) false else saved.is3DView,
            show3DBuildings = if (state.disableTurnFocus3D || state.simplifyCarRenderer || state.simplifyRouteExtras) false else saved.show3DBuildings,
            laneHighlightOnMapEnabled = if (state.simplifyRouteExtras) false else saved.laneHighlightOnMapEnabled
        )
    }

    fun describeDisabledSummary(state: SafeModeState, strings: AppStrings): String {
        val parts = mutableListOf<String>()
        if (state.forceDefaultMapMode) parts.add(strings.safeModeDisabledMapMode)
        if (state.forceSystemVoice) parts.add(strings.safeModeDisabledBuiltInVoice)
        when (state.triggerFeature) {
            CrashFeatureContext.TURN_FOCUS_3D -> parts.add(strings.safeModeDisabledTurnFocus3D)
            CrashFeatureContext.CAR_RENDERER -> parts.add(strings.safeModeDisabledCarRenderer)
            CrashFeatureContext.ROUTE_CALCULATION -> parts.add(strings.safeModeDisabledRouteExtras)
            else -> Unit
        }
        return String.format(strings.safeModeBannerMessageFormat, parts.joinToString(", "))
    }

    private fun buildSafeModeState(
        startedAtMs: Long,
        recentCrashCount: Int,
        triggerFeature: CrashFeatureContext,
        lastCrashReason: String
    ): SafeModeState = SafeModeState(
        active = true,
        startedAtMs = startedAtMs,
        recentCrashCount = recentCrashCount,
        triggerFeature = triggerFeature,
        lastCrashReason = lastCrashReason,
        forceDefaultMapMode = true,
        forceSystemVoice = true,
        disableTurnFocus3D = triggerFeature == CrashFeatureContext.TURN_FOCUS_3D,
        simplifyCarRenderer = triggerFeature == CrashFeatureContext.CAR_RENDERER,
        simplifyRouteExtras = triggerFeature == CrashFeatureContext.ROUTE_CALCULATION
    )

    private fun scheduleHealthyAutoClearCheck(appCtx: Context, startedAtMs: Long) {
        val delayMs = (HEALTHY_AUTO_CLEAR_MS - (System.currentTimeMillis() - startedAtMs)).coerceAtLeast(1_000L)
        healthyCheckFuture?.cancel(false)
        healthyCheckFuture = scheduler.schedule({
            runCatching { checkAutoClearIfHealthy(appCtx) }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun loadSafeModeStateLocked(prefs: android.content.SharedPreferences): SafeModeState {
        if (!prefs.getBoolean(KEY_SAFE_ACTIVE, false)) return SafeModeState()
        val startedAt = prefs.getLong(KEY_SAFE_STARTED_AT, 0L)
        val feature = CrashFeatureContext.fromTag(prefs.getString(KEY_SAFE_FEATURE, null))
        val reason = prefs.getString(KEY_SAFE_REASON, "").orEmpty()
        val count = prefs.getInt(KEY_SAFE_COUNT, CRASH_LOOP_THRESHOLD)
        return buildSafeModeState(startedAt, count, feature, reason)
    }

    private fun android.content.SharedPreferences.Editor.applySafeState(state: SafeModeState): android.content.SharedPreferences.Editor {
        return putBoolean(KEY_SAFE_ACTIVE, state.active)
            .putLong(KEY_SAFE_STARTED_AT, state.startedAtMs)
            .putString(KEY_SAFE_FEATURE, state.triggerFeature.tag)
            .putString(KEY_SAFE_REASON, state.lastCrashReason)
            .putInt(KEY_SAFE_COUNT, state.recentCrashCount)
    }

    private fun pruneCrashes(items: List<CrashEventRecord>, nowMs: Long): List<CrashEventRecord> {
        val dayMs = 24 * 60 * 60 * 1000L
        return items.filter { nowMs - it.timestampMs <= dayMs }.takeLast(MAX_HISTORY)
    }

    private fun parseStarts(raw: String?): List<Long> =
        raw.orEmpty().split(',').mapNotNull { it.trim().toLongOrNull() }

    private fun encodeCrashes(items: List<CrashEventRecord>): String = buildString {
        append('[')
        items.forEachIndexed { idx, c ->
            if (idx > 0) append(',')
            append("{\"ts\":").append(c.timestampMs)
            append(",\"r\":").append(SimpleFlatJson.quote(c.reason))
            append(",\"f\":").append(SimpleFlatJson.quote(c.feature.tag)).append('}')
        }
        append(']')
    }

    private fun parseCrashes(raw: String?): List<CrashEventRecord> {
        if (raw.isNullOrBlank()) return emptyList()
        return SimpleFlatJson.splitObjects(raw).mapNotNull { obj ->
            val m = SimpleFlatJson.parseObject(obj)
            val ts = m["ts"]?.toLongOrNull() ?: return@mapNotNull null
            CrashEventRecord(ts, m["r"].orEmpty(), CrashFeatureContext.fromTag(m["f"]))
        }
    }

    fun resetForTest(context: Context? = null) {
        synchronized(lock) {
            activeFeature = CrashFeatureContext.NONE
            _safeModeState.value = SafeModeState()
            healthyCheckFuture?.cancel(false)
            healthyCheckFuture = null
            context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)?.edit()?.clear()?.commit()
        }
    }
}

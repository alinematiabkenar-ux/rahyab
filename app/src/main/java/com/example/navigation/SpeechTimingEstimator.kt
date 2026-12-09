package com.example.navigation

import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import kotlin.math.abs

/**
 * G4: Speech-aware cue timing estimator tracking per-(TTS engine, language) start latency
 * (`speak()` -> `onStart`) and speaking rate (`words/s`, `onStart` -> `onDone`) via exponential
 * moving average.
 *
 * Defaults:
 * - Start latency: 0.6 s
 * - Speaking rate: 2.6 words/s (English), 2.2 words/s (Persian)
 *
 * Cue start distance rule:
 *   `startDist = max(targetDist + v * latency, actionDist + v * (latency + duration) + v * 2.0)`
 */
object SpeechTimingEstimator {

    const val DEFAULT_ENGINE_KEY = "default"
    const val DEFAULT_START_LATENCY_SECONDS = 0.6
    const val DEFAULT_EN_WORDS_PER_SECOND = 2.6
    const val DEFAULT_FA_WORDS_PER_SECOND = 2.2
    const val POST_SPEECH_BUFFER_SECONDS = 2.0

    const val MIN_LATENCY_SECONDS = 0.05
    const val MAX_LATENCY_SECONDS = 3.0
    const val MIN_WORDS_PER_SECOND = 1.0
    const val MAX_WORDS_PER_SECOND = 5.0
    private const val EMA_ALPHA = 0.25

    // Typical phrase word counts used for fast per-fix stage distance checks
    const val TYPICAL_FINAL_TURN_WORDS = 5
    const val TYPICAL_PREP_MANEUVER_WORDS = 9
    const val TYPICAL_MAIN_LANE_WORDS = 6
    const val TYPICAL_REMINDER_LANE_WORDS = 3
    const val TYPICAL_ALERT_WORDS = 6

    private const val METERS_PER_FOOT = 0.3048
    private const val METERS_PER_MILE = 1_609.344

    private val IMPERIAL_NICE_METERS = doubleArrayOf(
        100.0 * METERS_PER_FOOT,
        200.0 * METERS_PER_FOOT,
        300.0 * METERS_PER_FOOT,
        500.0 * METERS_PER_FOOT,
        1_000.0 * METERS_PER_FOOT,
        0.25 * METERS_PER_MILE,
        0.5 * METERS_PER_MILE,
        1.0 * METERS_PER_MILE,
        2.0 * METERS_PER_MILE
    )

    private val METRIC_NICE_METERS = doubleArrayOf(
        50.0, 100.0, 200.0, 500.0, 1_000.0, 2_000.0, 3_000.0
    )

    data class EngineLanguageStats(
        val startLatencySec: Double,
        val wordsPerSecond: Double,
        val latencySamples: Int = 0,
        val rateSamples: Int = 0
    )

    private data class Key(val engine: String, val language: AppLanguage)

    private val lock = Any()
    private val statsByKey = HashMap<Key, EngineLanguageStats>()
    private val activeEngineByLang = HashMap<AppLanguage, String>()

    fun reset() {
        synchronized(lock) {
            statsByKey.clear()
            activeEngineByLang.clear()
        }
    }

    fun setActiveEngineKey(language: AppLanguage, engineKey: String?) {
        val normalized = engineKey?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_ENGINE_KEY
        synchronized(lock) { activeEngineByLang[language] = normalized }
    }

    fun activeEngineKey(language: AppLanguage): String =
        synchronized(lock) { activeEngineByLang[language] ?: DEFAULT_ENGINE_KEY }

    fun defaultWordsPerSecond(language: AppLanguage): Double =
        if (language == AppLanguage.PERSIAN) DEFAULT_FA_WORDS_PER_SECOND else DEFAULT_EN_WORDS_PER_SECOND

    fun getStats(language: AppLanguage, engineKey: String = activeEngineKey(language)): EngineLanguageStats {
        val key = Key(engineKey.ifBlank { DEFAULT_ENGINE_KEY }, language)
        return synchronized(lock) {
            statsByKey[key] ?: EngineLanguageStats(
                startLatencySec = DEFAULT_START_LATENCY_SECONDS,
                wordsPerSecond = defaultWordsPerSecond(language)
            )
        }
    }

    fun getStartLatencySeconds(language: AppLanguage, engineKey: String = activeEngineKey(language)): Double =
        getStats(language, engineKey).startLatencySec

    fun getWordsPerSecond(language: AppLanguage, engineKey: String = activeEngineKey(language)): Double =
        getStats(language, engineKey).wordsPerSecond

    fun recordUtteranceStarted(
        engineKey: String?,
        language: AppLanguage,
        latencySeconds: Double
    ): Double {
        if (!latencySeconds.isFinite() || latencySeconds < 0.0 || latencySeconds > 10.0) {
            return getStartLatencySeconds(language, engineKey ?: DEFAULT_ENGINE_KEY)
        }
        val clamped = latencySeconds.coerceIn(MIN_LATENCY_SECONDS, MAX_LATENCY_SECONDS)
        val normEngine = engineKey?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_ENGINE_KEY
        val key = Key(normEngine, language)
        synchronized(lock) {
            activeEngineByLang[language] = normEngine
            val cur = statsByKey[key] ?: EngineLanguageStats(
                startLatencySec = DEFAULT_START_LATENCY_SECONDS,
                wordsPerSecond = defaultWordsPerSecond(language)
            )
            val nextLatency = (cur.startLatencySec * (1.0 - EMA_ALPHA) + clamped * EMA_ALPHA)
                .coerceIn(MIN_LATENCY_SECONDS, MAX_LATENCY_SECONDS)
            statsByKey[key] = cur.copy(
                startLatencySec = nextLatency,
                latencySamples = cur.latencySamples + 1
            )
            return nextLatency
        }
    }

    fun recordUtteranceCompleted(
        engineKey: String?,
        language: AppLanguage,
        phrase: String,
        durationSeconds: Double
    ): Double {
        val words = countWords(phrase)
        if (words <= 0 || !durationSeconds.isFinite() || durationSeconds <= 0.15 || durationSeconds > 30.0) {
            return getWordsPerSecond(language, engineKey ?: DEFAULT_ENGINE_KEY)
        }
        val observedWps = (words / durationSeconds).coerceIn(MIN_WORDS_PER_SECOND, MAX_WORDS_PER_SECOND)
        val normEngine = engineKey?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_ENGINE_KEY
        val key = Key(normEngine, language)
        synchronized(lock) {
            activeEngineByLang[language] = normEngine
            val cur = statsByKey[key] ?: EngineLanguageStats(
                startLatencySec = DEFAULT_START_LATENCY_SECONDS,
                wordsPerSecond = defaultWordsPerSecond(language)
            )
            val nextWps = (cur.wordsPerSecond * (1.0 - EMA_ALPHA) + observedWps * EMA_ALPHA)
                .coerceIn(MIN_WORDS_PER_SECOND, MAX_WORDS_PER_SECOND)
            statsByKey[key] = cur.copy(
                wordsPerSecond = nextWps,
                rateSamples = cur.rateSamples + 1
            )
            return nextWps
        }
    }

    fun countWords(phrase: String): Int {
        val trimmed = phrase.trim()
        if (trimmed.isEmpty()) return 0
        var count = 0
        var inWord = false
        for (ch in trimmed) {
            val isWordChar = ch.isLetterOrDigit()
            if (isWordChar && !inWord) {
                count++
                inWord = true
            } else if (!isWordChar && ch != '\'' && ch != '\u200C') {
                inWord = false
            }
        }
        return count.coerceAtLeast(1)
    }

    fun estimateDurationSeconds(
        phrase: String,
        language: AppLanguage,
        engineKey: String = activeEngineKey(language)
    ): Double = estimateDurationSecondsForWordCount(countWords(phrase), language, engineKey)

    fun estimateDurationSecondsForWordCount(
        wordCount: Int,
        language: AppLanguage,
        engineKey: String = activeEngineKey(language)
    ): Double {
        if (wordCount <= 0) return 0.0
        val wps = getWordsPerSecond(language, engineKey).coerceAtLeast(MIN_WORDS_PER_SECOND)
        return wordCount.toDouble() / wps
    }

    /**
     * Computes the distance before the maneuver at which `speak()` should be called so that:
     * 1) audio begins by [targetDistMeters] (`targetDist + v * latency`), AND
     * 2) audio finishes at least [postSpeechBufferSec] (2.0 s) before [actionDistMeters]
     *    (`actionDist + v * (latency + duration) + v * 2.0`).
     */
    fun computeScheduledStartDistanceMeters(
        targetDistMeters: Double,
        actionDistMeters: Double,
        speedMps: Float,
        estimatedDurationSec: Double,
        language: AppLanguage,
        engineKey: String = activeEngineKey(language),
        postSpeechBufferSec: Double = POST_SPEECH_BUFFER_SECONDS
    ): Double {
        val v = speedMps.coerceAtLeast(0f).toDouble()
        val latency = getStartLatencySeconds(language, engineKey)
        val byTarget = targetDistMeters + v * latency
        val byAction = actionDistMeters + v * (latency + estimatedDurationSec.coerceAtLeast(0.0) + postSpeechBufferSec)
        return maxOf(byTarget, byAction)
    }

    fun computeScheduledStartDistanceMeters(
        targetDistMeters: Double,
        actionDistMeters: Double,
        speedMps: Float,
        phrase: String,
        language: AppLanguage,
        engineKey: String = activeEngineKey(language),
        postSpeechBufferSec: Double = POST_SPEECH_BUFFER_SECONDS
    ): Double = computeScheduledStartDistanceMeters(
        targetDistMeters = targetDistMeters,
        actionDistMeters = actionDistMeters,
        speedMps = speedMps,
        estimatedDurationSec = estimateDurationSeconds(phrase, language, engineKey),
        language = language,
        engineKey = engineKey,
        postSpeechBufferSec = postSpeechBufferSec
    )

    /** Expected remaining distance when TTS audio actually starts (`dist - v * latency`). */
    fun expectedDistanceAtSpeechStartMeters(
        currentDistanceMeters: Double,
        speedMps: Float,
        language: AppLanguage,
        engineKey: String = activeEngineKey(language)
    ): Double {
        val v = speedMps.coerceAtLeast(0f).toDouble()
        val latency = getStartLatencySeconds(language, engineKey)
        return (currentDistanceMeters - v * latency).coerceAtLeast(0.0)
    }

    /**
     * Rounds a distance (at expected speech start) to the nearest clean spoken value:
     * - Imperial: 100, 200, 300, 500, 1000 ft; 0.25, 0.5, 1, 2 mi
     * - Metric: 50, 100, 200, 500, 1000, 2000, 3000 m
     */
    fun roundSpokenDistanceMeters(expectedStartDistMeters: Double, unit: DistanceUnit): Double {
        if (expectedStartDistMeters <= 0.0) return 0.0
        val table = if (unit == DistanceUnit.METRIC) METRIC_NICE_METERS else IMPERIAL_NICE_METERS
        var best = table[0]
        var bestDiff = abs(expectedStartDistMeters - best)
        for (i in 1 until table.size) {
            val cand = table[i]
            val diff = abs(expectedStartDistMeters - cand)
            if (diff < bestDiff) {
                bestDiff = diff
                best = cand
            }
        }
        return best
    }

    /**
     * Returns true if speaking [fullPhrase] starting now at [distanceToWideningMeters] before the
     * widening point would NOT finish before reaching the widening point.
     */
    fun wouldWideningPhraseNotFinishBeforeWidening(
        distanceToWideningMeters: Double,
        speedMps: Float,
        fullPhrase: String,
        language: AppLanguage,
        engineKey: String = activeEngineKey(language)
    ): Boolean {
        val v = speedMps.coerceAtLeast(0f).toDouble()
        if (v < 0.5) return false
        val latency = getStartLatencySeconds(language, engineKey)
        val duration = estimateDurationSeconds(fullPhrase, language, engineKey)
        return distanceToWideningMeters < v * (latency + duration)
    }

    fun recordSpeechLifecycleStarted(
        diag: VoiceGuidanceManager.TtsDiagnosticsInfo,
        language: AppLanguage,
        maneuverIndex: Int?,
        queuedAtMs: Long,
        startedAtMs: Long
    ) {
        if (queuedAtMs <= 0L || startedAtMs < queuedAtMs) return
        val pkg = if (language == AppLanguage.PERSIAN) diag.persianEnginePackage.ifBlank { diag.enginePackage }
        else diag.englishEnginePackage.ifBlank { diag.enginePackage }
        val latSec = (startedAtMs - queuedAtMs) / 1000.0
        recordUtteranceStarted(pkg.ifBlank { DEFAULT_ENGINE_KEY }, language, latSec)
        maneuverIndex?.let { LaneVoiceLogStore.updateLatestTimingForManeuver(it, speechLatencySec = latSec) }
    }

    fun recordSpeechLifecycleCompleted(
        diag: VoiceGuidanceManager.TtsDiagnosticsInfo,
        language: AppLanguage,
        maneuverIndex: Int?,
        text: String,
        startedAtMs: Long,
        finishedAtMs: Long
    ) {
        if (startedAtMs <= 0L || finishedAtMs <= startedAtMs) return
        val pkg = if (language == AppLanguage.PERSIAN) diag.persianEnginePackage.ifBlank { diag.enginePackage }
        else diag.englishEnginePackage.ifBlank { diag.enginePackage }
        val durSec = (finishedAtMs - startedAtMs) / 1000.0
        recordUtteranceCompleted(pkg.ifBlank { DEFAULT_ENGINE_KEY }, language, text, durSec)
        maneuverIndex?.let { LaneVoiceLogStore.updateLatestTimingForManeuver(it, speechDurationSec = durSec) }
    }
}

package com.example.navigation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

data class LaneVoiceLogEntry(
    val timestampMs: Long,
    val maneuverIndex: Int,
    val distanceMeters: Double,
    val speedMps: Float,
    val phrase: String,
    val confidence: LaneConfidence?,
    val assumedLane: AssumedLane,
    val lanesToCross: Int,
    val mode: String,
    val isWideningCue: Boolean = false,
    val wideningStatus: LaneWideningStatus? = null,
    val wideningDistanceBeforeManeuverMeters: Double? = null,
    val addedSide: AddedLaneSide? = null,
    val plannedStartDistanceMeters: Double? = null,
    val actualStartDistanceMeters: Double? = null,
    val speechDurationSec: Double? = null,
    val speechLatencySec: Double? = null
) {
    fun formatCompact(): String {
        val timeText = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(timestampMs))
        val confText = confidence?.name ?: "NONE"
        val speedText = String.format(Locale.US, "%.1fm/s", speedMps)
        val wideningPart = if (isWideningCue || wideningStatus != null) {
            val wDist = wideningDistanceBeforeManeuverMeters?.roundToInt()?.let { "${it}m" } ?: "-"
            val wStatus = wideningStatus?.name ?: "-"
            val wSide = addedSide?.name ?: "-"
            " | widening=${if (isWideningCue) "YES" else "NO"}($wStatus,wDist=$wDist,added=$wSide)"
        } else {
            ""
        }
        val timingPart = if (plannedStartDistanceMeters != null || actualStartDistanceMeters != null ||
            speechLatencySec != null || speechDurationSec != null
        ) {
            val plan = plannedStartDistanceMeters?.roundToInt()?.let { "${it}m" } ?: "-"
            val actual = actualStartDistanceMeters?.roundToInt()?.let { "${it}m" } ?: "-"
            val lat = speechLatencySec?.let { String.format(Locale.US, "%.2fs", it) } ?: "-"
            val dur = speechDurationSec?.let { String.format(Locale.US, "%.2fs", it) } ?: "-"
            " | timing(plan=$plan,actual=$actual,lat=$lat,dur=$dur)"
        } else ""
        return "$timeText | #$maneuverIndex | ${distanceMeters.roundToInt()}m | $speedText | $mode | $confText | assumed=${assumedLane.name} | cross=$lanesToCross$wideningPart$timingPart | \"$phrase\""
    }
}

/**
 * S7, W5 & G4: Thread-safe 200-entry ring buffer recording every spoken lane instruction across Phone
 * and Android Auto (including road-widening metadata and planned/actual speech timing) for Diagnostics.
 */
object LaneVoiceLogStore {

    const val MAX_ENTRIES = 200
    const val MODE_MERGED = "MERGED"
    const val MODE_SEPARATE_MAIN = "SEPARATE_MAIN"
    const val MODE_REMINDER = "REMINDER"
    const val MODE_TURN_FOCUS = "TURN_FOCUS"
    const val MODE_DISTANCE_EMBEDDED = "DISTANCE_EMBEDDED"

    private val lock = Any()
    private val buffer = ArrayDeque<LaneVoiceLogEntry>(MAX_ENTRIES)
    private val _entries = MutableStateFlow<List<LaneVoiceLogEntry>>(emptyList())
    val entries: StateFlow<List<LaneVoiceLogEntry>> = _entries.asStateFlow()

    fun record(
        maneuverIndex: Int,
        distanceMeters: Double,
        speedMps: Float,
        phrase: String,
        confidence: LaneConfidence?,
        assumedLane: AssumedLane,
        lanesToCross: Int,
        mode: String,
        timestampMs: Long = System.currentTimeMillis(),
        isWideningCue: Boolean = false,
        wideningStatus: LaneWideningStatus? = null,
        wideningDistanceBeforeManeuverMeters: Double? = null,
        addedSide: AddedLaneSide? = null,
        plannedStartDistanceMeters: Double? = null,
        actualStartDistanceMeters: Double? = null,
        speechDurationSec: Double? = null,
        speechLatencySec: Double? = null
    ) {
        val trimmed = phrase.trim()
        if (trimmed.isEmpty()) return
        val entry = LaneVoiceLogEntry(
            timestampMs = timestampMs,
            maneuverIndex = maneuverIndex,
            distanceMeters = distanceMeters,
            speedMps = speedMps,
            phrase = trimmed,
            confidence = confidence,
            assumedLane = assumedLane,
            lanesToCross = lanesToCross.coerceAtLeast(0),
            mode = mode,
            isWideningCue = isWideningCue,
            wideningStatus = wideningStatus,
            wideningDistanceBeforeManeuverMeters = wideningDistanceBeforeManeuverMeters,
            addedSide = addedSide,
            plannedStartDistanceMeters = plannedStartDistanceMeters ?: distanceMeters,
            actualStartDistanceMeters = actualStartDistanceMeters,
            speechDurationSec = speechDurationSec,
            speechLatencySec = speechLatencySec
        )
        synchronized(lock) {
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            _entries.value = buffer.toList()
        }
    }

    /** Backfills measured TTS onStart/onDone latency, duration, and actual start distance on the latest entry for [maneuverIndex]. */
    fun updateLatestTimingForManeuver(
        maneuverIndex: Int,
        speechLatencySec: Double? = null,
        speechDurationSec: Double? = null,
        actualStartDistanceMeters: Double? = null
    ) {
        synchronized(lock) {
            val idx = buffer.indexOfLast { it.maneuverIndex == maneuverIndex }
            if (idx < 0) return
            val cur = buffer[idx]
            val computedActual = actualStartDistanceMeters
                ?: if (speechLatencySec != null && cur.actualStartDistanceMeters == null) {
                    (cur.distanceMeters - cur.speedMps.coerceAtLeast(0f) * speechLatencySec).coerceAtLeast(0.0)
                } else cur.actualStartDistanceMeters
            buffer[idx] = cur.copy(
                actualStartDistanceMeters = computedActual,
                speechLatencySec = speechLatencySec ?: cur.speechLatencySec,
                speechDurationSec = speechDurationSec ?: cur.speechDurationSec
            )
            _entries.value = buffer.toList()
        }
    }

    fun snapshot(): List<LaneVoiceLogEntry> = synchronized(lock) { buffer.toList() }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _entries.value = emptyList()
        }
    }

    fun formatLogText(entries: List<LaneVoiceLogEntry> = snapshot()): String {
        if (entries.isEmpty()) return "No spoken lane instructions logged yet."
        return entries.joinToString("\n") { it.formatCompact() }
    }
}

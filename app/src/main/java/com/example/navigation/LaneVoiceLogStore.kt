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
    val addedSide: AddedLaneSide? = null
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
        return "$timeText | #$maneuverIndex | ${distanceMeters.roundToInt()}m | $speedText | $mode | $confText | assumed=${assumedLane.name} | cross=$lanesToCross$wideningPart | \"$phrase\""
    }
}

/**
 * S7 & W5: Thread-safe 200-entry ring buffer recording every spoken lane instruction across Phone
 * and Android Auto (including road-widening metadata) for Diagnostics display and route audit export.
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
        addedSide: AddedLaneSide? = null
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
            addedSide = addedSide
        )
        synchronized(lock) {
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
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

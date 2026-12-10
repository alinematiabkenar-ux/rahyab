package com.example.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.PriorityQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tanh

/**
 * V4: Strict voice priority order: IMMINENT_MANEUVER > LANE > CRITICAL_ALERT > INFO.
 * Never preempts equal or lower priority utterances; drops stale queued utterances before start.
 */
enum class OfflineVoicePriority(val rank: Int) {
    INFO(1),
    CRITICAL_ALERT(2),
    LANE(3),
    IMMINENT_MANEUVER(4)
}

data class QueuedOfflineUtterance(
    val seq: Long,
    val priority: OfflineVoicePriority,
    val enqueuedAtMs: Long,
    val maxWaitMs: Long,
    val textPreview: String,
    val isStillValid: () -> Boolean,
    val synthesizeAction: () -> SynthesizedPcm?,
    val onPlaybackResult: (status: VoiceUtteranceStatus, reason: String, pcm: SynthesizedPcm?, startLatencyMs: Long, playbackMs: Long) -> Unit,
    val onFallbackToSystem: (reason: String) -> Unit
) : Comparable<QueuedOfflineUtterance> {
    override fun compareTo(other: QueuedOfflineUtterance): Int {
        val byRank = other.priority.rank.compareTo(this.priority.rank)
        return if (byRank != 0) byRank else this.seq.compareTo(other.seq)
    }
}

/**
 * Pure Kotlin DSP helpers for V4:
 * - 250 ms leading silence so Bluetooth / Android Auto head units never clip the first word
 * - 30 ms fade-in & fade-out to eliminate pops/clicks
 * - 0..+6 dB volume boost with smooth soft-knee `tanh` limiter
 */
object PcmAudioDsp {
    const val LEADING_SILENCE_MS = 250
    const val FADE_MS = 30
    const val MIN_BOOST_DB = 0f
    const val MAX_BOOST_DB = 6f

    fun preparePcm16(
        samples: FloatArray,
        sampleRate: Int,
        boostDb: Float = 0f,
        leadingSilenceMs: Int = LEADING_SILENCE_MS,
        fadeMs: Int = FADE_MS
    ): ShortArray {
        val sr = sampleRate.coerceAtLeast(8000)
        val leadCount = ((sr * leadingSilenceMs.coerceAtLeast(0)) / 1000)
        val out = ShortArray(leadCount + samples.size)
        if (samples.isEmpty()) return out

        val gain = 10.0.pow(boostDb.coerceIn(MIN_BOOST_DB, MAX_BOOST_DB) / 20.0).toFloat()
        val fadeSamples = ((sr * fadeMs.coerceAtLeast(0)) / 1000).coerceAtMost(samples.size / 2)

        for (i in samples.indices) {
            var v = samples[i] * gain
            if (fadeSamples > 0) {
                if (i < fadeSamples) {
                    v *= (i.toFloat() / fadeSamples.toFloat())
                } else if (i >= samples.size - fadeSamples) {
                    v *= ((samples.size - 1 - i).toFloat() / fadeSamples.toFloat())
                }
            }
            // Soft limiter (transparent below ~0.75, smoothly caps peaks < 1.0)
            val limited = if (kotlin.math.abs(v) > 0.75f) tanh(v.toDouble()).toFloat() else v
            out[leadCount + i] = (limited.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
        }
        return out
    }
}

/**
 * Pure Kotlin priority queue logic for V4 (unit-testable without AudioTrack).
 */
class OfflineVoicePriorityQueue(
    private val maxQueued: Int = 6,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val seqGen = AtomicLong(0L)
    private val queue = PriorityQueue<QueuedOfflineUtterance>()
    @Volatile var activePriority: OfflineVoicePriority? = null
        private set

    fun shouldPreemptActive(incoming: OfflineVoicePriority, forcePreempt: Boolean): Boolean {
        val cur = activePriority ?: return false
        if (forcePreempt) return true
        // Only strictly higher priority (e.g., IMMINENT_MANEUVER over non-imminent) preempts
        return incoming.rank > cur.rank && incoming == OfflineVoicePriority.IMMINENT_MANEUVER
    }

    fun enqueue(
        priority: OfflineVoicePriority,
        maxWaitMs: Long,
        textPreview: String,
        isStillValid: () -> Boolean,
        synthesizeAction: () -> SynthesizedPcm?,
        onPlaybackResult: (VoiceUtteranceStatus, String, SynthesizedPcm?, Long, Long) -> Unit,
        onFallbackToSystem: (String) -> Unit
    ): QueuedOfflineUtterance = synchronized(lock) {
        if (queue.size >= maxQueued) {
            val lowest = queue.maxWithOrNull(compareBy<QueuedOfflineUtterance> { -it.priority.rank }.thenBy { it.seq })
            if (lowest != null) {
                queue.remove(lowest)
                lowest.onPlaybackResult(VoiceUtteranceStatus.DROPPED_STALE, "queue_overflow", null, 0L, 0L)
            }
        }
        val item = QueuedOfflineUtterance(
            seq = seqGen.incrementAndGet(),
            priority = priority,
            enqueuedAtMs = clockMs(),
            maxWaitMs = maxWaitMs,
            textPreview = textPreview,
            isStillValid = isStillValid,
            synthesizeAction = synthesizeAction,
            onPlaybackResult = onPlaybackResult,
            onFallbackToSystem = onFallbackToSystem
        )
        queue.add(item)
        item
    }

    fun pollNextValid(): QueuedOfflineUtterance? = synchronized(lock) {
        val now = clockMs()
        while (queue.isNotEmpty()) {
            val cand = queue.poll() ?: break
            val expired = (now - cand.enqueuedAtMs) > cand.maxWaitMs
            if (expired || !cand.isStillValid()) {
                cand.onPlaybackResult(
                    VoiceUtteranceStatus.DROPPED_STALE,
                    if (expired) "expired_in_queue" else "stale_before_start",
                    null, 0L, 0L
                )
                continue
            }
            activePriority = cand.priority
            return cand
        }
        activePriority = null
        return null
    }

    fun markActiveDone() = synchronized(lock) { activePriority = null }

    fun clearAll(reason: String = "stopped"): Int = synchronized(lock) {
        val dropped = queue.size
        while (queue.isNotEmpty()) {
            queue.poll()?.onPlaybackResult(VoiceUtteranceStatus.INTERRUPTED, reason, null, 0L, 0L)
        }
        activePriority = null
        dropped
    }

    fun hasPendingOrActive(): Boolean = synchronized(lock) { activePriority != null || queue.isNotEmpty() }
}

/**
 * V4: Single-AudioTrack whole-utterance PCM player with navigation audio attributes,
 * transient ducking audio focus held until all PCM frames finish playing, and priority queueing.
 */
class NavPcmAudioPlayer(
    private val onAcquireDuckingFocus: () -> Unit,
    private val onReleaseDuckingFocus: () -> Unit,
    private val boostDbProvider: () -> Float = { 0f },
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val priorityQueue = OfflineVoicePriorityQueue(clockMs = clockMs)
    private val playbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RahYab-PcmVoice").apply { isDaemon = true }
    }
    private val isWorkerRunning = AtomicBoolean(false)
    private val cancelActiveFlag = AtomicBoolean(false)
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile var onUtteranceCompletedCallback: (() -> Unit)? = null

    fun isSpeakingOrQueued(): Boolean = priorityQueue.hasPendingOrActive()

    fun enqueue(
        priority: OfflineVoicePriority,
        textPreview: String,
        maxWaitMs: Long = 6_000L,
        forcePreempt: Boolean = false,
        isStillValid: () -> Boolean = { true },
        synthesizeAction: () -> SynthesizedPcm?,
        onPlaybackResult: (VoiceUtteranceStatus, String, SynthesizedPcm?, Long, Long) -> Unit,
        onFallbackToSystem: (String) -> Unit
    ) {
        if (priorityQueue.shouldPreemptActive(priority, forcePreempt)) {
            interruptActiveOnly()
        }
        priorityQueue.enqueue(
            priority = priority,
            maxWaitMs = maxWaitMs,
            textPreview = textPreview,
            isStillValid = isStillValid,
            synthesizeAction = synthesizeAction,
            onPlaybackResult = onPlaybackResult,
            onFallbackToSystem = onFallbackToSystem
        )
        scheduleWorker()
    }

    fun stopAll(reason: String = "explicit_stop") {
        priorityQueue.clearAll(reason)
        interruptActiveOnly()
        onReleaseDuckingFocus()
    }

    private fun interruptActiveOnly() {
        cancelActiveFlag.set(true)
        runCatching { activeTrack?.pause(); activeTrack?.flush(); activeTrack?.stop() }
    }

    private fun scheduleWorker() {
        if (isWorkerRunning.compareAndSet(false, true)) {
            playbackExecutor.execute { drainLoop() }
        }
    }

    private fun drainLoop() {
        try {
            while (true) {
                val item = priorityQueue.pollNextValid() ?: break
                cancelActiveFlag.set(false)
                playSingleItem(item)
                priorityQueue.markActiveDone()
            }
        } finally {
            isWorkerRunning.set(false)
            if (priorityQueue.hasPendingOrActive()) scheduleWorker()
        }
    }

    private fun playSingleItem(item: QueuedOfflineUtterance) {
        val pcm = item.synthesizeAction()
        if (pcm == null || pcm.samples.isEmpty()) {
            item.onFallbackToSystem("offline_synthesis_failed")
            return
        }
        if (cancelActiveFlag.get() || !item.isStillValid()) {
            item.onPlaybackResult(VoiceUtteranceStatus.DROPPED_STALE, "stale_after_synth", pcm, 0L, 0L)
            return
        }
        val pcm16 = PcmAudioDsp.preparePcm16(pcm.samples, pcm.sampleRate, boostDbProvider())
        val minBuf = AudioTrack.getMinBufferSize(
            pcm.sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(pcm.sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, pcm16.size * 2).coerceAtMost(256 * 1024))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull()

        if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track?.release() }
            item.onFallbackToSystem("audiotrack_init_failed")
            return
        }

        activeTrack = track
        onAcquireDuckingFocus()
        val playStartMs = clockMs()
        val startLatencyMs = (playStartMs - item.enqueuedAtMs).coerceAtLeast(0L)
        var interrupted = false
        try {
            track.play()
            var offset = 0
            val chunkSize = 4096
            while (offset < pcm16.size) {
                if (cancelActiveFlag.get()) {
                    interrupted = true
                    break
                }
                val toWrite = minOf(chunkSize, pcm16.size - offset)
                val written = track.write(pcm16, offset, toWrite, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) break
                offset += written
            }
            if (!interrupted) {
                // Wait until playback head drains all written frames before releasing focus
                val totalFrames = pcm16.size
                val deadlineMs = clockMs() + ((totalFrames * 1000L) / pcm.sampleRate) + 450L
                while (!cancelActiveFlag.get() && clockMs() < deadlineMs) {
                    val head = runCatching { track.playbackHeadPosition }.getOrDefault(totalFrames)
                    if (head >= totalFrames - 128) break
                    Thread.sleep(20L)
                }
                interrupted = cancelActiveFlag.get()
            }
        } catch (_: Throwable) {
            interrupted = true
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
            activeTrack = null
            onReleaseDuckingFocus()
        }
        val playbackMs = (clockMs() - playStartMs).coerceAtLeast(0L)
        if (interrupted) {
            item.onPlaybackResult(VoiceUtteranceStatus.INTERRUPTED, "preempted_or_stopped", pcm, startLatencyMs, playbackMs)
        } else {
            item.onPlaybackResult(VoiceUtteranceStatus.COMPLETED, "", pcm, startLatencyMs, playbackMs)
            onUtteranceCompletedCallback?.invoke()
        }
    }
}

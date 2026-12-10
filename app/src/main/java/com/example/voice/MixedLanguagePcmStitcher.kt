package com.example.voice

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.example.navigation.VoiceSpeechTraceLog
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * V6: Linear PCM resampler, WAV reader (for Android system English TTS `synthesizeToFile`),
 * and seamless mixed-language stitcher producing ONE contiguous PCM clip with 80 ms gaps.
 */
object MixedLanguagePcmStitcher {
    const val DEFAULT_GAP_MS = 80

    fun resampleLinear(samples: FloatArray, fromRate: Int, toRate: Int): FloatArray {
        if (samples.isEmpty() || fromRate <= 0 || toRate <= 0 || fromRate == toRate) return samples
        val ratio = fromRate.toDouble() / toRate.toDouble()
        val outLen = ((samples.size / ratio).toInt()).coerceAtLeast(1)
        val out = FloatArray(outLen)
        val lastIdx = samples.lastIndex
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, lastIdx)
            val idx1 = (idx0 + 1).coerceAtMost(lastIdx)
            val frac = (srcPos - idx0).toFloat()
            out[i] = samples[idx0] * (1f - frac) + samples[idx1] * frac
        }
        return out
    }

    fun stitchClips(
        clips: List<Pair<FloatArray, Int>>,
        targetSampleRate: Int,
        gapMs: Int = DEFAULT_GAP_MS
    ): FloatArray {
        val nonEmpty = clips.filter { it.first.isNotEmpty() && it.second > 0 }
        if (nonEmpty.isEmpty()) return FloatArray(0)
        val sr = targetSampleRate.coerceAtLeast(8000)
        val resampled = nonEmpty.map { (arr, rate) -> resampleLinear(arr, rate, sr) }
        val gapSamples = ((sr * gapMs.coerceAtLeast(0)) / 1000)
        val totalLen = resampled.sumOf { it.size } + gapSamples * (resampled.size - 1).coerceAtLeast(0)
        val out = FloatArray(totalLen)
        var cursor = 0
        resampled.forEachIndexed { idx, arr ->
            System.arraycopy(arr, 0, out, cursor, arr.size)
            cursor += arr.size
            if (idx < resampled.lastIndex) cursor += gapSamples
        }
        return out
    }

    /**
     * Synthesizes a Persian (possibly mixed with English street names) utterance:
     * - Bilingual voice (`fa-en-reza-ibrahim`): synthesizes whole sentence in one call.
     * - Persian-only voice (`fa-gyro` / `fa-amir`): splits into Persian + Latin segments;
     *   Persian segments ALWAYS use built-in Persian voice (never system TTS); Latin segments
     *   use built-in English voice if installed, else optional [synthesizeEnglishFallback].
     *   Resamples & stitches everything into ONE PCM clip with 80 ms gaps.
     */
    fun synthesizePersianOrMixed(
        normalizedText: String,
        persianSpec: VoicePackSpec,
        persianPack: InstalledVoicePack,
        englishPack: InstalledVoicePack?,
        speechRate: Float,
        backend: OfflineSynthesizerBackend,
        synthesizeEnglishFallback: ((String) -> Pair<FloatArray, Int>?)? = null
    ): SynthesizedPcm? {
        if (persianSpec.isBilingual) {
            return backend.synthesize(persianPack, normalizedText, speechRate)
        }
        val segments = VoiceSpeechTraceLog.splitPersianAndEnglishSegments(normalizedText)
        if (segments.isEmpty()) return null
        if (segments.size == 1 && !segments[0].isEnglish) {
            return backend.synthesize(persianPack, segments[0].text, speechRate)
        }
        val clips = mutableListOf<Pair<FloatArray, Int>>()
        var totalSynthMs = 0L
        var targetRate = 0
        var loadMs = 0L

        for (seg in segments) {
            if (!seg.isEnglish) {
                val pcm = backend.synthesize(persianPack, seg.text, speechRate) ?: return null
                if (targetRate == 0) targetRate = pcm.sampleRate
                loadMs = maxOf(loadMs, pcm.modelLoadMs)
                totalSynthMs += pcm.synthesisMs
                clips.add(pcm.samples to pcm.sampleRate)
            } else {
                val enClip: Pair<FloatArray, Int>? = if (englishPack != null) {
                    val enPcm = backend.synthesize(englishPack, seg.text, speechRate)
                    if (enPcm != null) {
                        totalSynthMs += enPcm.synthesisMs
                        enPcm.samples to enPcm.sampleRate
                    } else null
                } else {
                    synthesizeEnglishFallback?.invoke(seg.text)
                }
                if (enClip != null && enClip.first.isNotEmpty()) {
                    if (targetRate == 0) targetRate = enClip.second
                    clips.add(enClip)
                } else {
                    // Fallback: let the built-in Persian model read the Latin token rather than dropping it
                    val faFallback = backend.synthesize(persianPack, seg.text, speechRate)
                    if (faFallback != null) {
                        if (targetRate == 0) targetRate = faFallback.sampleRate
                        totalSynthMs += faFallback.synthesisMs
                        clips.add(faFallback.samples to faFallback.sampleRate)
                    }
                }
            }
        }
        if (clips.isEmpty() || targetRate <= 0) return null
        val stitched = stitchClips(clips, targetRate, DEFAULT_GAP_MS)
        val audioSec = stitched.size.toDouble() / targetRate.toDouble()
        val rtf = if (audioSec > 0.001) (totalSynthMs / 1000.0) / audioSec else 0.0
        return SynthesizedPcm(
            samples = stitched,
            sampleRate = targetRate,
            synthesisMs = totalSynthMs,
            rtf = rtf,
            modelLoadMs = loadMs
        )
    }

    /**
     * Reads a standard 16-bit PCM WAV file (mono or stereo, downmixed to mono) into normalized floats.
     */
    fun readWavPcm16Mono(file: File): Pair<FloatArray, Int>? {
        if (!file.isFile || file.length() < 44L) return null
        return runCatching {
            val bytes = file.readBytes()
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte()) return@runCatching null
            var pos = 12
            var sampleRate = 22050
            var channels = 1
            var bitsPerSample = 16
            var dataStart = -1
            var dataSize = 0
            while (pos + 8 <= bytes.size) {
                val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
                val chunkSize = bb.getInt(pos + 4)
                val bodyPos = pos + 8
                if (chunkId == "fmt " && bodyPos + 16 <= bytes.size) {
                    channels = bb.getShort(bodyPos + 2).toInt().coerceAtLeast(1)
                    sampleRate = bb.getInt(bodyPos + 4).coerceAtLeast(8000)
                    bitsPerSample = bb.getShort(bodyPos + 14).toInt()
                } else if (chunkId == "data") {
                    dataStart = bodyPos
                    dataSize = chunkSize.coerceAtMost(bytes.size - bodyPos)
                    break
                }
                pos = bodyPos + chunkSize + (chunkSize and 1)
            }
            if (dataStart < 0 || dataSize <= 0 || bitsPerSample != 16) return@runCatching null
            val totalFrames = dataSize / (2 * channels)
            val floats = FloatArray(totalFrames)
            var idx = dataStart
            for (f in 0 until totalFrames) {
                var sum = 0f
                for (c in 0 until channels) {
                    val sample = bb.getShort(idx)
                    idx += 2
                    sum += sample / 32768f
                }
                floats[f] = (sum / channels).coerceIn(-1f, 1f)
            }
            floats to sampleRate
        }.getOrNull()
    }
}

/**
 * Helper that uses a dedicated Android English `TextToSpeech.synthesizeToFile` solely for Latin
 * street-name segments when a Persian-only built-in voice is selected without the built-in English pack.
 */
class SystemEnglishSegmentSynthesizer(context: Context) {
    private val appContext = context.applicationContext
    private val seq = AtomicInteger(0)
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var ready = false
    private val initLock = Any()

    private fun ensureReady(): TextToSpeech? {
        if (ready && tts != null) return tts
        synchronized(initLock) {
            if (ready && tts != null) return tts
            val latch = CountDownLatch(1)
            var created: TextToSpeech? = null
            runCatching {
                created = TextToSpeech(appContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        runCatching { created?.language = Locale.US }
                        ready = true
                    }
                    latch.countDown()
                }
            }
            runCatching { latch.await(1500L, TimeUnit.MILLISECONDS) }
            tts = created
            return if (ready) created else null
        }
    }

    fun synthesizeEnglishToPcm(text: String): Pair<FloatArray, Int>? {
        val engine = ensureReady() ?: return null
        val outFile = File(appContext.cacheDir, "en_seg_${seq.incrementAndGet()}.wav")
        return try {
            val uid = "en_file_${seq.incrementAndGet()}"
            val latch = CountDownLatch(1)
            var ok = false
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { if (utteranceId == uid) { ok = true; latch.countDown() } }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { if (utteranceId == uid) latch.countDown() }
                override fun onError(utteranceId: String?, errorCode: Int) { if (utteranceId == uid) latch.countDown() }
            })
            val res = engine.synthesizeToFile(text, Bundle(), outFile, uid)
            if (res == TextToSpeech.SUCCESS) latch.await(2500L, TimeUnit.MILLISECONDS)
            if (ok && outFile.exists()) MixedLanguagePcmStitcher.readWavPcm16Mono(outFile) else null
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { outFile.delete() }
        }
    }

    fun shutdown() {
        runCatching { tts?.shutdown() }
        tts = null
        ready = false
    }
}

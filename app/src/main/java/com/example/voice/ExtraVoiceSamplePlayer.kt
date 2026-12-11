package com.example.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream

/**
 * A1: Streams remote WAV preview samples for extra manifest voices over Wi-Fi only.
 */
class ExtraVoiceSamplePlayer(
    context: Context,
    private val okHttpClient: OkHttpClient,
    private val isOnWifiProvider: () -> Boolean
) {
    private val cacheDir = context.applicationContext.cacheDir
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var mediaPlayer: MediaPlayer? = null
    private var activeJob: Job? = null

    private val _streamingVoiceId = MutableStateFlow<String?>(null)
    val streamingVoiceId: StateFlow<String?> = _streamingVoiceId.asStateFlow()

    fun playRemoteSample(
        voiceId: String,
        sampleUrl: String,
        onError: ((String) -> Unit)? = null
    ): Boolean {
        if (sampleUrl.isBlank() || !isOnWifiProvider()) return false
        stop()
        _streamingVoiceId.value = voiceId
        activeJob = scope.launch {
            val tmpFile = File(cacheDir, "extra_voice_sample_${voiceId.replace(Regex("[^A-Za-z0-9_-]"), "_")}.wav")
            try {
                val req = Request.Builder().url(sampleUrl).build()
                okHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    val body = resp.body?.byteStream() ?: throw IllegalStateException("Empty sample")
                    FileOutputStream(tmpFile).use { out -> body.copyTo(out) }
                }
                val mp = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(tmpFile.absolutePath)
                    setOnCompletionListener {
                        stop()
                        runCatching { tmpFile.delete() }
                    }
                    setOnErrorListener { _, what, _ ->
                        stop()
                        onError?.invoke("media_error_$what")
                        true
                    }
                    prepare()
                    start()
                }
                synchronized(lock) {
                    mediaPlayer?.let { runCatching { it.stop(); it.release() } }
                    mediaPlayer = mp
                }
            } catch (t: Throwable) {
                if (_streamingVoiceId.value == voiceId) _streamingVoiceId.value = null
                runCatching { tmpFile.delete() }
                onError?.invoke(t.message ?: "sample_stream_failed")
            }
        }
        return true
    }

    fun stop() {
        activeJob?.cancel()
        activeJob = null
        synchronized(lock) {
            mediaPlayer?.let { runCatching { it.stop(); it.release() } }
            mediaPlayer = null
        }
        _streamingVoiceId.value = null
    }
}

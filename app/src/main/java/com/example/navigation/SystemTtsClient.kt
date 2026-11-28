package com.example.navigation

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale

/**
 * Thin wrapper around Android's [TextToSpeech] engine so [VoiceTtsEngineSelector] can bind
 * to Android's current Preferred engine in production and be verified deterministically with
 * multiple simulated system engines (e.g., Sherpa vs AvaCore) in Robolectric tests.
 */
interface SystemTtsClient {
    val boundEnginePackage: String
    val defaultEngine: String?
    val engines: List<TextToSpeech.EngineInfo>
    val voices: Set<Voice>?
    val isSpeaking: Boolean
    fun isLanguageAvailable(locale: Locale): Int
    fun setLanguage(locale: Locale): Int
    fun setAudioAttributes(attributes: AudioAttributes): Int
    fun setOnUtteranceProgressListener(listener: UtteranceProgressListener): Int
    fun speak(text: String, queueMode: Int, utteranceId: String): Int
    fun stop(): Int
    fun shutdown()
}

internal class AndroidSystemTtsClient(
    private val tts: TextToSpeech,
    override val boundEnginePackage: String
) : SystemTtsClient {
    override val defaultEngine: String? get() = runCatching { tts.defaultEngine }.getOrNull()
    override val engines: List<TextToSpeech.EngineInfo>
        get() = runCatching { tts.engines?.toList().orEmpty() }.getOrDefault(emptyList())
    override val voices: Set<Voice>? get() = runCatching { tts.voices }.getOrNull()
    override val isSpeaking: Boolean get() = runCatching { tts.isSpeaking }.getOrDefault(false)
    override fun isLanguageAvailable(locale: Locale): Int =
        runCatching { tts.isLanguageAvailable(locale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
    override fun setLanguage(locale: Locale): Int =
        runCatching { tts.setLanguage(locale) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
    override fun setAudioAttributes(attributes: AudioAttributes): Int =
        runCatching { tts.setAudioAttributes(attributes) }.getOrDefault(TextToSpeech.ERROR)
    override fun setOnUtteranceProgressListener(listener: UtteranceProgressListener): Int =
        runCatching { tts.setOnUtteranceProgressListener(listener) }.getOrDefault(TextToSpeech.ERROR)
    override fun speak(text: String, queueMode: Int, utteranceId: String): Int =
        runCatching { tts.speak(text, queueMode, null, utteranceId) }.getOrDefault(TextToSpeech.ERROR)
    override fun stop(): Int = runCatching { tts.stop() }.getOrDefault(TextToSpeech.ERROR)
    override fun shutdown() { runCatching { tts.shutdown() } }
}

fun interface SystemTtsFactory {
    fun create(
        context: Context,
        enginePackage: String?,
        listener: TextToSpeech.OnInitListener
    ): SystemTtsClient?
}

internal object DefaultSystemTtsFactory : SystemTtsFactory {
    override fun create(
        context: Context,
        enginePackage: String?,
        listener: TextToSpeech.OnInitListener
    ): SystemTtsClient? {
        val tts = if (enginePackage.isNullOrBlank()) {
            TextToSpeech(context, listener)
        } else {
            TextToSpeech(context, listener, enginePackage)
        }
        val pkg = enginePackage?.takeIf { it.isNotBlank() }
            ?: runCatching { tts.defaultEngine.orEmpty() }.getOrDefault("")
        return AndroidSystemTtsClient(tts, pkg)
    }

    fun readPreferredEnginePackage(context: Context): String? =
        runCatching {
            Settings.Secure.getString(context.contentResolver, "tts_default_synth")?.takeIf { it.isNotBlank() }
        }.getOrNull()
}

/**
 * Ref-counted transient-ducking navigation audio focus coordinator shared across speech and beeps.
 */
internal class NavigationAudioFocusCoordinator(appContext: Context) {
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val focusLock = Any()
    private val activeFocusOwners = mutableSetOf<String>()
    private var activeFocusRequest: AudioFocusRequest? = null
    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { }

    fun acquire(owner: String) {
        val shouldRequest = synchronized(focusLock) {
            val wasEmpty = activeFocusOwners.isEmpty()
            activeFocusOwners.add(owner)
            wasEmpty
        }
        if (!shouldRequest) return
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener(focusChangeListener)
                    .build()
                synchronized(focusLock) { activeFocusRequest = req }
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(focusChangeListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
        }
    }

    fun release(owner: String) {
        val reqToAbandon: AudioFocusRequest?
        val shouldAbandon = synchronized(focusLock) {
            activeFocusOwners.remove(owner)
            if (activeFocusOwners.isEmpty()) {
                reqToAbandon = activeFocusRequest
                activeFocusRequest = null
                true
            } else {
                reqToAbandon = null
                false
            }
        }
        if (!shouldAbandon) return
        abandonInternal(reqToAbandon)
    }

    fun releaseAll() {
        val req = synchronized(focusLock) {
            activeFocusOwners.clear()
            activeFocusRequest.also { activeFocusRequest = null }
        }
        abandonInternal(req)
    }

    private fun abandonInternal(req: AudioFocusRequest?) {
        val am = audioManager ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                req?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(focusChangeListener)
            }
        }
    }
}

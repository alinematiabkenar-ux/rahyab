package com.example.voice

import android.content.Context
import android.os.Looper
import com.example.data.preferences.PersianStreetNameVoiceMode
import com.example.data.preferences.VoicePreferencesConfig
import com.example.i18n.AppLanguage
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

data class TranslitNormalizationOutcome(
    val normalizedText: String,
    val dictionaryLoaded: Boolean,
    val usedFallback: Boolean
)

/**
 * D1: Prevents the startup race where Persian street names normalize with null dictionary
 * before `en_fa_names.tsv.gz` finishes loading, and ensures fallback renderings are never cached.
 */
object TranslitDictionaryWaiter {
    const val DEFAULT_WAIT_TIMEOUT_MS = 2_000L
    const val DIAG_DICT_NOT_READY = "translit_dictionary_not_ready"

    @Volatile
    private var testAwaitHook: ((Long) -> TranslitDictionary?)? = null

    fun setTestAwaitHook(hook: ((Long) -> TranslitDictionary?)?) {
        testAwaitHook = hook
    }

    fun shouldPreloadForApp(
        appLanguage: AppLanguage,
        config: VoicePreferencesConfig,
        hasPersianBuiltIn: Boolean
    ): Boolean {
        val effectiveLang = config.voiceLanguageOverride.resolveLanguage(appLanguage)
        return effectiveLang == AppLanguage.PERSIAN &&
            config.persianStreetNameMode == PersianStreetNameVoiceMode.PERSIAN_VOICE &&
            hasPersianBuiltIn
    }

    fun awaitDictionary(
        context: Context,
        timeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS
    ): TranslitDictionary? {
        TranslitDictionaryHolder.currentOrNull()?.let { return it }
        testAwaitHook?.let { return it.invoke(timeoutMs) }
        if (isMainThread()) {
            TranslitDictionaryHolder.preloadAsync(context)
            return TranslitDictionaryHolder.currentOrNull()
        }
        val future = TranslitDictionaryHolder.preloadFuture(context)
        return try {
            future.get(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            null
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Throwable) {
            null
        }
    }

    fun normalizeForSpeech(
        context: Context,
        rawText: String,
        targetLanguage: AppLanguage,
        hasBilingualOrEnglishVoice: Boolean,
        useTranslit: Boolean,
        timeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS
    ): TranslitNormalizationOutcome {
        if (!useTranslit) {
            val normalized = SpeechTextNormalizer.normalize(
                text = rawText,
                language = targetLanguage,
                hasBilingualOrEnglishVoice = hasBilingualOrEnglishVoice,
                transliterateLatinToPersian = false,
                translitDictionary = null
            )
            return TranslitNormalizationOutcome(
                normalizedText = normalized,
                dictionaryLoaded = false,
                usedFallback = false
            )
        }
        val dict = awaitDictionary(context, timeoutMs)
        val fallback = (dict == null)
        if (fallback) {
            VoiceDiagnosticsStore.recordFallbackReason(DIAG_DICT_NOT_READY)
        }
        val normalized = SpeechTextNormalizer.normalize(
            text = rawText,
            language = targetLanguage,
            hasBilingualOrEnglishVoice = hasBilingualOrEnglishVoice,
            transliterateLatinToPersian = true,
            translitDictionary = dict
        )
        return TranslitNormalizationOutcome(
            normalizedText = normalized,
            dictionaryLoaded = !fallback,
            usedFallback = fallback
        )
    }

    private fun isMainThread(): Boolean = runCatching {
        Looper.getMainLooper()?.thread === Thread.currentThread()
    }.getOrDefault(false)
}

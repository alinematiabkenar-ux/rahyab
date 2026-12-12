package com.example.voice

import com.example.data.preferences.UserSettings
import com.example.data.preferences.VoicePreferencesConfig
import com.example.i18n.AppLanguage
import com.example.navigation.PersianVoiceMode
import com.example.navigation.VoiceGuidanceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Target interface receiving the full saved voice settings (STABILITY1 B4).
 * Kept independent of Android UI / ViewModels so headless Android Auto and JVM tests
 * apply identical voice configuration.
 */
interface VoiceSettingsTarget {
    fun setPersianVoiceMode(mode: PersianVoiceMode)
    fun updateOfflineVoiceConfig(config: VoicePreferencesConfig)
    fun setLanguage(language: AppLanguage)
    fun setVoiceEnabled(enabled: Boolean)
    fun preloadSelectedVoiceAndDictionary() {}
}

/**
 * Single process-lifetime owner that binds persisted [UserSettings] to [VoiceGuidanceManager]
 * for both phone UI and headless Android Auto sessions.
 */
class AppVoiceSettingsBinder(
    private val settingsFlow: Flow<UserSettings>,
    private val target: VoiceSettingsTarget,
    private val scope: CoroutineScope
) {
    private val started = AtomicBoolean(false)
    @Volatile
    private var lastAppliedSettings: UserSettings? = null
    private var collectorJob: Job? = null

    val hasAppliedSettings: Boolean
        get() = lastAppliedSettings != null

    fun start() {
        if (!started.compareAndSet(false, true)) return
        collectorJob = scope.launch {
            settingsFlow.collect { s ->
                applySettings(s)
            }
        }
    }

    fun applySettings(settings: UserSettings) {
        synchronized(this) {
            target.setPersianVoiceMode(settings.persianVoiceMode)
            target.updateOfflineVoiceConfig(settings.voiceConfig)
            target.setLanguage(settings.language)
            target.setVoiceEnabled(settings.voiceGuidanceEnabled)
            lastAppliedSettings = settings
        }
    }

    suspend fun ensureAppliedNow(): UserSettings {
        val fresh = runCatching { settingsFlow.first() }.getOrDefault(lastAppliedSettings ?: UserSettings())
        applySettings(fresh)
        return fresh
    }

    suspend fun preloadForCarSession(): UserSettings {
        val applied = ensureAppliedNow()
        runCatching { target.preloadSelectedVoiceAndDictionary() }
        return applied
    }

    fun stop() {
        collectorJob?.cancel()
        collectorJob = null
        started.set(false)
    }

    companion object {
        fun forVoiceManager(voiceManager: VoiceGuidanceManager): VoiceSettingsTarget =
            object : VoiceSettingsTarget {
                override fun setPersianVoiceMode(mode: PersianVoiceMode) {
                    voiceManager.setPersianVoiceMode(mode)
                }

                override fun updateOfflineVoiceConfig(config: VoicePreferencesConfig) {
                    voiceManager.updateOfflineVoiceConfig(config)
                }

                override fun setLanguage(language: AppLanguage) {
                    voiceManager.setLanguage(language)
                }

                override fun setVoiceEnabled(enabled: Boolean) {
                    voiceManager.setVoiceEnabled(enabled)
                }

                override fun preloadSelectedVoiceAndDictionary() {
                    voiceManager.preloadForCarSession()
                }
            }
    }
}

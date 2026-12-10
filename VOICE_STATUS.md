# VOICE_STATUS.md

Built-in offline neural Persian & English voice for RahYab powered by `sherpa-onnx` (VITS/Piper models downloaded in-app on demand; zero build-time Gradle downloads; zero bundled models in APK).

## Progress Checklist
- [x] **V0** — Audit current speech pipeline (`VoiceTtsEngineSelector`, `VoiceSpeechQueue`, `VoiceGuidanceManager`, segment splitting, audio focus, Android Auto path)
- [ ] **V1** — **BLOCKED**: `com.k2fsa.sherpa.onnx:sherpa-onnx-android` does not exist on Maven Central (`repo.maven.apache.org`) or Google Maven (`dl.google.com/dl/android/maven2`). `k2-fsa/sherpa-onnx` only distributes Android `.aar` builds via GitHub Releases / Hugging Face, not Maven Central. Stopped per V1 rule without vendoring binaries or adding build-time Gradle download tasks. (`org.apache.commons:commons-compress:1.27.1` passed `restricted_check`.)
- [ ] **V2** — `VoicePackCatalog` & `VoicePackManager`: verified `.tar.bz2` URLs, resumable Wi-Fi-only download, progress, delete, `.tar.bz2` extraction to `filesDir/voices/<id>/`, `.onnx` + `tokens.txt` + `espeak-ng-data` validation, size/sha256 metadata, Play sample
- [ ] **V3** — `SherpaOfflineTtsEngine`: VITS config (`model`, `tokens`, `dataDir`), 2 CPU threads, background load, keep loaded while navigating, 2 min idle unload when idle, `lengthScale` `0.85–1.15`, load-time metrics
- [ ] **V4** — `NavPcmAudioPlayer`: whole-utterance PCM via single `AudioTrack` at model sample rate, `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` + `CONTENT_TYPE_SPEECH`, transient ducking focus released after frames finish, 250 ms leading silence, 30 ms fade in/out, boost `0..+6 dB` + limiter, priority queue (`IMMINENT_MANEUVER > LANE > CRITICAL_ALERT > INFO`, non-preempting equal/lower, stale drop)
- [ ] **V5** — `VoicePrerenderCache`: 8-clip LRU PCM cache keyed by `(text, voiceId, rate)`, background pre-synthesis of next 2 planned phrases after each cue finishes, `< 150 ms` start latency, synthesis ms & RTF logging
- [ ] **V6** — `MixedLanguagePcmStitcher`: bilingual `fa-en-reza-ibrahim` whole sentence; Persian-only splits Persian + Latin segments (built-in English or system English `synthesizeToFile`), resamples to single rate, stitches ONE PCM clip with 80 ms gaps; never sends Persian text to system TTS when built-in Persian selected
- [ ] **V7** — `SpeechTextNormalizer`: pure Kotlin Persian & English normalizer (40+ test cases covering Persian digits, units, ordinals, exits, US highways/directions/street abbreviations, mixed road codes)
- [ ] **V8** — Settings `"Voice"` / `"صدا"` section: Engine (Built-in / System), Persian voices (`gyro`, `amir`, `reza-ibrahim`), English voice (Built-in / System Google), speech rate, `0..+6 dB` boost; auto-default Persian to Built-in when installed; per-utterance system TTS fallback logged in Diagnostics
- [ ] **V9** — `"Voice language"` / `"زبان صدا"` (`Same as app / Persian / English`), independent of UI language, applies on next utterance without restarting navigation
- [ ] **V10** — Android Auto uses the same built-in voice pipeline with navigation-guidance audio & music ducking
- [ ] **V11** — Diagnostics `"Voice"` section: engine, voice, model load time, last 20 utterances (synth ms, RTF, start latency, playback ms, completed/interrupted + reason)
- [ ] **V12** — Unit tests (`OfflineVoiceTest`) covering normalizer (40+ cases), segment split & stitch, queue priority & stale drop, pre-render cache, fallback, settings persistence, catalog parsing
- [ ] **FINAL** — All unit tests pass, APK compiles cleanly, architecture line-count checks pass

---

## V0 Audit of Current Speech Pipeline
| Stage | Component | Current Behavior |
|---|---|---|
| Phrase generation & dispatch | `navigation/VoiceGuidanceManager.kt` + `VoicePhraseBuilder.kt` | Formats maneuver, lane, landmark/signal, and alert phrases; schedules via `VoiceSpeechQueue`. |
| Segment splitting | `navigation/VoiceSpeechTraceLog.splitPersianAndEnglishSegments` | Splits Persian strings into alternating Persian & Latin runs for dual-engine playback. |
| Priority & queue | `navigation/VoiceSpeechQueue.kt` | Serializes `activeInstruction` with `SpeechPriority` (`REROUTE > IMMINENT_MANEUVER > LANE_CUE > PREPARATION_MANEUVER > CRITICAL_ALERT > LOW_PRIORITY_ALERT`), stale generation check, and C3 4 s non-maneuver throttle. |
| System TTS & audio focus | `navigation/VoiceTtsEngineSelector.kt` + `NavigationAudioFocusCoordinator` | Binds Android Preferred TTS + optional Google English TTS; sets `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` + `CONTENT_TYPE_SPEECH`; ref-counted `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`. |
| Android Auto path | `navigation/HeadlessAutoNavigator.kt` + `car/CarNavigationScreen.kt` | Shares the exact same `VoiceGuidanceManager` singleton from `RahYabApplication` so phone & Android Auto automatically use the unified voice pipeline. |

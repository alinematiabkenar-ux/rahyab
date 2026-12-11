# VOICE3_STATUS.md

TASK: VOICE3 — more Persian voices through a tested GitHub Actions pipeline, plus a fix for the street-name dictionary race.

## Checklist
- [x] D1 Street-name dictionary race fix — Added `TranslitDictionaryWaiter` with 2000 ms non-main-thread wait, startup & nav preload, `dictionaryLoaded` cache key, no-cache-on-fallback guard, and `translit_dictionary_not_ready` diagnostics recording.
- [x] W1 Workflow build-voice-packs.yml (download, convert, test, package, publish) — Added `.github/workflows/build-voice-packs.yml`, `voice_pack_tools.py`, and `test_voice_pack_tools.py` covering gyro reference, Piper & Coqui VITS candidates, sherpa-onnx 1.13.8 synthesis check, packaging, `voices-extra` publish (`--latest=false`), and `packs-latest` verification.
- [x] A1 App reads the extra voice manifest — Added `ExtraVoiceManifestStore`, `ExtraVoiceSamplePlayer`, `SettingsMorePersianVoicesSection` ("More Persian voices"), Wi-Fi manifest download + `filesDir/voices/extra_manifest.json` cache + 404 empty state, SHA-256 verification, optional `espeak-ng-data` validation (`dataDir = ""`), and full install/select/self-test/delete parity after built-in Persian voices.
- [x] T1 Tests — Added `Voice3Test` (D1 dictionary wait/fallback/no-cache/distinct cache key + A1 manifest parsing, 404 empty state, offline cache, SHA-256 mismatch failure, no-espeak VITS validation & empty `dataDir`) and `.github/workflows/test_voice_pack_tools.py` (`tokens.txt` conversion & ONNX metadata overrides); all passed.
- [x] F1 Final check — Verified clean `compile_applet` build, all `Voice3Test` / `CarVoice2*` / `CarSyncTest` / `VoiceFixTest` / `OfflineVoiceTest` / `ArchitectureLineCountTest` / Python workflow tests passing, all new Kotlin files < 400 lines, all modified existing files <= baseline, and `versionCode`/`versionName`/`data-pipeline/`/`build-map-packs.yml`/`build-imagery-packs.yml` untouched.

User: open GitHub > Actions > Build voice packs > Run workflow. Then open the voices-extra release, read report.md and listen to the sample WAV files.


# STABILITY1_STATUS.md

TASK: STABILITY1 — fix verified bugs: car route-preview crash and busy states, unsafe manual import, headless voice settings, main-thread file checks in the car renderer, routing readiness badge, and GPS tracking state after a failed request.

## Checklist
- [x] B1 Car route preview never builds an invalid template — added CarRoutePreviewTemplatePolicy with loading/error/ready modes and guardTemplateBuild across car screens
- [x] B2 Car route preview: no duplicate screens and no endless busy state — added RouteCalculationLifecycleHelper (30s timeout + try/finally busy cleanup + auto-start on GPS fix) and CarScreenStackGuard across all push sites
- [x] B3 Car speed overlay: no file I/O per pose — added off-main-thread CarPackOverlayCache, skipped speed overlay refresh on heading-only poses, and tracked refreshes/min in CarSyncDiagnosticsStore
- [x] B4 Headless Android Auto applies the full saved voice settings — added single-owner AppVoiceSettingsBinder in RahYabNavigationHub, preloading voice + dictionary on car connect and ensuring config is applied before first instruction
- [x] B5 Safe manual import — added SafePackImportHelper (temp copy, validation, atomic .bak replace, SQLite content classification for places vs extras, state mismatch check, StatFs storage check, startup .bak/.import.tmp recovery) and routed single + zip imports through it
- [x] B6 Routing readiness uses a readable tar — added ValhallaTarReadabilityCache (cached header check off main thread + self-test failure bound to tar mtime) and updated StatePackManager + pack card badge
- [x] B7 Location tracking state after a failed request — added LocationSubscriptionController + LocationReadinessResolver, guarded isTracking on successful request, registered PROVIDERS_CHANGED_ACTION auto-retry, logged failures in CarSyncDiagnosticsStore, and surfaced permission/location-off status on phone and car preview
- [x] B8 Tests — added Stability1Part1Test (B1–B4) and Stability1Part2Test (B5–B7) covering templates, busy/timeout/cancel, duplicate screens, overlay cache, headless voice binder, atomic safe import & startup recovery, readable tar & self-test badge, and GPS tracking failure recovery; all pass alongside ArchitectureLineCountTest, CarSyncTest, CarVoice2Test, Voice3Test, VoiceFixTest, and ValhallaPerStateStorageTest
- [x] B9 Final check — verified all new files < 400 lines, existing files <= baseline, versionCode/versionName untouched, full debug build succeeds, and unit tests pass

## How to test
1. **Car route preview (no GPS / error / double-tap):** On Android Auto with GPS off or inside a building, tap a destination rapidly twice — verify only one preview screen opens, shows a valid loading/status template without crashing, auto-calculates when GPS locks, and shows a Retry button on route error or timeout.
2. **Car speed overlay & Diagnostics:** Drive or simulate a route while connected to Android Auto and open Diagnostics -> Car sync — confirm smooth map updates and low `Speed overlay refreshes/min` with no disk I/O stalls on heading changes.
3. **Headless Android Auto voice settings:** Force-stop RahYab, select a Persian built-in voice beforehand, then launch directly from Android Auto without opening the phone app — verify the first spoken turn uses the saved Persian voice, rate, and street-name setting.
4. **Safe manual pack import:** In Download Maps, try manually importing a corrupted `.db` or `.tar`, a wrong-state file (e.g., `ca_valhalla.tar` into Oregon), and an `_extras.db` file — verify invalid/wrong-state files are rejected with clear messages, existing packs stay intact, and `_extras.db` never overwrites places search.
5. **Routing readiness badge:** Replace a state's `.tar` with an invalid/zeroed file or trigger a failing Diagnostics routing self-test — verify the pack card no longer shows Offline Ready and displays the "Routing test failed" badge until a readable routing pack is installed.
6. **GPS permission & Location toggle recovery:** Start RahYab with Location Services off or permission denied, tap a destination to see the clear status ("Location is off" / "Location permission needed"), then grant permission or turn Location ON — verify tracking starts automatically and route calculation proceeds without restarting the app.

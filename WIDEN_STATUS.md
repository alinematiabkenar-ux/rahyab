# RahYab Road-Widening Lane Announcement (WIDEN) Status

## Checklist
- [x] W0 — DONE (Audit only, no code change — findings below)
- [x] W1 — DONE: Pure-Kotlin `LaneSectionProfiler` (walk backward 1500 m highway / 600 m city; constant-lane-count sections; trust order OSM `lanes:forward/backward`/`lanes` -> OSM `turn:lanes` slot count -> HPMS through lanes -> Valhalla `edge.lane_count` ONLY with explicit OSM lane tag; `NO_CHANGE` / `WIDENS` / `UNKNOWN_BEFORE`; `wideningPoint`, distance before maneuver, previous count, `addedSide`; wired into route enrichment with lazy HPMS fallback)
- [x] W2 — DONE: Voice rules in `LaneWideningVoiceHelper`, `LaneVoiceCueScheduler`, `VoicePhraseBuilder`, `VoiceGuidanceManager`, Turn Focus & ViewModel (WIDENS timing/phrases EN & FA in feet/meters incl. highway exit lane, pre-widening suppression/side-hint-only, short turn pocket < 60 m skips REMINDER, NO_CHANGE unchanged, UNKNOWN_BEFORE cap 200 m city / `computeApproachDrawDistanceMeters` min 400 m highway, dedupe & 60 m merge, Turn Focus pre-widening side-hint-only)
- [x] W3 — DONE: Visuals (top lane panel shows new-section lanes + `"3 lanes in 300 ft"` / `"۳ خط در ۳۰۰ فوت جلوتر"` updated every 10 m before widening point; map lane overlay starts at widening point, never drawing 3 lanes over 2-lane section)
- [x] W4 — DONE: Android Auto parity (same widening voice behavior in `HeadlessLaneVoiceCoordinator`; widening label in `CarLanePanelBitmapRenderer` and `CarLaneBitmapRenderer` lanes panel bitmaps)
- [x] W5 — DONE: Diagnostics (added widening metadata to `LaneVoiceLogEntry`/`LaneVoiceLogStore`, and section status, sections list with count/length/source, widening distance, `addedSide`, and spoken widening cue distance/speed to `RouteAuditExporter` "Copy route audit")
- [x] W6 — DONE: Simulation (`LaneWideningDemoScenarios` with Eugene city 2->3 left turn pocket 70 m before signal with middle through target, and highway added exit lane 400 m before exit; wired to Settings simulation buttons and `RahYabViewModelSimulation` with scheduler reset)
- [x] W7 — DONE: Unit tests (`RoadWideningLaneTest.kt` covering profiler, trust order, voice timings, EN/FA phrases in feet & meters, short pocket REMINDER skip, UNKNOWN_BEFORE cap, merge & dedupe, Turn Focus pre-widening suppression, visual label & overlay start clamp, diagnostics/audit export, and W6 demo routes)
- [x] FINAL — DONE: All unit tests pass and APK builds with zero errors

---

## W0 Audit: Every Place Lane Text Can Be Spoken Before a Maneuver

1. **MAIN lane cue (`LaneVoiceCueScheduler.evaluateStep` -> `SEPARATE_MAIN` / `MERGE_WITH_ANNOUNCEMENT`)**
   - **Call sites**:
     - Phone: `RahYabViewModelLaneVoice.kt:42-92` (`evaluateScheduledLaneVoiceImpl`), invoked from `RahYabViewModelNavigationStep.kt:208-210`.
     - Android Auto / Headless: `HeadlessLaneVoiceCoordinator.kt:180-216` (`dispatchVoiceForStep`).
   - **Distances today**:
     - Highway: `clamp(speed * (8 + 6 * lanesToCross), 400 m, 1300 m)` before maneuver (`LaneVoiceCueScheduler.kt:272`).
     - City: `clamp(speed * (6 + 4 * lanesToCross), 120 m, 400 m)` before maneuver, shifted to `dInt - 10 m` if an intermediate intersection falls inside the window and leaves `>= 80 m` (`LaneVoiceCueScheduler.kt:274, 285-296`).
     - Merged into a nearby non-final staged distance announcement when within `150 m` or `6 s` of the MAIN trigger distance (`LaneVoiceCueScheduler.kt:149-172, 300-308`).
   - **Problem on widening roads**: Computed purely by distance to maneuver, ignoring where the road actually widens; can announce `"Use the middle lane."` up to 400–1300 m early while the road still has fewer lanes.

2. **Staged distance announcements (`VoicePhraseBuilder.formatSpokenInstruction` -> `ApproachVoicePhraseFormatter.formatStagePhrase` / `buildEnglishInstruction` / `VoicePersianPhraseBuilder.buildPersianInstruction`)**
   - **Call sites**:
     - Phone: `RahYabViewModelNavigationStep.kt:212-252` (`voiceManager.speakManeuver`).
     - Android Auto / Headless: `HeadlessLaneVoiceCoordinator.kt:218-242` (`voiceManager.speakManeuver`).
   - **Distances & stages today**:
     - `STAGE_HW_1MI` (~1609 m), `STAGE_CITY_1KM_POST_SIGNAL` (~1000 m), `STAGE_CITY_POST_SIGNAL_DIST` (variable post-signal distance), `STAGE_CITY_PRE_STOP_LINE`, plus fallback stages (`STAGE_CITY_HALF_MI` ~804 m, `STAGE_HW_HALF_MI` ~804 m, etc.) whenever `allowEmbeddedClause` is true (`VoicePhraseBuilder.kt:194-208`).
     - Low-confidence / wide-target side hint (`"Keep right."` / `"Keep left."`) appended at `VoicePhraseBuilder.kt:229-236`.
   - **Problem on widening roads**: Embeds `LaneVoiceCueBuilder.buildEmbeddedClause` (e.g. `"use the middle lane"`) far from the maneuver (1 mile / 1 km / half mile) before the road has widened, or when lane count prior to the last section is unknown.

3. **Turn Focus post-beep phrase (`voiceManager.playTurnFocusBeeps` `phraseProvider`)**
   - **Call sites**:
     - Phone: `RahYabViewModelTurnFocus.kt:154-195` (`evaluateTurnFocusImpl`).
     - Android Auto / Headless: `HeadlessLaneVoiceCoordinator.kt:144-166` (`dispatchVoiceForStep`).
   - **Distances today**:
     - Fires when Turn Focus enters (city default ~300 m / configurable, highway ~600–1000 m), speaking `LaneVoiceCueBuilder.buildStandaloneCue` immediately after the 3 beeps if `scheduler.isMainWindowReached(...)` is true (`RahYabViewModelTurnFocus.kt:171-193`, `HeadlessLaneVoiceCoordinator.kt:158-164`).
   - **Problem on widening roads**: If Turn Focus starts before the widening cue point, it must NOT name a lane position or count — only the side hint (for outer-side target) or nothing (for a middle target), letting the widening cue fire at its own distance.

4. **REMINDER cue (`LaneVoiceCueScheduler.evaluateStep` -> `REMINDER`)**
   - **Call sites**:
     - Phone: `RahYabViewModelLaneVoice.kt:67-90`.
     - Android Auto / Headless: `HeadlessLaneVoiceCoordinator.kt:200-213`.
   - **Distances today**:
     - `max(speed * 8 s, 120 m highway / 50 m city)` before maneuver, HIGH confidence only, allowed during final turn stage (`LaneVoiceCueScheduler.kt:175-197, 310-316`).
   - **Problem on widening roads**: For a short turn pocket (`wideningPointDistance < 60 m`), REMINDER must be skipped (widening cue at 100 m before the pocket is sufficient).

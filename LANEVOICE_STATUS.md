# RahYab Spoken Lane Instructions (LANEVOICE) Status

## Checklist
- [x] S0 — DONE (Audit, no code change — findings below)
- [x] S1 — DONE: Single pure-Kotlin `LaneVoiceCueBuilder` consuming only validated `LaneGuidanceDecision` (non-restricted targets, tiers, confidence) wired into `VoicePhraseBuilder`, `VoiceGuidanceManager.playLaneChangeCue`, `RahYabViewModelTurnFocus`, `RahYabViewModelSettings`, and `LaneGuidanceDecision.resolveVoiceCue` (zero "blue" references in voice; all 21 test suites pass)
- [x] S2 — DONE: Pure-Kotlin `AssumedLaneTracker` & `AssumedLane` wired into `RahYabViewModel` (`applyNavigationStepResultImpl`, `RahYabViewModelRouting`, `RahYabViewModelTurnFocus`, `RahYabViewModelSettings`) and `LaneVoiceCueBuilder.buildStandaloneCue(..., assumedLane)`; 800 m highway / 400 m city expiry and maneuver/reroute reset (all 21 test suites pass)
- [x] S3 — DONE: Exact EN / FA spoken lane phrases (`Stay in` / `Move to` / `Use` / `Use any lane except` / `>=3`-of-`>=4` side-only / LOW confidence `"Keep right."` / `"سمت راست بمانید."` / all-fine silent; reusing ordinal helpers; `appendLaneCueToInstruction` & `mergedLaneSentence` in `VoicePhraseBuilder`; all 21 test suites pass)
- [x] S4 — DONE: `LaneVoiceCueScheduler` (`lanesToCross`, highway 400..1300 m & city 120..400 m MAIN window, city intermediate intersection rule, merge within 150 m or 6 s, distance announcements include S1/S3 or Keep right/left for LOW, HIGH-only ~8 s REMINDER allowed in final stage, 10 s dedupe, at most MAIN + REMINDER per maneuver, speech priority & stale drop) wired into `VoiceGuidanceManager`, `RahYabViewModel`, `RahYabViewModelLaneVoice`, `RahYabViewModelNavigationStep`, and `RahYabViewModelRouting` (all 21 test suites pass)
- [x] S5 — DONE: Turn Focus integration (legacy lane-change beeps suppressed when Turn Focus ON while spoken lane voice runs via `LaneVoiceCueScheduler`; immediate S3 phrase after 3 Turn Focus beeps only if MAIN window reached; renamed toggle to `"Spoken lane instructions"` / `"اعلام صوتی خطوط"`, visible regardless of Turn Focus state, default ON with `resolveMigratedSpokenLaneInstructions` & `runOneTimeSpokenLaneMigrationIfNeeded` migration preserving explicit user choices; OFF suppresses all lane voice while keeping beeps; all 21 test suites pass)
- [x] S6 — DONE: Android Auto parity (`HeadlessLaneVoiceCoordinator` wired into `RahYabNavigationHub` runs the exact same S1–S5 `LaneVoiceCueBuilder`, `AssumedLaneTracker`, `LaneVoiceCueScheduler`, and Turn Focus 3-beep + immediate MAIN logic while phone is headless/backgrounded/screen-off; never gated on phone screen visibility; all 21 test suites pass)
- [x] S7 — DONE: Wired `LaneVoiceLogStore` (200-entry ring buffer) into phone (`RahYabViewModelLaneVoice`, `RahYabViewModelTurnFocus`) and headless Android Auto (`HeadlessLaneVoiceCoordinator`), included `[Lane voice log]` in `RouteAuditExporter.buildAuditText` and `DiagnosticsScreen` (`DiagnosticsLaneVoiceLogCard` + Copy all) (compiled & verified with unit tests)
- [x] S8 — DONE: Added `LaneVoiceGuidanceTest.kt` covering S1–S7 (EN/FA phrases, restricted lane exclusion, no "blue", AssumedLane verbs, scheduler timings/merge/reminder/intermediate intersection/toggle OFF, 200-entry ring buffer & route audit export) and aligned `TopBannerLaneGuidanceTest` assertion with S3 two-lane phrasing (compiled & verified with unit tests)
- [x] FINAL — DONE: All LANEVOICE unit tests and `ArchitectureLineCountTest` pass; APK compiles with zero errors

---

## S0 Audit Findings (No Code Change)

### Cause 1 — `evaluateLaneChangeCueImpl` returns `false` when Turn Focus is ON: **CONFIRMED**
- `app/src/main/java/com/example/ui/RahYabViewModelSettings.kt:89`:
  `if (s.turnFocusModeEnabled) return false`
- Because `turnFocusModeEnabled` defaults to `true`, the dedicated lane-change voice cue path is completely skipped whenever Turn Focus is enabled (suppressing both beeps AND spoken lane position cues).

### Cause 2 — `turnFocusShortPhraseEnabled` defaults to `false` and says `"Get in the blue lane"`: **CONFIRMED**
- `app/src/main/java/com/example/data/preferences/UserSettings.kt:33`: `val turnFocusShortPhraseEnabled: Boolean = false`
- `app/src/main/java/com/example/data/preferences/UserPreferencesRepository.kt:164`: `turnFocusShortPhraseEnabled = prefs[KEY_TURN_FOCUS_SHORT_PHRASE] ?: false`
- `app/src/main/java/com/example/ui/RahYabViewModelTurnFocus.kt:170-182`: passes `speakShortPhrase = s.turnFocusShortPhraseEnabled` and calls `activeDecision.resolveVoiceCue(...)`, which at `app/src/main/java/com/example/navigation/LaneGuidanceDecision.kt:100-106` returns `"Get in the blue lane."` / `"به خط آبی بروید."` instead of a physical lane position.
- `app/src/main/java/com/example/i18n/EnglishStrings.kt:488-489` & `PersianStrings.kt:488-489`: setting is labeled `"Short phrase after beeps"` / `"جملهٔ کوتاه بعد از بوق"`.

### Cause 3 — `VoicePhraseBuilder` drops lane clause in final stage and when confidence is LOW: **CONFIRMED**
- `app/src/main/java/com/example/navigation/VoicePhraseBuilder.kt:185-191`:
  `allowLanes = includeLaneGuidance && !isFinalStage && (laneDecision == null || (laneDecision.hasActionableLaneGuidance && !laneDecision.shouldSkipLaneChangeInstruction && laneDecision.confidence != LaneConfidence.LOW))`
- `app/src/main/java/com/example/ui/RahYabViewModelNavigationStep.kt:219` and `app/src/main/java/com/example/navigation/RahYabNavigationHub.kt:415` also pass `includeLaneGuidance = !useShortCloseTurn && (activeDecision?.hasActionableLaneGuidance == true)`, which is `false` whenever confidence is LOW (not even speaking `"Keep right."` / `"Keep left."`).
- `app/src/main/java/com/example/navigation/ApproachVoicePhraseFormatter.kt:25-33`: `STAGE_HW_2MI`, `STAGE_HW_500M`, `STAGE_HW_NOW`, `STAGE_CITY_1KM`, and `STAGE_CITY_POST_SIGNAL` do not pass or include `lanePhrase` at all.

### Cause 4 — `VoicePhraseBuilder` reads raw `maneuver.lanes` instead of validated `LaneGuidanceDecision`: **CONFIRMED**
- `app/src/main/java/com/example/navigation/VoicePhraseBuilder.kt:191`: calls `buildLaneVoiceClause(maneuver.lanes, language)` (`lines 371-425`), which inspects raw `lane.highlightTier == ACTIVE` / `lane.isRecommended` directly on `maneuver.lanes` — ignoring `LaneGuidanceDecision`'s restricted-lane filtering (HOV/bus), `preferredIndices`/`otherValidIndices`, and validation overrides.
- `app/src/main/java/com/example/navigation/LaneChangeCuePlanner.kt:80-84` similarly inspects raw `maneuver.lanes` (ignoring `isRestrictedForCars` and `LaneGuidanceDecision`).

### Cause 5 — No current-lane estimation (`Stay in` vs `Move to` vs `Use`): **CONFIRMED**
- Neither `NavigationSessionController.kt`, `VoicePhraseBuilder.kt`, `LaneGuidanceDecision.kt`, nor `LaneChangeTonePlayer.kt` tracks an assumed current lane after turns, ramps, merges, or followed HIGH/MEDIUM lane advice. All existing phrases unconditionally use `"use ..."` or `"Change lanes now, keep ..."`.

### Every Place That Speaks Lane Text Today
1. **Staged distance announcements (Phone & Android Auto)**:
   - `VoicePhraseBuilder.formatSpokenInstruction` (`VoicePhraseBuilder.kt:171-227`) -> `buildLaneVoiceClause(maneuver.lanes, language)` (`VoicePhraseBuilder.kt:371-425`) -> `ApproachVoicePhraseFormatter.formatStagePhrase` (`ApproachVoicePhraseFormatter.kt:16-45`, only on `STAGE_HW_1MI`, `STAGE_CITY_POST_SIGNAL_DIST`, `STAGE_CITY_1KM_POST_SIGNAL`, `STAGE_CITY_PRE_STOP_LINE`) and `VoicePhraseBuilder.buildEnglishInstruction` (`line 344`) / `VoicePersianPhraseBuilder.buildPersianInstruction` (`lines 21-49, 168-172`).
   - Invoked from `VoiceGuidanceManager.speakManeuver` (`VoiceGuidanceManager.kt:175-213`), called by:
     - Phone / Foreground ViewModel: `RahYabViewModelNavigationStep.kt:213-230`
     - Android Auto Headless Hub: `RahYabNavigationHub.kt:413-418`
2. **Dedicated lane-change cue**:
   - `RahYabViewModelSettings.evaluateLaneChangeCueImpl` (`RahYabViewModelSettings.kt:82-134`) -> `VoiceGuidanceManager.playLaneChangeCue` (`VoiceGuidanceManager.kt:355-391`) -> `LaneChangeTonePlayer.formatCuePhrase` (`LaneChangeTonePlayer.kt:63-77`, `"Change lanes now, keep right/left/middle."`) or `appendNowToPrompt(formatSpokenInstruction(...))`.
   - Currently dead when `turnFocusModeEnabled == true` (`RahYabViewModelSettings.kt:89`) and not called at all in headless `RahYabNavigationHub.applyHeadlessStep` (`RahYabNavigationHub.kt:365-425`).
3. **Turn Focus post-beep short phrase**:
   - `RahYabViewModelTurnFocus.evaluateTurnFocusImpl` (`RahYabViewModelTurnFocus.kt:154-190`) -> `activeDecision.resolveVoiceCue(...)` (`LaneGuidanceDecision.kt:76-110`) -> `VoiceGuidanceManager.playTurnFocusBeeps` (`VoiceGuidanceManager.kt:393-408`).
   - Currently gated on `turnFocusShortPhraseEnabled` (default `false`), returns `"Get in the blue lane."` on phone when diagram is visible, and is NOT invoked in headless `RahYabNavigationHub.applyHeadlessStep` (`RahYabNavigationHub.kt:374-424`).
4. **Voice test samples** (non-navigation):
   - `VoiceGuidanceManager.playVoiceSample` (`line 327`) & `speakExplicitLanguageTest` (`line 340`).

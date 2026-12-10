# GUIDE_STATUS.md

Driver-requested US guidance features for RahYab: landmark and traffic-light based directions, route preferences (main roads, no unpaved roads, no unprotected left turns), one-tap Minimal Alerts mode, and clear, timely instructions with minimal distraction.

## Progress Checklist
- [x] **G0** — Audit maneuver phrase builders, alerts/settings/sounds, and drive screen floating buttons
- [x] **L1** — `RouteReferencePoints`: on-route traffic signals & stop signs (junction check, mid-block crossing filter, Valhalla node cross-check)
- [x] **L2** — `LandmarkReferenceResolver`: nearby visible places with brand/popularity ranking, ambiguity check, city-only gate
- [x] **L3** — `ReferencePhraseFormatter` & voice integration (last two city cues <= 400 m, priority order, EN & FA phrases)
- [x] **L4** — Visuals: instruction banner reference chip, numbered signal badges & landmark highlight on map (last 400 m), Android Auto `Step` cue
- [x] **L5** — Settings toggle (`Landmarks and traffic lights in directions`), Diagnostics breakdown, and unit tests
- [x] **R1** — Settings section `Route preferences` (`Prefer main roads`, `Avoid unpaved roads`, `Avoid left turns without a traffic light`) persisted and wired across all routing flows
- [x] **R2** — Log bundled Valhalla version once; safe costing options (`exclude_unpaved`, `use_tracks`, `use_living_streets`, `service_penalty`)
- [x] **R3** — `RoutePreferenceScorer`: `trace_attributes` (`edge.surface`/`edge.unpaved`), `minorShare`, `unpavedMeters`, `unprotectedLefts`, penalty formula & 25% / 8 min cap
- [x] **R4** — `Strongly` mode: max 1 retry with `exclude_locations` (radius 10 m, < 1.5 s budget) within R3 limits
- [x] **R5** — Route preview badges & Copy route audit scorer values per candidate
- [x] **R6** — Route preferences unit tests
- [x] **A1** — `Minimal alerts` one-tap toggle (settings top, drive screen menu, Android Auto) & exact allowed/muted matrix
- [x] **A2** — Snapshot save/restore of individual alert settings, disabled UI state while active, drive screen badge
- [x] **A3** — Quiet window in EVERY mode (10 s before to 5 s after maneuver & during Turn Focus; critical alerts wait for phrase finish)
- [x] **A4** — Minimal alerts & quiet window unit tests
- [x] **C1** — Decluttered drive screen (moving > 3 m/s, 6 s idle hide, 8 s reveal on map tap, setting toggle, Android Auto essentials-only strip)
- [x] **C2** — Banner readability (>= 64 dp icon, >= 34 sp bold distance, >= 24 sp street max 2 lines / middle ellipsize, exit shield, >= 7:1 contrast, no animations, conditional "then" line)
- [x] **C3** — Consistent speech (unified template helper, nice rounding, no overlap, max 1 non-maneuver utterance per 4 s)
- [x] **C4** — Frame performance monitor (p95 > 33 ms for 10 s progressive reductions & restore, Diagnostics avg fps + reductions, isolated GPS-driven recomposition)
- [x] **C5** — Clarity & performance unit tests
- [x] **FINAL** — All unit tests pass, APK compiles cleanly, architecture line-count checks pass

---

## G0 Audit Tables

### 1. Where Maneuver Phrases Are Built (All Stages)
| Component | File | Responsibility |
|---|---|---|
| Trigger & stage selection | `navigation/NavigationVoiceTriggerPolicy.kt`, `navigation/ApproachVoiceSchedulePolicy.kt` | Selects stage (`STAGE_HW_2MI`, `STAGE_HW_1MI`, `STAGE_HW_HALF_MI`, `STAGE_HW_500M`, `STAGE_HW_QUARTER_MI`, `STAGE_HW_NOW`, `STAGE_CITY_1MI`, `STAGE_CITY_1KM`, `STAGE_CITY_HALF_MI`, `STAGE_CITY_1000FT`, `STAGE_CITY_POST_SIGNAL`, `STAGE_CITY_POST_SIGNAL_DIST`, `STAGE_CITY_1KM_POST_SIGNAL`, `STAGE_CITY_PRE_STOP_LINE`, `STAGE_CITY_NOW`, `STAGE_BIKE_100M`, `STAGE_BIKE_30M`, `STAGE_ARRIVED`). |
| Speech timing & dispatch | `voice/VoiceGuidanceManager.kt`, `navigation/SpeechTimingEstimator.kt` | Applies GPS latency + TTS lookahead distance adjustment and invokes `VoicePhraseBuilder.formatSpokenInstruction`. |
| Central phrase orchestrator | `voice/VoicePhraseBuilder.kt`, `voice/VoicePersianPhraseBuilder.kt` | Checks `CloseTurnVoicePolicy`, `LaneWideningVoiceHelper`, `LaneVoiceCueBuilder.buildEmbeddedClause`, delegates scheduled stages to `ApproachVoicePhraseFormatter`, falls back to English/Persian maneuver builders, appends lane hints and `buildBackToBackClause`. Also formats start, rerouting, arrival, and alert prompts. |
| Stage phrase formatter | `voice/ApproachVoicePhraseFormatter.kt` | Formats highway (`2mi`, `1mi`, `500m`, `now`) and city (`1km`, `post-signal`, `post-signal-dist`, `1km-post-signal`, `pre-stop-line`) phrases. |
| Standalone lane & widening cues | `voice/LaneVoiceCueBuilder.kt`, `navigation/LaneVoiceCueScheduler.kt`, `navigation/LaneWideningVoiceHelper.kt` | Generates standalone lane positioning and lane-widening cues. |

### 2. Every Alert Type, Setting, and Sound
| Alert Type | `UserSettings` Key (Default) | Sound / Speech Output |
|---|---|---|
| Over speed limit | `speedWarningAudioEnabled` (`true`), `speedWarningThresholdMph` (`5`) | `playOverspeedChime()` (`TONE_PROP_BEEP2`, 6 s cooldown) |
| Speed limit drop ahead | `alertSpeedDropEnabled` (`true`) | Spoken alert (`SpeedLimitDropVoiceTracker` / `AheadAlert`) |
| Sharp curve | `alertSharpCurveEnabled` (`true`) | Spoken alert (`AheadAlert`, `LOW_PRIORITY_ALERT`) |
| Toll booth | `alertTollBoothEnabled` (`true`) | Spoken alert (`AheadAlert`, `LOW_PRIORITY_ALERT`) |
| Railroad crossing | `alertRailroadEnabled` (`true`) | Spoken alert (`CRITICAL_ALERT`) |
| School zone | `alertSchoolZoneEnabled` (`true`) | Spoken alert (`AheadAlert`) |
| Stop sign | `alertStopSignEnabled` (`false`), `showStopSignsOnMap` (`true`) | Spoken alert (`AheadAlert`, `LOW_PRIORITY_ALERT`) |
| Traffic light voice | `alertTrafficLightEnabled` (`false`), `showTrafficLights` (`true`) | Spoken via `TrafficLightVoiceEvaluator` |
| Speed camera | `alertSpeedCameraEnabled` (`true`) | `playCameraAlertSound()` (`TONE_PROP_ACK`) + spoken `CRITICAL_ALERT` |
| Red light camera | `alertRedLightCameraEnabled` (`true`) | `playCameraAlertSound()` (`TONE_PROP_ACK`) + spoken `CRITICAL_ALERT` |
| Speed bump | `alertSpeedBumpEnabled` (`true`) | Spoken via `SpeedBumpAlertEvaluator` |
| Steep grade / downgrade | `alertSteepGradeEnabled` (`true`) | Spoken alert (`AheadAlert`) |
| User reports (8 types) | Always enabled during active drive | Spoken alert (`Crash`/`Road Closure` = `CRITICAL_ALERT`, others = `LOW_PRIORITY_ALERT`) |
| Severe weather alerts | `onlineWeatherAlertsEnabled` (`true`) | `speakWeatherAlert()` (`LOW_PRIORITY_ALERT`) |
| Turn Focus beeps | `turnFocusModeEnabled` (`true`), `turnFocusBeepsEnabled` (`true`) | `TurnFocusAudioPlayer` (3 beeps + optional short phrase) |
| Lane change / last-chance beeps | `laneChangeBeepsEnabled` (`true`), `lastChanceBeepEnabled` (`true`) | `LaneChangeTonePlayer` (triple / single beep) |
| Parking suggestions | Automatic near arrival | Card + optional voice prompt |

### 3. Every Floating Button on the Drive Screen
| Location | Element / TestTag | Essential While Moving (> 3 m/s)? |
|---|---|---|
| Right rail (`DriveControlRail`) | `simulate_wrong_turn_button` (sim nav only) | No (secondary — hide on idle) |
| Right rail | `cloud_status_button` | No (secondary — hide on idle) |
| Right rail | `simulate_toggle_button` | No (secondary — hide on idle) |
| Right rail | `simulate_speed_button` (sim active) | No (secondary — hide on idle) |
| Right rail | `repeat_voice_button` (nav active) | No (secondary — hide on idle) |
| Right rail | `toggle_voice_button` | No (secondary — hide on idle) |
| Right rail | `drive_voice_command_mic_button` | No (secondary — hide on idle) |
| Right rail / Top-right | `map_layers_button` | No (secondary — hide on idle) |
| Right rail | `toggle_3d_button` | No (secondary — hide on idle) |
| Right rail | `compass_mode_button` | No (secondary — hide on idle) |
| Right rail | `recenter_gps_button` | **Keep ONLY when `!isCameraFollowing`** |
| Right rail | `open_report_fab` | **Keep always** |
| Bottom-start (`DriveScreen`) | `SpeedometerAndLimitCluster` | **Keep always** |
| Bottom-start | `SimulationSpeedStepControls` (sim nav) | No (secondary — hide on idle) |
| Bottom-start | `ManualParkHereChip` / `map_attribution_badge` | Browse mode only |
| Top (`DriveTopOverlay`) | `TurnByTurnTopHud` (banner + lane panel) | **Keep always** |
| Bottom-center (`DriveScreen`) | `ActiveNavigationBottomBar` (ETA/progress + End) | **Keep always** |

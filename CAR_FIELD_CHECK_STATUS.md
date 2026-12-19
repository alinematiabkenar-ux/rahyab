# RahYab TASK 02 — Car & Phone Field Check Status

Generated: 2026-12-18 (workspace snapshot — **NO Git available in environment**, no pull/push claimed)
Previous baseline preserved: `/EXIT_FALLBACK_STATUS.md` (TASK 01 intact and verified)
Build target: **new APK needed** (built locally below); **no road-data pack rebuild needed** (`enhancement-pipeline/` unchanged)

---

## 1. Build & Artifact Identity (Local Workspace Only — NOT Uploaded to GitHub)

| Field | Value |
| --- | --- |
| APK path | `app/build/outputs/apk/debug/app-debug.apk` |
| Application ID (`package`) | `com.aistudio.rahyab.kqzmxv` |
| Namespace | `com.example` |
| `versionCode` / `versionName` | `85` / `"85.0"` (unchanged) |
| APK byte size | `108,699,581` bytes |
| APK SHA-256 | `1c9b0f8750b3731b7935af098d0a031f833ca4ff7d4f5fe89b5e3aab8fb2d93c` |
| Oregon pack verified on disk | `enhancement-pipeline/dist/published/or_advanced_roads.db` (`187,129,856` bytes, version `2026.12.18.2113`, SHA-256 `9d5f8c48f345c963bb7c64eea8303682fbc1ea7a8b7c731525fa2a698568873d`) |
| Git status | `NO_GIT` — workspace snapshot only; APK is NOT on GitHub |

---

## 2. Reproducible Bugs Found & Fixed (No Speculative Zoom Changes)

1. **`CarLanePanelBitmapRenderer.kt:84-87` — Android Auto lane panel hidden outside Turn Focus when all 3 lanes are valid and only the rightmost is preferred**
   - Previously checked `hasInvalidLane` and returned `false` if no lane was `INACTIVE`.
   - Fixed to check `hasLaneDistinction` (inactive lane OR `decision.preferredIndices.isNotEmpty() && decision.otherValidIndices.isNotEmpty()`), while preserving `if (!junctionPreviewEnabled) return false`.
   - Regression-verified in `GuidanceReplayTraceTest.allThreeLanesValid_rightmostPreferred_rendersEverywhereAndNeverAssumesVehicleLane`.

2. **`ValhallaResponseParser.kt:15,352` — Static `"route_0"` ID broke Turn Focus / pose reset on reroute with same maneuver index**
   - Every parsed primary route previously received `"route_0"`, preventing `TurnFocusSessionTracker`, `NavigationSessionController`, and `CarPoseFollower` from clearing per-route state on reroute.
   - Fixed with monotonic `routeIdSequence` (`route_${routeIndex}_${seq}`).
   - Regression-verified in `GuidanceReplayTraceTest.turnFocus_independentDistances_optionalCuesDisabled_closeTurns_staleJump_andRerouteSameIndex`.

3. **`RahYabNavigationHub.kt:396` — Headless notification fallback used raw `m.instructionEn`**
   - Replaced with `ExitSignpostSafety.safeFallbackInstructionEn(m)` (matching `HeadlessAutoNavigator.kt`) so unverified exit numbers never leak into the car/notification fallback text.
   - Regression-verified in `CarLandscapeOcclusionAndOfflineTest.safeFallbackInstruction_stripsUnsafeUnverifiedExitNumberForHeadlessNotification`.

4. **Opt-in bounded in-memory guidance trace added (`GuidanceTraceModels.kt`, `GuidanceTraceStore.kt`, `CarGuidanceTraceBridge.kt`, `DiagnosticsGuidanceTraceSection.kt`)**
   - Off by default (`AtomicBoolean` fast path; zero-allocation when disabled; `MAX_EVENTS = 512` ring buffer; injectable monotonic clock).
   - Strictly NO raw lat/lon coordinates (scrubbed defensively), NO destination names/addresses, NO uploads, NO per-frame production logging.
   - Explicitly separates app decisions (`DECISION_ONLY`), app-observed callbacks (`MEASURED_APP`), and host-controlled Android Auto template/display/audio output (`HOST_UNMEASURED` / `"unmeasured"`).
   - Exposed in Diagnostics (EN & FA localized strings, `48.dp` touch targets, `testTag`s) with copy/clear gated to parked state (`!(navState.isNavigating && navState.currentSpeedMps > 1.0f)`).
   - Note: `NavigationGuidanceTraceObservationTest` is retained explicitly as a JVM planning/observation test.

---

## 3. Observed-Distance Table by Event & Surface

> **Honesty rule**: JVM/Robolectric runs have NO real Android compositor, NO Android Auto DHU/head-unit, and NO speaker hardware. Real rendered pixel distances and acoustic playback distances are explicitly marked **`unmeasured`**.

| Event / Scenario | Surface | Simulation / JVM Decision | Emulator / Streaming Preview | Motorola Phone (Hardware) | AA Head Unit (Hardware) |
| --- | --- | --- | --- | --- | --- |
| Turn Focus enter (`cityDistanceMeters = 500 m`, beeps off) | `PHONE_SCREEN` | Blocked at `650 m`; enters at `480 m` (`shouldBeep = false`) | `unmeasured` | `unmeasured` | `unmeasured` |
| 3 valid lanes, rightmost preferred (`[VALID, VALID, ACTIVE]`) | `ANDROID_AUTO_APP_SURFACE` & `PHONE_SCREEN` | Tiers `[LIGHT, LIGHT, STRONG]`, `preferred=[2]`, overlay target `2`, AA panel eligible both inside & outside Turn Focus | `unmeasured` | `unmeasured` | `unmeasured` |
| Highway exit @ 65 mph (`29.06 m/s`) | `HEADLESS` / Voice | `hw_2mi` (`3,200 m`), `hw_1mi` (`1,600 m`), `hw_500m` (`480 m`) | `unmeasured` | `unmeasured` | `unmeasured` |
| City turn `> 1 km` w/ upstream signal (`~175 m`) | `HEADLESS` / Voice | `city_1km` at `990 m`, `BEFORE_TARGET_IN_WINDOW` at `165 m` | `unmeasured` | `unmeasured` | `unmeasured` |
| City turn `> 1 km` w/ signal at target / no signal | `HEADLESS` / Voice | `AT_TARGET_INTERSECTION` / `NONE` (zoom-independent) | `unmeasured` | `unmeasured` | `unmeasured` |
| Close consecutive turns (`100 m` vs `101 m`) | `HEADLESS` / Voice | Concise `true` at `100 m` (and `30 m`), `false` at `101 m` (geometric length) | `unmeasured` | `unmeasured` | `unmeasured` |
| Reroute with same maneuver index | `PHONE_SCREEN` & `ANDROID_AUTO_APP_SURFACE` | Unique `route.id` resets `TurnFocusSessionTracker` & `CarPoseFollower` (`justEntered = true`) | `unmeasured` | `unmeasured` | `unmeasured` |
| Stale GPS jumping past turn 1 | `PHONE_SCREEN` | Cleanly releases turn 1; transitions to turn 2 when before turn 2 pivot | `unmeasured` | `unmeasured` | `unmeasured` |
| AA `1280×720`, `448 px` left occlusion + area resize to `x=480..1260, y=40..700` | `ANDROID_AUTO_APP_SURFACE` | Usable width `832 px` -> `780 px`; left padding `>= 448` -> `>= 480`; finite bounded zoom | `unmeasured` | `unmeasured` | `unmeasured` |
| First rendered map frame & projected lane pixels | `PHONE_SCREEN` / `ANDROID_AUTO_APP_SURFACE` | `FIRST_RENDERED_FRAME` hook wired (`compositor=unmeasured`) | `unmeasured` | `unmeasured` | `unmeasured` |
| AA host template lane strip pixels | `ANDROID_AUTO_HOST_TEMPLATE` | `DIAGRAM_PRESENTATION` tagged `HOST_UNMEASURED` (`pixels=unmeasured`) | `unmeasured` | `unmeasured` | `unmeasured` |
| Audible TTS start/completion over speakers | `HEADLESS` / Audio | Callbacks mapped separately (`audible=unmeasured`) | `unmeasured` | `unmeasured` | `unmeasured` |

---

## 4. Replay Fixtures Description

- **Real Oregon pack fixture** (`GuidanceReplayTraceTest.realOregonPack_highSt_e11thEmx_beltline_and_i5Exits_enabledVsDisabled`): mirrors real rows from `enhancement-pipeline/dist/published/or_advanced_roads.db` (`2026.12.18.2113`) via `RobolectricSqliteTestDriver` and replays through `RouteExtrasPipeline.enrich` with pack **enabled** vs **disabled**:
  - **High St** (OSM way `498988295`)
  - **East 11th Ave including restricted EmX bus lane** (OSM way `498988289`) — confirms EmX bus lane is never marked active+restricted
  - **Beltline** (OSM way `1124584842`)
  - **I-5 Exits `195A` / `195B`** — confirms unverified exit number never appears when pack is disabled (preserving TASK 01)
- **Synthetic deterministic geometry fixtures**:
  - 3-valid-lanes rightmost-preferred straight corridor
  - Highway `3,975 m` corridor at `29.06 m/s` (65 mph)
  - City `1,475 m` corridor with upstream (`~175 m`), target, and no traffic signal
  - `30 m`, `100 m`, and `101 m` consecutive turn pairs (verified on real shape geometry)
  - Reroute JSON re-parse through `ValhallaResponseParser.parseRoutes`
  - `1280×720` landscape viewport with `448 px` left occlusion and dynamic `onVisibleAreaChanged` shrink

---

## 5. Exact Commands & Verification Results

1. Kotlin compilation:
   ```bash
   ./gradlew :app:compileDebugKotlin --console=plain
   ```
   Result: `BUILD SUCCESSFUL` (0 errors).

2. Targeted regression & real-pack replay suite (required mode):
   ```bash
   ./gradlew :app:testDebugUnitTest \
     --tests "com.example.GuidanceTraceStoreTest" \
     --tests "com.example.GuidanceReplayTraceTest" \
     --tests "com.example.CarLandscapeOcclusionAndOfflineTest" \
     --tests "com.example.NavigationGuidanceTraceObservationTest" \
     --tests "com.example.ArchitectureLineCountTest" \
     --tests "com.example.DriveFix1Test" \
     --tests "com.example.ExitFallbackSafetyTest" \
     --tests "com.example.OregonRealPackReplayTest" \
     --tests "com.example.CarSyncTest" \
     --tests "com.example.CloseTurnShortVoiceGuidanceTest" \
     --tests "com.example.VoiceCutoffAndLifecycleAcceptanceTest" \
     -Drahyab.oregonPackPath=/app/applet/enhancement-pipeline/dist/published/or_advanced_roads.db \
     -Drahyab.requireRealPack=true --console=plain
   ```
   Exact XML summary (`app/build/test-results/testDebugUnitTest/TEST-*.xml`):
   - **Total: 11 suites, 40 tests, 40 passed, 0 failed, 0 errors, 0 skipped**
     - `ArchitectureLineCountTest`: 1 pass (all non-exempt files `<= 450` lines)
     - `CarLandscapeOcclusionAndOfflineTest`: 3 pass
     - `CarSyncTest`: 6 pass
     - `CloseTurnShortVoiceGuidanceTest`: 4 pass
     - `DriveFix1Test`: 6 pass
     - `ExitFallbackSafetyTest`: 7 pass
     - `GuidanceReplayTraceTest`: 4 pass
     - `GuidanceTraceStoreTest`: 4 pass
     - `NavigationGuidanceTraceObservationTest`: 1 pass
     - `OregonRealPackReplayTest`: 1 pass
     - `VoiceCutoffAndLifecycleAcceptanceTest`: 3 pass

3. Debug APK build:
   ```bash
   ./gradlew :app:assembleDebug --console=plain
   ```
   Result: `BUILD SUCCESSFUL` (`app/build/outputs/apk/debug/app-debug.apk`, `108,699,581` bytes, SHA-256 `1c9b0f8750b3731b7935af098d0a031f833ca4ff7d4f5fe89b5e3aab8fb2d93c`).

4. **Blocked / Not Completed in This Environment**:
   - Full 500+ Robolectric suite in one command hit the cloud container proxy timeout (`DEADLINE_EXCEEDED` / `URL_TIMEOUT` after 6 minutes). Run remaining suites in smaller `--tests` batches if needed.
   - No physical Motorola phone, Android Auto head unit, DHU, USB cable, or audio hardware in container; real rendered frames, host template pixels, and speaker audibility remain **`unmeasured`**.

---

## 6. Update Checklist (Preserve Existing Offline Maps & User Data)

1. Do **NOT** uninstall RahYab and do **NOT** tap "Clear storage" / "Clear data" in Android Settings.
2. Install the new APK over the existing build (`adb install -r app/build/outputs/apk/debug/app-debug.apk` or tap the APK on-device and choose **Update**). Same `applicationId` (`com.aistudio.rahyab.kqzmxv`), `versionCode = 85`, and signing config preserve installed Oregon maps, voice packs, settings, and saved places.
3. No road-data pack rebuild is required; keep the existing Oregon pack (`2026.12.18.2113`).

---

## 7. Parked-Owner Field Check Checklist (Motorola Phone + Android Auto)

Perform all setup and copy steps **while parked**:

1. **Pre-drive (offline, phone screen locked test)**:
   - Open RahYab -> Diagnostics -> **Guidance trace (opt-in)** -> turn toggle **ON** (defaults to OFF).
   - Enable Airplane Mode (or disable mobile data/Wi-Fi) and confirm Oregon map, voice, and advanced road pack `2026.12.18.2113` show installed.
   - Confirm Android Auto **"Same as phone"** is enabled.
2. **Cold AA launch & screen-off drive**:
   - Lock the Motorola phone with screen off; connect to Android Auto.
   - Start a short offline route passing **High St**, **East 11th Ave (EmX bus lane)**, **Beltline**, and/or **I-5 195A/195B** (if safe on your normal drive).
   - Observe and note (do not touch phone while moving):
     - Does the AA lane panel appear for **3-valid-lanes rightmost-preferred** turns even before Turn Focus zooms in?
     - Does East 11th Ave avoid recommending the EmX bus lane?
     - Do highway cues fire cleanly around `2 mi`, `1 mi`, and `500 m` without clipping?
     - Do city turns `<= 100 m` apart use concise wording and `> 100 m` use full wording?
     - On a `448 px`-occluded landscape head unit, does the full vehicle marker and upcoming branch stay inside the visible area?
     - Trigger one intentional reroute (or reconnect AA once) and confirm Turn Focus re-engages on the new route.
3. **Post-drive (parked)**:
   - Stop and park the vehicle. Confirm the **Copy guidance trace** button unlocks.
   - Tap **Copy guidance trace** (and optionally check **Diagnostics -> Car sync** / **Car view**), paste into notes to confirm zero GPS coordinates or personal destination text appear, and record actual visual/audio observations next to the `unmeasured` rows above.

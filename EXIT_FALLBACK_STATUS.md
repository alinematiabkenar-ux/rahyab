# EXIT_FALLBACK_STATUS.md — TASK 01: Safe Exit Resolution with Missing, Partial, or Unrelated Road Packs

## Snapshot & Constraints
- **Workspace snapshot**: No Git repository present in workspace (`NO_GIT`); no pull, commit, push, release, or workflow trigger performed.
- **Reference baseline cited in task**: `alinematiabkenar-ux/rahyab` `main` at `28c6f94` (Android `84.0`).
- **Workspace app identity (preserved unchanged)**:
  - `namespace = "com.example"`
  - `applicationId = "com.aistudio.rahyab.kqzmxv"`
  - `versionCode = 85`
  - `versionName = "85.0"`
- **Published Oregon pack verified on disk** (downloaded from `enhancements-latest` release manifest):
  - Path: `enhancement-pipeline/dist/published/or_advanced_roads.db`
  - Size: `187,129,856` bytes
  - Version: `2026.12.18.2113` (`built_at_utc = 2026-12-18T21:13:17Z`)
  - Format: `rahyab_advanced_roads_v1`
  - SHA-256: `9d5f8c48f345c963bb7c64eea8303682fbc1ea7a8b7c731525fa2a698568873d` (matched `enhancements_manifest.json`)
  - Counts: `roadSegments=370839, trafficSignals=2362, highwayExits=3957, roadRestrictions=46`
  - `PRAGMA integrity_check`: `ok` (`integrity=true`), R*Tree ID-set parity: `true`
- **Deliverable type**: **New APK required. No pack rebuild required.** The published `or_advanced_roads.db` (`2026.12.18.2113`) already contains the required branch geometry (`polyline`, `attributes_json`) and resolves `195A`, `195B`, and `194A` accurately.

---

## Comparison: No Pack vs Unrelated Pack vs Oregon Pack (Same Maneuvers)

All rows below come verbatim from `OregonRealPackReplayTest` against `or_advanced_roads.db` (`2026.12.18.2113`) and its variant DBs with **zero destination text** on the route maneuver and core node `838289902` (`ref = "195A"`) present at `44.0803127, -123.0466685`:

| Maneuver | Pack Mode | User-Visible Exit Number | Branch / Name | Provenance | Internal `osmExitNodeId` | Spoken Fallback (EN / FA) |
|---|---|---|---|---|---|---|
| I-5 Exit `195B` (historical pre-fix control) | `legacyNearestNodeFirst=true`, no pack | `195A` **(bug reproduced)** | none | `OSM_CORE_PROVISIONAL` | `838289902` | *(pre-fix leaked `195A`)* |
| I-5 Exit `195B` | **No pack** (`null`) | `null` (withheld) | `null` | `numberSource=NONE` | `838289902` | `"Take the exit on the right"` / `"از خروجی سمت راست خارج شوید"` |
| I-5 Exit `195B` | **Unrelated pack** (Washington `165A`, zero OR rows) | `null` (withheld) | `null` | `numberSource=NONE` | `838289902` | `"Take the exit on the right"` / `"از خروجی سمت راست خارج شوید"` |
| I-5 Exit `195B` | **Legacy pack** (missing `polyline`/`osm_exit_nodes`) | `null` (withheld) | `null` | `numberSource=NONE` | `838289902` | `"Take the exit on the right"` / `"از خروجی سمت راست خارج شوید"` |
| I-5 Exit `195B` | **Empty local candidates** (valid schema, 0 rows) | `null` (withheld) | `null` | `numberSource=NONE` | `838289902` | `"Take the exit on the right"` / `"از خروجی سمت راست خارج شوید"` |
| I-5 Exit `195B` | **Corrupt pack** (non-SQLite payload) | `null` (withheld) | `null` | `numberSource=NONE` | `838289902` | `"Take the exit on the right"` / `"از خروجی سمت راست خارج شوید"` |
| I-5 Exit `195B` | **Oregon pack, ambiguous** (no outgoing way ID & no outgoing bearing) | `null` (withheld) | `null` | `numberSource=NONE` | `838289902` | `"Take the exit on the right"` / `"از خروجی سمت راست خارج شوید"` |
| I-5 Exit `195B` | **Oregon pack** (way `303113580` + geometry) | **`195B`** | `OR 569 West` / `Randy Papé Beltline;Airport;Florence` | `OSM_BRANCH_VERIFIED` (record `3817`, conf `0.91`) | matched | Exit `195B` (no `Gateway Mall`) |
| I-5 Exit `195B` | **Oregon pack, geometry-only** (missing way IDs) | **`195B`** | `OR 569 West` / `Randy Papé Beltline;Airport;Florence` | `OSM_BRANCH_VERIFIED` (record `3817`, conf `0.91`) | matched | Exit `195B` (no `Gateway Mall`) |
| I-5 Exit `195A` | **Oregon pack** (way `1124885805` + geometry) | **`195A`** | `Beltline Road East;Springfield;Gateway Mall` | `OSM_BRANCH_VERIFIED` (record `3932`, conf `0.91`) | matched | Exit `195A` (no `Airport`) |
| I-5 Exit `195A` | **Oregon pack, geometry-only** (missing way IDs) | **`195A`** | `Beltline Road East;Springfield;Gateway Mall` | `OSM_BRANCH_VERIFIED` (record `3932`, conf `0.91`) | matched | Exit `195A` (no `Airport`) |
| I-5 Exit `194A` | **Oregon pack** (no destination, missing way IDs) | **`194A`** | `OR 126 East` / `Springfield` | `OSM_BRANCH_VERIFIED` (record `3929`, conf `0.91`) | matched | Exit `194A` |
| I-5 `195A <-> 195B` swapped DB control | Swapped Oregon DB | Flips cleanly (`195B -> 195A`, `195A -> 195B`) | — | — | — | Confirms output comes from real pack rows |

---

## Changes Made (Summary)
- **Single safety gate**: `ExitSignpostSafety.kt` enforces per-field provenance visibility (`VALHALLA`, `OSM_BRANCH_VERIFIED`, `ODOT_CONNECTION` only), strips `OSM_CORE_PROVISIONAL`, sanitizes fallback `instructionEn` so unverified exit numbers cannot re-enter via raw instruction text, and provides side phrases (`on the right`/`on the left`, `سمت راست`/`سمت چپ`, omitted when unknown).
- **Pipeline & matcher hardening**:
  - `RouteExtrasPipeline.kt` + `OsmCoreExitHelper.kt` (extracted from `OsmLaneTagParser.kt` to stay under the 450-line limit): record nearest core `osm_exit_nodes` linkage strictly internally (`osmExitNodeId` + provenance record IDs) without populating user-visible `signpost`.
  - `AdvancedExitMatcher.kt`: rejects single numbered nodes with `hasBranchEvidence == false`, rejects unnamed matches lacking branch evidence, and requires **outgoing branch bearing** (not incoming highway approach bearing!) when no connected outgoing way ID matches. *(Caught live during this task by the real Oregon pack `ambiguous195B` test!)*
  - `AdvancedRoadRouteEnricher.kt` + `AdvancedRoadCorridorEnricher.kt` (extracted to keep file under 450 lines): strips provisional fields on empty/null/ambiguous/low-confidence/conflicting results, never merges a conflicting branch destination onto a trusted Valhalla exit number, restricts `collectOutgoingWayIds` strictly below `nextManeuver.beginShapeIndex` (even when two decisions sit within 3 vertices) and stops on `> 60°` bearing divergence, and avoids borrowing next-maneuver bearing when `nextBegin == begin`.
- **All final display & voice consumers gated via `ExitSignpostSafety`**: `VoicePhraseBuilder.kt`, `VoicePersianPhraseBuilder.kt`, `ApproachVoicePhraseFormatter.kt`, `LaneGuidanceDecision.kt`, `JunctionScene.kt`, `CarManeuverMapper.kt`, `CarLanePanelBitmapRenderer.kt`, `NavigationHudComponents.kt`, `RouteProgressBarPlanner.kt`, `ExitGoreTimingHelper.kt`, `RahYabNavigationHub.kt`, `HeadlessAutoNavigator.kt`, `TurnFocusPlanner.kt`.
- **Tests added/updated**:
  - `ExitFallbackSafetyTest.kt` (new, 7 tests): asserts actual EN & FA text across voice builders, approach stages, cue builders, junction scenes, Android Auto Step & Lane Panel specs, progress bar labels; single-node rejection; independent provenance; two decisions within 3 vertices + `> 60°` bearing reversal; rerouting canceling stale queued exit speech; reliable unnumbered ODOT exit retention; no-pack internal-only recording.
  - `OregonRealPackReplayTest.kt`: tests `noPack`, `unrelatedWa`, `legacyPack`, `emptyLocal`, `corruptPack`, `ambiguous`, geometry-only (missing way IDs) for `195A`/`195B`/`194A`, swapped-number control, and retains pre-fix `195A` leak strictly under a labeled historical negative control (`legacyNearestNodeFirst=true`).
  - `PrecisionWrongExitMigrationTest.kt`: updated `a4_exitInfoCrossCheckFillsMissingWithoutOverwritingValhalla` to verify Valhalla preservation, internal `osmExitNodeId`, and non-leakage of provisional `194B`.
  - `AdvancedLanesAndExitsTest.kt` & `AdvancedRoadDataMatcherTest.kt`: updated synthetic test fixtures to supply real-schema `polyline` branch geometry (and matching incoming `road_identifier = 'WILLAMETTE ST'` on the synthetic sample exit row while preserving `highway_number = 'I-5'`).

---

## Reproducible Verification Commands & Results

1. **Real-pack replay + fallback safety + architecture line count**
   ```bash
   ./gradlew :app:testDebugUnitTest \
     --tests "com.example.OregonRealPackReplayTest" \
     --tests "com.example.ExitFallbackSafetyTest" \
     -Drahyab.oregonPackPath=/app/applet/enhancement-pipeline/dist/published/or_advanced_roads.db \
     -Drahyab.requireRealPack=true \
     --console=plain
   ```
   Result: **BUILD SUCCESSFUL** — `OregonRealPackReplayTest`: `1/1 passed, 0 skipped, 0 failed`; `ExitFallbackSafetyTest`: `7/7 passed, 0 skipped, 0 failed`.

2. **Targeted lane/exit/AA/voice regressions**
   ```bash
   ./gradlew :app:testDebugUnitTest \
     --tests "com.example.AdvancedLanesAndExitsTest" \
     --tests "com.example.ExitAndLaneValidationEdgeCasesTest" \
     --tests "com.example.DiagFixCarAndReportTest" \
     --tests "com.example.LaneViewRedesignTest" \
     --tests "com.example.CarViewMatchPhoneAndLaneTest" \
     --tests "com.example.LaneVoiceGuidanceTest" \
     --tests "com.example.NavigationGuidanceTraceObservationTest" \
     --console=plain
   ```
   Result: **BUILD SUCCESSFUL** (all 7 classes passed, 0 failed). Earlier run also confirmed `PrecisionWrongExitMigrationTest` and `ArchitectureLineCountTest` passed (all non-exempt `app/src/main/java` Kotlin files `<= 450` lines).

3. **Full unit test suite**
   ```bash
   ./gradlew :app:testDebugUnitTest \
     -Drahyab.oregonPackPath=/app/applet/enhancement-pipeline/dist/published/or_advanced_roads.db \
     -Drahyab.requireRealPack=true \
     --console=plain
   ```
   Result: **501 tests completed, 500 passed, 1 failed** (`AdvancedRoadDataMatcherTest.kt:124`, legacy sample DB missing `polyline` and using incompatible `road_identifier = 'I-5'` vs incoming `'WILLAMETTE ST'`).
   After fixing that synthetic test fixture, re-run:
   ```bash
   ./gradlew :app:testDebugUnitTest --tests "com.example.data.packs.AdvancedRoadDataMatcherTest" --console=plain
   ```
   Result: **BUILD SUCCESSFUL — `4/4 passed, 0 skipped, 0 failed`**.

4. **Compile & Debug APK build**
   ```bash
   ./gradlew :app:compileDebugKotlin :app:assembleDebug --console=plain
   ```
   Result: **BUILD SUCCESSFUL** (9s).
   Artifact: `app/build/outputs/apk/debug/app-debug.apk` (`108,687,679` bytes).

---

## Blockers & Pending Checks
- **Automated blockers**: None.
- **Git / remote sync**: Unavailable in this environment (`NO_GIT`); changes remain local to this workspace snapshot.
- **Pending real-hardware checks** (cannot be verified on JVM/Robolectric):
  - [ ] Physical Motorola device + Android Auto head unit drive-through of I-5 Exits `195A`, `195B`, and `194A` with **no pack**, **unrelated pack**, and **Oregon pack (`2026.12.18.2113`)** confirming rendered banners, junction view artwork, car Step/Lane panel rendering, and actual TTS audio output.
  - [ ] Physical Android Auto test with phone screen off and airplane mode verifying zero internet dependency and clean reroute preemption on live GPS departure.
  - [ ] Next unchecked step: install `app/build/outputs/apk/debug/app-debug.apk` on test device and run the physical hardware checklist above.

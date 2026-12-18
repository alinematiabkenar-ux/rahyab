# Advanced Lane Guidance & Highway Exit Data — Status

Status reflects verified automated builds and tests in the cloud workspace.
Do NOT treat simulated JVM/Robolectric tests as proof of real-world road readiness.
Physical Motorola phone and Android Auto head-unit verification remain open.

- `versionCode = 83`, `versionName = "83.0"`, `applicationId = "com.aistudio.rahyab.kqzmxv"`, `namespace = "com.example"`, and signing configs were preserved unchanged.
- Only `testOptions.unitTests.all` in `app/build.gradle.kts` was updated to forward `rahyab.oregonPackPath` and `rahyab.requireRealPack` to forked test JVMs.
- No releases were published, no workflows were triggered, and core map/imagery/voice pipelines were untouched.
- **Deployment Requirement**: **New APK required** (contains exit-order/provenance, 20 m approach sampling, and restriction-only/contradiction fixes). The published Oregon pack (`2026.12.18.2113`, SHA-256 `9d5f8c48f345c963bb7c64eea8303682fbc1ea7a8b7c731525fa2a698568873d`) passes integrity and all 6 R*Tree parity checks and already holds valid `195A`/`195B`/`194A` and lane/restriction rows — **no Oregon pack rebuild is required** to begin field testing.

## Checklist
- [x] Download and verify published Oregon pack `2026.12.18.2113` (run `50389433276`, `187,129,856` bytes, SHA-256 exact match, `PRAGMA integrity_check = ok`, 1:1 R*Tree ID-set parity on all 6 tables)
- [x] Fix production exit selection order (`RouteExtrasPipeline` + `ValhallaRoutingEngine`) and add per-field `SignpostProvenance` (`ExitFieldSource`)
- [x] Harden `AdvancedExitMatcher` (connected `osm_way_id` matching, bearing separation, semicolon candidate splitting, core OSM deduplication, atomic branch selection, zero destination leakage on ambiguous ties, unnumbered exits preserved)
- [x] Fix `AdvancedRoadRouteEnricher` (20 m backward distance-interpolated approach sample capped at preceding maneuver, incoming edge way ID & street name rather than outgoing street, removed `instructionEn` prose fallback)
- [x] Fix `AdvancedLaneEnricher` & `OsmLaneTagParser` (restriction-only OSM ways applied on existing Valhalla slots when `turn:lanes*` is null, contradictory tag detection, all-restricted masks suppress unsafe advice instead of clearing silently)
- [x] Add `ManeuverTimingPlanner.plannedPreparationThresholdMeters` and `NavigationGuidanceTraceObservationTest` separating calculated, simulated, and unmeasured observed metrics
- [x] Upgrade `OregonRealPackReplayTest` with dynamic metadata, required CI vs optional local mode, negative control swapping `195A`/`195B`, zero-destination `195B` test, real High St / East 11th / Main St / Kincaid St / Beltline rows
- [x] Add `ExitAndLaneValidationEdgeCasesTest` covering splits, nearer wrong exit, opposing carriageway, ambiguous tie, shared `"195A;195B"` ref, unnumbered exit, Valhalla signpost preservation, sparse/dense 20 m interpolation, all-restricted & contradictory tags
- [x] Pass Python pipeline tests (`10/10`), `:app:compileDebugKotlin`, targeted unit & required real-pack tests, and `:app:assembleDebug`
- [ ] Physical Motorola phone drive test (real GPS, lane panel rendering timing, map overlay, TTS audio start/completion)
- [ ] Physical wired/wireless Android Auto head-unit drive test (real DHU/car rendering & speech timing, `195A` vs `195B`, EmX bus lane, close turns)
- [ ] Validate wider rollout for WA / NorCal / SoCal packs after Oregon field verification

## Reproducible Commands
```bash
# 1. Python pipeline unit tests
python3 -m unittest discover -s enhancement-pipeline -v

# 2. Required real-pack integration test (fails if pack missing/corrupt/parity fails)
./gradlew :app:testDebugUnitTest \
  --tests "com.example.OregonRealPackReplayTest" \
  -Drahyab.oregonPackPath=enhancement-pipeline/dist/published/or_advanced_roads.db \
  -Drahyab.requireRealPack=true --console=plain

# 3. Core edge-case, trace-observation, and regression suites
./gradlew :app:testDebugUnitTest \
  --tests "com.example.ExitAndLaneValidationEdgeCasesTest" \
  --tests "com.example.NavigationGuidanceTraceObservationTest" \
  --tests "com.example.AdvancedLanesAndExitsTest" \
  --tests "com.example.ArchitectureLineCountTest" \
  --tests "com.example.PrecisionWrongExitMigrationTest" \
  --tests "com.example.PrecisionValidatorScenariosTest" \
  --tests "com.example.DiagFixCarAndReportTest" --console=plain

# 4. Compile & build debug APK
./gradlew :app:compileDebugKotlin :app:assembleDebug --console=plain
```

## Published Oregon Pack Verification (`2026.12.18.2113`)
- Source: GitHub Actions run `50389433276`, `built_at_utc = 2026-12-18T21:13:17Z`, `overture_status = ok`, `osm_lanes_status = ok`, `hpms_status = ok`.
- File: `enhancement-pipeline/dist/published/or_advanced_roads.db` (`187,129,856` bytes, SHA-256 `9d5f8c48f345c963bb7c64eea8303682fbc1ea7a8b7c731525fa2a698568873d`).
- `PRAGMA integrity_check`: `ok`.

| Table (PK) | Table Rows | R*Tree Rows | Missing | Extra |
| --- | ---: | ---: | ---: | ---: |
| `road_segments` (`id`) | 370,839 | 370,839 | 0 | 0 |
| `traffic_signals` (`id`) | 2,362 | 2,362 | 0 | 0 |
| `highway_exits` (`id`) | 3,957 | 3,957 | 0 | 0 |
| `road_restrictions` (`id`) | 46 | 46 | 0 | 0 |
| `osm_lane_ways` (`way_id`) | 56,723 | 56,723 | 0 | 0 |
| `osm_exit_nodes` (`node_id`) | 859 | 859 | 0 | 0 |

- Exit counts:
  - `highway_exits`: `3,957` total (`odot_highway_connections`: `2,937`, `0` with `exit_number`; `osm_motorway_junctions`: `1,020`, `1,020` nonempty `exit_number`, `1,020` distinct `source_record_id`, `197` alphanumeric, `0` shared semicolon refs).
  - `osm_exit_nodes`: `859` total, `628` nonempty `ref`, `0` shared semicolon refs.
- `restricted_lanes` audit (`327` total rows, `206` with all three `turn_lanes*` null):
  - `partial_no_none`: `132` total (`79` with no `turn_lanes*`).
  - `designated_only`: `191` total (`126` with no `turn_lanes*`).
  - `strict_all_no`: `1` total (`1` with no `turn_lanes*`, `w595610410` Southwest 1st Ave, `oneway=yes`, `lanes=1`, `motor_vehicle:lanes:backward=no`).
  - `informational` / malformed: `3` total (`0` with no `turn_lanes*`, e.g., `bus:lanes=1`, `psv:lanes=|designate`).
  - `access:lanes` vs `motor_vehicle:lanes` contradictions: `0`.

## Old vs New Real-Pack Replay (`OregonRealPackReplayTest`)
- **`44.0803127, -123.0466685` (`195A` node `838289902` + `195A` ramp `w1124885805` + `195B` ramp `w303113580` at identical coordinates)**:
  - **Without advanced pack (core nearest-node only)**: `195B` branch received **`195A`** (`OSM_CORE_PROVISIONAL`), demonstrating the nearest-node bug.
  - **With advanced pack + `RouteExtrasPipeline` (ZERO destination text)**:
    - `195B` outgoing branch (`w303113580`) resolved **`195B`**, branch `OR 569 West`, destination `Randy Papé Beltline;Airport;Florence` (`OSM_BRANCH_VERIFIED`, record `3817`). Did NOT inherit `195A` or `Gateway Mall`.
    - `195A` outgoing branch (`w1124885805`) resolved **`195A`**, destination `Beltline Road East;Springfield;Gateway Mall` (`OSM_BRANCH_VERIFIED`, record `3932`). Did NOT mix `Airport`.
  - **Negative control (swapped `195A` ↔ `195B` in temp mirror DB)**: flipped results to `195A` on `195B` branch and `195B` on `195A` branch, confirming assertions genuinely fail on wrong data.
- **Additional verified real rows**:
  - `194A`: retained `194A`.
  - `w498988295` (`High Street` → `East 8th Avenue`, differing outgoing street): 3 lanes, actionable guidance.
  - `w498988289` (`East 11th Avenue`, EmX bus right lane with `turn:lanes`): 3 lanes, lane `2` restricted & excluded.
  - `w87663417` (`Main Street` / `OR 126 Business` → `South A Street`, differing outgoing street): 2 lanes, primary `[0]`.
  - `w5499695` (`Kincaid Street`, real restriction-only row with `turn_lanes = NULL`, `access:lanes=yes|no`, `bus:lanes=yes|designated`): restricted slot `1` on existing 2-lane Valhalla maneuver.
  - `w1124584842` (`Randy Papé Beltline` / `OR 569`): `>= 4` lanes.

## Calculated vs Simulated vs Observed Timing (`NavigationGuidanceTraceObservationTest`)
Host JVM tests have no real display compositor, Android Auto DHU, or audio output; real render/speech timings are reported as `unmeasured`.

| Case | Surface | Calculated Threshold | Simulated Panel Eligible | Simulated Overlay Eligible | Observed Panel Render | Observed Overlay Render | Observed Speech Start / Complete |
| --- | --- | ---: | ---: | ---: | --- | --- | --- |
| `eugene_high_st` (13.4 m/s) | `PHONE_SCREEN` | 348 m | 600 m | 340 m | `unmeasured` | `unmeasured` | `unmeasured` / `unmeasured` |
| `eugene_high_st` (13.4 m/s) | `ANDROID_AUTO` | 348 m | 600 m | 340 m | `unmeasured` | `unmeasured` | `unmeasured` / `unmeasured` |
| `i5_exit_195b` (29.0 m/s) | `PHONE_SCREEN` | 1,044 m | 1,600 m | 1,000 m | `unmeasured` | `unmeasured` | `unmeasured` / `unmeasured` |
| `i5_exit_195b` (29.0 m/s) | `ANDROID_AUTO` | 1,044 m | 1,600 m | 1,000 m | `unmeasured` | `unmeasured` | `unmeasured` / `unmeasured` |

## Automated Verification Results (Exact Counts)
- Python pipeline unit tests (`enhancement-pipeline/`): **10 passed, 0 failed, 0 skipped**.
- Required real-pack & lane/exit batch (`OregonRealPackReplayTest`, `AdvancedLanesAndExitsTest`, `NavigationGuidanceTraceObservationTest`): **18 passed, 0 failed, 0 skipped** (confirming `OregonRealPackReplayTest` actually executed, NOT skipped).
- Edge-case & regression batch (`ExitAndLaneValidationEdgeCasesTest`, `ArchitectureLineCountTest`, `PrecisionWrongExitMigrationTest`, `PrecisionValidatorScenariosTest`, `DiagFixCarAndReportTest`): **28 passed, 0 failed, 0 skipped**.
- `:app:compileDebugKotlin`: **PASSED**.
- `:app:assembleDebug`: **PASSED** (`app/build/outputs/apk/debug/app-debug.apk`).
- Note on SQLite R*Tree in Robolectric: production Android uses `BundledSQLiteDriver` (native R*Tree). Robolectric's host JVM SQLite omits `module: rtree`, so `OregonRealPackReplayTest` verifies full R*Tree ID-set parity via Python `sqlite3` on the unmodified pack and mirrors exact bbox rows into a temp plain-table DB for JVM replay.

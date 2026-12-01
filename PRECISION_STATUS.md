# RahYab Highway Exit & Lane Precision Status

## Pipeline (data-pipeline/, .github/)
- [x] P1 — DONE: Created `data-pipeline/extras_osm_lanes.py` called from `extras_builder.py` (streams `osmium tags-filter` + `osmium export -f geojsonseq` into `osm_lane_ways`)
- [x] P2 — DONE: Extracted `osm_exit_nodes` (`highway=motorway_junction`) with lat/lon index into extras DB
- [x] P3 — DONE: Computed per-state lane & exit coverage report, printed in build log, and stored `"coverage"` in state manifest entry
- [x] P4 — DONE: Bumped extras `schema_version` to 3 (preserving v2 tables), added Python fixture tests (`test_osm_lanes.py`) for P1–P3, verified `python3 -m py_compile data-pipeline/*.py` & 26/26 Python tests pass

## App
- [x] A1 — DONE: `OsmLaneRepository` (`data/packs`) with per-route batch lookup for `osm_lane_ways` by `way_id` and `osm_exit_nodes` by lat/lon radius, schema v3 support in `ExtrasDbReader`, tolerating missing tables (verified with Robolectric tests)
- [x] A2 — DONE: Restricted lanes (`LaneInfo.isRestrictedForCars`, `OsmLaneTagParser` forward/backward bearing resolution, HOV/bus/psv/taxi/access removal in route enrichment & `LaneGuidanceValidator`, `"restricted_lane_removed"`)
- [x] A3 — DONE: Exit-only lane detection (700 m lookback + `exit_target_is_through`), unmarked outer lane fallback (`unmarked_outer_lane`), and OSM lane count & arrow cross-check in `LaneGuidancePrecisionHelper` & `LaneGuidanceValidator`
- [x] A4 — DONE: Exit info cross-check against `osm_exit_nodes` within 150 m (`ExitInfoSource` = `VALHALLA`/`OSM`/`BOTH`/`NONE`, non-overwriting merge in `OsmLaneTagParser`, Diagnostics display, voice/banner exit number)
- [x] A5 — DONE: Heading-aware map matching (`NavigationGeometryHelper.snapToRoute` with `distance + 0.4 * bearingDiff`, >75° rejection unless no segment within 30 m, speed >= 3 m/s, unit tests for frontage road, 8° ramp, opposite carriageway)
- [x] A6 — DONE: Faster missed-exit / wrong-branch detection (`MissedExitDetector` rules a, b, c + 48 m / 30 m fallback + 12 s cooldown + simulated missed/normal exit unit tests)
- [x] A7 — DONE: Gore-point timing verification for exits (`RouteManeuver.goreShapeIndex`, `ExitGoreTimingHelper`, `ExitGoreCueDiagnosticsStore`, `edge.use` ramp parsing in `ValhallaTraceAttributesParser`, `NavigationSessionController` & `TurnFocusSessionTracker` gore measurements, Diagnostics display, JVM + Robolectric tests)
- [x] A8 — DONE: "Wrong exit" report button next to wrong-lane button (`ReportWrongExitButton`), Room `wrong_exit_reports` v7 entity/DAO + additive `MIGRATION_6_7` + migration test, 40 m / 30° per-mapVersion suppression (`WrongExitSuppressionHelper`), Diagnostics "Exit reports" card with Copy all & Clear, EN + FA strings
- [x] A9 — DONE: Diagnostics "Lane data coverage on this route" card (`DiagnosticsRouteCoverageSection`) & "Copy route audit" (< 200 KB plain text via `RouteAuditExporter`), EN + FA strings, and 12-scenario validator + audit export unit test suite (`PrecisionValidatorScenariosTest`)

## Final
- [x] FINAL — DONE: `python3 -m py_compile data-pipeline/*.py` & 26/26 Python tests pass, all 16 JVM + SDK-35 Robolectric Kotlin test suites (including 12-scenario validator, Room MIGRATION_6_7, gore timing, missed-exit, heading-aware snap, OSM lanes/exits, and `ArchitectureLineCountTest`) pass, every new `.kt`/`.py` file is under 400 lines, and APK compiles cleanly with zero errors

## Fix F1-F3
- [x] F1 — DONE: Fixed `OsmLaneTagParser.kt` restricted-lane rules (`SPECIAL_MODE_BASES` = `hov/bus/psv/taxi` only, `SPECIAL_RESTRICTED_TOKENS` = `"designated"` only, removed `"hgv"` from `GENERAL_RESTRICTED_TOKENS`, `;`-separated slots require EVERY token restricted, bearing-aware motorway `:forward`/`:backward` selection)
- [x] F2 — DONE: Added plausibility guard (`OsmLaneTagParser.applyOsmRestrictionsWithStatus` / `isRestrictionDataImplausible`, `RouteManeuver.hasImplausibleOsmRestrictions`, `LaneGuidanceValidator` reason `"restriction_data_implausible"` when all lanes would be restricted, while keeping sole-target removal intact)
- [x] F3 — DONE: Audited tests and updated `PrecisionOsmAndLaneTest` with all required cases (`bus:lanes=yes|yes|designated`, `bus:lanes=yes|yes|yes`, `hgv:lanes=yes|yes|no`, `hov:lanes=|designated` & `||designated`, `access:lanes=yes|yes|no`, `taxi:lanes=designated||`, semicolon multi-token slots, all-slots-restricted plausibility guard + sole-target removal, and motorway oneway `hov:lanes:forward` vs `hov:lanes:backward` by route bearing)
- [x] FINAL (Fix F1-F3) — DONE: All 16 JVM + SDK-35 Robolectric unit test suites (including `PrecisionOsmAndLaneTest`, `PrecisionValidatorScenariosTest`, and `ArchitectureLineCountTest`) pass, and APK compiles cleanly with zero errors

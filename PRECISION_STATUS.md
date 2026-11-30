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
- [ ] A4 — TODO: Exit info cross-check against `osm_exit_nodes` within 150 m (`exitInfoSource` = `VALHALLA`/`OSM`/`BOTH`/`NONE`, Diagnostics display, voice/banner exit number)
- [ ] A5 — TODO: Heading-aware map matching (`snapToRoute` with `distance + 0.4 * bearingDiff`, >75° rejection unless no segment within 30 m, speed >= 3 m/s, unit tests)
- [ ] A6 — TODO: Faster missed-exit / wrong-branch detection (rules a, b, c + 48 m fallback + 12 s cooldown + unit tests)
- [ ] A7 — TODO: Gore-point timing verification for exits (distance measured to start of ramp edge / gore, Turn Focus + voice cues, Diagnostics "distance to gore at each cue", unit test)
- [ ] A8 — TODO: "Wrong exit" report button next to wrong-lane button, Room `wrong_exit_reports` table with additive migration + migration test, 40 m / 30° suppression, Diagnostics "Exit reports" with Copy all & Clear, EN + FA strings
- [ ] A9 — TODO: Diagnostics "Copy route audit" (< 200 KB plain text) and "Lane data coverage on this route", plus comprehensive unit tests including >= 12 validator scenarios

## Final
- [ ] FINAL — TODO: `python3 -m py_compile data-pipeline/*.py`, all Python & Kotlin unit tests pass, APK builds with zero errors, mark everything DONE

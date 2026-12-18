# Advanced Lane Guidance & Highway Exit Data — Status

Status reflects verified automated builds and tests in the cloud workspace.
Physical Motorola phone and Android Auto head-unit verification remain open.

- `app/build.gradle.kts` was NOT modified (`versionCode = 83`, `versionName = "83.0"`, `applicationId = "com.aistudio.rahyab.kqzmxv"`, `namespace = "com.example"` preserved as found).
- No releases were published and no production GitHub Actions workflows were triggered.
- Temporary downloads (`/tmp/pyosmium`, `/tmp/osm_or`) were removed after build verification.

## Checklist
- [x] Inspect live authoritative Oregon/ODOT TransGIS, Geofabrik OSM PBF, FHWA HPMS, WSDOT, and Caltrans schemas
- [x] Upgrade `enhancement-pipeline/` (`schema.py`, `sources_oregon.py`, `sources_osm_lanes.py`, `sources_hpms_lanes.py`, `build_advanced_roads.py`, `manifest_enhancements.py`) and `.github/workflows/build-enhancement-packs.yml` with publish regression guard
- [x] Run Python pipeline unit tests (`python3 -m py_compile enhancement-pipeline/*.py && python3 -m unittest discover -s enhancement-pipeline -v` -> 10/10 passed)
- [x] Build real Oregon pack (`enhancement-pipeline/dist/or_advanced_roads_v2.db`, `PRAGMA integrity_check = ok`, 1:1 R*Tree parity across all 6 spatial tables)
- [x] Upgrade Android reader/matcher/enrichment (`AdvancedRoadDataModels.kt`, `AdvancedRoadDataReader.kt`, `AdvancedExitMatcher.kt`, `AdvancedLaneEnricher.kt`, `AdvancedRoadRouteEnricher.kt`), all `<= 440` lines
- [x] Verify backward compatibility with legacy v1 packs missing `polyline`/`attributes_json` columns on `highway_exits`
- [x] Pass all 16 automated scenarios (`AdvancedLanesAndExitsTest`) + real Oregon pack disabled-vs-enabled replay (`OregonRealPackReplayTest`) + regression batches 1–3
- [x] Build debug APK (`./gradlew :app:assembleDebug` -> `app/build/outputs/apk/debug/app-debug.apk`, 104 MB)
- [ ] Physical Motorola phone + wired/wireless Android Auto head-unit drive test (requires real hardware)
- [ ] Publish updated Oregon/WA/NorCal/SoCal packs via GitHub Actions (intentionally not triggered here)

## Oregon Pack Before vs After (Verified)

| Metric | Pre-Upgrade (`or_advanced_roads.db`, `2026.12.18.1750`) | Upgraded (`or_advanced_roads_v2.db`, `2026.12.18.1828`) |
| --- | ---: | ---: |
| File size (bytes) | 76,107,776 | 140,808,192 |
| SHA-256 | `3c0c014f99681ad8e47dedb5f6bd4ff99c1137180e8098bebd8e12fbb4364643` | `28c71417479f46de85b2208b08f2b60d6c8f0b9360d75d5b68eefed983baa91f` |
| `PRAGMA integrity_check` | ok | ok |
| `road_segments` (R*Tree parity) | 180,633 | 259,438 (259,438) |
| `traffic_signals` (R*Tree parity) | 2,362 | 2,362 (2,362) |
| `highway_exits` (R*Tree parity) | 2,937 | 3,957 (3,957) |
| `road_restrictions` (R*Tree parity) | 46 | 46 (46) |
| `osm_lane_ways` (R*Tree parity) | n/a | 56,723 (56,723) |
| `osm_exit_nodes` (R*Tree parity) | n/a | 859 (859) |
| `through_lanes > 0` | 0 | 22,159 |
| `usable_turn_lanes` | 0 | 9,197 |
| `verified_signed_exits` | 0 | 1,020 |
| `alphanumeric_exit_numbers` | 0 | 197 |
| `osm_lane_ways` with `turn:lanes*` | n/a | 9,750 |
| `osm_lane_ways` with `destination:lanes*` | n/a | 611 |
| `osm_lane_ways` with `restricted_lanes` | n/a | 327 |
| `osm_lane_ways` with `lanes:both_ways` | n/a | 2,189 |
| `osm_lane_ways` with `junction:ref` | n/a | 396 |
| `osm_lane_ways` with `oneway=-1` reversed | n/a | 4 |
| `odot_transgis_state_lanes` (L126) | 0 | 6,053 (4,310 directional `through_lanes`) |
| `odot_transgis_non_state_lanes` (L347) | 0 | 11,921 (`through_lanes = NULL` — never divided by 2) |
| `odot_transgis_left_turn_lanes` (L378) | 0 | 2,624 (dedicated turn bays) |
| `odot_transgis_right_turn_lanes` (L379) | 0 | 1,607 (dedicated turn bays) |
| `rejected_ambiguous_matches` | n/a | 32 |

Note: `overture_status = skipped` in this local build (`--skip-overture`); `osm_lanes_status = ok`, `hpms_status = ok`.

## Real Oregon Replay Results (`OregonRealPackReplayTest`, Pack Disabled vs Enabled)

Identical core route inputs replayed against unmodified Eugene/Springfield/Beltline/I-5 rows mirrored from `or_advanced_roads_v2.db` (32,149 segments, 898 signals, 203 exits, 2,462 `osm_lane_ways`, 72 `osm_exit_nodes`):

| Replay | Pack Disabled | Pack Enabled | First Display | Phone == Car EN Voice | FA Voice |
| --- | --- | --- | ---: | --- | --- |
| `eugene_high_st_right` | 0 lanes | 3 lanes `[[THROUGH], [THROUGH, RIGHT], [RIGHT]]`, primary `[1, 2]` | 348 m | `"Use the right two lanes."` | `"از دو خط سمت راست بروید."` |
| `eugene_e11th_emx_bus_lane` | 0 lanes | 3 lanes `[[LEFT, THROUGH], [THROUGH], [THROUGH]]`, EmX bus lane `2` restricted, primary `[0, 1]` | 348 m | `"Use any lane except the right lane."` | `"از هر خطی به جز خط سمت راست بروید."` |
| `springfield_main_st_left` | 0 lanes | 2 lanes `[[LEFT, THROUGH], [THROUGH]]`, primary `[0]` | 348 m | `"Use the left lane."` | `"از خط سمت چپ بروید."` |
| `beltline_or569_right` | 0 lanes | 4 lanes `[[], [], [], [SLIGHT_RIGHT]]`, primary `[3]` | 1,189 m | `"Use the right lane."` | `"از خط سمت راست بروید."` |
| `i5_exit_195a_beltline_east` | 0 lanes, no exit | 2 lanes `[[], [THROUGH, SLIGHT_RIGHT]]`, primary `[1]`, **Exit `195A`** (`src=OSM`) | 899 m | `"Use the right lane."` | `"از خط سمت راست بروید."` |
| `i5_exit_194a_springfield` | 0 lanes, no exit | 0 lanes (no invented arrows), **Exit `194A`** (`src=OSM`) | 754 m | `null` | `null` |

## Real Bugs Found & Fixed During Replay / Regression Testing
1. **`AdvancedLaneEnricher.kt`**: Road identifier check previously used `way.ref ?: way.name`, rejecting state highways with local street names (e.g., `OR 126 Business` / `Main Street`, `OR 569` / `Randy Papé Beltline`). Updated to accept a match against **either** `way.ref` or `way.name`.
2. **`AdvancedRoadRouteEnricher.kt`**: Destination disambiguation hint ignored `m.instructionEn` when Valhalla signpost was null, leaving shared exits (`195A` vs `195B`) unresolved; also updated `exitInfoSource` to `OSM`/`BOTH` after enrichment.
3. **`AdvancedRoadDataReader.kt`**: Added mtime-cached `PRAGMA table_info(highway_exits)` check so legacy v1 packs missing `polyline`/`attributes_json` columns continue to load exits without failing.
4. **`AdvancedLaneEnricher.kt`**: Switched `parseRestrictedLaneMask` to `OsmLaneTagParser.resolveRestrictedLaneFlags` (with F2 all-restricted plausibility guard) and `LaneInfo.level`.

## Automated Verification Summary (JVM / Robolectric — Not Physical Hardware)
- **Batch 1** (PASSED): `AdvancedLanesAndExitsTest` (16/16), `OregonRealPackReplayTest` (1/1), `AdvancedRoadDataMatcherTest` (4/4), `AdvancedRoadDataPackManagerTest` (3/3).
- **Batch 2** (PASSED): `LaneViewRedesignTest`, `CarViewMatchPhoneAndLaneTest`, `ArchitectureLineCountTest`, `StartupAndArchitectureSafetyTest`, `RoadWideningLaneTest`, `LaneVoiceGuidanceTest`, `PrecisionOsmAndLaneTest`.
- **Batch 3** (PASSED): `TopBannerLaneGuidanceTest`, `FullLaneDiagramOverlayTest`, `LanePositionDisplayTest`, `PrecisionWrongExitMigrationTest`, `PrecisionValidatorScenariosTest`, `OfflineColdStartAirplaneModeTest`, `ApproachSignalAndBlueLaneAcceptanceTest`, `DriveFix1Test`.
- **APK Build** (PASSED): `./gradlew :app:assembleDebug` -> `app/build/outputs/apk/debug/app-debug.apk` (104 MB).
- **Note on SQLite R*Tree in Tests**: Production Android uses `BundledSQLiteDriver` with native R*Tree support. Robolectric's host JVM SQLite omits `module: rtree`, so `OregonRealPackReplayTest` mirrors unmodified rows from the verified R*Tree-indexed `or_advanced_roads_v2.db` into a temp plain-table SQLite file for JVM replay.

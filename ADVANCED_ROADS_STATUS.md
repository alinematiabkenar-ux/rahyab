# RahYab Advanced Offline Road Data Packs — Status Report

- **Target App**: RahYab (`com.aistudio.rahyab.kqzmxv`, `versionCode 82`, `versionName 82.0`)
- **Format**: `rahyab_advanced_roads_v1` (SQLite + R*Tree virtual tables, `schema_version = 1`)
- **Isolated Storage**: `context.filesDir/enhancement_packs/<region>_advanced_roads.db`
- **Dedicated GitHub Release Tag**: `enhancements-latest` (`--latest=false`, isolated from `packs-latest`, `imagery-latest`, and `voices-extra`)

---

## 1. Completed Checklist

- [x] **Companion Python Pipeline (`/enhancement-pipeline/`)** — Stdlib HTTP/ArcGIS REST extractor, strict WGS84 validation, `FT`/`TF` direction & bearing normalization, atomic SQLite + R*Tree builder, multi-part release splitter (`> 1.9 GB`), and `enhancements_manifest.json` merger preserving untouched regions.
- [x] **Real Oregon Pilot Pack Built & Verified (`or_advanced_roads.db`)** — Ingested live official Oregon DOT (ODOT OTSDE), City of Eugene, and Lane County / LCOG REST services with per-dataset rejection counts and R*Tree query verification.
- [x] **Isolated GitHub Actions Workflow (`/.github/workflows/build-enhancement-packs.yml`)** — `workflow_dispatch` manual workflow building selected states (`or`, `wa`, `ca-north`, `ca-south`, or `all`) with optional Overture `duckdb` extraction and publishing strictly to `enhancements-latest`.
- [x] **Android Pack Manager & Spatial Matcher** — `AdvancedRoadDataPackManager` (offline-gated manifest checks via `ValidatedInternetGate`, resumable/split HTTP download + SHA-256 verification, delete, SAF `.db` local import), `AdvancedRoadDataReader` (`BundledSQLiteDriver`, `PRAGMA quick_check(1)`, R*Tree bounds queries), and `AdvancedRoadDataMatcher` (lateral `<= 18 m`, directionality, ramp/mainline separation, Z-level bridge filtering, road-ID matching, zero synthetic turn arrows, `25 m` signal deduplication).
- [x] **Navigation Enrichment & UI** — Wired conservative exit signpost & missing speed-limit enrichment into `ValhallaRoutingEngine`, runtime fallback speed lookup into `RahYabViewModelNavigationStep` & `RahYabNavigationHub`, verified corridor traffic signal merging into `RahYabViewModelRouting` & `HeadlessAutoNavigator` (feeding `RouteTrafficSignalMatcher` & `TurnFocusSessionTracker`), and the **Advanced Road Data / داده‌های پیشرفته جاده‌ها** section into `DownloadMapsScreen`.
- [x] **Automated Tests & APK Compilation** — Python pipeline unit suite, Kotlin R*Tree/matcher/pack-manager unit tests, architecture guardrails, regression suites, and Debug APK build verified.

---

## 2. Oregon Pilot Pack Verification (`or_advanced_roads.db`)

- **Artifact**: `enhancement-pipeline/dist/or_advanced_roads.db` (`or_coverage.json`)
- **File Size**: `30,371,840` bytes (~29.0 MB)
- **SHA-256**: `443aa2b204b8eaf2d9f5f795c91961ec6abeb8dd82d7b5a3090f883bee48473b`
- **Totals**:
  - `road_segments`: `69,232`
  - `traffic_signals`: `2,362` (all verified active)
  - `highway_exits`: `2,937` (ODOT ramp connections)
  - `road_restrictions`: `46` (Lane County bridge/road restrictions)

### Oregon Ingestion Breakdown (Live Official APIs)

| Dataset ID | Source Agency | Downloaded | Accepted | Rejected | Rejection Reasons |
|---|---|---:|---:|---:|---|
| `odot_posted_speed_limits` | Oregon DOT (ODOT OTSDE L4) | 2,532 | 2,532 | 0 | — |
| `odot_traffic_signals` | Oregon DOT (ODOT OTSDE L6) | 1,458 | 1,447 | 11 | `not_yet_built: 11` |
| `odot_signed_routes` | Oregon DOT (ODOT OTSDE L13) | 2,835 | 2,835 | 0 | — |
| `odot_highway_connections` | Oregon DOT (ODOT OTSDE L14) | 2,937 | 2,937 | 0 | — |
| `odot_state_highways` | Oregon DOT (ODOT OTSDE L15) | 21,376 | 21,376 | 0 | — |
| `eugene_traffic_signals` | City of Eugene | 339 | 339 | 0 | — |
| `eugene_ssl_speeds` | City of Eugene (`SSLSpeeds`) | 10,766 | 10,766 | 0 | — |
| `lcog_lane_county_signals` | Lane County / LCOG | 576 | 576 | 0 | — |
| `lcog_lane_county_roads` | Lane County / LCOG | 28,730 | 28,730 | 0 | — |
| `lane_county_road_restrictions` | Lane County | 46 | 46 | 0 | — |

*(Note: Local pilot run used `--skip-overture --skip-odot-fc` because `duckdb` is not installed in the offline build container; CI workflow `.github/workflows/build-enhancement-packs.yml` enables optional Overture GeoParquet extraction.)*

---

## 3. Authoritative Sources & Documented Limitations (OR / WA / CA-North / CA-South)

- **Oregon (`or`)**: ODOT OTSDE FeatureServer (`L4` Posted Speeds, `L6` Signals, `L12` Functional Class, `L13` Signed Routes, `L14` Highway Connections/Ramps, `L15` State Highways), City of Eugene (`EugTrafficSignals`, `SSLSpeeds`), Lane County/LCOG signals, road centerlines (with `Z_LEVEL` & lane counts), and bridge/road restrictions.
  - *Limitation*: ODOT L14 (`Highway Connections`) carries official ramp geometry, highway names/numbers, and milepoints, with `exit_number = NULL` (Valhalla OSM exit numbers remain authoritative when present).
- **Washington (`wa`)**: WSDOT `WSDOTPublicRoads` (`L1` State Route Increasing, `L2` State Route Decreasing, `L3` Ramp/Collector/Frontage, `L4` Other Public Roads), `WSDOTFunctionalClassData`, and `Vertical_Clearance` bridge clearances.
  - *Limitation*: WSDOT's *State Highway Log* is published as PDFs and the `DataLibrary` REST directory returns HTTP 403; replaced cleanly by the live WSDOT GIS ArcGIS REST endpoints listed above.
- **California (`ca-north`, `ca-south`)**: Caltrans GIS (`State_Highway_System_Intersection` filtered strictly to signalized intersections and ramp terminals, `National_Highway_System`, and `Truck_Network`) clipped per Northern/Southern California bounding box (`lat >= 35.8` vs `< 35.8`, matching `UsStatesCatalog.kt`).
  - *Limitation*: Caltrans *Numbered Exit Uniform System* publishes PDF documents with proposed/planned exit numbers only; intentionally NOT ingested so proposed exits are never shown as installed road signage.
- **Overture Maps Transportation (Optional Layer)**: `stac.overturemaps.org` (`sources_overture.py`) requires `duckdb >= 1.1.0`; handled safely with clean skip fallback when `duckdb` is unavailable.

---

## 4. Safety, Offline Reliability & Accuracy Guarantees

1. **Zero Online Dependency During Driving**: All lookups query local SQLite files via R*Tree bounding boxes on IO/Default threads. `ValidatedInternetGate` blocks manifest refreshes with 0 HTTP calls while offline and retries automatically when validated connectivity resumes.
2. **Backward Compatibility**: When no enhancement pack is installed, or if an `.db` file is corrupt, missing R*Tree tables, or mismatched `pack_format`, RahYab silently falls back to standard Valhalla/OSM/HPMS data with zero impact.
3. **Conservative Matching (`AdvancedRoadDataMatcher`)**: Enforces `<= 18 m` perpendicular distance to road polyline, directional bearing alignment (`<= 45 deg` for `FT`/`TF` one-way segments), ramp vs mainline isolation, bridge Z-level separation (`abs(deltaZ) >= 2` rejected), road-identifier compatibility, ambiguity rejection on close ties, and **never synthesizes turn-lane arrows from `throughLanes` alone**.

---

## 5. How to Trigger GitHub Actions Builds Manually

1. Open your GitHub repository → **Actions** → **Build RahYab Enhancement Packs**.
2. Click **Run workflow**:
   - **states**: `or`, `wa`, `ca-north`, `ca-south`, comma-separated (e.g. `or,wa`), or `all`.
   - **pack_type**: `advanced_roads` (default).
   - **build_version**: Optional custom tag (leave blank for automatic UTC date version `YYYY.MM.DD.HHMM`).
   - **publish**: `true` (default) to create/update tag `enhancements-latest` with merged `enhancements_manifest.json` (`--latest=false`, preserving all existing states), or `false` to build and inspect workflow artifacts without publishing.
3. Once published to `enhancements-latest`, tap **Refresh** inside RahYab → **Download Maps → Advanced Road Data** (or import a local `.db` directly via the **Import .db** button).

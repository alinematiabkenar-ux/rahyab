# RahYab Advanced Offline Road Data Packs — Status Report

- **Target App**: RahYab (`com.aistudio.rahyab.kqzmxv`, `versionCode 82`, `versionName 82.0`)
- **Format**: `rahyab_advanced_roads_v1` (SQLite + R*Tree virtual tables, `schema_version = 1`)
- **Isolated Storage**: `context.filesDir/enhancement_packs/<region>_advanced_roads.db`
- **Dedicated GitHub Release Tag**: `enhancements-latest` (`--latest=false`, isolated from `packs-latest`, `imagery-latest`, and `voices-extra`)

---

## 1. Completed Checklist

- [x] **Companion Python Pipeline (`/enhancement-pipeline/`)** — Stdlib HTTP/ArcGIS REST extractor, strict WGS84 validation, `FT`/`TF` direction & bearing normalization, atomic SQLite + R*Tree builder, multi-part release splitter (`> 1.9 GB`), and `enhancements_manifest.json` merger preserving untouched regions.
- [x] **Overture Maps S3 GeoParquet Fix (DuckDB 2.x & 1.x Compatible)**:
  - Replaced invalid generic HTTPS Azure wildcard URL with official anonymous AWS S3 glob: `s3://overturemaps-us-west-2/release/{release}/theme=transportation/type=segment/*.parquet`.
  - Initializes DuckDB with `INSTALL/LOAD spatial`, `INSTALL/LOAD httpfs`, `SET s3_region='us-west-2'`, and `SET s3_url_style='vhost'` (no AWS credentials or `allow_asterisks_in_http_paths`).
  - Reads the canonical release ID strictly from top-level `"latest"` in `https://stac.overturemaps.org/catalog.json` (never link titles), validates `^\d{4}-\d{2}-\d{2}\.\d+$`, and verifies parquet presence via anonymous S3 `ListObjectsV2` before querying.
  - Inspects live Parquet schema via `DESCRIBE` to support both native `GEOMETRY('OGC:CRS84')` (DuckDB 2.x) and `BLOB` WKB (DuckDB 1.x), streams rows in bounded `fetchmany(2000)` batches, and extracts `route_ref`, exact `is_link`/`is_bridge`/`is_tunnel` flags, unconditional `FT`/`TF` one-way rules, `surface`, `z_level_start`/`z_level_end`, and strictly unambiguous posted `speed_limit_mph` without fabricating attributes.
  - Isolates optional Overture ingestion in an SQLite `SAVEPOINT overture_optional` so any failure rolls back partial Overture rows, records `overture_status: "unavailable"` and exact `overture_error` in `meta` and the coverage JSON report, and still produces a valid official-only pack.
- [x] **Real Oregon Pilot Pack Built & Verified (`or_advanced_roads.db`)** — Verified with **live Overture `2026-12-16.0` + ODOT + City of Eugene + Lane County/LCOG** AND separately verified under **simulated Overture failure** (official-only fallback).
- [x] **Isolated GitHub Actions Workflow (`/.github/workflows/build-enhancement-packs.yml`)** — `workflow_dispatch` manual workflow with `states` (`all` explicitly expands to `or,wa,ca-north,ca-south`), `pack_type`, `build_version`, `publish`, and boolean `include_overture` (default `true`, passes `--skip-overture` when `false`). Publishes strictly to `enhancements-latest` (`--latest=false`).
- [x] **Android Pack Manager & Spatial Matcher** — `AdvancedRoadDataPackManager` (offline-gated manifest checks via `ValidatedInternetGate`, resumable/split HTTP download + SHA-256 verification, delete, SAF `.db` local import), `AdvancedRoadDataReader` (`BundledSQLiteDriver`, `PRAGMA quick_check(1)`, R*Tree bounds queries), and `AdvancedRoadDataMatcher` (lateral `<= 18 m`, directionality, ramp/mainline separation, Z-level bridge filtering, road-ID matching, zero synthetic turn arrows, `25 m` signal deduplication).
- [x] **Navigation Enrichment & UI** — Wired conservative exit signpost & missing speed-limit enrichment into `ValhallaRoutingEngine`, runtime fallback speed lookup into `RahYabViewModelNavigationStep` & `RahYabNavigationHub`, verified corridor traffic signal merging into `RahYabViewModelRouting` & `HeadlessAutoNavigator`, and the **Advanced Road Data / داده‌های پیشرفته جاده‌ها** section into `DownloadMapsScreen`.
- [x] **Automated Tests & Build Verification** — All 9 enhancement pipeline unit tests, live DuckDB S3 query & full Oregon build, simulated Overture failure build, Android unit/architecture tests, and Debug APK build passed.

---

## 2. Oregon Pack Verification (`or_advanced_roads.db`)

### A. Real Oregon Pack — Official Sources + Live Overture `2026-12-16.0` (S3 Anonymous)

- **Artifact**: `enhancement-pipeline/dist/or_advanced_roads.db` (`enhancement-pipeline/dist/or_coverage.json`)
- **File Size**: `76,107,776` bytes (~72.6 MB)
- **SHA-256**: `3c0c014f99681ad8e47dedb5f6bd4ff99c1137180e8098bebd8e12fbb4364643`
- **`overture_status`**: `"ok"` (`overture_error`: `null`)
- **SQLite Integrity & R*Tree Match**: `PRAGMA integrity_check = ok`
  - `road_segments`: `180,633` (`road_segments_rtree = 180,633`)
  - `traffic_signals`: `2,362` (`traffic_signals_rtree = 2,362`)
  - `highway_exits`: `2,937` (`highway_exits_rtree = 2,937`)
  - `road_restrictions`: `46` (`road_restrictions_rtree = 46`)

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
| `overture_transportation_segments` | Overture Maps Foundation (`2026-12-16.0`) | 111,401 | 111,401 | 0 | — |

Overture `2026-12-16.0` Oregon segment breakdown (`functional_class`):

| Class | Total | With Unambiguous Speed Limit | With One-Way (`FT`/`TF`) | With Route Ref | Ramps (`is_link`) |
|---|---:|---:|---:|---:|---:|
| `tertiary` | 54,487 | 18,916 | 4,795 | 449 | 472 |
| `secondary` | 27,963 | 15,120 | 5,370 | 3,577 | 500 |
| `primary` | 16,318 | 10,935 | 5,529 | 9,055 | 820 |
| `trunk` | 8,105 | 5,810 | 3,008 | 6,742 | 938 |
| `motorway` | 4,528 | 2,039 | 4,466 | 1,994 | 2,737 |

*(Tested live with DuckDB `2.0.1` against `s3://overturemaps-us-west-2/release/2026-12-16.0/theme=transportation/type=segment/*.parquet`; verified schema column `geometry => GEOMETRY('OGC:CRS84')`.)*

### B. Simulated Overture Failure Verification (Official-Only Fallback)

- **`overture_status`**: `"unavailable"`
- **`overture_error`**: `"RuntimeError: Simulated Overture S3 network failure"`
- **File Size**: `30,371,840` bytes (~29.0 MB)
- **SHA-256**: `3e270bdfd6bd129349e0df98e0eea83340c81439d2da7192bd58c6f8e450a5b2`
- **Verified Counts** (`PRAGMA integrity_check = ok`, R*Tree matched 1:1):
  - `road_segments`: `69,232`
  - `traffic_signals`: `2,362`
  - `highway_exits`: `2,937`
  - `road_restrictions`: `46`

---

## 3. Authoritative Sources & Documented Limitations (OR / WA / CA-North / CA-South)

- **Oregon (`or`)**: ODOT OTSDE FeatureServer (`L4`, `L6`, `L12`, `L13`, `L14`, `L15`), City of Eugene (`EugTrafficSignals`, `SSLSpeeds`), Lane County/LCOG signals, road centerlines, and bridge/road restrictions. ODOT L14 provides official ramp geometry/names/milepoints with `exit_number = NULL`.
- **Washington (`wa`)**: WSDOT `WSDOTPublicRoads` (`L1`–`L4`), `WSDOTFunctionalClassData`, and `Vertical_Clearance` bridge clearances. (WSDOT PDF State Highway Log / HTTP 403 `DataLibrary` directory excluded.)
- **California (`ca-north`, `ca-south`)**: Caltrans GIS (`State_Highway_System_Intersection` signalized intersections & ramp terminals, `National_Highway_System`, `Truck_Network`). (Caltrans PDF proposed exit numbers excluded.)
- **Overture Maps Transportation (Optional Layer)**: Live STAC discovery (`https://stac.overturemaps.org/catalog.json` → `"latest"` field) + anonymous AWS S3 GeoParquet via DuckDB (`us-west-2`). Non-fatal on any error or when `include_overture = false`.

---

## 4. How to Trigger GitHub Actions Builds Manually

1. Open your GitHub repository → **Actions** → **Build RahYab Enhancement Packs**.
2. Click **Run workflow**:
   - **states**: `all` (expands to `or,wa,ca-north,ca-south`), a single state (`or`), or comma-separated regions (e.g. `or,wa`).
   - **pack_type**: `advanced_roads` (default).
   - **build_version**: Optional custom tag (leave blank for automatic UTC `YYYY.MM.DD.HHMM`).
   - **include_overture**: `true` (default) to include the optional Overture Maps S3 GeoParquet layer (non-fatal on error), or `false` to build using official government sources only (`--skip-overture`).
   - **publish**: `true` to publish/merge to `enhancements-latest` (`--latest=false`, preserving all other states), or `false` to inspect workflow artifacts only.
3. Once published to `enhancements-latest`, tap **Refresh** inside RahYab → **Download Maps → Advanced Road Data** (or import a local `.db` directly via **Import .db**).

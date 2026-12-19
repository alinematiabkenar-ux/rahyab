# RahYab — TASK 03 Road Coverage Status (`ROAD_COVERAGE_STATUS.md`)

**Date:** 2026-12-18  
**Workspace:** No Git available (`NO_GIT`); no pull, push, release, or workflow run performed.  
**Preserved identity:** `versionCode = 85`, `versionName = "85.0"`, `applicationId = "com.aistudio.rahyab.kqzmxv"`, `namespace = "com.example"`.  
**Published Oregon pack:** Untouched and readable (`enhancement-pipeline/dist/published/or_advanced_roads.db`, `187,129,856` bytes, SHA-256 `12f75f537ca59d886f27cf1846cc47be3340d208909bd788f1fdde135e89a79a`).

> **Deployment requirement:** **Both a new APK and a pack rebuild are needed** — the new APK eliminates dense-lookup truncation and cross-pack ID collisions even on existing v1 packs, while rebuilt packs remove the old 25,000-row FHWA HPMS cap and add the partial `idx_road_segments_speed` index (still `schema_version = "1"`).

---

## Checklist

- [x] **Part A — Python FHWA HPMS ingestion (`enhancement-pipeline/`):**
  - [x] Probed live Socrata API (`https://data.transportation.gov/resource/42um-tgh5.json` & `/api/views/42um-tgh5.json`).
  - [x] Pinned revision (`rowsUpdatedAt`, `viewLastModified`, `Last-Modified` / `X-SODA2-Truth-Last-Modified`, and `SELECT count(*), count(distinct shapeid)`) before and after extraction; raises `HpmsRevisionDriftError` on drift.
  - [x] Replaced offset paging and silent `max_records=25000` cap with numeric `shapeid` keyset cursor pagination (`$order=shapeid ASC`, `shapeid > last_shapeid`) and `max_records: int | None = None` default (complete extraction).
  - [x] Added bounded exponential-backoff retries (`HpmsFetchError` on exhaustion), repeated-page & duplicate-ID detection (`HpmsPaginationError` / `HpmsReconciliationError`), and count reconciliation against pinned total.
  - [x] Added atomic SHA-256-verified JSONL snapshot caching (keyed by state FIPS + revision + filter); corrupt/inconsistent caches are ignored and replaced only after reconciled full runs.
  - [x] Explicit `--hpms-max-records` developer sample limits mark `is_partial = True`, `publish_eligible = False`, and `hpms_status = "partial_sample"`; optional `SAVEPOINT hpms_optional` rollback preserved.
  - [x] Replaced midpoint-only bbox filtering with exact Liang-Barsky segment-vs-rectangle intersection (`geo_utils.polyline_intersects_bbox`) so roads crossing the CA north/south split never vanish.
  - [x] Stable per-feature/per-part IDs (`f"{shapeid}:p{part_idx}"`), independent of page size or offset.
  - [x] Verified and preserved FHWA field semantics verbatim in `attributes_json`; never converts two-way `through_lanes` or coded `turn_lanes_l`/`turn_lanes_r` (values `1..6`) into directional lane counts, turn arrows, preferred lanes, or vehicle positions; rejects contradictory `dir_through_lanes > through_lanes` and `counter_peak_lanes > through_lanes`.
  - [x] Added v1-compatible partial index `idx_road_segments_speed` in `schema.py` and exact base-to-R*Tree ID parity check in `validate_advanced_roads_db`.
- [x] **Part B — Android dense offline lookups (`app/src/main/java/`):**
  - [x] Added optional `sourceRecordId` and `packRegionId` fields (plus `stableIdentityKey()`) to `AdvancedRoadDataModels.kt` without breaking callers.
  - [x] Extracted `AdvancedRoadPagedQueries.kt` (335 lines) and `AdvancedRoadKeysetRunner.kt` (176 lines), shrinking `AdvancedRoadDataReader.kt` from 441 to 311 lines (all files well below the 450-line limit).
  - [x] Switched `AdvancedRoadCorridorEnricher.fillMissingSpeedLimits` to bounded `0.015°` local corridor tiles using indexed `s.speed_limit_mph IS NOT NULL AND s.speed_limit_mph > 0` keyset-paged SQL with cancellation checks (never loads whole states or filters after `LIMIT 2500`).
  - [x] Converted `queryRoadSegmentsInBounds`, `queryTrafficSignalsInBounds`, `queryExitsInBounds`, `queryOsmLaneWaysInBounds`, `queryOsmExitNodesInBounds`, and `queryRestrictionsInBounds` to deterministic keyset pagination with automatic recursive quad-split fallback if a single tile saturates.
  - [x] Eliminated cross-pack row-ID collisions using `packRegionId` in dedup keys and deterministic 64-bit FNV-1a hashed `RoadHazardPoint.id` values (`stableSignalHazardId`), while keeping pack-local row `id` in pagination dedup keys so multipart v1 records (e.g., `lcog_lane_county_roads` `'20001205'` with 4 parts) are 100% preserved.
  - [x] Kept parallel-road, bridge (`z_level`), ramp (`is_ramp`), one-way bearing, and unknown-stays-null guards intact.
- [x] **Tests & Candidate Pack Verification:**
  - [x] Python offline tests (`enhancement-pipeline/test_enhancement_pipeline.py` + `enhancement-pipeline/test_hpms_task03.py`): **20/20 passed** (`5.139s`).
  - [x] Live unpublished Oregon candidate built (`enhancement-pipeline/dist/candidates/or_advanced_roads_task03_candidate.db`) and validated.
  - [x] Android unit tests Batch 1 (published Oregon DB): **28/28 passed, 0 failed, 0 skipped**.
  - [x] Android unit tests Batch 2 (unpublished Oregon candidate DB): **6/6 passed, 0 failed, 0 skipped**.
  - [x] Debug APK assembled cleanly.
- [ ] **Hardware / field checks (pending physical device):**
  - [ ] Measure on-device query latency and memory on portrait Motorola phone + landscape Android Auto display using `BundledSQLiteDriver` (with real R*Tree module) and phone screen off.
  - [ ] Full-state live WA (`64,396` HPMS rows) and CA (`290,621` HPMS rows) candidate builds before publishing packs for those regions.

---

## Live FHWA HPMS API Audit (`2026-12-18`)

Endpoint: `https://data.transportation.gov/resource/42um-tgh5.json`  
Metadata: `rowsUpdatedAt=1762967831`, `viewLastModified=1795005626`, `Last-Modified: Wed, 12 Nov 2025 18:19:00 GMT`  
Filter: `stateid IN (...) AND f_system IN ('1','2','3') AND (through_lanes IS NOT NULL OR dir_through_lanes IS NOT NULL)`

| State (FIPS) | Total rows | Non-null `shapeid` | Distinct `shapeid` | `through_lanes` | `dir_through_lanes` | `counter_peak_lanes` | `speed_limit` | `managed_lanes` |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| OR (`41`) | 63,533 | 63,533 | 63,533 | 63,533 | **0** | 24,568 | 63,236 | 0 |
| WA (`53`) | 64,396 | 64,396 | 64,396 | 64,396 | **0** | 29,864 | 61,367 | 2,565 |
| CA (`06`) | 290,621 | 290,621 | 290,621 | 290,621 | **0** | 34,591 | 33,995 | 32,861 |

Key schema observations:
- `shapeid` is numeric, 100% non-null, and 100% unique across all three states; numeric keyset paging (`shapeid > last_shapeid ORDER BY shapeid ASC`) returned sequential pages in `~0.40s`.
- Socrata `:id` ordering is **not** lexicographical on the returned `row-...` string (internal hash order), so `shapeid` was chosen as the safe keyset cursor.
- Oregon `year_record` is `2024` for all 63,533 rows; `speed_limit` range is `10..70` mph (`0` rows > 85 mph); `facility_type` counts: `1` (1,868 one-way), `2` (59,029 two-way), `4` (2,597 ramp), `5` (13 non-mainline), `6` (26 non-inventory).
- `route_id='00100I00'` (I-5) is shared by `4,386` distinct OR segments; `turn_lanes_l` holds FHWA coded flags (`1..6`, 25,511 populated), never lane-arrow strings.
- `dir_through_lanes` is `0` in all three states; therefore two-way `through_lanes` values are stored as `lane_count_scope="total_hpms"` and never promoted into `through_lanes` (directional) or turn arrows.

---

## Unpublished Oregon Candidate DB Comparison

Candidate path: `enhancement-pipeline/dist/candidates/or_advanced_roads_task03_candidate.db`  
Candidate SHA-256: `e58f122d107513cfbbdc8ef39964bf48bf0a0e8b177f0965cd0e08642482fbd8`  
Report JSON: `enhancement-pipeline/dist/candidates/or_task03_candidate_report.json`

| Metric | Published OR DB (old) | Candidate OR DB (TASK 03) |
|---|---:|---:|
| DB file size (bytes) | 187,129,856 | 236,347,392 |
| `fhwa_hpms_lanes` rows | 25,000 (silently capped) | **63,533** (100% reconciled, 13 pages) |
| Total `road_segments` | 370,839 | **409,372** (+38,533) |
| Eugene dense bbox speed-bearing segments | 12,542 (old `LIMIT 2500` returned 2,098) | **13,190** (all returned via paging) |
| Speed-bearing total segments | — | 150,060 |
| `traffic_signals` | 2,362 | 2,362 |
| `highway_exits` | 3,957 | 3,957 |
| `usable_turn_lane_segments` | — | 9,197 |
| `osm_lane_ways_with_turn_lanes` | — | 9,750 |
| `osm_exit_nodes_with_ref` | — | 628 |
| Live HPMS ingest elapsed / peak RSS | — | **35.13s / 64.8 MB** |
| Eugene bbox count query time (host SQLite) | 36.16 ms | 38.34 ms |
| Duplicate source rows / rejections | N/A | 0 / 0 (`reconciled=true`, `publish_eligible=true`) |

Note on real-data discovery during testing: the published Oregon DB contains 12 `lcog_lane_county_roads` `(dataset_id, source_record_id)` groups with 19 extra multipart rows (e.g., `'20001205'` has 4 parts). Adding pack-local `id` to the pagination dedup key (`"$packRegionId|$datasetId|$sourceRecordId|$id"`) preserves all 12,542 rows in the published DB and all 13,190 rows in the candidate DB while still preventing cross-pack ID collisions.

---

## Verification Commands & Results

1. **Python offline tests:**
   ```bash
   python3 -m unittest enhancement-pipeline/test_enhancement_pipeline.py enhancement-pipeline/test_hpms_task03.py -v
   ```
   Result: **20/20 passed (`5.139s`)**.

2. **Android compile:**
   ```bash
   ./gradlew :app:compileDebugKotlin --console=plain
   ```
   Result: **BUILD SUCCESSFUL**.

3. **Android Batch 1 (published Oregon DB, required real-pack mode):**
   ```bash
   ./gradlew :app:testDebugUnitTest --tests "com.example.DenseOfflineLookupTask03Test" --tests "com.example.ArchitectureLineCountTest" --tests "com.example.ExitFallbackSafetyTest" --tests "com.example.data.packs.AdvancedRoadDataMatcherTest" --tests "com.example.GuidanceReplayTraceTest" --tests "com.example.GuidanceTraceStoreTest" --tests "com.example.CarLandscapeOcclusionAndOfflineTest" -Drahyab.oregonPackPath=/app/applet/enhancement-pipeline/dist/published/or_advanced_roads.db -Drahyab.requireRealPack=true --console=plain
   ```
   XML counts: `ArchitectureLineCountTest` 1/0/0, `CarLandscapeOcclusionAndOfflineTest` 3/0/0, `DenseOfflineLookupTask03Test` 5/0/0 (returned all **12,542** Eugene speed segments), `ExitFallbackSafetyTest` 7/0/0, `GuidanceReplayTraceTest` 4/0/0, `GuidanceTraceStoreTest` 4/0/0, `AdvancedRoadDataMatcherTest` 4/0/0 (**28/28 passed**).

4. **Android Batch 2 (unpublished Oregon candidate DB, required real-pack mode):**
   ```bash
   ./gradlew :app:testDebugUnitTest --tests "com.example.DenseOfflineLookupTask03Test" --tests "com.example.OregonRealPackReplayTest" -Drahyab.oregonPackPath=/app/applet/enhancement-pipeline/dist/candidates/or_advanced_roads_task03_candidate.db -Drahyab.requireRealPack=true --console=plain
   ```
   XML counts: `DenseOfflineLookupTask03Test` 5/0/0 (returned all **13,190** Eugene speed segments), `OregonRealPackReplayTest` 1/0/0 (**6/6 passed**).

5. **Debug APK build:**
   ```bash
   ./gradlew :app:assembleDebug --console=plain
   ```
   Output: `app/build/outputs/apk/debug/app-debug.apk`  
   Size: `108,713,405` bytes  
   SHA-256: `8acbcdb3b69e78bd2319f9f578fcf1d9af7f97c86bc09c956f7681f0938713b1`

---

## Architecture Line Counts (Modified/Added Production Files)

- `AdvancedRoadDataMatcher.kt`: 268 lines
- `AdvancedRoadDataModels.kt`: 392 lines
- `AdvancedRoadDataPackManager.kt`: 401 lines
- `AdvancedRoadDataReader.kt`: 311 lines
- `AdvancedRoadKeysetRunner.kt`: 176 lines
- `AdvancedRoadPagedQueries.kt`: 335 lines
- `AdvancedRoadCorridorEnricher.kt`: 185 lines
- `AdvancedRoadRouteEnricher.kt`: 369 lines

All files pass `ArchitectureLineCountTest` (limit 450 lines).

---

## Blockers & Notes

- **No Git in workspace:** Could not pull/push or compare against GitHub `28c6f94` directly.
- **Robolectric SQLite note:** Host JVM tests mirror `*_rtree` virtual tables into regular indexed tables because Robolectric's stock SQLite lacks the `rtree` module; on-device Android uses `BundledSQLiteDriver` with native R*Tree support.
- **Next step before WA/CA rollout:** Run candidate builds for `wa`, `ca-north`, and `ca-south` with the updated `sources_hpms_lanes.py` and verify field replays on physical hardware.

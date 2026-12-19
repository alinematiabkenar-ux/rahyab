# Oregon Outdoor & Forest Pilot Status (`OUTDOOR_OR_STATUS.md`)

**Status:** Complete (non-publishing pilot; hardware display/field checks pending)  
**Workspace snapshot:** Android `versionCode = 86`, `versionName = "86.0"` (updated externally; preserved), `applicationId = "com.aistudio.rahyab.kqzmxv"`, `namespace = "com.example"`. Git CLI unavailable (`NO_GIT`); no pull, push, release, or workflow was run.  
**Scope:** Strictly bounded **Oregon sample zones only — NOT statewide coverage.** Advisory-only overlay; never wired into `ValhallaRoutingEngine` or `VoiceGuidanceManager`.

---

## 1. Confirmed Official Sources (Included)

| Source ID | Agency | Layer / Endpoint | License & Attribution | Features Accepted |
| :--- | :--- | :--- | :--- | ---: |
| `usfs_mvum_roads` | USFS | `EDW_MVUM_02/MapServer/1` (Motor Vehicle Use Map: Roads) | U.S. Gov Public Domain (36 CFR 212.56) | 2,151 |
| `usfs_mvum_trails` | USFS | `EDW_MVUM_02/MapServer/2` (Motor Vehicle Use Map: Trails) | U.S. Gov Public Domain (36 CFR 212.56) | 71 |
| `usfs_nfs_trails` | USFS | `EDW_TrailNFSPublish_01/MapServer/0` (Trans_Trail_NFS_Publish) | U.S. Gov Public Domain | 253 |
| `usfs_rec_sites` | USFS | `EDW_RecreationOpportunities_01/MapServer/0` (Recreation Sites & Trailheads) | U.S. Gov Public Domain | 152 |
| `usfs_admin_boundaries` | USFS | `EDW_ForestSystemBoundaries_01/MapServer/1` (Admin Forest Boundaries) | U.S. Gov Public Domain | 2 |
| `blm_gtlf_l0` | BLM | `BLM_Natl_GTLF_Public_Display/MapServer/0` (Roads Public Motorized) | U.S. Gov Public Domain | 78 |
| `blm_gtlf_l1` | BLM | `BLM_Natl_GTLF_Public_Display/MapServer/1` (Roads Limited Motorized) | U.S. Gov Public Domain | 886 |
| `blm_gtlf_l2` | BLM | `BLM_Natl_GTLF_Public_Display/MapServer/2` (Trails Public Motorized) | U.S. Gov Public Domain | 170 |
| `blm_gtlf_l3` | BLM | `BLM_Natl_GTLF_Public_Display/MapServer/3` (Trails Limited Motorized) | U.S. Gov Public Domain | 322 |
| `blm_gtlf_l4` | BLM | `BLM_Natl_GTLF_Public_Display/MapServer/4` (Trails Non-Motorized) | U.S. Gov Public Domain | 63 |
| `blm_gtlf_l5` | BLM | `BLM_Natl_GTLF_Public_Display/MapServer/5` (Trails Non-Mechanized) | U.S. Gov Public Domain | 286 |

### Excluded Sources (Documented in `sources` table)
- `blm_sma_cached_excluded`: Returned empty layers list and no Query capability (display cache only).
- `blm_or_regional_excluded`: Regional `gis.blm.gov/or/rest/services/` endpoints returned HTTP 404; replaced with national GTLF filtered to `ADMIN_ST='OR'`.
- `usgs_tnm_transportation_excluded`: Derived roads lack MVUM motor-use designation and seasonal authority; excluded from access classification.

---

## 2. Bounded Sample Zones & Real Build Output

| Zone ID | Label | BBox (`minLon, minLat, maxLon, maxLat`) |
| :--- | :--- | :--- |
| `willamette_nf_east_eugene` | Willamette National Forest Sample (East of Eugene) | `-122.70, 43.65, -122.05, 44.25` |
| `blm_bend_central_or` | BLM Central Oregon Sample (Bend Area) | `-121.55, 43.85, -120.75, 44.45` |
| `blm_lakeview_or` | BLM Lakeview Sample (South-Central Oregon) | `-121.25, 43.00, -120.55, 43.55` |

- **Artifact:** `enhancement-pipeline/dist/outdoor_candidates/or_outdoor_pilot.db` (**unpublished dry-run candidate**)
- **Build version:** `2026.12.19.1538` (`built_at_utc = 2026-12-19T15:38:13Z`, `expires_at_utc = 2027-06-17T15:38:13Z`, 180-day expiry)
- **File size:** `11,624,448` bytes (~11.1 MiB)
- **SHA-256:** `f0918bfd1225d5fe1be8da13c396e26a886c383caad9c107749192cc61eea316`
- **Total features:** `4,434` (`4,434` R*Tree rows, `0` rejected, `103` flagged ambiguous)
- **Access status breakdown:**
  - `motor_designated_yearlong`: `2,317`
  - `motor_designated_seasonal`: `1,248`
  - `limited_motorized`: `190`
  - `non_motorized`: `234`
  - `non_mechanized`: `286`
  - `temporary_closure_notice`: `54`
  - `unknown_access`: `105` (103 ambiguous + 2 USFS admin boundaries)

---

## 3. Architecture & Safety Guarantees

- **Format choice:** Indexed SQLite + R*Tree (`rahyab_outdoor_pilot_v1`) rendered into MapLibre `GeoJsonSource` layers (`OutdoorOverlayLayerHelper`) — avoids requiring unavailable `tippecanoe`/`pmtiles` binaries while preserving exact source geometry, IDs, dates, restrictions, and offline attribution.
- **Layer order & clutter:** Inserted strictly below `LAYER_ROUTE_0..3`, `LAYER_PRIMARY_ROUTE_CASING`, `LAYER_PRIMARY_ROUTE`, and `LAYER_GPS_PUCK`. Automatically hidden when toggle is OFF (default), pack missing, or active guidance is running.
- **Storage safety:** Stored in isolated `filesDir/outdoor_packs/`; reuses `SafePackImportHelper.cleanupAndRecoverOnStartup` and `atomicReplaceValidatedTemp` with `.bak` rollback. Never touches core map, routing, road enhancement, imagery, or voice packs.
- **Localization:** Full English and Persian (`AppStrings`, `EnglishStrings`, `PersianStrings`) strings, explicit sample-area warning, offline snapshot disclaimer, and expiry badge.
- **Access invariants:** Ownership boundary never grants motor access; missing/unrecognized vehicle class always returns `UNKNOWN_ACCESS`; points outside the 3 sample zones return `OutsideSampleArea`; raw HTML stripped from recreation site restrictions.

---

## 4. Verification Results

- **Python (`enhancement-pipeline/test_outdoor_pilot.py`, `test_enhancement_pipeline.py`, `test_hpms_task03.py`):** `28/28` OK (`3.496s`, prior step in this task).
- **Android Compile:** `./gradlew :app:compileDebugKotlin --no-daemon` -> **BUILD SUCCESSFUL** (`22s`).
- **Android Unit Tests (JVM/Robolectric XML verified):**
  - `com.example.OutdoorPilotTask05Test`: `tests=4, skip=0, fail=0, err=0` (real rebuilt `or_outdoor_pilot.db` mirrored R*Tree + synthetic fixture + corrupt rollback + `.bak` recovery + delete + bilingual strings + visibility gates)
  - `com.example.ArchitectureLineCountTest`: `tests=1, skip=0, fail=0, err=0`
  - `com.example.ExitFallbackSafetyTest`: `tests=7, skip=0, fail=0, err=0`
  - `com.example.CarLandscapeOcclusionAndOfflineTest`: `tests=3, skip=0, fail=0, err=0`
  - `com.example.DenseOfflineLookupTask03Test`: `tests=5, skip=1, fail=0, err=0` (1 skipped: unpublished TASK 03 candidate DB not present in current snapshot)
  - `com.example.GuidanceReplayTraceTest`: `tests=4, skip=1, fail=0, err=0` (1 skipped: external Oregon real pack env var not set)
  - `com.example.OregonRealPackReplayTest`: `tests=1, skip=1, fail=0, err=0` (1 skipped: external Oregon real pack env var not set)
  - Note: Test `managerHandlesImportCorruptRollbackRecoveryAndDeleteCleanly` initially failed because Robolectric's `StatFs.availableBytes` returns `0`; fixed by adding an injectable `availableBytesProvider` (defaulting to real `StatFs`) to `OutdoorPackManager`.

---

## 5. Reproducible Commands & Deployment Notes

- **Dry-run build:** `python3 enhancement-pipeline/build_outdoor_pilot_or.py --dry-run`
- **Python tests:** `python3 -m unittest enhancement-pipeline/test_outdoor_pilot.py enhancement-pipeline/test_enhancement_pipeline.py enhancement-pipeline/test_hpms_task03.py -v`
- **Android install flow:** Maps → **Outdoor & Forest (Pilot)** → **Import .db** → select `or_outdoor_pilot.db` → toggle **Show outdoor overlay on map** (OFF by default).
- **Deployment requirement:** **Both a new APK and manual import of `or_outdoor_pilot.db` are needed** to see the outdoor pilot overlay. Existing core maps, road packs, imagery, and voice packs are unaffected.

## 6. Pending Hardware Checks & Known Gaps
- [ ] Phone airplane-mode visual check of outdoor overlay colors/dashed lines over Willamette NF, Bend, and Lakeview sample areas (day and night).
- [ ] Motorola portrait + Android Auto landscape check confirming overlay stays hidden during active guidance and never obscures route, puck, lane arrows, or labels.
- [ ] No live remote download URL exists yet because pilot remains unpublished.
- [ ] Interactive map tap inspection sheet for individual outdoor features (beyond the Sources & Attribution dialog) is a follow-up enhancement.

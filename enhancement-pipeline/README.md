# RahYab Enhancement Data Pipeline (`enhancement-pipeline`)

Builds independently downloadable **Advanced Road Data Packs** (`<region>_advanced_roads.db`) for Oregon (`or`), Washington (`wa`), Northern California (`ca-north`), and Southern California (`ca-south`).

## Architecture
- **100% isolated** from the core map pipeline (`data-pipeline/`) and releases (`packs-latest`, `imagery-latest`, `voices-extra`).
- Publishes exclusively to release tag `enhancements-latest` (`--latest=false`, never `latest`) with `enhancements_manifest.json`.
- Zero synthetic/fabricated rows: every row carries `dataset_id`, `source_record_id`, `source_pub_date`, and `confidence`, and every dataset row in `datasets` records `records_downloaded`, `records_accepted`, `records_rejected`, and `rejection_reasons_json`.

## Schema (`rahyab_advanced_roads_v1`)
- `meta`: `schema_version`, `pack_format`, `region_id`, `state_abbr`, `build_version`, `built_at_utc`, `bbox`
- `datasets`: provenance, license, attribution, downloaded/accepted/rejected audit counts
- `road_segments` + `road_segments_rtree` (`USING rtree(id, min_lon, max_lon, min_lat, max_lat)`): official speed limits, one-way/travel direction, bearing, Z-levels, functional class, ramp flags, AADT
- `traffic_signals` + `traffic_signals_rtree`: verified active signalized intersections (excludes `Not_Yet_Built` / offline signals)
- `highway_exits` + `highway_exits_rtree`: official ramp/connection geometry (does NOT fabricate unverified exit numbers)
- `road_restrictions` + `road_restrictions_rtree`: bridge vertical clearances, weight/width limits, one-lane notices

## Usage
```bash
python3 enhancement-pipeline/build_advanced_roads.py \
  --region or \
  --out dist/or_advanced_roads.db \
  --coverage-out dist/or_coverage.json
```

Run tests:
```bash
python3 -m unittest discover -s enhancement-pipeline -v
```

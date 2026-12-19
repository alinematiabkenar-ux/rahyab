#!/usr/bin/env python3
"""Build a verified offline Advanced Road Data Pack SQLite database with R*Tree indexes."""
from __future__ import annotations

import argparse
import datetime
import json
import sqlite3
import sys
from pathlib import Path
from typing import Any

from manifest_enhancements import sha256_file
from regions import get_region_spec
from schema import (
    PACK_FORMAT,
    SCHEMA_VERSION,
    DatasetIngestionStats,
    init_advanced_roads_schema,
    populate_rtree_indexes,
    record_dataset_stats,
    validate_advanced_roads_db,
)
from sources_california import ingest_california
from sources_hpms_lanes import ingest_hpms_lanes_with_report, make_skipped_hpms_stats
from sources_oregon import ingest_oregon
from sources_osm_lanes import (
    download_geofabrik_pbf,
    ingest_osm_pbf_lanes_and_exits,
    make_skipped_osm_lanes_stats,
)
from sources_overture import ingest_overture_transportation, make_skipped_overture_stats
from sources_washington import ingest_washington


def build_region_pack(
    region_id: str,
    out_path: Path,
    build_version: str | None = None,
    cache_dir: Path | None = None,
    coverage_out: Path | None = None,
    skip_overture: bool = False,
    include_odot_fc: bool = True,
    include_odot_transgis: bool = True,
    osm_pbf_path: Path | None = None,
    download_osm_pbf: bool = False,
    skip_osm_lanes: bool = False,
    skip_hpms: bool = False,
    hpms_max_records: int | None = None,
) -> dict[str, Any]:
    spec = get_region_spec(region_id)
    now_utc = datetime.datetime.now(datetime.timezone.utc)
    version = build_version or now_utc.strftime("%Y.%m.%d.%H%M")
    built_iso = now_utc.strftime("%Y-%m-%dT%H:%M:%SZ")

    out_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = out_path.with_suffix(out_path.suffix + ".tmp")
    tmp_path.unlink(missing_ok=True)

    conn = sqlite3.connect(str(tmp_path))
    stats_list: list[DatasetIngestionStats] = []
    overture_status = "skipped"
    overture_error: str | None = None
    osm_lanes_status = "skipped"
    osm_lanes_error: str | None = None
    hpms_status = "skipped"
    hpms_error: str | None = None
    hpms_meta: dict[str, Any] = {}
    publish_eligible = True

    try:
        init_advanced_roads_schema(conn)
        if spec.region_id == "or":
            stats_list.extend(
                ingest_oregon(
                    conn,
                    spec,
                    cache_dir=cache_dir,
                    include_odot_fc=include_odot_fc,
                    include_odot_transgis=include_odot_transgis,
                )
            )
        elif spec.region_id == "wa":
            stats_list.extend(ingest_washington(conn, spec, cache_dir=cache_dir))
        elif spec.region_id in {"ca-north", "ca-south"}:
            stats_list.extend(ingest_california(conn, spec, cache_dir=cache_dir))
        else:
            raise ValueError(f"No source ingestion configured for region '{spec.region_id}'")
        conn.commit()

        # Optional regional OSM PBF lane & signed exit ingestion (savepoint-isolated)
        if skip_osm_lanes or (osm_pbf_path is None and not download_osm_pbf):
            osm_lanes_status = "skipped"
            osm_skip = make_skipped_osm_lanes_stats("skipped_no_pbf_or_flag")
            record_dataset_stats(conn, osm_skip)
            stats_list.append(osm_skip)
            conn.commit()
        else:
            conn.execute("SAVEPOINT osm_lanes_optional")
            try:
                resolved_pbf = osm_pbf_path
                if resolved_pbf is None and download_osm_pbf:
                    pbf_cache = (cache_dir or Path("enhancement-pipeline/work/cache")) / "pbf"
                    resolved_pbf = download_geofabrik_pbf(spec.region_id, pbf_cache)
                assert resolved_pbf is not None
                osm_pub_dt = datetime.datetime.fromtimestamp(
                    resolved_pbf.stat().st_mtime, datetime.timezone.utc
                ).strftime("%Y-%m-%d")
                osm_stats = ingest_osm_pbf_lanes_and_exits(conn, spec, resolved_pbf, pub_date=osm_pub_dt)
                conn.execute("RELEASE SAVEPOINT osm_lanes_optional")
                stats_list.extend(osm_stats)
                osm_lanes_status = "ok"
            except Exception as err:
                conn.execute("ROLLBACK TO SAVEPOINT osm_lanes_optional")
                conn.execute("RELEASE SAVEPOINT osm_lanes_optional")
                osm_lanes_status = "unavailable"
                osm_lanes_error = f"{type(err).__name__}: {err}"
                print(
                    f"[WARN] Optional OSM PBF lane/exit ingestion failed for '{spec.region_id}'; "
                    f"rolled back incomplete rows: {osm_lanes_error}",
                    file=sys.stderr,
                )
                osm_skip = make_skipped_osm_lanes_stats(
                    "osm_lanes_failed_skipped",
                    extra_reasons={f"error:{type(err).__name__}": 1},
                )
                record_dataset_stats(conn, osm_skip)
                stats_list.append(osm_skip)
            conn.commit()

        # Optional FHWA HPMS lane-count ingestion (savepoint-isolated)
        if skip_hpms:
            hpms_status = "skipped"
            hp_skip = make_skipped_hpms_stats("skipped_by_flag")
            record_dataset_stats(conn, hp_skip)
            stats_list.append(hp_skip)
            conn.commit()
        else:
            conn.execute("SAVEPOINT hpms_optional")
            try:
                hp_report = ingest_hpms_lanes_with_report(
                    conn,
                    spec,
                    max_records=hpms_max_records,
                    cache_dir=cache_dir,
                )
                hp_stats = hp_report.stats
                hpms_meta = hp_report.to_metadata_dict()
                conn.execute("RELEASE SAVEPOINT hpms_optional")
                stats_list.append(hp_stats)
                if hp_report.is_partial:
                    hpms_status = "partial_sample"
                    publish_eligible = False
                elif hp_stats.records_accepted > 0:
                    hpms_status = "ok"
                else:
                    hpms_status = "empty"
            except Exception as err:
                conn.execute("ROLLBACK TO SAVEPOINT hpms_optional")
                conn.execute("RELEASE SAVEPOINT hpms_optional")
                hpms_status = "unavailable"
                hpms_error = f"{type(err).__name__}: {err}"
                hpms_meta = {"is_partial": False, "publish_eligible": False, "reconciled": False}
                print(
                    f"[WARN] Optional FHWA HPMS ingestion failed for '{spec.region_id}': {hpms_error}",
                    file=sys.stderr,
                )
                hp_skip = make_skipped_hpms_stats(
                    "hpms_failed_skipped",
                    extra_reasons={f"error:{type(err).__name__}": 1},
                )
                record_dataset_stats(conn, hp_skip)
                stats_list.append(hp_skip)
            conn.commit()

        # Optional Overture transportation ingestion (savepoint-isolated)
        if skip_overture:
            overture_status = "skipped"
            ov_stats = make_skipped_overture_stats("skipped_by_flag")
            record_dataset_stats(conn, ov_stats)
            stats_list.append(ov_stats)
            conn.commit()
        else:
            conn.execute("SAVEPOINT overture_optional")
            try:
                ov_stats = ingest_overture_transportation(conn, spec)
                conn.execute("RELEASE SAVEPOINT overture_optional")
                stats_list.append(ov_stats)
                if (ov_stats.rejection_reasons or {}).get("duckdb_not_installed_skipped"):
                    overture_status = "unavailable"
                else:
                    overture_status = "ok"
            except Exception as err:
                conn.execute("ROLLBACK TO SAVEPOINT overture_optional")
                conn.execute("RELEASE SAVEPOINT overture_optional")
                overture_status = "unavailable"
                overture_error = f"{type(err).__name__}: {err}"
                print(
                    f"[WARN] Optional Overture ingestion failed for '{spec.region_id}'; "
                    f"rolled back incomplete rows and continuing with official sources: {overture_error}",
                    file=sys.stderr,
                )
                ov_stats = make_skipped_overture_stats(
                    "overture_failed_skipped",
                    extra_reasons={f"error:{type(err).__name__}": 1},
                )
                record_dataset_stats(conn, ov_stats)
                stats_list.append(ov_stats)
            conn.commit()

        meta_entries = {
            "schema_version": SCHEMA_VERSION,
            "pack_format": PACK_FORMAT,
            "region_id": spec.region_id,
            "state_abbr": spec.state_abbr,
            "name_en": spec.name_en,
            "name_fa": spec.name_fa,
            "build_version": version,
            "built_at_utc": built_iso,
            "bbox": json.dumps(list(spec.bbox), separators=(",", ":")),
            "overture_status": overture_status,
            "osm_lanes_status": osm_lanes_status,
            "hpms_status": hpms_status,
            "publish_eligible": "true" if publish_eligible else "false",
        }
        if hpms_meta:
            meta_entries["hpms_meta_json"] = json.dumps(hpms_meta, separators=(",", ":"))
        if overture_error:
            meta_entries["overture_error"] = overture_error[:1000]
        if osm_lanes_error:
            meta_entries["osm_lanes_error"] = osm_lanes_error[:1000]
        if hpms_error:
            meta_entries["hpms_error"] = hpms_error[:1000]
        conn.executemany(
            "INSERT OR REPLACE INTO meta(key, value) VALUES (?, ?)",
            list(meta_entries.items()),
        )
        populate_rtree_indexes(conn)
        conn.commit()
    finally:
        conn.close()

    comp_conn = sqlite3.connect(str(tmp_path))
    try:
        comp_conn.execute("VACUUM;")
        comp_conn.commit()
    finally:
        comp_conn.close()

    # Validate strictly before atomic replace so failed ingestion never replaces a verified pack
    summary = validate_advanced_roads_db(str(tmp_path))
    tmp_path.replace(out_path)
    summary["build_version"] = version
    summary["built_at_utc"] = built_iso
    summary["size_bytes"] = out_path.stat().st_size
    summary["sha256"] = sha256_file(out_path)
    summary["overture_status"] = overture_status
    summary["overture_error"] = overture_error
    summary["osm_lanes_status"] = osm_lanes_status
    summary["osm_lanes_error"] = osm_lanes_error
    summary["hpms_status"] = hpms_status
    summary["hpms_error"] = hpms_error
    summary["hpms_meta"] = hpms_meta
    summary["publish_eligible"] = publish_eligible
    summary["datasets"] = [
        {
            "dataset_id": s.dataset_id,
            "source_agency": s.source_agency,
            "dataset_name": s.dataset_name,
            "source_url": s.source_url,
            "source_pub_date": s.source_pub_date,
            "license": s.license,
            "records_downloaded": s.records_downloaded,
            "records_accepted": s.records_accepted,
            "records_rejected": s.records_rejected,
            "rejection_reasons": s.rejection_reasons or {},
        }
        for s in stats_list
    ]

    if coverage_out is not None:
        coverage_out.parent.mkdir(parents=True, exist_ok=True)
        coverage_out.write_text(json.dumps(summary, indent=2), encoding="utf-8")

    return summary


def main() -> int:
    parser = argparse.ArgumentParser(description="Build RahYab Advanced Road Data Pack SQLite DB.")
    parser.add_argument("--region", required=True, choices=["or", "wa", "ca-north", "ca-south"])
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--build-version", default=None)
    parser.add_argument("--cache-dir", type=Path, default=Path("enhancement-pipeline/work/cache"))
    parser.add_argument("--coverage-out", type=Path, default=None)
    parser.add_argument("--osm-pbf", type=Path, default=None)
    parser.add_argument("--download-osm-pbf", action="store_true")
    parser.add_argument("--skip-osm-lanes", action="store_true")
    parser.add_argument("--skip-hpms", action="store_true")
    parser.add_argument(
        "--hpms-max-records",
        type=int,
        default=None,
        help="Developer sample limit ONLY; marks build partial and ineligible for publishing.",
    )
    parser.add_argument("--skip-overture", action="store_true")
    parser.add_argument("--skip-odot-fc", action="store_true")
    parser.add_argument("--skip-odot-transgis", action="store_true")
    args = parser.parse_args()

    summary = build_region_pack(
        region_id=args.region,
        out_path=args.out,
        build_version=args.build_version,
        cache_dir=args.cache_dir,
        coverage_out=args.coverage_out,
        skip_overture=args.skip_overture,
        include_odot_fc=not args.skip_odot_fc,
        include_odot_transgis=not args.skip_odot_transgis,
        osm_pbf_path=args.osm_pbf,
        download_osm_pbf=args.download_osm_pbf,
        skip_osm_lanes=args.skip_osm_lanes,
        skip_hpms=args.skip_hpms,
        hpms_max_records=args.hpms_max_records,
    )
    print(json.dumps(summary, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

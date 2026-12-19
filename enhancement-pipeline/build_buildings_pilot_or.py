#!/usr/bin/env python3
"""Build non-publishing Oregon Building Detail pilot pack for Downtown Eugene & University of Oregon.

Live container source: City of Eugene Official GIS `PDD/PDDBuildings/MapServer` (L11 UO Owned + L12 All Buildings).
- Deduplicates UO named buildings over generic L12 polygons via GISNo + bbox IoU.
- Distinguishes floor-count-derived heights (`estimated_from_floors`, `is_estimated=1`) from missing (`NULL`).
- Never fabricates missing heights as measured or guesses implausible geometry.
- Companion DuckDB script `build_buildings_overture_or.py` extracts Overture 2026-12-16.0 `building` + `building_part`
  measured heights on owner machines with `duckdb>=1.1.0`.
"""
from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import sqlite3
import sys
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from arcgis_client import fetch_layer_metadata, format_arcgis_pub_date, iter_arcgis_features
from geo_utils import is_valid_wgs84_point
from topo_buildings_schema import (
    BUILDINGS_SCHEMA_NAME,
    BUILDINGS_SCHEMA_VERSION,
    bbox_iou,
    estimate_height_from_floors,
    init_buildings_db,
    validate_buildings_db,
)

EUGENE_BUILDINGS_URL = "https://gis.eugene-or.gov/arcgis/rest/services/PDD/PDDBuildings/MapServer"
EUGENE_ATTRIBUTION = "City of Eugene GIS (PDD Buildings), Public Domain / Local Government Open Data"

EUGENE_PILOT_ZONE = (
    "downtown_eugene_and_uo",
    "Downtown Eugene & University of Oregon (Sample)",
    "مرکز شهر یوجین و دانشگاه اورگن (نمونه)",
    (-123.102, 44.038, -123.062, 44.056),
)

DEFAULT_OUT_DIR = HERE / "dist" / "buildings_candidates"
DEFAULT_CACHE_DIR = HERE / "work" / "buildings_cache"


def _clean(val: Any) -> str:
    if val is None:
        return ""
    s = str(val).strip()
    return "" if s.lower() in {"none", "null", "n/a", "<null>"} else s


def _convert_polygon(geom: dict[str, Any] | None) -> tuple[str, str, tuple[float, float, float, float]] | None:
    if not isinstance(geom, dict) or "rings" not in geom:
        return None
    rings_out: list[list[list[float]]] = []
    min_lat, max_lat = 90.0, -90.0
    min_lon, max_lon = 180.0, -180.0
    for ring in geom.get("rings") or []:
        pts: list[list[float]] = []
        for pt in ring or []:
            if not isinstance(pt, (list, tuple)) or len(pt) < 2:
                continue
            lon, lat = float(pt[0]), float(pt[1])
            if not is_valid_wgs84_point(lat, lon):
                continue
            rlon, rlat = round(lon, 6), round(lat, 6)
            if not pts or pts[-1][0] != rlon or pts[-1][1] != rlat:
                pts.append([rlon, rlat])
                min_lat = min(min_lat, rlat)
                max_lat = max(max_lat, rlat)
                min_lon = min(min_lon, rlon)
                max_lon = max(max_lon, rlon)
        if len(pts) >= 4:
            if pts[0] != pts[-1]:
                pts.append(pts[0])
            rings_out.append(pts)
    if not rings_out:
        return None
    return "Polygon", json.dumps(rings_out, separators=(",", ":")), (min_lat, min_lon, max_lat, max_lon)


def _parse_floors(raw: Any) -> int | None:
    if raw is None:
        return None
    try:
        v = int(round(float(raw)))
        return v if 1 <= v <= 120 else None
    except (TypeError, ValueError):
        return None


def build_eugene_buildings_pilot(
    out_dir: Path = DEFAULT_OUT_DIR,
    cache_dir: Path | None = DEFAULT_CACHE_DIR,
    dry_run: bool = True,
) -> dict[str, Any]:
    now = datetime.datetime.now(datetime.timezone.utc)
    retrieved_at = now.strftime("%Y-%m-%dT%H:%M:%SZ")
    build_version = now.strftime("%Y.%m.%d.%H%M")
    zone_id, label_en, label_fa, bbox = EUGENE_PILOT_ZONE

    out_dir.mkdir(parents=True, exist_ok=True)
    db_path = out_dir / "or_buildings_eugene_pilot.db"
    conn = init_buildings_db(db_path)
    next_id = 1
    seen_gisno: set[str] = set()
    kept_bboxes: list[tuple[float, float, float, float]] = []
    dedup_skipped = 0

    try:
        conn.execute(
            "INSERT INTO sample_areas(zone_id,label_en,label_fa,min_lon,min_lat,max_lon,max_lat) VALUES (?,?,?,?,?,?,?)",
            (zone_id, label_en, label_fa, bbox[0], bbox[1], bbox[2], bbox[3]),
        )

        # Process L11 (UO Owned Buildings with rich names & FloorNo) FIRST so named UO footprints win dedup!
        specs = (
            ("eugene_pdd_uo_l11", 11, "UO Owned Buildings (City of Eugene GIS)"),
            ("eugene_pdd_all_l12", 12, "All Buildings (City of Eugene GIS)"),
        )
        for source_id, lid, notes in specs:
            layer_url = f"{EUGENE_BUILDINGS_URL}/{lid}"
            meta = fetch_layer_metadata(layer_url, cache_dir=cache_dir)
            src_date_default = format_arcgis_pub_date(meta) or retrieved_at[:10]
            accepted = 0

            for feat in iter_arcgis_features(layer_url, where="1=1", bbox=bbox, cache_dir=cache_dir):
                attrs = feat.get("attributes") or {}
                conv = _convert_polygon(feat.get("geometry"))
                if conv is None:
                    continue
                geom_type, geom_json, fb = conv

                gisno = _clean(attrs.get("GISNo"))
                if gisno and gisno in seen_gisno:
                    dedup_skipped += 1
                    continue
                # Also skip near-exact duplicate polygons already ingested from L11
                if lid == 12 and any(bbox_iou(fb, prev) > 0.85 for prev in kept_bboxes):
                    dedup_skipped += 1
                    continue

                if gisno:
                    seen_gisno.add(gisno)
                if lid == 11:
                    kept_bboxes.append(fb)

                floors = _parse_floors(attrs.get("FloorNo"))
                res_non_res = _clean(attrs.get("ResNonRes")).lower()
                is_non_res = "non" in res_non_res or lid == 11
                height_m, height_src = estimate_height_from_floors(floors, is_non_residential=is_non_res)
                is_est = 1 if height_src == "estimated_from_floors" else 0
                src_date = format_arcgis_pub_date(meta, attrs.get("LastEdit_Date")) or src_date_default
                fid = _clean(attrs.get("OBJECTID")) or gisno or str(next_id)

                conn.execute(
                    """
                    INSERT INTO buildings(
                        id, source_id, source_feature_id, parent_building_id, is_part, has_parts,
                        name, building_class, owner_group, floors, height_m, min_height_m,
                        height_source, is_estimated, source_date, geom_type, geometry_json,
                        min_lat, min_lon, max_lat, max_lon
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,
                    (
                        next_id, source_id, fid, "", 0, 0,
                        _clean(attrs.get("BuildingNa")), _clean(attrs.get("ResNonRes")),
                        _clean(attrs.get("Owner")), floors, height_m, 0.0,
                        height_src, is_est, src_date, geom_type, geom_json,
                        fb[0], fb[1], fb[2], fb[3],
                    ),
                )
                conn.execute(
                    "INSERT INTO buildings_rtree(id, min_lon, max_lon, min_lat, max_lat) VALUES (?,?,?,?,?)",
                    (next_id, fb[1], fb[3], fb[0], fb[2]),
                )
                next_id += 1
                accepted += 1

            conn.execute(
                """
                INSERT INTO sources(
                    source_id, provider, service_url, release_version, license, attribution,
                    retrieved_at_utc, records_accepted, notes
                ) VALUES (?,?,?,?,?,?,?,?,?)
                """,
                (
                    source_id, "City of Eugene GIS", EUGENE_BUILDINGS_URL, "ArcGIS 12.1",
                    "Local Government Public Record (City of Eugene Open Data)", EUGENE_ATTRIBUTION,
                    retrieved_at, accepted,
                    f"{notes}; heights derived ONLY when FloorNo>0 and explicitly tagged estimated_from_floors.",
                ),
            )

        conn.executemany(
            "INSERT OR REPLACE INTO meta(key, value) VALUES (?, ?)",
            [
                ("schema_name", BUILDINGS_SCHEMA_NAME),
                ("schema_version", BUILDINGS_SCHEMA_VERSION),
                ("pack_id", "or_buildings_eugene_pilot"),
                ("region_id", "or"),
                ("is_sample", "true"),
                ("dry_run", "true" if dry_run else "false"),
                ("build_version", build_version),
                ("built_at_utc", retrieved_at),
                ("height_model", "floor_estimate_only_missing_kept_null"),
                ("overture_release_ref", "2026-12-16.0 (owner-only DuckDB extractor: build_buildings_overture_or.py)"),
                ("attribution", EUGENE_ATTRIBUTION),
                ("sample_label_en", label_en),
                ("sample_label_fa", label_fa),
            ],
        )
        conn.commit()
    finally:
        conn.close()

    validation = validate_buildings_db(db_path)
    sha256 = hashlib.sha256(db_path.read_bytes()).hexdigest()
    size_bytes = db_path.stat().st_size
    report = {
        "pack_id": "or_buildings_eugene_pilot",
        "dry_run": dry_run,
        "published": False,
        "db_path": str(db_path),
        "size_bytes": size_bytes,
        "sha256": sha256,
        "build_version": build_version,
        "built_at_utc": retrieved_at,
        "bbox": list(bbox),
        "dedup_skipped": dedup_skipped,
        "validation": validation,
    }
    (out_dir / "or_buildings_eugene_pilot_report.json").write_text(json.dumps(report, indent=2, sort_keys=True), encoding="utf-8")
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description="Build non-publishing Downtown Eugene & UO building detail pilot pack.")
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    parser.add_argument("--cache-dir", type=Path, default=DEFAULT_CACHE_DIR)
    parser.add_argument("--dry-run", action="store_true", default=True)
    args = parser.parse_args()
    if "published" in args.out_dir.parts:
        raise SystemExit("Refusing to write pilot candidate inside published/ directory.")
    print(json.dumps(build_eugene_buildings_pilot(args.out_dir, args.cache_dir, args.dry_run), indent=2, sort_keys=True))


if __name__ == "__main__":
    main()

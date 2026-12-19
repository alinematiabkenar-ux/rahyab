#!/usr/bin/env python3
"""Build non-publishing Oregon Topography pilot pack (USGS 3DEP Contours — Eugene South Hills / Spencer Butte).

- Reuses official USGS The National Map 3DEP Large-Scale Contours (10 m NED, 20-ft interval, 100-ft index).
- Converts verified ContourUnits=1 (International Feet) cleanly to meters while preserving feet.
- Cross-validates selected contour polylines against independent USGS EPQS v1 3DEP point elevation samples.
- Zoom-dependent simplification keeps index contours sharp from z11 and intermediate contours compact from z13.5.
"""
from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import sqlite3
import sys
import urllib.parse
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from arcgis_client import fetch_layer_metadata, format_arcgis_pub_date, http_get_json, iter_arcgis_features
from geo_utils import is_valid_wgs84_point
from topo_buildings_schema import (
    TOPO_SCHEMA_NAME,
    TOPO_SCHEMA_VERSION,
    feet_to_meters,
    init_topo_db,
    simplify_polyline,
    validate_topo_db,
)

USGS_CONTOURS_URL = "https://carto.nationalmap.gov/arcgis/rest/services/contours/MapServer"
USGS_EPQS_URL = "https://epqs.nationalmap.gov/v1/json"
USGS_ATTRIBUTION = "USGS The National Map: 3D Elevation Program (3DEP), Public Domain"

EUGENE_FOOTHILLS_ZONE = (
    "eugene_south_hills_foothills",
    "Eugene South Hills & Spencer Butte Foothills (Sample)",
    "تپه‌های جنوبی یوجین و اسپنسر بات (نمونه)",
    (-123.16, 43.96, -123.02, 44.04),
)

VALIDATION_POINTS: tuple[tuple[str, str, float, float], ...] = (
    ("spencer_butte_shoulder", "Spencer Butte Ridge", 43.9846, -123.0978),
    ("south_eugene_46th", "South Eugene Hills (46th Ave area)", 44.0060, -123.0820),
    ("ridgeline_west", "Ridgeline West Slope", 43.9920, -123.1280),
    ("uo_hayward", "UO Hayward Area (valley floor ref)", 44.0422, -123.0609),
)

DEFAULT_OUT_DIR = HERE / "dist" / "topo_candidates"
DEFAULT_CACHE_DIR = HERE / "work" / "topo_cache"


def _dist_point_to_bbox_deg(lat: float, lon: float, min_lat: float, min_lon: float, max_lat: float, max_lon: float) -> float:
    dy = max(min_lat - lat, 0.0, lat - max_lat)
    dx = max(min_lon - lon, 0.0, lon - max_lon)
    return (dx * dx + dy * dy) ** 0.5


def build_eugene_topo_pilot(
    out_dir: Path = DEFAULT_OUT_DIR,
    cache_dir: Path | None = DEFAULT_CACHE_DIR,
    dry_run: bool = True,
) -> dict[str, Any]:
    now = datetime.datetime.now(datetime.timezone.utc)
    retrieved_at = now.strftime("%Y-%m-%dT%H:%M:%SZ")
    build_version = now.strftime("%Y.%m.%d.%H%M")
    zone_id, label_en, label_fa, bbox = EUGENE_FOOTHILLS_ZONE

    out_dir.mkdir(parents=True, exist_ok=True)
    db_path = out_dir / "or_topo_eugene_pilot.db"
    conn = init_topo_db(db_path)
    next_id = 1
    contour_bboxes: list[tuple[float, float, float, float, float]] = []  # minLat, minLon, maxLat, maxLon, elevFt

    try:
        conn.execute(
            "INSERT INTO sample_areas(zone_id,label_en,label_fa,min_lon,min_lat,max_lon,max_lat) VALUES (?,?,?,?,?,?,?)",
            (zone_id, label_en, label_fa, bbox[0], bbox[1], bbox[2], bbox[3]),
        )

        # Layer 25 = Large-Scale Normal Index Contours (100-ft), Layer 26 = Intermediate (20-ft)
        layer_specs = (
            ("usgs_3dep_contours_index_l25", 25, 1, 11.0, 0.00004),
            ("usgs_3dep_contours_inter_l26", 26, 0, 13.5, 0.00009),
        )
        for source_id, lid, is_index, min_zoom, simplify_tol in layer_specs:
            layer_url = f"{USGS_CONTOURS_URL}/{lid}"
            meta = fetch_layer_metadata(layer_url, cache_dir=cache_dir)
            src_date = format_arcgis_pub_date(meta) or retrieved_at[:10]
            accepted = 0

            for feat in iter_arcgis_features(layer_url, where="1=1", bbox=bbox, cache_dir=cache_dir):
                attrs = feat.get("attributes") or {}
                raw_elev = attrs.get("contourelevation")
                if raw_elev is None:
                    continue
                elev_ft = float(raw_elev)
                units_code = attrs.get("contourunits")
                # Verified USGS domain: 1 = feet; if meters (2), convert to feet for consistent storage
                if units_code == 2:
                    elev_m = round(elev_ft, 2)
                    elev_ft = round(elev_m / 0.3048, 2)
                else:
                    elev_m = feet_to_meters(elev_ft)

                interval_ft = int(attrs.get("contourinterval") or 20)
                ned_res = float(attrs.get("nedresolution")) if attrs.get("nedresolution") is not None else 10.0
                fid = str(attrs.get("objectid") or attrs.get("permanent_identifier") or accepted)
                geom = feat.get("geometry") or {}
                paths_raw = geom.get("paths") or []
                paths_out: list[list[list[float]]] = []
                min_lat, max_lat = 90.0, -90.0
                min_lon, max_lon = 180.0, -180.0
                for p in paths_raw:
                    pts = [(float(pt[1]), float(pt[0])) for pt in p if len(pt) >= 2 and is_valid_wgs84_point(pt[1], pt[0])]
                    if len(pts) < 2:
                        continue
                    simp = simplify_polyline(pts, tol_deg=simplify_tol)
                    if len(simp) < 2:
                        continue
                    coords = [[round(lon, 6), round(lat, 6)] for (lat, lon) in simp]
                    for lon, lat in coords:
                        min_lat = min(min_lat, lat)
                        max_lat = max(max_lat, lat)
                        min_lon = min(min_lon, lon)
                        max_lon = max(max_lon, lon)
                    paths_out.append(coords)

                if not paths_out:
                    continue
                geom_type = "LineString" if len(paths_out) == 1 else "MultiLineString"
                geom_json = json.dumps(paths_out[0] if geom_type == "LineString" else paths_out, separators=(",", ":"))
                conn.execute(
                    """
                    INSERT INTO contours(
                        id, source_id, source_feature_id, elevation_ft, elevation_m, is_index,
                        is_depression, interval_ft, min_zoom, ned_resolution_m, geom_type,
                        geometry_json, min_lat, min_lon, max_lat, max_lon
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """,
                    (
                        next_id, source_id, fid, elev_ft, elev_m, is_index,
                        0, interval_ft, min_zoom, ned_res, geom_type,
                        geom_json, min_lat, min_lon, max_lat, max_lon,
                    ),
                )
                conn.execute(
                    "INSERT INTO contours_rtree(id, min_lon, max_lon, min_lat, max_lat) VALUES (?,?,?,?,?)",
                    (next_id, min_lon, max_lon, min_lat, max_lat),
                )
                contour_bboxes.append((min_lat, min_lon, max_lat, max_lon, elev_ft))
                next_id += 1
                accepted += 1

            conn.execute(
                """
                INSERT INTO sources(
                    source_id, agency, service_url, layer_id, license, attribution,
                    vertical_datum, native_units, native_resolution, source_date,
                    retrieved_at_utc, records_accepted
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                (
                    source_id, "USGS", USGS_CONTOURS_URL, lid,
                    "U.S. Government Public Domain", USGS_ATTRIBUTION,
                    "NAVD88 (USGS 3DEP standard)", "feet (contourunits=1, converted * 0.3048 to m)",
                    "10 m NED (1/3 arc-second)", src_date, retrieved_at, accepted,
                ),
            )

        # Independent cross-check against USGS EPQS v1 point elevation service
        val_results = []
        epqs_skipped = []
        for sid, label, lat, lon in VALIDATION_POINTS:
            qs = urllib.parse.urlencode({"x": str(lon), "y": str(lat), "units": "Feet", "wkid": "4326", "includeDate": "true"})
            try:
                ep = http_get_json(f"{USGS_EPQS_URL}?{qs}", timeout_sec=12, max_retries=2)
                ep_ft = float(ep["value"])
                ep_m = feet_to_meters(ep_ft)
                acq = str((ep.get("attributes") or {}).get("AcquisitionDate") or "")
                nearest = min(contour_bboxes, key=lambda b: _dist_point_to_bbox_deg(lat, lon, b[0], b[1], b[2], b[3]))
                nearest_ft = nearest[4]
                diff = round(abs(ep_ft - nearest_ft), 2)
                within = 1 if diff <= 60.0 else 0
                conn.execute(
                    """
                    INSERT INTO validation_samples(
                        sample_id, label, lat, lon, epqs_elev_ft, epqs_elev_m,
                        nearest_contour_ft, abs_diff_ft, epqs_acq_date, within_interval
                    ) VALUES (?,?,?,?,?,?,?,?,?,?)
                    """,
                    (sid, label, lat, lon, round(ep_ft, 2), ep_m, nearest_ft, diff, acq, within),
                )
                val_results.append({"id": sid, "epqs_ft": round(ep_ft, 2), "nearest_contour_ft": nearest_ft, "diff_ft": diff, "acq": acq})
            except Exception as exc:
                epqs_skipped.append({"id": sid, "error": str(exc)})

        conn.executemany(
            "INSERT OR REPLACE INTO meta(key, value) VALUES (?, ?)",
            [
                ("schema_name", TOPO_SCHEMA_NAME),
                ("schema_version", TOPO_SCHEMA_VERSION),
                ("pack_id", "or_topo_eugene_pilot"),
                ("region_id", "or"),
                ("is_sample", "true"),
                ("dry_run", "true" if dry_run else "false"),
                ("build_version", build_version),
                ("built_at_utc", retrieved_at),
                ("vertical_datum", "NAVD88"),
                ("contour_interval_ft", "20"),
                ("index_interval_ft", "100"),
                ("true_3d_terrain_mesh", "false"),
                ("attribution", USGS_ATTRIBUTION),
                ("sample_label_en", label_en),
                ("sample_label_fa", label_fa),
            ],
        )
        conn.commit()
    finally:
        conn.close()

    validation = validate_topo_db(db_path)
    sha256 = hashlib.sha256(db_path.read_bytes()).hexdigest()
    size_bytes = db_path.stat().st_size
    report = {
        "pack_id": "or_topo_eugene_pilot",
        "dry_run": dry_run,
        "published": False,
        "db_path": str(db_path),
        "size_bytes": size_bytes,
        "sha256": sha256,
        "build_version": build_version,
        "built_at_utc": retrieved_at,
        "bbox": list(bbox),
        "validation": validation,
        "epqs_crosscheck": val_results,
        "epqs_skipped": epqs_skipped,
    }
    (out_dir / "or_topo_eugene_pilot_report.json").write_text(json.dumps(report, indent=2, sort_keys=True), encoding="utf-8")
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description="Build non-publishing Eugene South Hills USGS 3DEP topography pilot pack.")
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    parser.add_argument("--cache-dir", type=Path, default=DEFAULT_CACHE_DIR)
    parser.add_argument("--dry-run", action="store_true", default=True)
    args = parser.parse_args()
    if "published" in args.out_dir.parts:
        raise SystemExit("Refusing to write pilot candidate inside published/ directory.")
    print(json.dumps(build_eugene_topo_pilot(args.out_dir, args.cache_dir, args.dry_run), indent=2, sort_keys=True))


if __name__ == "__main__":
    main()

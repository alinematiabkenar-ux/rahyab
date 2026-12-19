#!/usr/bin/env python3
"""Owner-only DuckDB S3 extractor for Overture Maps `building` + `building_part` GeoParquet (TASK 06).

Requires `duckdb>=1.1.0` with `spatial` and `httpfs` extensions (NOT preinstalled in the cloud container).
Anonymous AWS S3 access only — no AWS credentials required.
Strictly preserves measured heights (`measured_meters` / `measured_part_meters`), resolves `has_parts`
to prevent duplicate footprint extrusion, and records per-source license/attribution.
"""
from __future__ import annotations

import argparse
import datetime
import json
import sys
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from sources_overture import OVERTURE_S3_BUCKET, OVERTURE_S3_REGION, validate_release_id
from topo_buildings_schema import (
    BUILDINGS_SCHEMA_NAME,
    BUILDINGS_SCHEMA_VERSION,
    init_buildings_db,
    validate_buildings_db,
)

DEFAULT_RELEASE = "2026-12-16.0"
DEFAULT_BBOX = (-123.102, 44.038, -123.062, 44.056)


def build_overture_buildings_sql(release: str, entity_type: str, bbox: tuple[float, float, float, float]) -> str:
    rel = validate_release_id(release)
    if entity_type not in {"building", "building_part"}:
        raise ValueError(f"Unsupported entity_type: {entity_type}")
    min_lon, min_lat, max_lon, max_lat = bbox
    glob = f"s3://{OVERTURE_S3_BUCKET}/release/{rel}/theme=buildings/type={entity_type}/*.parquet"
    extra_col = "building_id" if entity_type == "building_part" else "has_parts"
    return (
        f"SELECT id, names.primary AS name, class, height, min_height, num_floors, "
        f"{extra_col}, sources, ST_AsGeoJSON(geometry) AS geojson, "
        f"bbox.ymin, bbox.xmin, bbox.ymax, bbox.xmax "
        f"FROM read_parquet('{glob}', union_by_name=true) "
        f"WHERE bbox.xmax >= {min_lon} AND bbox.xmin <= {max_lon} "
        f"AND bbox.ymax >= {min_lat} AND bbox.ymin <= {max_lat};"
    )


def classify_overture_height(
    height_m: float | None,
    min_height_m: float | None,
    num_floors: int | None,
    is_part: bool,
) -> tuple[float | None, float, str, int]:
    """Return (height_m, min_height_m, height_source, is_estimated) without fabricating missing heights."""
    base = round(float(min_height_m), 2) if (min_height_m is not None and 0.0 <= float(min_height_m) < 400.0) else 0.0
    if height_m is not None and 0.5 <= float(height_m) <= 500.0 and float(height_m) > base:
        src = "measured_part_meters" if is_part else "measured_meters"
        return round(float(height_m), 2), base, src, 0
    if num_floors is not None and 1 <= int(num_floors) <= 120:
        est = round(float(num_floors) * 3.2, 1)
        if est > base:
            return est, base, "estimated_from_floors", 1
    return None, 0.0, "missing", 0


def run_overture_extract(release: str, out_dir: Path, bbox: tuple[float, float, float, float]) -> dict[str, Any]:
    try:
        import duckdb  # type: ignore
    except ImportError as exc:
        raise RuntimeError(
            "DuckDB is required for Overture S3 GeoParquet extraction. Install via `pip install duckdb>=1.1.0` "
            "and re-run on an owner machine. Cloud container uses City of Eugene PDDBuildings pilot instead."
        ) from exc

    rel = validate_release_id(release)
    now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    db_path = out_dir / "or_buildings_overture_eugene_pilot.db"
    conn = init_buildings_db(db_path)
    con = duckdb.connect()
    try:
        con.execute("INSTALL spatial; LOAD spatial; INSTALL httpfs; LOAD httpfs;")
        con.execute(f"SET s3_region='{OVERTURE_S3_REGION}';")
        next_id = 1
        parents_with_parts: set[str] = set()

        # Fetch building_part FIRST so parent buildings with parts are not double-extruded!
        part_rows = con.execute(build_overture_buildings_sql(rel, "building_part", bbox)).fetchall()
        for row in part_rows:
            oid, name, bcls, h, mh, floors, parent_id, sources_raw, geojson, y0, x0, y1, x1 = row
            hm, base_m, hsrc, is_est = classify_overture_height(h, mh, floors, is_part=True)
            if parent_id:
                parents_with_parts.add(str(parent_id))
            geom_obj = json.loads(geojson)
            if geom_obj.get("type") != "Polygon":
                continue
            conn.execute(
                "INSERT INTO buildings VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (
                    next_id, "overture_building_part", str(oid), str(parent_id or ""), 1, 0,
                    str(name or ""), str(bcls or ""), "", floors, hm, base_m, hsrc, is_est,
                    rel, "Polygon", json.dumps(geom_obj["coordinates"], separators=(",", ":")),
                    y0, x0, y1, x1,
                ),
            )
            conn.execute("INSERT INTO buildings_rtree VALUES (?,?,?,?,?)", (next_id, x0, x1, y0, y1))
            next_id += 1

        bldg_rows = con.execute(build_overture_buildings_sql(rel, "building", bbox)).fetchall()
        skipped_parents = 0
        for row in bldg_rows:
            oid, name, bcls, h, mh, floors, has_parts, sources_raw, geojson, y0, x0, y1, x1 = row
            if bool(has_parts) or str(oid) in parents_with_parts:
                skipped_parents += 1
                continue
            hm, base_m, hsrc, is_est = classify_overture_height(h, mh, floors, is_part=False)
            geom_obj = json.loads(geojson)
            if geom_obj.get("type") != "Polygon":
                continue
            conn.execute(
                "INSERT INTO buildings VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (
                    next_id, "overture_building", str(oid), "", 0, 0,
                    str(name or ""), str(bcls or ""), "", floors, hm, base_m, hsrc, is_est,
                    rel, "Polygon", json.dumps(geom_obj["coordinates"], separators=(",", ":")),
                    y0, x0, y1, x1,
                ),
            )
            conn.execute("INSERT INTO buildings_rtree VALUES (?,?,?,?,?)", (next_id, x0, x1, y0, y1))
            next_id += 1

        conn.execute(
            "INSERT INTO sample_areas VALUES ('downtown_eugene_and_uo','Downtown Eugene & UO (Overture)','مرکز شهر یوجین و دانشگاه اورگن',?,?,?,?)",
            bbox,
        )
        conn.execute(
            "INSERT INTO sources VALUES ('overture_buildings','Overture Maps Foundation','https://docs.overturemaps.org/schema/reference/buildings/building/',?,'CDLA-Permissive-2.0 / ODbL-1.0 (OSM derived)','Overture Maps Foundation / OpenStreetMap contributors',?,?,'Skipped parent footprints that have building_part rows.')",
            (rel, now, next_id - 1),
        )
        conn.executemany(
            "INSERT OR REPLACE INTO meta(key,value) VALUES (?,?)",
            [
                ("schema_name", BUILDINGS_SCHEMA_NAME),
                ("schema_version", BUILDINGS_SCHEMA_VERSION),
                ("pack_id", "or_buildings_eugene_pilot"),
                ("region_id", "or"),
                ("is_sample", "true"),
                ("build_version", rel),
                ("built_at_utc", now),
                ("skipped_parents_with_parts", str(skipped_parents)),
            ],
        )
        conn.commit()
    finally:
        con.close()
        conn.close()
    return validate_buildings_db(db_path)


def main() -> None:
    parser = argparse.ArgumentParser(description="Owner-only Overture Maps Buildings + Building Parts DuckDB extractor.")
    parser.add_argument("--release", default=DEFAULT_RELEASE)
    parser.add_argument("--out-dir", type=Path, default=HERE / "dist" / "buildings_candidates")
    parser.add_argument("--dry-run", action="store_true", default=True)
    args = parser.parse_args()
    print(json.dumps(run_overture_extract(args.release, args.out_dir, DEFAULT_BBOX), indent=2, sort_keys=True))


if __name__ == "__main__":
    main()

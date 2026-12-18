#!/usr/bin/env python3
"""Optional Overture Maps Transportation GeoParquet ingestion via DuckDB (runs in CI when duckdb is installed)."""
from __future__ import annotations

import json
import sqlite3
import urllib.request
from typing import Any

from geo_utils import encode_polyline6, polyline_bbox_and_bearing
from regions import RegionSpec
from schema import DatasetIngestionStats, record_dataset_stats

OVERTURE_STAC_CATALOG = "https://stac.overturemaps.org/catalog.json"


def _discover_latest_overture_segment_glob() -> tuple[str, str]:
    """Resolve the newest Overture transportation segment GeoParquet glob from STAC catalog."""
    req = urllib.request.Request(
        OVERTURE_STAC_CATALOG,
        headers={"User-Agent": "RahYab-EnhancementPipeline/1.0"},
    )
    with urllib.request.urlopen(req, timeout=20) as resp:
        catalog = json.loads(resp.read().decode("utf-8"))
    latest_href = None
    latest_id = ""
    for link in catalog.get("links") or []:
        if link.get("rel") == "child" and link.get("href"):
            href = str(link["href"])
            title = str(link.get("title") or href)
            if title > latest_id:
                latest_id = title
                latest_href = urllib.parse.urljoin(OVERTURE_STAC_CATALOG, href) if "://" not in href else href
    release = latest_id.strip("/").split("/")[-1] if latest_id else "2026-12-16.0"
    if not release or "." not in release:
        release = "2026-12-16.0"
    glob_url = f"https://overturemapswestus2.blob.core.windows.net/release/{release}/theme=transportation/type=segment/*.parquet"
    return release, glob_url


def ingest_overture_transportation(
    conn: sqlite3.Connection,
    region: RegionSpec,
) -> DatasetIngestionStats:
    """
    Query Overture Maps transportation GeoParquet for road segments inside `region.bbox`.
    If `duckdb` is not installed in the current environment, skips cleanly and records honest stats.
    """
    reasons: dict[str, int] = {}
    try:
        import duckdb  # type: ignore
    except ImportError:
        stats = DatasetIngestionStats(
            dataset_id="overture_transportation_segments",
            source_agency="Overture Maps Foundation",
            dataset_name="Overture Maps Transportation Segments (GeoParquet)",
            source_url=OVERTURE_STAC_CATALOG,
            source_pub_date="",
            license="CDLA-Permissive-2.0 / ODbL-1.0 (OSM derived)",
            attribution="Overture Maps Foundation / OpenStreetMap contributors",
            records_downloaded=0,
            records_accepted=0,
            records_rejected=0,
            rejection_reasons={"duckdb_not_installed_skipped": 1},
        )
        record_dataset_stats(conn, stats)
        return stats

    import urllib.parse  # noqa: F401
    release, parquet_glob = _discover_latest_overture_segment_glob()
    stats = DatasetIngestionStats(
        dataset_id="overture_transportation_segments",
        source_agency="Overture Maps Foundation",
        dataset_name=f"Overture Maps Transportation Segments ({release})",
        source_url=parquet_glob,
        source_pub_date=release,
        license="CDLA-Permissive-2.0 / ODbL-1.0 (OSM derived)",
        attribution="Overture Maps Foundation / OpenStreetMap contributors",
        rejection_reasons=reasons,
    )

    min_lon, min_lat, max_lon, max_lat = region.bbox
    con = duckdb.connect(":memory:")
    try:
        con.execute("INSTALL spatial; LOAD spatial;")
        con.execute("INSTALL httpfs; LOAD httpfs;")
        query = """
            SELECT
                id,
                class,
                subclass,
                names.primary AS primary_name,
                road_flags,
                speed_limits,
                ST_AsGeoJSON(geometry) AS geojson
            FROM read_parquet(?, hive_partitioning=1)
            WHERE subtype = 'road'
              AND class IN ('motorway', 'trunk', 'primary', 'secondary', 'tertiary')
              AND bbox.xmin <= ? AND bbox.xmax >= ?
              AND bbox.ymin <= ? AND bbox.ymax >= ?
        """
        rows = con.execute(query, [parquet_glob, max_lon, min_lon, max_lat, min_lat]).fetchall()
        for rec_id, cls, subcls, pname, flags, spd_limits, geojson_str in rows:
            stats.records_downloaded += 1
            try:
                geom = json.loads(geojson_str)
            except Exception:
                stats.records_rejected += 1
                reasons["invalid_geojson"] = reasons.get("invalid_geojson", 0) + 1
                continue
            coords = geom.get("coordinates") or []
            if geom.get("type") != "LineString" or len(coords) < 2:
                stats.records_rejected += 1
                reasons["non_linestring"] = reasons.get("non_linestring", 0) + 1
                continue
            norm = polyline_bbox_and_bearing([(c[1], c[0]) for c in coords if len(c) >= 2])
            if norm is None:
                stats.records_rejected += 1
                reasons["invalid_coords"] = reasons.get("invalid_coords", 0) + 1
                continue
            pts, (b_min_lat, b_min_lon, b_max_lat, b_max_lon), brg = norm
            spd_mph = _extract_overture_speed_mph(spd_limits)
            is_ramp = 1 if (subcls == "link" or (flags and "link" in str(flags).lower())) else 0
            conn.execute(
                """
                INSERT INTO road_segments(
                    dataset_id, source_record_id, source_pub_date, road_name, route_ref, road_identifier,
                    functional_class, highway_type, is_ramp, is_divided, oneway, travel_direction,
                    bearing_deg, z_level_start, z_level_end, speed_limit_mph, through_lanes, turn_lanes,
                    surface, aadt, restrictions_json, polyline, min_lat, min_lon, max_lat, max_lon,
                    confidence, attributes_json
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    stats.dataset_id,
                    str(rec_id),
                    release,
                    str(pname) if pname else None,
                    None,
                    str(pname).upper() if pname else None,
                    str(cls) if cls else None,
                    str(subcls or cls) if (subcls or cls) else None,
                    is_ramp,
                    None,
                    None,
                    None,
                    brg,
                    None,
                    None,
                    spd_mph,
                    None,
                    None,
                    None,
                    None,
                    None,
                    encode_polyline6(pts),
                    b_min_lat,
                    b_min_lon,
                    b_max_lat,
                    b_max_lon,
                    0.78,
                    None,
                ),
            )
            stats.records_accepted += 1
    finally:
        con.close()

    record_dataset_stats(conn, stats)
    return stats


def _extract_overture_speed_mph(raw: Any) -> int | None:
    if not raw or not isinstance(raw, list):
        return None
    for entry in raw:
        if not isinstance(entry, dict):
            continue
        mx = entry.get("max_speed")
        if isinstance(mx, dict):
            val = mx.get("value")
            unit = str(mx.get("unit") or "").lower()
            if isinstance(val, (int, float)) and val > 0:
                if unit == "km/h":
                    mph = int(round(val * 0.621371))
                else:
                    mph = int(round(val))
                if 5 <= mph <= 85:
                    return mph
    return None

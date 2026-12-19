#!/usr/bin/env python3
"""SQLite schemas, unit conversions, simplification, and validators for RahYab TASK 06 pilot packs:
1. Optional Topography (`rahyab_topo_pilot_v1`) — USGS 3DEP contours + indexed elevation labels + EPQS checks.
2. Optional Building Detail (`rahyab_buildings_pilot_v1`) — measured vs estimated vs missing heights + parts.
"""
from __future__ import annotations

import math
import sqlite3
from pathlib import Path
from typing import Any, Sequence

TOPO_SCHEMA_NAME = "rahyab_topo_pilot_v1"
TOPO_SCHEMA_VERSION = "1"
BUILDINGS_SCHEMA_NAME = "rahyab_buildings_pilot_v1"
BUILDINGS_SCHEMA_VERSION = "1"

FEET_TO_METERS = 0.3048  # International foot exact factor

VALID_HEIGHT_SOURCES = frozenset({
    "measured_meters",
    "measured_part_meters",
    "estimated_from_floors",
    "missing",
})


def feet_to_meters(feet: float) -> float:
    return round(float(feet) * FEET_TO_METERS, 2)


def meters_to_feet(meters: float) -> float:
    return round(float(meters) / FEET_TO_METERS, 2)


def _perp_distance_sq(pt: tuple[float, float], a: tuple[float, float], b: tuple[float, float]) -> float:
    ax, ay = a
    bx, by = b
    px, py = pt
    dx = bx - ax
    dy = by - ay
    if abs(dx) < 1e-15 and abs(dy) < 1e-15:
        return (px - ax) ** 2 + (py - ay) ** 2
    t = max(0.0, min(1.0, ((px - ax) * dx + (py - ay) * dy) / (dx * dx + dy * dy)))
    cx = ax + t * dx
    cy = ay + t * dy
    return (px - cx) ** 2 + (py - cy) ** 2


def simplify_polyline(pts: Sequence[tuple[float, float]], tol_deg: float = 0.00008) -> list[tuple[float, float]]:
    """Iterative Ramer-Douglas-Peucker simplification preserving endpoints and topology."""
    if len(pts) <= 2 or tol_deg <= 0.0:
        return list(pts)
    tol_sq = tol_deg * tol_deg
    keep = [False] * len(pts)
    keep[0] = True
    keep[-1] = True
    stack = [(0, len(pts) - 1)]
    while stack:
        lo, hi = stack.pop()
        if hi <= lo + 1:
            continue
        max_d = -1.0
        idx = lo
        a = pts[lo]
        b = pts[hi]
        for i in range(lo + 1, hi):
            d = _perp_distance_sq(pts[i], a, b)
            if d > max_d:
                max_d = d
                idx = i
        if max_d > tol_sq:
            keep[idx] = True
            stack.append((lo, idx))
            stack.append((idx, hi))
    return [pts[i] for i, flag in enumerate(keep) if flag]


def estimate_height_from_floors(floors: int | None, is_non_residential: bool = False) -> tuple[float | None, str]:
    """Convert floor count to a conservative estimated height in meters, explicitly tagged as estimated."""
    if floors is None or floors <= 0 or floors > 120:
        return None, "missing"
    per_floor_m = 3.5 if is_non_residential else 3.0
    return round(float(floors) * per_floor_m, 1), "estimated_from_floors"


def init_topo_db(db_path: Path) -> sqlite3.Connection:
    if db_path.exists():
        db_path.unlink()
    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(db_path))
    conn.execute("PRAGMA journal_mode=DELETE;")
    conn.execute("PRAGMA synchronous=NORMAL;")
    conn.executescript(
        """
        CREATE TABLE meta (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        );

        CREATE TABLE sources (
            source_id TEXT PRIMARY KEY,
            agency TEXT NOT NULL,
            service_url TEXT NOT NULL,
            layer_id INTEGER,
            license TEXT NOT NULL,
            attribution TEXT NOT NULL,
            vertical_datum TEXT NOT NULL,
            native_units TEXT NOT NULL,
            native_resolution TEXT NOT NULL,
            source_date TEXT NOT NULL,
            retrieved_at_utc TEXT NOT NULL,
            records_accepted INTEGER NOT NULL DEFAULT 0
        );

        CREATE TABLE sample_areas (
            zone_id TEXT PRIMARY KEY,
            label_en TEXT NOT NULL,
            label_fa TEXT NOT NULL,
            min_lon REAL NOT NULL,
            min_lat REAL NOT NULL,
            max_lon REAL NOT NULL,
            max_lat REAL NOT NULL
        );

        CREATE TABLE contours (
            id INTEGER PRIMARY KEY,
            source_id TEXT NOT NULL,
            source_feature_id TEXT NOT NULL,
            elevation_ft REAL NOT NULL,
            elevation_m REAL NOT NULL,
            is_index INTEGER NOT NULL,
            is_depression INTEGER NOT NULL DEFAULT 0,
            interval_ft INTEGER NOT NULL,
            min_zoom REAL NOT NULL,
            ned_resolution_m REAL,
            geom_type TEXT NOT NULL,
            geometry_json TEXT NOT NULL,
            min_lat REAL NOT NULL,
            min_lon REAL NOT NULL,
            max_lat REAL NOT NULL,
            max_lon REAL NOT NULL
        );

        CREATE VIRTUAL TABLE contours_rtree USING rtree(
            id, min_lon, max_lon, min_lat, max_lat
        );

        CREATE TABLE validation_samples (
            sample_id TEXT PRIMARY KEY,
            label TEXT NOT NULL,
            lat REAL NOT NULL,
            lon REAL NOT NULL,
            epqs_elev_ft REAL NOT NULL,
            epqs_elev_m REAL NOT NULL,
            nearest_contour_ft REAL,
            abs_diff_ft REAL,
            epqs_acq_date TEXT NOT NULL,
            within_interval INTEGER NOT NULL
        );

        CREATE INDEX idx_contours_index ON contours(is_index);
        CREATE INDEX idx_contours_minzoom ON contours(min_zoom);
        """
    )
    conn.commit()
    return conn


def validate_topo_db(db_path: Path) -> dict[str, Any]:
    conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    try:
        ok = conn.execute("PRAGMA integrity_check;").fetchone()[0]
        if ok != "ok":
            raise RuntimeError(f"Topo integrity_check failed: {ok}")
        meta = dict(conn.execute("SELECT key, value FROM meta").fetchall())
        if meta.get("schema_name") != TOPO_SCHEMA_NAME or meta.get("schema_version") != TOPO_SCHEMA_VERSION:
            raise RuntimeError(f"Invalid topo schema meta: {meta.get('schema_name')} v{meta.get('schema_version')}")
        c_cnt = conn.execute("SELECT COUNT(*) FROM contours").fetchone()[0]
        r_cnt = conn.execute("SELECT COUNT(*) FROM contours_rtree").fetchone()[0]
        if c_cnt != r_cnt or c_cnt == 0:
            raise RuntimeError(f"Topo contour/rtree mismatch: contours={c_cnt}, rtree={r_cnt}")
        idx_cnt = conn.execute("SELECT COUNT(*) FROM contours WHERE is_index=1").fetchone()[0]
        val_cnt = conn.execute("SELECT COUNT(*) FROM validation_samples").fetchone()[0]
        # Verify ft->m unit conversion accuracy on every row
        bad_units = conn.execute(
            "SELECT COUNT(*) FROM contours WHERE ABS(elevation_m - ROUND(elevation_ft * 0.3048, 2)) > 0.05"
        ).fetchone()[0]
        if bad_units != 0:
            raise RuntimeError(f"Topo unit conversion mismatch on {bad_units} rows")
        return {
            "schema_name": meta["schema_name"],
            "schema_version": meta["schema_version"],
            "contour_count": c_cnt,
            "index_contour_count": idx_cnt,
            "intermediate_contour_count": c_cnt - idx_cnt,
            "validation_sample_count": val_cnt,
            "is_sample": meta.get("is_sample") == "true",
        }
    finally:
        conn.close()


def init_buildings_db(db_path: Path) -> sqlite3.Connection:
    if db_path.exists():
        db_path.unlink()
    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(db_path))
    conn.execute("PRAGMA journal_mode=DELETE;")
    conn.execute("PRAGMA synchronous=NORMAL;")
    conn.executescript(
        """
        CREATE TABLE meta (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        );

        CREATE TABLE sources (
            source_id TEXT PRIMARY KEY,
            provider TEXT NOT NULL,
            service_url TEXT NOT NULL,
            release_version TEXT NOT NULL,
            license TEXT NOT NULL,
            attribution TEXT NOT NULL,
            retrieved_at_utc TEXT NOT NULL,
            records_accepted INTEGER NOT NULL DEFAULT 0,
            notes TEXT NOT NULL DEFAULT ''
        );

        CREATE TABLE sample_areas (
            zone_id TEXT PRIMARY KEY,
            label_en TEXT NOT NULL,
            label_fa TEXT NOT NULL,
            min_lon REAL NOT NULL,
            min_lat REAL NOT NULL,
            max_lon REAL NOT NULL,
            max_lat REAL NOT NULL
        );

        CREATE TABLE buildings (
            id INTEGER PRIMARY KEY,
            source_id TEXT NOT NULL,
            source_feature_id TEXT NOT NULL,
            parent_building_id TEXT NOT NULL DEFAULT '',
            is_part INTEGER NOT NULL DEFAULT 0,
            has_parts INTEGER NOT NULL DEFAULT 0,
            name TEXT NOT NULL DEFAULT '',
            building_class TEXT NOT NULL DEFAULT '',
            owner_group TEXT NOT NULL DEFAULT '',
            floors INTEGER,
            height_m REAL,
            min_height_m REAL NOT NULL DEFAULT 0.0,
            height_source TEXT NOT NULL,
            is_estimated INTEGER NOT NULL DEFAULT 0,
            source_date TEXT NOT NULL DEFAULT '',
            geom_type TEXT NOT NULL,
            geometry_json TEXT NOT NULL,
            min_lat REAL NOT NULL,
            min_lon REAL NOT NULL,
            max_lat REAL NOT NULL,
            max_lon REAL NOT NULL
        );

        CREATE VIRTUAL TABLE buildings_rtree USING rtree(
            id, min_lon, max_lon, min_lat, max_lat
        );

        CREATE INDEX idx_buildings_height_src ON buildings(height_source);
        CREATE INDEX idx_buildings_part ON buildings(is_part);
        """
    )
    conn.commit()
    return conn


def validate_buildings_db(db_path: Path) -> dict[str, Any]:
    conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    try:
        ok = conn.execute("PRAGMA integrity_check;").fetchone()[0]
        if ok != "ok":
            raise RuntimeError(f"Buildings integrity_check failed: {ok}")
        meta = dict(conn.execute("SELECT key, value FROM meta").fetchall())
        if meta.get("schema_name") != BUILDINGS_SCHEMA_NAME or meta.get("schema_version") != BUILDINGS_SCHEMA_VERSION:
            raise RuntimeError(f"Invalid buildings schema meta: {meta.get('schema_name')} v{meta.get('schema_version')}")
        b_cnt = conn.execute("SELECT COUNT(*) FROM buildings").fetchone()[0]
        r_cnt = conn.execute("SELECT COUNT(*) FROM buildings_rtree").fetchone()[0]
        if b_cnt != r_cnt or b_cnt == 0:
            raise RuntimeError(f"Buildings/rtree mismatch: buildings={b_cnt}, rtree={r_cnt}")
        bad_src = [
            r[0] for r in conn.execute("SELECT DISTINCT height_source FROM buildings").fetchall()
            if r[0] not in VALID_HEIGHT_SOURCES
        ]
        if bad_src:
            raise RuntimeError(f"Invalid height_source values: {bad_src}")
        # Never mark missing height as non-null or estimated as measured
        bad_missing = conn.execute(
            "SELECT COUNT(*) FROM buildings WHERE height_source='missing' AND height_m IS NOT NULL"
        ).fetchone()[0]
        if bad_missing != 0:
            raise RuntimeError(f"Found {bad_missing} missing-height buildings with non-null height_m")
        bad_est = conn.execute(
            "SELECT COUNT(*) FROM buildings WHERE height_source='estimated_from_floors' AND is_estimated != 1"
        ).fetchone()[0]
        if bad_est != 0:
            raise RuntimeError(f"Found {bad_est} estimated buildings not flagged is_estimated=1")
        # Never allow implausible negative/extreme heights or min_height >= height
        bad_h = conn.execute(
            "SELECT COUNT(*) FROM buildings WHERE height_m IS NOT NULL AND (height_m <= 0 OR height_m > 500 OR min_height_m >= height_m)"
        ).fetchone()[0]
        if bad_h != 0:
            raise RuntimeError(f"Found {bad_h} implausible building heights")
        by_src = dict(
            conn.execute("SELECT height_source, COUNT(*) FROM buildings GROUP BY height_source ORDER BY height_source").fetchall()
        )
        return {
            "schema_name": meta["schema_name"],
            "schema_version": meta["schema_version"],
            "building_count": b_cnt,
            "by_height_source": by_src,
            "named_count": conn.execute("SELECT COUNT(*) FROM buildings WHERE name != ''").fetchone()[0],
            "is_sample": meta.get("is_sample") == "true",
        }
    finally:
        conn.close()


def bbox_iou(
    a: tuple[float, float, float, float],
    b: tuple[float, float, float, float],
) -> float:
    """Fast axis-aligned bbox IoU for deduplicating building footprints (min_lat, min_lon, max_lat, max_lon)."""
    iy0 = max(a[0], b[0])
    ix0 = max(a[1], b[1])
    iy1 = min(a[2], b[2])
    ix1 = min(a[3], b[3])
    if iy1 <= iy0 or ix1 <= ix0:
        return 0.0
    inter = (iy1 - iy0) * (ix1 - ix0)
    area_a = max(0.0, (a[2] - a[0]) * (a[3] - a[1]))
    area_b = max(0.0, (b[2] - b[0]) * (b[3] - b[1]))
    denom = area_a + area_b - inter
    return (inter / denom) if denom > 0.0 else 0.0


def haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    r = 6_371_000.0
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = math.radians(lat2 - lat1)
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp / 2.0) ** 2 + math.cos(p1) * math.cos(p2) * (math.sin(dl / 2.0) ** 2)
    return 2.0 * r * math.atan2(math.sqrt(a), math.sqrt(max(0.0, 1.0 - a)))

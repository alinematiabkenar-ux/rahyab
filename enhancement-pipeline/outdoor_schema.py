#!/usr/bin/env python3
"""SQLite schema and integrity validator for RahYab optional offline Outdoor & Forest pilot packs."""
from __future__ import annotations

import json
import sqlite3
from pathlib import Path
from typing import Any

OUTDOOR_SCHEMA_VERSION = "1"
OUTDOOR_SCHEMA_NAME = "rahyab_outdoor_pilot_v1"
OUTDOOR_EXPIRY_DAYS = 180

VALID_ACCESS_STATUSES = frozenset({
    "motor_designated_yearlong",
    "motor_designated_seasonal",
    "limited_motorized",
    "non_motorized",
    "non_mechanized",
    "temporary_closure_notice",
    "unknown_access",
})

VALID_FEATURE_KINDS = frozenset({
    "forest_road",
    "mvum_trail",
    "nfs_trail",
    "blm_road",
    "blm_trail",
    "recreation_site",
    "trailhead",
    "admin_boundary",
})

VALID_GEOM_TYPES = frozenset({"Point", "LineString", "MultiLineString", "Polygon", "MultiPolygon"})

DISCLAIMER_EN = (
    "Advisory offline snapshot for explicitly labeled Oregon sample zones only — NOT statewide coverage. "
    "Cannot certify any road, trail, or site is open today. Road presence or public land ownership never "
    "grants motor access. Always obey posted signs, current MVUM/BLM maps, and emergency closures."
)
DISCLAIMER_FA = (
    "نسخه آفلاین و صرفاً اطلاع‌رسان برای محدوده‌های نمونه مشخص در اورگن است و کل ایالت را پوشش نمی‌دهد. "
    "این داده باز بودن امروزی هیچ جاده یا مسیری را تضمین نمی‌کند. وجود جاده یا مالکیت عمومی به معنای "
    "مجوز عبور خودرو نیست. همواره به تابلوها، نقشه‌های رسمی و محدودیت‌های موقت توجه کنید."
)


def init_outdoor_db(db_path: Path) -> sqlite3.Connection:
    """Create a fresh SQLite DB with outdoor pilot schema and R*Tree spatial index."""
    if db_path.exists():
        db_path.unlink()
    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(db_path))
    conn.execute("PRAGMA journal_mode=DELETE;")
    conn.execute("PRAGMA synchronous=NORMAL;")
    conn.execute("PRAGMA foreign_keys=OFF;")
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
            layer_name TEXT NOT NULL,
            license TEXT NOT NULL,
            terms_url TEXT NOT NULL,
            attribution TEXT NOT NULL,
            retrieved_at_utc TEXT NOT NULL,
            source_date TEXT NOT NULL,
            records_downloaded INTEGER NOT NULL DEFAULT 0,
            records_accepted INTEGER NOT NULL DEFAULT 0,
            records_rejected INTEGER NOT NULL DEFAULT 0,
            status TEXT NOT NULL,
            exclusion_reason TEXT NOT NULL DEFAULT ''
        );

        CREATE TABLE sample_areas (
            zone_id TEXT PRIMARY KEY,
            label_en TEXT NOT NULL,
            label_fa TEXT NOT NULL,
            min_lon REAL NOT NULL,
            min_lat REAL NOT NULL,
            max_lon REAL NOT NULL,
            max_lat REAL NOT NULL,
            is_sample INTEGER NOT NULL DEFAULT 1
        );

        CREATE TABLE outdoor_features (
            id INTEGER PRIMARY KEY,
            source_id TEXT NOT NULL,
            source_feature_id TEXT NOT NULL,
            global_id TEXT NOT NULL DEFAULT '',
            feature_kind TEXT NOT NULL,
            name TEXT NOT NULL DEFAULT '',
            route_ref TEXT NOT NULL DEFAULT '',
            access_status TEXT NOT NULL,
            is_motor_designated INTEGER,
            vehicle_classes_json TEXT NOT NULL DEFAULT '{}',
            seasonal_rule TEXT NOT NULL DEFAULT '',
            surface_type TEXT NOT NULL DEFAULT '',
            maint_level TEXT NOT NULL DEFAULT '',
            owner_agency TEXT NOT NULL DEFAULT '',
            district_name TEXT NOT NULL DEFAULT '',
            restrictions_text TEXT NOT NULL DEFAULT '',
            source_date TEXT NOT NULL DEFAULT '',
            source_scale TEXT NOT NULL DEFAULT '',
            is_ambiguous INTEGER NOT NULL DEFAULT 0,
            geom_type TEXT NOT NULL,
            geometry_json TEXT NOT NULL,
            min_lat REAL NOT NULL,
            min_lon REAL NOT NULL,
            max_lat REAL NOT NULL,
            max_lon REAL NOT NULL,
            attribution TEXT NOT NULL
        );

        CREATE VIRTUAL TABLE outdoor_features_rtree USING rtree(
            id,
            min_lon,
            max_lon,
            min_lat,
            max_lat
        );

        CREATE INDEX idx_outdoor_kind ON outdoor_features(feature_kind);
        CREATE INDEX idx_outdoor_access ON outdoor_features(access_status);
        CREATE INDEX idx_outdoor_source ON outdoor_features(source_id);
        """
    )
    conn.commit()
    return conn


def insert_meta(conn: sqlite3.Connection, values: dict[str, Any]) -> None:
    rows = [(str(k), str(v)) for k, v in values.items()]
    conn.executemany("INSERT OR REPLACE INTO meta(key, value) VALUES (?, ?)", rows)


def validate_outdoor_db(db_path: Path) -> dict[str, Any]:
    """Validate schema, integrity, R*Tree parity, sample bounds, and access status vocabulary."""
    if not db_path.is_file():
        raise FileNotFoundError(f"Outdoor pilot DB not found: {db_path}")

    conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    try:
        integrity = conn.execute("PRAGMA integrity_check;").fetchall()
        if not integrity or integrity[0][0] != "ok":
            raise RuntimeError(f"SQLite integrity_check failed: {integrity}")

        tables = {
            r[0] for r in conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
        }
        required = {"meta", "sources", "sample_areas", "outdoor_features", "outdoor_features_rtree"}
        missing = required - tables
        if missing:
            raise RuntimeError(f"Missing required tables: {sorted(missing)}")

        meta = dict(conn.execute("SELECT key, value FROM meta").fetchall())
        if meta.get("schema_name") != OUTDOOR_SCHEMA_NAME:
            raise RuntimeError(f"Unexpected schema_name: {meta.get('schema_name')}")
        if meta.get("schema_version") != OUTDOOR_SCHEMA_VERSION:
            raise RuntimeError(f"Unexpected schema_version: {meta.get('schema_version')}")
        if meta.get("is_sample") != "true":
            raise RuntimeError("Pilot pack must explicitly mark is_sample='true'")

        zone_count = conn.execute("SELECT COUNT(*) FROM sample_areas").fetchone()[0]
        if zone_count < 1:
            raise RuntimeError("sample_areas must contain at least one explicit pilot zone")

        feat_count = conn.execute("SELECT COUNT(*) FROM outdoor_features").fetchone()[0]
        rtree_count = conn.execute("SELECT COUNT(*) FROM outdoor_features_rtree").fetchone()[0]
        if feat_count != rtree_count:
            raise RuntimeError(f"R*Tree count mismatch: features={feat_count}, rtree={rtree_count}")

        orphan_rtree = conn.execute(
            """
            SELECT COUNT(*) FROM outdoor_features_rtree r
            LEFT JOIN outdoor_features f ON f.id = r.id
            WHERE f.id IS NULL
            """
        ).fetchone()[0]
        if orphan_rtree != 0:
            raise RuntimeError(f"Found {orphan_rtree} orphan R*Tree rows")

        bad_statuses = [
            r[0]
            for r in conn.execute("SELECT DISTINCT access_status FROM outdoor_features").fetchall()
            if r[0] not in VALID_ACCESS_STATUSES
        ]
        if bad_statuses:
            raise RuntimeError(f"Invalid access_status values: {bad_statuses}")

        bad_kinds = [
            r[0]
            for r in conn.execute("SELECT DISTINCT feature_kind FROM outdoor_features").fetchall()
            if r[0] not in VALID_FEATURE_KINDS
        ]
        if bad_kinds:
            raise RuntimeError(f"Invalid feature_kind values: {bad_kinds}")

        bad_geoms = [
            r[0]
            for r in conn.execute("SELECT DISTINCT geom_type FROM outdoor_features").fetchall()
            if r[0] not in VALID_GEOM_TYPES
        ]
        if bad_geoms:
            raise RuntimeError(f"Invalid geom_type values: {bad_geoms}")

        # Verify sample_zones_json parses cleanly
        zones_parsed = json.loads(meta.get("sample_zones_json", "[]"))
        if not isinstance(zones_parsed, list) or len(zones_parsed) != zone_count:
            raise RuntimeError("meta.sample_zones_json does not match sample_areas table")

        by_status = dict(
            conn.execute(
                "SELECT access_status, COUNT(*) FROM outdoor_features GROUP BY access_status ORDER BY access_status"
            ).fetchall()
        )
        by_kind = dict(
            conn.execute(
                "SELECT feature_kind, COUNT(*) FROM outdoor_features GROUP BY feature_kind ORDER BY feature_kind"
            ).fetchall()
        )
        by_source = dict(
            conn.execute(
                "SELECT source_id, COUNT(*) FROM outdoor_features GROUP BY source_id ORDER BY source_id"
            ).fetchall()
        )
        ambiguous_count = conn.execute(
            "SELECT COUNT(*) FROM outdoor_features WHERE is_ambiguous = 1"
        ).fetchone()[0]

        return {
            "schema_name": meta["schema_name"],
            "schema_version": meta["schema_version"],
            "is_sample": True,
            "zone_count": zone_count,
            "feature_count": feat_count,
            "rtree_count": rtree_count,
            "ambiguous_count": ambiguous_count,
            "by_status": by_status,
            "by_kind": by_kind,
            "by_source": by_source,
            "expires_at_utc": meta.get("expires_at_utc", ""),
        }
    finally:
        conn.close()

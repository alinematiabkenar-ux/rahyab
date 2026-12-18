#!/usr/bin/env python3
"""SQLite schema and R*Tree index definition for RahYab Advanced Road Data Packs."""
from __future__ import annotations

import json
import sqlite3
from dataclasses import dataclass
from typing import Any

SCHEMA_VERSION = "1"
PACK_FORMAT = "rahyab_advanced_roads_v1"


@dataclass
class DatasetIngestionStats:
    dataset_id: str
    source_agency: str
    dataset_name: str
    source_url: str
    source_pub_date: str
    license: str
    attribution: str
    records_downloaded: int = 0
    records_accepted: int = 0
    records_rejected: int = 0
    rejection_reasons: dict[str, int] | None = None

    def to_row(self) -> tuple[Any, ...]:
        reasons_json = json.dumps(self.rejection_reasons or {}, sort_keys=True, separators=(",", ":"))
        return (
            self.dataset_id,
            self.source_agency,
            self.dataset_name,
            self.source_url,
            self.source_pub_date,
            self.license,
            self.attribution,
            int(self.records_downloaded),
            int(self.records_accepted),
            int(self.records_rejected),
            reasons_json,
        )


def init_advanced_roads_schema(conn: sqlite3.Connection) -> None:
    """Create tables and SQLite R*Tree spatial virtual tables."""
    conn.executescript(
        """
        PRAGMA journal_mode=DELETE;
        PRAGMA synchronous=NORMAL;
        PRAGMA page_size=4096;

        CREATE TABLE IF NOT EXISTS meta (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        );

        CREATE TABLE IF NOT EXISTS datasets (
            dataset_id TEXT PRIMARY KEY,
            source_agency TEXT NOT NULL,
            dataset_name TEXT NOT NULL,
            source_url TEXT NOT NULL,
            source_pub_date TEXT,
            license TEXT NOT NULL,
            attribution TEXT NOT NULL,
            records_downloaded INTEGER NOT NULL DEFAULT 0,
            records_accepted INTEGER NOT NULL DEFAULT 0,
            records_rejected INTEGER NOT NULL DEFAULT 0,
            rejection_reasons_json TEXT
        );

        CREATE TABLE IF NOT EXISTS road_segments (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            dataset_id TEXT NOT NULL,
            source_record_id TEXT NOT NULL,
            source_pub_date TEXT,
            road_name TEXT,
            route_ref TEXT,
            road_identifier TEXT,
            functional_class TEXT,
            highway_type TEXT,
            is_ramp INTEGER NOT NULL DEFAULT 0,
            is_divided INTEGER,
            oneway TEXT,
            travel_direction TEXT,
            bearing_deg REAL,
            z_level_start INTEGER,
            z_level_end INTEGER,
            speed_limit_mph INTEGER,
            through_lanes INTEGER,
            turn_lanes TEXT,
            surface TEXT,
            aadt INTEGER,
            restrictions_json TEXT,
            polyline TEXT NOT NULL,
            min_lat REAL NOT NULL,
            min_lon REAL NOT NULL,
            max_lat REAL NOT NULL,
            max_lon REAL NOT NULL,
            confidence REAL NOT NULL DEFAULT 0.8,
            attributes_json TEXT
        );
        CREATE VIRTUAL TABLE IF NOT EXISTS road_segments_rtree USING rtree(
            id, min_lon, max_lon, min_lat, max_lat
        );
        CREATE INDEX IF NOT EXISTS idx_road_segments_dataset ON road_segments(dataset_id);
        CREATE INDEX IF NOT EXISTS idx_road_segments_ident ON road_segments(road_identifier);

        CREATE TABLE IF NOT EXISTS traffic_signals (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            dataset_id TEXT NOT NULL,
            source_record_id TEXT NOT NULL,
            source_pub_date TEXT,
            lat REAL NOT NULL,
            lon REAL NOT NULL,
            location_desc TEXT,
            road_identifier TEXT,
            signal_type TEXT,
            control_type TEXT,
            travel_direction TEXT,
            direction_deg REAL,
            is_ramp_terminal INTEGER NOT NULL DEFAULT 0,
            is_verified_active INTEGER NOT NULL DEFAULT 1,
            confidence REAL NOT NULL DEFAULT 0.85,
            attributes_json TEXT
        );
        CREATE VIRTUAL TABLE IF NOT EXISTS traffic_signals_rtree USING rtree(
            id, min_lon, max_lon, min_lat, max_lat
        );
        CREATE INDEX IF NOT EXISTS idx_traffic_signals_dataset ON traffic_signals(dataset_id);

        CREATE TABLE IF NOT EXISTS highway_exits (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            dataset_id TEXT NOT NULL,
            source_record_id TEXT NOT NULL,
            source_pub_date TEXT,
            lat REAL NOT NULL,
            lon REAL NOT NULL,
            road_identifier TEXT,
            highway_name TEXT,
            highway_number TEXT,
            exit_number TEXT,
            connection_name TEXT,
            ramp_type TEXT,
            milepoint REAL,
            travel_direction TEXT,
            bearing_deg REAL,
            polyline TEXT,
            confidence REAL NOT NULL DEFAULT 0.8,
            attributes_json TEXT
        );
        CREATE VIRTUAL TABLE IF NOT EXISTS highway_exits_rtree USING rtree(
            id, min_lon, max_lon, min_lat, max_lat
        );
        CREATE INDEX IF NOT EXISTS idx_highway_exits_dataset ON highway_exits(dataset_id);

        CREATE TABLE IF NOT EXISTS road_restrictions (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            dataset_id TEXT NOT NULL,
            source_record_id TEXT NOT NULL,
            source_pub_date TEXT,
            lat REAL NOT NULL,
            lon REAL NOT NULL,
            road_identifier TEXT,
            category TEXT,
            max_height_meters REAL,
            max_weight_tons REAL,
            max_width_meters REAL,
            is_one_lane INTEGER NOT NULL DEFAULT 0,
            description TEXT,
            confidence REAL NOT NULL DEFAULT 0.85,
            attributes_json TEXT
        );
        CREATE VIRTUAL TABLE IF NOT EXISTS road_restrictions_rtree USING rtree(
            id, min_lon, max_lon, min_lat, max_lat
        );
        """
    )


def populate_rtree_indexes(conn: sqlite3.Connection) -> None:
    """Populate all R*Tree virtual tables from their primary tables inside one transaction."""
    conn.executescript(
        """
        DELETE FROM road_segments_rtree;
        INSERT INTO road_segments_rtree(id, min_lon, max_lon, min_lat, max_lat)
        SELECT id, min_lon, max_lon, min_lat, max_lat FROM road_segments;

        DELETE FROM traffic_signals_rtree;
        INSERT INTO traffic_signals_rtree(id, min_lon, max_lon, min_lat, max_lat)
        SELECT id, lon, lon, lat, lat FROM traffic_signals;

        DELETE FROM highway_exits_rtree;
        INSERT INTO highway_exits_rtree(id, min_lon, max_lon, min_lat, max_lat)
        SELECT id, lon, lon, lat, lat FROM highway_exits;

        DELETE FROM road_restrictions_rtree;
        INSERT INTO road_restrictions_rtree(id, min_lon, max_lon, min_lat, max_lat)
        SELECT id, lon, lon, lat, lat FROM road_restrictions;
        """
    )


def record_dataset_stats(conn: sqlite3.Connection, stats: DatasetIngestionStats) -> None:
    conn.execute(
        """
        INSERT OR REPLACE INTO datasets(
            dataset_id, source_agency, dataset_name, source_url, source_pub_date,
            license, attribution, records_downloaded, records_accepted,
            records_rejected, rejection_reasons_json
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        stats.to_row(),
    )


def validate_advanced_roads_db(db_path: str) -> dict[str, Any]:
    """Verify schema version, R*Tree virtual tables, non-empty records, and integrity_check."""
    conn = sqlite3.connect(db_path)
    try:
        integrity = conn.execute("PRAGMA integrity_check").fetchone()
        if not integrity or integrity[0] != "ok":
            raise ValueError(f"SQLite integrity check failed: {integrity}")

        tables = {
            row[0]
            for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
        }
        required = {
            "meta",
            "datasets",
            "road_segments",
            "road_segments_rtree",
            "traffic_signals",
            "traffic_signals_rtree",
            "highway_exits",
            "highway_exits_rtree",
            "road_restrictions",
            "road_restrictions_rtree",
        }
        missing = required - tables
        if missing:
            raise ValueError(f"Missing required tables: {sorted(missing)}")

        meta = dict(conn.execute("SELECT key, value FROM meta").fetchall())
        if meta.get("schema_version") != SCHEMA_VERSION:
            raise ValueError(f"Unexpected schema_version: {meta.get('schema_version')}")

        seg_count = conn.execute("SELECT COUNT(*) FROM road_segments").fetchone()[0]
        sig_count = conn.execute("SELECT COUNT(*) FROM traffic_signals").fetchone()[0]
        exit_count = conn.execute("SELECT COUNT(*) FROM highway_exits").fetchone()[0]
        restr_count = conn.execute("SELECT COUNT(*) FROM road_restrictions").fetchone()[0]
        rtree_seg_count = conn.execute("SELECT COUNT(*) FROM road_segments_rtree").fetchone()[0]
        rtree_sig_count = conn.execute("SELECT COUNT(*) FROM traffic_signals_rtree").fetchone()[0]
        if seg_count != rtree_seg_count or sig_count != rtree_sig_count:
            raise ValueError("R-tree count mismatch against base table")
        if seg_count + sig_count + exit_count == 0:
            raise ValueError("Database contains zero road/signal/exit records")

        return {
            "schema_version": meta.get("schema_version"),
            "region_id": meta.get("region_id"),
            "road_segments": seg_count,
            "traffic_signals": sig_count,
            "highway_exits": exit_count,
            "road_restrictions": restr_count,
        }
    finally:
        conn.close()

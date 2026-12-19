#!/usr/bin/env python3
"""SQLite schema, R*Tree indexes, validation, and detailed coverage reporting for RahYab Advanced Road Data Packs."""
from __future__ import annotations

import json
import re
import sqlite3
from dataclasses import dataclass
from typing import Any

SCHEMA_VERSION = "1"
PACK_FORMAT = "rahyab_advanced_roads_v1"

_TURN_ARROW_TOKEN_RE = re.compile(
    r"\b(left|right|through|slight_left|slight_right|sharp_left|sharp_right|reverse|merge_to_left|merge_to_right)\b",
    re.IGNORECASE,
)
_ALNUM_EXIT_RE = re.compile(r"\d+[A-Za-z]")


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
    """Create tables and SQLite R*Tree spatial virtual tables (v1 compatible + additive OSM lane/exit tables)."""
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
        CREATE INDEX IF NOT EXISTS idx_road_segments_speed ON road_segments(speed_limit_mph)
            WHERE speed_limit_mph IS NOT NULL AND speed_limit_mph > 0;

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
        CREATE INDEX IF NOT EXISTS idx_highway_exits_number ON highway_exits(exit_number);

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

        -- Additive v1-compatible OSM lane & exit tables (preserving empty slots, restrictions, junction:ref, polyline6)
        CREATE TABLE IF NOT EXISTS osm_lane_ways (
            way_id INTEGER PRIMARY KEY,
            source_pub_date TEXT,
            highway TEXT,
            ref TEXT,
            name TEXT,
            oneway TEXT,
            is_ramp INTEGER NOT NULL DEFAULT 0,
            lanes INTEGER,
            lanes_fwd INTEGER,
            lanes_bwd INTEGER,
            lanes_both_ways INTEGER,
            turn_lanes TEXT,
            turn_lanes_fwd TEXT,
            turn_lanes_bwd TEXT,
            destination_lanes TEXT,
            destination_ref_lanes TEXT,
            restricted_lanes TEXT,
            change_lanes TEXT,
            junction_ref TEXT,
            destination TEXT,
            destination_ref TEXT,
            z_level INTEGER,
            bearing_deg REAL,
            polyline TEXT NOT NULL,
            min_lat REAL NOT NULL,
            min_lon REAL NOT NULL,
            max_lat REAL NOT NULL,
            max_lon REAL NOT NULL,
            confidence REAL NOT NULL DEFAULT 0.90
        );
        CREATE VIRTUAL TABLE IF NOT EXISTS osm_lane_ways_rtree USING rtree(
            id, min_lon, max_lon, min_lat, max_lat
        );

        CREATE TABLE IF NOT EXISTS osm_exit_nodes (
            node_id INTEGER PRIMARY KEY,
            source_pub_date TEXT,
            lat REAL NOT NULL,
            lon REAL NOT NULL,
            ref TEXT,
            name TEXT,
            exit_to TEXT,
            destination TEXT,
            destination_ref TEXT,
            highway_ref TEXT,
            is_alphanumeric_ref INTEGER NOT NULL DEFAULT 0,
            confidence REAL NOT NULL DEFAULT 0.92
        );
        CREATE VIRTUAL TABLE IF NOT EXISTS osm_exit_nodes_rtree USING rtree(
            id, min_lon, max_lon, min_lat, max_lat
        );
        CREATE INDEX IF NOT EXISTS idx_osm_exit_nodes_ref ON osm_exit_nodes(ref);
        """
    )


def populate_rtree_indexes(conn: sqlite3.Connection) -> None:
    """Populate all R*Tree virtual tables from their primary tables inside one transaction."""
    existing_tables = {
        row[0]
        for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
    }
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
    if "osm_lane_ways" in existing_tables and "osm_lane_ways_rtree" in existing_tables:
        conn.executescript(
            """
            DELETE FROM osm_lane_ways_rtree;
            INSERT INTO osm_lane_ways_rtree(id, min_lon, max_lon, min_lat, max_lat)
            SELECT way_id, min_lon, max_lon, min_lat, max_lat FROM osm_lane_ways;
            """
        )
    if "osm_exit_nodes" in existing_tables and "osm_exit_nodes_rtree" in existing_tables:
        conn.executescript(
            """
            DELETE FROM osm_exit_nodes_rtree;
            INSERT INTO osm_exit_nodes_rtree(id, min_lon, max_lon, min_lat, max_lat)
            SELECT node_id, lon, lon, lat, lat FROM osm_exit_nodes;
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


def compute_detailed_coverage(conn: sqlite3.Connection) -> dict[str, Any]:
    """Compute raw vs navigation-usable lane & exit coverage metrics from the built SQLite DB."""
    tables = {
        row[0]
        for row in conn.execute("SELECT name FROM sqlite_master WHERE type='table'").fetchall()
    }
    seg_total = conn.execute("SELECT COUNT(*) FROM road_segments").fetchone()[0]
    speed_limit_cnt = conn.execute(
        "SELECT COUNT(*) FROM road_segments WHERE speed_limit_mph IS NOT NULL AND speed_limit_mph > 0"
    ).fetchone()[0]
    through_lanes_cnt = conn.execute(
        "SELECT COUNT(*) FROM road_segments WHERE through_lanes IS NOT NULL AND through_lanes > 0"
    ).fetchone()[0]
    dir_lanes_cnt = conn.execute(
        """
        SELECT COUNT(*) FROM road_segments
        WHERE attributes_json LIKE '%"lane_count_scope":"directional_carriageway"%'
           OR attributes_json LIKE '%"lane_count_scope":"oneway_osm"%'
           OR attributes_json LIKE '%"lane_count_scope":"directional_hpms"%'
        """
    ).fetchone()[0]
    two_way_total_cnt = conn.execute(
        """
        SELECT COUNT(*) FROM road_segments
        WHERE attributes_json LIKE '%"lane_count_scope":"total_two_way"%'
           OR attributes_json LIKE '%"lane_count_scope":"non_state_total"%'
           OR attributes_json LIKE '%"lane_count_scope":"total_hpms"%'
        """
    ).fetchone()[0]
    left_turn_bay_cnt = conn.execute(
        "SELECT COUNT(*) FROM road_segments WHERE attributes_json LIKE '%\"lane_role\":\"left_turn_bay\"%'"
    ).fetchone()[0]
    right_turn_bay_cnt = conn.execute(
        "SELECT COUNT(*) FROM road_segments WHERE attributes_json LIKE '%\"lane_role\":\"right_turn_bay\"%'"
    ).fetchone()[0]

    usable_turn_lanes_cnt = 0
    for (tl,) in conn.execute(
        "SELECT turn_lanes FROM road_segments WHERE turn_lanes IS NOT NULL AND TRIM(turn_lanes) <> ''"
    ):
        if tl and _TURN_ARROW_TOKEN_RE.search(tl):
            usable_turn_lanes_cnt += 1

    sig_total = conn.execute("SELECT COUNT(*) FROM traffic_signals").fetchone()[0]
    exit_total = conn.execute("SELECT COUNT(*) FROM highway_exits").fetchone()[0]
    signed_exit_cnt = 0
    alnum_exit_cnt = 0
    for (ex,) in conn.execute(
        "SELECT exit_number FROM highway_exits WHERE exit_number IS NOT NULL AND TRIM(exit_number) <> ''"
    ):
        txt = str(ex).strip()
        if txt:
            signed_exit_cnt += 1
            if _ALNUM_EXIT_RE.search(txt):
                alnum_exit_cnt += 1

    restr_total = conn.execute("SELECT COUNT(*) FROM road_restrictions").fetchone()[0]

    osm_ways_total = 0
    osm_ways_turn = 0
    osm_ways_dest = 0
    osm_ways_restr = 0
    osm_ways_both_ways = 0
    osm_ways_jref = 0
    osm_ways_reversed = 0
    if "osm_lane_ways" in tables:
        osm_ways_total = conn.execute("SELECT COUNT(*) FROM osm_lane_ways").fetchone()[0]
        osm_ways_turn = conn.execute(
            """
            SELECT COUNT(*) FROM osm_lane_ways
            WHERE (turn_lanes IS NOT NULL AND TRIM(turn_lanes) <> '')
               OR (turn_lanes_fwd IS NOT NULL AND TRIM(turn_lanes_fwd) <> '')
               OR (turn_lanes_bwd IS NOT NULL AND TRIM(turn_lanes_bwd) <> '')
            """
        ).fetchone()[0]
        osm_ways_dest = conn.execute(
            """
            SELECT COUNT(*) FROM osm_lane_ways
            WHERE (destination_lanes IS NOT NULL AND TRIM(destination_lanes) <> '')
               OR (destination_ref_lanes IS NOT NULL AND TRIM(destination_ref_lanes) <> '')
            """
        ).fetchone()[0]
        osm_ways_restr = conn.execute(
            "SELECT COUNT(*) FROM osm_lane_ways WHERE restricted_lanes IS NOT NULL AND TRIM(restricted_lanes) <> ''"
        ).fetchone()[0]
        osm_ways_both_ways = conn.execute(
            "SELECT COUNT(*) FROM osm_lane_ways WHERE lanes_both_ways IS NOT NULL AND lanes_both_ways > 0"
        ).fetchone()[0]
        osm_ways_jref = conn.execute(
            "SELECT COUNT(*) FROM osm_lane_ways WHERE junction_ref IS NOT NULL AND TRIM(junction_ref) <> ''"
        ).fetchone()[0]
        osm_ways_reversed = conn.execute(
            "SELECT COUNT(*) FROM osm_lane_ways WHERE oneway = '-1'"
        ).fetchone()[0]

    osm_exits_total = 0
    osm_exits_with_ref = 0
    osm_exits_alnum = 0
    if "osm_exit_nodes" in tables:
        osm_exits_total = conn.execute("SELECT COUNT(*) FROM osm_exit_nodes").fetchone()[0]
        osm_exits_with_ref = conn.execute(
            "SELECT COUNT(*) FROM osm_exit_nodes WHERE ref IS NOT NULL AND TRIM(ref) <> ''"
        ).fetchone()[0]
        osm_exits_alnum = conn.execute(
            "SELECT COUNT(*) FROM osm_exit_nodes WHERE is_alphanumeric_ref = 1"
        ).fetchone()[0]

    rejected_ambiguous = 0
    source_availability: dict[str, dict[str, Any]] = {}
    for row in conn.execute(
        """
        SELECT dataset_id, source_pub_date, records_downloaded, records_accepted,
               records_rejected, rejection_reasons_json
        FROM datasets ORDER BY dataset_id
        """
    ).fetchall():
        ds_id, pub_dt, dl, acc, rej, reasons_raw = row
        reasons: dict[str, Any] = {}
        if reasons_raw:
            try:
                reasons = json.loads(reasons_raw)
            except json.JSONDecodeError:
                reasons = {}
        for rk, rv in reasons.items():
            if any(tok in rk for tok in ("ambiguous", "invalid_exit_ref", "route_number", "unverified", "conflict", "outside")):
                rejected_ambiguous += int(rv or 0)
        source_availability[ds_id] = {
            "source_pub_date": pub_dt or "",
            "records_downloaded": int(dl),
            "records_accepted": int(acc),
            "records_rejected": int(rej),
            "available": int(acc) > 0,
        }

    return {
        "total_road_segments": seg_total,
        "speed_limit_segments": speed_limit_cnt,
        "verified_through_lane_segments": through_lanes_cnt,
        "directional_lane_count_segments": dir_lanes_cnt,
        "total_two_way_lane_count_segments": two_way_total_cnt,
        "dedicated_left_turn_bay_segments": left_turn_bay_cnt,
        "dedicated_right_turn_bay_segments": right_turn_bay_cnt,
        "usable_turn_lane_segments": usable_turn_lanes_cnt,
        "osm_lane_ways_total": osm_ways_total,
        "osm_lane_ways_with_turn_lanes": osm_ways_turn,
        "osm_lane_ways_with_destination_lanes": osm_ways_dest,
        "osm_lane_ways_with_restricted_lanes": osm_ways_restr,
        "osm_lane_ways_with_both_ways": osm_ways_both_ways,
        "osm_lane_ways_with_junction_ref": osm_ways_jref,
        "osm_lane_ways_reversed_oneway": osm_ways_reversed,
        "traffic_signals_total": sig_total,
        "highway_exits_total": exit_total,
        "verified_signed_exit_numbers": signed_exit_cnt,
        "alphanumeric_exit_numbers": alnum_exit_cnt,
        "osm_exit_nodes_total": osm_exits_total,
        "osm_exit_nodes_with_ref": osm_exits_with_ref,
        "osm_exit_nodes_alphanumeric": osm_exits_alnum,
        "road_restrictions_total": restr_total,
        "rejected_ambiguous_matches": rejected_ambiguous,
        "source_availability": source_availability,
    }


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
        rtree_exit_count = conn.execute("SELECT COUNT(*) FROM highway_exits_rtree").fetchone()[0]
        if seg_count != rtree_seg_count or sig_count != rtree_sig_count or exit_count != rtree_exit_count:
            raise ValueError("R-tree count mismatch against base table")
        missing_seg_ids = conn.execute(
            "SELECT COUNT(*) FROM road_segments s LEFT JOIN road_segments_rtree r ON r.id = s.id WHERE r.id IS NULL"
        ).fetchone()[0]
        if missing_seg_ids:
            raise ValueError(f"road_segments_rtree missing {missing_seg_ids} base IDs")
        if "osm_lane_ways" in tables and "osm_lane_ways_rtree" in tables:
            olw_c = conn.execute("SELECT COUNT(*) FROM osm_lane_ways").fetchone()[0]
            olw_r = conn.execute("SELECT COUNT(*) FROM osm_lane_ways_rtree").fetchone()[0]
            if olw_c != olw_r:
                raise ValueError("osm_lane_ways R-tree count mismatch")
        if "osm_exit_nodes" in tables and "osm_exit_nodes_rtree" in tables:
            oen_c = conn.execute("SELECT COUNT(*) FROM osm_exit_nodes").fetchone()[0]
            oen_r = conn.execute("SELECT COUNT(*) FROM osm_exit_nodes_rtree").fetchone()[0]
            if oen_c != oen_r:
                raise ValueError("osm_exit_nodes R-tree count mismatch")
        if seg_count + sig_count + exit_count == 0:
            raise ValueError("Database contains zero road/signal/exit records")

        coverage = compute_detailed_coverage(conn)
        return {
            "schema_version": meta.get("schema_version"),
            "region_id": meta.get("region_id"),
            "road_segments": seg_count,
            "traffic_signals": sig_count,
            "highway_exits": exit_count,
            "road_restrictions": restr_count,
            "coverage": coverage,
        }
    finally:
        conn.close()

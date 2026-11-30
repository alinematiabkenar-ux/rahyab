#!/usr/bin/env python3
"""Stream OSM lane ways (`osm_lane_ways`) and motorway exit nodes (`osm_exit_nodes`) into extras DB."""
from __future__ import annotations

import json
import shutil
import sqlite3
import subprocess
import tempfile
from pathlib import Path
from typing import Any, Iterable, TextIO

ALLOWED_HIGHWAY_CLASSES: frozenset[str] = frozenset({
    "motorway", "motorway_link", "trunk", "trunk_link",
    "primary", "primary_link", "secondary", "secondary_link",
    "tertiary", "tertiary_link", "unclassified", "unclassified_link",
    "residential", "residential_link",
})

RESTRICTED_LANE_TAG_BASES: tuple[str, ...] = (
    "access:lanes", "vehicle:lanes", "motor_vehicle:lanes",
    "hov:lanes", "bus:lanes", "psv:lanes", "taxi:lanes", "hgv:lanes",
)
RESTRICTED_LANE_TAGS: tuple[str, ...] = tuple(
    tag for base in RESTRICTED_LANE_TAG_BASES for tag in (base, f"{base}:forward", f"{base}:backward")
)
CORE_LANE_TAGS: tuple[str, ...] = (
    "lanes", "lanes:forward", "lanes:backward",
    "turn:lanes", "turn:lanes:forward", "turn:lanes:backward",
    "destination:lanes", "destination:lanes:forward", "destination:lanes:backward",
    "destination:ref:lanes", "destination:ref:lanes:forward", "destination:ref:lanes:backward",
    "change:lanes", "change:lanes:forward", "change:lanes:backward",
)
ALL_LANE_FILTER_TAGS: tuple[str, ...] = CORE_LANE_TAGS + RESTRICTED_LANE_TAGS
BATCH_SIZE = 2000


def init_osm_lanes_schema(conn: sqlite3.Connection) -> None:
    """Create P1 (`osm_lane_ways`) and P2 (`osm_exit_nodes`) tables and indexes."""
    conn.executescript(
        """
        CREATE TABLE IF NOT EXISTS osm_lane_ways (
            way_id INTEGER PRIMARY KEY,
            highway TEXT, ref TEXT, name TEXT, oneway TEXT,
            lanes INTEGER, lanes_fwd INTEGER, lanes_bwd INTEGER,
            turn_lanes TEXT, turn_lanes_fwd TEXT, turn_lanes_bwd TEXT,
            destination_lanes TEXT, restricted_lanes TEXT, change_lanes TEXT,
            first_lat REAL, first_lon REAL, last_lat REAL, last_lon REAL
        );
        CREATE TABLE IF NOT EXISTS osm_exit_nodes (
            node_id INTEGER PRIMARY KEY,
            lat REAL NOT NULL, lon REAL NOT NULL,
            ref TEXT, name TEXT, exit_to TEXT, destination TEXT, destination_ref TEXT
        );
        CREATE INDEX IF NOT EXISTS idx_osm_exit_nodes_lat_lon ON osm_exit_nodes(lat, lon);
        """
    )


def _clean_text(val: Any) -> str | None:
    if val is None:
        return None
    s = str(val).strip()
    return s if s else None


def _parse_int(val: Any) -> int | None:
    s = _clean_text(val)
    if not s:
        return None
    try:
        n = int(float(s))
        return n if n > 0 else None
    except (ValueError, TypeError):
        return None


def _extract_osm_id(feature: dict[str, Any], expected_prefix: str) -> int | None:
    raw_id = feature.get("id")
    props = feature.get("properties") or {}
    if raw_id is None:
        raw_id = props.get("@id") or props.get("osm_id")
    if isinstance(raw_id, int):
        return raw_id if raw_id > 0 else None
    if isinstance(raw_id, str):
        s = raw_id.strip()
        if s.startswith(expected_prefix):
            s = s[len(expected_prefix):]
        elif s.startswith(("way/", "node/")):
            s = s.split("/", 1)[1]
        try:
            n = int(s)
            return n if n > 0 else None
        except ValueError:
            return None
    return None


def _is_oneway_motorway_or_trunk(highway: str, oneway: str | None) -> bool:
    if highway not in ("motorway", "trunk"):
        return False
    ow = (oneway or "").strip().lower()
    if ow in ("yes", "1", "true", "-1"):
        return True
    return highway == "motorway" and ow not in ("no", "0", "false")


def _extract_restricted_json(props: dict[str, Any]) -> str | None:
    found = {k: v for k in RESTRICTED_LANE_TAGS if (v := _clean_text(props.get(k))) is not None}
    return json.dumps(found, sort_keys=True, separators=(",", ":")) if found else None


def _extract_directional_combined(props: dict[str, Any], keys: tuple[str, ...]) -> str | None:
    present = {k: v for k in keys if (v := _clean_text(props.get(k))) is not None}
    if not present:
        return None
    if len(present) == 1:
        return next(iter(present.values()))
    return json.dumps(present, sort_keys=True, separators=(",", ":"))


def _has_any_lane_tag(props: dict[str, Any]) -> bool:
    return any(_clean_text(props.get(tag)) is not None for tag in ALL_LANE_FILTER_TAGS)


def _flush_ways(conn: sqlite3.Connection, rows: list[tuple[Any, ...]]) -> None:
    if not rows:
        return
    conn.executemany(
        """
        INSERT OR REPLACE INTO osm_lane_ways (
            way_id, highway, ref, name, oneway, lanes, lanes_fwd, lanes_bwd,
            turn_lanes, turn_lanes_fwd, turn_lanes_bwd,
            destination_lanes, restricted_lanes, change_lanes,
            first_lat, first_lon, last_lat, last_lon
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        rows,
    )
    rows.clear()


def _flush_exits(conn: sqlite3.Connection, rows: list[tuple[Any, ...]]) -> None:
    if not rows:
        return
    conn.executemany(
        """
        INSERT OR REPLACE INTO osm_exit_nodes (
            node_id, lat, lon, ref, name, exit_to, destination, destination_ref
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        """,
        rows,
    )
    rows.clear()


def _pct(numerator: int, denominator: int) -> float:
    return round((numerator * 100.0) / denominator, 2) if denominator > 0 else 0.0


def ingest_geojsonseq_stream(
    conn: sqlite3.Connection,
    lines: Iterable[str],
    bbox: tuple[float, float, float, float] | None = None,
) -> dict[str, Any]:
    """Stream-parse GeoJSONSeq lines into `osm_lane_ways` & `osm_exit_nodes`, returning coverage stats."""
    init_osm_lanes_schema(conn)
    way_batch: list[tuple[Any, ...]] = []
    exit_batch: list[tuple[Any, ...]] = []

    osm_lane_ways_count = 0
    osm_exit_nodes_count = 0
    oneway_mw_trunk_total = 0
    oneway_mw_trunk_with_lanes = 0
    ways_with_turn_lanes = 0
    motorway_junction_total = 0
    motorway_junction_with_ref = 0
    ways_with_restricted_lanes = 0
    min_lon, min_lat, max_lon, max_lat = bbox if bbox else (-180.0, -90.0, 180.0, 90.0)

    for raw_line in lines:
        cleaned = raw_line.lstrip("\x1e").strip()
        if not cleaned or not cleaned.startswith("{"):
            continue
        try:
            feature = json.loads(cleaned)
        except json.JSONDecodeError:
            continue
        if not isinstance(feature, dict):
            continue

        geom = feature.get("geometry") or {}
        geom_type = geom.get("type")
        coords = geom.get("coordinates")
        props = feature.get("properties") or {}
        if not isinstance(props, dict):
            continue
        highway = (_clean_text(props.get("highway")) or "").lower()

        if geom_type == "Point" and highway == "motorway_junction":
            if not isinstance(coords, list) or len(coords) < 2:
                continue
            try:
                lon, lat = float(coords[0]), float(coords[1])
            except (TypeError, ValueError):
                continue
            if not (min_lat <= lat <= max_lat and min_lon <= lon <= max_lon):
                continue
            node_id = _extract_osm_id(feature, "n")
            if node_id is None:
                continue
            ref = _clean_text(props.get("ref"))
            motorway_junction_total += 1
            if ref is not None:
                motorway_junction_with_ref += 1
            exit_batch.append((
                node_id, lat, lon, ref,
                _clean_text(props.get("name")),
                _clean_text(props.get("exit_to")),
                _clean_text(props.get("destination")),
                _clean_text(props.get("destination:ref")),
            ))
            osm_exit_nodes_count += 1
            if len(exit_batch) >= BATCH_SIZE:
                _flush_exits(conn, exit_batch)
            continue

        if geom_type == "LineString" and highway in ALLOWED_HIGHWAY_CLASSES:
            if not isinstance(coords, list) or len(coords) < 2:
                continue
            try:
                first_lon, first_lat = float(coords[0][0]), float(coords[0][1])
                last_lon, last_lat = float(coords[-1][0]), float(coords[-1][1])
            except (TypeError, ValueError, IndexError):
                continue
            if bbox is not None:
                in_first = min_lat <= first_lat <= max_lat and min_lon <= first_lon <= max_lon
                in_last = min_lat <= last_lat <= max_lat and min_lon <= last_lon <= max_lon
                if not (in_first or in_last):
                    continue

            oneway = _clean_text(props.get("oneway"))
            lanes = _parse_int(props.get("lanes"))
            lanes_fwd = _parse_int(props.get("lanes:forward"))
            lanes_bwd = _parse_int(props.get("lanes:backward"))
            if _is_oneway_motorway_or_trunk(highway, oneway):
                oneway_mw_trunk_total += 1
                if lanes is not None or lanes_fwd is not None or lanes_bwd is not None:
                    oneway_mw_trunk_with_lanes += 1

            if not _has_any_lane_tag(props):
                continue
            way_id = _extract_osm_id(feature, "w")
            if way_id is None:
                continue

            turn_lanes = _clean_text(props.get("turn:lanes"))
            turn_lanes_fwd = _clean_text(props.get("turn:lanes:forward"))
            turn_lanes_bwd = _clean_text(props.get("turn:lanes:backward"))
            if turn_lanes or turn_lanes_fwd or turn_lanes_bwd:
                ways_with_turn_lanes += 1
            restricted_json = _extract_restricted_json(props)
            if restricted_json is not None:
                ways_with_restricted_lanes += 1
            destination_lanes = _extract_directional_combined(
                props,
                (
                    "destination:lanes", "destination:lanes:forward", "destination:lanes:backward",
                    "destination:ref:lanes", "destination:ref:lanes:forward", "destination:ref:lanes:backward",
                ),
            )
            change_lanes = _extract_directional_combined(
                props, ("change:lanes", "change:lanes:forward", "change:lanes:backward")
            )
            way_batch.append((
                way_id, highway, _clean_text(props.get("ref")), _clean_text(props.get("name")),
                oneway, lanes, lanes_fwd, lanes_bwd,
                turn_lanes, turn_lanes_fwd, turn_lanes_bwd,
                destination_lanes, restricted_json, change_lanes,
                first_lat, first_lon, last_lat, last_lon,
            ))
            osm_lane_ways_count += 1
            if len(way_batch) >= BATCH_SIZE:
                _flush_ways(conn, way_batch)

    _flush_ways(conn, way_batch)
    _flush_exits(conn, exit_batch)
    conn.commit()
    return {
        "osmLaneWaysCount": osm_lane_ways_count,
        "osmExitNodesCount": osm_exit_nodes_count,
        "onewayMotorwayTrunkTotal": oneway_mw_trunk_total,
        "onewayMotorwayTrunkWithLanes": oneway_mw_trunk_with_lanes,
        "onewayMotorwayTrunkLanesPct": _pct(oneway_mw_trunk_with_lanes, oneway_mw_trunk_total),
        "waysWithTurnLanesCount": ways_with_turn_lanes,
        "motorwayJunctionNodesTotal": motorway_junction_total,
        "motorwayJunctionNodesWithRef": motorway_junction_with_ref,
        "motorwayJunctionRefPct": _pct(motorway_junction_with_ref, motorway_junction_total),
        "waysWithRestrictedLanesCount": ways_with_restricted_lanes,
    }


def build_osmium_filter_expressions() -> list[str]:
    """Return osmium tags-filter expressions for P1 lane ways, P2 exit nodes, and P3 denominator."""
    exprs = [f"w/{tag}" for tag in ALL_LANE_FILTER_TAGS]
    exprs.extend(["w/highway=motorway", "w/highway=trunk", "n/highway=motorway_junction"])
    return exprs


def populate_osm_lanes_and_exits(
    conn: sqlite3.Connection,
    pbf_path: Path | None,
    bbox: tuple[float, float, float, float] | None = None,
    timeout_sec: int = 300,
) -> dict[str, Any]:
    """Stream-extract OSM lane ways and motorway_junction exit nodes from `pbf_path`."""
    init_osm_lanes_schema(conn)
    if pbf_path is None or not Path(pbf_path).is_file():
        print("[warn] extras step osm_lanes skipped: state PBF not provided", flush=True)
        return {}
    osmium_bin = shutil.which("osmium")
    if not osmium_bin:
        print("[warn] extras step osm_lanes skipped: osmium not found in PATH", flush=True)
        return {}

    with tempfile.TemporaryDirectory(prefix="rahyab_osm_lanes_") as tmpdir:
        filtered_pbf = Path(tmpdir) / "filtered_lanes_exits.osm.pbf"
        filter_cmd = [
            osmium_bin, "tags-filter", "--overwrite", "-o", str(filtered_pbf),
            str(pbf_path), *build_osmium_filter_expressions(),
        ]
        res = subprocess.run(filter_cmd, capture_output=True, text=True, errors="replace", timeout=timeout_sec)
        if res.returncode != 0:
            tail = " | ".join((res.stderr or res.stdout or "").splitlines()[-5:])
            raise RuntimeError(f"osmium tags-filter failed (exit {res.returncode}): {tail}")

        export_cmd = [osmium_bin, "export", "-f", "geojsonseq", "-u", "type_id", str(filtered_pbf)]
        proc = subprocess.Popen(
            export_cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            text=True, encoding="utf-8", errors="replace",
        )
        try:
            assert proc.stdout is not None
            stdout_stream: TextIO = proc.stdout
            coverage = ingest_geojsonseq_stream(conn, stdout_stream, bbox=bbox)
            stderr_out = proc.stderr.read() if proc.stderr else ""
            ret = proc.wait(timeout=timeout_sec)
            if ret != 0:
                tail = " | ".join(stderr_out.splitlines()[-5:])
                raise RuntimeError(f"osmium export failed (exit {ret}): {tail}")
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.wait()

    print(
        "[coverage] osm_lanes: "
        f"ways={coverage['osmLaneWaysCount']} "
        f"oneway_mw_trunk_lanes={coverage['onewayMotorwayTrunkWithLanes']}/{coverage['onewayMotorwayTrunkTotal']} "
        f"({coverage['onewayMotorwayTrunkLanesPct']}%) "
        f"turn_lanes_ways={coverage['waysWithTurnLanesCount']} "
        f"restricted_ways={coverage['waysWithRestrictedLanesCount']} "
        f"exits={coverage['motorwayJunctionNodesWithRef']}/{coverage['motorwayJunctionNodesTotal']} "
        f"({coverage['motorwayJunctionRefPct']}% with ref)",
        flush=True,
    )
    return coverage

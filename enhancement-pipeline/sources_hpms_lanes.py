#!/usr/bin/env python3
"""Optional FHWA HPMS (42um-tgh5) lane-count ingestion distinguishing directional vs total lanes."""
from __future__ import annotations

import json
import sqlite3
import ssl
import urllib.parse
import urllib.request
from typing import Any

from geo_utils import encode_polyline6, point_in_bbox, polyline_bbox_and_bearing
from regions import RegionSpec
from schema import DatasetIngestionStats, record_dataset_stats

HPMS_URL = "https://data.transportation.gov/resource/42um-tgh5.json"
STATE_FIPS: dict[str, str] = {"or": "41", "wa": "53", "ca-north": "06", "ca-south": "06"}
SSL_CTX = ssl.create_default_context()


def _bump(reasons: dict[str, int], reason: str) -> None:
    reasons[reason] = reasons.get(reason, 0) + 1


def _to_int(val: Any) -> int | None:
    if val is None:
        return None
    try:
        n = int(round(float(str(val).strip())))
        return n if 1 <= n <= 20 else None
    except (TypeError, ValueError):
        return None


def _extract_paths(geom: Any) -> list[list[tuple[float, float]]]:
    if not isinstance(geom, dict):
        return []
    gtype = geom.get("type")
    coords = geom.get("coordinates") or []
    out: list[list[tuple[float, float]]] = []
    if gtype == "LineString":
        pts = [(float(c[1]), float(c[0])) for c in coords if isinstance(c, list) and len(c) >= 2]
        if len(pts) >= 2:
            out.append(pts)
    elif gtype == "MultiLineString":
        for line in coords:
            pts = [(float(c[1]), float(c[0])) for c in (line or []) if isinstance(c, list) and len(c) >= 2]
            if len(pts) >= 2:
                out.append(pts)
    return out


def make_skipped_hpms_stats(reason: str, extra_reasons: dict[str, int] | None = None) -> DatasetIngestionStats:
    reasons = {reason: 1}
    if extra_reasons:
        reasons.update(extra_reasons)
    return DatasetIngestionStats(
        dataset_id="fhwa_hpms_lanes",
        source_agency="FHWA (U.S. DOT)",
        dataset_name="FHWA HPMS Highway Lane Counts",
        source_url=HPMS_URL,
        source_pub_date="",
        license="Public Domain / U.S. Government",
        attribution="Federal Highway Administration (HPMS)",
        rejection_reasons=reasons,
    )


def ingest_hpms_lanes(
    conn: sqlite3.Connection,
    region: RegionSpec,
    max_records: int = 25000,
    page_size: int = 5000,
) -> DatasetIngestionStats:
    fips = STATE_FIPS.get(region.region_id)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="fhwa_hpms_lanes",
        source_agency="FHWA (U.S. DOT)",
        dataset_name="FHWA HPMS Highway Lane Counts",
        source_url=HPMS_URL,
        source_pub_date="",
        license="Public Domain / U.S. Government",
        attribution="Federal Highway Administration (HPMS)",
        rejection_reasons=reasons,
    )
    if not fips:
        _bump(reasons, "no_state_fips")
        record_dataset_stats(conn, stats)
        return stats

    where = f"stateid='{fips}' AND f_system IN ('1','2','3') AND (through_lanes IS NOT NULL OR dir_through_lanes IS NOT NULL)"
    offset = 0
    latest_year = 0
    batch: list[tuple[Any, ...]] = []

    while offset < max_records:
        params = urllib.parse.urlencode({
            "$select": "route_id,routename,f_system,facility_type,through_lanes,dir_through_lanes,counter_peak_lanes,speed_limit,year_record,line",
            "$where": where,
            "$limit": str(min(page_size, max_records - offset)),
            "$offset": str(offset),
        })
        req = urllib.request.Request(f"{HPMS_URL}?{params}", headers={"User-Agent": "RahYab-EnhancementPipeline/1.0"})
        with urllib.request.urlopen(req, timeout=30, context=SSL_CTX) as resp:
            rows = json.loads(resp.read().decode("utf-8", errors="replace"))
        if not rows:
            break
        for row in rows:
            stats.records_downloaded += 1
            total_l = _to_int(row.get("through_lanes"))
            dir_l = _to_int(row.get("dir_through_lanes"))
            if total_l is None and dir_l is None:
                stats.records_rejected += 1
                _bump(reasons, "missing_lane_count")
                continue
            yr = _to_int(row.get("year_record")) or 0
            if yr > latest_year:
                latest_year = yr
            paths = _extract_paths(row.get("line"))
            if not paths:
                stats.records_rejected += 1
                _bump(reasons, "missing_geometry")
                continue
            # HPMS facility_type=2 is two-way roadway, 1=one-way
            fac = str(row.get("facility_type") or "").strip()
            is_oneway = fac == "1"
            scope = "directional_hpms" if (dir_l is not None or is_oneway) else "total_hpms"
            verified_dir_through = dir_l if dir_l is not None else (total_l if is_oneway else None)
            spd = _to_int(row.get("speed_limit"))
            if spd is not None and not (5 <= spd <= 85):
                spd = None
            r_id = str(row.get("route_id") or "").strip() or None
            r_name = str(row.get("routename") or "").strip() or r_id
            pub_dt = f"{yr}-01-01" if yr >= 2000 else ""
            added = 0
            for idx, pts in enumerate(paths):
                norm = polyline_bbox_and_bearing(pts)
                if norm is None:
                    continue
                npts, (min_lat, min_lon, max_lat, max_lon), brg = norm
                if not point_in_bbox((min_lat + max_lat) * 0.5, (min_lon + max_lon) * 0.5, region.bbox, pad_deg=0.0):
                    continue
                extra = {
                    "lane_count_scope": scope,
                    "total_lanes": total_l,
                    "directional_lanes": verified_dir_through,
                    "counter_peak_lanes": _to_int(row.get("counter_peak_lanes")),
                    "facility_type": fac or None,
                    "f_system": str(row.get("f_system") or "").strip() or None,
                }
                batch.append((
                    stats.dataset_id, f"{r_id or stats.records_downloaded}#{offset}_{idx}", pub_dt,
                    r_name, r_id, r_id.upper() if r_id else None,
                    str(row.get("f_system") or "") or None, "hpms_arterial", 0,
                    1 if is_oneway else 0, "FT" if is_oneway else "BOTH", None, brg, None, None,
                    spd, verified_dir_through, None, None, None, None,
                    encode_polyline6(npts), min_lat, min_lon, max_lat, max_lon, 0.82,
                    json.dumps(extra, separators=(",", ":")),
                ))
                added += 1
            if added > 0:
                stats.records_accepted += 1
            else:
                stats.records_rejected += 1
                _bump(reasons, "outside_region_bbox")
        offset += len(rows)
        if len(rows) < page_size:
            break

    if latest_year >= 2000:
        stats.source_pub_date = f"{latest_year}-01-01"
    if batch:
        conn.executemany(
            """
            INSERT INTO road_segments(
                dataset_id, source_record_id, source_pub_date, road_name, route_ref, road_identifier,
                functional_class, highway_type, is_ramp, is_divided, oneway, travel_direction,
                bearing_deg, z_level_start, z_level_end, speed_limit_mph, through_lanes, turn_lanes,
                surface, aadt, restrictions_json, polyline, min_lat, min_lon, max_lat, max_lon,
                confidence, attributes_json
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,
            batch,
        )
    record_dataset_stats(conn, stats)
    return stats

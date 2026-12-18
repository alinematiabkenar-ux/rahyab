#!/usr/bin/env python3
"""Authoritative Oregon official GIS ingestion (ODOT OTSDE, City of Eugene, Lane County/LCOG)."""
from __future__ import annotations

import json
import sqlite3
from pathlib import Path
from typing import Any

from arcgis_client import fetch_layer_metadata, format_arcgis_pub_date, iter_arcgis_features
from geo_utils import is_valid_wgs84_point, point_in_bbox, polyline_bbox_and_bearing, encode_polyline6
from regions import RegionSpec
from schema import DatasetIngestionStats, record_dataset_stats

ODOT_BASE = "https://gis.odot.state.or.us/arcgis1006/rest/services/agol/OTSDE_Resources/MapServer"
ODOT_TRANSGIS_BASE = "https://gis.odot.state.or.us/arcgis1006/rest/services/transgis/catalog/MapServer"
EUGENE_SIGNALS_URL = "https://services3.arcgis.com/F7NiRLGNbA2hh7gE/arcgis/rest/services/EugTrafficSignals/FeatureServer/0"
EUGENE_SPEEDS_URL = "https://services3.arcgis.com/F7NiRLGNbA2hh7gE/arcgis/rest/services/SSLSpeeds/FeatureServer/0"
LANE_SIGNALS_URL = "https://services5.arcgis.com/9s1YtFmLS0YTl10F/arcgis/rest/services/Lane_County_Traffic_Signals/FeatureServer/0"
LANE_ROADS_URL = "https://services5.arcgis.com/9s1YtFmLS0YTl10F/arcgis/rest/services/Lane_County_Road_Centerlines/FeatureServer/0"
LANE_RESTRICTIONS_URL = "https://lcmaps.lanecounty.org/arcgis/rest/services/LaneCountyMaps/RoadRestrictions/MapServer/0"


def _normalize_pub_date(raw: Any, fallback: str = "") -> str:
    """Normalize ODOT TransGIS MM/DD/YYYY or YYYY strings to ISO YYYY-MM-DD / YYYY."""
    s = _clean_str(raw)
    if not s:
        return fallback
    parts = s.split("/")
    if len(parts) == 3 and len(parts[2]) == 4:
        try:
            m, d, y = int(parts[0]), int(parts[1]), int(parts[2])
            if 1 <= m <= 12 and 1 <= d <= 31 and 1990 <= y <= 2100:
                return f"{y:04d}-{m:02d}-{d:02d}"
        except ValueError:
            pass
    return s


def _bump(reasons: dict[str, int], reason: str) -> None:
    reasons[reason] = reasons.get(reason, 0) + 1


def _clean_str(val: Any) -> str | None:
    if val is None:
        return None
    s = str(val).strip()
    if not s or s.lower() in {"none", "null", "n/a", "<null>"}:
        return None
    return s


def _clean_int(val: Any) -> int | None:
    if val is None:
        return None
    try:
        v = int(round(float(val)))
        return v
    except (TypeError, ValueError):
        return None


def _clean_float(val: Any) -> float | None:
    if val is None:
        return None
    try:
        return float(val)
    except (TypeError, ValueError):
        return None


def _normalize_oneway(raw: str | None) -> tuple[str | None, str | None]:
    if not raw:
        return None, None
    u = raw.strip().upper()
    if u in {"FT", "F", "1", "ONEWAY", "ONE_WAY"}:
        return "FT", "FT"
    if u in {"TF", "T", "-1"}:
        return "TF", "TF"
    if u in {"B", "BW", "BOTH", "2", "0"}:
        return "BOTH", "BOTH"
    if u in {"N", "NB", "S", "SB", "E", "EB", "W", "WB", "I", "D"}:
        return "FT", u
    return None, u


def _effective_bearing(polyline_brg: float | None, oneway: str | None) -> float | None:
    if polyline_brg is None:
        return None
    if oneway == "TF":
        return (polyline_brg + 180.0) % 360.0
    return polyline_brg


def _normalize_odot_hwy_ident(hwyname: str | None, hwynumb: Any, all_rte: str | None = None) -> str | None:
    if all_rte:
        first = all_rte.split(",")[0].strip()
        if first:
            return first.upper()
    num = _clean_str(hwynumb)
    name = _clean_str(hwyname)
    if name:
        return name.upper()
    if num:
        return f"OR-HWY-{num}"
    return None


def _insert_polyline_paths(
    conn: sqlite3.Connection,
    region: RegionSpec,
    dataset_id: str,
    paths: list[list[list[float]]],
    base_row: dict[str, Any],
    reasons: dict[str, int],
) -> int:
    inserted = 0
    for idx, path in enumerate(paths):
        lat_lon = [(pt[1], pt[0]) for pt in path if len(pt) >= 2]
        norm = polyline_bbox_and_bearing(lat_lon)
        if norm is None:
            _bump(reasons, "invalid_or_degenerate_geometry")
            continue
        pts, (min_lat, min_lon, max_lat, max_lon), raw_brg = norm
        mid_lat = (min_lat + max_lat) * 0.5
        mid_lon = (min_lon + max_lon) * 0.5
        if not point_in_bbox(mid_lat, mid_lon, region.bbox):
            _bump(reasons, "outside_region_bbox")
            continue
        oneway = base_row.get("oneway")
        eff_brg = _effective_bearing(raw_brg, oneway)
        rec_id = f"{base_row['source_record_id']}#{idx}" if len(paths) > 1 else base_row["source_record_id"]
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
                dataset_id,
                rec_id,
                base_row.get("source_pub_date"),
                base_row.get("road_name"),
                base_row.get("route_ref"),
                base_row.get("road_identifier"),
                base_row.get("functional_class"),
                base_row.get("highway_type"),
                int(base_row.get("is_ramp", 0)),
                base_row.get("is_divided"),
                oneway,
                base_row.get("travel_direction"),
                eff_brg,
                base_row.get("z_level_start"),
                base_row.get("z_level_end"),
                base_row.get("speed_limit_mph"),
                base_row.get("through_lanes"),
                base_row.get("turn_lanes"),
                base_row.get("surface"),
                base_row.get("aadt"),
                base_row.get("restrictions_json"),
                encode_polyline6(pts),
                min_lat,
                min_lon,
                max_lat,
                max_lon,
                float(base_row.get("confidence", 0.85)),
                base_row.get("attributes_json"),
            ),
        )
        inserted += 1
    return inserted


def ingest_oregon(
    conn: sqlite3.Connection,
    region: RegionSpec,
    cache_dir: Path | None = None,
    include_odot_fc: bool = True,
    include_odot_transgis: bool = True,
) -> list[DatasetIngestionStats]:
    all_stats: list[DatasetIngestionStats] = []
    all_stats.append(_ingest_odot_posted_speeds(conn, region, cache_dir))
    all_stats.append(_ingest_odot_signals(conn, region, cache_dir))
    all_stats.append(_ingest_odot_signed_routes(conn, region, cache_dir))
    all_stats.append(_ingest_odot_highway_connections(conn, region, cache_dir))
    all_stats.append(_ingest_odot_state_highways(conn, region, cache_dir))
    if include_odot_transgis:
        all_stats.append(_ingest_odot_transgis_state_lanes(conn, region, cache_dir))
        all_stats.append(_ingest_odot_transgis_non_state_lanes(conn, region, cache_dir))
        all_stats.append(_ingest_odot_transgis_turn_lanes(conn, region, 378, "left_turn_bay", "odot_transgis_left_turn_lanes", "ODOT TransGIS Left Turn Lanes (Layer 378)", cache_dir))
        all_stats.append(_ingest_odot_transgis_turn_lanes(conn, region, 379, "right_turn_bay", "odot_transgis_right_turn_lanes", "ODOT TransGIS Right Turn Lanes (Layer 379)", cache_dir))
    if include_odot_fc:
        all_stats.append(_ingest_odot_functional_class(conn, region, cache_dir))
    all_stats.append(_ingest_eugene_signals(conn, region, cache_dir))
    all_stats.append(_ingest_eugene_speeds(conn, region, cache_dir))
    all_stats.append(_ingest_lane_county_signals(conn, region, cache_dir))
    all_stats.append(_ingest_lane_county_roads(conn, region, cache_dir))
    all_stats.append(_ingest_lane_county_restrictions(conn, region, cache_dir))
    return all_stats


def _ingest_odot_posted_speeds(conn: sqlite3.Connection, region: RegionSpec, cache_dir: Path | None) -> DatasetIngestionStats:
    url = f"{ODOT_BASE}/4"
    meta = fetch_layer_metadata(url, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="odot_posted_speed_limits",
        source_agency="Oregon DOT (ODOT)",
        dataset_name="ODOT OTSDE Posted Speed Limits (Layer 4)",
        source_url=url,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / Oregon Open Data",
        attribution="Oregon Department of Transportation (ODOT OTSDE)",
        rejection_reasons=reasons,
    )
    fields = "OBJECTID,HWYNAME,HWYNUMB,ST_HWY_SFX,RDWY_ID,BEGMP,ENDMP,SPEED,VAR_SPD_ZN,LRM_KEY,EFFECTV_DT,GIS_PRC_DT"
    for feat in iter_arcgis_features(url, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        paths = (feat.get("geometry") or {}).get("paths") or []
        spd = _clean_int(attrs.get("SPEED"))
        if spd is None or spd < 5 or spd > 85:
            stats.records_rejected += 1
            _bump(reasons, "missing_or_invalid_speed")
            continue
        if not paths:
            stats.records_rejected += 1
            _bump(reasons, "missing_geometry")
            continue
        hwy_name = _clean_str(attrs.get("HWYNAME"))
        hwy_num = _clean_str(attrs.get("HWYNUMB"))
        ident = _normalize_odot_hwy_ident(hwy_name, hwy_num)
        pub_dt = format_arcgis_pub_date(meta, attrs.get("GIS_PRC_DT") or attrs.get("EFFECTV_DT"))
        extra = {
            "hwynumb": hwy_num,
            "rdwy_id": _clean_str(attrs.get("RDWY_ID")),
            "begmp": _clean_float(attrs.get("BEGMP")),
            "endmp": _clean_float(attrs.get("ENDMP")),
            "var_spd_zn": _clean_str(attrs.get("VAR_SPD_ZN")),
        }
        added = _insert_polyline_paths(
            conn,
            region,
            stats.dataset_id,
            paths,
            {
                "source_record_id": str(attrs.get("OBJECTID") or attrs.get("LRM_KEY") or stats.records_downloaded),
                "source_pub_date": pub_dt,
                "road_name": hwy_name,
                "route_ref": ident,
                "road_identifier": ident,
                "highway_type": "state_highway",
                "speed_limit_mph": spd,
                "confidence": 0.92,
                "attributes_json": json.dumps(extra, separators=(",", ":")),
            },
            reasons,
        )
        if added > 0:
            stats.records_accepted += 1
        else:
            stats.records_rejected += 1
    record_dataset_stats(conn, stats)
    return stats


def _ingest_odot_signals(conn: sqlite3.Connection, region: RegionSpec, cache_dir: Path | None) -> DatasetIngestionStats:
    url = f"{ODOT_BASE}/6"
    meta = fetch_layer_metadata(url, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="odot_traffic_signals",
        source_agency="Oregon DOT (ODOT)",
        dataset_name="ODOT OTSDE Traffic Signals (Layer 6)",
        source_url=url,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / Oregon Open Data",
        attribution="Oregon Department of Transportation (ODOT OTSDE)",
        rejection_reasons=reasons,
    )
    fields = "OBJECTID,TSSU_ID,ODOT_Owned,ODOT_Maintained,Location_Description,City_County,Type,Not_Yet_Built,HWYNUMB,MP,LAT,LONGTD,EFFECTV_DT,GIS_PRC_DT"
    for feat in iter_arcgis_features(url, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        not_built = _clean_str(attrs.get("Not_Yet_Built"))
        if not_built and not_built.upper() not in {"N", "NO", "FALSE", "0"}:
            stats.records_rejected += 1
            _bump(reasons, "not_yet_built")
            continue
        geom = feat.get("geometry") or {}
        lon = geom.get("x") if geom.get("x") is not None else attrs.get("LONGTD")
        lat = geom.get("y") if geom.get("y") is not None else attrs.get("LAT")
        if not is_valid_wgs84_point(lat, lon) or not point_in_bbox(float(lat), float(lon), region.bbox):
            stats.records_rejected += 1
            _bump(reasons, "invalid_or_outside_bbox")
            continue
        hwy_num = _clean_str(attrs.get("HWYNUMB"))
        ident = f"OR-HWY-{hwy_num}" if hwy_num else None
        pub_dt = format_arcgis_pub_date(meta, attrs.get("GIS_PRC_DT") or attrs.get("EFFECTV_DT"))
        extra = {
            "tssu_id": _clean_str(attrs.get("TSSU_ID")),
            "city_county": _clean_str(attrs.get("City_County")),
            "mp": _clean_float(attrs.get("MP")),
            "odot_owned": _clean_str(attrs.get("ODOT_Owned")),
        }
        conn.execute(
            """
            INSERT INTO traffic_signals(
                dataset_id, source_record_id, source_pub_date, lat, lon, location_desc,
                road_identifier, signal_type, control_type, travel_direction, direction_deg,
                is_ramp_terminal, is_verified_active, confidence, attributes_json
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                stats.dataset_id,
                str(attrs.get("OBJECTID") or attrs.get("TSSU_ID") or stats.records_downloaded),
                pub_dt,
                float(lat),
                float(lon),
                _clean_str(attrs.get("Location_Description")),
                ident,
                _clean_str(attrs.get("Type")) or "signal",
                "traffic_signal",
                None,
                None,
                0,
                1,
                0.93,
                json.dumps(extra, separators=(",", ":")),
            ),
        )
        stats.records_accepted += 1
    record_dataset_stats(conn, stats)
    return stats


def _ingest_odot_signed_routes(conn: sqlite3.Connection, region: RegionSpec, cache_dir: Path | None) -> DatasetIngestionStats:
    url = f"{ODOT_BASE}/13"
    meta = fetch_layer_metadata(url, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="odot_signed_routes",
        source_agency="Oregon DOT (ODOT)",
        dataset_name="ODOT OTSDE Signed Routes (Layer 13)",
        source_url=url,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / Oregon Open Data",
        attribution="Oregon Department of Transportation (ODOT OTSDE)",
        rejection_reasons=reasons,
    )
    fields = "OBJECTID,ALL_RTE,I_SIGN,US_SIGN_1,OR_SIGN_1,HWYNAME,HWYNUMB,ROAD_NAME,GIS_PRC_DT"
    for feat in iter_arcgis_features(url, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        paths = (feat.get("geometry") or {}).get("paths") or []
        if not paths:
            stats.records_rejected += 1
            _bump(reasons, "missing_geometry")
            continue
        all_rte = _clean_str(attrs.get("ALL_RTE"))
        hwy_name = _clean_str(attrs.get("HWYNAME"))
        road_name = _clean_str(attrs.get("ROAD_NAME")) or hwy_name
        ident = _normalize_odot_hwy_ident(hwy_name, attrs.get("HWYNUMB"), all_rte=all_rte)
        pub_dt = format_arcgis_pub_date(meta, attrs.get("GIS_PRC_DT"))
        added = _insert_polyline_paths(
            conn,
            region,
            stats.dataset_id,
            paths,
            {
                "source_record_id": str(attrs.get("OBJECTID") or stats.records_downloaded),
                "source_pub_date": pub_dt,
                "road_name": road_name,
                "route_ref": all_rte or ident,
                "road_identifier": ident,
                "highway_type": "signed_route",
                "confidence": 0.90,
                "attributes_json": json.dumps(
                    {
                        "i_sign": _clean_str(attrs.get("I_SIGN")),
                        "us_sign_1": _clean_str(attrs.get("US_SIGN_1")),
                        "or_sign_1": _clean_str(attrs.get("OR_SIGN_1")),
                    },
                    separators=(",", ":"),
                ),
            },
            reasons,
        )
        if added > 0:
            stats.records_accepted += 1
        else:
            stats.records_rejected += 1
    record_dataset_stats(conn, stats)
    return stats


def _ingest_odot_highway_connections(conn: sqlite3.Connection, region: RegionSpec, cache_dir: Path | None) -> DatasetIngestionStats:
    url = f"{ODOT_BASE}/14"
    meta = fetch_layer_metadata(url, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="odot_highway_connections",
        source_agency="Oregon DOT (ODOT)",
        dataset_name="ODOT OTSDE Highway Connections & Ramps (Layer 14)",
        source_url=url,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / Oregon Open Data",
        attribution="Oregon Department of Transportation (ODOT OTSDE)",
        rejection_reasons=reasons,
    )
    fields = "OBJECTID,HWYNAME,HWYNUMB,RDWY_TYP,BEGMP,ENDMP,HWY_SEG_ID,GIS_PRC_DT"
    for feat in iter_arcgis_features(url, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        paths = (feat.get("geometry") or {}).get("paths") or []
        if not paths:
            stats.records_rejected += 1
            _bump(reasons, "missing_geometry")
            continue
        hwy_name = _clean_str(attrs.get("HWYNAME"))
        hwy_num = _clean_str(attrs.get("HWYNUMB"))
        ident = _normalize_odot_hwy_ident(hwy_name, hwy_num)
        pub_dt = format_arcgis_pub_date(meta, attrs.get("GIS_PRC_DT"))
        rdwy_typ = _clean_str(attrs.get("RDWY_TYP")) or "con"

        added = _insert_polyline_paths(
            conn,
            region,
            stats.dataset_id,
            paths,
            {
                "source_record_id": str(attrs.get("OBJECTID") or stats.records_downloaded),
                "source_pub_date": pub_dt,
                "road_name": hwy_name,
                "route_ref": ident,
                "road_identifier": ident,
                "highway_type": "ramp_connector",
                "is_ramp": 1,
                "oneway": "FT",
                "travel_direction": "FT",
                "confidence": 0.87,
                "attributes_json": json.dumps(
                    {
                        "rdwy_typ": rdwy_typ,
                        "hwy_seg_id": _clean_str(attrs.get("HWY_SEG_ID")),
                        "begmp": _clean_float(attrs.get("BEGMP")),
                        "endmp": _clean_float(attrs.get("ENDMP")),
                    },
                    separators=(",", ":"),
                ),
            },
            reasons,
        )
        # Also index connection anchor into highway_exits (exit_number strictly NULL as ODOT L14 has no exit numbers)
        first_path = paths[0]
        norm = polyline_bbox_and_bearing([(pt[1], pt[0]) for pt in first_path if len(pt) >= 2])
        if added > 0 and norm is not None:
            pts, _, brg = norm
            lat, lon = pts[0]
            conn.execute(
                """
                INSERT INTO highway_exits(
                    dataset_id, source_record_id, source_pub_date, lat, lon, road_identifier,
                    highway_name, highway_number, exit_number, connection_name, ramp_type,
                    milepoint, travel_direction, bearing_deg, polyline, confidence, attributes_json
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    stats.dataset_id,
                    str(attrs.get("OBJECTID") or stats.records_downloaded),
                    pub_dt,
                    lat,
                    lon,
                    ident,
                    hwy_name,
                    hwy_num,
                    None,
                    hwy_name,
                    rdwy_typ,
                    _clean_float(attrs.get("BEGMP")),
                    "FT",
                    brg,
                    encode_polyline6(pts),
                    0.87,
                    None,
                ),
            )
            stats.records_accepted += 1
        else:
            stats.records_rejected += 1
    record_dataset_stats(conn, stats)
    return stats


def _ingest_odot_state_highways(conn: sqlite3.Connection, region: RegionSpec, cache_dir: Path | None) -> DatasetIngestionStats:
    url = f"{ODOT_BASE}/15"
    meta = fetch_layer_metadata(url, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="odot_state_highways",
        source_agency="Oregon DOT (ODOT)",
        dataset_name="ODOT OTSDE State Highways (Layer 15)",
        source_url=url,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / Oregon Open Data",
        attribution="Oregon Department of Transportation (ODOT OTSDE)",
        rejection_reasons=reasons,
    )
    fields = "OBJECTID,HWYNAME,HWYNUMB,RDWY_ID,RDWY_TYP,BEGMP,ENDMP,GIS_PRC_DT"
    for feat in iter_arcgis_features(url, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        paths = (feat.get("geometry") or {}).get("paths") or []
        if not paths:
            stats.records_rejected += 1
            _bump(reasons, "missing_geometry")
            continue
        hwy_name = _clean_str(attrs.get("HWYNAME"))
        hwy_num = _clean_str(attrs.get("HWYNUMB"))
        ident = _normalize_odot_hwy_ident(hwy_name, hwy_num)
        rdwy_typ = _clean_str(attrs.get("RDWY_TYP"))
        is_ramp = 1 if (rdwy_typ and "con" in rdwy_typ.lower()) else 0
        pub_dt = format_arcgis_pub_date(meta, attrs.get("GIS_PRC_DT"))
        added = _insert_polyline_paths(
            conn,
            region,
            stats.dataset_id,
            paths,
            {
                "source_record_id": str(attrs.get("OBJECTID") or stats.records_downloaded),
                "source_pub_date": pub_dt,
                "road_name": hwy_name,
                "route_ref": ident,
                "road_identifier": ident,
                "highway_type": rdwy_typ or "state_highway",
                "is_ramp": is_ramp,
                "confidence": 0.88,
                "attributes_json": json.dumps(
                    {"rdwy_id": _clean_str(attrs.get("RDWY_ID")), "hwynumb": hwy_num},
                    separators=(",", ":"),
                ),
            },
            reasons,
        )
        if added > 0:
            stats.records_accepted += 1
        else:
            stats.records_rejected += 1
    record_dataset_stats(conn, stats)
    return stats


def _ingest_odot_functional_class(conn: sqlite3.Connection, region: RegionSpec, cache_dir: Path | None) -> DatasetIngestionStats:
    url = f"{ODOT_BASE}/12"
    meta = fetch_layer_metadata(url, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="odot_functional_classification",
        source_agency="Oregon DOT (ODOT)",
        dataset_name="ODOT OTSDE Federal Functional Classification (Layer 12)",
        source_url=url,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / Oregon Open Data",
        attribution="Oregon Department of Transportation (ODOT OTSDE)",
        rejection_reasons=reasons,
    )
    fields = "OBJECTID,HWYNAME,HWYNUMB,FC_CD,NEW_FC_CD,FC_TYPE,ROAD_NAME,JRSDCT,URBAN,GIS_PRC_DT"
    # Restrict to Arterials/Interstates/Freeways/Collectors (exclude purely unclassed local trails if empty)
    for feat in iter_arcgis_features(url, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        paths = (feat.get("geometry") or {}).get("paths") or []
        if not paths:
            stats.records_rejected += 1
            _bump(reasons, "missing_geometry")
            continue
        fc = _clean_str(attrs.get("NEW_FC_CD") or attrs.get("FC_CD") or attrs.get("FC_TYPE"))
        road_name = _clean_str(attrs.get("ROAD_NAME")) or _clean_str(attrs.get("HWYNAME"))
        ident = _normalize_odot_hwy_ident(attrs.get("HWYNAME"), attrs.get("HWYNUMB")) or (road_name.upper() if road_name else None)
        pub_dt = format_arcgis_pub_date(meta, attrs.get("GIS_PRC_DT"))
        added = _insert_polyline_paths(
            conn,
            region,
            stats.dataset_id,
            paths,
            {
                "source_record_id": str(attrs.get("OBJECTID") or stats.records_downloaded),
                "source_pub_date": pub_dt,
                "road_name": road_name,
                "route_ref": _normalize_odot_hwy_ident(attrs.get("HWYNAME"), attrs.get("HWYNUMB")),
                "road_identifier": ident,
                "functional_class": fc,
                "highway_type": _clean_str(attrs.get("FC_TYPE")),
                "confidence": 0.84,
                "attributes_json": json.dumps(
                    {"jrsdct": _clean_str(attrs.get("JRSDCT")), "urban": _clean_str(attrs.get("URBAN"))},
                    separators=(",", ":"),
                ),
            },
            reasons,
        )
        if added > 0:
            stats.records_accepted += 1
        else:
            stats.records_rejected += 1
    record_dataset_stats(conn, stats)
    return stats


def _ingest_eugene_signals(conn: sqlite3.Connection, region: RegionSpec, cache_dir: Path | None) -> DatasetIngestionStats:
    meta = fetch_layer_metadata(EUGENE_SIGNALS_URL, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="eugene_traffic_signals",
        source_agency="City of Eugene",
        dataset_name="City of Eugene Traffic Signals",
        source_url=EUGENE_SIGNALS_URL,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / City of Eugene Open Data",
        attribution="City of Eugene Public Works",
        rejection_reasons=reasons,
    )
    fields = "OBJECTID,IntersectionNo,Location,FixtureType,SignalOperationType,AUDIBLE,owner,Offline,last_edited_date"
    for feat in iter_arcgis_features(EUGENE_SIGNALS_URL, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        offline = _clean_str(attrs.get("Offline"))
        if offline and offline.upper() in {"Y", "YES", "TRUE", "1", "OFFLINE"}:
            stats.records_rejected += 1
            _bump(reasons, "offline_signal")
            continue
        geom = feat.get("geometry") or {}
        lon, lat = geom.get("x"), geom.get("y")
        if not is_valid_wgs84_point(lat, lon) or not point_in_bbox(float(lat), float(lon), region.bbox):
            stats.records_rejected += 1
            _bump(reasons, "invalid_or_outside_bbox")
            continue
        loc = _clean_str(attrs.get("Location"))
        pub_dt = format_arcgis_pub_date(meta, attrs.get("last_edited_date"))
        conn.execute(
            """
            INSERT INTO traffic_signals(
                dataset_id, source_record_id, source_pub_date, lat, lon, location_desc,
                road_identifier, signal_type, control_type, travel_direction, direction_deg,
                is_ramp_terminal, is_verified_active, confidence, attributes_json
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                stats.dataset_id,
                str(attrs.get("OBJECTID") or attrs.get("IntersectionNo") or stats.records_downloaded),
                pub_dt,
                float(lat),
                float(lon),
                loc,
                loc.upper() if loc else None,
                _clean_str(attrs.get("FixtureType")) or "Signal",
                _clean_str(attrs.get("SignalOperationType")) or "traffic_signal",
                None,
                None,
                0,
                1,
                0.95,
                json.dumps(
                    {
                        "intersection_no": _clean_str(attrs.get("IntersectionNo")),
                        "owner": _clean_str(attrs.get("owner")),
                        "audible": _clean_str(attrs.get("AUDIBLE")),
                    },
                    separators=(",", ":"),
                ),
            ),
        )
        stats.records_accepted += 1
    record_dataset_stats(conn, stats)
    return stats


def _ingest_eugene_speeds(conn: sqlite3.Connection, region: RegionSpec, cache_dir: Path | None) -> DatasetIngestionStats:
    meta = fetch_layer_metadata(EUGENE_SPEEDS_URL, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="eugene_ssl_speeds",
        source_agency="City of Eugene",
        dataset_name="City of Eugene Street Speed Limits (SSLSpeeds)",
        source_url=EUGENE_SPEEDS_URL,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / City of Eugene Open Data",
        attribution="City of Eugene Public Works",
        rejection_reasons=reasons,
    )
    fields = (
        "OBJECTID,SEG_ID,AIRSNAME,SPEED,AIRSSPEED,ONEWAY,TRAFFLOW,FCLASS,PAVED,"
        "F_ZLEV,T_ZLEV,Average_Daily_Segment_Traffic__StL_Volume_"
    )
    for feat in iter_arcgis_features(EUGENE_SPEEDS_URL, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        paths = (feat.get("geometry") or {}).get("paths") or []
        if not paths:
            stats.records_rejected += 1
            _bump(reasons, "missing_geometry")
            continue
        spd = _clean_int(attrs.get("SPEED") if attrs.get("SPEED") is not None else attrs.get("AIRSSPEED"))
        if spd is not None and (spd < 5 or spd > 80):
            spd = None
        name = _clean_str(attrs.get("AIRSNAME"))
        oneway, travel_dir = _normalize_oneway(_clean_str(attrs.get("ONEWAY") or attrs.get("TRAFFLOW")))
        fclass = _clean_str(attrs.get("FCLASS"))
        is_ramp = 1 if (fclass and "ramp" in fclass.lower()) else 0
        added = _insert_polyline_paths(
            conn,
            region,
            stats.dataset_id,
            paths,
            {
                "source_record_id": str(attrs.get("SEG_ID") or attrs.get("OBJECTID") or stats.records_downloaded),
                "source_pub_date": stats.source_pub_date,
                "road_name": name,
                "road_identifier": name.upper() if name else None,
                "functional_class": fclass,
                "highway_type": fclass,
                "is_ramp": is_ramp,
                "oneway": oneway,
                "travel_direction": travel_dir,
                "z_level_start": _clean_int(attrs.get("F_ZLEV")),
                "z_level_end": _clean_int(attrs.get("T_ZLEV")),
                "speed_limit_mph": spd,
                "surface": _clean_str(attrs.get("PAVED")),
                "aadt": _clean_int(attrs.get("Average_Daily_Segment_Traffic__StL_Volume_")),
                "confidence": 0.94,
            },
            reasons,
        )
        if added > 0:
            stats.records_accepted += 1
        else:
            stats.records_rejected += 1
    record_dataset_stats(conn, stats)
    return stats


def _ingest_lane_county_signals(conn: sqlite3.Connection, region: RegionSpec, cache_dir: Path | None) -> DatasetIngestionStats:
    meta = fetch_layer_metadata(LANE_SIGNALS_URL, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="lcog_lane_county_signals",
        source_agency="Lane County / LCOG",
        dataset_name="Lane County & Springfield Traffic Signals (LCOG)",
        source_url=LANE_SIGNALS_URL,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / Lane Council of Governments",
        attribution="Lane Council of Governments (LCOG) / Lane County",
        rejection_reasons=reasons,
    )
    fields = "FID,id,street,source"
    for feat in iter_arcgis_features(LANE_SIGNALS_URL, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        geom = feat.get("geometry") or {}
        lon, lat = geom.get("x"), geom.get("y")
        if not is_valid_wgs84_point(lat, lon) or not point_in_bbox(float(lat), float(lon), region.bbox):
            stats.records_rejected += 1
            _bump(reasons, "invalid_or_outside_bbox")
            continue
        street = _clean_str(attrs.get("street"))
        src = _clean_str(attrs.get("source"))
        conn.execute(
            """
            INSERT INTO traffic_signals(
                dataset_id, source_record_id, source_pub_date, lat, lon, location_desc,
                road_identifier, signal_type, control_type, travel_direction, direction_deg,
                is_ramp_terminal, is_verified_active, confidence, attributes_json
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                stats.dataset_id,
                str(attrs.get("FID") or attrs.get("id") or stats.records_downloaded),
                stats.source_pub_date,
                float(lat),
                float(lon),
                street,
                street.upper() if street else None,
                "signal",
                "traffic_signal",
                None,
                None,
                0,
                1,
                0.90,
                json.dumps({"maintainer_source": src}, separators=(",", ":")) if src else None,
            ),
        )
        stats.records_accepted += 1
    record_dataset_stats(conn, stats)
    return stats


def _ingest_lane_county_roads(conn: sqlite3.Connection, region: RegionSpec, cache_dir: Path | None) -> DatasetIngestionStats:
    meta = fetch_layer_metadata(LANE_ROADS_URL, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="lcog_lane_county_roads",
        source_agency="Lane County / LCOG",
        dataset_name="Lane County Road Centerlines (Eugene, Springfield, County)",
        source_url=LANE_ROADS_URL,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / Lane Council of Governments",
        attribution="Lane Council of Governments (LCOG) / Lane County",
        rejection_reasons=reasons,
    )
    fields = "FID,seg_id,eugid,sprid,airsname,rlidname,speed,one_way,fclass,fed_class,paved,owner,maint,ugbcity,f_zlev,t_zlev"
    for feat in iter_arcgis_features(LANE_ROADS_URL, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        paths = (feat.get("geometry") or {}).get("paths") or []
        if not paths:
            stats.records_rejected += 1
            _bump(reasons, "missing_geometry")
            continue
        spd = _clean_int(attrs.get("speed"))
        if spd is not None and (spd < 5 or spd > 80):
            spd = None
        name = _clean_str(attrs.get("airsname")) or _clean_str(attrs.get("rlidname"))
        oneway, travel_dir = _normalize_oneway(_clean_str(attrs.get("one_way")))
        fclass = _clean_str(attrs.get("fed_class") or attrs.get("fclass"))
        is_ramp = 1 if (fclass and "ramp" in fclass.lower()) else 0
        added = _insert_polyline_paths(
            conn,
            region,
            stats.dataset_id,
            paths,
            {
                "source_record_id": str(attrs.get("seg_id") or attrs.get("FID") or stats.records_downloaded),
                "source_pub_date": stats.source_pub_date,
                "road_name": name,
                "road_identifier": name.upper() if name else None,
                "functional_class": fclass,
                "highway_type": _clean_str(attrs.get("fclass")),
                "is_ramp": is_ramp,
                "oneway": oneway,
                "travel_direction": travel_dir,
                "z_level_start": _clean_int(attrs.get("f_zlev")),
                "z_level_end": _clean_int(attrs.get("t_zlev")),
                "speed_limit_mph": spd,
                "surface": _clean_str(attrs.get("paved")),
                "confidence": 0.90,
                "attributes_json": json.dumps(
                    {
                        "ugbcity": _clean_str(attrs.get("ugbcity")),
                        "owner": _clean_str(attrs.get("owner")),
                        "sprid": _clean_int(attrs.get("sprid")),
                        "eugid": _clean_int(attrs.get("eugid")),
                    },
                    separators=(",", ":"),
                ),
            },
            reasons,
        )
        if added > 0:
            stats.records_accepted += 1
        else:
            stats.records_rejected += 1
    record_dataset_stats(conn, stats)
    return stats


def _ingest_lane_county_restrictions(conn: sqlite3.Connection, region: RegionSpec, cache_dir: Path | None) -> DatasetIngestionStats:
    meta = fetch_layer_metadata(LANE_RESTRICTIONS_URL, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="lane_county_road_restrictions",
        source_agency="Lane County",
        dataset_name="Lane County Bridge & Road Restrictions",
        source_url=LANE_RESTRICTIONS_URL,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / Lane County",
        attribution="Lane County Public Works",
        rejection_reasons=reasons,
    )
    fields = "OBJECTID,ROADID,NAME,CATEGORY,HEIGHT,WEIGHT,WIDTH,ONELANE,COMMENTS"
    for feat in iter_arcgis_features(LANE_RESTRICTIONS_URL, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        geom = feat.get("geometry") or {}
        lon, lat = geom.get("x"), geom.get("y")
        if not is_valid_wgs84_point(lat, lon) or not point_in_bbox(float(lat), float(lon), region.bbox):
            stats.records_rejected += 1
            _bump(reasons, "invalid_or_outside_bbox")
            continue
        name = _clean_str(attrs.get("NAME"))
        onelane = _clean_str(attrs.get("ONELANE"))
        is_one_lane = 1 if (onelane and onelane.upper() in {"Y", "YES", "1", "TRUE"}) else 0
        # Lane County fields store imperial feet / US tons; convert feet->meters cleanly when positive
        h_ft = _clean_float(attrs.get("HEIGHT"))
        w_ft = _clean_float(attrs.get("WIDTH"))
        wt = _clean_float(attrs.get("WEIGHT"))
        h_m = round(h_ft * 0.3048, 2) if (h_ft is not None and h_ft > 0) else None
        w_m = round(w_ft * 0.3048, 2) if (w_ft is not None and w_ft > 0) else None
        wt_t = round(wt, 2) if (wt is not None and wt > 0) else None
        conn.execute(
            """
            INSERT INTO road_restrictions(
                dataset_id, source_record_id, source_pub_date, lat, lon, road_identifier,
                category, max_height_meters, max_weight_tons, max_width_meters,
                is_one_lane, description, confidence, attributes_json
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                stats.dataset_id,
                str(attrs.get("OBJECTID") or stats.records_downloaded),
                stats.source_pub_date,
                float(lat),
                float(lon),
                name.upper() if name else _clean_str(attrs.get("ROADID")),
                _clean_str(attrs.get("CATEGORY")),
                h_m,
                wt_t,
                w_m,
                is_one_lane,
                _clean_str(attrs.get("COMMENTS")) or name,
                0.88,
                None,
            ),
        )
        stats.records_accepted += 1
    record_dataset_stats(conn, stats)
    return stats


def _is_lrm_divided_or_oneway(
    rdwy_id: str | None,
    sfx: str | None,
    begmp: float | None,
    endmp: float | None,
    rdwy2_intervals: dict[tuple[str, str], list[tuple[float, float]]],
    hwy_key: tuple[str, str],
) -> bool:
    """Return True strictly when ODOT L126 feature represents a single directional carriageway."""
    if rdwy_id == "2":
        return True
    # Non-'00' suffix identifies ramp connectors / frontage roads / couplet branches
    if sfx and sfx != "00":
        return True
    if begmp is None or endmp is None:
        return False
    lo, hi = (begmp, endmp) if begmp <= endmp else (endmp, begmp)
    for b2, e2 in rdwy2_intervals.get(hwy_key, ()):
        if lo < e2 and hi > b2:
            return True
    return False


def _ingest_odot_transgis_state_lanes(
    conn: sqlite3.Connection,
    region: RegionSpec,
    cache_dir: Path | None,
) -> DatasetIngestionStats:
    url = f"{ODOT_TRANSGIS_BASE}/126"
    meta = fetch_layer_metadata(url, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="odot_transgis_state_lanes",
        source_agency="Oregon DOT (ODOT)",
        dataset_name="ODOT TransGIS Number of Lanes - State Highways (Layer 126)",
        source_url=url,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / Oregon Open Data",
        attribution="Oregon Department of Transportation (ODOT TransGIS)",
        rejection_reasons=reasons,
    )
    fields = "OBJECTID,HWYNAME,HWYNUMB,ST_HWY_SFX,RDWY_ID,MLGE_TYP,OVLP_CD,BEGMP,ENDMP,NO_LANES,LRM_KEY,LRS_KEY,EFFECTV_DT,GIS_PRC_DT"
    features = list(iter_arcgis_features(url, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir))

    # Pass 1: index all RDWY_ID='2' milepoint intervals so we distinguish divided directional carriageways
    # from undivided two-way total lane counts without ever dividing two-way totals by 2.
    rdwy2_intervals: dict[tuple[str, str], list[tuple[float, float]]] = {}
    for feat in features:
        attrs = feat.get("attributes") or {}
        if _clean_str(attrs.get("RDWY_ID")) == "2":
            key = (_clean_str(attrs.get("HWYNUMB")) or "", _clean_str(attrs.get("ST_HWY_SFX")) or "00")
            b, e = _clean_float(attrs.get("BEGMP")), _clean_float(attrs.get("ENDMP"))
            if b is not None and e is not None:
                rdwy2_intervals.setdefault(key, []).append((min(b, e), max(b, e)))

    latest_pub = stats.source_pub_date
    for feat in features:
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        paths = (feat.get("geometry") or {}).get("paths") or []
        if not paths:
            stats.records_rejected += 1
            _bump(reasons, "missing_geometry")
            continue
        no_lanes = _clean_int(attrs.get("NO_LANES"))
        if no_lanes is None or no_lanes < 1 or no_lanes > 16:
            stats.records_rejected += 1
            _bump(reasons, "missing_or_invalid_lane_count")
            continue

        hwy_name = _clean_str(attrs.get("HWYNAME"))
        hwy_num = _clean_str(attrs.get("HWYNUMB"))
        sfx = _clean_str(attrs.get("ST_HWY_SFX")) or "00"
        rdwy_id = _clean_str(attrs.get("RDWY_ID"))
        lrm_key = _clean_str(attrs.get("LRM_KEY"))
        begmp = _clean_float(attrs.get("BEGMP"))
        endmp = _clean_float(attrs.get("ENDMP"))
        is_ramp = 1 if (sfx != "00" or (hwy_name and "CONN" in hwy_name.upper())) else 0
        is_dir = _is_lrm_divided_or_oneway(rdwy_id, sfx, begmp, endmp, rdwy2_intervals, (hwy_num or "", sfx))

        # Only populate `through_lanes` when verified directional (one carriageway or ramp/connector).
        # For undivided two-way segments, preserve `total_lanes` in attributes_json with through_lanes=NULL!
        if is_dir:
            lane_count_scope = "directional_carriageway"
            verified_through = no_lanes
            dir_lanes = no_lanes
            oneway = "FT"
            travel_dir = "D" if (lrm_key and len(lrm_key) >= 6 and lrm_key[5:6].upper() == "D") else "I"
            is_divided = 1
        else:
            lane_count_scope = "total_two_way"
            verified_through = None
            dir_lanes = None
            oneway = "BOTH"
            travel_dir = "BOTH"
            is_divided = 0

        pub_dt = _normalize_pub_date(attrs.get("GIS_PRC_DT") or attrs.get("EFFECTV_DT"), stats.source_pub_date)
        if pub_dt > latest_pub:
            latest_pub = pub_dt
        ident = _normalize_odot_hwy_ident(hwy_name, hwy_num)
        extra = {
            "lane_count_scope": lane_count_scope,
            "total_lanes": no_lanes,
            "directional_lanes": dir_lanes,
            "lane_role": "ramp_travel" if is_ramp else "travel_lanes",
            "hwynumb": hwy_num,
            "st_hwy_sfx": sfx,
            "rdwy_id": rdwy_id,
            "lrm_key": lrm_key,
            "begmp": begmp,
            "endmp": endmp,
        }
        added = _insert_polyline_paths(
            conn,
            region,
            stats.dataset_id,
            paths,
            {
                "source_record_id": str(attrs.get("OBJECTID") or stats.records_downloaded),
                "source_pub_date": pub_dt,
                "road_name": hwy_name,
                "route_ref": ident,
                "road_identifier": ident,
                "highway_type": "ramp_connector" if is_ramp else "state_highway",
                "is_ramp": is_ramp,
                "is_divided": is_divided,
                "oneway": oneway,
                "travel_direction": travel_dir,
                "through_lanes": verified_through,
                "turn_lanes": None,
                "confidence": 0.94 if is_dir else 0.88,
                "attributes_json": json.dumps(extra, separators=(",", ":")),
            },
            reasons,
        )
        if added > 0:
            stats.records_accepted += 1
        else:
            stats.records_rejected += 1
    if latest_pub:
        stats.source_pub_date = latest_pub
    record_dataset_stats(conn, stats)
    return stats


def _ingest_odot_transgis_non_state_lanes(
    conn: sqlite3.Connection,
    region: RegionSpec,
    cache_dir: Path | None,
) -> DatasetIngestionStats:
    url = f"{ODOT_TRANSGIS_BASE}/347"
    meta = fetch_layer_metadata(url, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="odot_transgis_non_state_lanes",
        source_agency="Oregon DOT (ODOT)",
        dataset_name="ODOT TransGIS Number of Lanes - Non-State (Layer 347)",
        source_url=url,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / Oregon Open Data",
        attribution="Oregon Department of Transportation (ODOT TransGIS)",
        rejection_reasons=reasons,
    )
    fields = "OBJECTID,LRM_KEY,BEGMP,ENDMP,NO_LANES,EFFECTV_DT,GIS_PRC_DT"
    latest_pub = stats.source_pub_date
    for feat in iter_arcgis_features(url, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        paths = (feat.get("geometry") or {}).get("paths") or []
        if not paths:
            stats.records_rejected += 1
            _bump(reasons, "missing_geometry")
            continue
        no_lanes = _clean_int(attrs.get("NO_LANES"))
        if no_lanes is None or no_lanes < 1 or no_lanes > 16:
            stats.records_rejected += 1
            _bump(reasons, "missing_or_invalid_lane_count")
            continue
        pub_dt = _normalize_pub_date(attrs.get("GIS_PRC_DT") or attrs.get("EFFECTV_DT"), stats.source_pub_date)
        if pub_dt > latest_pub:
            latest_pub = pub_dt
        lrm_key = _clean_str(attrs.get("LRM_KEY"))
        extra = {
            "lane_count_scope": "non_state_total",
            "total_lanes": no_lanes,
            "directional_lanes": None,
            "lrm_key": lrm_key,
            "begmp": _clean_float(attrs.get("BEGMP")),
            "endmp": _clean_float(attrs.get("ENDMP")),
        }
        added = _insert_polyline_paths(
            conn,
            region,
            stats.dataset_id,
            paths,
            {
                "source_record_id": str(attrs.get("OBJECTID") or lrm_key or stats.records_downloaded),
                "source_pub_date": pub_dt,
                "road_name": None,
                "road_identifier": lrm_key,
                "highway_type": "non_state_road",
                "through_lanes": None,  # Total road lanes only; never divide by 2!
                "turn_lanes": None,
                "confidence": 0.85,
                "attributes_json": json.dumps(extra, separators=(",", ":")),
            },
            reasons,
        )
        if added > 0:
            stats.records_accepted += 1
        else:
            stats.records_rejected += 1
    if latest_pub:
        stats.source_pub_date = latest_pub
    record_dataset_stats(conn, stats)
    return stats


def _ingest_odot_transgis_turn_lanes(
    conn: sqlite3.Connection,
    region: RegionSpec,
    layer_id: int,
    lane_role: str,
    dataset_id: str,
    dataset_name: str,
    cache_dir: Path | None,
) -> DatasetIngestionStats:
    url = f"{ODOT_TRANSGIS_BASE}/{layer_id}"
    meta = fetch_layer_metadata(url, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id=dataset_id,
        source_agency="Oregon DOT (ODOT)",
        dataset_name=dataset_name,
        source_url=url,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / Oregon Open Data",
        attribution="Oregon Department of Transportation (ODOT TransGIS)",
        rejection_reasons=reasons,
    )
    fields = "OBJECTID,HWYNAME,HWYNUMB,ST_HWY_SFX,RDWY_ID,BEGMP,ENDMP,SURF_CD,LN_WD_FT,LRM_KEY,EFFECTV_DT,GIS_PRC_DT"
    latest_pub = stats.source_pub_date
    for feat in iter_arcgis_features(url, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        paths = (feat.get("geometry") or {}).get("paths") or []
        if not paths:
            stats.records_rejected += 1
            _bump(reasons, "missing_geometry")
            continue
        hwy_name = _clean_str(attrs.get("HWYNAME"))
        hwy_num = _clean_str(attrs.get("HWYNUMB"))
        sfx = _clean_str(attrs.get("ST_HWY_SFX")) or "00"
        ident = _normalize_odot_hwy_ident(hwy_name, hwy_num)
        pub_dt = _normalize_pub_date(attrs.get("GIS_PRC_DT") or attrs.get("EFFECTV_DT"), stats.source_pub_date)
        if pub_dt > latest_pub:
            latest_pub = pub_dt
        extra = {
            "lane_count_scope": "turn_bay",
            "lane_role": lane_role,
            "left_turn_lanes": 1 if lane_role == "left_turn_bay" else 0,
            "right_turn_lanes": 1 if lane_role == "right_turn_bay" else 0,
            "turn_lane_width_ft": _clean_int(attrs.get("LN_WD_FT")),
            "surface_code": _clean_str(attrs.get("SURF_CD")),
            "hwynumb": hwy_num,
            "st_hwy_sfx": sfx,
            "rdwy_id": _clean_str(attrs.get("RDWY_ID")),
            "lrm_key": _clean_str(attrs.get("LRM_KEY")),
            "begmp": _clean_float(attrs.get("BEGMP")),
            "endmp": _clean_float(attrs.get("ENDMP")),
        }
        added = _insert_polyline_paths(
            conn,
            region,
            stats.dataset_id,
            paths,
            {
                "source_record_id": str(attrs.get("OBJECTID") or stats.records_downloaded),
                "source_pub_date": pub_dt,
                "road_name": hwy_name,
                "route_ref": ident,
                "road_identifier": ident,
                "highway_type": lane_role,
                "is_ramp": 1 if sfx != "00" else 0,
                "through_lanes": None,
                "turn_lanes": None,  # Never fabricate full intersection turn:lanes string from turn-bay width!
                "confidence": 0.92,
                "attributes_json": json.dumps(extra, separators=(",", ":")),
            },
            reasons,
        )
        if added > 0:
            stats.records_accepted += 1
        else:
            stats.records_rejected += 1
    if latest_pub:
        stats.source_pub_date = latest_pub
    record_dataset_stats(conn, stats)
    return stats

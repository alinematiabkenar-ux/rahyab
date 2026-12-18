#!/usr/bin/env python3
"""Authoritative California (Caltrans) GIS ingestion for ca-north and ca-south."""
from __future__ import annotations

import json
import sqlite3
from pathlib import Path
from typing import Any

from arcgis_client import fetch_layer_metadata, format_arcgis_pub_date, iter_arcgis_features
from geo_utils import is_valid_wgs84_point, point_in_bbox
from regions import RegionSpec
from schema import DatasetIngestionStats, record_dataset_stats
from sources_oregon import _bump, _clean_int, _clean_str, _insert_polyline_paths

CALTRANS_INTERSECTIONS_URL = "https://caltrans-gis.dot.ca.gov/arcgis/rest/services/CHhighway/State_Highway_System_Intersection/MapServer/0"
CALTRANS_TRUCK_NET_URL = "https://caltrans-gis.dot.ca.gov/arcgis/rest/services/CHhighway/Truck_Network/MapServer/0"
CALTRANS_NHS_URL = "https://caltrans-gis.dot.ca.gov/arcgis/rest/services/CHhighway/National_Highway_System/MapServer/0"


def _caltrans_route_ident(attrs: dict[str, Any]) -> str | None:
    rt = _clean_str(attrs.get("Route"))
    if rt:
        return f"CA-{rt}"
    return None


def ingest_california(
    conn: sqlite3.Connection,
    region: RegionSpec,
    cache_dir: Path | None = None,
) -> list[DatasetIngestionStats]:
    all_stats: list[DatasetIngestionStats] = []
    all_stats.append(_ingest_caltrans_intersections(conn, region, cache_dir))
    all_stats.append(_ingest_caltrans_nhs(conn, region, cache_dir))
    all_stats.append(_ingest_caltrans_truck_network(conn, region, cache_dir))
    return all_stats


def _ingest_caltrans_intersections(
    conn: sqlite3.Connection,
    region: RegionSpec,
    cache_dir: Path | None,
) -> DatasetIngestionStats:
    meta = fetch_layer_metadata(CALTRANS_INTERSECTIONS_URL, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="caltrans_shs_intersections",
        source_agency="Caltrans (California DOT)",
        dataset_name="Caltrans State Highway System Signalized Intersections & Ramp Terminals",
        source_url=CALTRANS_INTERSECTIONS_URL,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / California State Geoportal",
        attribution="California Department of Transportation (Caltrans)",
        rejection_reasons=reasons,
    )
    fields = (
        "OBJECTID,Route,County,Intersection_Control,Ramp_Terminal_Ind,"
        "Major_StreetName,Minor_StreetName,Major_Total_Num_Lanes,"
        "Major_Left_Channel,Major_Right_Channel_Ind,InventoryItemStartDate"
    )
    for feat in iter_arcgis_features(CALTRANS_INTERSECTIONS_URL, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        ctrl = (_clean_str(attrs.get("Intersection_Control")) or "").upper()
        ramp_ind = (_clean_str(attrs.get("Ramp_Terminal_Ind")) or "").upper()
        # Keep only signalized intersections ('S' or 'SIGNAL...')
        if not (ctrl.startswith("S") or "SIGNAL" in ctrl):
            stats.records_rejected += 1
            _bump(reasons, "unsignalized_intersection")
            continue
        geom = feat.get("geometry") or {}
        lon, lat = geom.get("x"), geom.get("y")
        if not is_valid_wgs84_point(lat, lon) or not point_in_bbox(float(lat), float(lon), region.bbox, pad_deg=0.0):
            stats.records_rejected += 1
            _bump(reasons, "invalid_or_outside_region_bbox")
            continue
        major = _clean_str(attrs.get("Major_StreetName"))
        minor = _clean_str(attrs.get("Minor_StreetName"))
        desc = f"{major} & {minor}" if (major and minor) else (major or minor)
        ident = _caltrans_route_ident(attrs) or (major.upper() if major else None)
        is_ramp_term = 1 if ramp_ind in {"Y", "YES", "1", "TRUE"} else 0
        pub_dt = format_arcgis_pub_date(meta, attrs.get("InventoryItemStartDate"))
        extra = {
            "county": _clean_str(attrs.get("County")),
            "major_total_lanes": _clean_int(attrs.get("Major_Total_Num_Lanes")),
            "left_channel": _clean_str(attrs.get("Major_Left_Channel")),
            "right_channel": _clean_str(attrs.get("Major_Right_Channel_Ind")),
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
                str(attrs.get("OBJECTID") or stats.records_downloaded),
                pub_dt,
                float(lat),
                float(lon),
                desc,
                ident,
                "signal",
                ctrl,
                None,
                None,
                is_ramp_term,
                1,
                0.93,
                json.dumps(extra, separators=(",", ":")),
            ),
        )
        stats.records_accepted += 1
    record_dataset_stats(conn, stats)
    return stats


def _ingest_caltrans_nhs(
    conn: sqlite3.Connection,
    region: RegionSpec,
    cache_dir: Path | None,
) -> DatasetIngestionStats:
    meta = fetch_layer_metadata(CALTRANS_NHS_URL, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="caltrans_nhs",
        source_agency="Caltrans (California DOT)",
        dataset_name="Caltrans National Highway System Segments",
        source_url=CALTRANS_NHS_URL,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / California State Geoportal",
        attribution="California Department of Transportation (Caltrans)",
        rejection_reasons=reasons,
    )
    field_names = {f.get("name") for f in (meta.get("fields") or []) if f.get("name")}
    wanted = [f for f in ("OBJECTID", "Route", "RouteS", "County", "NHS_TYPE", "F_SYSTEM", "FACILITY_T", "THROUGH_LA", "SPEED_LIMI") if f in field_names]
    out_fields = ",".join(wanted) if wanted else "*"

    for feat in iter_arcgis_features(CALTRANS_NHS_URL, out_fields=out_fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        paths = (feat.get("geometry") or {}).get("paths") or []
        if not paths:
            stats.records_rejected += 1
            _bump(reasons, "missing_geometry")
            continue
        ident = _caltrans_route_ident(attrs) or _clean_str(attrs.get("RouteS"))
        spd = _clean_int(attrs.get("SPEED_LIMI"))
        if spd is not None and (spd < 5 or spd > 80):
            spd = None
        lanes = _clean_int(attrs.get("THROUGH_LA"))
        if lanes is not None and (lanes < 1 or lanes > 16):
            lanes = None
        added = _insert_polyline_paths(
            conn,
            region,
            stats.dataset_id,
            paths,
            {
                "source_record_id": str(attrs.get("OBJECTID") or stats.records_downloaded),
                "source_pub_date": stats.source_pub_date,
                "road_name": ident,
                "route_ref": ident,
                "road_identifier": ident,
                "functional_class": _clean_str(attrs.get("F_SYSTEM") or attrs.get("NHS_TYPE")),
                "highway_type": _clean_str(attrs.get("NHS_TYPE")),
                "speed_limit_mph": spd,
                "through_lanes": lanes,
                "confidence": 0.90,
            },
            reasons,
        )
        if added > 0:
            stats.records_accepted += 1
        else:
            stats.records_rejected += 1
    record_dataset_stats(conn, stats)
    return stats


def _ingest_caltrans_truck_network(
    conn: sqlite3.Connection,
    region: RegionSpec,
    cache_dir: Path | None,
) -> DatasetIngestionStats:
    meta = fetch_layer_metadata(CALTRANS_TRUCK_NET_URL, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="caltrans_truck_network",
        source_agency="Caltrans (California DOT)",
        dataset_name="Caltrans Truck Network",
        source_url=CALTRANS_TRUCK_NET_URL,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / California State Geoportal",
        attribution="California Department of Transportation (Caltrans)",
        rejection_reasons=reasons,
    )
    field_names = {f.get("name") for f in (meta.get("fields") or []) if f.get("name")}
    wanted = [f for f in ("OBJECTID", "Route", "Route_Class", "County", "District", "Truck_Route_Designation") if f in field_names]
    out_fields = ",".join(wanted) if wanted else "*"

    for feat in iter_arcgis_features(CALTRANS_TRUCK_NET_URL, out_fields=out_fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        paths = (feat.get("geometry") or {}).get("paths") or []
        if not paths:
            stats.records_rejected += 1
            _bump(reasons, "missing_geometry")
            continue
        ident = _caltrans_route_ident(attrs)
        added = _insert_polyline_paths(
            conn,
            region,
            stats.dataset_id,
            paths,
            {
                "source_record_id": str(attrs.get("OBJECTID") or stats.records_downloaded),
                "source_pub_date": stats.source_pub_date,
                "road_name": ident,
                "route_ref": ident,
                "road_identifier": ident,
                "highway_type": _clean_str(attrs.get("Route_Class")),
                "confidence": 0.88,
                "attributes_json": json.dumps(
                    {"truck_designation": _clean_str(attrs.get("Truck_Route_Designation"))},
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

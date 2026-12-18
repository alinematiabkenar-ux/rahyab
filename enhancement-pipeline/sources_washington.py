#!/usr/bin/env python3
"""Authoritative Washington DOT (WSDOT) GIS ingestion."""
from __future__ import annotations

import json
import sqlite3
from pathlib import Path
from typing import Any

from arcgis_client import fetch_layer_metadata, format_arcgis_pub_date, iter_arcgis_features
from geo_utils import is_valid_wgs84_point, point_in_bbox
from regions import RegionSpec
from schema import DatasetIngestionStats, record_dataset_stats
from sources_oregon import _bump, _clean_float, _clean_int, _clean_str, _insert_polyline_paths

WSDOT_PUBLIC_ROADS_BASE = "https://data.wsdot.wa.gov/arcgis/rest/services/Shared/WSDOTPublicRoads/MapServer"
WSDOT_FUNC_CLASS_URL = "https://data.wsdot.wa.gov/arcgis/rest/services/FunctionalClass/WSDOTFunctionalClassData/MapServer/0"
WSDOT_CLEARANCE_BRIDGE_URL = "https://data.wsdot.wa.gov/arcgis/rest/services/Vertical_Clearance/Vertical_Clearance/MapServer/1"


def _normalize_wsdot_dir(raw_dir: str | None) -> tuple[str | None, str | None]:
    if not raw_dir:
        return None, None
    u = raw_dir.strip().upper()
    if u in {"I", "INC", "INCREASING"}:
        return "FT", "I"
    if u in {"D", "DEC", "DECREASING"}:
        return "FT", "D"
    if u in {"B", "BOTH"}:
        return "BOTH", "BOTH"
    return None, u


def ingest_washington(
    conn: sqlite3.Connection,
    region: RegionSpec,
    cache_dir: Path | None = None,
) -> list[DatasetIngestionStats]:
    all_stats: list[DatasetIngestionStats] = []
    # Layers 1 (State Routes Increasing), 2 (Decreasing), 3 (Ramps), 4 (Local Collector)
    all_stats.append(_ingest_wsdot_roads_layer(conn, region, 1, "wsdot_state_routes_inc", "WSDOT State Routes (Increasing)", False, "FT", cache_dir))
    all_stats.append(_ingest_wsdot_roads_layer(conn, region, 2, "wsdot_state_routes_dec", "WSDOT State Routes (Decreasing)", False, "FT", cache_dir))
    all_stats.append(_ingest_wsdot_roads_layer(conn, region, 3, "wsdot_state_route_ramps", "WSDOT State Route Ramps", True, "FT", cache_dir))
    all_stats.append(_ingest_wsdot_roads_layer(conn, region, 4, "wsdot_state_route_collectors", "WSDOT State Route Local Collectors", False, None, cache_dir))
    all_stats.append(_ingest_wsdot_functional_class(conn, region, cache_dir))
    all_stats.append(_ingest_wsdot_vertical_clearance(conn, region, cache_dir))
    return all_stats


def _ingest_wsdot_roads_layer(
    conn: sqlite3.Connection,
    region: RegionSpec,
    layer_id: int,
    dataset_id: str,
    dataset_name: str,
    is_ramp: bool,
    forced_oneway: str | None,
    cache_dir: Path | None,
) -> DatasetIngestionStats:
    url = f"{WSDOT_PUBLIC_ROADS_BASE}/{layer_id}"
    meta = fetch_layer_metadata(url, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id=dataset_id,
        source_agency="Washington State DOT (WSDOT)",
        dataset_name=dataset_name,
        source_url=url,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / WSDOT Open Data",
        attribution="Washington State Department of Transportation (WSDOT)",
        rejection_reasons=reasons,
    )
    field_names = {f.get("name") for f in (meta.get("fields") or []) if f.get("name")}
    wanted = [f for f in ("OBJECTID", "RouteID", "StateRouteNumber", "RelRouteQual", "RelRouteType", "InventoryDirection", "LRSDate") if f in field_names]
    out_fields = ",".join(wanted) if wanted else "*"

    for feat in iter_arcgis_features(url, out_fields=out_fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        paths = (feat.get("geometry") or {}).get("paths") or []
        if not paths:
            stats.records_rejected += 1
            _bump(reasons, "missing_geometry")
            continue
        sr_num = _clean_str(attrs.get("StateRouteNumber"))
        route_id = _clean_str(attrs.get("RouteID"))
        ident = f"WA-{sr_num}" if sr_num else route_id
        oneway, tdir = _normalize_wsdot_dir(_clean_str(attrs.get("InventoryDirection")))
        if forced_oneway and oneway is None:
            oneway = forced_oneway
            tdir = tdir or forced_oneway
        added = _insert_polyline_paths(
            conn,
            region,
            stats.dataset_id,
            paths,
            {
                "source_record_id": str(attrs.get("OBJECTID") or route_id or stats.records_downloaded),
                "source_pub_date": format_arcgis_pub_date(meta, attrs.get("LRSDate")),
                "road_name": ident,
                "route_ref": ident,
                "road_identifier": ident,
                "highway_type": "ramp_connector" if is_ramp else "state_route",
                "is_ramp": 1 if is_ramp else 0,
                "oneway": oneway,
                "travel_direction": tdir,
                "confidence": 0.90,
                "attributes_json": json.dumps(
                    {
                        "route_id": route_id,
                        "rel_type": _clean_str(attrs.get("RelRouteType")),
                        "rel_qual": _clean_str(attrs.get("RelRouteQual")),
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


def _ingest_wsdot_functional_class(
    conn: sqlite3.Connection,
    region: RegionSpec,
    cache_dir: Path | None,
) -> DatasetIngestionStats:
    meta = fetch_layer_metadata(WSDOT_FUNC_CLASS_URL, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="wsdot_functional_classification",
        source_agency="Washington State DOT (WSDOT)",
        dataset_name="WSDOT Functional Classification",
        source_url=WSDOT_FUNC_CLASS_URL,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / WSDOT Open Data",
        attribution="Washington State Department of Transportation (WSDOT)",
        rejection_reasons=reasons,
    )
    fields = "OBJECTID,RouteIdentifier,FederalFunctionalClassDesc,InventoryDirection,BEGINARM,ENDARM,LRSDate"
    for feat in iter_arcgis_features(WSDOT_FUNC_CLASS_URL, out_fields=fields, bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        paths = (feat.get("geometry") or {}).get("paths") or []
        if not paths:
            stats.records_rejected += 1
            _bump(reasons, "missing_geometry")
            continue
        route_ident = _clean_str(attrs.get("RouteIdentifier"))
        fc = _clean_str(attrs.get("FederalFunctionalClassDesc"))
        oneway, tdir = _normalize_wsdot_dir(_clean_str(attrs.get("InventoryDirection")))
        added = _insert_polyline_paths(
            conn,
            region,
            stats.dataset_id,
            paths,
            {
                "source_record_id": str(attrs.get("OBJECTID") or route_ident or stats.records_downloaded),
                "source_pub_date": format_arcgis_pub_date(meta, attrs.get("LRSDate")),
                "road_name": route_ident,
                "route_ref": route_ident,
                "road_identifier": route_ident.upper() if route_ident else None,
                "functional_class": fc,
                "highway_type": fc,
                "oneway": oneway,
                "travel_direction": tdir,
                "confidence": 0.89,
            },
            reasons,
        )
        if added > 0:
            stats.records_accepted += 1
        else:
            stats.records_rejected += 1
    record_dataset_stats(conn, stats)
    return stats


def _ingest_wsdot_vertical_clearance(
    conn: sqlite3.Connection,
    region: RegionSpec,
    cache_dir: Path | None,
) -> DatasetIngestionStats:
    meta = fetch_layer_metadata(WSDOT_CLEARANCE_BRIDGE_URL, cache_dir=cache_dir)
    reasons: dict[str, int] = {}
    stats = DatasetIngestionStats(
        dataset_id="wsdot_vertical_clearance",
        source_agency="Washington State DOT (WSDOT)",
        dataset_name="WSDOT Bridge Vertical Clearances",
        source_url=WSDOT_CLEARANCE_BRIDGE_URL,
        source_pub_date=format_arcgis_pub_date(meta),
        license="Public Domain / WSDOT Open Data",
        attribution="Washington State Department of Transportation (WSDOT)",
        rejection_reasons=reasons,
    )
    for feat in iter_arcgis_features(WSDOT_CLEARANCE_BRIDGE_URL, out_fields="*", bbox=region.bbox, cache_dir=cache_dir):
        stats.records_downloaded += 1
        attrs = feat.get("attributes") or {}
        geom = feat.get("geometry") or {}
        lon, lat = geom.get("x"), geom.get("y")
        if not is_valid_wgs84_point(lat, lon) or not point_in_bbox(float(lat), float(lon), region.bbox):
            stats.records_rejected += 1
            _bump(reasons, "invalid_or_outside_bbox")
            continue
        # Look for numeric vertical clearance fields (feet or meters depending on attribute name)
        min_vert_ft = None
        for key in ("MinVertClearanceFeet", "MinVerticalClearance", "VerticalClearanceFt", "CLEARANCE_FT", "MinVertClear"):
            val = _clean_float(attrs.get(key))
            if val is not None and 5.0 <= val <= 40.0:
                min_vert_ft = val
                break
        max_h_m = round(min_vert_ft * 0.3048, 2) if min_vert_ft is not None else None
        route_ident = _clean_str(attrs.get("RouteID") or attrs.get("StateRouteNumber") or attrs.get("BridgeName") or attrs.get("StructureName"))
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
                route_ident.upper() if route_ident else None,
                "vertical_clearance",
                max_h_m,
                None,
                None,
                0,
                _clean_str(attrs.get("BridgeName") or attrs.get("CrossingDescription") or route_ident),
                0.88,
                None,
            ),
        )
        stats.records_accepted += 1
    record_dataset_stats(conn, stats)
    return stats

#!/usr/bin/env python3
"""Build an optional, non-publishing Oregon Outdoor & Forest pilot SQLite pack (bounded sample zones only).

Reuses official USFS and BLM public-domain ArcGIS REST endpoints confirmed reachable during TASK 05 source review.
Does NOT touch dist/published/, does NOT modify road packs, and does NOT trigger any publishing workflow.
"""
from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import sqlite3
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from arcgis_client import fetch_layer_metadata, format_arcgis_pub_date, iter_arcgis_features
from geo_utils import is_valid_wgs84_point
from outdoor_schema import (
    DISCLAIMER_EN,
    DISCLAIMER_FA,
    OUTDOOR_EXPIRY_DAYS,
    OUTDOOR_SCHEMA_NAME,
    OUTDOOR_SCHEMA_VERSION,
    init_outdoor_db,
    insert_meta,
    validate_outdoor_db,
)

# Official public-domain ArcGIS REST service URLs
USFS_MVUM_URL = "https://apps.fs.usda.gov/arcx/rest/services/EDW/EDW_MVUM_02/MapServer"
USFS_TRAIL_NFS_URL = "https://apps.fs.usda.gov/arcx/rest/services/EDW/EDW_TrailNFSPublish_01/MapServer"
USFS_REC_URL = "https://apps.fs.usda.gov/arcx/rest/services/EDW/EDW_RecreationOpportunities_01/MapServer"
USFS_ADMIN_BDY_URL = "https://apps.fs.usda.gov/arcx/rest/services/EDW/EDW_ForestSystemBoundaries_01/MapServer"
BLM_GTLF_URL = "https://gis.blm.gov/natl/rest/services/transportation/BLM_Natl_GTLF_Public_Display/MapServer"

US_PUBLIC_DOMAIN_TERMS = "https://www.usa.gov/government-copyright"
USFS_ATTRIBUTION = "U.S. Forest Service Enterprise Map Services Program (Public Domain, 36 CFR 212.56)"
BLM_ATTRIBUTION = "U.S. Bureau of Land Management — National GTLF Public Display (Public Domain)"

DEFAULT_OUT_DIR = HERE / "dist" / "outdoor_candidates"
DEFAULT_CACHE_DIR = HERE / "work" / "outdoor_cache"


@dataclass(frozen=True)
class SampleZone:
    zone_id: str
    label_en: str
    label_fa: str
    bbox: tuple[float, float, float, float]  # min_lon, min_lat, max_lon, max_lat


SAMPLE_ZONES: tuple[SampleZone, ...] = (
    SampleZone(
        zone_id="willamette_nf_east_eugene",
        label_en="Willamette National Forest Sample (East of Eugene)",
        label_fa="نمونه جنگل ملی ویلامت (شرق یوجین)",
        bbox=(-122.70, 43.65, -122.05, 44.25),
    ),
    SampleZone(
        zone_id="blm_bend_central_or",
        label_en="BLM Central Oregon Sample (Bend Area)",
        label_fa="نمونه زمین‌های BLM مرکز اورگن (محدوده بند)",
        bbox=(-121.55, 43.85, -120.75, 44.45),
    ),
    SampleZone(
        zone_id="blm_lakeview_or",
        label_en="BLM Lakeview Sample (South-Central Oregon)",
        label_fa="نمونه زمین‌های BLM لیک‌ویو (جنوب مرکز اورگن)",
        bbox=(-121.25, 43.00, -120.55, 43.55),
    ),
)

EXCLUDED_SOURCES: tuple[dict[str, Any], ...] = (
    {
        "source_id": "blm_sma_cached_excluded",
        "agency": "BLM",
        "service_url": "https://gis.blm.gov/natl/rest/services/lands/BLM_Natl_SMA_Cached_with_Federal_Only/MapServer",
        "layer_id": None,
        "layer_name": "BLM_Natl_SMA_Cached_with_Federal_Only",
        "license": "U.S. Government Public Domain (display cache only)",
        "terms_url": US_PUBLIC_DOMAIN_TERMS,
        "attribution": "Bureau of Land Management",
        "exclusion_reason": "Returned empty layers list and no Query capability; cached display tiles are not suitable for offline feature extraction.",
    },
    {
        "source_id": "blm_or_regional_excluded",
        "agency": "BLM Oregon",
        "service_url": "https://gis.blm.gov/or/rest/services/",
        "layer_id": None,
        "layer_name": "BLM_OR_* regional endpoints",
        "license": "Unknown / unreachable",
        "terms_url": US_PUBLIC_DOMAIN_TERMS,
        "attribution": "BLM Oregon/Washington",
        "exclusion_reason": "Regional endpoints returned HTTP 404 during TASK 05 source review; replaced with national BLM_Natl_GTLF_Public_Display filtered to ADMIN_ST='OR'.",
    },
    {
        "source_id": "usgs_tnm_transportation_excluded",
        "agency": "USGS",
        "service_url": "https://carto.nationalmap.gov/arcgis/rest/services/transportation/MapServer",
        "layer_id": None,
        "layer_name": "The National Map Transportation",
        "license": "U.S. Government Public Domain",
        "terms_url": US_PUBLIC_DOMAIN_TERMS,
        "attribution": "U.S. Geological Survey",
        "exclusion_reason": "Derived road geometry lacks MVUM motor-use designation and seasonal authority; excluded from access permission classification to avoid inferring access from road presence.",
    },
)


import re
import html as _html

_HTML_TAG_RE = re.compile(r"<[^>]+>")


def _clean_str(val: Any) -> str:
    if val is None:
        return ""
    s = str(val).strip()
    return "" if s.lower() in {"none", "null", "n/a", "<null>"} else s


def _clean_plain_text(val: Any) -> str:
    s = _clean_str(val)
    if not s:
        return ""
    if "<" in s or "&" in s:
        s = _HTML_TAG_RE.sub(" ", s)
        s = _html.unescape(s)
        s = " ".join(s.split())
    return s


def _is_yearlong_dates(dates_str: str) -> bool:
    norm = dates_str.replace(" ", "").lower()
    return norm in {"01/01-12/31", "1/1-12/31", "01/01-12/30", "yearlong", "year-round", "yearround"}


def _is_truthy_open(val: Any) -> bool:
    s = _clean_str(val).lower()
    return s in {"open", "yes", "y", "true", "1", "designated"} or s.startswith("open ")


def _is_date_range(val: str) -> bool:
    return bool(re.search(r"\d{1,2}/\d{1,2}\s*-\s*\d{1,2}/\d{1,2}", val))


def _is_explicitly_closed(val: Any) -> bool:
    s = _clean_str(val).lower()
    return any(tok in s for tok in ("closed", "prohibited", "non-motor", "not allowed", "no"))


def _round_coord(val: float) -> float:
    return round(float(val), 6)


def _convert_esri_geom(geom: dict[str, Any] | None) -> tuple[str, Any, tuple[float, float, float, float]] | None:
    """Convert ArcGIS REST Point/Polyline/Polygon geometry to compact GeoJSON-style geometry + bbox."""
    if not isinstance(geom, dict):
        return None
    if "x" in geom and "y" in geom:
        lon, lat = geom.get("x"), geom.get("y")
        if not is_valid_wgs84_point(lat, lon):
            return None
        rlon, rlat = _round_coord(float(lon)), _round_coord(float(lat))
        return "Point", [rlon, rlat], (rlat, rlon, rlat, rlon)

    if "paths" in geom:
        paths_out: list[list[list[float]]] = []
        min_lat, max_lat = 90.0, -90.0
        min_lon, max_lon = 180.0, -180.0
        for path in geom.get("paths") or []:
            pts: list[list[float]] = []
            for pt in path or []:
                if not isinstance(pt, (list, tuple)) or len(pt) < 2:
                    continue
                lon, lat = pt[0], pt[1]
                if not is_valid_wgs84_point(lat, lon):
                    continue
                rlon, rlat = _round_coord(float(lon)), _round_coord(float(lat))
                if not pts or pts[-1][0] != rlon or pts[-1][1] != rlat:
                    pts.append([rlon, rlat])
                    min_lat = min(min_lat, rlat)
                    max_lat = max(max_lat, rlat)
                    min_lon = min(min_lon, rlon)
                    max_lon = max(max_lon, rlon)
            if len(pts) >= 2:
                paths_out.append(pts)
        if not paths_out:
            return None
        if len(paths_out) == 1:
            return "LineString", paths_out[0], (min_lat, min_lon, max_lat, max_lon)
        return "MultiLineString", paths_out, (min_lat, min_lon, max_lat, max_lon)

    if "rings" in geom:
        rings_out: list[list[list[float]]] = []
        min_lat, max_lat = 90.0, -90.0
        min_lon, max_lon = 180.0, -180.0
        for ring in geom.get("rings") or []:
            # Thin extremely dense admin boundary vertices (~1/3 step capped) to keep pilot pack compact
            raw_pts = [pt for pt in (ring or []) if isinstance(pt, (list, tuple)) and len(pt) >= 2]
            step = max(1, len(raw_pts) // 250)
            pts: list[list[float]] = []
            for idx, pt in enumerate(raw_pts):
                if idx != 0 and idx != len(raw_pts) - 1 and idx % step != 0:
                    continue
                lon, lat = pt[0], pt[1]
                if not is_valid_wgs84_point(lat, lon):
                    continue
                rlon, rlat = _round_coord(float(lon)), _round_coord(float(lat))
                if not pts or pts[-1][0] != rlon or pts[-1][1] != rlat:
                    pts.append([rlon, rlat])
                    min_lat = min(min_lat, rlat)
                    max_lat = max(max_lat, rlat)
                    min_lon = min(min_lon, rlon)
                    max_lon = max(max_lon, rlon)
            if len(pts) >= 4:
                if pts[0] != pts[-1]:
                    pts.append(pts[0])
                rings_out.append(pts)
        if not rings_out:
            return None
        return "Polygon", rings_out, (min_lat, min_lon, max_lat, max_lon)

    return None


def classify_usfs_mvum_road(attrs: dict[str, Any]) -> tuple[str, int | None, dict[str, str], str, int]:
    """Classify USFS MVUM designated road. Never guesses open when attributes are missing/contradictory."""
    vc: dict[str, str] = {}
    field_map = {
        "passenger_vehicle": "passengervehicle",
        "high_clearance": "highclearancevehicle",
        "fourwd_gt50": "fourwd_gt50inches",
        "twowd_gt50": "twowd_gt50inches",
        "atv": "atv",
        "motorcycle": "motorcycle",
        "truck": "truck",
        "bus": "bus",
        "motorhome": "motorhome",
    }
    has_open = False
    has_non_yearlong_dates = False
    seasonal_parts: list[str] = []
    for key, fld in field_map.items():
        raw = _clean_str(attrs.get(fld))
        if raw:
            vc[key] = raw.lower()
            if _is_truthy_open(raw):
                has_open = True
        dates = _clean_str(attrs.get(f"{fld}_datesopen"))
        if dates:
            if not _is_yearlong_dates(dates):
                has_non_yearlong_dates = True
            seasonal_parts.append(f"{key}:{dates}")

    seasonal_flag = _clean_str(attrs.get("seasonal")).lower()
    if seasonal_flag in {"seasonal", "yes", "y", "true"}:
        has_non_yearlong_dates = True
    symbol = _clean_str(attrs.get("mvum_symbol_name")).lower()
    if "seasonal" in symbol:
        has_non_yearlong_dates = True

    seasonal_rule = "; ".join(dict.fromkeys(seasonal_parts))
    if not seasonal_rule and seasonal_flag:
        seasonal_rule = f"seasonal={seasonal_flag}"

    if not vc and not symbol:
        return "unknown_access", None, vc, seasonal_rule, 1
    if has_open or "open to" in symbol or "highway legal" in symbol:
        if has_non_yearlong_dates:
            return "motor_designated_seasonal", 1, vc, seasonal_rule, 0
        return "motor_designated_yearlong", 1, vc, seasonal_rule, 0
    if any("closed" in v for v in vc.values()) or "closed" in symbol:
        return "temporary_closure_notice", 0, vc, seasonal_rule, 0
    return "unknown_access", None, vc, seasonal_rule, 1


def classify_usfs_mvum_trail(attrs: dict[str, Any]) -> tuple[str, int | None, dict[str, str], str, int]:
    vc: dict[str, str] = {}
    for key, fld in (
        ("atv", "atv"),
        ("motorcycle", "motorcycle"),
        ("fourwd_gt50", "fourwd_gt50inches"),
        ("e_bike_class1", "e_bike_class1"),
        ("e_bike_class2", "e_bike_class2"),
        ("e_bike_class3", "e_bike_class3"),
    ):
        raw = _clean_str(attrs.get(fld))
        if raw:
            vc[key] = raw.lower()
    seasonal_flag = _clean_str(attrs.get("seasonal")).lower()
    symbol = _clean_str(attrs.get("mvum_symbol_name")).lower()
    date_entries = [
        (k, _clean_str(attrs.get(f"{k}_datesopen")))
        for k in ("atv", "motorcycle", "fourwd_gt50inches")
        if _clean_str(attrs.get(f"{k}_datesopen"))
    ]
    seasonal_dates = "; ".join(f"{k}:{d}" for k, d in date_entries)
    has_non_yearlong = any(not _is_yearlong_dates(d) for _, d in date_entries)
    is_seasonal = (
        seasonal_flag in {"seasonal", "yes", "y"}
        or "seasonal" in symbol
        or has_non_yearlong
    )
    if any(_is_truthy_open(vc.get(k)) for k in ("atv", "motorcycle", "fourwd_gt50")):
        if is_seasonal:
            return "motor_designated_seasonal", 1, vc, seasonal_dates or "seasonal", 0
        return "motor_designated_yearlong", 1, vc, seasonal_dates, 0
    if any(_is_truthy_open(vc.get(k)) for k in ("e_bike_class1", "e_bike_class2", "e_bike_class3")):
        return "limited_motorized", 1, vc, seasonal_dates, 0
    if vc or symbol:
        return "unknown_access", None, vc, seasonal_dates, 1
    return "unknown_access", None, vc, "", 1


def classify_usfs_nfs_trail(attrs: dict[str, Any]) -> tuple[str, int | None, dict[str, str], str, int]:
    vc: dict[str, str] = {}
    for key, fld in (
        ("hiker", "hiker_pedestrian_managed"),
        ("bicycle", "bicycle_managed"),
        ("equestrian", "pack_saddle_managed"),
        ("motorcycle", "motorcycle_managed"),
        ("atv", "atv_managed"),
        ("fourwd_gt50", "fourwd_managed"),
        ("e_bike_class1", "e_bike_class1_managed"),
    ):
        raw = _clean_str(attrs.get(fld))
        if raw:
            vc[key] = raw.lower()
    motor = _clean_str(attrs.get("terra_motorized")).lower()
    allowed = _clean_str(attrs.get("allowed_terra_use")).lower()
    motor_date_entries = [
        (k, vc[k])
        for k in ("motorcycle", "atv", "fourwd_gt50")
        if k in vc and _is_date_range(vc[k])
    ]
    motor_seasonal = any(not _is_yearlong_dates(d) for _, d in motor_date_entries)
    motor_dates_str = "; ".join(f"{k}:{d}" for k, d in motor_date_entries)
    if motor in {"yes", "y", "true", "motorized"}:
        if motor_seasonal:
            return "motor_designated_seasonal", 1, vc, motor_dates_str, 0
        if motor_date_entries or any(_is_truthy_open(attrs.get(f)) for f in ("motorcycle_managed", "atv_managed", "fourwd_managed")):
            return "motor_designated_yearlong", 1, vc, motor_dates_str or allowed, 0
        return "limited_motorized", 1, vc, allowed, 0
    if motor in {"no", "n", "false", "non-motorized", "nonmotorized"}:
        return "non_motorized", 0, vc, allowed, 0
    if "non-motor" in allowed or ("hiker" in vc and not any(k in vc for k in ("atv", "motorcycle", "fourwd_gt50"))):
        return "non_motorized", 0, vc, allowed, 0
    return "unknown_access", None, vc, allowed, 1


def classify_blm_gtlf(attrs: dict[str, Any], layer_id: int) -> tuple[str, int | None, dict[str, str], str, int]:
    """Classify BLM GTLF layer 0..7 features strictly from official designation fields."""
    desig = _clean_str(attrs.get("PLAN_OHV_ROUTE_DSGNTN")).lower()
    lim = _clean_str(attrs.get("OHV_ROUTE_DSGNTN_LIM")).lower()
    modes = _clean_str(attrs.get("PLAN_ALLOW_MODE_TRNSPRT")).lower()
    restrict = _clean_str(attrs.get("PLAN_ACCESS_RSTRCT")).lower()
    season = _clean_str(attrs.get("PLAN_SEASON_RSTRCT_CODE")).lower()

    vc: dict[str, str] = {}
    if modes:
        for token in [t.strip() for t in modes.replace(";", ",").split(",") if t.strip()]:
            if "motor" in token or "car" in token or "truck" in token or "vehicle" in token:
                vc["motorized"] = "allowed"
            elif "atv" in token or "ohv" in token:
                vc["atv"] = "allowed"
            elif "mechan" in token or "bike" in token or "bicycle" in token:
                vc["bicycle"] = "allowed"
            elif "hik" in token or "foot" in token or "pedestrian" in token:
                vc["hiker"] = "allowed"
            elif "horse" in token or "equest" in token:
                vc["equestrian"] = "allowed"

    season_is_real = bool(season) and season not in {"no", "n", "none", "false", "yearlong", "year-round", "yearround"}
    rule_parts = [p for p in (desig, lim, f"season={season}" if season_is_real else "", restrict) if p]
    seasonal_rule = "; ".join(rule_parts)

    if layer_id == 5:
        return "non_mechanized", 0, vc, seasonal_rule, 0
    if layer_id == 4:
        return "non_motorized", 0, vc, seasonal_rule, 0
    if "closed" in desig and "limited" not in desig and "open" not in desig:
        return "temporary_closure_notice", 0, vc, seasonal_rule, 0
    if "season" in lim or season_is_real:
        return "motor_designated_seasonal", 1, vc, seasonal_rule, 0
    if "limited" in desig or layer_id in (1, 3):
        return "limited_motorized", 1, vc, seasonal_rule, 0
    if "open" in desig and layer_id in (0, 2):
        return "motor_designated_yearlong", 1, vc, seasonal_rule, 0
    # L6 (not assessed) or L7 (managed for public without OHV designation) MUST stay unknown_access!
    return "unknown_access", None, vc, seasonal_rule, 1


def classify_recreation_site(attrs: dict[str, Any]) -> tuple[str, int | None, dict[str, str], str, int]:
    """Classify USFS recreation site status — NEVER infers motor access from site presence."""
    open_status = _clean_plain_text(attrs.get("openstatus")).lower()
    restrictions = _clean_plain_text(attrs.get("restrictions"))
    s_start = _clean_plain_text(attrs.get("open_season_start"))
    s_end = _clean_plain_text(attrs.get("open_season_end"))
    season = f"{s_start} - {s_end}".strip(" -") if (s_start or s_end) else ""
    if "closed" in open_status:
        return "temporary_closure_notice", None, {}, season or restrictions, 0
    if season:
        return "unknown_access", None, {}, season, 1
    return "unknown_access", None, {}, restrictions, 1


def _feature_kind_for_rec(attrs: dict[str, Any]) -> str:
    marker = _clean_str(attrs.get("markertype")).lower()
    name = _clean_str(attrs.get("recareaname")).lower()
    if "trailhead" in marker or "trailhead" in name:
        return "trailhead"
    return "recreation_site"


def _ingest_source_layer(
    conn: sqlite3.Connection,
    next_id: int,
    source_id: str,
    agency: str,
    service_url: str,
    layer_id: int,
    layer_name: str,
    attribution: str,
    where: str,
    bbox: tuple[float, float, float, float],
    feature_builder,
    cache_dir: Path | None,
    retrieved_at_utc: str,
    seen_keys: set[tuple[str, str]],
) -> tuple[int, dict[str, int]]:
    layer_url = f"{service_url.rstrip('/')}/{layer_id}"
    meta = fetch_layer_metadata(layer_url, cache_dir=cache_dir)
    source_date = format_arcgis_pub_date(meta) or retrieved_at_utc[:10]
    scale = str(meta.get("minScale") or meta.get("maxScale") or "unspecified")
    downloaded = 0
    accepted = 0
    rejected = 0

    for feat in iter_arcgis_features(layer_url, where=where, bbox=bbox, cache_dir=cache_dir):
        downloaded += 1
        attrs = feat.get("attributes") or {}
        conv = _convert_esri_geom(feat.get("geometry"))
        if conv is None:
            rejected += 1
            continue
        geom_type, geom_coords, (min_lat, min_lon, max_lat, max_lon) = conv
        src_fid = _clean_str(attrs.get("OBJECTID") or attrs.get("objectid") or attrs.get("FID") or attrs.get("rte_cn"))
        if not src_fid:
            src_fid = f"row_{downloaded}"
        dedup_key = (source_id, src_fid)
        if dedup_key in seen_keys:
            continue
        seen_keys.add(dedup_key)

        row = feature_builder(attrs, src_fid, source_date, scale)
        conn.execute(
            """
            INSERT INTO outdoor_features (
                id, source_id, source_feature_id, global_id, feature_kind, name, route_ref,
                access_status, is_motor_designated, vehicle_classes_json, seasonal_rule,
                surface_type, maint_level, owner_agency, district_name, restrictions_text,
                source_date, source_scale, is_ambiguous, geom_type, geometry_json,
                min_lat, min_lon, max_lat, max_lon, attribution
            ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,
            (
                next_id,
                source_id,
                src_fid,
                row["global_id"],
                row["feature_kind"],
                row["name"],
                row["route_ref"],
                row["access_status"],
                row["is_motor_designated"],
                json.dumps(row["vehicle_classes"], sort_keys=True),
                row["seasonal_rule"],
                row["surface_type"],
                row["maint_level"],
                row["owner_agency"],
                row["district_name"],
                row["restrictions_text"],
                row["source_date"],
                row["source_scale"],
                row["is_ambiguous"],
                geom_type,
                json.dumps(geom_coords, separators=(",", ":")),
                min_lat,
                min_lon,
                max_lat,
                max_lon,
                attribution,
            ),
        )
        conn.execute(
            "INSERT INTO outdoor_features_rtree(id, min_lon, max_lon, min_lat, max_lat) VALUES (?,?,?,?,?)",
            (next_id, min_lon, max_lon, min_lat, max_lat),
        )
        next_id += 1
        accepted += 1

    conn.execute(
        """
        INSERT INTO sources (
            source_id, agency, service_url, layer_id, layer_name, license, terms_url,
            attribution, retrieved_at_utc, source_date, records_downloaded,
            records_accepted, records_rejected, status, exclusion_reason
        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        ON CONFLICT(source_id) DO UPDATE SET
            records_downloaded = records_downloaded + excluded.records_downloaded,
            records_accepted = records_accepted + excluded.records_accepted,
            records_rejected = records_rejected + excluded.records_rejected
        """,
        (
            source_id,
            agency,
            service_url,
            layer_id,
            layer_name,
            "U.S. Government Public Domain",
            US_PUBLIC_DOMAIN_TERMS,
            attribution,
            retrieved_at_utc,
            source_date,
            downloaded,
            accepted,
            rejected,
            "included",
            "",
        ),
    )
    return next_id, {"downloaded": downloaded, "accepted": accepted, "rejected": rejected}


def build_oregon_outdoor_pilot(
    out_dir: Path = DEFAULT_OUT_DIR,
    cache_dir: Path | None = DEFAULT_CACHE_DIR,
    dry_run: bool = True,
) -> dict[str, Any]:
    """Build the non-publishing Oregon Outdoor & Forest pilot SQLite pack and JSON report."""
    now = datetime.datetime.now(datetime.timezone.utc)
    retrieved_at = now.strftime("%Y-%m-%dT%H:%M:%SZ")
    expires_at = (now + datetime.timedelta(days=OUTDOOR_EXPIRY_DAYS)).strftime("%Y-%m-%dT%H:%M:%SZ")
    build_version = now.strftime("%Y.%m.%d.%H%M")

    out_dir.mkdir(parents=True, exist_ok=True)
    db_path = out_dir / "or_outdoor_pilot.db"
    conn = init_outdoor_db(db_path)
    seen_keys: set[tuple[str, str]] = set()
    next_id = 1
    layer_stats: dict[str, dict[str, int]] = {}

    try:
        # Record explicit sample zones
        zones_json = []
        for z in SAMPLE_ZONES:
            min_lon, min_lat, max_lon, max_lat = z.bbox
            conn.execute(
                """
                INSERT INTO sample_areas(zone_id, label_en, label_fa, min_lon, min_lat, max_lon, max_lat, is_sample)
                VALUES (?,?,?,?,?,?,?,1)
                """,
                (z.zone_id, z.label_en, z.label_fa, min_lon, min_lat, max_lon, max_lat),
            )
            zones_json.append({
                "zone_id": z.zone_id,
                "label_en": z.label_en,
                "label_fa": z.label_fa,
                "min_lon": min_lon,
                "min_lat": min_lat,
                "max_lon": max_lon,
                "max_lat": max_lat,
            })

        # Record excluded sources with exact rationale
        for ex in EXCLUDED_SOURCES:
            conn.execute(
                """
                INSERT INTO sources (
                    source_id, agency, service_url, layer_id, layer_name, license, terms_url,
                    attribution, retrieved_at_utc, source_date, records_downloaded,
                    records_accepted, records_rejected, status, exclusion_reason
                ) VALUES (?,?,?,?,?,?,?,?,?,?,0,0,0,'excluded',?)
                """,
                (
                    ex["source_id"], ex["agency"], ex["service_url"], ex["layer_id"],
                    ex["layer_name"], ex["license"], ex["terms_url"], ex["attribution"],
                    retrieved_at, retrieved_at[:10], ex["exclusion_reason"],
                ),
            )

        willamette = SAMPLE_ZONES[0].bbox
        bend = SAMPLE_ZONES[1].bbox
        lakeview = SAMPLE_ZONES[2].bbox

        # 1. USFS MVUM Roads (Willamette NF sample)
        def _build_mvum_road(a: dict[str, Any], fid: str, sd: str, sc: str) -> dict[str, Any]:
            st, motor, vc, srule, amb = classify_usfs_mvum_road(a)
            return {
                "global_id": _clean_str(a.get("globalid")),
                "feature_kind": "forest_road",
                "name": _clean_str(a.get("name")),
                "route_ref": _clean_str(a.get("id")),
                "access_status": st,
                "is_motor_designated": motor,
                "vehicle_classes": vc,
                "seasonal_rule": srule,
                "surface_type": _clean_str(a.get("surfacetype")),
                "maint_level": _clean_str(a.get("operationalmaintlevel")),
                "owner_agency": _clean_str(a.get("forestname")) or "USFS",
                "district_name": _clean_str(a.get("districtname")),
                "restrictions_text": _clean_plain_text(a.get("mvum_symbol_name")),
                "source_date": sd,
                "source_scale": sc,
                "is_ambiguous": amb,
            }

        next_id, layer_stats["usfs_mvum_roads"] = _ingest_source_layer(
            conn, next_id, "usfs_mvum_roads", "USFS", USFS_MVUM_URL, 1,
            "Motor Vehicle Use Map: Roads", USFS_ATTRIBUTION, "1=1", willamette,
            _build_mvum_road, cache_dir, retrieved_at, seen_keys,
        )

        # 2. USFS MVUM Trails (Willamette NF sample)
        def _build_mvum_trail(a: dict[str, Any], fid: str, sd: str, sc: str) -> dict[str, Any]:
            st, motor, vc, srule, amb = classify_usfs_mvum_trail(a)
            return {
                "global_id": _clean_str(a.get("globalid")),
                "feature_kind": "mvum_trail",
                "name": _clean_str(a.get("name")),
                "route_ref": _clean_str(a.get("id")),
                "access_status": st,
                "is_motor_designated": motor,
                "vehicle_classes": vc,
                "seasonal_rule": srule,
                "surface_type": "",
                "maint_level": _clean_str(a.get("trailclass")),
                "owner_agency": _clean_str(a.get("forestname")) or "USFS",
                "district_name": _clean_str(a.get("districtname")),
                "restrictions_text": _clean_plain_text(a.get("mvum_symbol_name")),
                "source_date": sd,
                "source_scale": sc,
                "is_ambiguous": amb,
            }

        next_id, layer_stats["usfs_mvum_trails"] = _ingest_source_layer(
            conn, next_id, "usfs_mvum_trails", "USFS", USFS_MVUM_URL, 2,
            "Motor Vehicle Use Map: Trails", USFS_ATTRIBUTION, "1=1", willamette,
            _build_mvum_trail, cache_dir, retrieved_at, seen_keys,
        )

        # 3. USFS NFS Trails (motorized + non-motorized)
        def _build_nfs_trail(a: dict[str, Any], fid: str, sd: str, sc: str) -> dict[str, Any]:
            st, motor, vc, srule, amb = classify_usfs_nfs_trail(a)
            return {
                "global_id": _clean_str(a.get("globalid")),
                "feature_kind": "nfs_trail",
                "name": _clean_str(a.get("trail_name")),
                "route_ref": _clean_str(a.get("trail_no")),
                "access_status": st,
                "is_motor_designated": motor,
                "vehicle_classes": vc,
                "seasonal_rule": srule,
                "surface_type": _clean_str(a.get("trail_surface")),
                "maint_level": _clean_str(a.get("trail_class")),
                "owner_agency": _clean_str(a.get("admin_org")) or "USFS",
                "district_name": "",
                "restrictions_text": _clean_plain_text(a.get("allowed_terra_use")),
                "source_date": sd,
                "source_scale": sc,
                "is_ambiguous": amb,
            }

        next_id, layer_stats["usfs_nfs_trails"] = _ingest_source_layer(
            conn, next_id, "usfs_nfs_trails", "USFS", USFS_TRAIL_NFS_URL, 0,
            "Trans_Trail_NFS_Publish", USFS_ATTRIBUTION, "1=1", willamette,
            _build_nfs_trail, cache_dir, retrieved_at, seen_keys,
        )

        # 4. USFS Recreation Sites & Trailheads
        def _build_rec_site(a: dict[str, Any], fid: str, sd: str, sc: str) -> dict[str, Any]:
            st, motor, vc, srule, amb = classify_recreation_site(a)
            return {
                "global_id": "",
                "feature_kind": _feature_kind_for_rec(a),
                "name": _clean_plain_text(a.get("recareaname")),
                "route_ref": "",
                "access_status": st,
                "is_motor_designated": motor,
                "vehicle_classes": vc,
                "seasonal_rule": srule,
                "surface_type": "",
                "maint_level": "",
                "owner_agency": _clean_str(a.get("forestname")) or "USFS",
                "district_name": "",
                "restrictions_text": _clean_plain_text(a.get("restrictions")) or _clean_plain_text(a.get("feedescription")),
                "source_date": sd,
                "source_scale": sc,
                "is_ambiguous": amb,
            }

        next_id, layer_stats["usfs_rec_sites"] = _ingest_source_layer(
            conn, next_id, "usfs_rec_sites", "USFS", USFS_REC_URL, 0,
            "EDW_RecreationOpportunities_01", USFS_ATTRIBUTION, "1=1", willamette,
            _build_rec_site, cache_dir, retrieved_at, seen_keys,
        )

        # 5. USFS Administrative Forest Boundaries (NOT public access permission!)
        next_id, layer_stats["usfs_admin_boundaries"] = _ingest_source_layer(
            conn, next_id, "usfs_admin_boundaries", "USFS", USFS_ADMIN_BDY_URL, 1,
            "Administrative Forest Boundaries", USFS_ATTRIBUTION, "1=1", willamette,
            lambda a, fid, sd, sc: {
                "global_id": _clean_str(a.get("GLOBALID") or a.get("globalid")),
                "feature_kind": "admin_boundary",
                "name": _clean_str(a.get("FORESTNAME") or a.get("forestname")),
                "route_ref": _clean_str(a.get("FORESTNUMBER") or a.get("forestnumber")),
                # Ownership boundary alone NEVER grants motor access!
                "access_status": "unknown_access",
                "is_motor_designated": None,
                "vehicle_classes": {},
                "seasonal_rule": "",
                "surface_type": "",
                "maint_level": "",
                "owner_agency": "USFS",
                "district_name": "",
                "restrictions_text": "Administrative boundary only — does not grant road or trail access.",
                "source_date": sd,
                "source_scale": sc,
                "is_ambiguous": 0,
            },
            cache_dir, retrieved_at, seen_keys,
        )

        # 6. BLM GTLF Layers across confirmed sample zones
        blm_targets: list[tuple[int, str, str, tuple[float, float, float, float]]] = [
            (0, "BLM Roads Public Motorized", "blm_road", bend),
            (1, "BLM Roads Limited Motorized", "blm_road", bend),
            (2, "BLM Trails Public Motorized", "blm_trail", bend),
            (3, "BLM Trails Limited Motorized", "blm_trail", bend),
            (4, "BLM Trails Non-Motorized", "blm_trail", bend),
            (5, "BLM Trails Non-Mechanized", "blm_trail", bend),
            (0, "BLM Roads Public Motorized", "blm_road", lakeview),
            (1, "BLM Roads Limited Motorized", "blm_road", lakeview),
            (5, "BLM Trails Non-Mechanized", "blm_trail", willamette),
        ]
        for lid, lname, fkind, zone_bbox in blm_targets:
            sid = f"blm_gtlf_l{lid}"
            def _make_blm_builder(layer_idx: int, kind: str):
                def _build(a: dict[str, Any], fid: str, sd: str, sc: str) -> dict[str, Any]:
                    st, motor, vc, srule, amb = classify_blm_gtlf(a, layer_idx)
                    return {
                        "global_id": _clean_str(a.get("GlobalID")),
                        "feature_kind": kind,
                        "name": _clean_str(a.get("ROUTE_PRMRY_NM")),
                        "route_ref": _clean_str(a.get("OBSRVE_ROUTE_USE_CLASS")),
                        "access_status": st,
                        "is_motor_designated": motor,
                        "vehicle_classes": vc,
                        "seasonal_rule": srule,
                        "surface_type": _clean_str(a.get("OBSRVE_SRFCE_TYPE")),
                        "maint_level": _clean_str(a.get("PLAN_OHV_ROUTE_DSGNTN")),
                        "owner_agency": "BLM",
                        "district_name": _clean_str(a.get("ADMIN_ST")) or "OR",
                        "restrictions_text": _clean_str(a.get("PLAN_ACCESS_RSTRCT")) or _clean_str(a.get("OHV_ROUTE_DSGNTN_LIM")),
                        "source_date": sd,
                        "source_scale": sc,
                        "is_ambiguous": amb,
                    }
                return _build
            key = f"{sid}_{zone_bbox[0]:.2f}"
            next_id, layer_stats[key] = _ingest_source_layer(
                conn, next_id, sid, "BLM", BLM_GTLF_URL, lid, lname, BLM_ATTRIBUTION,
                "ADMIN_ST='OR'", zone_bbox, _make_blm_builder(lid, fkind),
                cache_dir, retrieved_at, seen_keys,
            )

        insert_meta(
            conn,
            {
                "schema_name": OUTDOOR_SCHEMA_NAME,
                "schema_version": OUTDOOR_SCHEMA_VERSION,
                "region_id": "or",
                "pack_id": "or_outdoor_pilot",
                "is_sample": "true",
                "dry_run": "true" if dry_run else "false",
                "sample_label_en": "Oregon Outdoor & Forest Pilot (3 Sample Zones — NOT Statewide)",
                "sample_label_fa": "آزمایشی جنگل و طبیعت اورگن (۳ محدوده نمونه — نه کل ایالت)",
                "build_version": build_version,
                "built_at_utc": retrieved_at,
                "expires_at_utc": expires_at,
                "expiry_days": str(OUTDOOR_EXPIRY_DAYS),
                "sample_zones_json": json.dumps(zones_json, separators=(",", ":")),
                "disclaimer_en": DISCLAIMER_EN,
                "disclaimer_fa": DISCLAIMER_FA,
            },
        )
        conn.commit()
    finally:
        conn.close()

    validation = validate_outdoor_db(db_path)
    sha256 = hashlib.sha256(db_path.read_bytes()).hexdigest()
    size_bytes = db_path.stat().st_size

    report = {
        "pack_id": "or_outdoor_pilot",
        "dry_run": dry_run,
        "published": False,
        "db_path": str(db_path),
        "size_bytes": size_bytes,
        "sha256": sha256,
        "build_version": build_version,
        "built_at_utc": retrieved_at,
        "expires_at_utc": expires_at,
        "sample_zones": [z.zone_id for z in SAMPLE_ZONES],
        "layer_stats": layer_stats,
        "excluded_sources": [e["source_id"] for e in EXCLUDED_SOURCES],
        "validation": validation,
    }
    report_path = out_dir / "or_outdoor_pilot_report.json"
    report_path.write_text(json.dumps(report, indent=2, sort_keys=True), encoding="utf-8")
    return report


def main() -> None:
    parser = argparse.ArgumentParser(description="Build non-publishing Oregon Outdoor & Forest pilot pack.")
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    parser.add_argument("--cache-dir", type=Path, default=DEFAULT_CACHE_DIR)
    parser.add_argument("--dry-run", action="store_true", default=True, help="Non-publishing dry run (always default).")
    parser.add_argument("--no-cache", action="store_true", help="Disable ArcGIS response caching.")
    args = parser.parse_args()

    # Safety guard: never allow writing into dist/published
    if "published" in args.out_dir.parts:
        raise SystemExit("Refusing to write pilot candidate inside published/ directory.")

    report = build_oregon_outdoor_pilot(
        out_dir=args.out_dir,
        cache_dir=None if args.no_cache else args.cache_dir,
        dry_run=args.dry_run,
    )
    print(json.dumps(report, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()

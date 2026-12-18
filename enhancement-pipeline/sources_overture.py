#!/usr/bin/env python3
"""Optional Overture Maps Transportation GeoParquet ingestion via DuckDB S3 anonymous access."""
from __future__ import annotations

import json
import re
import sqlite3
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
from typing import Any

from geo_utils import encode_polyline6, polyline_bbox_and_bearing
from regions import RegionSpec
from schema import DatasetIngestionStats, record_dataset_stats

OVERTURE_STAC_CATALOG = "https://stac.overturemaps.org/catalog.json"
OVERTURE_S3_BUCKET = "overturemaps-us-west-2"
OVERTURE_S3_REGION = "us-west-2"
OVERTURE_DATASET_ID = "overture_transportation_segments"
OVERTURE_LICENSE = "CDLA-Permissive-2.0 / ODbL-1.0 (OSM derived)"
OVERTURE_ATTRIBUTION = "Overture Maps Foundation / OpenStreetMap contributors"
OVERTURE_RELEASE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}\.\d+$")
FETCH_BATCH_SIZE = 2000


def validate_release_id(release: str) -> str:
    """Validate canonical Overture release identifier (e.g. '2026-12-16.0')."""
    cleaned = (release or "").strip()
    if not OVERTURE_RELEASE_RE.fullmatch(cleaned):
        raise ValueError(
            f"Invalid Overture release identifier {release!r}; expected format YYYY-MM-DD.N"
        )
    return cleaned


def build_overture_s3_prefix(release: str) -> str:
    valid = validate_release_id(release)
    return f"release/{valid}/theme=transportation/type=segment/"


def build_overture_s3_glob(release: str) -> str:
    prefix = build_overture_s3_prefix(release)
    return f"s3://{OVERTURE_S3_BUCKET}/{prefix}*.parquet"


def parse_latest_release_from_catalog(catalog: dict[str, Any]) -> str:
    """Extract canonical release identifier strictly from STAC catalog's top-level 'latest' field."""
    latest = catalog.get("latest")
    if isinstance(latest, str) and latest.strip():
        return validate_release_id(latest)
    raise ValueError(
        "Overture STAC catalog is missing a valid top-level 'latest' release identifier"
    )


def verify_overture_s3_prefix_exists(release: str, timeout: int = 20) -> str:
    """Verify via anonymous S3 ListObjectsV2 HTTPS request that segment GeoParquet files exist."""
    prefix = build_overture_s3_prefix(release)
    list_url = (
        f"https://{OVERTURE_S3_BUCKET}.s3.{OVERTURE_S3_REGION}.amazonaws.com/"
        f"?list-type=2&prefix={prefix}&max-keys=1"
    )
    req = urllib.request.Request(list_url, headers={"User-Agent": "RahYab-EnhancementPipeline/1.0"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            xml_bytes = resp.read()
    except urllib.error.HTTPError as err:
        raise RuntimeError(f"Overture S3 prefix check failed for {release}: HTTP {err.code}") from err
    root = ET.fromstring(xml_bytes)
    keys = [el.text for el in root.findall(".//{*}Key") if el.text and el.text.endswith(".parquet")]
    if not keys:
        raise RuntimeError(
            f"Overture S3 path s3://{OVERTURE_S3_BUCKET}/{prefix} contains no .parquet files"
        )
    return build_overture_s3_glob(release)


def discover_latest_overture_segment_glob(
    timeout: int = 20,
    verify_s3: bool = True,
) -> tuple[str, str]:
    """Resolve and validate the latest Overture transportation segment S3 GeoParquet glob."""
    req = urllib.request.Request(
        OVERTURE_STAC_CATALOG,
        headers={"User-Agent": "RahYab-EnhancementPipeline/1.0"},
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        catalog = json.loads(resp.read().decode("utf-8"))
    release = parse_latest_release_from_catalog(catalog)
    if verify_s3:
        s3_glob = verify_overture_s3_prefix_exists(release, timeout=timeout)
    else:
        s3_glob = build_overture_s3_glob(release)
    return release, s3_glob


def geometry_to_geojson_expr(geometry_sql_type: str) -> str:
    """Return the DuckDB SQL expression converting geometry to GeoJSON for the installed version."""
    norm = (geometry_sql_type or "").strip().upper()
    if "GEOMETRY" in norm:
        return "ST_AsGeoJSON(geometry)"
    if any(tok in norm for tok in ("BLOB", "BYTEA", "VARBINARY", "WKB")):
        return "ST_AsGeoJSON(ST_GeomFromWKB(geometry))"
    raise RuntimeError(f"Unsupported Overture geometry column type in DuckDB: {geometry_sql_type!r}")


def _sql_quote(value: str) -> str:
    return "'" + value.replace("'", "''") + "'"


def _build_overture_query(
    parquet_glob: str,
    schema_cols: dict[str, str],
) -> tuple[str, list[str]]:
    required = {"id", "subtype", "class", "geometry", "bbox"}
    missing = required - set(schema_cols)
    if missing:
        raise RuntimeError(f"Overture Parquet schema missing required columns: {sorted(missing)}")

    geom_expr = geometry_to_geojson_expr(schema_cols["geometry"])
    select_parts: list[tuple[str, str]] = [
        ("id", "id"),
        ("class", "class"),
        ("subclass", "subclass" if "subclass" in schema_cols else "NULL::VARCHAR"),
        ("primary_name", 'names."primary"' if "names" in schema_cols else "NULL::VARCHAR"),
        ("routes", "routes" if "routes" in schema_cols else "NULL"),
        ("road_flags", "road_flags" if "road_flags" in schema_cols else "NULL"),
        ("road_surface", "road_surface" if "road_surface" in schema_cols else "NULL"),
        ("level_rules", "level_rules" if "level_rules" in schema_cols else "NULL"),
        ("speed_limits", "speed_limits" if "speed_limits" in schema_cols else "NULL"),
        ("access_restrictions", "access_restrictions" if "access_restrictions" in schema_cols else "NULL"),
        ("geojson", geom_expr),
    ]
    cols_sql = ",\n                ".join(f"{expr} AS {alias}" for alias, expr in select_parts)
    query = f"""
        SELECT
                {cols_sql}
        FROM read_parquet({_sql_quote(parquet_glob)}, hive_partitioning=1)
        WHERE subtype = 'road'
          AND class IN ('motorway', 'trunk', 'primary', 'secondary', 'tertiary')
          AND bbox.xmin <= ? AND bbox.xmax >= ?
          AND bbox.ymin <= ? AND bbox.ymax >= ?
    """
    return query, [alias for alias, _ in select_parts]


def make_skipped_overture_stats(
    reason_key: str,
    release: str = "",
    source_url: str = OVERTURE_STAC_CATALOG,
    extra_reasons: dict[str, int] | None = None,
) -> DatasetIngestionStats:
    reasons: dict[str, int] = {reason_key: 1}
    if extra_reasons:
        reasons.update(extra_reasons)
    return DatasetIngestionStats(
        dataset_id=OVERTURE_DATASET_ID,
        source_agency="Overture Maps Foundation",
        dataset_name=(
            f"Overture Maps Transportation Segments ({release})"
            if release
            else "Overture Maps Transportation Segments (GeoParquet)"
        ),
        source_url=source_url,
        source_pub_date=release,
        license=OVERTURE_LICENSE,
        attribution=OVERTURE_ATTRIBUTION,
        records_downloaded=0,
        records_accepted=0,
        records_rejected=0,
        rejection_reasons=reasons,
    )


def ingest_overture_transportation(
    conn: sqlite3.Connection,
    region: RegionSpec,
    batch_size: int = FETCH_BATCH_SIZE,
    release_override: str | None = None,
) -> DatasetIngestionStats:
    """
    Stream Overture Maps transportation GeoParquet segments from AWS S3 (anonymous) for `region.bbox`.
    If `duckdb` is not installed, records an honest skipped status and returns cleanly.
    """
    reasons: dict[str, int] = {}
    try:
        import duckdb  # type: ignore
    except ImportError:
        stats = make_skipped_overture_stats("duckdb_not_installed_skipped")
        record_dataset_stats(conn, stats)
        return stats

    if release_override:
        release = validate_release_id(release_override)
        parquet_glob = verify_overture_s3_prefix_exists(release)
    else:
        release, parquet_glob = discover_latest_overture_segment_glob()

    stats = DatasetIngestionStats(
        dataset_id=OVERTURE_DATASET_ID,
        source_agency="Overture Maps Foundation",
        dataset_name=f"Overture Maps Transportation Segments ({release})",
        source_url=parquet_glob,
        source_pub_date=release,
        license=OVERTURE_LICENSE,
        attribution=OVERTURE_ATTRIBUTION,
        rejection_reasons=reasons,
    )

    min_lon, min_lat, max_lon, max_lat = region.bbox
    con = duckdb.connect(":memory:")
    try:
        con.execute("INSTALL spatial;")
        con.execute("LOAD spatial;")
        con.execute("INSTALL httpfs;")
        con.execute("LOAD httpfs;")
        con.execute(f"SET s3_region='{OVERTURE_S3_REGION}';")
        con.execute("SET s3_url_style='vhost';")
        con.execute("SET preserve_insertion_order=false;")

        desc_rows = con.execute(
            f"DESCRIBE SELECT * FROM read_parquet({_sql_quote(parquet_glob)}, hive_partitioning=1) LIMIT 0"
        ).fetchall()
        schema_cols = {str(row[0]): str(row[1]) for row in desc_rows}
        query, col_names = _build_overture_query(parquet_glob, schema_cols)
        idx = {name: i for i, name in enumerate(col_names)}

        cursor = con.execute(query, [max_lon, min_lon, max_lat, min_lat])
        insert_sql = """
            INSERT INTO road_segments(
                dataset_id, source_record_id, source_pub_date, road_name, route_ref, road_identifier,
                functional_class, highway_type, is_ramp, is_divided, oneway, travel_direction,
                bearing_deg, z_level_start, z_level_end, speed_limit_mph, through_lanes, turn_lanes,
                surface, aadt, restrictions_json, polyline, min_lat, min_lon, max_lat, max_lon,
                confidence, attributes_json
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """
        while True:
            batch = cursor.fetchmany(batch_size)
            if not batch:
                break
            rows_to_insert: list[tuple[Any, ...]] = []
            for row in batch:
                stats.records_downloaded += 1
                geojson_str = row[idx["geojson"]]
                if not geojson_str:
                    stats.records_rejected += 1
                    reasons["missing_geojson"] = reasons.get("missing_geojson", 0) + 1
                    continue
                try:
                    geom = json.loads(geojson_str)
                except Exception:
                    stats.records_rejected += 1
                    reasons["invalid_geojson"] = reasons.get("invalid_geojson", 0) + 1
                    continue
                coords = geom.get("coordinates") or []
                if geom.get("type") != "LineString" or len(coords) < 2:
                    stats.records_rejected += 1
                    reasons["non_linestring"] = reasons.get("non_linestring", 0) + 1
                    continue
                norm = polyline_bbox_and_bearing([(c[1], c[0]) for c in coords if len(c) >= 2])
                if norm is None:
                    stats.records_rejected += 1
                    reasons["invalid_coords"] = reasons.get("invalid_coords", 0) + 1
                    continue
                pts, (b_min_lat, b_min_lon, b_max_lat, b_max_lon), brg = norm

                cls = row[idx["class"]]
                subcls = row[idx["subclass"]]
                pname = row[idx["primary_name"]]
                routes = row[idx["routes"]]
                flags = row[idx["road_flags"]]
                surfaces = row[idx["road_surface"]]
                level_rules = row[idx["level_rules"]]
                spd_limits = row[idx["speed_limits"]]
                access_rules = row[idx["access_restrictions"]]

                oneway, travel_dir = extract_overture_oneway(access_rules)
                if oneway == "TF" and brg is not None:
                    brg = (brg + 180.0) % 360.0

                route_ref = extract_overture_route_ref(routes)
                is_ramp = 1 if (subcls == "link" or has_overture_road_flag(flags, "is_link")) else 0
                spd_mph = extract_overture_speed_mph(spd_limits)
                surface = extract_overture_surface(surfaces)
                z_start, z_end = extract_overture_z_levels(level_rules)
                attrs: dict[str, Any] = {}
                if has_overture_road_flag(flags, "is_bridge"):
                    attrs["is_bridge"] = True
                if has_overture_road_flag(flags, "is_tunnel"):
                    attrs["is_tunnel"] = True
                if spd_mph is None and spd_limits:
                    attrs["speed_limits_uncollapsed"] = True
                attrs_json = json.dumps(attrs, separators=(",", ":")) if attrs else None
                ident = route_ref or (str(pname).strip().upper() if pname else None)

                rows_to_insert.append(
                    (
                        stats.dataset_id,
                        str(row[idx["id"]]),
                        release,
                        str(pname).strip() if pname else None,
                        route_ref,
                        ident,
                        str(cls) if cls else None,
                        str(subcls or cls) if (subcls or cls) else None,
                        is_ramp,
                        None,
                        oneway,
                        travel_dir,
                        brg,
                        z_start,
                        z_end,
                        spd_mph,
                        None,
                        None,
                        surface,
                        None,
                        None,
                        encode_polyline6(pts),
                        b_min_lat,
                        b_min_lon,
                        b_max_lat,
                        b_max_lon,
                        0.78,
                        attrs_json,
                    )
                )
                stats.records_accepted += 1

            if rows_to_insert:
                conn.executemany(insert_sql, rows_to_insert)
    finally:
        con.close()

    record_dataset_stats(conn, stats)
    return stats


def _is_full_segment_between(between: Any) -> bool:
    if between is None:
        return True
    if isinstance(between, (list, tuple)) and len(between) == 2:
        try:
            return float(between[0]) <= 0.02 and float(between[1]) >= 0.98
        except (TypeError, ValueError):
            return False
    return False


def _is_unconditional_car_when(when: Any) -> bool:
    if not when:
        return True
    if not isinstance(when, dict):
        return False
    # Reject time-dependent, heading-specific, or restricted-vehicle rules for general speed limit
    if when.get("during") or when.get("heading") or when.get("using") or when.get("recognized"):
        return False
    if when.get("vehicle"):
        return False
    modes = when.get("mode")
    if modes and "motor_vehicle" not in modes and "car" not in modes:
        return False
    return True


def has_overture_road_flag(raw: Any, target_flag: str) -> bool:
    if not raw or not isinstance(raw, list):
        return False
    for entry in raw:
        if not isinstance(entry, dict):
            continue
        vals = entry.get("values")
        if isinstance(vals, list) and target_flag in vals:
            return True
    return False


def extract_overture_speed_mph(raw: Any) -> int | None:
    """
    Extract a single unambiguous, non-variable, car-applicable posted speed limit in mph.
    Returns None when entries conflict across sub-ranges, are variable, or are conditional.
    """
    if not raw or not isinstance(raw, list):
        return None
    full_values: set[int] = set()
    partial_values: set[int] = set()
    has_non_full_or_conditional = False
    for entry in raw:
        if not isinstance(entry, dict):
            continue
        if entry.get("is_max_speed_variable"):
            return None
        mx = entry.get("max_speed")
        if not isinstance(mx, dict):
            continue
        val = mx.get("value")
        unit = str(mx.get("unit") or "").strip().lower()
        if not isinstance(val, (int, float)) or val <= 0:
            continue
        if unit in {"km/h", "kmh", "kph"}:
            mph = int(round(val * 0.621371))
        elif unit == "mph":
            mph = int(round(val))
        else:
            continue
        if not (5 <= mph <= 85):
            continue
        if not _is_unconditional_car_when(entry.get("when")):
            has_non_full_or_conditional = True
            continue
        if _is_full_segment_between(entry.get("between")):
            full_values.add(mph)
        else:
            has_non_full_or_conditional = True
            partial_values.add(mph)

    if len(full_values) == 1 and not partial_values:
        return next(iter(full_values))
    if not full_values and len(partial_values) == 1 and not has_non_full_or_conditional:
        return next(iter(partial_values))
    # If all valid unconditional entries agree on one exact speed value, safe to keep
    all_vals = full_values | partial_values
    if len(all_vals) == 1 and full_values:
        return next(iter(all_vals))
    return None


def extract_overture_oneway(access_restrictions: Any) -> tuple[str | None, str | None]:
    """Derive one-way code ('FT'/'TF') strictly from unconditional denied-heading rules."""
    if not access_restrictions or not isinstance(access_restrictions, list):
        return None, None
    denied_headings: set[str] = set()
    for rule in access_restrictions:
        if not isinstance(rule, dict):
            continue
        if str(rule.get("access_type") or "").lower() != "denied":
            continue
        if not _is_full_segment_between(rule.get("between")):
            continue
        when = rule.get("when")
        if not isinstance(when, dict):
            continue
        if when.get("during") or when.get("using") or when.get("recognized") or when.get("vehicle"):
            continue
        modes = when.get("mode")
        if modes and "motor_vehicle" not in modes and "car" not in modes:
            continue
        heading = str(when.get("heading") or "").strip().lower()
        if heading in {"backward", "forward"}:
            denied_headings.add(heading)
    if denied_headings == {"backward"}:
        return "FT", "FT"
    if denied_headings == {"forward"}:
        return "TF", "TF"
    return None, None


def extract_overture_route_ref(routes: Any) -> str | None:
    """Format primary structured Overture route reference (e.g. 'I-5', 'US-101', 'OR-126')."""
    if not routes or not isinstance(routes, list):
        return None
    best: tuple[int, str] | None = None
    for route in routes:
        if not isinstance(route, dict):
            continue
        if not _is_full_segment_between(route.get("between")):
            continue
        ref = str(route.get("ref") or "").strip()
        net = str(route.get("network") or "").strip().upper()
        if not ref:
            continue
        if net == "US:I":
            cand = (1, f"I-{ref}")
        elif net == "US:US":
            cand = (2, f"US-{ref}")
        elif net.startswith("US:") and len(net.split(":")) == 2:
            state = net.split(":")[1]
            cand = (3, f"{state}-{ref}")
        elif net.startswith("US:") and "BUSINESS" in net:
            state = net.split(":")[1]
            cand = (4, f"{state}-{ref} BUS")
        else:
            cand = (5, ref)
        if best is None or cand[0] < best[0]:
            best = cand
    return best[1] if best else None


def extract_overture_surface(raw: Any) -> str | None:
    if not raw or not isinstance(raw, list):
        return None
    vals: set[str] = set()
    for entry in raw:
        if not isinstance(entry, dict):
            continue
        if not _is_full_segment_between(entry.get("between")):
            continue
        val = str(entry.get("value") or "").strip().lower()
        if val:
            vals.add(val)
    return next(iter(vals)) if len(vals) == 1 else None


def extract_overture_z_levels(raw: Any) -> tuple[int | None, int | None]:
    if not raw or not isinstance(raw, list):
        return None, None
    z_start: int | None = None
    z_end: int | None = None
    for entry in raw:
        if not isinstance(entry, dict):
            continue
        val = entry.get("value")
        if not isinstance(val, int) or isinstance(val, bool):
            continue
        between = entry.get("between")
        if between is None:
            z_start = val
            z_end = val
        elif isinstance(between, (list, tuple)) and len(between) == 2:
            try:
                lo, hi = float(between[0]), float(between[1])
            except (TypeError, ValueError):
                continue
            if lo <= 0.05:
                z_start = val
            if hi >= 0.95:
                z_end = val
    return z_start, z_end

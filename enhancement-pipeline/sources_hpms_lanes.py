#!/usr/bin/env python3
"""Optional FHWA HPMS (42um-tgh5) lane-count ingestion with keyset pagination, revision pinning, and exact bbox intersection."""
from __future__ import annotations

import hashlib
import json
import sqlite3
import ssl
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Callable

from geo_utils import (
    bbox_intersects_bbox,
    encode_polyline6,
    polyline_bbox_and_bearing,
    polyline_intersects_bbox,
)
from regions import RegionSpec
from schema import DatasetIngestionStats, record_dataset_stats

HPMS_URL = "https://data.transportation.gov/resource/42um-tgh5.json"
HPMS_VIEW_META_URL = "https://data.transportation.gov/api/views/42um-tgh5.json"
STATE_FIPS: dict[str, str] = {"or": "41", "wa": "53", "ca-north": "06", "ca-south": "06"}
SSL_CTX = ssl.create_default_context()
RETRYABLE_HTTP_CODES = {429, 500, 502, 503, 504}
HPMS_SELECT_FIELDS = (
    "shapeid,route_id,routename,f_system,facility_type,through_lanes,dir_through_lanes,"
    "counter_peak_lanes,peak_lanes,speed_limit,year_record,begin_point,end_point,"
    "sectionlength,is_restricted,managed_lanes,managed_lanes_type,turn_lanes_l,"
    "turn_lanes_r,access_control,line"
)
INSERT_SEGMENT_SQL = """
    INSERT INTO road_segments(
        dataset_id, source_record_id, source_pub_date, road_name, route_ref, road_identifier,
        functional_class, highway_type, is_ramp, is_divided, oneway, travel_direction,
        bearing_deg, z_level_start, z_level_end, speed_limit_mph, through_lanes, turn_lanes,
        surface, aadt, restrictions_json, polyline, min_lat, min_lon, max_lat, max_lon,
        confidence, attributes_json
    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
"""


class HpmsError(RuntimeError):
    """Base error for HPMS ingestion integrity or network failures."""


class HpmsFetchError(HpmsError):
    """Raised when transient HTTP/network failures exhaust bounded retries."""


class HpmsRevisionDriftError(HpmsError):
    """Raised when source revision or row count changes during extraction."""


class HpmsPaginationError(HpmsError):
    """Raised on repeated pages, missing shapeid, or stalled keyset cursor."""


class HpmsReconciliationError(HpmsError):
    """Raised when extracted unique IDs do not reconcile with the pinned source count."""


@dataclass
class HpmsIngestionReport:
    stats: DatasetIngestionStats
    source_revision: str = ""
    expected_count: int = 0
    unique_source_ids: int = 0
    duplicate_source_rows: int = 0
    inserted_parts: int = 0
    pages_fetched: int = 0
    is_partial: bool = False
    publish_eligible: bool = True
    reconciled: bool = False
    cache_used: bool = False
    max_records_limit: int | None = None
    extra: dict[str, Any] = field(default_factory=dict)

    def to_metadata_dict(self) -> dict[str, Any]:
        return {
            "source_revision": self.source_revision,
            "expected_count": self.expected_count,
            "unique_source_ids": self.unique_source_ids,
            "duplicate_source_rows": self.duplicate_source_rows,
            "inserted_parts": self.inserted_parts,
            "pages_fetched": self.pages_fetched,
            "is_partial": self.is_partial,
            "publish_eligible": self.publish_eligible,
            "reconciled": self.reconciled,
            "cache_used": self.cache_used,
            "max_records_limit": self.max_records_limit,
        }


HttpGetJsonFn = Callable[[str, float], tuple[Any, dict[str, str]]]
SleepFn = Callable[[float], None]


def _default_http_get_json(url: str, timeout: float) -> tuple[Any, dict[str, str]]:
    req = urllib.request.Request(url, headers={"User-Agent": "RahYab-EnhancementPipeline/2.0"})
    with urllib.request.urlopen(req, timeout=timeout, context=SSL_CTX) as resp:
        headers = {k.lower(): v for k, v in resp.headers.items()}
        payload = json.loads(resp.read().decode("utf-8", errors="replace"))
        return payload, headers


def _fetch_with_retries(
    url: str,
    http_get_json: HttpGetJsonFn,
    sleep_fn: SleepFn,
    max_retries: int = 4,
    timeout: float = 60.0,
    base_backoff_s: float = 1.0,
) -> tuple[Any, dict[str, str]]:
    last_err: Exception | None = None
    for attempt in range(max_retries + 1):
        try:
            return http_get_json(url, timeout)
        except urllib.error.HTTPError as err:
            last_err = err
            if err.code not in RETRYABLE_HTTP_CODES or attempt >= max_retries:
                raise HpmsFetchError(f"HPMS HTTP {err.code} after {attempt + 1} attempts: {url}") from err
        except (urllib.error.URLError, TimeoutError, OSError, json.JSONDecodeError) as err:
            last_err = err
            if attempt >= max_retries:
                raise HpmsFetchError(f"HPMS fetch failed after {attempt + 1} attempts: {err}") from err
        sleep_fn(base_backoff_s * (2 ** attempt))
    raise HpmsFetchError(f"HPMS fetch exhausted retries: {last_err}")


def _bump(reasons: dict[str, int], reason: str) -> None:
    reasons[reason] = reasons.get(reason, 0) + 1


def _to_int(val: Any, min_val: int = 1, max_val: int = 20) -> int | None:
    if val is None or val == "":
        return None
    try:
        n = int(round(float(str(val).strip())))
        return n if min_val <= n <= max_val else None
    except (TypeError, ValueError):
        return None


def _to_float(val: Any) -> float | None:
    if val is None or val == "":
        return None
    try:
        return float(str(val).strip())
    except (TypeError, ValueError):
        return None


def _parse_shapeid(row: dict[str, Any]) -> int:
    raw = row.get("shapeid")
    if raw is None or str(raw).strip() == "":
        raise HpmsPaginationError("HPMS row missing required unique 'shapeid' identifier")
    try:
        text = str(raw).strip()
        if "." in text:
            num = float(text)
            if not num.is_integer():
                raise ValueError(f"Non-integer shapeid: {raw}")
            return int(num)
        return int(text)
    except ValueError as err:
        raise HpmsPaginationError(f"HPMS row has non-numeric shapeid '{raw}'") from err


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


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def _query_url(base_url: str, params: dict[str, str]) -> str:
    return f"{base_url}?{urllib.parse.urlencode(params)}"


def _pin_source_revision(
    where: str,
    http_get_json: HttpGetJsonFn,
    sleep_fn: SleepFn,
    max_retries: int,
    timeout: float,
) -> tuple[str, int, int]:
    meta_payload, meta_hdrs = _fetch_with_retries(
        HPMS_VIEW_META_URL, http_get_json, sleep_fn, max_retries=max_retries, timeout=timeout
    )
    rows_updated = str((meta_payload or {}).get("rowsUpdatedAt") or "") if isinstance(meta_payload, dict) else ""
    view_modified = str((meta_payload or {}).get("viewLastModified") or "") if isinstance(meta_payload, dict) else ""
    last_mod_hdr = meta_hdrs.get("x-soda2-truth-last-modified") or meta_hdrs.get("last-modified") or ""
    count_url = _query_url(
        HPMS_URL,
        {"$select": "count(*) as c, count(distinct shapeid) as d", "$where": where},
    )
    count_rows, count_hdrs = _fetch_with_retries(
        count_url, http_get_json, sleep_fn, max_retries=max_retries, timeout=timeout
    )
    if not isinstance(count_rows, list) or not count_rows:
        raise HpmsFetchError("HPMS count query returned empty or invalid response")
    c_row = count_rows[0]
    total_cnt = int(c_row.get("c") or 0)
    distinct_cnt = int(c_row.get("d") or total_cnt)
    if distinct_cnt != total_cnt:
        raise HpmsReconciliationError(
            f"HPMS source shapeid is not unique for filter ({distinct_cnt} distinct vs {total_cnt} rows)"
        )
    truth_mod = count_hdrs.get("x-soda2-truth-last-modified") or count_hdrs.get("last-modified") or last_mod_hdr
    rev = f"rows={rows_updated};view={view_modified};mod={truth_mod};count={total_cnt}"
    return rev, total_cnt, distinct_cnt


def _cache_paths(cache_dir: Path, fips: str, revision: str, where: str) -> tuple[Path, Path]:
    key = hashlib.sha256(f"{fips}|{revision}|{where}".encode("utf-8")).hexdigest()[:16]
    base = cache_dir / "hpms" / f"hpms_state{fips}_{key}"
    return base.with_suffix(".jsonl"), base.with_suffix(".meta.json")


def _load_valid_cache(
    jsonl_path: Path,
    meta_path: Path,
    expected_revision: str,
    expected_count: int,
) -> bool:
    if not (jsonl_path.exists() and meta_path.exists()):
        return False
    try:
        meta = json.loads(meta_path.read_text(encoding="utf-8"))
        if meta.get("revision") != expected_revision:
            return False
        if int(meta.get("unique_ids", -1)) != expected_count or int(meta.get("row_count", -1)) != expected_count:
            return False
        if not meta.get("sha256") or _sha256_file(jsonl_path) != meta["sha256"]:
            return False
        return True
    except (OSError, ValueError, TypeError, json.JSONDecodeError):
        return False


def _process_hpms_row(
    row: dict[str, Any],
    shapeid: int,
    region: RegionSpec,
    dataset_id: str,
    source_revision: str,
    reasons: dict[str, int],
    stats: DatasetIngestionStats,
    batch: list[tuple[Any, ...]],
) -> tuple[int, int]:
    """Process one HPMS row, appending accepted segment parts to batch. Returns (latest_year, parts_added)."""
    total_l = _to_int(row.get("through_lanes"))
    dir_l = _to_int(row.get("dir_through_lanes"))
    opp_l = _to_int(row.get("counter_peak_lanes"))
    if total_l is None and dir_l is None:
        stats.records_rejected += 1
        _bump(reasons, "missing_lane_count")
        return 0, 0
    if dir_l is not None and total_l is not None and dir_l > total_l:
        stats.records_rejected += 1
        _bump(reasons, "contradictory_lane_counts")
        return 0, 0
    if opp_l is not None and total_l is not None and opp_l > total_l:
        stats.records_rejected += 1
        _bump(reasons, "contradictory_counter_peak_lanes")
        return 0, 0

    yr = _to_int(row.get("year_record"), min_val=1990, max_val=2100) or 0
    paths = _extract_paths(row.get("line"))
    if not paths:
        stats.records_rejected += 1
        _bump(reasons, "missing_geometry")
        return yr, 0

    # FHWA HPMS facility_type: 1=one-way roadway, 2=two-way roadway, 4=ramp, 5=non-mainline, 6=non-inventory
    fac = str(row.get("facility_type") or "").strip()
    is_oneway = fac == "1"
    is_ramp = 1 if fac == "4" else 0
    scope = "directional_hpms" if (dir_l is not None or is_oneway) else "total_hpms"
    verified_dir_through = dir_l if dir_l is not None else (total_l if is_oneway else None)
    # HPMS speed_limit is posted speed limit in mph; reject outliers outside plausible US limits
    spd = _to_int(row.get("speed_limit"), min_val=5, max_val=85)
    r_id = str(row.get("route_id") or "").strip() or None
    r_name = str(row.get("routename") or "").strip() or r_id
    pub_dt = f"{yr}-01-01" if yr >= 2000 else ""
    parts_added = 0
    for idx, pts in enumerate(paths):
        norm = polyline_bbox_and_bearing(pts)
        if norm is None:
            continue
        npts, (min_lat, min_lon, max_lat, max_lon), brg = norm
        # True bbox + exact Liang-Barsky segment-rectangle intersection so border crossings never vanish
        if not bbox_intersects_bbox(min_lat, min_lon, max_lat, max_lon, region.bbox, pad_deg=0.0):
            continue
        if not polyline_intersects_bbox(npts, region.bbox, pad_deg=0.0):
            continue
        extra = {
            "lane_count_scope": scope,
            "total_lanes": total_l,
            "dir_through_lanes": dir_l,
            "directional_lanes": verified_dir_through,
            "counter_peak_lanes": opp_l,
            "is_oneway": is_oneway,
            "facility_type": fac or None,
            "f_system": str(row.get("f_system") or "").strip() or None,
            "year_record": yr or None,
            "speed_limit_mph": spd,
            "speed_limit_units": "mph" if spd is not None else None,
            "is_restricted": row.get("is_restricted"),
            "managed_lanes": row.get("managed_lanes"),
            "managed_lanes_type": row.get("managed_lanes_type"),
            # HPMS turn_lanes_l/r are coded facility flags (1..6), NOT lane-arrow counts
            "turn_lanes_l_code": str(row.get("turn_lanes_l") or "").strip() or None,
            "turn_lanes_r_code": str(row.get("turn_lanes_r") or "").strip() or None,
            "access_control": str(row.get("access_control") or "").strip() or None,
            "begin_point": _to_float(row.get("begin_point")),
            "end_point": _to_float(row.get("end_point")),
            "sectionlength": _to_float(row.get("sectionlength")),
            "source_feature_id": str(shapeid),
            "part_index": idx,
            "source_revision": source_revision,
        }
        batch.append((
            dataset_id, f"{shapeid}:p{idx}", pub_dt,
            r_name, r_id, r_id.upper() if r_id else None,
            str(row.get("f_system") or "") or None, "hpms_arterial", is_ramp,
            1 if is_oneway else 0, "FT" if is_oneway else "BOTH", None, brg, None, None,
            spd, verified_dir_through, None, None, None, None,
            encode_polyline6(npts), min_lat, min_lon, max_lat, max_lon, 0.82,
            json.dumps(extra, separators=(",", ":")),
        ))
        parts_added += 1

    if parts_added > 0:
        stats.records_accepted += 1
    else:
        stats.records_rejected += 1
        _bump(reasons, "outside_region_bbox")
    return yr, parts_added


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


def ingest_hpms_lanes_with_report(
    conn: sqlite3.Connection,
    region: RegionSpec,
    max_records: int | None = None,
    page_size: int = 5000,
    cache_dir: Path | None = None,
    max_retries: int = 4,
    timeout: float = 60.0,
    http_get_json: HttpGetJsonFn = _default_http_get_json,
    sleep_fn: SleepFn = time.sleep,
) -> HpmsIngestionReport:
    if page_size <= 0:
        raise ValueError("page_size must be positive")
    if max_records is not None and max_records <= 0:
        raise ValueError("max_records must be positive or None")

    fips = STATE_FIPS.get(region.region_id)
    reasons: dict[str, int] = {}
    stats = make_skipped_hpms_stats("__init__")
    stats.rejection_reasons = reasons
    report = HpmsIngestionReport(stats=stats, max_records_limit=max_records)
    if not fips:
        _bump(reasons, "no_state_fips")
        report.publish_eligible = False
        record_dataset_stats(conn, stats)
        return report

    where = f"stateid='{fips}' AND f_system IN ('1','2','3') AND (through_lanes IS NOT NULL OR dir_through_lanes IS NOT NULL)"
    rev, expected_count, _ = _pin_source_revision(where, http_get_json, sleep_fn, max_retries, timeout)
    report.source_revision = rev
    report.expected_count = expected_count

    is_partial = max_records is not None and max_records < expected_count
    report.is_partial = is_partial
    report.publish_eligible = not is_partial
    if is_partial:
        _bump(reasons, "partial_sample_limit")

    seen_ids: set[int] = set()
    latest_year = 0
    batch: list[tuple[Any, ...]] = []
    cache_jsonl: Path | None = None
    cache_meta: Path | None = None
    cache_writer = None
    cache_tmp: Path | None = None

    def flush_batch() -> None:
        if batch:
            conn.executemany(INSERT_SEGMENT_SQL, batch)
            batch.clear()

    if cache_dir is not None and max_records is None:
        cache_jsonl, cache_meta = _cache_paths(cache_dir, fips, rev, where)
        if _load_valid_cache(cache_jsonl, cache_meta, rev, expected_count):
            report.cache_used = True
            with cache_jsonl.open("r", encoding="utf-8") as cf:
                for line in cf:
                    row = json.loads(line)
                    sid = _parse_shapeid(row)
                    if sid in seen_ids:
                        report.duplicate_source_rows += 1
                        _bump(reasons, "duplicate_source_id")
                        continue
                    seen_ids.add(sid)
                    stats.records_downloaded += 1
                    yr, added = _process_hpms_row(row, sid, region, stats.dataset_id, rev, reasons, stats, batch)
                    latest_year = max(latest_year, yr)
                    report.inserted_parts += added
                    if len(batch) >= page_size:
                        flush_batch()
            flush_batch()
            report.unique_source_ids = len(seen_ids)
            if report.unique_source_ids != expected_count:
                raise HpmsReconciliationError(
                    f"Cached HPMS snapshot mismatch: {report.unique_source_ids} vs pinned {expected_count}"
                )
            report.reconciled = True
            if latest_year >= 2000:
                stats.source_pub_date = f"{latest_year}-01-01"
            record_dataset_stats(conn, stats)
            return report
        # Prepare atomic cache write for full run
        cache_jsonl.parent.mkdir(parents=True, exist_ok=True)
        cache_tmp = cache_jsonl.with_suffix(".jsonl.tmp")
        cache_tmp.unlink(missing_ok=True)
        cache_writer = cache_tmp.open("w", encoding="utf-8")

    try:
        last_shapeid: int | None = None
        seen_page_signatures: set[tuple[int, int, int]] = set()
        remaining = max_records
        while remaining is None or remaining > 0:
            limit = page_size if remaining is None else min(page_size, remaining)
            page_where = where if last_shapeid is None else f"{where} AND shapeid > {last_shapeid}"
            url = _query_url(HPMS_URL, {
                "$select": HPMS_SELECT_FIELDS,
                "$where": page_where,
                "$order": "shapeid ASC",
                "$limit": str(limit),
            })
            rows, _ = _fetch_with_retries(url, http_get_json, sleep_fn, max_retries=max_retries, timeout=timeout)
            if not isinstance(rows, list):
                raise HpmsFetchError("HPMS page response was not a JSON array")
            report.pages_fetched += 1
            if not rows:
                break

            page_ids = [_parse_shapeid(r) for r in rows]
            sig = (len(page_ids), page_ids[0], page_ids[-1])
            if sig in seen_page_signatures:
                raise HpmsPaginationError(f"Repeated HPMS page detected: signature={sig}")
            seen_page_signatures.add(sig)

            page_max_id = last_shapeid
            for row, sid in zip(rows, page_ids):
                if last_shapeid is not None and sid <= last_shapeid:
                    raise HpmsPaginationError(f"HPMS keyset cursor stalled/regressed: {sid} <= {last_shapeid}")
                if sid in seen_ids:
                    report.duplicate_source_rows += 1
                    _bump(reasons, "duplicate_source_id")
                    raise HpmsPaginationError(f"Duplicate HPMS shapeid across pages: {sid}")
                seen_ids.add(sid)
                if page_max_id is None or sid > page_max_id:
                    page_max_id = sid
                if cache_writer is not None:
                    cache_writer.write(json.dumps(row, separators=(",", ":")) + "\n")
                stats.records_downloaded += 1
                yr, added = _process_hpms_row(row, sid, region, stats.dataset_id, rev, reasons, stats, batch)
                latest_year = max(latest_year, yr)
                report.inserted_parts += added
            flush_batch()
            last_shapeid = page_max_id
            if remaining is not None:
                remaining -= len(rows)
            if len(rows) < limit:
                break

        # Verify source did not change during extraction
        post_rev, post_count, _ = _pin_source_revision(where, http_get_json, sleep_fn, max_retries, timeout)
        if post_rev != rev or post_count != expected_count:
            raise HpmsRevisionDriftError(
                f"HPMS source changed during extraction: before=({rev}) after=({post_rev})"
            )

        report.unique_source_ids = len(seen_ids)
        if max_records is None or report.unique_source_ids == expected_count:
            if report.unique_source_ids != expected_count:
                raise HpmsReconciliationError(
                    f"HPMS unique row count mismatch: got {report.unique_source_ids}, expected {expected_count}"
                )
            report.reconciled = True
            report.is_partial = False
            report.publish_eligible = True
        else:
            report.reconciled = False
            report.is_partial = True
            report.publish_eligible = False

        if cache_writer is not None and cache_tmp is not None and cache_jsonl is not None and cache_meta is not None:
            cache_writer.close()
            cache_writer = None
            if report.reconciled and not report.is_partial:
                digest = _sha256_file(cache_tmp)
                cache_tmp.replace(cache_jsonl)
                meta_tmp = cache_meta.with_suffix(".meta.json.tmp")
                meta_tmp.write_text(json.dumps({
                    "revision": rev,
                    "row_count": report.unique_source_ids,
                    "unique_ids": report.unique_source_ids,
                    "sha256": digest,
                }, indent=2), encoding="utf-8")
                meta_tmp.replace(cache_meta)
            else:
                cache_tmp.unlink(missing_ok=True)
    except Exception:
        if cache_writer is not None:
            cache_writer.close()
        if cache_tmp is not None:
            cache_tmp.unlink(missing_ok=True)
        raise

    if latest_year >= 2000:
        stats.source_pub_date = f"{latest_year}-01-01"
    record_dataset_stats(conn, stats)
    return report


def ingest_hpms_lanes(
    conn: sqlite3.Connection,
    region: RegionSpec,
    max_records: int | None = None,
    page_size: int = 5000,
    cache_dir: Path | None = None,
) -> DatasetIngestionStats:
    """Backward-compatible wrapper returning DatasetIngestionStats with full extraction by default."""
    return ingest_hpms_lanes_with_report(
        conn,
        region,
        max_records=max_records,
        page_size=page_size,
        cache_dir=cache_dir,
    ).stats

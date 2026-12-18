#!/usr/bin/env python3
"""Optional regional OSM PBF lane & highway exit ingestion (pyosmium or osmium-tool CLI)."""
from __future__ import annotations

import json
import re
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path
from typing import Any, Iterable

from geo_utils import encode_polyline6, point_in_bbox, polyline_bbox_and_bearing
from regions import RegionSpec
from schema import DatasetIngestionStats, record_dataset_stats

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
    "lanes", "lanes:forward", "lanes:backward", "lanes:both_ways",
    "turn:lanes", "turn:lanes:forward", "turn:lanes:backward",
    "destination:lanes", "destination:lanes:forward", "destination:lanes:backward",
    "destination:ref:lanes", "destination:ref:lanes:forward", "destination:ref:lanes:backward",
    "change:lanes", "change:lanes:forward", "change:lanes:backward",
    "junction:ref",
)
ALL_LANE_FILTER_TAGS: tuple[str, ...] = CORE_LANE_TAGS + RESTRICTED_LANE_TAGS

GEOFABRIK_REGION_URLS: dict[str, str] = {
    "or": "https://download.geofabrik.de/north-america/us/oregon-latest.osm.pbf",
    "wa": "https://download.geofabrik.de/north-america/us/washington-latest.osm.pbf",
    "ca-north": "https://download.geofabrik.de/north-america/us/california/norcal-latest.osm.pbf",
    "ca-south": "https://download.geofabrik.de/north-america/us/california/socal-latest.osm.pbf",
}

# Strict signed exit number pattern (e.g., "195", "195A", "195B", "12-A", "7")
_VALID_EXIT_TOKEN_RE = re.compile(r"^\d{1,4}(?:-?[A-Za-z])?$")
_ALNUM_EXIT_RE = re.compile(r"\d+(?:-?[A-Za-z])")
_ROUTE_PREFIX_RE = re.compile(r"^(I|US|OR|WA|CA|SR|HWY|MP|MILE|ROUTE|EXIT)\b", re.IGNORECASE)
_VALID_TURN_TOKENS: frozenset[str] = frozenset({
    "left", "right", "through", "slight_left", "slight_right",
    "sharp_left", "sharp_right", "reverse", "merge_to_left", "merge_to_right", "none", "",
})
BATCH_SIZE = 2000


def _bump(reasons: dict[str, int], reason: str) -> None:
    reasons[reason] = reasons.get(reason, 0) + 1


def _clean_text(val: Any) -> str | None:
    if val is None:
        return None
    s = str(val).strip()
    return s if s and s.lower() not in {"none", "null", "n/a", "?"} else None


def _parse_int(val: Any) -> int | None:
    s = _clean_text(val)
    if not s:
        return None
    try:
        n = int(float(s))
        return n if 1 <= n <= 20 else None
    except (ValueError, TypeError):
        return None


def _parse_z_level(val: Any) -> int | None:
    s = _clean_text(val)
    if not s:
        return None
    try:
        z = int(float(s))
        return z if -5 <= z <= 5 else None
    except (ValueError, TypeError):
        return None


def normalize_signed_exit_ref(raw: str | None) -> tuple[str | None, bool, str | None]:
    """Validate an OSM `ref` or `junction:ref` as a genuine signed highway exit number.

    Returns `(normalized_ref, is_alphanumeric, rejection_reason)`.
    Rejects route shields (I-5, US 97, OR 99), mileposts (MP 195), and non-numeric labels.
    """
    cleaned = _clean_text(raw)
    if not cleaned:
        return None, False, "empty_exit_ref"
    # Strip leading "Exit " only if explicitly numeric afterwards? Better to reject "Exit" prefix as ambiguous/non-sign
    if _ROUTE_PREFIX_RE.match(cleaned):
        return None, False, "invalid_exit_ref_route_or_mp"
    parts = [p.strip() for p in cleaned.split(";") if p.strip()]
    if not parts:
        return None, False, "empty_exit_ref"
    valid_parts: list[str] = []
    has_alnum = False
    for p in parts:
        if not _VALID_EXIT_TOKEN_RE.match(p):
            return None, False, "invalid_exit_ref_format"
        norm_p = p.upper().replace("-", "")
        valid_parts.append(norm_p)
        if _ALNUM_EXIT_RE.search(norm_p):
            has_alnum = True
    return ";".join(valid_parts), has_alnum, None


def has_usable_turn_lane_tokens(raw: str | None) -> bool:
    """Return True if `turn:lanes*` preserves valid pipe-delimited slots with >=1 real movement token."""
    cleaned = _clean_text(raw)
    if not cleaned:
        return False
    slots = cleaned.split("|")
    if len(slots) < 1 or len(slots) > 16:
        return False
    has_real_arrow = False
    for slot in slots:
        tokens = [t.strip().lower() for t in slot.split(";")]
        for tok in tokens:
            if tok not in _VALID_TURN_TOKENS:
                return False
            if tok not in ("none", ""):
                has_real_arrow = True
    return has_real_arrow


def _extract_dict_json(props: dict[str, Any], keys: tuple[str, ...]) -> str | None:
    found = {k: v for k in keys if (v := _clean_text(props.get(k))) is not None}
    return json.dumps(found, sort_keys=True, separators=(",", ":")) if found else None


def _is_oneway_flag(highway: str, oneway: str | None) -> str:
    ow = (oneway or "").strip().lower()
    if ow == "-1":
        return "-1"
    if ow in ("yes", "1", "true"):
        return "FT"
    if ow in ("no", "0", "false"):
        return "BOTH"
    if highway in ("motorway", "motorway_link"):
        return "FT"
    return "UNKNOWN"


def _effective_bearing(raw_brg: float | None, oneway_norm: str) -> float | None:
    if raw_brg is None:
        return None
    if oneway_norm == "-1":
        return (raw_brg + 180.0) % 360.0
    return raw_brg


def _resolve_directional_segment_lanes(
    highway: str,
    oneway_norm: str,
    lanes: int | None,
    lanes_fwd: int | None,
    lanes_bwd: int | None,
    turn_lanes: str | None,
    turn_lanes_fwd: str | None,
    turn_lanes_bwd: str | None,
) -> tuple[int | None, str | None, str]:
    """Return `(through_lanes_directional, usable_turn_lanes, lane_count_scope)`.

    STRICT SAFETY RULE:
    - Never divides two-way `lanes` by 2.
    - Populates `through_lanes` only for explicit one-way ways or explicit directional lane counts.
    """
    if oneway_norm in ("FT", "-1"):
        dir_count = lanes_bwd if (oneway_norm == "-1" and lanes_bwd is not None) else (lanes_fwd if lanes_fwd is not None else lanes)
        raw_turns = turn_lanes_bwd if (oneway_norm == "-1" and turn_lanes_bwd) else (turn_lanes_fwd or turn_lanes)
        usable_turns = raw_turns if has_usable_turn_lane_tokens(raw_turns) else None
        scope = "oneway_osm" if dir_count is not None else "uncounted_osm"
        return dir_count, usable_turns, scope

    # Bidirectional way: never divide total `lanes` by 2!
    if lanes_fwd is not None or lanes_bwd is not None:
        dir_turns = turn_lanes_fwd if (turn_lanes_fwd and has_usable_turn_lane_tokens(turn_lanes_fwd)) else (
            turn_lanes_bwd if (turn_lanes_bwd and has_usable_turn_lane_tokens(turn_lanes_bwd)) else None
        )
        return None, dir_turns, "bidirectional_osm"
    return None, None, "total_two_way" if lanes is not None else "uncounted_osm"


def make_skipped_osm_lanes_stats(reason: str, extra_reasons: dict[str, int] | None = None) -> DatasetIngestionStats:
    reasons = {reason: 1}
    if extra_reasons:
        reasons.update(extra_reasons)
    return DatasetIngestionStats(
        dataset_id="osm_lane_ways",
        source_agency="OpenStreetMap Contributors",
        dataset_name="Regional OSM PBF Lane & Highway Exit Data",
        source_url="https://download.geofabrik.de/north-america/us/",
        source_pub_date="",
        license="ODbL 1.0",
        attribution="© OpenStreetMap contributors",
        rejection_reasons=reasons,
    )


def download_geofabrik_pbf(region_id: str, dest_dir: Path, timeout_sec: int = 300) -> Path:
    url = GEOFABRIK_REGION_URLS.get(region_id)
    if not url:
        raise ValueError(f"No Geofabrik PBF URL configured for region '{region_id}'")
    dest_dir.mkdir(parents=True, exist_ok=True)
    dest_path = dest_dir / f"{region_id}-latest.osm.pbf"
    if dest_path.is_file() and dest_path.stat().st_size > 1_000_000:
        return dest_path
    tmp_path = dest_path.with_suffix(".pbf.tmp")
    req = urllib.request.Request(url, headers={"User-Agent": "RahYab-EnhancementPipeline/1.0"})
    with urllib.request.urlopen(req, timeout=timeout_sec) as resp, tmp_path.open("wb") as out:
        shutil.copyfileobj(resp, out, length=1024 * 1024)
    tmp_path.replace(dest_path)
    return dest_path


class _OsmBatchWriter:
    def __init__(self, conn: sqlite3.Connection, region: RegionSpec, pub_date: str):
        self.conn = conn
        self.region = region
        self.pub_date = pub_date
        self.way_reasons: dict[str, int] = {}
        self.exit_reasons: dict[str, int] = {}
        self.way_stats = DatasetIngestionStats(
            dataset_id="osm_lane_ways",
            source_agency="OpenStreetMap Contributors",
            dataset_name="Regional OSM PBF Directional Lane & Turn-Lane Ways",
            source_url=GEOFABRIK_REGION_URLS.get(region.region_id, "https://download.geofabrik.de/"),
            source_pub_date=pub_date,
            license="ODbL 1.0",
            attribution="© OpenStreetMap contributors",
            rejection_reasons=self.way_reasons,
        )
        self.exit_stats = DatasetIngestionStats(
            dataset_id="osm_motorway_junctions",
            source_agency="OpenStreetMap Contributors",
            dataset_name="Regional OSM PBF Signed Highway Exits (motorway_junction & junction:ref)",
            source_url=GEOFABRIK_REGION_URLS.get(region.region_id, "https://download.geofabrik.de/"),
            source_pub_date=pub_date,
            license="ODbL 1.0",
            attribution="© OpenStreetMap contributors",
            rejection_reasons=self.exit_reasons,
        )
        self._olw_batch: list[tuple[Any, ...]] = []
        self._seg_batch: list[tuple[Any, ...]] = []
        self._oen_batch: list[tuple[Any, ...]] = []
        self._ex_batch: list[tuple[Any, ...]] = []

    def add_exit_node(self, node_id: int, lat: float, lon: float, props: dict[str, Any]) -> None:
        self.exit_stats.records_downloaded += 1
        if not point_in_bbox(lat, lon, self.region.bbox, pad_deg=0.0):
            self.exit_stats.records_rejected += 1
            _bump(self.exit_reasons, "outside_region_bbox")
            return
        raw_ref = _clean_text(props.get("ref"))
        norm_ref, is_alnum, rej = normalize_signed_exit_ref(raw_ref)
        if raw_ref is not None and norm_ref is None:
            _bump(self.exit_reasons, rej or "invalid_exit_ref")
        name = _clean_text(props.get("name"))
        exit_to = _clean_text(props.get("exit_to"))
        dest = _clean_text(props.get("destination"))
        dest_ref = _clean_text(props.get("destination:ref"))
        hwy_ref = _clean_text(props.get("highway:ref") or props.get("is_in:highway"))
        self._oen_batch.append((
            node_id, self.pub_date, lat, lon, norm_ref, name, exit_to, dest, dest_ref, hwy_ref,
            1 if is_alnum else 0, 0.93 if norm_ref else 0.72,
        ))
        if norm_ref is not None:
            extra = {k: v for k, v in {
                "osm_node_id": node_id,
                "exit_to": exit_to,
                "destination": dest,
                "destination_ref": dest_ref,
                "is_alphanumeric_ref": is_alnum,
            }.items() if v is not None}
            self._ex_batch.append((
                self.exit_stats.dataset_id, str(node_id), self.pub_date, lat, lon,
                hwy_ref, name, hwy_ref, norm_ref, dest or exit_to or name,
                "motorway_junction", None, None, None, None, 0.93,
                json.dumps(extra, separators=(",", ":")),
            ))
        self.exit_stats.records_accepted += 1
        if len(self._oen_batch) >= BATCH_SIZE:
            self.flush()

    def add_way(self, way_id: int, lat_lon: list[tuple[float, float]], props: dict[str, Any]) -> None:
        highway = (_clean_text(props.get("highway")) or "").lower()
        if highway not in ALLOWED_HIGHWAY_CLASSES:
            return
        has_any_tag = any(_clean_text(props.get(tag)) is not None for tag in ALL_LANE_FILTER_TAGS)
        if not has_any_tag:
            return

        self.way_stats.records_downloaded += 1
        norm = polyline_bbox_and_bearing(lat_lon)
        if norm is None:
            self.way_stats.records_rejected += 1
            _bump(self.way_reasons, "invalid_or_degenerate_geometry")
            return
        pts, (min_lat, min_lon, max_lat, max_lon), raw_brg = norm
        mid_lat = (min_lat + max_lat) * 0.5
        mid_lon = (min_lon + max_lon) * 0.5
        if not point_in_bbox(mid_lat, mid_lon, self.region.bbox, pad_deg=0.0):
            self.way_stats.records_rejected += 1
            _bump(self.way_reasons, "outside_region_bbox")
            return

        oneway_raw = _clean_text(props.get("oneway"))
        oneway_norm = _is_oneway_flag(highway, oneway_raw)
        is_ramp = 1 if highway.endswith("_link") else 0
        eff_brg = _effective_bearing(raw_brg, oneway_norm)
        lanes = _parse_int(props.get("lanes"))
        lanes_fwd = _parse_int(props.get("lanes:forward"))
        lanes_bwd = _parse_int(props.get("lanes:backward"))
        lanes_both = _parse_int(props.get("lanes:both_ways"))
        turn_lanes = _clean_text(props.get("turn:lanes"))
        turn_lanes_fwd = _clean_text(props.get("turn:lanes:forward"))
        turn_lanes_bwd = _clean_text(props.get("turn:lanes:backward"))
        dest_lanes = _extract_dict_json(
            props, ("destination:lanes", "destination:lanes:forward", "destination:lanes:backward")
        )
        dest_ref_lanes = _extract_dict_json(
            props, ("destination:ref:lanes", "destination:ref:lanes:forward", "destination:ref:lanes:backward")
        )
        restricted_json = _extract_dict_json(props, RESTRICTED_LANE_TAGS)
        change_lanes = _extract_dict_json(
            props, ("change:lanes", "change:lanes:forward", "change:lanes:backward")
        )
        raw_jref = _clean_text(props.get("junction:ref"))
        norm_jref, jref_alnum, jref_rej = normalize_signed_exit_ref(raw_jref) if raw_jref else (None, False, None)
        if raw_jref and not norm_jref:
            _bump(self.exit_reasons, f"ramp_{jref_rej or 'invalid_exit_ref'}")
        dest = _clean_text(props.get("destination"))
        dest_ref = _clean_text(props.get("destination:ref"))
        ref = _clean_text(props.get("ref"))
        name = _clean_text(props.get("name"))
        z_lvl = _parse_z_level(props.get("layer"))
        poly = encode_polyline6(pts)
        # Preserve original `oneway=-1` marker in osm_lane_ways so downstream reversal tests verify it explicitly
        stored_oneway = "-1" if oneway_norm == "-1" else (oneway_raw or oneway_norm)

        self._olw_batch.append((
            way_id, self.pub_date, highway, ref, name, stored_oneway, is_ramp,
            lanes, lanes_fwd, lanes_bwd, lanes_both,
            turn_lanes, turn_lanes_fwd, turn_lanes_bwd,
            dest_lanes, dest_ref_lanes, restricted_json, change_lanes,
            norm_jref, dest, dest_ref, z_lvl, eff_brg, poly,
            min_lat, min_lon, max_lat, max_lon, 0.91,
        ))

        through_dir, usable_turns, scope = _resolve_directional_segment_lanes(
            highway, oneway_norm, lanes, lanes_fwd, lanes_bwd,
            turn_lanes, turn_lanes_fwd, turn_lanes_bwd,
        )
        if through_dir is not None or usable_turns is not None or lanes is not None:
            extra = {
                "osm_way_id": way_id,
                "lane_count_scope": scope,
                "total_lanes": lanes,
                "lanes_fwd": lanes_fwd,
                "lanes_bwd": lanes_bwd,
                "lanes_both_ways": lanes_both,
            }
            if restricted_json:
                extra["has_restricted_lanes"] = True
            if dest_lanes:
                extra["has_destination_lanes"] = True
            if norm_jref:
                extra["junction_ref"] = norm_jref
            self._seg_batch.append((
                self.way_stats.dataset_id, str(way_id), self.pub_date, name, ref,
                (ref or name).upper() if (ref or name) else None,
                highway, highway, is_ramp,
                1 if oneway_norm in ("FT", "-1") else 0,
                "TF" if oneway_norm == "-1" else ("FT" if oneway_norm == "FT" else "BOTH"),
                stored_oneway, eff_brg, z_lvl, z_lvl, None, through_dir, usable_turns,
                None, None, restricted_json, poly,
                min_lat, min_lon, max_lat, max_lon, 0.91,
                json.dumps(extra, separators=(",", ":")),
            ))

        # Index exit ramps carrying verified `junction:ref` into highway_exits with ramp geometry & bearing
        if norm_jref is not None and is_ramp:
            lat0, lon0 = (pts[-1] if oneway_norm == "-1" else pts[0])
            extra_ex = {
                "osm_way_id": way_id,
                "destination": dest,
                "destination_ref": dest_ref,
                "is_alphanumeric_ref": jref_alnum,
                "highway": highway,
            }
            self._ex_batch.append((
                self.exit_stats.dataset_id, f"w{way_id}", self.pub_date, lat0, lon0,
                ref, name, ref, norm_jref, dest or name,
                "exit_ramp_junction_ref", None,
                "TF" if oneway_norm == "-1" else "FT", eff_brg, poly, 0.91,
                json.dumps({k: v for k, v in extra_ex.items() if v is not None}, separators=(",", ":")),
            ))

        self.way_stats.records_accepted += 1
        if len(self._olw_batch) >= BATCH_SIZE:
            self.flush()

    def flush(self) -> None:
        if self._olw_batch:
            self.conn.executemany(
                """
                INSERT OR REPLACE INTO osm_lane_ways(
                    way_id, source_pub_date, highway, ref, name, oneway, is_ramp,
                    lanes, lanes_fwd, lanes_bwd, lanes_both_ways,
                    turn_lanes, turn_lanes_fwd, turn_lanes_bwd,
                    destination_lanes, destination_ref_lanes, restricted_lanes, change_lanes,
                    junction_ref, destination, destination_ref, z_level, bearing_deg, polyline,
                    min_lat, min_lon, max_lat, max_lon, confidence
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                self._olw_batch,
            )
            self._olw_batch.clear()
        if self._seg_batch:
            self.conn.executemany(
                """
                INSERT INTO road_segments(
                    dataset_id, source_record_id, source_pub_date, road_name, route_ref, road_identifier,
                    functional_class, highway_type, is_ramp, is_divided, oneway, travel_direction,
                    bearing_deg, z_level_start, z_level_end, speed_limit_mph, through_lanes, turn_lanes,
                    surface, aadt, restrictions_json, polyline, min_lat, min_lon, max_lat, max_lon,
                    confidence, attributes_json
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                self._seg_batch,
            )
            self._seg_batch.clear()
        if self._oen_batch:
            self.conn.executemany(
                """
                INSERT OR REPLACE INTO osm_exit_nodes(
                    node_id, source_pub_date, lat, lon, ref, name, exit_to,
                    destination, destination_ref, highway_ref, is_alphanumeric_ref, confidence
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                self._oen_batch,
            )
            self._oen_batch.clear()
        if self._ex_batch:
            self.conn.executemany(
                """
                INSERT INTO highway_exits(
                    dataset_id, source_record_id, source_pub_date, lat, lon, road_identifier,
                    highway_name, highway_number, exit_number, connection_name, ramp_type,
                    milepoint, travel_direction, bearing_deg, polyline, confidence, attributes_json
                ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                self._ex_batch,
            )
            self._ex_batch.clear()


def ingest_osm_pbf_lanes_and_exits(
    conn: sqlite3.Connection,
    region: RegionSpec,
    pbf_path: Path,
    pub_date: str = "",
) -> list[DatasetIngestionStats]:
    """Extract real OSM lane ways & motorway junctions from `pbf_path` using pyosmium or osmium CLI."""
    if not pbf_path.is_file():
        raise FileNotFoundError(f"OSM PBF file not found: {pbf_path}")
    writer = _OsmBatchWriter(conn, region, pub_date)

    try:
        import osmium  # type: ignore
        use_pyosmium = True
    except ImportError:
        use_pyosmium = False

    if use_pyosmium:
        import osmium  # type: ignore

        class _Handler(osmium.SimpleHandler):
            def node(self, n: Any) -> None:
                if n.tags.get("highway") == "motorway_junction" and n.location.valid():
                    props = {t.k: t.v for t in n.tags}
                    writer.add_exit_node(int(n.id), float(n.location.lat), float(n.location.lon), props)

            def way(self, w: Any) -> None:
                hw = w.tags.get("highway")
                if not hw or hw not in ALLOWED_HIGHWAY_CLASSES:
                    return
                if not any(w.tags.get(tag) for tag in ALL_LANE_FILTER_TAGS):
                    return
                pts = [(float(nd.lat), float(nd.lon)) for nd in w.nodes if nd.location.valid()]
                if len(pts) < 2:
                    return
                props = {t.k: t.v for t in w.tags}
                writer.add_way(int(w.id), pts, props)

        _Handler().apply_file(str(pbf_path), locations=True)
        writer.flush()
    else:
        osmium_bin = shutil.which("osmium")
        if not osmium_bin:
            raise RuntimeError("Neither pyosmium (`osmium` module) nor `osmium` CLI is installed")
        exprs = [f"w/{t}" for t in ALL_LANE_FILTER_TAGS] + ["n/highway=motorway_junction"]
        with tempfile.TemporaryDirectory(prefix="rahyab_adv_osm_") as tmpdir:
            filtered = Path(tmpdir) / "filtered.osm.pbf"
            res = subprocess.run(
                [osmium_bin, "tags-filter", "--overwrite", "-o", str(filtered), str(pbf_path), *exprs],
                capture_output=True, text=True, errors="replace", timeout=600,
            )
            if res.returncode != 0:
                raise RuntimeError(f"osmium tags-filter failed: {res.stderr[-400:]}")
            proc = subprocess.Popen(
                [osmium_bin, "export", "-f", "geojsonseq", "-u", "type_id", str(filtered)],
                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, encoding="utf-8", errors="replace",
            )
            try:
                assert proc.stdout is not None
                _ingest_geojsonseq_into_writer(proc.stdout, writer)
                stderr = proc.stderr.read() if proc.stderr else ""
                if proc.wait(timeout=600) != 0:
                    raise RuntimeError(f"osmium export failed: {stderr[-400:]}")
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait()
        writer.flush()

    record_dataset_stats(conn, writer.way_stats)
    record_dataset_stats(conn, writer.exit_stats)
    print(
        f"[osm_lanes] {region.region_id}: ways_accepted={writer.way_stats.records_accepted} "
        f"exits_accepted={writer.exit_stats.records_accepted}",
        file=sys.stderr,
    )
    return [writer.way_stats, writer.exit_stats]


def _ingest_geojsonseq_into_writer(lines: Iterable[str], writer: _OsmBatchWriter) -> None:
    for raw in lines:
        cleaned = raw.lstrip("\x1e").strip()
        if not cleaned.startswith("{"):
            continue
        try:
            feat = json.loads(cleaned)
        except json.JSONDecodeError:
            continue
        geom = feat.get("geometry") or {}
        gtype = geom.get("type")
        coords = geom.get("coordinates") or []
        props = feat.get("properties") or {}
        fid = str(feat.get("id") or props.get("@id") or "")
        digits = "".join(ch for ch in fid if ch.isdigit())
        osm_id = int(digits) if digits else 0
        if osm_id <= 0:
            continue
        if gtype == "Point" and props.get("highway") == "motorway_junction" and len(coords) >= 2:
            writer.add_exit_node(osm_id, float(coords[1]), float(coords[0]), props)
        elif gtype == "LineString" and len(coords) >= 2:
            pts = [(float(c[1]), float(c[0])) for c in coords if len(c) >= 2]
            writer.add_way(osm_id, pts, props)

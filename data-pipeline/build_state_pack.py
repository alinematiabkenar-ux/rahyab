#!/usr/bin/env python3
"""
RahYab Offline State & Regional Pack Builder (Phase 5 GitHub Actions Edition)
-----------------------------------------------------------------------------
Builds the 3 offline files + per-pack manifest JSON for any US state or regional sub-pack
directly on free GitHub-hosted `ubuntu-latest` runners (or locally via Docker):

  1. <pack>.pmtiles       — Protomaps vector basemap extract for MapLibre Native
  2. <pack>_valhalla.tar  — Valhalla routing graph tiles built with a ~30-mile (~0.45°)
                            border buffer into neighboring states so routes cross US state
                            lines seamlessly when adjacent packs are installed!
  3. <pack>_places.db     — SQLite FTS5 search database merging Overture Maps Places
                            (businesses/stores via DuckDB with bbox filter) + OpenStreetMap
                            addresses, POIs, and road hazards (railroad crossings, school
                            zones, stop signs, traffic signals, toll booths).

Automatic safeguards for free GitHub Releases:
  - Splits large states (CA, TX, FL, NY) into regional sub-packs (ca-north, ca-south, etc.)
  - Splits any single artifact > 1.9 GiB into `.part001`, `.part002`, ... with per-part and
    whole-file SHA-256 checksums so GitHub's 2 GiB release asset limit is never exceeded
  - Supports `--merge-manifests` to merge parallel matrix job outputs into one `manifest.json`
"""

from __future__ import annotations

import argparse
from collections import deque
import datetime
import gc
import hashlib
import json
import math
import os
import re
import resource
import shutil
import sqlite3
import subprocess
import sys
import tarfile
import time
import urllib.request
from pathlib import Path

_SCRIPT_DIR = str(Path(__file__).resolve().parent)
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

from address_utils import (
    ADDRESS_DEDUP_MAX_DISTANCE_M,
    deduplicate_addresses,
    deduplicate_staged_addresses_to_sqlite,
    init_address_staging_schema,
    normalize_house_number,
    normalize_street,
    populate_addresses_fts,
    stage_address_rows,
)
from extras_builder import (
    build_elevation_tiles,
    build_extras_db,
    verify_valhalla_test_route,
)
from states import ALL_PACK_CATALOG, US_STATES, resolve_pack_targets

GEOFABRIK_INDEX_URL = "https://download.geofabrik.de/index-v1-nogeom.json"
GEOFABRIK_FALLBACK_PATTERNS = (
    "https://download.geofabrik.de/north-america/us/{slug}/{slug}-latest.osm.pbf",
    "https://download.geofabrik.de/north-america/us/{slug}-latest.osm.pbf",
)
GEOFABRIK_CA_SUB_FALLBACK_PATTERNS = (
    "https://download.geofabrik.de/north-america/us/california/{slug}/{slug}-latest.osm.pbf",
    "https://download.geofabrik.de/north-america/us/california/{slug}-latest.osm.pbf",
)
_GEOFABRIK_INDEX_CACHE: dict[str, str] | None = None
_GEOFABRIK_INDEX_LOADED = False

# ~30-mile border buffer in degrees (~0.45 deg lat / ~0.55 deg lon at US latitudes)
BORDER_BUFFER_DEG_LAT = 0.45
BORDER_BUFFER_DEG_LON = 0.55

# Split any file > 1.9 GiB into chunks to stay safely below GitHub Releases' 2 GiB asset limit
GITHUB_ASSET_SPLIT_BYTES = 1_900 * 1024 * 1024


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


PROTOMAPS_BUILDS_METADATA_URL = "https://build-metadata.protomaps.dev/builds.json"


class CommandFailedError(RuntimeError):
    def __init__(self, cmd: list[str], returncode: int, tail_lines: list[str]):
        self.cmd = cmd
        self.returncode = returncode
        self.tail_lines = tail_lines
        super().__init__(f"Command exited with code {returncode}: {' '.join(cmd)}")


def run_cmd(cmd: list[str], cwd: Path | None = None) -> None:
    print(f"[cmd] {' '.join(cmd)}", flush=True)
    tail: deque[str] = deque(maxlen=30)
    proc = subprocess.Popen(
        cmd,
        cwd=str(cwd) if cwd else None,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        errors="replace",
    )
    assert proc.stdout is not None
    for line in proc.stdout:
        sys.stdout.write(line)
        sys.stdout.flush()
        tail.append(line.rstrip("\r\n"))
    returncode = proc.wait()
    if returncode != 0:
        tail_list = list(tail)
        print(
            f"[cmd-error] Command failed (exit {returncode}): {' '.join(cmd)}",
            flush=True,
        )
        if tail_list:
            print("[cmd-error] Last 30 lines of output:", flush=True)
            for tl in tail_list:
                print(f"  | {tl}", flush=True)
        raise CommandFailedError(cmd, returncode, tail_list)


def expand_bbox(bbox: tuple[float, float, float, float], pad_lon: float, pad_lat: float) -> tuple[float, float, float, float]:
    min_lon, min_lat, max_lon, max_lat = bbox
    return (
        max(-180.0, min_lon - pad_lon),
        max(-90.0, min_lat - pad_lat),
        min(180.0, max_lon + pad_lon),
        min(90.0, max_lat + pad_lat),
    )


def load_geofabrik_index() -> dict[str, str]:
    """Download Geofabrik's machine-readable index once per run and map region id -> pbf URL."""
    global _GEOFABRIK_INDEX_CACHE, _GEOFABRIK_INDEX_LOADED
    if _GEOFABRIK_INDEX_LOADED:
        return _GEOFABRIK_INDEX_CACHE or {}

    import requests

    _GEOFABRIK_INDEX_LOADED = True
    last_err: Exception | None = None
    for attempt in range(1, 4):
        try:
            print(f"[geofabrik] Downloading index ({attempt}/3): {GEOFABRIK_INDEX_URL}", flush=True)
            resp = requests.get(GEOFABRIK_INDEX_URL, timeout=60)
            resp.raise_for_status()
            payload = resp.json()
            mapping: dict[str, str] = {}
            for feature in payload.get("features", []):
                props = feature.get("properties") or {}
                region_id = props.get("id")
                pbf_url = (props.get("urls") or {}).get("pbf")
                if isinstance(region_id, str) and isinstance(pbf_url, str) and pbf_url:
                    mapping[region_id.strip().lower()] = pbf_url.strip()
            _GEOFABRIK_INDEX_CACHE = mapping
            print(f"[geofabrik] Loaded {len(mapping)} region URLs from official index.", flush=True)
            return mapping
        except Exception as exc:
            last_err = exc
            print(f"[warn] Geofabrik index attempt {attempt}/3 failed: {exc}", flush=True)
            if attempt < 3:
                time.sleep(2 * attempt)

    print(f"[warn] Could not load Geofabrik index ({last_err}); falling back to URL patterns.", flush=True)
    _GEOFABRIK_INDEX_CACHE = {}
    return {}


def resolve_geofabrik_urls(slug: str) -> list[str]:
    """Return ordered list of candidate Geofabrik PBF URLs for a state or CA sub-region slug."""
    index = load_geofabrik_index()
    if slug in ("norcal", "socal"):
        candidate_ids = (f"us/california/{slug}", f"north-america/us/california/{slug}")
        fallback_templates = GEOFABRIK_CA_SUB_FALLBACK_PATTERNS + GEOFABRIK_FALLBACK_PATTERNS
    else:
        candidate_ids = (f"us/{slug}", f"north-america/us/{slug}")
        fallback_templates = GEOFABRIK_FALLBACK_PATTERNS

    urls: list[str] = []
    matched_id: str | None = None
    for region_id in candidate_ids:
        found = index.get(region_id)
        if found:
            matched_id = region_id
            urls.append(found)
            print(f"[geofabrik] Matched region id '{region_id}' -> {found}", flush=True)
            break

    if not matched_id:
        print(f"[warn] Region id '{candidate_ids[0]}' not found in Geofabrik index; using fallback patterns.", flush=True)

    for tmpl in fallback_templates:
        candidate = tmpl.format(slug=slug)
        if candidate not in urls:
            urls.append(candidate)
    return urls


def generate_geofabrik_dated_urls(
    candidate_urls: list[str],
    today: datetime.date | None = None,
) -> list[str]:
    """
    Generate dated Geofabrik PBF fallback URLs in the same folder as each `-latest.osm.pbf`
    candidate: each of the last 10 days (newest first) plus the 1st of the current and previous month.
    """
    ref_day = today or datetime.date.today()
    dates: list[datetime.date] = []
    for offset in range(10):
        d = ref_day - datetime.timedelta(days=offset)
        if d not in dates:
            dates.append(d)
    first_of_current = ref_day.replace(day=1)
    first_of_prev = (first_of_current - datetime.timedelta(days=1)).replace(day=1)
    for special in (first_of_current, first_of_prev):
        if special not in dates:
            dates.append(special)

    dated_urls: list[str] = []
    seen: set[str] = set()
    suffix = "-latest.osm.pbf"
    for url in candidate_urls:
        if not url.endswith(suffix) or "/" not in url:
            continue
        folder, filename = url.rsplit("/", 1)
        base_name = filename[: -len(suffix)]
        if not base_name:
            continue
        for d in dates:
            candidate = f"{folder}/{base_name}-{d.strftime('%y%m%d')}.osm.pbf"
            if candidate not in seen:
                seen.add(candidate)
                dated_urls.append(candidate)
    return dated_urls


def verify_pbf_with_osmium(pbf_path: Path) -> tuple[bool, str]:
    """Verify PBF integrity with `osmium fileinfo -e` and extract its header timestamp."""
    osmium_bin = shutil.which("osmium")
    if not osmium_bin:
        return True, "unknown (osmium not installed)"
    res = subprocess.run(
        [osmium_bin, "fileinfo", "-e", "-F", "pbf", str(pbf_path)],
        capture_output=True,
        text=True,
        errors="replace",
    )
    if res.returncode != 0:
        err_tail = "\n".join((res.stderr or res.stdout or "").splitlines()[-10:])
        print(f"[warn] osmium fileinfo failed for {pbf_path.name}: {err_tail}", flush=True)
        return False, ""

    timestamp = "unknown"
    combined = (res.stdout or "") + "\n" + (res.stderr or "")
    for pattern in (
        r"osmosis_replication_timestamp=([^\s]+)",
        r"Timestamp:\s*([^\s]+)",
        r"Last Timestamp:\s*([^\s]+)",
    ):
        m = re.search(pattern, combined)
        if m:
            timestamp = m.group(1).strip()
            break
    return True, timestamp


def _download_pbf_candidate(url: str, tmp_path: Path, head_first: bool = False) -> bool:
    """
    Attempt to download a single PBF candidate URL to `tmp_path`.
    - Does NOT retry on HTTP errors (404, 403, 5xx).
    - Retries up to 3 times only on network errors and timeouts.
    - When `head_first=True`, performs a HEAD check to skip missing dated files quickly.
    """
    import requests

    if head_first:
        try:
            hr = requests.head(url, allow_redirects=True, timeout=20)
            if hr.status_code != 200:
                return False
        except requests.RequestException:
            return False

    for attempt in range(1, 4):
        try:
            print(f"[download] Fetching OSM PBF ({attempt}/3): {url}", flush=True)
            with requests.get(url, stream=True, timeout=120) as r:
                r.raise_for_status()
                with tmp_path.open("wb") as f:
                    for chunk in r.iter_content(chunk_size=1024 * 1024):
                        if chunk:
                            f.write(chunk)
            if tmp_path.exists() and tmp_path.stat().st_size > 100_000:
                return True
            tmp_path.unlink(missing_ok=True)
            return False
        except requests.HTTPError as exc:
            tmp_path.unlink(missing_ok=True)
            status = exc.response.status_code if exc.response is not None else "HTTP"
            print(f"[warn] HTTP {status} for {url} — skipping without retry.", flush=True)
            return False
        except (requests.Timeout, requests.ConnectionError, requests.ChunkedEncodingError, OSError) as exc:
            tmp_path.unlink(missing_ok=True)
            print(f"[warn] Network/timeout error ({attempt}/3) for {url}: {exc}", flush=True)
            if attempt < 3:
                time.sleep(2 * attempt)
        except Exception as exc:
            tmp_path.unlink(missing_ok=True)
            print(f"[warn] Unexpected download error for {url}: {exc}", flush=True)
            return False
    return False


def download_geofabrik_pbf(
    slug: str,
    cache_dir: Path,
    bbox: tuple[float, float, float, float] | None = None,
) -> Path:
    dest = cache_dir / f"{slug}-latest.osm.pbf"
    if dest.exists() and dest.stat().st_size > 100_000:
        valid, ts = verify_pbf_with_osmium(dest)
        if valid:
            print(f"[cache] Reusing verified PBF {dest} (header timestamp: {ts})", flush=True)
            return dest
        print(f"[warn] Cached PBF {dest} failed verification; removing and re-downloading.", flush=True)
        dest.unlink(missing_ok=True)

    latest_urls = resolve_geofabrik_urls(slug)
    dated_urls = generate_geofabrik_dated_urls(latest_urls)
    tmp = dest.with_suffix(".pbf.part")
    tried_urls: list[str] = []

    # 1) Geofabrik latest URLs, then 2) Geofabrik dated fallback URLs (HEAD-checked first)
    for url, head_first in [(u, False) for u in latest_urls] + [(u, True) for u in dated_urls]:
        tried_urls.append(url)
        if _download_pbf_candidate(url, tmp, head_first=head_first):
            valid, ts = verify_pbf_with_osmium(tmp)
            if valid:
                tmp.rename(dest)
                print(f"[download] PBF ready from {url} (header timestamp: {ts})", flush=True)
                return dest
            print(f"[warn] Downloaded PBF from {url} is corrupt; deleting and trying next candidate.", flush=True)
            tmp.unlink(missing_ok=True)

    # 3) Fallback to download.openstreetmap.fr
    is_ca_sub = slug in ("norcal", "socal")
    osm_fr_slug = "california" if is_ca_sub else slug
    osm_fr_url = f"https://download.openstreetmap.fr/extracts/north-america/us/{osm_fr_slug}-latest.osm.pbf"
    tried_urls.append(osm_fr_url)
    if is_ca_sub:
        print(
            f"[warn] Geofabrik failed for '{slug}'; falling back to openstreetmap.fr California extract "
            f"and clipping to pack bbox.",
            flush=True,
        )
    if _download_pbf_candidate(osm_fr_url, tmp, head_first=False):
        valid, ts = verify_pbf_with_osmium(tmp)
        if valid:
            if is_ca_sub and bbox is not None:
                osmium_bin = shutil.which("osmium")
                if not osmium_bin:
                    tmp.unlink(missing_ok=True)
                    raise RuntimeError("osmium CLI required to clip openstreetmap.fr California extract")
                buffered = expand_bbox(bbox, BORDER_BUFFER_DEG_LON, BORDER_BUFFER_DEG_LAT)
                bbox_str = f"{buffered[0]:.4f},{buffered[1]:.4f},{buffered[2]:.4f},{buffered[3]:.4f}"
                clipped_tmp = dest.with_suffix(".clipped.pbf")
                run_cmd([
                    osmium_bin, "extract",
                    "-b", bbox_str,
                    "--strategy=smart",
                    "-O", "-o", str(clipped_tmp),
                    str(tmp),
                ])
                tmp.unlink(missing_ok=True)
                clip_ok, clip_ts = verify_pbf_with_osmium(clipped_tmp)
                if clip_ok:
                    clipped_tmp.rename(dest)
                    print(
                        f"[download] PBF ready from {osm_fr_url} (clipped for {slug}, header timestamp: {clip_ts})",
                        flush=True,
                    )
                    return dest
                clipped_tmp.unlink(missing_ok=True)
            else:
                tmp.rename(dest)
                print(f"[download] PBF ready from {osm_fr_url} (header timestamp: {ts})", flush=True)
                return dest
        else:
            print(f"[warn] Downloaded PBF from {osm_fr_url} is corrupt; deleting.", flush=True)
            tmp.unlink(missing_ok=True)

    raise RuntimeError(
        f"Failed to download valid OSM PBF for '{slug}' after trying {len(tried_urls)} URL(s); "
        f"latest tried: {', '.join(latest_urls[:3])}, osm.fr: {osm_fr_url}"
    )


def _fetch_previous_protomaps_urls(failed_url: str, limit: int = 3) -> list[str]:
    """Fetch previous Protomaps daily build URLs (newest first) from builds.json."""
    failed_key = failed_url.rstrip("/").rsplit("/", 1)[-1]
    try:
        req = urllib.request.Request(
            PROTOMAPS_BUILDS_METADATA_URL,
            headers={"User-Agent": "RahYab-Pipeline/21"},
        )
        with urllib.request.urlopen(req, timeout=30) as resp:
            payload = json.loads(resp.read().decode("utf-8"))
        keys: list[str] = []
        if isinstance(payload, list):
            for entry in payload:
                key = entry.get("key") if isinstance(entry, dict) else None
                if isinstance(key, str) and key.endswith(".pmtiles"):
                    keys.append(key.strip())
        keys = sorted(set(keys), reverse=True)
        out = [f"https://build.protomaps.com/{k}" for k in keys if k != failed_key]
        return out[:limit]
    except Exception as exc:
        print(f"[warn] Could not read {PROTOMAPS_BUILDS_METADATA_URL}: {exc}", flush=True)
        return []


def extract_pmtiles(pack_code: str, bbox: tuple[float, float, float, float], protomaps_url: str, out_file: Path) -> None:
    buffered = expand_bbox(bbox, 0.15, 0.12)
    bbox_str = f"{buffered[0]:.4f},{buffered[1]:.4f},{buffered[2]:.4f},{buffered[3]:.4f}"

    last_exc: Exception | None = None
    for attempt in range(1, 4):
        try:
            print(f"[pmtiles] Extracting {pack_code.upper()} ({bbox_str}) ({attempt}/3) from {protomaps_url}", flush=True)
            out_file.unlink(missing_ok=True)
            run_cmd([
                "pmtiles", "extract",
                protomaps_url,
                str(out_file),
                f"--bbox={bbox_str}",
                "--maxzoom=15",
            ])
            print(f"[pmtiles] Worked URL for {pack_code.upper()}: {protomaps_url}", flush=True)
            return
        except Exception as exc:
            last_exc = exc
            out_file.unlink(missing_ok=True)
            print(f"[warn] pmtiles extract attempt {attempt}/3 failed for {protomaps_url}: {exc}", flush=True)
            if attempt < 3:
                time.sleep(3 * attempt)

    fallback_urls = _fetch_previous_protomaps_urls(protomaps_url, limit=3)
    for fb_url in fallback_urls:
        try:
            print(f"[pmtiles] Trying fallback Protomaps build for {pack_code.upper()}: {fb_url}", flush=True)
            out_file.unlink(missing_ok=True)
            run_cmd([
                "pmtiles", "extract",
                fb_url,
                str(out_file),
                f"--bbox={bbox_str}",
                "--maxzoom=15",
            ])
            print(f"[pmtiles] Worked URL for {pack_code.upper()}: {fb_url}", flush=True)
            return
        except Exception as exc:
            last_exc = exc
            out_file.unlink(missing_ok=True)
            print(f"[warn] Fallback pmtiles extract failed for {fb_url}: {exc}", flush=True)

    raise last_exc or RuntimeError(f"pmtiles extract failed for {pack_code}")


def prepare_buffered_routing_pbf(
    pack_code: str,
    meta: dict,
    primary_pbf: Path,
    cache_dir: Path,
) -> Path:
    """
    Phase 5 Cross-State Routing (30-mile border buffer):
    Clips the primary state/region PBF AND neighboring states' PBFs to the pack's
    bounding box expanded by ~30 miles, merges them with `osmium merge`, and builds
    Valhalla tiles from the unified buffered PBF so routes cross state lines seamlessly!
    """
    buffered = expand_bbox(meta["bbox"], BORDER_BUFFER_DEG_LON, BORDER_BUFFER_DEG_LAT)
    bbox_str = f"{buffered[0]:.4f},{buffered[1]:.4f},{buffered[2]:.4f},{buffered[3]:.4f}"

    neighbors = meta.get("neighbors", [])
    is_region = "parent" in meta
    if not neighbors and not is_region:
        return primary_pbf

    osmium_bin = shutil.which("osmium")
    if not osmium_bin:
        print("[warn] osmium-tool CLI not found; falling back to primary PBF without neighbor buffer", flush=True)
        return primary_pbf

    parts_to_merge: list[Path] = []
    if is_region:
        clipped_primary = cache_dir / f"{pack_code}_primary_clip.osm.pbf"
        run_cmd([osmium_bin, "extract", "-b", bbox_str, "--strategy=smart", "-O", "-o", str(clipped_primary), str(primary_pbf)])
        parts_to_merge.append(clipped_primary)
    else:
        parts_to_merge.append(primary_pbf)

    for nbr_code in neighbors:
        nbr_meta = US_STATES.get(nbr_code)
        if not nbr_meta:
            continue
        try:
            nbr_pbf = download_geofabrik_pbf(nbr_meta["slug"], cache_dir)
            nbr_clip = cache_dir / f"{pack_code}_nbr_{nbr_code}_clip.osm.pbf"
            run_cmd([
                osmium_bin, "extract",
                "-b", bbox_str,
                "--strategy=smart",
                "-O", "-o", str(nbr_clip),
                str(nbr_pbf),
            ])
            if nbr_clip.exists() and nbr_clip.stat().st_size > 1024:
                parts_to_merge.append(nbr_clip)
            # Immediately free downloaded neighbor PBF on disk-constrained CI runners
            if os.environ.get("CI") == "true" and nbr_pbf != primary_pbf:
                nbr_pbf.unlink(missing_ok=True)
        except Exception as exc:
            print(f"[warn] Skipping neighbor {nbr_code} buffer clip: {exc}", flush=True)

    if len(parts_to_merge) == 1:
        return parts_to_merge[0]

    merged_pbf = cache_dir / f"{pack_code}_buffered_merged.osm.pbf"
    run_cmd([osmium_bin, "merge", "-O", "-o", str(merged_pbf)] + [str(p) for p in parts_to_merge])

    # Remove intermediate clips to keep runner disk usage low
    for p in parts_to_merge:
        if p != primary_pbf:
            p.unlink(missing_ok=True)
    return merged_pbf


def build_valhalla_tiles(
    pack_code: str,
    pbf_path: Path,
    work_dir: Path,
    out_tar: Path,
    bbox: tuple[float, float, float, float] | None = None,
) -> None:
    tile_dir = work_dir / f"valhalla_tiles_{pack_code}"
    config_path = work_dir / f"valhalla_{pack_code}.json"
    elevation_dir = work_dir / f"valhalla_elevation_{pack_code}"

    def _run_valhalla_build(active_elevation_dir: Path | None) -> None:
        if tile_dir.exists():
            shutil.rmtree(tile_dir)
        tile_dir.mkdir(parents=True, exist_ok=True)
        cfg_cmd = [
            "valhalla_build_config",
            "--mjolnir-tile-dir", str(tile_dir),
            "--mjolnir-tile-extract", "",
            "--mjolnir-traffic-extract", "",
            "--mjolnir-admin", "",
            "--mjolnir-timezone", "",
        ]
        if active_elevation_dir is not None:
            cfg_cmd.extend(["--additional-data-elevation", str(active_elevation_dir)])
        print(f"[valhalla] Generating Valhalla config at {config_path}", flush=True)
        with config_path.open("w") as cfg_file:
            subprocess.run(cfg_cmd, stdout=cfg_file, check=True)
        print(f"[valhalla] Building routing tiles for {pack_code.upper()} from {pbf_path.name}", flush=True)
        run_cmd(["valhalla_build_tiles", "-c", str(config_path), str(pbf_path)])

    used_elevation_dir: Path | None = None
    if bbox is not None:
        try:
            used_elevation_dir = build_elevation_tiles(pack_code, bbox, elevation_dir)
        except Exception as exc:
            print(f"[warn] extras step elevation skipped: {exc}", flush=True)
            used_elevation_dir = None

    built_ok = False
    if used_elevation_dir is not None:
        try:
            _run_valhalla_build(used_elevation_dir)
            if verify_valhalla_test_route(pack_code, config_path):
                built_ok = True
            else:
                print(
                    "[warn] extras step elevation skipped: test route check failed with elevation; rebuilding without elevation",
                    flush=True,
                )
        except Exception as exc:
            print(
                f"[warn] extras step elevation skipped: build with elevation failed ({exc}); rebuilding without elevation",
                flush=True,
            )

    if not built_ok:
        _run_valhalla_build(None)
        verify_valhalla_test_route(pack_code, config_path)

    print(f"[valhalla] Packing routing tiles into {out_tar}", flush=True)
    with tarfile.open(out_tar, "w") as tar:
        for root, _, files in os.walk(tile_dir):
            for fname in files:
                full = Path(root) / fname
                rel = full.relative_to(tile_dir)
                tar.add(full, arcname=str(rel))

    shutil.rmtree(tile_dir, ignore_errors=True)
    shutil.rmtree(elevation_dir, ignore_errors=True)


def _duckdb_struct_has_field(col_type: str, field_name: str) -> bool:
    """Best-effort check for whether a DuckDB STRUCT type string declares `field_name`."""
    t = col_type.lower()
    f = field_name.lower()
    return (
        f'"{f}" ' in t
        or f" {f} " in t
        or f"({f} " in t
        or f",{f} " in t
        or f", {f} " in t
    )


def _build_category_keywords(*parts: str | None) -> str:
    """Combine primary, basic, hierarchy, and alternate category labels into searchable tokens."""
    seen: list[str] = []
    seen_set: set[str] = set()
    for part in parts:
        if not part:
            continue
        for raw in str(part).replace(",", " ").replace(";", " ").split():
            tok = raw.strip().lower()
            if not tok:
                continue
            if tok not in seen_set:
                seen_set.add(tok)
                seen.append(tok)
            if "_" in tok:
                for sub in tok.split("_"):
                    sub = sub.strip()
                    if sub and sub not in seen_set:
                        seen_set.add(sub)
                        seen.append(sub)
    return " ".join(seen)


def _overture_filter_expressions(
    cols: dict[str, str],
    bbox: tuple[float, float, float, float],
) -> tuple[str, str, str, str]:
    """
    Return the four sequential Overture filter SQL expressions:
      (bbox_cond, country_cond, name_cond, status_cond)
    Intentionally does NOT filter on addresses[1].region because Overture region
    values are inconsistent across releases and state formats.
    """
    min_lon, min_lat, max_lon, max_lat = bbox
    if "bbox" in cols:
        bbox_cond = (
            f"(bbox.xmin >= {min_lon} AND bbox.xmax <= {max_lon} "
            f"AND bbox.ymin >= {min_lat} AND bbox.ymax <= {max_lat})"
        )
    else:
        bbox_cond = (
            f"(ST_X(geometry) BETWEEN {min_lon} AND {max_lon} "
            f"AND ST_Y(geometry) BETWEEN {min_lat} AND {max_lat})"
        )

    addr_type = cols.get("addresses", "")
    has_addresses = "addresses" in cols
    if has_addresses and _duckdb_struct_has_field(addr_type, "country"):
        country_cond = (
            "(addresses IS NULL OR len(addresses) = 0 "
            "OR addresses[1].country IS NULL OR addresses[1].country = 'US')"
        )
    else:
        country_cond = "TRUE"

    name_cond = "(names.primary IS NOT NULL AND TRIM(names.primary) != '')"

    if "operating_status" in cols:
        status_cond = (
            "(operating_status IS NULL OR "
            "(LOWER(operating_status) NOT LIKE '%permanently_closed%' "
            "AND LOWER(operating_status) NOT IN ('closed_permanently', 'closed')))"
        )
    else:
        status_cond = "TRUE"

    return bbox_cond, country_cond, name_cond, status_cond


def build_overture_filter_counts_sql(
    columns: dict[str, str],
    overture_s3: str,
    bbox: tuple[float, float, float, float],
) -> str:
    """Build a single-pass DuckDB diagnostic query returning row counts after each filter step."""
    cols = {k.lower(): (v or "") for k, v in columns.items()}
    bbox_cond, country_cond, name_cond, status_cond = _overture_filter_expressions(cols, bbox)
    return f"""
        SELECT
            COUNT(*) AS rows_in_bbox,
            COUNT(*) FILTER (WHERE {country_cond}) AS rows_after_country,
            COUNT(*) FILTER (WHERE {country_cond} AND {name_cond}) AS rows_after_name,
            COUNT(*) FILTER (WHERE {country_cond} AND {name_cond} AND {status_cond}) AS rows_after_operating_status
        FROM read_parquet('{overture_s3}', filename=false, hive_partitioning=1)
        WHERE {bbox_cond}
    """


def build_overture_places_sql(
    columns: dict[str, str],
    overture_s3: str,
    bbox: tuple[float, float, float, float],
    base_state_abbr: str,
) -> str:
    """
    Build a schema-resilient DuckDB SQL query from DESCRIBE output so Overture 2026+
    (`taxonomy`, `basic_category`, `operating_status`), older releases (`categories`),
    and future schema changes work without BinderException failures.
    """
    cols = {k.lower(): (v or "") for k, v in columns.items()}

    if "names" not in cols or not _duckdb_struct_has_field(cols["names"], "primary"):
        raise ValueError("Overture schema is missing required 'names.primary' column")
    if "geometry" not in cols:
        raise ValueError("Overture schema is missing required 'geometry' column")

    # Brand name (e.g., "Best Buy")
    if "brand" in cols and _duckdb_struct_has_field(cols["brand"], "names"):
        brand_expr = "COALESCE(brand.names.primary, '')"
    else:
        brand_expr = "''"

    # Main category: taxonomy.primary -> basic_category -> legacy categories.primary -> ''
    has_taxonomy = "taxonomy" in cols
    has_tax_primary = has_taxonomy and _duckdb_struct_has_field(cols["taxonomy"], "primary")
    has_tax_hierarchy = has_taxonomy and _duckdb_struct_has_field(cols["taxonomy"], "hierarchy")
    has_tax_alternates = has_taxonomy and _duckdb_struct_has_field(cols["taxonomy"], "alternates")
    has_basic_cat = "basic_category" in cols
    has_legacy_cats = "categories" in cols
    has_legacy_primary = has_legacy_cats and _duckdb_struct_has_field(cols["categories"], "primary")
    has_legacy_alt = has_legacy_cats and _duckdb_struct_has_field(cols["categories"], "alternate")

    cat_candidates: list[str] = []
    if has_tax_primary:
        cat_candidates.append("NULLIF(taxonomy.primary, '')")
    if has_basic_cat:
        cat_candidates.append("NULLIF(basic_category, '')")
    if has_legacy_primary:
        cat_candidates.append("NULLIF(categories.primary, '')")
    category_expr = f"COALESCE({', '.join(cat_candidates)}, '')" if cat_candidates else "''"

    # Extra searchable category words from taxonomy.primary, basic_category, hierarchy, alternates
    extra_cat_parts: list[str] = []
    if has_tax_primary:
        extra_cat_parts.append("NULLIF(taxonomy.primary, '')")
    if has_basic_cat:
        extra_cat_parts.append("NULLIF(basic_category, '')")
    if has_tax_hierarchy:
        extra_cat_parts.append("NULLIF(array_to_string(taxonomy.hierarchy, ' '), '')")
    if has_tax_alternates:
        extra_cat_parts.append("NULLIF(array_to_string(taxonomy.alternates, ' '), '')")
    if has_legacy_primary:
        extra_cat_parts.append("NULLIF(categories.primary, '')")
    if has_legacy_alt:
        extra_cat_parts.append("NULLIF(array_to_string(categories.alternate, ' '), '')")
    extra_cat_expr = f"concat_ws(' ', {', '.join(extra_cat_parts)})" if extra_cat_parts else "''"

    # Addresses (freeform, locality, region, postcode, country)
    addr_type = cols.get("addresses", "")
    has_addresses = "addresses" in cols
    addr_expr = "COALESCE(addresses[1].freeform, '')" if (has_addresses and _duckdb_struct_has_field(addr_type, "freeform")) else "''"
    city_expr = "COALESCE(addresses[1].locality, '')" if (has_addresses and _duckdb_struct_has_field(addr_type, "locality")) else "''"
    state_expr = (
        f"COALESCE(addresses[1].region, '{base_state_abbr}')"
        if (has_addresses and _duckdb_struct_has_field(addr_type, "region"))
        else f"'{base_state_abbr}'"
    )
    postcode_expr = "COALESCE(addresses[1].postcode, '')" if (has_addresses and _duckdb_struct_has_field(addr_type, "postcode")) else "''"

    # Confidence -> popularity score
    popularity_expr = "COALESCE(confidence, 0.8) * 5.0" if "confidence" in cols else "4.0"

    bbox_cond, country_cond, name_cond, status_cond = _overture_filter_expressions(cols, bbox)
    where_clauses = [bbox_cond]
    if country_cond != "TRUE":
        where_clauses.append(country_cond)
    where_clauses.append(name_cond)
    if status_cond != "TRUE":
        where_clauses.append(status_cond)

    where_sql = "\n          AND ".join(where_clauses)
    return f"""
        SELECT
            names.primary AS name,
            {brand_expr} AS brand,
            {category_expr} AS category,
            {extra_cat_expr} AS category_keywords,
            {addr_expr} AS address,
            {city_expr} AS city,
            {state_expr} AS state,
            {postcode_expr} AS postcode,
            ST_Y(geometry) AS lat,
            ST_X(geometry) AS lon,
            {popularity_expr} AS popularity
        FROM read_parquet('{overture_s3}', filename=false, hive_partitioning=1)
        WHERE {where_sql}
    """


def build_overture_addresses_sql(
    columns: dict[str, str],
    overture_s3: str,
    bbox: tuple[float, float, float, float],
) -> str:
    """
    Build a schema-resilient DuckDB SQL query for Overture Addresses from DESCRIBE output.
    Filters strictly by buffered bbox and country = 'US' (no region name filters).
    """
    cols = {k.lower(): (v or "") for k, v in columns.items()}
    if "number" not in cols or "street" not in cols or "geometry" not in cols:
        raise ValueError("Overture addresses schema is missing required number/street/geometry columns")

    min_lon, min_lat, max_lon, max_lat = bbox
    if "bbox" in cols:
        bbox_cond = (
            f"(bbox.xmin >= {min_lon} AND bbox.xmax <= {max_lon} "
            f"AND bbox.ymin >= {min_lat} AND bbox.ymax <= {max_lat})"
        )
    else:
        bbox_cond = (
            f"(ST_X(geometry) BETWEEN {min_lon} AND {max_lon} "
            f"AND ST_Y(geometry) BETWEEN {min_lat} AND {max_lat})"
        )

    unit_expr = "COALESCE(CAST(unit AS VARCHAR), '')" if "unit" in cols else "''"
    postcode_expr = "COALESCE(CAST(postcode AS VARCHAR), '')" if "postcode" in cols else "''"
    postal_city_expr = "COALESCE(CAST(postal_city AS VARCHAR), '')" if "postal_city" in cols else "''"
    levels_expr = "address_levels" if "address_levels" in cols else "NULL"

    where_clauses = [
        bbox_cond,
        "number IS NOT NULL AND TRIM(CAST(number AS VARCHAR)) != ''",
        "street IS NOT NULL AND TRIM(CAST(street AS VARCHAR)) != ''",
    ]
    if "country" in cols:
        where_clauses.append("country = 'US'")

    where_sql = "\n          AND ".join(where_clauses)
    return f"""
        SELECT
            TRIM(CAST(number AS VARCHAR)) AS number,
            TRIM(CAST(street AS VARCHAR)) AS street,
            {unit_expr} AS unit,
            {postcode_expr} AS postcode,
            {postal_city_expr} AS postal_city,
            {levels_expr} AS address_levels,
            ST_Y(geometry) AS lat,
            ST_X(geometry) AS lon
        FROM read_parquet('{overture_s3}', filename=false, hive_partitioning=1)
        WHERE {where_sql}
    """


def _extract_city_and_state_from_levels(
    postal_city: str | None,
    address_levels,
    fallback_state: str,
) -> tuple[str, str]:
    city = (postal_city or "").strip()
    level_values: list[str] = []
    if isinstance(address_levels, (list, tuple)):
        for item in address_levels:
            val = ""
            if isinstance(item, dict):
                val = str(item.get("value") or "").strip()
            elif isinstance(item, (list, tuple)) and item:
                val = str(item[0] or "").strip()
            elif item is not None:
                val = str(item).strip()
            if val:
                level_values.append(val)
    if not city and level_values:
        city = level_values[-1]
    state_val = fallback_state
    for val in level_values:
        if len(val) == 2 and val.isalpha():
            state_val = val.upper()
            break
    return city, state_val


EUGENE_OR_LAT = 44.0521
EUGENE_OR_LON = -123.0868
EUGENE_CHECK_RADIUS_M = 15_000.0
FULL_STATE_MIN_OVERTURE_PLACES = 50_000
FULL_STATE_MIN_ADDRESSES = 100_000
DEDUP_MAX_DISTANCE_M = 50.0


def _haversine_meters(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    r = 6_371_000.0
    phi1 = math.radians(lat1)
    phi2 = math.radians(lat2)
    dphi = math.radians(lat2 - lat1)
    dlambda = math.radians(lon2 - lon1)
    a = math.sin(dphi / 2.0) ** 2 + math.cos(phi1) * math.cos(phi2) * math.sin(dlambda / 2.0) ** 2
    return 2.0 * r * math.atan2(math.sqrt(a), math.sqrt(max(0.0, 1.0 - a)))


def _normalize_place_name(name: str) -> str:
    return re.sub(r"[^\w]+", " ", (name or "").lower().replace("_", " ")).strip()


def _address_completeness_score(row: tuple) -> tuple[int, int, int, int]:
    """
    Score address completeness for a 12-tuple place row:
      (name, brand, category, category_keywords, address, city, state, postcode, lat, lon, source, popularity)
    Prefers rows with street address, city, postcode, and state filled in.
    """
    address = (row[4] or "").strip()
    city = (row[5] or "").strip()
    state = (row[6] or "").strip()
    postcode = (row[7] or "").strip()
    source = (row[10] or "").strip().lower()

    has_address = 1 if address else 0
    has_city = 1 if city else 0
    has_postcode = 1 if postcode else 0
    has_state = 1 if state else 0
    weighted = has_address * 4 + has_city * 2 + has_postcode * 2 + has_state
    field_count = has_address + has_city + has_postcode + has_state
    char_len = len(address) + len(city) + len(postcode)
    source_tiebreak = 1 if source == "overture" else 0
    return (weighted, field_count, char_len, source_tiebreak)


def deduplicate_overture_and_osm_places(
    overture_rows: list[tuple],
    osm_rows: list[tuple],
    max_distance_m: float = DEDUP_MAX_DISTANCE_M,
) -> tuple[list[tuple], list[tuple], int]:
    """
    When an Overture place and an OSM place share the same normalized name within
    `max_distance_m` meters (50 m), keep only one, preferring the one with the more
    complete address. All other places from both sources are preserved.
    """
    if not overture_rows or not osm_rows:
        return list(overture_rows), list(osm_rows), 0

    cell_deg = 0.001  # ~111 m lat, ~78 m lon at mid-US latitudes; 3x3 search safely covers 50 m
    overture_grid: dict[tuple[str, int, int], list[int]] = {}
    for idx, row in enumerate(overture_rows):
        norm = _normalize_place_name(row[0])
        if not norm:
            continue
        clat = int(math.floor(row[8] / cell_deg))
        clon = int(math.floor(row[9] / cell_deg))
        overture_grid.setdefault((norm, clat, clon), []).append(idx)

    dropped_overture: set[int] = set()
    kept_osm: list[tuple] = []
    dedup_removed = 0

    for osm_row in osm_rows:
        norm = _normalize_place_name(osm_row[0])
        if not norm:
            kept_osm.append(osm_row)
            continue

        lat = osm_row[8]
        lon = osm_row[9]
        clat = int(math.floor(lat / cell_deg))
        clon = int(math.floor(lon / cell_deg))

        best_match_idx = -1
        best_match_dist = max_distance_m + 1.0
        for dlat in (-1, 0, 1):
            for dlon in (-1, 0, 1):
                candidates = overture_grid.get((norm, clat + dlat, clon + dlon))
                if not candidates:
                    continue
                for ov_idx in candidates:
                    if ov_idx in dropped_overture:
                        continue
                    ov_row = overture_rows[ov_idx]
                    dist = _haversine_meters(lat, lon, ov_row[8], ov_row[9])
                    if dist <= max_distance_m and dist < best_match_dist:
                        best_match_dist = dist
                        best_match_idx = ov_idx

        if best_match_idx >= 0:
            dedup_removed += 1
            ov_row = overture_rows[best_match_idx]
            if _address_completeness_score(osm_row) > _address_completeness_score(ov_row):
                dropped_overture.add(best_match_idx)
                kept_osm.append(osm_row)
            # Else keep the Overture row and drop this OSM duplicate
        else:
            kept_osm.append(osm_row)

    kept_overture = [row for idx, row in enumerate(overture_rows) if idx not in dropped_overture]
    return kept_overture, kept_osm, dedup_removed


STAGING_BATCH_SIZE = 25_000
OSM_FLUSH_BATCH_SIZE = 10_000
DEFAULT_DUCKDB_MEMORY_LIMIT = "3GB"
DEFAULT_DUCKDB_THREADS = 2
SQLITE_CACHE_SIZE_KB = 64_000  # 64 MiB hard cap per connection


def _read_proc_status_mib() -> tuple[float | None, float | None]:
    """Return (VmRSS_MiB, VmHWM_MiB) on Linux, falling back to ru_maxrss for peak."""
    rss_mib: float | None = None
    hwm_mib: float | None = None
    try:
        with open("/proc/self/status", "r", encoding="utf-8") as fh:
            for line in fh:
                if line.startswith("VmRSS:"):
                    rss_mib = int(line.split()[1]) / 1024.0
                elif line.startswith("VmHWM:"):
                    hwm_mib = int(line.split()[1]) / 1024.0
    except OSError:
        pass
    if hwm_mib is None:
        try:
            ru_maxrss = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
            # On Linux ru_maxrss is KiB; on macOS it is bytes.
            hwm_mib = ru_maxrss / (1024.0 * 1024.0) if sys.platform == "darwin" else ru_maxrss / 1024.0
        except Exception:
            pass
    return rss_mib, hwm_mib


def _read_system_mem_mib() -> tuple[float | None, float | None]:
    """Return (MemAvailable_MiB, MemTotal_MiB) from /proc/meminfo if available."""
    avail_kb: int | None = None
    total_kb: int | None = None
    try:
        with open("/proc/meminfo", "r", encoding="utf-8") as fh:
            for line in fh:
                if line.startswith("MemAvailable:"):
                    avail_kb = int(line.split()[1])
                elif line.startswith("MemTotal:"):
                    total_kb = int(line.split()[1])
                if avail_kb is not None and total_kb is not None:
                    break
    except OSError:
        pass
    return (
        avail_kb / 1024.0 if avail_kb is not None else None,
        total_kb / 1024.0 if total_kb is not None else None,
    )


def _read_cgroup_mem_mib() -> tuple[float | None, float | None]:
    """Return (cgroup_current_MiB, cgroup_limit_MiB) for cgroup v2 or v1 containers."""
    candidates = (
        ("/sys/fs/cgroup/memory.current", "/sys/fs/cgroup/memory.max"),
        ("/sys/fs/cgroup/memory/memory.usage_in_bytes", "/sys/fs/cgroup/memory/memory.limit_in_bytes"),
    )
    for cur_path, max_path in candidates:
        try:
            raw_cur = Path(cur_path).read_text(encoding="utf-8").strip()
            cur_bytes = int(raw_cur)
        except (OSError, ValueError):
            continue
        limit_mib: float | None = None
        try:
            raw_max = Path(max_path).read_text(encoding="utf-8").strip()
            if raw_max.isdigit():
                lim_bytes = int(raw_max)
                # Ignore "unlimited" sentinel values near INT64_MAX
                if 0 < lim_bytes < (1 << 50):
                    limit_mib = lim_bytes / (1024.0 * 1024.0)
        except (OSError, ValueError):
            pass
        return cur_bytes / (1024.0 * 1024.0), limit_mib
    return None, None


def log_resource_usage(stage: str, paths: list[Path] | None = None) -> str:
    """Log process RSS/peak RSS, system/cgroup memory, and free disk space for `stage`."""
    parts: list[str] = []
    rss_mib, hwm_mib = _read_proc_status_mib()
    if rss_mib is not None and hwm_mib is not None:
        parts.append(f"rss={rss_mib:.1f} MiB (peak={hwm_mib:.1f} MiB)")
    elif hwm_mib is not None:
        parts.append(f"peak_rss={hwm_mib:.1f} MiB")

    avail_mib, total_mib = _read_system_mem_mib()
    if avail_mib is not None and total_mib is not None:
        parts.append(f"sys_avail={avail_mib:.0f}/{total_mib:.0f} MiB")

    cg_cur, cg_lim = _read_cgroup_mem_mib()
    if cg_cur is not None:
        if cg_lim is not None:
            parts.append(f"cgroup={cg_cur:.1f}/{cg_lim:.0f} MiB")
        else:
            parts.append(f"cgroup={cg_cur:.1f} MiB")

    seen_devs: set[int] = set()
    for path in paths or []:
        target = path
        while not target.exists() and target.parent != target:
            target = target.parent
        try:
            dev_id = target.stat().st_dev
            if dev_id in seen_devs:
                continue
            seen_devs.add(dev_id)
            usage = shutil.disk_usage(target)
            free_gib = usage.free / (1024.0 ** 3)
            total_gib = usage.total / (1024.0 ** 3)
            parts.append(f"disk({target})={free_gib:.2f}/{total_gib:.1f} GiB free")
        except OSError:
            continue

    msg = f"[resources] {stage}: " + " | ".join(parts)
    print(msg, flush=True)
    return msg


def _configure_sqlite_bulk_pragmas(conn: sqlite3.Connection) -> None:
    """Configure SQLite for fast bulk builds with bounded RAM and disk-backed temp files."""
    conn.executescript(
        f"""
        PRAGMA journal_mode = OFF;
        PRAGMA synchronous = OFF;
        PRAGMA temp_store = FILE;
        PRAGMA cache_size = -{SQLITE_CACHE_SIZE_KB};
        """
    )


def _configure_duckdb_connection(duck_conn, temp_dir: Path) -> None:
    """Bound DuckDB RAM and spill buffers to disk when streaming multi-million-row GeoParquet."""
    temp_dir.mkdir(parents=True, exist_ok=True)
    mem_limit = os.environ.get("RAHYAB_DUCKDB_MEMORY_LIMIT", DEFAULT_DUCKDB_MEMORY_LIMIT)
    try:
        threads = max(1, int(os.environ.get("RAHYAB_DUCKDB_THREADS", str(DEFAULT_DUCKDB_THREADS))))
    except ValueError:
        threads = DEFAULT_DUCKDB_THREADS
    escaped_tmp = str(temp_dir).replace("'", "''")
    for stmt in (
        f"SET memory_limit='{mem_limit}';",
        f"SET temp_directory='{escaped_tmp}';",
        "SET preserve_insertion_order=false;",
        f"SET threads={threads};",
    ):
        try:
            duck_conn.execute(stmt)
        except Exception as exc:
            print(f"[duckdb] Optional pragma skipped ({stmt}): {exc}", flush=True)


def init_places_staging_schema(stage_conn: sqlite3.Connection) -> None:
    """Create the on-disk staging table used for low-memory streaming place deduplication."""
    stage_conn.execute(
        """
        CREATE TABLE IF NOT EXISTS stage_places (
            seq INTEGER PRIMARY KEY AUTOINCREMENT,
            src_order INTEGER NOT NULL,
            norm_name TEXT NOT NULL,
            name TEXT NOT NULL,
            brand TEXT NOT NULL,
            category TEXT NOT NULL,
            category_keywords TEXT NOT NULL,
            address TEXT NOT NULL,
            city TEXT NOT NULL,
            state TEXT NOT NULL,
            postcode TEXT NOT NULL,
            lat REAL NOT NULL,
            lon REAL NOT NULL,
            source TEXT NOT NULL,
            popularity REAL NOT NULL
        )
        """
    )


def stage_place_rows(
    stage_cur: sqlite3.Cursor,
    rows,
    src_order: int,
    batch_size: int = STAGING_BATCH_SIZE,
) -> int:
    """
    Stage 12-tuple place rows:
      (name, brand, category, category_keywords, address, city, state, postcode, lat, lon, source, popularity)
    into `stage_places` in bounded batches.
    """
    insert_sql = (
        "INSERT INTO stage_places "
        "(src_order, norm_name, name, brand, category, category_keywords, address, city, state, postcode, lat, lon, source, popularity) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    )
    buf: list[tuple] = []
    staged = 0
    for row in rows:
        name, brand, category, category_keywords, address, city, state, postcode, lat, lon, source, popularity = row
        norm_name = _normalize_place_name(name)
        buf.append((
            src_order,
            norm_name,
            name,
            brand,
            category,
            category_keywords,
            address,
            city,
            state,
            postcode,
            lat,
            lon,
            source,
            popularity,
        ))
        if len(buf) >= batch_size:
            stage_cur.executemany(insert_sql, buf)
            staged += len(buf)
            buf.clear()
    if buf:
        stage_cur.executemany(insert_sql, buf)
        staged += len(buf)
        buf.clear()
    return staged


def deduplicate_staged_places_to_sqlite(
    stage_conn: sqlite3.Connection,
    out_conn: sqlite3.Connection,
    max_distance_m: float = DEDUP_MAX_DISTANCE_M,
    batch_size: int = STAGING_BATCH_SIZE,
) -> tuple[int, int, int]:
    """
    Stream staged places from `stage_places` ordered by `(norm_name, src_order, seq)`
    and deduplicate one `norm_name` group at a time using `deduplicate_overture_and_osm_places`.

    Because cross-source deduplication only compares rows with identical normalized names
    and `seq` preserves original order within each source, results match in-memory
    `deduplicate_overture_and_osm_places` while using O(single_name_group) RAM.
    Returns `(kept_overture_count, kept_osm_count, dedup_removed)`.
    """
    read_cur = stage_conn.cursor()
    write_cur = out_conn.cursor()

    insert_sql = (
        "INSERT INTO places "
        "(name, brand, category, category_keywords, address, city, state, postcode, lat, lon, source, popularity) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    )

    read_cur.execute(
        """
        SELECT norm_name, src_order,
               name, brand, category, category_keywords, address, city, state, postcode, lat, lon, source, popularity
        FROM stage_places
        ORDER BY norm_name, src_order, seq
        """
    )

    out_batch: list[tuple] = []
    kept_overture_total = 0
    kept_osm_total = 0
    removed_total = 0

    current_norm: str | None = None
    group_ov: list[tuple] = []
    group_osm: list[tuple] = []

    def _flush_out_batch(force: bool = False) -> None:
        if out_batch and (force or len(out_batch) >= batch_size):
            write_cur.executemany(insert_sql, out_batch)
            out_batch.clear()

    def _flush_group() -> None:
        nonlocal kept_overture_total, kept_osm_total, removed_total
        if not group_ov and not group_osm:
            return
        if not current_norm:
            # Matches in-memory deduplicate_overture_and_osm_places: rows with empty
            # normalized name are never deduplicated against each other.
            kept_overture_total += len(group_ov)
            kept_osm_total += len(group_osm)
            out_batch.extend(group_ov)
            out_batch.extend(group_osm)
        else:
            kept_ov, kept_osm, removed = deduplicate_overture_and_osm_places(
                group_ov,
                group_osm,
                max_distance_m=max_distance_m,
            )
            kept_overture_total += len(kept_ov)
            kept_osm_total += len(kept_osm)
            removed_total += removed
            out_batch.extend(kept_ov)
            out_batch.extend(kept_osm)
        group_ov.clear()
        group_osm.clear()
        _flush_out_batch(force=False)

    while True:
        rows = read_cur.fetchmany(batch_size)
        if not rows:
            break
        for row in rows:
            norm_name = row[0]
            src_order = row[1]
            place_tuple = row[2:]
            if norm_name != current_norm:
                _flush_group()
                current_norm = norm_name
            if not norm_name:
                # Stream empty-name rows immediately so they never accumulate
                if src_order == 0:
                    kept_overture_total += 1
                else:
                    kept_osm_total += 1
                out_batch.append(place_tuple)
                _flush_out_batch(force=False)
            elif src_order == 0:
                group_ov.append(place_tuple)
            else:
                group_osm.append(place_tuple)

    _flush_group()
    _flush_out_batch(force=True)
    read_cur.close()
    write_cur.close()
    return kept_overture_total, kept_osm_total, removed_total


def build_places_fts5_db(
    pack_code: str,
    state_abbr: str,
    bbox: tuple[float, float, float, float],
    pbf_path: Path,
    overture_release: str,
    out_db: Path,
) -> tuple[str, int]:
    import osmium

    CARDINAL_DIRECTIONS = {
        "N": 0.0, "NNE": 22.5, "NE": 45.0, "ENE": 67.5,
        "E": 90.0, "ESE": 112.5, "SE": 135.0, "SSE": 157.5,
        "S": 180.0, "SSW": 202.5, "SW": 225.0, "WSW": 247.5,
        "W": 270.0, "WNW": 292.5, "NW": 315.0, "NNW": 337.5,
    }

    def _parse_maxspeed_mph(raw_val: str | None) -> int | None:
        if not raw_val:
            return None
        s = raw_val.strip().lower()
        m = re.search(r"(\d+(?:\.\d+)?)", s)
        if not m:
            return None
        val = float(m.group(1))
        if val <= 0:
            return None
        if "km" in s or "kph" in s:
            return max(5, int(round(val * 0.621371)))
        return max(5, int(round(val)))

    def _parse_direction_degrees(raw_val: str | None) -> float | None:
        if not raw_val:
            return None
        first_token = raw_val.split(";")[0].strip().upper()
        if first_token in CARDINAL_DIRECTIONS:
            return CARDINAL_DIRECTIONS[first_token]
        try:
            deg = float(first_token)
            if math.isfinite(deg):
                return deg % 360.0
        except ValueError:
            pass
        return None

    def _bearing_degrees(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
        phi1, phi2 = math.radians(lat1), math.radians(lat2)
        dlon = math.radians(lon2 - lon1)
        y = math.sin(dlon) * math.cos(phi2)
        x = math.cos(phi1) * math.sin(phi2) - math.sin(phi1) * math.cos(phi2) * math.cos(dlon)
        return (math.degrees(math.atan2(y, x)) + 360.0) % 360.0

    def _haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
        r = 6371000.0
        p1, p2 = math.radians(lat1), math.radians(lat2)
        dp = math.radians(lat2 - lat1)
        dl = math.radians(lon2 - lon1)
        a = math.sin(dp / 2.0) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2.0) ** 2
        return 2.0 * r * math.atan2(math.sqrt(a), math.sqrt(max(0.0, 1.0 - a)))

    class OsmPlaceAndHazardHandler(osmium.SimpleHandler):
        """Streams OSM POIs, addresses, and hazards into on-disk SQLite tables in bounded batches."""

        def __init__(
            self,
            abbr: str,
            stage_cursor: sqlite3.Cursor,
            hazard_cursor: sqlite3.Cursor,
            flush_threshold: int = OSM_FLUSH_BATCH_SIZE,
        ):
            super().__init__()
            self.state_abbr = abbr
            self._stage_cur = stage_cursor
            self._hazard_cur = hazard_cursor
            self._flush_threshold = flush_threshold
            self._place_buf: list[tuple] = []
            self._address_buf: list[tuple] = []
            self._hazard_buf: list[tuple] = []
            self.places_count = 0
            self.addresses_count = 0
            self.hazards_count = 0
            self.speed_camera_nodes: dict[int, dict] = {}
            self.enforcement_relations: list[dict] = []

        def _flush_places(self) -> None:
            if not self._place_buf:
                return
            self.places_count += stage_place_rows(
                self._stage_cur,
                self._place_buf,
                src_order=1,
                batch_size=self._flush_threshold,
            )
            self._place_buf.clear()

        def _flush_addresses(self) -> None:
            if not self._address_buf:
                return
            self.addresses_count += stage_address_rows(
                self._stage_cur,
                self._address_buf,
                src_order=1,
                batch_size=self._flush_threshold,
            )
            self._address_buf.clear()

        def _flush_hazards(self) -> None:
            if not self._hazard_buf:
                return
            self._hazard_cur.executemany(
                "INSERT INTO road_hazards (type, lat, lon, label, speed_limit_mph, direction, osm_id) "
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
                self._hazard_buf,
            )
            self.hazards_count += len(self._hazard_buf)
            self._hazard_buf.clear()

        def flush(self) -> None:
            self._flush_places()
            self._flush_addresses()
            self._flush_hazards()

        def _append_place(self, row: tuple) -> None:
            self._place_buf.append(row)
            if len(self._place_buf) >= self._flush_threshold:
                self._flush_places()

        def _append_address(self, row: tuple) -> None:
            self._address_buf.append(row)
            if len(self._address_buf) >= self._flush_threshold:
                self._flush_addresses()

        def _append_hazard(self, row: tuple) -> None:
            self._hazard_buf.append(row)
            if len(self._hazard_buf) >= self._flush_threshold:
                self._flush_hazards()

        def _process(self, tags, lat: float, lon: float, osm_id: str | None = None, node_id: int | None = None):
            if not (bbox[1] <= lat <= bbox[3] and bbox[0] <= lon <= bbox[2]):
                return

            # Road hazards for Phase 3 alerts + speed cameras
            if tags.get("highway") == "speed_camera" and node_id is not None:
                self.speed_camera_nodes[node_id] = {
                    "type": "speed_camera",
                    "lat": lat,
                    "lon": lon,
                    "label": tags.get("name", "Speed Camera"),
                    "speed_limit_mph": _parse_maxspeed_mph(tags.get("maxspeed")),
                    "direction": _parse_direction_degrees(tags.get("direction")),
                    "osm_id": f"node/{node_id}",
                }
            elif tags.get("railway") in ("level_crossing", "crossing"):
                self._append_hazard(("railroad", lat, lon, tags.get("name", "Railroad Crossing"), None, None, osm_id))
            elif tags.get("highway") == "stop":
                self._append_hazard(("stop_sign", lat, lon, tags.get("name", "Stop Sign"), None, None, osm_id))
            elif tags.get("highway") == "traffic_signals":
                self._append_hazard(("traffic_signal", lat, lon, tags.get("name", "Traffic Signal"), None, None, osm_id))
            elif tags.get("barrier") == "toll_booth":
                self._append_hazard(("toll_booth", lat, lon, tags.get("name", "Toll Booth"), None, None, osm_id))
            elif tags.get("amenity") == "school" or tags.get("zone:traffic") == "US:school":
                self._append_hazard(("school_zone", lat, lon, tags.get("name", "School Zone"), 20, None, osm_id))

            tc = (tags.get("traffic_calming") or "").strip().lower()
            if tc in ("bump", "hump", "table", "cushion", "dip", "yes"):
                self._append_hazard(("speed_bump", lat, lon, tc, None, None, osm_id))

            # OSM POIs, cities, and street addresses
            name = tags.get("name", "").strip()
            housenumber = tags.get("addr:housenumber", "").strip()
            street = tags.get("addr:street", "").strip()
            unit = tags.get("addr:unit", "").strip()
            city = tags.get("addr:city", "").strip()
            postcode = tags.get("addr:postcode", "").strip()
            brand = tags.get("brand", "").strip()

            category = (
                tags.get("shop")
                or tags.get("amenity")
                or tags.get("tourism")
                or tags.get("healthcare")
                or tags.get("place")
                or ""
            ).strip()

            # Move unnamed OSM house addresses (no name and no POI category) into the dedicated addresses table
            if housenumber and street and not name and not category:
                self._append_address((
                    housenumber, street, unit, city, self.state_abbr, postcode, lat, lon, "osm",
                ))
                return

            if not name:
                return

            address = f"{housenumber} {street}".strip()
            is_poi = bool(category)
            is_address = bool(housenumber and street)
            if is_poi or is_address:
                popularity = 3.0 if brand else (2.5 if tags.get("place") in ("city", "town") else 1.5 if is_poi else 1.0)
                category_keywords = _build_category_keywords(
                    category,
                    tags.get("shop"),
                    tags.get("amenity"),
                    tags.get("cuisine"),
                )
                self._append_place((
                    name, brand, category, category_keywords, address, city, self.state_abbr,
                    postcode, lat, lon, "osm", popularity,
                ))

        def node(self, n):
            if n.location.valid():
                self._process(n.tags, n.location.lat, n.location.lon, osm_id=f"node/{n.id}", node_id=n.id)

        def way(self, w):
            # Capture OSM traffic_calming ways using first valid node coordinate
            tc = (w.tags.get("traffic_calming") or "").strip().lower()
            if tc in ("bump", "hump", "table", "cushion", "dip", "yes"):
                for nd in w.nodes:
                    if nd.location.valid():
                        w_lat, w_lon = nd.lat, nd.lon
                        if bbox[1] <= w_lat <= bbox[3] and bbox[0] <= w_lon <= bbox[2]:
                            self._append_hazard(("speed_bump", w_lat, w_lon, tc, None, None, f"way/{w.id}"))
                        break

            # Capture unnamed OSM building/way addresses that may not emit an area
            housenumber = w.tags.get("addr:housenumber", "").strip()
            street = w.tags.get("addr:street", "").strip()
            name = w.tags.get("name", "").strip()
            has_cat = any(w.tags.get(k) for k in ("shop", "amenity", "tourism", "healthcare", "place"))
            if housenumber and street and not name and not has_cat:
                coords = [(nd.lat, nd.lon) for nd in w.nodes if nd.location.valid()]
                if coords:
                    lat = sum(c[0] for c in coords) / len(coords)
                    lon = sum(c[1] for c in coords) / len(coords)
                    if bbox[1] <= lat <= bbox[3] and bbox[0] <= lon <= bbox[2]:
                        self._append_address((
                            housenumber,
                            street,
                            w.tags.get("addr:unit", "").strip(),
                            w.tags.get("addr:city", "").strip(),
                            self.state_abbr,
                            w.tags.get("addr:postcode", "").strip(),
                            lat,
                            lon,
                            "osm",
                        ))

        def relation(self, r):
            if r.tags.get("type") != "enforcement":
                return
            enforcement = (r.tags.get("enforcement") or "").strip().lower()
            if enforcement == "maxspeed":
                cam_type = "speed_camera"
            elif enforcement == "traffic_signals":
                cam_type = "red_light_camera"
            else:
                return
            device_nodes: list[int] = []
            from_nodes: list[int] = []
            from_ways: list[int] = []
            for m in r.members:
                role = (m.role or "").strip().lower()
                if role == "device" and m.type == "n":
                    device_nodes.append(m.ref)
                elif role == "from" and m.type == "n":
                    from_nodes.append(m.ref)
                elif role == "from" and m.type == "w":
                    from_ways.append(m.ref)
            if not device_nodes:
                return
            self.enforcement_relations.append({
                "rel_id": r.id,
                "type": cam_type,
                "device_node_id": device_nodes[0],
                "from_node_id": from_nodes[0] if from_nodes else None,
                "from_way_id": from_ways[0] if from_ways else None,
                "maxspeed_mph": _parse_maxspeed_mph(r.tags.get("maxspeed")),
                "direction": _parse_direction_degrees(r.tags.get("direction")),
                "label": r.tags.get("name") or ("Speed Camera" if cam_type == "speed_camera" else "Red Light Camera"),
            })

        def area(self, a):
            try:
                lats, lons = [], []
                for ring in a.outer_rings():
                    for node in ring:
                        if node.location.valid():
                            lats.append(node.location.lat)
                            lons.append(node.location.lon)
                    break
                if lats:
                    self._process(a.tags, sum(lats) / len(lats), sum(lons) / len(lons), osm_id=f"area/{a.id}")
            except Exception:
                pass

    class EnforcementGeometryResolver(osmium.SimpleHandler):
        def __init__(self, wanted_nodes: set[int], wanted_ways: set[int]):
            super().__init__()
            self.wanted_nodes = wanted_nodes
            self.wanted_ways = wanted_ways
            self.node_coords: dict[int, tuple[float, float]] = {}
            self.node_tags: dict[int, dict] = {}
            self.way_coords: dict[int, tuple[float, float]] = {}

        def node(self, n):
            if n.id in self.wanted_nodes and n.location.valid():
                self.node_coords[n.id] = (n.location.lat, n.location.lon)
                self.node_tags[n.id] = {
                    "maxspeed": n.tags.get("maxspeed"),
                    "direction": n.tags.get("direction"),
                    "name": n.tags.get("name"),
                }

        def way(self, w):
            if w.id not in self.wanted_ways:
                return
            coords = [(nd.lat, nd.lon) for nd in w.nodes if nd.location.valid()]
            if coords:
                self.way_coords[w.id] = coords[0]

    if out_db.exists():
        out_db.unlink()

    work_tmp = out_db.parent / f".{pack_code}_places_work"
    shutil.rmtree(work_tmp, ignore_errors=True)
    work_tmp.mkdir(parents=True, exist_ok=True)
    stage_db_path = work_tmp / f"{pack_code}_staging.db"
    resource_paths = [out_db.parent, work_tmp, Path("/tmp")]

    prev_sqlite_tmpdir = os.environ.get("SQLITE_TMPDIR")
    os.environ["SQLITE_TMPDIR"] = str(work_tmp)

    conn: sqlite3.Connection | None = None
    stage_conn: sqlite3.Connection | None = None
    try:
        log_resource_usage(f"{pack_code}:places:start", resource_paths)

        conn = sqlite3.connect(str(out_db))
        _configure_sqlite_bulk_pragmas(conn)
        cur = conn.cursor()
        cur.executescript("""
            CREATE TABLE places (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                brand TEXT DEFAULT '',
                category TEXT DEFAULT '',
                category_keywords TEXT DEFAULT '',
                address TEXT DEFAULT '',
                city TEXT DEFAULT '',
                state TEXT DEFAULT '',
                postcode TEXT DEFAULT '',
                lat REAL NOT NULL,
                lon REAL NOT NULL,
                source TEXT DEFAULT 'overture',
                popularity REAL DEFAULT 1.0
            );

            CREATE TABLE addresses (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                number TEXT NOT NULL,
                street TEXT NOT NULL,
                unit TEXT DEFAULT '',
                city TEXT DEFAULT '',
                state TEXT DEFAULT '',
                postcode TEXT DEFAULT '',
                lat REAL NOT NULL,
                lon REAL NOT NULL,
                source TEXT DEFAULT 'overture'
            );

            CREATE TABLE road_hazards (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                type TEXT NOT NULL,
                lat REAL NOT NULL,
                lon REAL NOT NULL,
                label TEXT DEFAULT '',
                speed_limit_mph INTEGER,
                direction REAL,
                osm_id TEXT
            );
        """)

        stage_conn = sqlite3.connect(str(stage_db_path))
        _configure_sqlite_bulk_pragmas(stage_conn)
        init_places_staging_schema(stage_conn)
        init_address_staging_schema(stage_conn)
        stage_cur = stage_conn.cursor()

        # 1. Stream Overture Maps Places GeoParquet from AWS S3 via DuckDB into stage_places
        base_state_abbr = state_abbr.split("-")[0]
        overture_s3 = f"s3://overturemaps-us-west-2/release/{overture_release}/theme=places/type=place/*"
        places_source = "overture+osm"
        overture_places_loaded = 0
        duck = None
        duck_places_tmp = work_tmp / "duckdb_places_tmp"
        log_resource_usage(f"{pack_code}:overture_places:before", resource_paths)
        try:
            import duckdb

            print(f"[overture] Inspecting & querying Overture Places ({overture_release}) for {pack_code.upper()} via DuckDB...", flush=True)
            duck = duckdb.connect()
            _configure_duckdb_connection(duck, duck_places_tmp)
            duck.execute("INSTALL httpfs; LOAD httpfs; INSTALL spatial; LOAD spatial;")
            duck.execute("SET s3_region='us-west-2'; SET s3_access_key_id=''; SET s3_secret_access_key='';")

            describe_rows = duck.execute(
                f"DESCRIBE SELECT * FROM read_parquet('{overture_s3}', filename=false, hive_partitioning=1)"
            ).fetchall()
            schema_cols = {str(r[0]): str(r[1]) for r in describe_rows}
            print(f"[overture] Discovered {len(schema_cols)} parquet columns: {', '.join(sorted(schema_cols.keys()))}", flush=True)

            counts_sql = build_overture_filter_counts_sql(
                columns=schema_cols,
                overture_s3=overture_s3,
                bbox=bbox,
            )
            cnt_bbox, cnt_country, cnt_name, cnt_status = duck.execute(counts_sql).fetchone()
            print(
                f"[overture] Row counts for {pack_code.upper()}: "
                f"in_bbox={cnt_bbox:,} -> after_country={cnt_country:,} -> "
                f"after_name={cnt_name:,} -> after_operating_status={cnt_status:,}",
                flush=True,
            )

            overture_query = build_overture_places_sql(
                columns=schema_cols,
                overture_s3=overture_s3,
                bbox=bbox,
                base_state_abbr=base_state_abbr,
            )
            ov_cursor = duck.execute(overture_query)
            while True:
                raw_batch = ov_cursor.fetchmany(STAGING_BATCH_SIZE)
                if not raw_batch:
                    break
                normalized_batch = []
                for row in raw_batch:
                    name, brand, category, raw_cat_kw, address, city, state_val, postcode, lat, lon, popularity = row
                    if lat is None or lon is None:
                        continue
                    cat_keywords = _build_category_keywords(category, raw_cat_kw)
                    normalized_batch.append((
                        name, brand or "", category or "", cat_keywords, address or "",
                        city or "", state_val or base_state_abbr, postcode or "",
                        lat, lon, "overture", popularity,
                    ))
                overture_places_loaded += stage_place_rows(
                    stage_cur,
                    normalized_batch,
                    src_order=0,
                    batch_size=STAGING_BATCH_SIZE,
                )
            stage_conn.commit()
            print(f"[overture] Loaded {overture_places_loaded:,} Overture businesses for {pack_code.upper()}", flush=True)
        except Exception as exc:
            places_source = "osm-only"
            overture_places_loaded = 0
            stage_cur.execute("DELETE FROM stage_places WHERE src_order = 0")
            stage_conn.commit()
            print(
                f"RAHYAB WARNING: Overture Places query failed for {pack_code.upper()} ({exc}); "
                "building places database from OpenStreetMap only.",
                flush=True,
            )
        finally:
            if duck is not None:
                try:
                    duck.close()
                except Exception:
                    pass
                duck = None
            shutil.rmtree(duck_places_tmp, ignore_errors=True)
            gc.collect()
        log_resource_usage(f"{pack_code}:overture_places:after", resource_paths)

        # 1b. Stream Overture Maps Addresses GeoParquet from AWS S3 via DuckDB into stage_addresses
        overture_addresses_s3 = f"s3://overturemaps-us-west-2/release/{overture_release}/theme=addresses/type=address/*"
        overture_addresses_loaded = 0
        addr_duck = None
        duck_addr_tmp = work_tmp / "duckdb_addresses_tmp"
        log_resource_usage(f"{pack_code}:overture_addresses:before", resource_paths)
        try:
            import duckdb

            buffered_addr_bbox = expand_bbox(bbox, BORDER_BUFFER_DEG_LON, BORDER_BUFFER_DEG_LAT)
            print(f"[overture] Inspecting & querying Overture Addresses ({overture_release}) for {pack_code.upper()} via DuckDB...", flush=True)
            addr_duck = duckdb.connect()
            _configure_duckdb_connection(addr_duck, duck_addr_tmp)
            addr_duck.execute("INSTALL httpfs; LOAD httpfs; INSTALL spatial; LOAD spatial;")
            addr_duck.execute("SET s3_region='us-west-2'; SET s3_access_key_id=''; SET s3_secret_access_key='';")

            addr_describe = addr_duck.execute(
                f"DESCRIBE SELECT * FROM read_parquet('{overture_addresses_s3}', filename=false, hive_partitioning=1)"
            ).fetchall()
            addr_cols = {str(r[0]): str(r[1]) for r in addr_describe}
            print(f"[overture] Discovered {len(addr_cols)} address parquet columns: {', '.join(sorted(addr_cols.keys()))}", flush=True)

            addr_sql = build_overture_addresses_sql(
                columns=addr_cols,
                overture_s3=overture_addresses_s3,
                bbox=buffered_addr_bbox,
            )
            addr_cursor = addr_duck.execute(addr_sql)
            while True:
                raw_batch = addr_cursor.fetchmany(STAGING_BATCH_SIZE)
                if not raw_batch:
                    break
                addr_batch = []
                for row in raw_batch:
                    num, st, unit, postcode, postal_city, levels, lat, lon = row
                    if lat is None or lon is None:
                        continue
                    city_val, state_val = _extract_city_and_state_from_levels(postal_city, levels, base_state_abbr)
                    addr_batch.append((
                        str(num).strip(),
                        str(st).strip(),
                        str(unit or "").strip(),
                        city_val,
                        state_val,
                        str(postcode or "").strip(),
                        float(lat),
                        float(lon),
                        "overture",
                    ))
                overture_addresses_loaded += stage_address_rows(
                    stage_cur,
                    addr_batch,
                    src_order=0,
                    batch_size=STAGING_BATCH_SIZE,
                )
            stage_conn.commit()
            print(f"[overture] Loaded {overture_addresses_loaded:,} Overture addresses for {pack_code.upper()}", flush=True)
        except Exception as exc:
            overture_addresses_loaded = 0
            stage_cur.execute("DELETE FROM stage_addresses WHERE src_order = 0")
            stage_conn.commit()
            print(
                f"RAHYAB WARNING: Overture Addresses query failed for {pack_code.upper()} ({exc}); "
                "continuing build without Overture addresses.",
                flush=True,
            )
        finally:
            if addr_duck is not None:
                try:
                    addr_duck.close()
                except Exception:
                    pass
                addr_duck = None
            shutil.rmtree(duck_addr_tmp, ignore_errors=True)
            gc.collect()
        log_resource_usage(f"{pack_code}:overture_addresses:after", resource_paths)

        # 2. Extract OSM addresses, POIs, and road hazards with disk-backed node-location index
        log_resource_usage(f"{pack_code}:osm_extract:before", resource_paths)
        print(f"[osm] Extracting addresses, POIs, and hazards from {pbf_path.name}...", flush=True)
        osm_loc_idx = work_tmp / f"{pack_code}_osm_nodes.idx"
        osm_loc_idx.unlink(missing_ok=True)
        handler = OsmPlaceAndHazardHandler(base_state_abbr, stage_cur, cur)
        try:
            handler.apply_file(
                str(pbf_path),
                locations=True,
                idx=f"sparse_file_array,{osm_loc_idx}",
            )
            handler.flush()
        finally:
            osm_loc_idx.unlink(missing_ok=True)

        # 2a. Resolve enforcement relations (speed cameras & red light cameras) and deduplicate cameras
        camera_records: list[dict] = []
        consumed_device_nodes: set[int] = set()
        if handler.enforcement_relations:
            wanted_nodes: set[int] = set()
            wanted_ways: set[int] = set()
            for rel in handler.enforcement_relations:
                wanted_nodes.add(rel["device_node_id"])
                if rel["from_node_id"] is not None:
                    wanted_nodes.add(rel["from_node_id"])
                if rel["from_way_id"] is not None:
                    wanted_ways.add(rel["from_way_id"])
            resolver = EnforcementGeometryResolver(wanted_nodes, wanted_ways)
            if wanted_ways:
                resolver_loc_idx = work_tmp / f"{pack_code}_enforcement_nodes.idx"
                resolver_loc_idx.unlink(missing_ok=True)
                try:
                    resolver.apply_file(
                        str(pbf_path),
                        locations=True,
                        idx=f"sparse_file_array,{resolver_loc_idx}",
                    )
                finally:
                    resolver_loc_idx.unlink(missing_ok=True)
            else:
                resolver.apply_file(str(pbf_path), locations=False)

            for rel in handler.enforcement_relations:
                dev_id = rel["device_node_id"]
                dev_coord = resolver.node_coords.get(dev_id)
                if not dev_coord:
                    continue
                lat, lon = dev_coord
                if not (bbox[1] <= lat <= bbox[3] and bbox[0] <= lon <= bbox[2]):
                    continue
                node_meta = resolver.node_tags.get(dev_id, {})
                direction = rel["direction"]
                if direction is None:
                    direction = _parse_direction_degrees(node_meta.get("direction"))
                if direction is None:
                    from_coord = None
                    if rel["from_node_id"] is not None:
                        from_coord = resolver.node_coords.get(rel["from_node_id"])
                    elif rel["from_way_id"] is not None:
                        from_coord = resolver.way_coords.get(rel["from_way_id"])
                    if from_coord and (abs(from_coord[0] - lat) > 1e-6 or abs(from_coord[1] - lon) > 1e-6):
                        direction = _bearing_degrees(from_coord[0], from_coord[1], lat, lon)
                maxspeed_mph = rel["maxspeed_mph"]
                if maxspeed_mph is None:
                    maxspeed_mph = _parse_maxspeed_mph(node_meta.get("maxspeed"))
                consumed_device_nodes.add(dev_id)
                camera_records.append({
                    "type": rel["type"],
                    "lat": lat,
                    "lon": lon,
                    "label": rel["label"] or node_meta.get("name") or "",
                    "speed_limit_mph": maxspeed_mph,
                    "direction": direction,
                    "osm_id": f"relation/{rel['rel_id']}",
                })

        for node_id, cam in handler.speed_camera_nodes.items():
            if node_id not in consumed_device_nodes:
                camera_records.append(cam)

        # Deduplicate cameras by osm_id and by proximity (<= 25 m for same camera type)
        deduped_cameras: list[dict] = []
        seen_camera_osm_ids: set[str] = set()
        camera_hazard_rows: list[tuple] = []
        for cam in camera_records:
            oid = cam.get("osm_id") or ""
            if oid and oid in seen_camera_osm_ids:
                continue
            is_near_dup = any(
                existing["type"] == cam["type"]
                and _haversine_m(existing["lat"], existing["lon"], cam["lat"], cam["lon"]) <= 25.0
                for existing in deduped_cameras
            )
            if is_near_dup:
                continue
            if oid:
                seen_camera_osm_ids.add(oid)
            deduped_cameras.append(cam)
            camera_hazard_rows.append((
                cam["type"],
                cam["lat"],
                cam["lon"],
                cam["label"],
                cam["speed_limit_mph"],
                cam["direction"],
                cam["osm_id"],
            ))

        if camera_hazard_rows:
            cur.executemany(
                "INSERT INTO road_hazards (type, lat, lon, label, speed_limit_mph, direction, osm_id) "
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
                camera_hazard_rows,
            )

        speed_cam_count = sum(1 for c in deduped_cameras if c["type"] == "speed_camera")
        red_light_cam_count = sum(1 for c in deduped_cameras if c["type"] == "red_light_camera")
        total_osm_hazards = handler.hazards_count + len(camera_hazard_rows)
        print(
            f"[osm] Extracted {handler.places_count:,} OSM places, {handler.addresses_count:,} OSM addresses, "
            f"{total_osm_hazards:,} road hazards "
            f"(speed_camera={speed_cam_count:,}, red_light_camera={red_light_cam_count:,}) for {pack_code.upper()}",
            flush=True,
        )
        stage_conn.commit()
        conn.commit()
        del handler, camera_records, deduped_cameras, seen_camera_osm_ids, camera_hazard_rows
        gc.collect()
        log_resource_usage(f"{pack_code}:osm_extract:after", resource_paths)

        # 2b. Disk-backed streaming place deduplication: same normalized name within 50 m -> keep richer address
        log_resource_usage(f"{pack_code}:dedup_places:before", resource_paths)
        kept_overture_count, kept_osm_count, dedup_removed = deduplicate_staged_places_to_sqlite(
            stage_conn,
            conn,
            max_distance_m=DEDUP_MAX_DISTANCE_M,
            batch_size=STAGING_BATCH_SIZE,
        )
        conn.commit()
        print(
            f"[dedup] Removed {dedup_removed:,} Overture/OSM duplicates within {int(DEDUP_MAX_DISTANCE_M)}m "
            f"(keeping {kept_overture_count:,} Overture + {kept_osm_count:,} OSM).",
            flush=True,
        )
        log_resource_usage(f"{pack_code}:dedup_places:after", resource_paths)

        # 2c. Disk-backed streaming address deduplication: same normalized (number, street) within 30 m -> prefer Overture
        log_resource_usage(f"{pack_code}:dedup_addresses:before", resource_paths)
        kept_addr_count, addr_dedup_removed = deduplicate_staged_addresses_to_sqlite(
            stage_conn,
            conn,
            max_distance_m=ADDRESS_DEDUP_MAX_DISTANCE_M,
            batch_size=STAGING_BATCH_SIZE,
        )
        conn.commit()
        print(
            f"[dedup] Addresses: removed {addr_dedup_removed:,} duplicates within {int(ADDRESS_DEDUP_MAX_DISTANCE_M)}m "
            f"(keeping {kept_addr_count:,} addresses).",
            flush=True,
        )
        log_resource_usage(f"{pack_code}:dedup_addresses:after", resource_paths)

        # Release staging DB and reclaim disk space BEFORE creating secondary indexes, FTS5, and VACUUM
        stage_cur.close()
        stage_conn.close()
        stage_conn = None
        stage_db_path.unlink(missing_ok=True)
        gc.collect()
        log_resource_usage(f"{pack_code}:staging_cleanup:after", resource_paths)

        # 2d. Create secondary B-tree indexes after bulk inserts for tighter layout and lower RAM/disk churn
        print("[sqlite] Creating secondary indexes on places, addresses, and road_hazards...", flush=True)
        cur.executescript("""
            CREATE INDEX idx_places_lat_lon ON places(lat, lon);
            CREATE INDEX idx_places_state ON places(state);
            CREATE INDEX idx_addresses_lat_lon ON addresses(lat, lon);
            CREATE INDEX idx_addresses_street_num ON addresses(street, number);
            CREATE INDEX idx_hazards_lat_lon ON road_hazards(lat, lon);
            CREATE INDEX idx_hazards_type ON road_hazards(type);
        """)
        conn.commit()
        log_resource_usage(f"{pack_code}:indexes:after", resource_paths)

        # 3. Build SQLite FTS5 indexes (places_fts + addresses_fts with normalized street/number tokens)
        log_resource_usage(f"{pack_code}:fts_places:before", resource_paths)
        print("[sqlite] Building FTS5 full-text search indexes (places_fts + addresses_fts)...", flush=True)
        cur.executescript("""
            CREATE VIEW places_fts_src AS
            SELECT
                id,
                name,
                brand,
                CASE
                    WHEN category_keywords IS NOT NULL AND category_keywords != '' THEN category_keywords
                    ELSE category
                END AS category,
                address,
                city,
                postcode
            FROM places;

            CREATE VIRTUAL TABLE places_fts USING fts5(
                name, brand, category, address, city, postcode,
                content='places_fts_src', content_rowid='id',
                tokenize='unicode61 remove_diacritics 2',
                prefix='2 3 4'
            );
            INSERT INTO places_fts(places_fts) VALUES('rebuild');
            INSERT INTO places_fts(places_fts) VALUES('optimize');
        """)
        conn.commit()
        log_resource_usage(f"{pack_code}:fts_places:after", resource_paths)

        log_resource_usage(f"{pack_code}:fts_addresses:before", resource_paths)
        cur.executescript("""
            CREATE VIRTUAL TABLE addresses_fts USING fts5(
                number, street, city, postcode,
                content='addresses', content_rowid='id',
                tokenize='unicode61 remove_diacritics 2',
                prefix='1 2 3 4'
            );
        """)

        # Populate addresses_fts with separate read/write cursors + fetchmany(25_000) & count assertion
        populate_addresses_fts(conn, batch_size=STAGING_BATCH_SIZE)
        cur.execute("INSERT INTO addresses_fts(addresses_fts) VALUES('optimize')")
        conn.commit()
        log_resource_usage(f"{pack_code}:fts_addresses:after", resource_paths)

        log_resource_usage(f"{pack_code}:vacuum:before", resource_paths)
        cur.executescript("""
            ANALYZE;
            VACUUM;
        """)
        conn.commit()
        log_resource_usage(f"{pack_code}:vacuum:after", resource_paths)

        # 4. Post-build verification check: total counts, full-state warnings, Eugene Best Buy & 24th Ave checks
        total_places = cur.execute("SELECT COUNT(*) FROM places").fetchone()[0]
        overture_count = cur.execute("SELECT COUNT(*) FROM places WHERE source = 'overture'").fetchone()[0]
        osm_count = cur.execute("SELECT COUNT(*) FROM places WHERE source = 'osm'").fetchone()[0]
        total_addresses = cur.execute("SELECT COUNT(*) FROM addresses").fetchone()[0]
        overture_addr_count = cur.execute("SELECT COUNT(*) FROM addresses WHERE source = 'overture'").fetchone()[0]
        osm_addr_count = cur.execute("SELECT COUNT(*) FROM addresses WHERE source = 'osm'").fetchone()[0]
        speed_bump_count = cur.execute("SELECT COUNT(*) FROM road_hazards WHERE type = 'speed_bump'").fetchone()[0]
        print(
            f"[check] {pack_code.upper()} places DB ready ({places_source}): "
            f"{total_places:,} total places ({overture_count:,} Overture, {osm_count:,} OSM); "
            f"{total_addresses:,} total addresses ({overture_addr_count:,} Overture, {osm_addr_count:,} OSM); "
            f"road_hazards speed_bump={speed_bump_count:,}.",
            flush=True,
        )

        is_full_state = "parent" not in ALL_PACK_CATALOG.get(pack_code.lower(), {})
        if is_full_state and places_source != "osm-only" and overture_count < FULL_STATE_MIN_OVERTURE_PLACES:
            print(
                f"RAHYAB WARNING: Full state {pack_code.upper()} has only {overture_count:,} Overture places "
                f"(expected at least {FULL_STATE_MIN_OVERTURE_PLACES:,}).",
                flush=True,
            )
        if is_full_state and total_addresses < FULL_STATE_MIN_ADDRESSES:
            print(
                f"RAHYAB WARNING: Full state {pack_code.upper()} has only {total_addresses:,} addresses "
                f"(expected at least {FULL_STATE_MIN_ADDRESSES:,}).",
                flush=True,
            )

        best_buy_candidates = cur.execute(
            """
            SELECT p.name, p.brand, p.category, p.address, p.city, p.state, p.postcode, p.lat, p.lon, p.source
            FROM places_fts
            JOIN places p ON p.id = places_fts.rowid
            WHERE places_fts MATCH '"best" "buy"'
            ORDER BY bm25(places_fts, 10.0, 12.0, 4.0, 5.0, 3.0, 2.0) ASC
            LIMIT 200
            """
        ).fetchall()
        eugene_best_buy = []
        for row in best_buy_candidates:
            dist_m = _haversine_meters(EUGENE_OR_LAT, EUGENE_OR_LON, row[7], row[8])
            if dist_m <= EUGENE_CHECK_RADIUS_M:
                eugene_best_buy.append((dist_m, row))
        eugene_best_buy.sort(key=lambda item: item[0])

        if eugene_best_buy:
            for idx, (dist_m, (b_name, b_brand, b_cat, b_addr, b_city, b_state, b_zip, _, _, b_src)) in enumerate(eugene_best_buy, start=1):
                formatted_addr = ", ".join(p for p in (b_addr, b_city, b_state, b_zip) if p)
                print(
                    f"[check] Eugene Best Buy FTS5 match #{idx} ({dist_m / 1000.0:.2f} km from Eugene): "
                    f"{b_name} (brand='{b_brand}', source='{b_src}') — {formatted_addr or '(no street address)'}",
                    flush=True,
                )
        else:
            print(
                f"[check] Eugene Best Buy FTS5 search (within 15 km of {EUGENE_OR_LAT}, {EUGENE_OR_LON}) "
                f"returned 0 matches in {pack_code.upper()}.",
                flush=True,
            )

        # Eugene "24th Ave" address verification
        eugene_24th_rows = cur.execute(
            """
            SELECT a.number, a.street, a.city, a.state, a.postcode, a.lat, a.lon, a.source
            FROM addresses_fts
            JOIN addresses a ON a.id = addresses_fts.rowid
            WHERE addresses_fts MATCH 'street:("24th" "ave")'
            LIMIT 200
            """
        ).fetchall()
        eugene_24th_matches = [
            r for r in eugene_24th_rows
            if _haversine_meters(EUGENE_OR_LAT, EUGENE_OR_LON, r[5], r[6]) <= EUGENE_CHECK_RADIUS_M
        ]
        if eugene_24th_matches:
            sample = eugene_24th_matches[0]
            print(
                f"[check] Eugene '24th Ave' address verification: {len(eugene_24th_matches):,} match(es) "
                f"(e.g. {sample[0]} {sample[1]}, {sample[2]} {sample[3]} {sample[4]} [{sample[7]}]).",
                flush=True,
            )
        else:
            print(
                f"[check] Eugene '24th Ave' address verification returned 0 matches in {pack_code.upper()}.",
                flush=True,
            )

        conn.close()
        conn = None
        print(f"[sqlite] Built {out_db} ({out_db.stat().st_size / (1024 * 1024):.1f} MB)", flush=True)
        return places_source, total_addresses
    finally:
        if stage_conn is not None:
            try:
                stage_conn.close()
            except Exception:
                pass
        if conn is not None:
            try:
                conn.close()
            except Exception:
                pass
        if prev_sqlite_tmpdir is None:
            os.environ.pop("SQLITE_TMPDIR", None)
        else:
            os.environ["SQLITE_TMPDIR"] = prev_sqlite_tmpdir
        shutil.rmtree(work_tmp, ignore_errors=True)


def split_file_if_needed(path: Path, base_url: str, max_chunk_bytes: int = GITHUB_ASSET_SPLIT_BYTES) -> dict:
    """
    Creates a manifest PackFileEntry. If `path` exceeds GitHub Releases' 2 GiB asset limit
    (threshold 1.9 GiB), automatically splits it into `<name>.part001`, `<name>.part002`, ...
    and records every part + full-file SHA-256 so the Android app downloads and rejoins them.
    """
    total_size = path.stat().st_size
    full_sha = sha256_file(path)
    rel_name = path.name
    url = f"{base_url.rstrip('/')}/{rel_name}" if base_url else rel_name

    if total_size <= max_chunk_bytes:
        return {
            "filename": rel_name,
            "url": url,
            "sizeBytes": total_size,
            "sha256": full_sha,
            "parts": [],
        }

    print(f"[split] {rel_name} is {total_size / (1024**3):.2f} GiB (> 1.9 GiB); splitting for GitHub Releases...", flush=True)
    parts_meta = []
    part_idx = 1
    with path.open("rb") as src:
        while True:
            part_name = f"{rel_name}.part{part_idx:03d}"
            part_path = path.parent / part_name
            written = 0
            part_hash = hashlib.sha256()
            with part_path.open("wb") as dst:
                while written < max_chunk_bytes:
                    chunk = src.read(min(4 * 1024 * 1024, max_chunk_bytes - written))
                    if not chunk:
                        break
                    dst.write(chunk)
                    part_hash.update(chunk)
                    written += len(chunk)
            if written == 0:
                part_path.unlink(missing_ok=True)
                break
            part_url = f"{base_url.rstrip('/')}/{part_name}" if base_url else part_name
            parts_meta.append({
                "filename": part_name,
                "url": part_url,
                "sizeBytes": written,
                "sha256": part_hash.hexdigest(),
            })
            part_idx += 1

    # Remove the oversized unsplit file so CI only uploads valid <= 1.9 GiB release assets
    path.unlink(missing_ok=True)
    return {
        "filename": rel_name,
        "url": url,
        "sizeBytes": total_size,
        "sha256": full_sha,
        "parts": parts_meta,
    }


def write_pack_manifest_entry(
    pack_code: str,
    output_dir: Path,
    base_url: str,
    version: str,
    build_version: str,
    places_source: str = "overture+osm",
    address_count: int = 0,
) -> dict:
    meta = ALL_PACK_CATALOG[pack_code]
    pm = output_dir / f"{pack_code}.pmtiles"
    vh = output_dir / f"{pack_code}_valhalla.tar"
    db = output_dir / f"{pack_code}_places.db"

    pm_e = split_file_if_needed(pm, base_url)
    vh_e = split_file_if_needed(vh, base_url)
    db_e = split_file_if_needed(db, base_url)

    entry = {
        "stateCode": pack_code,
        "name": meta["name"],
        "version": version,
        "buildVersion": build_version,
        "parentStateCode": meta.get("parent"),
        "placesSource": places_source,
        "addressCount": address_count,
        "totalSizeBytes": pm_e["sizeBytes"] + vh_e["sizeBytes"] + db_e["sizeBytes"],
        "pmtiles": pm_e,
        "valhalla": vh_e,
        "places": db_e,
    }
    extras_db = output_dir / f"{pack_code}_extras.db"
    if extras_db.is_file() and extras_db.stat().st_size > 0:
        coverage_obj = _read_extras_coverage(extras_db)
        ex_e = split_file_if_needed(extras_db, base_url)
        entry["extras"] = ex_e
        entry["optionalSizeBytes"] = ex_e["sizeBytes"]
        if coverage_obj:
            entry["coverage"] = coverage_obj
    single_manifest = output_dir / f"manifest_{pack_code}.json"
    single_manifest.write_text(json.dumps(entry, indent=2), encoding="utf-8")
    return entry


def _read_extras_coverage(extras_db: Path) -> dict | None:
    try:
        conn = sqlite3.connect(f"file:{extras_db}?mode=ro", uri=True)
        try:
            row = conn.execute(
                "SELECT value FROM meta WHERE key = 'osm_coverage_json'"
            ).fetchone()
            if row and row[0]:
                parsed = json.loads(row[0])
                if isinstance(parsed, dict):
                    return parsed
        finally:
            conn.close()
    except Exception:
        return None
    return None


def merge_manifests(
    manifest_files: list[Path],
    output_manifest: Path,
    base_url: str,
    build_version: str,
    existing_manifest: Path | None = None,
) -> None:
    """Merges per-state/region manifest JSONs with any existing release manifest.json."""
    by_code: dict[str, dict] = {}
    if existing_manifest and existing_manifest.exists():
        try:
            old = json.loads(existing_manifest.read_text(encoding="utf-8"))
            for item in old.get("states", []):
                by_code[item["stateCode"].lower()] = item
        except Exception as exc:
            print(f"[warn] Could not read existing manifest {existing_manifest}: {exc}", flush=True)

    for mf in manifest_files:
        if not mf.exists():
            continue
        data = json.loads(mf.read_text(encoding="utf-8"))
        if "states" in data:
            for item in data["states"]:
                by_code[item["stateCode"].lower()] = item
        elif "stateCode" in data:
            by_code[data["stateCode"].lower()] = data

    merged = {
        "schemaVersion": 2,
        "generatedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        "buildVersion": build_version,
        "baseUrl": base_url.rstrip("/"),
        "states": [by_code[k] for k in sorted(by_code.keys())],
    }
    output_manifest.write_text(json.dumps(merged, indent=2), encoding="utf-8")
    print(f"[manifest] Wrote {output_manifest} with {len(merged['states'])} pack(s).", flush=True)


PUBLISHED_MANIFEST_URL = (
    "https://github.com/alinematiabkenar-ux/rahyab/releases/download/packs-latest/manifest.json"
)


def resolve_published_state_codes(manifest_url: str = PUBLISHED_MANIFEST_URL) -> list[str]:
    """Fetches the live published manifest.json via stdlib urllib and extracts unique base state codes."""
    import urllib.request

    try:
        req = urllib.request.Request(
            manifest_url,
            headers={"User-Agent": "RahYab-Pipeline/1.0", "Accept": "application/json"},
        )
        with urllib.request.urlopen(req, timeout=20) as resp:
            payload = json.loads(resp.read().decode("utf-8"))
        seen: list[str] = []
        for entry in payload.get("states", []):
            raw_code = (
                entry.get("parentStateCode")
                or ALL_PACK_CATALOG.get((entry.get("stateCode") or "").strip().lower(), {}).get("parent")
                or entry.get("stateCode")
                or ""
            ).strip().lower()
            if raw_code and raw_code not in seen:
                seen.append(raw_code)
        if seen:
            print(f"[resolve-matrix] Published base states from manifest: {seen}", file=sys.stderr, flush=True)
            return seen
        print("[resolve-matrix] Published manifest had no states; falling back to ['or'].", file=sys.stderr, flush=True)
    except Exception as exc:
        print(
            f"[resolve-matrix] Could not fetch {manifest_url} ({exc}); falling back to ['or'].",
            file=sys.stderr,
            flush=True,
        )
    return ["or"]


def _run_pack_stage(stage_name: str, fn):
    try:
        return fn()
    except Exception as exc:
        print(
            f"[FATAL] stage {stage_name} failed: {type(exc).__name__}: {exc}",
            flush=True,
        )
        if isinstance(exc, CommandFailedError) and exc.tail_lines:
            print(f"[FATAL] last {len(exc.tail_lines)} output lines from stage {stage_name}:", flush=True)
            for tl in exc.tail_lines:
                print(f"  | {tl}", flush=True)
        sys.exit(1)


def build_pack(
    pack_code: str,
    output_dir: Path,
    cache_dir: Path,
    protomaps_url: str,
    overture_release: str,
    base_url: str,
    version: str,
    build_version: str,
    skip_pmtiles: bool = False,
    skip_valhalla: bool = False,
    skip_places: bool = False,
) -> dict:
    code = pack_code.lower()
    if code not in ALL_PACK_CATALOG:
        raise SystemExit(f"Unknown state or region code: {pack_code}")

    meta = ALL_PACK_CATALOG[code]
    print(f"\n========== Building RahYab Pack: {meta['name']} ({code.upper()}) ==========", flush=True)
    primary_pbf = _run_pack_stage(
        "download",
        lambda: download_geofabrik_pbf(meta["slug"], cache_dir, bbox=meta["bbox"]),
    )

    if not skip_pmtiles:
        _run_pack_stage(
            "pmtiles",
            lambda: extract_pmtiles(code, meta["bbox"], protomaps_url, output_dir / f"{code}.pmtiles"),
        )
        log_resource_usage(f"{code}:pmtiles:after", [output_dir, cache_dir])

    if not skip_valhalla:
        buffered_pbf = _run_pack_stage(
            "buffered_pbf",
            lambda: prepare_buffered_routing_pbf(code, meta, primary_pbf, cache_dir),
        )
        _run_pack_stage(
            "valhalla",
            lambda: build_valhalla_tiles(
                code,
                buffered_pbf,
                cache_dir,
                output_dir / f"{code}_valhalla.tar",
                bbox=meta["bbox"],
            ),
        )
        if buffered_pbf != primary_pbf:
            buffered_pbf.unlink(missing_ok=True)
        log_resource_usage(f"{code}:valhalla:after", [output_dir, cache_dir])

    places_source = "overture+osm"
    address_count = 0
    if not skip_places:
        places_source, address_count = _run_pack_stage(
            "places",
            lambda: build_places_fts5_db(
                code, meta["abbr"], meta["bbox"], primary_pbf, overture_release, output_dir / f"{code}_places.db"
            ),
        )

    try:
        build_extras_db(
            code,
            meta["abbr"],
            meta["bbox"],
            output_dir / f"{code}_extras.db",
            pbf_path=primary_pbf,
        )
    except Exception as exc:
        print(f"[warn] extras step build_extras_db skipped: {exc}", flush=True)

    return write_pack_manifest_entry(
        code,
        output_dir,
        base_url,
        version,
        build_version,
        places_source=places_source,
        address_count=address_count,
    )


def main():
    parser = argparse.ArgumentParser(description="Build offline RahYab US state & regional packs")
    parser.add_argument("--state", nargs="+", help="State or region code(s), e.g. or wa ca-north")
    parser.add_argument("--all", action="store_true", help="Build all 50 states + D.C. (splitting CA/TX/FL/NY)")
    parser.add_argument("--resolve-matrix", help="Print JSON array of resolved pack codes for GitHub Actions matrix")
    parser.add_argument("--no-split-large", action="store_true", help="Do not auto-split CA/TX/FL/NY into regions")
    parser.add_argument("--merge-manifests", nargs="*", help="Merge per-pack manifest_*.json files into output manifest.json")
    parser.add_argument("--existing-manifest", help="Optional existing manifest.json to preserve untouched states")
    parser.add_argument("--output-dir", default="/output", help="Output directory for generated packs")
    parser.add_argument("--cache-dir", default="/cache", help="Cache directory for Geofabrik PBF downloads")
    parser.add_argument("--version", default=datetime.date.today().strftime("%Y.%m.%d"), help="Pack version string")
    parser.add_argument("--build-version", default=datetime.date.today().strftime("%Y.%m.%d"), help="Shared build version tag")
    parser.add_argument("--base-url", default=os.environ.get("PUBLIC_BASE_URL", ""), help="Public release download base URL")
    parser.add_argument(
        "--protomaps-url",
        default=os.environ.get("PROTOMAPS_BASEMAP_URL", "https://build.protomaps.com/20250219.pmtiles"),
        help="Protomaps daily basemap PMTiles URL",
    )
    parser.add_argument(
        "--overture-release",
        default=os.environ.get("OVERTURE_RELEASE", "2025-02-19.0"),
        help="Overture Maps release tag",
    )
    parser.add_argument("--skip-pmtiles", action="store_true")
    parser.add_argument("--skip-valhalla", action="store_true")
    parser.add_argument("--skip-places", action="store_true")

    args = parser.parse_args()

    if args.resolve_matrix is not None:
        raw_matrix = args.resolve_matrix.strip()
        if raw_matrix.lower() == "published":
            base_codes = resolve_published_state_codes()
            resolved = resolve_pack_targets(",".join(base_codes), split_large_states=not args.no_split_large)
            print(f"[resolve-matrix] Resolved published targets: {resolved}", file=sys.stderr, flush=True)
        else:
            resolved = resolve_pack_targets(raw_matrix, split_large_states=not args.no_split_large)
        print(json.dumps(resolved))
        return

    if args.merge_manifests is not None:
        valid_files = [Path(p) for p in args.merge_manifests if Path(p).is_file()]
        if not valid_files:
            print(
                "[manifest] Skipping manifest merge: no new per-pack manifests found (all pack builds failed or were skipped).",
                flush=True,
            )
            return
        output_dir = Path(args.output_dir)
        existing = Path(args.existing_manifest) if args.existing_manifest else None
        merge_manifests(valid_files, output_dir / "manifest.json", args.base_url, args.build_version, existing)
        return

    raw_spec = "all" if args.all else " ".join(args.state or [])
    if not raw_spec.strip():
        parser.error("Specify --state <code...>, --all, --resolve-matrix, or --merge-manifests")

    output_dir = Path(args.output_dir)
    cache_dir = Path(args.cache_dir)
    output_dir.mkdir(parents=True, exist_ok=True)
    cache_dir.mkdir(parents=True, exist_ok=True)

    targets = resolve_pack_targets(raw_spec, split_large_states=not args.no_split_large)
    manifest_files: list[Path] = []
    for code in targets:
        build_pack(
            pack_code=code,
            output_dir=output_dir,
            cache_dir=cache_dir,
            protomaps_url=args.protomaps_url,
            overture_release=args.overture_release,
            base_url=args.base_url,
            version=args.version,
            build_version=args.build_version,
            skip_pmtiles=args.skip_pmtiles,
            skip_valhalla=args.skip_valhalla,
            skip_places=args.skip_places,
        )
        manifest_files.append(output_dir / f"manifest_{code}.json")

    merge_manifests(manifest_files, output_dir / "manifest.json", args.base_url, args.build_version)


if __name__ == "__main__":
    main()

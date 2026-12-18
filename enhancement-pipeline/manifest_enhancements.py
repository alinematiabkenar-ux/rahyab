#!/usr/bin/env python3
"""Asset splitting, SHA-256 checksums, and enhancements_manifest.json generator/merger."""
from __future__ import annotations

import argparse
import datetime
import hashlib
import json
import sqlite3
from pathlib import Path
from typing import Any

from regions import get_region_spec

# Stay comfortably under GitHub's 2 GiB per-asset limit
DEFAULT_SPLIT_THRESHOLD_BYTES = 1_900_000_000


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def split_asset_if_needed(
    asset_path: Path,
    split_threshold_bytes: int = DEFAULT_SPLIT_THRESHOLD_BYTES,
) -> list[dict[str, Any]]:
    """
    If `asset_path` exceeds `split_threshold_bytes`, split it into `<name>.part000`, ...
    and return metadata for each part. Otherwise return an empty list (single-file asset).
    """
    size = asset_path.stat().st_size
    if size <= split_threshold_bytes:
        return []

    parts: list[dict[str, Any]] = []
    index = 0
    with asset_path.open("rb") as src:
        while True:
            part_name = f"{asset_path.name}.part{index:03d}"
            part_path = asset_path.parent / part_name
            written = 0
            h = hashlib.sha256()
            with part_path.open("wb") as dst:
                while written < split_threshold_bytes:
                    to_read = min(4 * 1024 * 1024, split_threshold_bytes - written)
                    buf = src.read(to_read)
                    if not buf:
                        break
                    dst.write(buf)
                    h.update(buf)
                    written += len(buf)
            if written == 0:
                part_path.unlink(missing_ok=True)
                break
            parts.append(
                {
                    "part_index": index,
                    "filename": part_name,
                    "size_bytes": written,
                    "sha256": h.hexdigest(),
                }
            )
            index += 1
    return parts


def inspect_pack_for_manifest(
    db_path: Path,
    repo_slug: str,
    release_tag: str = "enhancements-latest",
    split_threshold_bytes: int = DEFAULT_SPLIT_THRESHOLD_BYTES,
) -> dict[str, Any]:
    conn = sqlite3.connect(str(db_path))
    try:
        meta = dict(conn.execute("SELECT key, value FROM meta").fetchall())
        datasets = []
        for row in conn.execute(
            """
            SELECT dataset_id, source_agency, dataset_name, source_pub_date, license,
                   attribution, records_downloaded, records_accepted, records_rejected
            FROM datasets ORDER BY dataset_id
            """
        ).fetchall():
            datasets.append(
                {
                    "dataset_id": row[0],
                    "source_agency": row[1],
                    "dataset_name": row[2],
                    "source_pub_date": row[3] or "",
                    "license": row[4],
                    "attribution": row[5],
                    "records_downloaded": row[6],
                    "records_accepted": row[7],
                    "records_rejected": row[8],
                }
            )
        counts = {
            "road_segments": conn.execute("SELECT COUNT(*) FROM road_segments").fetchone()[0],
            "traffic_signals": conn.execute("SELECT COUNT(*) FROM traffic_signals").fetchone()[0],
            "highway_exits": conn.execute("SELECT COUNT(*) FROM highway_exits").fetchone()[0],
            "road_restrictions": conn.execute("SELECT COUNT(*) FROM road_restrictions").fetchone()[0],
            "verified_through_lanes": conn.execute("SELECT COUNT(*) FROM road_segments WHERE through_lanes IS NOT NULL AND through_lanes > 0").fetchone()[0],
            "usable_turn_lanes": conn.execute("SELECT COUNT(*) FROM road_segments WHERE turn_lanes IS NOT NULL AND TRIM(turn_lanes) <> ''").fetchone()[0],
            "verified_signed_exits": conn.execute("SELECT COUNT(*) FROM highway_exits WHERE exit_number IS NOT NULL AND TRIM(exit_number) <> ''").fetchone()[0],
        }
    finally:
        conn.close()

    region_id = meta["region_id"]
    spec = get_region_spec(region_id)
    total_size = db_path.stat().st_size
    full_sha = sha256_file(db_path)
    parts = split_asset_if_needed(db_path, split_threshold_bytes=split_threshold_bytes)
    base_dl = f"https://github.com/{repo_slug}/releases/download/{release_tag}"
    for p in parts:
        p["download_url"] = f"{base_dl}/{p['filename']}"

    return {
        "id": f"{region_id}_advanced_roads",
        "region_id": region_id,
        "pack_type": "advanced_roads",
        "name_en": spec.name_en,
        "name_fa": spec.name_fa,
        "filename": db_path.name,
        "version": meta.get("build_version", ""),
        "schema_version": meta.get("schema_version", "1"),
        "pack_format": meta.get("pack_format", "rahyab_advanced_roads_v1"),
        "built_at_utc": meta.get("built_at_utc", ""),
        "size_bytes": total_size,
        "sha256": full_sha,
        "download_url": f"{base_dl}/{db_path.name}" if not parts else "",
        "parts": parts,
        "counts": counts,
        "datasets": datasets,
    }


def merge_manifest(
    existing_manifest_path: Path | None,
    new_entries: list[dict[str, Any]],
    release_tag: str = "enhancements-latest",
) -> dict[str, Any]:
    by_id: dict[str, dict[str, Any]] = {}
    if existing_manifest_path and existing_manifest_path.is_file():
        try:
            raw = json.loads(existing_manifest_path.read_text(encoding="utf-8"))
            for item in raw.get("packs") or []:
                if isinstance(item, dict) and item.get("id"):
                    by_id[str(item["id"])] = item
        except Exception:
            pass
    for entry in new_entries:
        by_id[str(entry["id"])] = entry
    ordered = sorted(by_id.values(), key=lambda x: str(x.get("id", "")))
    return {
        "manifest_version": 1,
        "release_tag": release_tag,
        "generated_at_utc": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "packs": ordered,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Build/merge enhancements_manifest.json from built .db packs.")
    parser.add_argument("--repo", default="alinematiabkenar-ux/rahyab")
    parser.add_argument("--release-tag", default="enhancements-latest")
    parser.add_argument("--existing", type=Path, default=None)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--split-threshold-bytes", type=int, default=DEFAULT_SPLIT_THRESHOLD_BYTES)
    parser.add_argument("dbs", nargs="+", type=Path)
    args = parser.parse_args()

    entries = [
        inspect_pack_for_manifest(
            db_path=p,
            repo_slug=args.repo,
            release_tag=args.release_tag,
            split_threshold_bytes=args.split_threshold_bytes,
        )
        for p in args.dbs
    ]
    merged = merge_manifest(args.existing, entries, release_tag=args.release_tag)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(merged, indent=2), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

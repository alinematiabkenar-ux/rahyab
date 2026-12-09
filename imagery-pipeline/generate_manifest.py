#!/usr/bin/env python3
"""
M7: Builds and merges imagery_manifest.json for the `imagery-latest` GitHub Release.
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import json
from pathlib import Path
from typing import Dict, List

from build_imagery_pmtiles import ATTR_RELIEF, ATTR_SAT
from fetch_tiles import expand_bbox


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def build_manifest_entries(
    artifacts_dir: Path,
    owner: str,
    repo: str,
    version: str,
    existing_manifest: Path | None = None,
) -> Dict[str, object]:
    here = Path(__file__).resolve().parent
    states_map = json.loads((here / "state_bboxes.json").read_text(encoding="utf-8"))["states"]
    metros_list = json.loads((here / "metros.json").read_text(encoding="utf-8"))["metros"]
    metros_map = {m["id"]: m for m in metros_list}

    by_id: Dict[str, dict] = {}
    if existing_manifest and existing_manifest.exists():
        try:
            old = json.loads(existing_manifest.read_text(encoding="utf-8"))
            for item in old.get("packs", []):
                if "id" in item:
                    by_id[item["id"]] = item
        except Exception:
            pass

    base_url = f"https://github.com/{owner}/{repo}/releases/download/imagery-latest"

    for pmtiles in sorted(artifacts_dir.rglob("*.pmtiles")):
        fname = pmtiles.name
        size_bytes = pmtiles.stat().st_size
        digest = sha256_file(pmtiles)
        url = f"{base_url}/{fname}"

        if fname.endswith("_sat_base.pmtiles"):
            st_code = fname[: -len("_sat_base.pmtiles")]
            st = states_map.get(st_code, {"name": {"en": st_code.upper(), "fa": st_code.upper()}, "bbox": [-125, 42, -116, 47]})
            bbox = list(expand_bbox(tuple(st["bbox"]), pad_deg=0.1))
            entry = {
                "id": f"{st_code}_sat_base",
                "kind": "sat_base",
                "state": st_code,
                "name": {"en": f"{st['name']['en']} Satellite Base", "fa": f"پایه ماهواره‌ای {st['name']['fa']}"},
                "bbox": bbox,
                "minzoom": 0,
                "maxzoom": 12,
                "sizeBytes": size_bytes,
                "sha256": digest,
                "url": url,
                "version": version,
                "attribution": ATTR_SAT,
            }
        elif fname.endswith("_relief.pmtiles"):
            st_code = fname[: -len("_relief.pmtiles")]
            st = states_map.get(st_code, {"name": {"en": st_code.upper(), "fa": st_code.upper()}, "bbox": [-125, 42, -116, 47]})
            bbox = list(expand_bbox(tuple(st["bbox"]), pad_deg=0.1))
            entry = {
                "id": f"{st_code}_relief",
                "kind": "relief",
                "state": st_code,
                "name": {"en": f"{st['name']['en']} Shaded Relief", "fa": f"پستی‌وبلندی {st['name']['fa']}"},
                "bbox": bbox,
                "minzoom": 0,
                "maxzoom": 12,
                "sizeBytes": size_bytes,
                "sha256": digest,
                "url": url,
                "version": version,
                "attribution": ATTR_RELIEF,
            }
        elif fname.endswith("_sat.pmtiles"):
            metro_id = fname[: -len("_sat.pmtiles")]
            m = metros_map.get(metro_id)
            if m is None:
                continue
            entry = {
                "id": metro_id,
                "kind": "sat_metro",
                "state": m["state"],
                "name": m["name"],
                "bbox": m["bbox"],
                "minzoom": int(m["minzoom"]),
                "maxzoom": int(m["maxzoom"]),
                "sizeBytes": size_bytes,
                "sha256": digest,
                "url": url,
                "version": version,
                "attribution": ATTR_SAT,
            }
        else:
            continue

        by_id[entry["id"]] = entry

    packs: List[dict] = sorted(by_id.values(), key=lambda x: (x["state"], x["kind"], x["id"]))
    return {
        "schemaVersion": 1,
        "version": version,
        "generatedAtUtc": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "packs": packs,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description="Generate imagery_manifest.json")
    parser.add_argument("--artifacts-dir", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--existing", type=Path, default=None)
    parser.add_argument("--owner", default="alinematiabkenar-ux")
    parser.add_argument("--repo", default="rahyab")
    parser.add_argument("--version", default=datetime.datetime.now(datetime.timezone.utc).strftime("%Y.%m.%d"))
    args = parser.parse_args()

    manifest = build_manifest_entries(
        artifacts_dir=args.artifacts_dir,
        owner=args.owner,
        repo=args.repo,
        version=args.version,
        existing_manifest=args.existing,
    )
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"Wrote {args.out} with {len(manifest['packs'])} pack entries")


if __name__ == "__main__":
    main()

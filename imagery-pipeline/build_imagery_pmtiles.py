#!/usr/bin/env python3
"""
M6: Streaming PMTiles v3 raster archive builder (JPEG quality 72 for imagery, grayscale for relief).
Writes spec-compliant PMTiles v3 files without holding tile payloads in RAM, and includes
a lightweight reader for unit-test round-trip verification.
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import json
import shutil
import struct
import tempfile
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Tuple

from fetch_tiles import expand_bbox, stream_fetched_tiles

PMTILES_MAGIC = b"PMTiles"
PMTILES_VERSION = 3
HEADER_SIZE = 127
COMP_NONE = 1
COMP_GZIP = 2
TILE_TYPE_JPEG = 2

ATTR_SAT = "Imagery: USDA NAIP / USGS The National Map"
ATTR_RELIEF = "Relief: USGS 3DEP"


def _rotate(n: int, x: int, y: int, rx: int, ry: int) -> Tuple[int, int]:
    if ry == 0:
        if rx == 1:
            x = n - 1 - x
            y = n - 1 - y
        x, y = y, x
    return x, y


def zxy_to_tileid(z: int, x: int, y: int) -> int:
    """Convert (z, x, y) to PMTiles v3 Hilbert curve TileID."""
    if z == 0:
        return 0
    acc = ((1 << (2 * z)) - 1) // 3
    n = 1 << z
    tx, ty = x, y
    d = 0
    s = n >> 1
    while s > 0:
        rx = 1 if (tx & s) > 0 else 0
        ry = 1 if (ty & s) > 0 else 0
        d += s * s * ((3 * rx) ^ ry)
        tx, ty = _rotate(s, tx, ty, rx, ry)
        s >>= 1
    return acc + d


def _encode_varint(val: int) -> bytes:
    out = bytearray()
    while True:
        b = val & 0x7F
        val >>= 7
        if val:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def _decode_varint(buf: bytes, pos: int) -> Tuple[int, int]:
    shift = 0
    result = 0
    while True:
        b = buf[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if (b & 0x80) == 0:
            return result, pos
        shift += 7


def serialize_directory(entries: List[Tuple[int, int, int, int]]) -> bytes:
    """Encode PMTiles v3 directory entries [(tile_id, offset, length, run_length)] + gzip."""
    entries = sorted(entries, key=lambda e: e[0])
    out = bytearray()
    out.extend(_encode_varint(len(entries)))

    last_id = 0
    for tile_id, _, _, _ in entries:
        out.extend(_encode_varint(tile_id - last_id))
        last_id = tile_id

    for _, _, _, run_len in entries:
        out.extend(_encode_varint(run_len))

    for _, _, length, _ in entries:
        out.extend(_encode_varint(length))

    prev_offset = 0
    prev_len = 0
    for idx, (_, offset, length, _) in enumerate(entries):
        if idx > 0 and offset == prev_offset + prev_len:
            out.extend(_encode_varint(0))
        else:
            out.extend(_encode_varint(offset + 1))
        prev_offset = offset
        prev_len = length

    return gzip.compress(bytes(out))


def deserialize_directory(raw_gzip: bytes) -> List[Tuple[int, int, int, int]]:
    """Decode gzipped PMTiles v3 directory into [(tile_id, offset, length, run_length)]."""
    data = gzip.decompress(raw_gzip)
    count, pos = _decode_varint(data, 0)
    tile_ids: List[int] = []
    last_id = 0
    for _ in range(count):
        delta, pos = _decode_varint(data, pos)
        last_id += delta
        tile_ids.append(last_id)

    run_lens: List[int] = []
    for _ in range(count):
        rl, pos = _decode_varint(data, pos)
        run_lens.append(rl)

    lengths: List[int] = []
    for _ in range(count):
        ln, pos = _decode_varint(data, pos)
        lengths.append(ln)

    offsets: List[int] = []
    for i in range(count):
        raw_off, pos = _decode_varint(data, pos)
        if raw_off == 0 and i > 0:
            offsets.append(offsets[i - 1] + lengths[i - 1])
        else:
            offsets.append(raw_off - 1)

    return [
        (tile_ids[i], offsets[i], lengths[i], run_lens[i]) for i in range(count)
    ]


def build_pmtiles_from_stream(
    tiles: Iterable[Tuple[int, int, int, bytes]],
    out_path: Path,
    name: str,
    bbox: Tuple[float, float, float, float],
    minzoom: int,
    maxzoom: int,
    attribution: str,
) -> int:
    """Stream (z, x, y, jpeg_bytes) into a valid PMTiles v3 file. Returns tile count."""
    out_path.parent.mkdir(parents=True, exist_ok=True)
    dedup: Dict[bytes, Tuple[int, int]] = {}
    raw_entries: List[Tuple[int, int, int, int]] = []
    tile_data_len = 0

    with tempfile.NamedTemporaryFile(delete=False) as tmp_data:
        tmp_data_path = Path(tmp_data.name)
        try:
            for z, x, y, payload in tiles:
                digest = hashlib.sha256(payload).digest()
                loc = dedup.get(digest)
                if loc is None:
                    offset = tile_data_len
                    length = len(payload)
                    tmp_data.write(payload)
                    tile_data_len += length
                    loc = (offset, length)
                    dedup[digest] = loc
                tid = zxy_to_tileid(z, x, y)
                raw_entries.append((tid, loc[0], loc[1], 1))
            tmp_data.flush()

            root_dir = serialize_directory(raw_entries)
            min_lon, min_lat, max_lon, max_lat = bbox
            metadata_obj = {
                "name": name,
                "bounds": f"{min_lon},{min_lat},{max_lon},{max_lat}",
                "minzoom": str(minzoom),
                "maxzoom": str(maxzoom),
                "attribution": attribution,
                "format": "jpg",
                "type": "baselayer",
            }
            meta_bytes = gzip.compress(json.dumps(metadata_obj).encode("utf-8"))

            root_offset = HEADER_SIZE
            meta_offset = root_offset + len(root_dir)
            leaf_offset = meta_offset + len(meta_bytes)
            tile_offset = leaf_offset

            center_lon = (min_lon + max_lon) / 2.0
            center_lat = (min_lat + max_lat) / 2.0
            center_zoom = min(maxzoom, max(minzoom, (minzoom + maxzoom) // 2))

            header = struct.pack(
                "<7sBQQQQQQQQQQQBBBBBBiiiiBii",
                PMTILES_MAGIC,
                PMTILES_VERSION,
                root_offset,
                len(root_dir),
                meta_offset,
                len(meta_bytes),
                leaf_offset,
                0,
                tile_offset,
                tile_data_len,
                len(raw_entries),
                len(raw_entries),
                len(dedup),
                1,
                COMP_GZIP,
                COMP_NONE,
                TILE_TYPE_JPEG,
                minzoom,
                maxzoom,
                int(round(min_lon * 1e7)),
                int(round(min_lat * 1e7)),
                int(round(max_lon * 1e7)),
                int(round(max_lat * 1e7)),
                center_zoom,
                int(round(center_lon * 1e7)),
                int(round(center_lat * 1e7)),
            )
            assert len(header) == HEADER_SIZE

            tmp_out = out_path.with_suffix(".pmtiles.tmp")
            with open(tmp_out, "wb") as fout:
                fout.write(header)
                fout.write(root_dir)
                fout.write(meta_bytes)
                with open(tmp_data_path, "rb") as fin:
                    shutil.copyfileobj(fin, fout, length=1024 * 1024)
            tmp_out.replace(out_path)
            return len(raw_entries)
        finally:
            if tmp_data_path.exists():
                tmp_data_path.unlink()


def read_pmtiles_header(path: Path) -> Dict[str, object]:
    """Read and parse a PMTiles v3 header + JSON metadata."""
    with open(path, "rb") as f:
        hdr = f.read(HEADER_SIZE)
        fields = struct.unpack("<7sBQQQQQQQQQQQBBBBBBiiiiBii", hdr)
        meta_offset, meta_len = fields[4], fields[5]
        f.seek(meta_offset)
        metadata = json.loads(gzip.decompress(f.read(meta_len)).decode("utf-8"))
        return {
            "magic": fields[0],
            "version": fields[1],
            "root_offset": fields[2],
            "root_length": fields[3],
            "tile_data_offset": fields[8],
            "tile_data_length": fields[9],
            "addressed_tiles": fields[10],
            "tile_type": fields[16],
            "minzoom": fields[17],
            "maxzoom": fields[18],
            "metadata": metadata,
        }


def read_pmtiles_tile(path: Path, z: int, x: int, y: int) -> Optional[bytes]:
    """Read a single tile payload from a PMTiles v3 archive by (z, x, y)."""
    target_id = zxy_to_tileid(z, x, y)
    info = read_pmtiles_header(path)
    with open(path, "rb") as f:
        f.seek(int(info["root_offset"]))
        entries = deserialize_directory(f.read(int(info["root_length"])))
        for tid, offset, length, run_len in entries:
            if tid <= target_id < tid + run_len:
                f.seek(int(info["tile_data_offset"]) + offset)
                return f.read(length)
    return None


def main() -> None:
    parser = argparse.ArgumentParser(description="Build RahYab USGS imagery/relief PMTiles v3")
    parser.add_argument("--product", choices=["sat_base", "relief", "sat_metro"], required=True)
    parser.add_argument("--state", required=True, help="State code, e.g. or")
    parser.add_argument("--metro", default="", help="Metro id for sat_metro")
    parser.add_argument("--out", required=True, type=Path, help="Output .pmtiles path")
    parser.add_argument("--cache-dir", type=Path, default=Path(".tile-cache"))
    args = parser.parse_args()

    here = Path(__file__).resolve().parent
    if args.product == "sat_metro":
        metros = json.loads((here / "metros.json").read_text(encoding="utf-8"))["metros"]
        m = next((item for item in metros if item["id"] == args.metro), None)
        if m is None:
            raise SystemExit(f"Unknown metro id: {args.metro}")
        bbox = tuple(float(v) for v in m["bbox"])
        minz, maxz = int(m["minzoom"]), int(m["maxzoom"])
        kind, name, attr = "imagery", m["name"]["en"], ATTR_SAT
    else:
        states = json.loads((here / "state_bboxes.json").read_text(encoding="utf-8"))["states"]
        st = states.get(args.state.lower())
        if st is None:
            raise SystemExit(f"Unknown state code: {args.state}")
        bbox = expand_bbox(tuple(float(v) for v in st["bbox"]), pad_deg=0.1)
        minz, maxz = 0, 12
        if args.product == "relief":
            kind, name, attr = "relief", f"{st['name']['en']} Shaded Relief", ATTR_RELIEF
        else:
            kind, name, attr = "imagery", f"{st['name']['en']} Satellite Base", ATTR_SAT

    tiles = stream_fetched_tiles(kind=kind, bbox=bbox, minzoom=minz, maxzoom=maxz, cache_dir=args.cache_dir)
    count = build_pmtiles_from_stream(
        tiles=tiles,
        out_path=args.out,
        name=name,
        bbox=bbox,
        minzoom=minz,
        maxzoom=maxz,
        attribution=attr,
    )
    print(f"Built {args.out} ({count} tiles, {args.out.stat().st_size} bytes)")


if __name__ == "__main__":
    main()

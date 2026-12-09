#!/usr/bin/env python3
"""
M6: Unit tests for RahYab imagery-pipeline:
- Tile range calculation for bbox
- ArcGIS z/y/x URL order & User-Agent
- Empty and uniform tile detection
- PMTiles v3 header, metadata, and 4-tile round trip
"""

from __future__ import annotations

import io
import json
import tempfile
import unittest
from pathlib import Path

from build_imagery_pmtiles import (
    ATTR_SAT,
    PMTILES_MAGIC,
    PMTILES_VERSION,
    build_pmtiles_from_stream,
    read_pmtiles_header,
    read_pmtiles_tile,
    zxy_to_tileid,
)
from fetch_tiles import (
    USER_AGENT,
    bbox_to_tile_range,
    build_tile_url,
    is_empty_or_uniform_tile,
)

try:
    from PIL import Image
except ImportError:  # pragma: no cover
    Image = None


def _make_jpeg_bytes(pattern: bool = True, seed: int = 0) -> bytes:
    if Image is None:
        return bytes([(i + seed) % 256 for i in range(512)])
    img = Image.new("RGB", (32, 32))
    px = img.load()
    for y in range(32):
        for x in range(32):
            if pattern:
                px[x, y] = ((x * 8 + seed) % 256, (y * 8 + seed) % 256, ((x + y) * 4) % 256)
            else:
                px[x, y] = (240, 240, 240)
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=72)
    return buf.getvalue()


class ImageryPipelineTests(unittest.TestCase):
    def test_bbox_to_tile_range_eugene(self) -> None:
        x0, x1, y0, y1 = bbox_to_tile_range(-123.22, 43.98, -122.90, 44.14, 12)
        self.assertLessEqual(x0, x1)
        self.assertLessEqual(y0, y1)
        # Eugene at z12 is around x=646..649, y=1482..1485
        self.assertTrue(640 <= x0 <= 655)
        self.assertTrue(1475 <= y0 <= 1495)
        self.assertGreaterEqual((x1 - x0 + 1) * (y1 - y0 + 1), 4)

    def test_arcgis_zyx_url_order_and_user_agent(self) -> None:
        sat_url = build_tile_url("imagery", z=13, x=1295, y=2968)
        self.assertTrue(sat_url.endswith("/USGSImageryOnly/MapServer/tile/13/2968/1295"))
        rel_url = build_tile_url("relief", z=10, x=162, y=371)
        self.assertTrue(rel_url.endswith("/USGSShadedReliefOnly/MapServer/tile/10/371/162"))
        self.assertEqual(
            USER_AGENT,
            "RahYab-imagery-pipeline (+https://github.com/alinematiabkenar-ux/rahyab)",
        )

    def test_empty_and_uniform_tile_detection(self) -> None:
        self.assertTrue(is_empty_or_uniform_tile(b""))
        self.assertTrue(is_empty_or_uniform_tile(b"short"))
        if Image is not None:
            uniform_jpg = _make_jpeg_bytes(pattern=False)
            self.assertTrue(is_empty_or_uniform_tile(uniform_jpg))
            detailed_jpg = _make_jpeg_bytes(pattern=True, seed=17)
            self.assertFalse(is_empty_or_uniform_tile(detailed_jpg))

    def test_metros_json_has_13_reviewed_metros(self) -> None:
        metros_path = Path(__file__).resolve().parent / "metros.json"
        data = json.loads(metros_path.read_text(encoding="utf-8"))
        ids = {m["id"] for m in data["metros"]}
        expected = {
            "eugene-springfield", "salem", "portland", "corvallis-albany", "bend", "medford",
            "seattle-tacoma", "spokane", "olympia",
            "sf-bay-area", "sacramento",
            "los-angeles", "san-diego",
        }
        self.assertEqual(ids, expected)

    def test_pmtiles_v3_header_and_four_tile_round_trip(self) -> None:
        fake_tiles = [
            (2, 0, 1, _make_jpeg_bytes(pattern=True, seed=10)),
            (2, 1, 1, _make_jpeg_bytes(pattern=True, seed=30)),
            (2, 2, 1, _make_jpeg_bytes(pattern=True, seed=60)),
            (3, 1, 2, _make_jpeg_bytes(pattern=True, seed=90)),
        ]
        self.assertEqual(zxy_to_tileid(0, 0, 0), 0)
        self.assertGreater(zxy_to_tileid(3, 1, 2), zxy_to_tileid(2, 2, 1))

        with tempfile.TemporaryDirectory() as td:
            out_file = Path(td) / "test_sat.pmtiles"
            written = build_pmtiles_from_stream(
                tiles=fake_tiles,
                out_path=out_file,
                name="Test Sat",
                bbox=(-123.22, 43.98, -122.90, 44.14),
                minzoom=2,
                maxzoom=3,
                attribution=ATTR_SAT,
            )
            self.assertEqual(written, 4)
            hdr = read_pmtiles_header(out_file)
            self.assertEqual(hdr["magic"], PMTILES_MAGIC)
            self.assertEqual(hdr["version"], PMTILES_VERSION)
            self.assertEqual(hdr["addressed_tiles"], 4)
            self.assertEqual(hdr["minzoom"], 2)
            self.assertEqual(hdr["maxzoom"], 3)
            self.assertEqual(hdr["metadata"]["attribution"], ATTR_SAT)

            for z, x, y, expected_bytes in fake_tiles:
                got = read_pmtiles_tile(out_file, z, x, y)
                self.assertEqual(got, expected_bytes)
            self.assertIsNone(read_pmtiles_tile(out_file, 5, 1, 1))


if __name__ == "__main__":
    unittest.main()

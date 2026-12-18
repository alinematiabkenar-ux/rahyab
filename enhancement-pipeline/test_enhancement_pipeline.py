#!/usr/bin/env python3
"""Unit tests for the RahYab enhancement data pipeline."""
from __future__ import annotations

import json
import sqlite3
import tempfile
import unittest
from pathlib import Path

import sys

PIPELINE_DIR = Path(__file__).resolve().parent
if str(PIPELINE_DIR) not in sys.path:
    sys.path.insert(0, str(PIPELINE_DIR))

from geo_utils import (
    bearing_degrees,
    decode_polyline6,
    encode_polyline6,
    haversine_meters,
    is_valid_wgs84_point,
    polyline_bbox_and_bearing,
)
from manifest_enhancements import inspect_pack_for_manifest, merge_manifest, split_asset_if_needed
from regions import get_region_spec
from schema import (
    DatasetIngestionStats,
    init_advanced_roads_schema,
    populate_rtree_indexes,
    record_dataset_stats,
    validate_advanced_roads_db,
)
from sources_oregon import _effective_bearing, _normalize_oneway


class EnhancementPipelineTests(unittest.TestCase):
    def test_polyline6_roundtrip_and_bearing(self) -> None:
        pts = [(44.0521, -123.0868), (44.0582, -123.0868)]
        enc = encode_polyline6(pts)
        dec = decode_polyline6(enc)
        self.assertEqual(len(dec), 2)
        self.assertAlmostEqual(dec[0][0], pts[0][0], places=5)
        self.assertAlmostEqual(dec[0][1], pts[0][1], places=5)
        brg = bearing_degrees(pts[0][0], pts[0][1], pts[1][0], pts[1][1])
        self.assertIsNotNone(brg)
        assert brg is not None
        self.assertLess(abs(brg - 0.0), 1.0)
        self.assertGreater(haversine_meters(pts[0][0], pts[0][1], pts[1][0], pts[1][1]), 600.0)

    def test_wgs84_validation_rejects_state_plane_and_null_island(self) -> None:
        self.assertTrue(is_valid_wgs84_point(44.05, -123.09))
        self.assertFalse(is_valid_wgs84_point(0.0, 0.0))
        self.assertFalse(is_valid_wgs84_point(880000.0, 4240000.0))
        self.assertFalse(is_valid_wgs84_point(None, -123.0))

    def test_oneway_normalization_flips_tf_bearing(self) -> None:
        oneway, tdir = _normalize_oneway("TF")
        self.assertEqual(oneway, "TF")
        self.assertEqual(tdir, "TF")
        self.assertAlmostEqual(_effective_bearing(90.0, "TF") or -1.0, 270.0, places=3)
        self.assertAlmostEqual(_effective_bearing(90.0, "FT") or -1.0, 90.0, places=3)

    def test_sqlite_schema_rtree_query_and_manifest_split(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            db_path = tmp_dir / "or_advanced_roads.db"
            conn = sqlite3.connect(str(db_path))
            init_advanced_roads_schema(conn)
            conn.executemany(
                "INSERT INTO meta(key, value) VALUES (?, ?)",
                [
                    ("schema_version", "1"),
                    ("pack_format", "rahyab_advanced_roads_v1"),
                    ("region_id", "or"),
                    ("build_version", "2026.12.18.01"),
                    ("built_at_utc", "2026-12-18T01:00:00Z"),
                ],
            )
            pts = [(44.0520, -123.0868), (44.0540, -123.0868)]
            norm = polyline_bbox_and_bearing(pts)
            assert norm is not None
            _, (min_lat, min_lon, max_lat, max_lon), brg = norm
            conn.execute(
                """
                INSERT INTO road_segments(
                    dataset_id, source_record_id, source_pub_date, road_name, road_identifier,
                    speed_limit_mph, polyline, min_lat, min_lon, max_lat, max_lon, bearing_deg, confidence
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                ("odot_test", "1", "2026-12-01", "COBURG RD", "COBURG RD", 35, encode_polyline6(pts), min_lat, min_lon, max_lat, max_lon, brg, 0.94),
            )
            conn.execute(
                """
                INSERT INTO traffic_signals(
                    dataset_id, source_record_id, lat, lon, location_desc, is_verified_active, confidence
                ) VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                ("eugene_test", "sig-1", 44.0530, -123.0868, "COBURG RD & OAKWAY", 1, 0.95),
            )
            record_dataset_stats(
                conn,
                DatasetIngestionStats(
                    dataset_id="odot_test",
                    source_agency="ODOT",
                    dataset_name="Test Speeds",
                    source_url="https://example.org",
                    source_pub_date="2026-12-01",
                    license="Public Domain",
                    attribution="ODOT",
                    records_downloaded=1,
                    records_accepted=1,
                    records_rejected=0,
                ),
            )
            populate_rtree_indexes(conn)
            conn.commit()
            conn.close()

            validated = validate_advanced_roads_db(str(db_path))
            self.assertEqual(validated["road_segments"], 1)
            self.assertEqual(validated["traffic_signals"], 1)

            # Verify R*Tree spatial query finds the signal inside Eugene bbox
            qconn = sqlite3.connect(str(db_path))
            rows = qconn.execute(
                """
                SELECT s.location_desc FROM traffic_signals s
                JOIN traffic_signals_rtree r ON r.id = s.id
                WHERE r.min_lon <= ? AND r.max_lon >= ? AND r.min_lat <= ? AND r.max_lat >= ?
                """,
                (-123.08, -123.09, 44.06, 44.05),
            ).fetchall()
            qconn.close()
            self.assertEqual(rows, [("COBURG RD & OAKWAY",)])

            # Verify splitting + manifest merge preserves existing other regions
            parts = split_asset_if_needed(db_path, split_threshold_bytes=4096)
            self.assertGreaterEqual(len(parts), 2)
            reassembled = b"".join((tmp_dir / p["filename"]).read_bytes() for p in parts)
            self.assertEqual(reassembled, db_path.read_bytes())

            entry = inspect_pack_for_manifest(db_path, repo_slug="alinematiabkenar-ux/rahyab", split_threshold_bytes=4096)
            existing_path = tmp_dir / "existing.json"
            existing_path.write_text(
                json.dumps({"manifest_version": 1, "packs": [{"id": "wa_advanced_roads", "region_id": "wa"}]}),
                encoding="utf-8",
            )
            merged = merge_manifest(existing_path, [entry])
            ids = [p["id"] for p in merged["packs"]]
            self.assertEqual(ids, ["or_advanced_roads", "wa_advanced_roads"])

    def test_regions_catalog(self) -> None:
        self.assertEqual(get_region_spec("or").state_abbr, "OR")
        self.assertEqual(get_region_spec("wa").state_abbr, "WA")
        self.assertEqual(get_region_spec("ca-north").state_abbr, "CA")
        self.assertEqual(get_region_spec("ca-south").state_abbr, "CA")
        with self.assertRaises(ValueError):
            get_region_spec("tx")


if __name__ == "__main__":
    unittest.main()

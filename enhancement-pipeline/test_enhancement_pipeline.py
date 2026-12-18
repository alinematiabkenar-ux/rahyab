#!/usr/bin/env python3
"""Unit tests for the RahYab enhancement data pipeline."""
from __future__ import annotations

import json
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

PIPELINE_DIR = Path(__file__).resolve().parent
if str(PIPELINE_DIR) not in sys.path:
    sys.path.insert(0, str(PIPELINE_DIR))

import build_advanced_roads
from geo_utils import (
    bearing_degrees,
    decode_polyline6,
    encode_polyline6,
    haversine_meters,
    is_valid_wgs84_point,
    polyline_bbox_and_bearing,
)
from manifest_enhancements import inspect_pack_for_manifest, merge_manifest, split_asset_if_needed
from regions import ALL_REGION_IDS, expand_region_list, get_region_spec
from schema import (
    DatasetIngestionStats,
    init_advanced_roads_schema,
    populate_rtree_indexes,
    record_dataset_stats,
    validate_advanced_roads_db,
)
from sources_oregon import _effective_bearing, _normalize_oneway
from sources_overture import (
    OVERTURE_DATASET_ID,
    _build_overture_query,
    build_overture_s3_glob,
    extract_overture_oneway,
    extract_overture_route_ref,
    extract_overture_speed_mph,
    extract_overture_surface,
    extract_overture_z_levels,
    geometry_to_geojson_expr,
    has_overture_road_flag,
    parse_latest_release_from_catalog,
    validate_release_id,
)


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

    def test_regions_catalog_and_all_expansion(self) -> None:
        self.assertEqual(get_region_spec("or").state_abbr, "OR")
        self.assertEqual(get_region_spec("wa").state_abbr, "WA")
        self.assertEqual(get_region_spec("ca-north").state_abbr, "CA")
        self.assertEqual(get_region_spec("ca-south").state_abbr, "CA")
        with self.assertRaises(ValueError):
            get_region_spec("tx")

        self.assertEqual(expand_region_list("all"), list(ALL_REGION_IDS))
        self.assertEqual(expand_region_list(" ALL "), ["or", "wa", "ca-north", "ca-south"])
        self.assertEqual(expand_region_list("or, wa, or, ca-north"), ["or", "wa", "ca-north"])
        self.assertEqual(expand_region_list("ca-south,all"), ["ca-south", "or", "wa", "ca-north"])
        with self.assertRaises(ValueError):
            expand_region_list("")
        with self.assertRaises(ValueError):
            expand_region_list("or,tx")

    def test_overture_release_discovery_and_s3_path(self) -> None:
        catalog = {
            "latest": "2026-12-16.0",
            "links": [
                {
                    "rel": "child",
                    "href": "https://stac.overturemaps.org/2026-12-16.0/catalog.json",
                    "title": "2026-12-16.0 Overture Release",
                    "latest": True,
                }
            ],
        }
        release = parse_latest_release_from_catalog(catalog)
        self.assertEqual(release, "2026-12-16.0")
        self.assertEqual(
            build_overture_s3_glob(release),
            "s3://overturemaps-us-west-2/release/2026-12-16.0/theme=transportation/type=segment/*.parquet",
        )
        # Reject descriptive titles, empty strings, and missing latest field
        for bad in ("", "2026-12-16.0 Overture Release", "latest", "../2026-12-16.0", "2026/12/16"):
            with self.assertRaises(ValueError):
                validate_release_id(bad)
        with self.assertRaises(ValueError):
            parse_latest_release_from_catalog({"links": catalog["links"]})

    def test_overture_schema_geometry_conversion_and_query_builder(self) -> None:
        self.assertEqual(geometry_to_geojson_expr("GEOMETRY('OGC:CRS84')"), "ST_AsGeoJSON(geometry)")
        self.assertEqual(geometry_to_geojson_expr("GEOMETRY"), "ST_AsGeoJSON(geometry)")
        self.assertEqual(geometry_to_geojson_expr("BLOB"), "ST_AsGeoJSON(ST_GeomFromWKB(geometry))")
        with self.assertRaises(RuntimeError):
            geometry_to_geojson_expr("VARCHAR")

        glob = "s3://overturemaps-us-west-2/release/2026-12-16.0/theme=transportation/type=segment/*.parquet"
        sql, cols = _build_overture_query(
            glob,
            {
                "id": "VARCHAR",
                "subtype": "VARCHAR",
                "class": "VARCHAR",
                "geometry": "GEOMETRY('OGC:CRS84')",
                "bbox": "STRUCT(xmin DOUBLE, ymin DOUBLE, xmax DOUBLE, ymax DOUBLE)",
                "names": 'STRUCT("primary" VARCHAR)',
            },
        )
        self.assertIn(f"read_parquet('{glob}', hive_partitioning=1)", sql)
        self.assertIn("ST_AsGeoJSON(geometry) AS geojson", sql)
        self.assertIn('names."primary" AS primary_name', sql)
        self.assertIn("speed_limits", cols)

        with self.assertRaises(RuntimeError):
            _build_overture_query(glob, {"id": "VARCHAR", "class": "VARCHAR"})

    def test_overture_attribute_parsers_are_conservative(self) -> None:
        self.assertTrue(has_overture_road_flag([{"values": ["is_link"], "between": None}], "is_link"))
        self.assertFalse(has_overture_road_flag([{"values": ["is_bridge"], "between": None}], "is_link"))
        self.assertFalse(has_overture_road_flag([{"values": ["blink"], "between": None}], "is_link"))

        # Unconditional mph & km/h
        self.assertEqual(
            extract_overture_speed_mph([{"max_speed": {"value": 30, "unit": "mph"}, "when": None, "between": None}]),
            30,
        )
        self.assertEqual(
            extract_overture_speed_mph([{"max_speed": {"value": 80, "unit": "km/h"}, "when": None, "between": None}]),
            50,
        )
        # Conflicting sub-ranges must NOT be collapsed into a single speed
        self.assertIsNone(
            extract_overture_speed_mph(
                [
                    {"max_speed": {"value": 55, "unit": "mph"}, "between": [0.0, 0.2]},
                    {"max_speed": {"value": 45, "unit": "mph"}, "between": [0.2, 1.0]},
                ]
            )
        )
        # Variable or conditional truck-only speed must return None
        self.assertIsNone(
            extract_overture_speed_mph([{"max_speed": {"value": 60, "unit": "mph"}, "is_max_speed_variable": True}])
        )
        self.assertIsNone(
            extract_overture_speed_mph(
                [{"max_speed": {"value": 55, "unit": "mph"}, "when": {"vehicle": [{"dimension": "weight"}]}}]
            )
        )

        # One-way derived strictly from unconditional denied heading
        self.assertEqual(
            extract_overture_oneway([{"access_type": "denied", "when": {"heading": "backward"}, "between": None}]),
            ("FT", "FT"),
        )
        self.assertEqual(
            extract_overture_oneway([{"access_type": "denied", "when": {"heading": "forward"}, "between": None}]),
            ("TF", "TF"),
        )
        self.assertEqual(
            extract_overture_oneway([{"access_type": "denied", "when": {"heading": "backward", "mode": ["bicycle"]}}]),
            (None, None),
        )

        # Route ref prefers Interstate over State
        self.assertEqual(
            extract_overture_route_ref(
                [
                    {"network": "US:OR", "ref": "126", "between": None},
                    {"network": "US:I", "ref": "105", "between": None},
                ]
            ),
            "I-105",
        )
        self.assertEqual(extract_overture_surface([{"value": "paved", "between": None}]), "paved")
        self.assertEqual(extract_overture_z_levels([{"value": 1, "between": [0.15, 1.0]}]), (None, 1))
        self.assertEqual(extract_overture_z_levels([{"value": 2, "between": None}]), (2, 2))

    def test_savepoint_rolls_back_failed_overture_preserving_official_sources(self) -> None:
        pts = [(44.0520, -123.0868), (44.0540, -123.0868)]
        norm = polyline_bbox_and_bearing(pts)
        assert norm is not None
        _, (min_lat, min_lon, max_lat, max_lon), brg = norm
        poly = encode_polyline6(pts)

        def fake_ingest_oregon(conn: sqlite3.Connection, spec, cache_dir=None, include_odot_fc=True, include_odot_transgis=True):
            conn.execute(
                """
                INSERT INTO road_segments(
                    dataset_id, source_record_id, source_pub_date, road_name, road_identifier,
                    speed_limit_mph, polyline, min_lat, min_lon, max_lat, max_lon, bearing_deg, confidence
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                ("odot_posted_speed_limits", "odot-1", "2026-12-01", "WILLAMETTE ST", "WILLAMETTE ST", 35, poly, min_lat, min_lon, max_lat, max_lon, brg, 0.94),
            )
            st = DatasetIngestionStats(
                dataset_id="odot_posted_speed_limits",
                source_agency="ODOT",
                dataset_name="ODOT Speeds",
                source_url="https://example.org",
                source_pub_date="2026-12-01",
                license="Public Domain",
                attribution="ODOT",
                records_downloaded=1,
                records_accepted=1,
                records_rejected=0,
            )
            record_dataset_stats(conn, st)
            return [st]

        def failing_overture(conn: sqlite3.Connection, spec):
            # Insert a partial row before crashing to verify savepoint rollback removes it completely
            conn.execute(
                """
                INSERT INTO road_segments(
                    dataset_id, source_record_id, source_pub_date, road_name, road_identifier,
                    speed_limit_mph, polyline, min_lat, min_lon, max_lat, max_lon, bearing_deg, confidence
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (OVERTURE_DATASET_ID, "ov-partial-1", "2026-12-16.0", "PARTIAL ST", "PARTIAL ST", 25, poly, min_lat, min_lon, max_lat, max_lon, brg, 0.78),
            )
            raise RuntimeError("Simulated S3 timeout")

        with tempfile.TemporaryDirectory() as tmp:
            out_db = Path(tmp) / "or_advanced_roads.db"
            cov_json = Path(tmp) / "or_coverage.json"
            with (
                mock.patch.object(build_advanced_roads, "ingest_oregon", side_effect=fake_ingest_oregon),
                mock.patch.object(build_advanced_roads, "ingest_overture_transportation", side_effect=failing_overture),
            ):
                summary = build_advanced_roads.build_region_pack(
                    region_id="or",
                    out_path=out_db,
                    build_version="test-v1",
                    coverage_out=cov_json,
                    skip_overture=False,
                    skip_osm_lanes=True,
                    skip_hpms=True,
                )

            self.assertEqual(summary["overture_status"], "unavailable")
            self.assertIn("Simulated S3 timeout", summary["overture_error"])
            self.assertEqual(summary["road_segments"], 1)
            self.assertTrue(out_db.exists())
            self.assertTrue(cov_json.exists())

            qconn = sqlite3.connect(str(out_db))
            ds_ids = [r[0] for r in qconn.execute("SELECT dataset_id FROM road_segments").fetchall()]
            ov_reasons = qconn.execute(
                "SELECT rejection_reasons_json FROM datasets WHERE dataset_id = ?",
                (OVERTURE_DATASET_ID,),
            ).fetchone()
            meta = dict(qconn.execute("SELECT key, value FROM meta").fetchall())
            qconn.close()

            self.assertEqual(ds_ids, ["odot_posted_speed_limits"])
            self.assertIsNotNone(ov_reasons)
            self.assertIn("overture_failed_skipped", ov_reasons[0])
            self.assertEqual(meta["overture_status"], "unavailable")

            # Also verify explicit skip_overture=True marks status='skipped'
            out_db_skip = Path(tmp) / "or_skip.db"
            with mock.patch.object(build_advanced_roads, "ingest_oregon", side_effect=fake_ingest_oregon):
                summary_skip = build_advanced_roads.build_region_pack(
                    region_id="or",
                    out_path=out_db_skip,
                    build_version="test-v1",
                    skip_overture=True,
                    skip_osm_lanes=True,
                    skip_hpms=True,
                )
            self.assertEqual(summary_skip["overture_status"], "skipped")
            self.assertIsNone(summary_skip["overture_error"])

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


    def test_odot_transgis_helpers_and_osm_exit_validation(self) -> None:
        from sources_oregon import _is_lrm_divided_or_oneway, _normalize_pub_date
        from sources_osm_lanes import (
            _OsmBatchWriter,
            _resolve_directional_segment_lanes,
            has_usable_turn_lane_tokens,
            normalize_signed_exit_ref,
        )

        # Date normalization
        self.assertEqual(_normalize_pub_date("06/17/2026"), "2026-06-17")
        self.assertEqual(_normalize_pub_date("2025"), "2025")

        # Divided vs two-way undivided classification
        rdwy2 = {("069", "00"): [(4.37, 11.34)]}
        self.assertTrue(_is_lrm_divided_or_oneway("2", "00", 5.0, 6.0, rdwy2, ("069", "00")))
        self.assertTrue(_is_lrm_divided_or_oneway("1", "00", 5.0, 6.0, rdwy2, ("069", "00")))
        self.assertTrue(_is_lrm_divided_or_oneway("1", "WR", 195.0, 195.7, {}, ("001", "WR")))
        self.assertFalse(_is_lrm_divided_or_oneway("1", "00", 1.0, 2.0, rdwy2, ("069", "00")))

        # Signed exit ref validator rejects route numbers / mileposts / junk, preserves alphanumeric suffixes
        self.assertEqual(normalize_signed_exit_ref("195"), ("195", False, None))
        self.assertEqual(normalize_signed_exit_ref("195a"), ("195A", True, None))
        self.assertEqual(normalize_signed_exit_ref("12-B"), ("12B", True, None))
        self.assertEqual(normalize_signed_exit_ref("195A;195B"), ("195A;195B", True, None))
        for bad_ref in ("I-5", "US 97", "OR-99", "MP 195", "Exit 195", "North", ""):
            norm, _, rej = normalize_signed_exit_ref(bad_ref)
            self.assertIsNone(norm, f"Expected rejection for {bad_ref}")
            self.assertIsNotNone(rej)

        # Turn lane tokens check
        self.assertTrue(has_usable_turn_lane_tokens("left|through|through;right"))
        self.assertTrue(has_usable_turn_lane_tokens("left||right"))
        self.assertFalse(has_usable_turn_lane_tokens("||"))
        self.assertFalse(has_usable_turn_lane_tokens("none|none"))
        self.assertFalse(has_usable_turn_lane_tokens("invalid_token"))

        # Never divide two-way lanes by 2!
        thr, turns, scope = _resolve_directional_segment_lanes("primary", "BOTH", 4, None, None, "left|through|through|right", None, None)
        self.assertIsNone(thr)
        self.assertIsNone(turns)
        self.assertEqual(scope, "total_two_way")

        # Reversed oneway=-1 pulls backward lanes and backward turn:lanes
        thr_r, turns_r, scope_r = _resolve_directional_segment_lanes("motorway", "-1", 3, 2, 3, None, "left|through", "through|through|slight_right")
        self.assertEqual(thr_r, 3)
        self.assertEqual(turns_r, "through|through|slight_right")
        self.assertEqual(scope_r, "oneway_osm")

        # End-to-end _OsmBatchWriter writes R*Tree-indexed tables and detailed coverage report
        with tempfile.TemporaryDirectory() as tmp:
            db_path = Path(tmp) / "or_osm_test.db"
            conn = sqlite3.connect(str(db_path))
            init_advanced_roads_schema(conn)
            conn.executemany(
                "INSERT INTO meta(key, value) VALUES (?, ?)",
                [("schema_version", "1"), ("pack_format", "rahyab_advanced_roads_v1"), ("region_id", "or")],
            )
            w = _OsmBatchWriter(conn, get_region_spec("or"), "2026-12-18")
            w.add_exit_node(101, 44.085, -123.045, {"highway": "motorway_junction", "ref": "195A", "destination": "Beltline West"})
            w.add_exit_node(102, 44.086, -123.045, {"highway": "motorway_junction", "ref": "I-5"})  # rejected
            w.add_way(
                201,
                [(44.080, -123.045), (44.085, -123.045)],
                {
                    "highway": "motorway",
                    "ref": "I 5",
                    "oneway": "-1",
                    "lanes": "3",
                    "lanes:both_ways": "1",
                    "turn:lanes:backward": "through|through|slight_right",
                    "hov:lanes:backward": "designated||",
                    "junction:ref": "195B",
                },
            )
            w.flush()
            record_dataset_stats(conn, w.way_stats)
            record_dataset_stats(conn, w.exit_stats)
            populate_rtree_indexes(conn)
            conn.commit()
            conn.close()

            res = validate_advanced_roads_db(str(db_path))
            cov = res["coverage"]
            self.assertEqual(cov["verified_through_lane_segments"], 1)
            self.assertEqual(cov["usable_turn_lane_segments"], 1)
            self.assertEqual(cov["osm_lane_ways_reversed_oneway"], 1)
            self.assertEqual(cov["osm_lane_ways_with_restricted_lanes"], 1)
            self.assertEqual(cov["osm_lane_ways_with_both_ways"], 1)
            self.assertEqual(cov["verified_signed_exit_numbers"], 1)
            self.assertEqual(cov["alphanumeric_exit_numbers"], 1)
            self.assertGreaterEqual(cov["rejected_ambiguous_matches"], 1)


if __name__ == "__main__":
    unittest.main()

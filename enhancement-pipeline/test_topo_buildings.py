#!/usr/bin/env python3
"""Unit and real-candidate validation tests for TASK 06 Topography & Building Detail pilot pipelines."""
from __future__ import annotations

import sqlite3
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from build_buildings_overture_or import build_overture_buildings_sql, classify_overture_height
from topo_buildings_schema import (
    bbox_iou,
    estimate_height_from_floors,
    feet_to_meters,
    meters_to_feet,
    simplify_polyline,
    validate_buildings_db,
    validate_topo_db,
)


class TopoBuildingsUnitTests(unittest.TestCase):
    def test_unit_conversions_exact(self) -> None:
        self.assertEqual(feet_to_meters(1000.0), 304.8)
        self.assertEqual(meters_to_feet(304.8), 1000.0)
        self.assertEqual(feet_to_meters(500.0), 152.4)

    def test_simplify_polyline_preserves_endpoints_and_reduces_collinear(self) -> None:
        line = [(44.0, -123.1), (44.0001, -123.1), (44.0002, -123.1), (44.0003, -123.1)]
        simp = simplify_polyline(line, tol_deg=0.00005)
        self.assertEqual(simp[0], line[0])
        self.assertEqual(simp[-1], line[-1])
        self.assertEqual(len(simp), 2)

    def test_height_estimation_never_fakes_missing_or_implausible(self) -> None:
        self.assertEqual(estimate_height_from_floors(None), (None, "missing"))
        self.assertEqual(estimate_height_from_floors(0), (None, "missing"))
        self.assertEqual(estimate_height_from_floors(-3), (None, "missing"))
        self.assertEqual(estimate_height_from_floors(200), (None, "missing"))
        h, src = estimate_height_from_floors(4, is_non_residential=True)
        self.assertEqual(h, 14.0)
        self.assertEqual(src, "estimated_from_floors")

    def test_overture_height_classification_and_sql(self) -> None:
        self.assertEqual(classify_overture_height(24.5, 2.0, 6, is_part=False), (24.5, 2.0, "measured_meters", 0))
        self.assertEqual(classify_overture_height(18.0, 6.0, None, is_part=True), (18.0, 6.0, "measured_part_meters", 0))
        self.assertEqual(classify_overture_height(None, None, 3, is_part=False), (9.6, 0.0, "estimated_from_floors", 1))
        self.assertEqual(classify_overture_height(None, None, None, is_part=False), (None, 0.0, "missing", 0))
        # Reject implausible min_height >= height
        self.assertEqual(classify_overture_height(5.0, 10.0, None, is_part=False), (None, 0.0, "missing", 0))

        sql = build_overture_buildings_sql("2026-12-16.0", "building_part", (-123.1, 44.04, -123.06, 44.06))
        self.assertIn("s3://overturemaps-us-west-2/release/2026-12-16.0/theme=buildings/type=building_part/*.parquet", sql)
        self.assertIn("building_id", sql)

    def test_bbox_iou_dedup(self) -> None:
        a = (44.0, -123.1, 44.001, -123.099)
        self.assertAlmostEqual(bbox_iou(a, a), 1.0)
        disjoint = (45.0, -122.0, 45.001, -121.999)
        self.assertEqual(bbox_iou(a, disjoint), 0.0)

    def test_real_eugene_topo_candidate_db(self) -> None:
        db = HERE / "dist" / "topo_candidates" / "or_topo_eugene_pilot.db"
        if not db.is_file():
            self.skipTest("Topo pilot candidate DB not built yet")
        summary = validate_topo_db(db)
        self.assertTrue(summary["is_sample"])
        self.assertGreater(summary["index_contour_count"], 50)
        self.assertGreater(summary["intermediate_contour_count"], 200)
        self.assertGreaterEqual(summary["validation_sample_count"], 1)

        conn = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
        try:
            meta = dict(conn.execute("SELECT key, value FROM meta").fetchall())
            self.assertEqual(meta.get("true_3d_terrain_mesh"), "false")
            self.assertEqual(meta.get("vertical_datum"), "NAVD88")
        finally:
            conn.close()

    def test_real_eugene_buildings_candidate_db(self) -> None:
        db = HERE / "dist" / "buildings_candidates" / "or_buildings_eugene_pilot.db"
        if not db.is_file():
            self.skipTest("Buildings pilot candidate DB not built yet")
        summary = validate_buildings_db(db)
        self.assertTrue(summary["is_sample"])
        self.assertGreater(summary["building_count"], 1000)
        self.assertGreater(summary["named_count"], 100)
        self.assertIn("estimated_from_floors", summary["by_height_source"])
        self.assertIn("missing", summary["by_height_source"])


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""Unit and real-candidate validation tests for Oregon Outdoor & Forest pilot pipeline (TASK 05)."""
from __future__ import annotations

import json
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
if str(HERE) not in sys.path:
    sys.path.insert(0, str(HERE))

from build_outdoor_pilot_or import (
    SAMPLE_ZONES,
    _clean_plain_text,
    classify_blm_gtlf,
    classify_recreation_site,
    classify_usfs_mvum_road,
    classify_usfs_mvum_trail,
    classify_usfs_nfs_trail,
)
from outdoor_schema import (
    OUTDOOR_SCHEMA_NAME,
    VALID_ACCESS_STATUSES,
    init_outdoor_db,
    insert_meta,
    validate_outdoor_db,
)


class OutdoorClassifierTests(unittest.TestCase):
    def test_usfs_mvum_yearlong_vs_seasonal(self) -> None:
        yearlong = {
            "passengervehicle": "Open",
            "passengervehicle_datesopen": "01/01-12/31",
            "highclearancevehicle": "Open",
            "highclearancevehicle_datesopen": "01/01-12/31",
            "mvum_symbol_name": "Roads open to all Vehicles, Yearlong",
        }
        st, motor, vc, _, amb = classify_usfs_mvum_road(yearlong)
        self.assertEqual(st, "motor_designated_yearlong")
        self.assertEqual(motor, 1)
        self.assertEqual(amb, 0)
        self.assertEqual(vc["passenger_vehicle"], "open")

        seasonal = {
            "passengervehicle": "Open",
            "passengervehicle_datesopen": "05/01-11/30",
            "mvum_symbol_name": "Roads open to all Vehicles, Seasonal",
        }
        st2, motor2, _, rule2, amb2 = classify_usfs_mvum_road(seasonal)
        self.assertEqual(st2, "motor_designated_seasonal")
        self.assertEqual(motor2, 1)
        self.assertIn("05/01-11/30", rule2)
        self.assertEqual(amb2, 0)

    def test_usfs_mvum_missing_attributes_stay_unknown(self) -> None:
        st, motor, vc, _, amb = classify_usfs_mvum_road({})
        self.assertEqual(st, "unknown_access")
        self.assertIsNone(motor)
        self.assertEqual(vc, {})
        self.assertEqual(amb, 1)

    def test_usfs_mvum_trail_ebike_vs_motorcycle(self) -> None:
        moto = {"motorcycle": "Open", "motorcycle_datesopen": "01/01-12/31"}
        self.assertEqual(classify_usfs_mvum_trail(moto)[0], "motor_designated_yearlong")

        ebike = {"e_bike_class1": "Open"}
        self.assertEqual(classify_usfs_mvum_trail(ebike)[0], "limited_motorized")

        empty = {}
        st, motor, _, _, amb = classify_usfs_mvum_trail(empty)
        self.assertEqual(st, "unknown_access")
        self.assertIsNone(motor)
        self.assertEqual(amb, 1)

    def test_usfs_nfs_trail_motorized_seasonal_and_non_motorized(self) -> None:
        seasonal_atv = {
            "terra_motorized": "Yes",
            "atv_managed": "04/01-10/31",
            "motorcycle_managed": "04/01-10/31",
        }
        st, motor, _, rule, amb = classify_usfs_nfs_trail(seasonal_atv)
        self.assertEqual(st, "motor_designated_seasonal")
        self.assertEqual(motor, 1)
        self.assertIn("04/01-10/31", rule)
        self.assertEqual(amb, 0)

        hiker_only = {"terra_motorized": "No", "hiker_pedestrian_managed": "Yes"}
        st2, motor2, _, _, amb2 = classify_usfs_nfs_trail(hiker_only)
        self.assertEqual(st2, "non_motorized")
        self.assertEqual(motor2, 0)
        self.assertEqual(amb2, 0)

    def test_blm_gtlf_no_season_restriction_is_not_seasonal(self) -> None:
        l0_open = {"PLAN_OHV_ROUTE_DSGNTN": "Open", "PLAN_SEASON_RSTRCT_CODE": "No"}
        self.assertEqual(classify_blm_gtlf(l0_open, 0)[0], "motor_designated_yearlong")

        l1_season = {
            "PLAN_OHV_ROUTE_DSGNTN": "Limited",
            "OHV_ROUTE_DSGNTN_LIM": "Limited by Season",
            "PLAN_SEASON_RSTRCT_CODE": "No",
        }
        self.assertEqual(classify_blm_gtlf(l1_season, 1)[0], "motor_designated_seasonal")

        l3_vehicle = {
            "PLAN_OHV_ROUTE_DSGNTN": "Limited",
            "OHV_ROUTE_DSGNTN_LIM": "Limited by Type of Vehicle",
            "PLAN_SEASON_RSTRCT_CODE": "No",
        }
        self.assertEqual(classify_blm_gtlf(l3_vehicle, 3)[0], "limited_motorized")

        l4_non_motor = {"PLAN_OHV_ROUTE_DSGNTN": "Closed"}
        self.assertEqual(classify_blm_gtlf(l4_non_motor, 4)[0], "non_motorized")

        l5_non_mech = {"PLAN_OHV_ROUTE_DSGNTN": "Closed"}
        self.assertEqual(classify_blm_gtlf(l5_non_mech, 5)[0], "non_mechanized")

        # L7 managed-for-public without OHV designation must NOT be inferred as open!
        l7_unassessed = {"PLAN_OHV_ROUTE_DSGNTN": ""}
        st, motor, _, _, amb = classify_blm_gtlf(l7_unassessed, 7)
        self.assertEqual(st, "unknown_access")
        self.assertIsNone(motor)
        self.assertEqual(amb, 1)

    def test_rec_site_strips_html_and_never_infers_motor_access(self) -> None:
        rec = {
            "openstatus": "Open",
            "open_season_start": "April",
            "open_season_end": "September",
            "restrictions": '<ul><li><a href="https://example.org">Dogs on leash</a>&nbsp;only</li></ul>',
        }
        st, motor, _, rule, amb = classify_recreation_site(rec)
        self.assertEqual(st, "unknown_access")
        self.assertIsNone(motor)
        self.assertEqual(rule, "April - September")
        self.assertEqual(amb, 1)
        self.assertEqual(_clean_plain_text(rec["restrictions"]), "Dogs on leash only")

        closed = {"openstatus": "Closed for hazard tree removal"}
        self.assertEqual(classify_recreation_site(closed)[0], "temporary_closure_notice")


class OutdoorSchemaAndCandidateTests(unittest.TestCase):
    def test_validator_rejects_non_sample_or_bad_rtree(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            db = Path(tmp) / "bad.db"
            conn = init_outdoor_db(db)
            conn.execute(
                "INSERT INTO sample_areas(zone_id,label_en,label_fa,min_lon,min_lat,max_lon,max_lat,is_sample) VALUES (?,?,?,?,?,?,?,1)",
                ("z1", "Zone 1", "منطقه ۱", -122.7, 43.65, -122.05, 44.25),
            )
            insert_meta(conn, {
                "schema_name": OUTDOOR_SCHEMA_NAME,
                "schema_version": "1",
                "is_sample": "false",
                "sample_zones_json": json.dumps([{"zone_id": "z1"}]),
            })
            conn.commit()
            conn.close()
            with self.assertRaises(RuntimeError):
                validate_outdoor_db(db)

    def test_real_oregon_pilot_candidate_db_if_present(self) -> None:
        db = HERE / "dist" / "outdoor_candidates" / "or_outdoor_pilot.db"
        if not db.is_file():
            self.skipTest("Pilot candidate DB not built yet")

        summary = validate_outdoor_db(db)
        self.assertTrue(summary["is_sample"])
        self.assertEqual(summary["zone_count"], len(SAMPLE_ZONES))
        self.assertGreater(summary["feature_count"], 1000)
        self.assertEqual(summary["feature_count"], summary["rtree_count"])

        # Verify all 7 statuses exist (or at least yearlong, seasonal, limited, non_motorized, non_mechanized, unknown)
        for req_status in (
            "motor_designated_yearlong",
            "motor_designated_seasonal",
            "limited_motorized",
            "non_motorized",
            "non_mechanized",
            "unknown_access",
        ):
            self.assertIn(req_status, summary["by_status"])
            self.assertGreater(summary["by_status"][req_status], 0)
        self.assertTrue(set(summary["by_status"].keys()).issubset(VALID_ACCESS_STATUSES))

        conn = sqlite3.connect(f"file:{db}?mode=ro", uri=True)
        try:
            # Admin boundaries MUST never grant motor access
            admin_rows = conn.execute(
                "SELECT access_status, is_motor_designated FROM outdoor_features WHERE feature_kind='admin_boundary'"
            ).fetchall()
            self.assertGreater(len(admin_rows), 0)
            for st, motor in admin_rows:
                self.assertEqual(st, "unknown_access")
                self.assertIsNone(motor)

            # Excluded sources must be documented in sources table
            excluded = {
                r[0] for r in conn.execute("SELECT source_id FROM sources WHERE status='excluded'").fetchall()
            }
            self.assertIn("blm_sma_cached_excluded", excluded)
            self.assertIn("usgs_tnm_transportation_excluded", excluded)
            self.assertIn("blm_or_regional_excluded", excluded)

            # No raw HTML tags in restrictions_text
            html_hits = conn.execute(
                "SELECT COUNT(*) FROM outdoor_features WHERE restrictions_text LIKE '%<%' AND restrictions_text LIKE '%>%'"
            ).fetchone()[0]
            self.assertEqual(html_hits, 0)
        finally:
            conn.close()


if __name__ == "__main__":
    unittest.main()

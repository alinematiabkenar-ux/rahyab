#!/usr/bin/env python3
"""TASK 03 regression tests for FHWA HPMS ingestion, pagination, revision pinning, caching, and exact bbox clipping."""
from __future__ import annotations

import json
import sqlite3
import tempfile
import unittest
import urllib.error
import urllib.parse
from pathlib import Path
from unittest.mock import patch

import sys

sys.path.insert(0, str(Path(__file__).resolve().parent))

import build_advanced_roads
from geo_utils import polyline_intersects_bbox
from regions import get_region_spec
from schema import init_advanced_roads_schema, validate_advanced_roads_db
from sources_hpms_lanes import (
    HPMS_VIEW_META_URL,
    HpmsFetchError,
    HpmsPaginationError,
    HpmsReconciliationError,
    HpmsRevisionDriftError,
    ingest_hpms_lanes_with_report,
)


def _make_row(
    shapeid: int,
    route_id: str = "00100I00",
    lat1: float = 44.05,
    lon1: float = -123.09,
    lat2: float = 44.06,
    lon2: float = -123.08,
    facility_type: str = "2",
    through_lanes: str | None = "4",
    dir_through_lanes: str | None = None,
    counter_peak_lanes: str | None = "2",
    speed_limit: str | None = "65",
    turn_lanes_l: str | None = "4",
    year_record: str = "2024",
) -> dict:
    return {
        "shapeid": str(shapeid),
        "route_id": route_id,
        "routename": f"Route {route_id}",
        "f_system": "1",
        "facility_type": facility_type,
        "through_lanes": through_lanes,
        "dir_through_lanes": dir_through_lanes,
        "counter_peak_lanes": counter_peak_lanes,
        "speed_limit": speed_limit,
        "year_record": year_record,
        "turn_lanes_l": turn_lanes_l,
        "line": {"type": "LineString", "coordinates": [[lon1, lat1], [lon2, lat2]]},
    }


def _fake_server(
    rows: list[dict],
    rows_updated: str = "1762967831",
    distinct_override: int | None = None,
    drift_after_calls: int | None = None,
    repeat_page_num: int | None = None,
    fail_codes: list[int] | None = None,
):
    sorted_rows = sorted(rows, key=lambda r: int(r["shapeid"]))
    state = {"meta_calls": 0, "page_calls": 0, "last_page": None, "fails": list(fail_codes or [])}

    def handler(url: str, timeout: float):
        if state["fails"]:
            code = state["fails"].pop(0)
            raise urllib.error.HTTPError(url, code, "transient", hdrs=None, fp=None)
        if url == HPMS_VIEW_META_URL:
            state["meta_calls"] += 1
            ru = rows_updated if (drift_after_calls is None or state["meta_calls"] <= drift_after_calls) else f"{rows_updated}9"
            return {"rowsUpdatedAt": int(ru), "viewLastModified": int(ru)}, {"last-modified": "Wed, 12 Nov 2025 18:19:00 GMT"}
        parsed = urllib.parse.urlparse(url)
        qs = urllib.parse.parse_qs(parsed.query)
        select = (qs.get("$select") or [""])[0]
        where = (qs.get("$where") or [""])[0]
        if "count(*)" in select:
            c = len(sorted_rows)
            d = c if distinct_override is None else distinct_override
            return [{"c": str(c), "d": str(d)}], {"last-modified": "Wed, 12 Nov 2025 18:19:00 GMT"}
        state["page_calls"] += 1
        if repeat_page_num is not None and state["page_calls"] == repeat_page_num and state["last_page"] is not None:
            return state["last_page"], {}
        limit = int((qs.get("$limit") or ["5000"])[0])
        gt_val = None
        if "shapeid > " in where:
            gt_val = int(where.split("shapeid > ")[-1].strip())
        filtered = [r for r in sorted_rows if gt_val is None or int(r["shapeid"]) > gt_val]
        page = filtered[:limit]
        state["last_page"] = page
        return page, {}

    return handler, state


class TestHpmsTask03(unittest.TestCase):
    def test_25001_records_full_pagination_and_stable_ids_independent_of_page_size(self) -> None:
        # 25,005 synthetic records exceeding the old 25,000 cap, all sharing route_id
        rows = [_make_row(100_000 + i, route_id="00100I00") for i in range(25_005)]
        or_spec = get_region_spec("or")

        def run_with_page_size(ps: int) -> tuple[set[str], dict]:
            conn = sqlite3.connect(":memory:")
            init_advanced_roads_schema(conn)
            srv, _ = _fake_server(rows)
            report = ingest_hpms_lanes_with_report(
                conn, or_spec, max_records=None, page_size=ps, http_get_json=srv, sleep_fn=lambda _: None
            )
            ids = {r[0] for r in conn.execute("SELECT source_record_id FROM road_segments").fetchall()}
            conn.close()
            return ids, report.to_metadata_dict()

        ids_1000, meta_1000 = run_with_page_size(1000)
        ids_5000, meta_5000 = run_with_page_size(5000)
        self.assertEqual(len(ids_1000), 25_005)
        self.assertEqual(ids_1000, ids_5000)
        self.assertTrue(meta_1000["reconciled"])
        self.assertFalse(meta_1000["is_partial"])
        self.assertTrue(meta_1000["publish_eligible"])
        self.assertEqual(meta_1000["unique_source_ids"], 25_005)

    def test_repeated_page_detected(self) -> None:
        rows = [_make_row(i) for i in range(1, 21)]
        conn = sqlite3.connect(":memory:")
        init_advanced_roads_schema(conn)
        srv, _ = _fake_server(rows, repeat_page_num=2)
        with self.assertRaises(HpmsPaginationError):
            ingest_hpms_lanes_with_report(
                conn, get_region_spec("or"), page_size=5, http_get_json=srv, sleep_fn=lambda _: None
            )
        conn.close()

    def test_source_revision_drift_detected(self) -> None:
        rows = [_make_row(i) for i in range(1, 11)]
        conn = sqlite3.connect(":memory:")
        init_advanced_roads_schema(conn)
        srv, _ = _fake_server(rows, drift_after_calls=1)
        with self.assertRaises(HpmsRevisionDriftError):
            ingest_hpms_lanes_with_report(
                conn, get_region_spec("or"), page_size=5, http_get_json=srv, sleep_fn=lambda _: None
            )
        conn.close()

    def test_duplicate_source_ids_rejected(self) -> None:
        rows = [_make_row(i) for i in range(1, 6)]
        conn = sqlite3.connect(":memory:")
        init_advanced_roads_schema(conn)
        srv, _ = _fake_server(rows, distinct_override=4)
        with self.assertRaises(HpmsReconciliationError):
            ingest_hpms_lanes_with_report(
                conn, get_region_spec("or"), page_size=5, http_get_json=srv, sleep_fn=lambda _: None
            )
        conn.close()

    def test_transient_retry_recovery_and_exhaustion(self) -> None:
        rows = [_make_row(i) for i in range(1, 4)]
        conn = sqlite3.connect(":memory:")
        init_advanced_roads_schema(conn)
        srv_ok, _ = _fake_server(rows, fail_codes=[503, 429])
        rep = ingest_hpms_lanes_with_report(
            conn, get_region_spec("or"), page_size=5, max_retries=3, http_get_json=srv_ok, sleep_fn=lambda _: None
        )
        self.assertEqual(rep.unique_source_ids, 3)

        srv_fail, _ = _fake_server(rows, fail_codes=[503, 503, 503, 503, 503])
        with self.assertRaises(HpmsFetchError):
            ingest_hpms_lanes_with_report(
                conn, get_region_spec("or"), page_size=5, max_retries=2, http_get_json=srv_fail, sleep_fn=lambda _: None
            )
        conn.close()

    def test_split_boundary_crossing_retained_even_when_midpoint_outside_bbox(self) -> None:
        # CA-north bbox starts at lat=36.8000; segment from 35.0 to 37.0 has midpoint 36.0 (OUTSIDE ca-north!)
        # True segment-bbox intersection MUST retain it for ca-north.
        ca_north = get_region_spec("ca-north")
        self.assertTrue(polyline_intersects_bbox([(35.0, -120.0), (37.0, -120.0)], ca_north.bbox, pad_deg=0.0))
        rows = [_make_row(9001, route_id="I5", lat1=35.0, lon1=-120.0, lat2=37.0, lon2=-120.0)]
        conn = sqlite3.connect(":memory:")
        init_advanced_roads_schema(conn)
        srv, _ = _fake_server(rows)
        rep = ingest_hpms_lanes_with_report(
            conn, ca_north, page_size=5, http_get_json=srv, sleep_fn=lambda _: None
        )
        self.assertEqual(rep.stats.records_accepted, 1)
        self.assertEqual(rep.inserted_parts, 1)
        conn.close()

    def test_missing_direction_keeps_total_and_never_creates_turn_arrows(self) -> None:
        rows = [_make_row(42, facility_type="2", through_lanes="4", dir_through_lanes=None, counter_peak_lanes="2", turn_lanes_l="4")]
        conn = sqlite3.connect(":memory:")
        init_advanced_roads_schema(conn)
        srv, _ = _fake_server(rows)
        ingest_hpms_lanes_with_report(conn, get_region_spec("or"), http_get_json=srv, sleep_fn=lambda _: None)
        through, turn_l, attrs_raw = conn.execute(
            "SELECT through_lanes, turn_lanes, attributes_json FROM road_segments"
        ).fetchone()
        self.assertIsNone(through)  # two-way total must NOT masquerade as directional through_lanes
        self.assertIsNone(turn_l)   # coded HPMS turn_lanes_l=4 must NOT become turn arrows
        attrs = json.loads(attrs_raw)
        self.assertEqual(attrs["total_lanes"], 4)
        self.assertIsNone(attrs["directional_lanes"])
        self.assertEqual(attrs["lane_count_scope"], "total_hpms")
        self.assertEqual(attrs["turn_lanes_l_code"], "4")
        conn.close()

    def test_partial_sample_limit_marked_ineligible_for_publish(self) -> None:
        rows = [_make_row(i) for i in range(1, 21)]
        conn = sqlite3.connect(":memory:")
        init_advanced_roads_schema(conn)
        srv, _ = _fake_server(rows)
        rep = ingest_hpms_lanes_with_report(
            conn, get_region_spec("or"), max_records=5, page_size=5, http_get_json=srv, sleep_fn=lambda _: None
        )
        self.assertTrue(rep.is_partial)
        self.assertFalse(rep.publish_eligible)
        self.assertFalse(rep.reconciled)
        self.assertIn("partial_sample_limit", rep.stats.rejection_reasons or {})
        conn.close()

    def test_corrupt_cache_ignored_and_valid_cache_reused(self) -> None:
        rows = [_make_row(i) for i in range(1, 8)]
        with tempfile.TemporaryDirectory() as td:
            cache_dir = Path(td)
            # First run builds validated cache
            c1 = sqlite3.connect(":memory:")
            init_advanced_roads_schema(c1)
            srv1, st1 = _fake_server(rows)
            rep1 = ingest_hpms_lanes_with_report(
                c1, get_region_spec("or"), cache_dir=cache_dir, page_size=4, http_get_json=srv1, sleep_fn=lambda _: None
            )
            self.assertFalse(rep1.cache_used)
            self.assertEqual(st1["page_calls"], 2)
            c1.close()

            # Second run reuses cache with zero page fetches
            c2 = sqlite3.connect(":memory:")
            init_advanced_roads_schema(c2)
            srv2, st2 = _fake_server(rows)
            rep2 = ingest_hpms_lanes_with_report(
                c2, get_region_spec("or"), cache_dir=cache_dir, page_size=4, http_get_json=srv2, sleep_fn=lambda _: None
            )
            self.assertTrue(rep2.cache_used)
            self.assertEqual(st2["page_calls"], 0)
            self.assertEqual(rep2.unique_source_ids, 7)
            c2.close()

            # Corrupt cached JSONL -> must NOT trust corrupt cache, must re-fetch cleanly
            jsonl_files = list((cache_dir / "hpms").glob("*.jsonl"))
            self.assertEqual(len(jsonl_files), 1)
            jsonl_files[0].write_text("{corrupt", encoding="utf-8")

            c3 = sqlite3.connect(":memory:")
            init_advanced_roads_schema(c3)
            srv3, st3 = _fake_server(rows)
            rep3 = ingest_hpms_lanes_with_report(
                c3, get_region_spec("or"), cache_dir=cache_dir, page_size=4, http_get_json=srv3, sleep_fn=lambda _: None
            )
            self.assertFalse(rep3.cache_used)
            self.assertEqual(st3["page_calls"], 2)
            self.assertEqual(rep3.unique_source_ids, 7)
            c3.close()

    def test_optional_hpms_savepoint_rollback_preserves_primary_sources(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            out_db = Path(td) / "or_candidate.db"

            def fake_oregon(conn, spec, **kwargs):
                conn.execute(
                    """
                    INSERT INTO road_segments(
                        dataset_id, source_record_id, source_pub_date, road_name, polyline,
                        min_lat, min_lon, max_lat, max_lon, confidence
                    ) VALUES ('odot_speed', '1', '2025-01-01', 'I-5', 'abc', 44.0, -123.1, 44.1, -123.0, 0.9)
                    """
                )
                return []

            def failing_hpms(conn, spec, **kwargs):
                conn.execute(
                    """
                    INSERT INTO road_segments(
                        dataset_id, source_record_id, source_pub_date, road_name, polyline,
                        min_lat, min_lon, max_lat, max_lon, confidence
                    ) VALUES ('fhwa_hpms_lanes', 'partial', '2024-01-01', 'BAD', 'abc', 44.0, -123.1, 44.1, -123.0, 0.8)
                    """
                )
                raise HpmsRevisionDriftError("mid-run drift")

            with patch.object(build_advanced_roads, "ingest_oregon", side_effect=fake_oregon), \
                 patch.object(build_advanced_roads, "ingest_hpms_lanes_with_report", side_effect=failing_hpms):
                summary = build_advanced_roads.build_region_pack(
                    region_id="or",
                    out_path=out_db,
                    skip_overture=True,
                    skip_osm_lanes=True,
                    skip_hpms=False,
                )
            self.assertEqual(summary["hpms_status"], "unavailable")
            self.assertEqual(summary["road_segments"], 1)
            validated = validate_advanced_roads_db(str(out_db))
            self.assertEqual(validated["road_segments"], 1)


if __name__ == "__main__":
    unittest.main()

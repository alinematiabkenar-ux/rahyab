#!/usr/bin/env python3
"""Unit tests for P1-P4 OSM lane ways, motorway_junction exit nodes, coverage & schema v3."""

from __future__ import annotations

import io
import json
import sqlite3
import sys
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest import mock

PIPELINE_DIR = Path(__file__).resolve().parent
if str(PIPELINE_DIR) not in sys.path:
    sys.path.insert(0, str(PIPELINE_DIR))

from build_state_pack import write_pack_manifest_entry
from extras_builder import build_extras_db
from extras_osm_lanes import (
    build_osmium_filter_expressions,
    ingest_geojsonseq_stream,
    init_osm_lanes_schema,
    populate_osm_lanes_and_exits,
)


def _rec(obj: dict) -> str:
    return "\x1e" + json.dumps(obj) + "\n"


TINY_GEOJSONSEQ_FIXTURE: list[str] = [
    # 1. Oneway motorway with lanes, turn:lanes, destination:lanes, hov:lanes, change:lanes
    _rec(
        {
            "type": "Feature",
            "id": "w1001",
            "geometry": {
                "type": "LineString",
                "coordinates": [[-123.0468, 44.0600], [-123.0468, 44.0725]],
            },
            "properties": {
                "highway": "motorway",
                "ref": "I 5",
                "name": "Pacific Highway",
                "oneway": "yes",
                "lanes": "4",
                "turn:lanes": "through|through|through|slight_right",
                "destination:lanes": "Portland|Portland|Portland|Eugene;Springfield",
                "hov:lanes": "designated|none|none|none",
                "change:lanes": "not_right|yes|yes|no",
            },
        }
    ),
    # 2. Oneway motorway WITHOUT lanes tag (counts toward P3 denominator, NOT inserted into osm_lane_ways)
    _rec(
        {
            "type": "Feature",
            "id": "w1002",
            "geometry": {
                "type": "LineString",
                "coordinates": [[-123.0468, 44.0725], [-123.0468, 44.0850]],
            },
            "properties": {
                "highway": "motorway",
                "ref": "I 5",
                "oneway": "yes",
            },
        }
    ),
    # 3. Two-way primary road with forward/backward lanes & bus lane
    _rec(
        {
            "type": "Feature",
            "id": "w1003",
            "geometry": {
                "type": "LineString",
                "coordinates": [[-123.0900, 44.0500], [-123.0900, 44.0550]],
            },
            "properties": {
                "highway": "primary",
                "name": "Coburg Road",
                "lanes": "4",
                "lanes:forward": "2",
                "lanes:backward": "2",
                "turn:lanes:forward": "left|through;right",
                "turn:lanes:backward": "through|right",
                "bus:lanes:forward": "none|designated",
            },
        }
    ),
    # 4. Footway with lanes tag -> MUST be ignored (disallowed highway class)
    _rec(
        {
            "type": "Feature",
            "id": "w1004",
            "geometry": {
                "type": "LineString",
                "coordinates": [[-123.0900, 44.0500], [-123.0910, 44.0510]],
            },
            "properties": {
                "highway": "footway",
                "lanes": "2",
            },
        }
    ),
    # 5. Motorway junction node WITH ref + destination
    _rec(
        {
            "type": "Feature",
            "id": "n2001",
            "geometry": {"type": "Point", "coordinates": [-123.0468, 44.0725]},
            "properties": {
                "highway": "motorway_junction",
                "ref": "194B",
                "name": "Beltline East",
                "exit_to": "I-105 West",
                "destination": "Eugene;Springfield",
                "destination:ref": "I 105;OR 126",
            },
        }
    ),
    # 6. Motorway junction node WITHOUT ref (counts toward P3 denominator)
    _rec(
        {
            "type": "Feature",
            "id": "n2002",
            "geometry": {"type": "Point", "coordinates": [-123.0468, 44.0900]},
            "properties": {
                "highway": "motorway_junction",
                "name": "Coburg",
                "destination": "Coburg",
            },
        }
    ),
]


class OsmLanesPipelineTest(unittest.TestCase):
    def test_p1_p2_p3_ingest_geojsonseq_stream_and_coverage(self):
        or_bbox = (-124.57, 41.99, -116.46, 46.29)
        conn = sqlite3.connect(":memory:")
        coverage = ingest_geojsonseq_stream(conn, TINY_GEOJSONSEQ_FIXTURE, bbox=or_bbox)

        # P1: osm_lane_ways contains w1001 and w1003 only (not w1002 untagged, not w1004 footway)
        ways = {
            r[0]: r
            for r in conn.execute(
                """
                SELECT way_id, highway, ref, name, oneway, lanes, lanes_fwd, lanes_bwd,
                       turn_lanes, turn_lanes_fwd, turn_lanes_bwd,
                       destination_lanes, restricted_lanes, change_lanes,
                       first_lat, first_lon, last_lat, last_lon
                FROM osm_lane_ways
                """
            ).fetchall()
        }
        self.assertEqual(set(ways.keys()), {1001, 1003})
        w1 = ways[1001]
        self.assertEqual(w1[1], "motorway")
        self.assertEqual(w1[2], "I 5")
        self.assertEqual(w1[4], "yes")
        self.assertEqual(w1[5], 4)
        self.assertEqual(w1[8], "through|through|through|slight_right")
        self.assertEqual(w1[11], "Portland|Portland|Portland|Eugene;Springfield")
        self.assertEqual(json.loads(w1[12]), {"hov:lanes": "designated|none|none|none"})
        self.assertEqual(w1[13], "not_right|yes|yes|no")
        self.assertAlmostEqual(w1[14], 44.0600, places=4)
        self.assertAlmostEqual(w1[16], 44.0725, places=4)

        w3 = ways[1003]
        self.assertEqual(w3[6], 2)  # lanes_fwd
        self.assertEqual(w3[7], 2)  # lanes_bwd
        self.assertEqual(w3[9], "left|through;right")
        self.assertEqual(w3[10], "through|right")
        self.assertEqual(json.loads(w3[12]), {"bus:lanes:forward": "none|designated"})

        # P2: osm_exit_nodes and lat/lon index
        exits = {
            r[0]: r
            for r in conn.execute(
                "SELECT node_id, lat, lon, ref, name, exit_to, destination, destination_ref FROM osm_exit_nodes"
            ).fetchall()
        }
        self.assertEqual(set(exits.keys()), {2001, 2002})
        self.assertEqual(exits[2001][3], "194B")
        self.assertEqual(exits[2001][6], "Eugene;Springfield")
        self.assertEqual(exits[2001][7], "I 105;OR 126")
        indexes = {
            r[1] for r in conn.execute("PRAGMA index_list(osm_exit_nodes)").fetchall()
        }
        self.assertIn("idx_osm_exit_nodes_lat_lon", indexes)

        # P3: coverage report metrics
        self.assertEqual(coverage["osmLaneWaysCount"], 2)
        self.assertEqual(coverage["osmExitNodesCount"], 2)
        self.assertEqual(coverage["onewayMotorwayTrunkTotal"], 2)
        self.assertEqual(coverage["onewayMotorwayTrunkWithLanes"], 1)
        self.assertEqual(coverage["onewayMotorwayTrunkLanesPct"], 50.0)
        self.assertEqual(coverage["waysWithTurnLanesCount"], 2)
        self.assertEqual(coverage["motorwayJunctionNodesTotal"], 2)
        self.assertEqual(coverage["motorwayJunctionNodesWithRef"], 1)
        self.assertEqual(coverage["motorwayJunctionRefPct"], 50.0)
        self.assertEqual(coverage["waysWithRestrictedLanesCount"], 2)
        conn.close()

    def test_p4_schema_v3_preserves_v2_tables_and_manifest_includes_coverage(self):
        or_bbox = (-124.57, 41.99, -116.46, 46.29)
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp)
            fake_pbf = out_dir / "oregon.osm.pbf"
            fake_pbf.write_bytes(b"fake-pbf")
            (out_dir / "or.pmtiles").write_bytes(b"PMTiles000")
            (out_dir / "or_valhalla.tar").write_bytes(b"V" * 64)
            (out_dir / "or_places.db").write_bytes(b"P" * 64)

            def fake_run(cmd, **kwargs):
                # Write filtered pbf placeholder
                out_idx = cmd.index("-o") + 1
                Path(cmd[out_idx]).write_bytes(b"filtered")
                return mock.Mock(returncode=0, stdout="", stderr="")

            class FakePopen:
                def __init__(self, cmd, **kwargs):
                    self.stdout = io.StringIO("".join(TINY_GEOJSONSEQ_FIXTURE))
                    self.stderr = io.StringIO("")
                    self._rc = 0

                def poll(self):
                    return self._rc

                def wait(self, timeout=None):
                    return self._rc

                def kill(self):
                    self._rc = -9

            buf = io.StringIO()
            with mock.patch("extras_fra_hpms.populate_fra_crossings", return_value=0), \
                 mock.patch("extras_fra_hpms.populate_hpms_speed", return_value=0), \
                 mock.patch("extras_tiger.populate_tiger_ranges", return_value=0), \
                 mock.patch("extras_gnis.populate_gnis_names", return_value=0), \
                 mock.patch("extras_osm_lanes.shutil.which", return_value="/usr/bin/osmium"), \
                 mock.patch("extras_osm_lanes.subprocess.run", side_effect=fake_run), \
                 mock.patch("extras_osm_lanes.subprocess.Popen", side_effect=FakePopen), \
                 redirect_stdout(buf):
                db_path = build_extras_db(
                    "or", "OR", or_bbox, out_dir / "or_extras.db", pbf_path=fake_pbf
                )

            self.assertIsNotNone(db_path)
            self.assertIn("[coverage] osm_lanes:", buf.getvalue())

            conn = sqlite3.connect(str(db_path))
            tables = {
                r[0]
                for r in conn.execute(
                    "SELECT name FROM sqlite_master WHERE type='table'"
                ).fetchall()
            }
            for required in (
                "meta",
                "fra_crossings",
                "hpms_speed",
                "hpms_lanes",
                "tiger_ranges",
                "gnis_names",
                "osm_lane_ways",
                "osm_exit_nodes",
            ):
                self.assertIn(required, tables)
            sv = conn.execute(
                "SELECT value FROM meta WHERE key='schema_version'"
            ).fetchone()[0]
            self.assertEqual(sv, "3")
            conn.close()

            entry = write_pack_manifest_entry(
                pack_code="or",
                output_dir=out_dir,
                base_url="https://example.com/packs",
                version="2026.11.30",
                build_version="2026.11.30",
            )
            self.assertIn("coverage", entry)
            self.assertEqual(entry["coverage"]["onewayMotorwayTrunkLanesPct"], 50.0)
            self.assertEqual(entry["coverage"]["motorwayJunctionRefPct"], 50.0)
            self.assertEqual(entry["coverage"]["waysWithRestrictedLanesCount"], 2)

    def test_osmium_filter_expressions_cover_required_tags(self):
        exprs = set(build_osmium_filter_expressions())
        for req in (
            "w/lanes",
            "w/turn:lanes",
            "w/turn:lanes:forward",
            "w/destination:lanes",
            "w/destination:ref:lanes",
            "w/change:lanes",
            "w/hov:lanes",
            "w/bus:lanes",
            "w/psv:lanes",
            "w/taxi:lanes",
            "w/hgv:lanes",
            "n/highway=motorway_junction",
        ):
            self.assertIn(req, exprs)


if __name__ == "__main__":
    unittest.main()

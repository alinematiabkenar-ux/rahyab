"""Unit tests for RahYab v21 pipeline fixes (P1, P2, P5)."""

from __future__ import annotations

import datetime
import json
import sqlite3
import sys
import unittest
from pathlib import Path

PIPELINE_DIR = Path(__file__).resolve().parent
if str(PIPELINE_DIR) not in sys.path:
    sys.path.insert(0, str(PIPELINE_DIR))

import address_utils as au  # noqa: E402
import build_state_pack as bsp  # noqa: E402


class TestPipelineV21(unittest.TestCase):
    def test_p1_populate_addresses_fts_multiple_batches(self):
        """P1: populate_addresses_fts must index ALL rows across multiple batches (> batch_size)."""
        conn = sqlite3.connect(":memory:")
        cur = conn.cursor()
        cur.executescript(
            """
            CREATE TABLE addresses (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                number TEXT,
                street TEXT,
                unit TEXT,
                city TEXT,
                state TEXT,
                postcode TEXT,
                lat REAL,
                lon REAL,
                source TEXT
            );
            CREATE VIRTUAL TABLE addresses_fts USING fts5(
                number, street, city, postcode,
                content='addresses', content_rowid='id',
                tokenize='unicode61 remove_diacritics 2',
                prefix='1 2 3 4'
            );
            """
        )
        # Insert 137 rows and run with batch_size=25 (> 5 batches)
        rows = [
            (str(1000 + i), f"East {i}th Avenue", "", "Eugene", "OR", "97403", 44.05 + i * 0.0001, -123.08, "overture")
            for i in range(137)
        ]
        cur.executemany(
            "INSERT INTO addresses (number, street, unit, city, state, postcode, lat, lon, source) "
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            rows,
        )
        conn.commit()

        inserted = au.populate_addresses_fts(conn, batch_size=25)
        self.assertEqual(inserted, 137)

        # Verify rows from both the first batch and the very last batch are searchable via FTS5
        first_hit = cur.execute(
            "SELECT a.number FROM addresses_fts JOIN addresses a ON a.id = addresses_fts.rowid "
            "WHERE addresses_fts MATCH 'number:1000 street:e street:0th street:ave'"
        ).fetchall()
        self.assertEqual(len(first_hit), 1)

        last_hit = cur.execute(
            "SELECT a.number FROM addresses_fts JOIN addresses a ON a.id = addresses_fts.rowid "
            "WHERE addresses_fts MATCH 'number:1136 street:e street:136th street:ave'"
        ).fetchall()
        self.assertEqual(len(last_hit), 1)
        conn.close()

    def test_p2_generate_geofabrik_dated_urls(self):
        """P2: dated URL generator handles both .../us/oregon-latest.osm.pbf and .../us/oregon/oregon-latest.osm.pbf."""
        ref_date = datetime.date(2026, 11, 22)
        candidates = [
            "https://download.geofabrik.de/north-america/us/oregon/oregon-latest.osm.pbf",
            "https://download.geofabrik.de/north-america/us/oregon-latest.osm.pbf",
        ]
        urls = bsp.generate_geofabrik_dated_urls(candidates, today=ref_date)

        # Each candidate gets 10 daily dates (Nov 22..Nov 13) + 1st of current month (Nov 01) + 1st of prev month (Oct 01) = 12 dates
        self.assertEqual(len(urls), 24)

        # Folder 1: .../us/oregon/oregon-<YYMMDD>.osm.pbf
        self.assertEqual(urls[0], "https://download.geofabrik.de/north-america/us/oregon/oregon-261122.osm.pbf")
        self.assertEqual(urls[1], "https://download.geofabrik.de/north-america/us/oregon/oregon-261121.osm.pbf")
        self.assertEqual(urls[9], "https://download.geofabrik.de/north-america/us/oregon/oregon-261113.osm.pbf")
        self.assertEqual(urls[10], "https://download.geofabrik.de/north-america/us/oregon/oregon-261101.osm.pbf")
        self.assertEqual(urls[11], "https://download.geofabrik.de/north-america/us/oregon/oregon-261001.osm.pbf")

        # Folder 2: .../us/oregon-<YYMMDD>.osm.pbf
        self.assertEqual(urls[12], "https://download.geofabrik.de/north-america/us/oregon-261122.osm.pbf")
        self.assertEqual(urls[22], "https://download.geofabrik.de/north-america/us/oregon-261101.osm.pbf")
        self.assertEqual(urls[23], "https://download.geofabrik.de/north-america/us/oregon-261001.osm.pbf")

    def test_p5_shared_street_normalization_table(self):
        """P5: Python normalize_street passes every entry in the shared 26-case table."""
        table_path = PIPELINE_DIR / "street_normalization_test_cases.json"
        cases = json.loads(table_path.read_text(encoding="utf-8"))
        self.assertGreaterEqual(len(cases), 20)
        for raw, expected in cases:
            with self.subTest(raw=raw):
                self.assertEqual(au.normalize_street(raw), expected)


class TestLowMemorySearchDbPipeline(unittest.TestCase):
    def _create_final_schema(self, conn: sqlite3.Connection) -> None:
        conn.executescript(
            """
            CREATE TABLE places (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                brand TEXT DEFAULT '',
                category TEXT DEFAULT '',
                category_keywords TEXT DEFAULT '',
                address TEXT DEFAULT '',
                city TEXT DEFAULT '',
                state TEXT DEFAULT '',
                postcode TEXT DEFAULT '',
                lat REAL NOT NULL,
                lon REAL NOT NULL,
                source TEXT DEFAULT 'overture',
                popularity REAL DEFAULT 1.0
            );
            CREATE TABLE addresses (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                number TEXT NOT NULL,
                street TEXT NOT NULL,
                unit TEXT DEFAULT '',
                city TEXT DEFAULT '',
                state TEXT DEFAULT '',
                postcode TEXT DEFAULT '',
                lat REAL NOT NULL,
                lon REAL NOT NULL,
                source TEXT DEFAULT 'overture'
            );
            """
        )

    def test_staged_place_dedup_matches_in_memory_parity(self):
        overture_rows = [
            # Rich Overture vs sparse OSM within 50m -> keep Overture
            ("Starbucks", "Starbucks", "coffee_shop", "coffee", "100 Main St", "Los Angeles", "CA", "90001", 34.05000, -118.25000, "overture", 3.0),
            # Sparse Overture vs rich OSM within 50m -> replace with OSM
            ("Trader Joe's", "Trader Joe's", "supermarket", "grocery", "", "Los Angeles", "CA", "", 34.06000, -118.25000, "overture", 3.0),
            # Same name far away (> 50m) -> keep both
            ("Starbucks", "Starbucks", "coffee_shop", "coffee", "900 Sunset Blvd", "Los Angeles", "CA", "90028", 34.09800, -118.32600, "overture", 3.0),
            # Punctuation-only name (normalizes to empty) -> never deduped
            ("---", "", "shop", "shop", "", "Los Angeles", "CA", "", 34.07000, -118.25000, "overture", 1.0),
            # Unique Overture place
            ("Griffith Observatory", "", "museum", "museum", "2800 E Observatory Rd", "Los Angeles", "CA", "90027", 34.11843, -118.30039, "overture", 2.0),
        ]
        osm_rows = [
            # Within ~15m of first Starbucks, sparser address -> dropped
            ("Starbucks!", "Starbucks", "cafe", "cafe", "", "", "CA", "", 34.05010, -118.25005, "osm", 3.0),
            # Second OSM near first Starbucks, richer address than first Overture -> replaces first Overture
            ("Starbucks", "Starbucks", "cafe", "cafe", "100 South Main Street Suite A", "Los Angeles", "CA", "90001", 34.05008, -118.25002, "osm", 3.0),
            # Within ~10m of Trader Joe's, richer address -> replaces Overture
            ("Trader Joes", "Trader Joe's", "supermarket", "supermarket", "200 Oak Ave", "Los Angeles", "CA", "90002", 34.06005, -118.25003, "osm", 3.0),
            # Empty normalized name at exact same coords -> kept
            ("!!!", "", "shop", "shop", "", "Los Angeles", "CA", "", 34.07000, -118.25000, "osm", 1.0),
            # Unique OSM POI
            ("Venice Skatepark", "", "park", "park", "1800 Ocean Front Walk", "Los Angeles", "CA", "90291", 33.98710, -118.47540, "osm", 1.5),
        ]

        expected_ov, expected_osm, expected_removed = bsp.deduplicate_overture_and_osm_places(
            overture_rows, osm_rows, max_distance_m=bsp.DEDUP_MAX_DISTANCE_M
        )

        stage_conn = sqlite3.connect(":memory:")
        out_conn = sqlite3.connect(":memory:")
        bsp.init_places_staging_schema(stage_conn)
        self._create_final_schema(out_conn)

        stage_cur = stage_conn.cursor()
        bsp.stage_place_rows(stage_cur, overture_rows, src_order=0, batch_size=2)
        bsp.stage_place_rows(stage_cur, osm_rows, src_order=1, batch_size=2)
        stage_conn.commit()

        kept_ov_cnt, kept_osm_cnt, staged_removed = bsp.deduplicate_staged_places_to_sqlite(
            stage_conn, out_conn, max_distance_m=bsp.DEDUP_MAX_DISTANCE_M, batch_size=2
        )
        out_conn.commit()

        self.assertEqual(kept_ov_cnt, len(expected_ov))
        self.assertEqual(kept_osm_cnt, len(expected_osm))
        self.assertEqual(staged_removed, expected_removed)

        actual_rows = out_conn.execute(
            "SELECT name, brand, category, category_keywords, address, city, state, postcode, lat, lon, source, popularity "
            "FROM places"
        ).fetchall()
        self.assertEqual(sorted(actual_rows), sorted(expected_ov + expected_osm))

        stage_conn.close()
        out_conn.close()

    def test_staged_address_dedup_matches_in_memory_parity(self):
        overture_addrs = [
            ("100", "North Main Street", "", "Los Angeles", "CA", "90012", 34.05220, -118.24370, "overture"),
            # Duplicate Overture within ~11m -> dropped
            ("100", "N Main St", "", "Los Angeles", "CA", "90012", 34.05228, -118.24372, "overture"),
            # Same normalized address in San Diego (> 30m away) -> kept
            ("100", "N Main St", "", "San Diego", "CA", "92101", 32.71570, -117.16110, "overture"),
            # Blank house number / street -> skipped
            ("", "Broadway", "", "Los Angeles", "CA", "90012", 34.05000, -118.25000, "overture"),
            ("200", "   ", "", "Los Angeles", "CA", "90012", 34.05000, -118.25000, "overture"),
        ]
        osm_addrs = [
            # Within ~15m of Overture 100 N Main St -> dropped (Overture preferred)
            ("100", "N. Main St.", "", "Los Angeles", "CA", "90012", 34.05225, -118.24365, "osm"),
            # ~100m away on same street -> kept
            ("100", "North Main St", "B", "Los Angeles", "CA", "90012", 34.05320, -118.24370, "osm"),
            # Unique OSM address
            ("456", "Sunset Boulevard", "", "Los Angeles", "CA", "90028", 34.09800, -118.32600, "osm"),
        ]

        expected_kept, expected_removed = au.deduplicate_addresses(
            overture_addrs, osm_addrs, max_distance_m=au.ADDRESS_DEDUP_MAX_DISTANCE_M
        )

        stage_conn = sqlite3.connect(":memory:")
        out_conn = sqlite3.connect(":memory:")
        au.init_address_staging_schema(stage_conn)
        self._create_final_schema(out_conn)

        stage_cur = stage_conn.cursor()
        au.stage_address_rows(stage_cur, overture_addrs, src_order=0, batch_size=2)
        au.stage_address_rows(stage_cur, osm_addrs, src_order=1, batch_size=2)
        stage_conn.commit()

        kept_cnt, removed_cnt = au.deduplicate_staged_addresses_to_sqlite(
            stage_conn, out_conn, max_distance_m=au.ADDRESS_DEDUP_MAX_DISTANCE_M, batch_size=2
        )
        out_conn.commit()

        self.assertEqual(kept_cnt, len(expected_kept))
        self.assertEqual(removed_cnt, expected_removed)

        actual_rows = out_conn.execute(
            "SELECT number, street, unit, city, state, postcode, lat, lon, source FROM addresses"
        ).fetchall()
        self.assertEqual(sorted(actual_rows), sorted(expected_kept))

        stage_conn.close()
        out_conn.close()

    def test_build_places_fts5_db_streams_batches_bounds_osm_idx_and_logs_resources(self):
        import io
        import tempfile
        import types
        from contextlib import redirect_stdout
        from unittest import mock

        ca_south_bbox = (-121.6000, 32.5342, -114.1312, 37.2000)

        # Fake streaming DuckDB cursor that forbids fetchall() on large data queries
        class FakeStreamingCursor:
            def __init__(self, rows, forbid_fetchall=False):
                self._rows = list(rows)
                self._offset = 0
                self._forbid_fetchall = forbid_fetchall

            def fetchall(self):
                if self._forbid_fetchall:
                    raise AssertionError("Large Overture query must stream with fetchmany(), not fetchall()")
                return list(self._rows)

            def fetchone(self):
                return self._rows[0] if self._rows else None

            def fetchmany(self, size=1):
                if self._offset >= len(self._rows):
                    return []
                chunk = self._rows[self._offset : self._offset + size]
                self._offset += len(chunk)
                return chunk

        ov_places = [
            ("In-N-Out Burger", "In-N-Out", "fast_food", "", "7009 Sunset Blvd", "Los Angeles", "CA", "90028", 34.0981, -118.3422, 3.0),
            ("Coffee Bean", "Coffee Bean", "cafe", "", "", "Los Angeles", "CA", "", 34.0500, -118.2500, 2.0),
        ]
        ov_addrs = [
            ("7009", "Sunset Boulevard", "", "90028", "Los Angeles", [{"value": "CA"}], 34.0981, -118.3422),
            ("123", "South Main Street", "", "90012", "Los Angeles", [{"value": "CA"}], 34.0522, -118.2437),
        ]

        duck_statements: list[str] = []

        class FakeDuckConn:
            def execute(self, sql):
                duck_statements.append(sql)
                upper = sql.strip().upper()
                if upper.startswith("DESCRIBE"):
                    if "theme=places" in sql:
                        return FakeStreamingCursor([
                            ("names", "STRUCT(primary VARCHAR)"),
                            ("brand", "STRUCT(names STRUCT(primary VARCHAR))"),
                            ("categories", "STRUCT(primary VARCHAR, alternate VARCHAR[])"),
                            ("addresses", "STRUCT(freeform VARCHAR, locality VARCHAR, region VARCHAR, postcode VARCHAR, country VARCHAR)[]"),
                            ("geometry", "GEOMETRY"),
                            ("bbox", "STRUCT(xmin DOUBLE, xmax DOUBLE, ymin DOUBLE, ymax DOUBLE)"),
                            ("operating_status", "VARCHAR"),
                            ("confidence", "DOUBLE"),
                        ])
                    return FakeStreamingCursor([
                        ("number", "VARCHAR"),
                        ("street", "VARCHAR"),
                        ("unit", "VARCHAR"),
                        ("postcode", "VARCHAR"),
                        ("postal_city", "VARCHAR"),
                        ("address_levels", "STRUCT(value VARCHAR)[]"),
                        ("country", "VARCHAR"),
                        ("geometry", "GEOMETRY"),
                        ("bbox", "STRUCT(xmin DOUBLE, xmax DOUBLE, ymin DOUBLE, ymax DOUBLE)"),
                    ])
                if "COUNT(*)" in upper:
                    return FakeStreamingCursor([(2, 2, 2, 2)])
                if "theme=places" in sql:
                    return FakeStreamingCursor(ov_places, forbid_fetchall=True)
                if "theme=addresses" in sql:
                    return FakeStreamingCursor(ov_addrs, forbid_fetchall=True)
                return FakeStreamingCursor([])

            def close(self):
                pass

        fake_duckdb = types.ModuleType("duckdb")
        fake_duckdb.connect = lambda: FakeDuckConn()

        # Fake osmium module capturing locations/idx arguments and feeding synthetic OSM nodes
        apply_calls: list[dict] = []

        class FakeLoc:
            def __init__(self, lat, lon):
                self.lat = lat
                self.lon = lon

            def valid(self):
                return True

        class FakeNode:
            def __init__(self, nid, lat, lon, tags):
                self.id = nid
                self.location = FakeLoc(lat, lon)
                self.tags = tags

        class FakeSimpleHandler:
            def apply_file(self, filename, locations=False, idx="flex_mem"):
                apply_calls.append({"filename": filename, "locations": locations, "idx": idx})
                if hasattr(self, "node"):
                    # OSM POI that replaces sparser Overture Coffee Bean within 50m
                    self.node(FakeNode(1, 34.05005, -118.25005, {
                        "name": "Coffee Bean",
                        "amenity": "cafe",
                        "addr:housenumber": "500",
                        "addr:street": "Spring St",
                        "addr:city": "Los Angeles",
                        "addr:postcode": "90013",
                    }))
                    # OSM unnamed address duplicating Overture 123 S Main St within 30m -> dropped
                    self.node(FakeNode(2, 34.05222, -118.24371, {
                        "addr:housenumber": "123",
                        "addr:street": "S Main St",
                        "addr:city": "Los Angeles",
                        "addr:postcode": "90012",
                    }))
                    # Unique OSM unnamed address -> kept
                    self.node(FakeNode(3, 34.0610, -118.2900, {
                        "addr:housenumber": "888",
                        "addr:street": "Wilshire Blvd",
                        "addr:city": "Los Angeles",
                        "addr:postcode": "90017",
                    }))
                    # OSM speed camera hazard
                    self.node(FakeNode(4, 34.0700, -118.2600, {
                        "highway": "speed_camera",
                        "maxspeed": "45 mph",
                        "name": "Sunset Cam",
                    }))

        fake_osmium = types.ModuleType("osmium")
        fake_osmium.SimpleHandler = FakeSimpleHandler

        buf = io.StringIO()
        with tempfile.TemporaryDirectory() as tmp:
            out_dir = Path(tmp)
            pbf_path = out_dir / "socal-latest.osm.pbf"
            pbf_path.write_bytes(b"fake-pbf")
            out_db = out_dir / "ca-south_places.db"

            with mock.patch.dict(sys.modules, {"duckdb": fake_duckdb, "osmium": fake_osmium}), \
                 mock.patch.object(bsp, "STAGING_BATCH_SIZE", 1), \
                 mock.patch.object(bsp, "OSM_FLUSH_BATCH_SIZE", 1), \
                 redirect_stdout(buf):
                places_source, total_addresses = bsp.build_places_fts5_db(
                    pack_code="ca-south",
                    state_abbr="CA-S",
                    bbox=ca_south_bbox,
                    pbf_path=pbf_path,
                    overture_release="2026-11-01.0",
                    out_db=out_db,
                )

            self.assertEqual(places_source, "overture+osm")
            self.assertEqual(total_addresses, 3)  # 2 Overture + 1 unique OSM (1 OSM dup removed)

            # Verify DuckDB memory limit and disk temp directory were configured
            self.assertTrue(any("SET memory_limit=" in s for s in duck_statements))
            self.assertTrue(any("SET temp_directory=" in s for s in duck_statements))
            self.assertTrue(any("SET preserve_insertion_order=false" in s for s in duck_statements))

            # Verify pyosmium used a disk-backed sparse_file_array index (not flex_mem)
            self.assertEqual(len(apply_calls), 1)
            self.assertTrue(apply_calls[0]["locations"])
            self.assertTrue(apply_calls[0]["idx"].startswith("sparse_file_array,"))

            # Verify staging working directory was cleaned up
            self.assertFalse((out_dir / ".ca-south_places_work").exists())

            # Verify schema, indexes, views, and FTS5 tables match expected contract
            conn = sqlite3.connect(str(out_db))
            objects = {
                (r[0], r[1])
                for r in conn.execute("SELECT type, name FROM sqlite_master").fetchall()
            }
            for expected_obj in (
                ("table", "places"),
                ("table", "addresses"),
                ("table", "road_hazards"),
                ("table", "places_fts"),
                ("table", "addresses_fts"),
                ("view", "places_fts_src"),
                ("index", "idx_places_lat_lon"),
                ("index", "idx_places_state"),
                ("index", "idx_addresses_lat_lon"),
                ("index", "idx_addresses_street_num"),
                ("index", "idx_hazards_lat_lon"),
                ("index", "idx_hazards_type"),
            ):
                self.assertIn(expected_obj, objects)

            # Coffee Bean was replaced by richer OSM version; In-N-Out preserved from Overture
            places_by_name = {
                r[0]: (r[1], r[2])
                for r in conn.execute("SELECT name, address, source FROM places").fetchall()
            }
            self.assertEqual(places_by_name["In-N-Out Burger"], ("7009 Sunset Blvd", "overture"))
            self.assertEqual(places_by_name["Coffee Bean"], ("500 Spring St", "osm"))

            # FTS5 queries work on both places_fts and addresses_fts
            fts_place_hits = conn.execute(
                "SELECT p.name FROM places_fts JOIN places p ON p.id = places_fts.rowid "
                "WHERE places_fts MATCH '\"coffee\" \"bean\"'"
            ).fetchall()
            self.assertEqual(fts_place_hits, [("Coffee Bean",)])

            fts_addr_hits = conn.execute(
                "SELECT a.number, a.street FROM addresses_fts JOIN addresses a ON a.id = addresses_fts.rowid "
                "WHERE addresses_fts MATCH 'number:888 street:wilshire street:blvd'"
            ).fetchall()
            self.assertEqual(fts_addr_hits, [("888", "Wilshire Blvd")])

            hazards = conn.execute("SELECT type, speed_limit_mph FROM road_hazards").fetchall()
            self.assertEqual(hazards, [("speed_camera", 45)])
            conn.close()

        output = buf.getvalue()
        for stage_marker in (
            "[resources] ca-south:overture_places:before:",
            "[resources] ca-south:overture_places:after:",
            "[resources] ca-south:overture_addresses:before:",
            "[resources] ca-south:overture_addresses:after:",
            "[resources] ca-south:osm_extract:before:",
            "[resources] ca-south:osm_extract:after:",
            "[resources] ca-south:dedup_places:before:",
            "[resources] ca-south:dedup_addresses:after:",
            "[resources] ca-south:fts_places:before:",
            "[resources] ca-south:fts_addresses:after:",
            "[resources] ca-south:vacuum:after:",
        ):
            self.assertIn(stage_marker, output)

    def test_merge_manifests_zero_vs_partial_and_workflow_guard(self):
        import subprocess
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            existing_path = tmp_path / "existing_manifest.json"
            existing_payload = {
                "schemaVersion": 2,
                "buildVersion": "2026.11.20",
                "baseUrl": "https://example.com/releases",
                "states": [
                    {"stateCode": "ca-north", "name": "Northern California"},
                    {"stateCode": "or", "name": "Oregon"},
                    {"stateCode": "wa", "name": "Washington"},
                ],
            }
            existing_path.write_text(json.dumps(existing_payload), encoding="utf-8")

            # 1. Zero manifests -> CLI exits 0 and does NOT write output manifest.json
            out_zero = tmp_path / "out_zero"
            out_zero.mkdir()
            proc_zero = subprocess.run(
                [
                    sys.executable,
                    str(PIPELINE_DIR / "build_state_pack.py"),
                    "--merge-manifests",
                    "--existing-manifest",
                    str(existing_path),
                    "--output-dir",
                    str(out_zero),
                    "--base-url",
                    "https://example.com/releases",
                    "--build-version",
                    "2026.11.29",
                ],
                capture_output=True,
                text=True,
                check=True,
            )
            self.assertIn("Skipping manifest merge", proc_zero.stdout)
            self.assertFalse((out_zero / "manifest.json").exists())

            # 2. Partial/single ca-south manifest -> merges cleanly with existing or, wa, ca-north
            ca_south_manifest = tmp_path / "manifest_ca-south.json"
            ca_south_manifest.write_text(
                json.dumps({"stateCode": "ca-south", "name": "Southern California"}),
                encoding="utf-8",
            )
            out_partial = tmp_path / "out_partial"
            out_partial.mkdir()
            subprocess.run(
                [
                    sys.executable,
                    str(PIPELINE_DIR / "build_state_pack.py"),
                    "--merge-manifests",
                    str(ca_south_manifest),
                    "--existing-manifest",
                    str(existing_path),
                    "--output-dir",
                    str(out_partial),
                    "--base-url",
                    "https://example.com/releases",
                    "--build-version",
                    "2026.11.29",
                ],
                capture_output=True,
                text=True,
                check=True,
            )
            merged = json.loads((out_partial / "manifest.json").read_text(encoding="utf-8"))
            self.assertEqual(
                [s["stateCode"] for s in merged["states"]],
                ["ca-north", "ca-south", "or", "wa"],
            )

        # 3. Verify workflow skips upload cleanly when zero manifests exist
        workflow_text = (PIPELINE_DIR.parent / ".github" / "workflows" / "build-map-packs.yml").read_text(
            encoding="utf-8"
        )
        self.assertIn("if [ ${#FILES[@]} -eq 0 ]; then", workflow_text)
        self.assertIn("if [ ! -f /tmp/final/manifest.json ]; then", workflow_text)
        self.assertIn("if: always() && needs.plan.result == 'success'", workflow_text)


if __name__ == "__main__":
    unittest.main()

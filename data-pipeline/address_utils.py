"""
Shared street & house-number normalization and address deduplication utilities
for the RahYab offline state pack pipeline.
"""

from __future__ import annotations

import math
import re

PERSIAN_ARABIC_DIGITS = str.maketrans("۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩", "01234567890123456789")

DIRECTIONAL_MAP: dict[str, str] = {
    "north": "n",
    "n": "n",
    "south": "s",
    "s": "s",
    "east": "e",
    "e": "e",
    "west": "w",
    "w": "w",
    "northeast": "ne",
    "ne": "ne",
    "northwest": "nw",
    "nw": "nw",
    "southeast": "se",
    "se": "se",
    "southwest": "sw",
    "sw": "sw",
}

STREET_SUFFIX_MAP: dict[str, str] = {
    "street": "st",
    "str": "st",
    "st": "st",
    "avenue": "ave",
    "av": "ave",
    "ave": "ave",
    "road": "rd",
    "rd": "rd",
    "drive": "dr",
    "drv": "dr",
    "dr": "dr",
    "boulevard": "blvd",
    "boul": "blvd",
    "blvd": "blvd",
    "lane": "ln",
    "ln": "ln",
    "court": "ct",
    "crt": "ct",
    "ct": "ct",
    "place": "pl",
    "pl": "pl",
    "highway": "hwy",
    "hwy": "hwy",
    "parkway": "pkwy",
    "pky": "pkwy",
    "pkwy": "pkwy",
    "circle": "cir",
    "cir": "cir",
    "terrace": "ter",
    "ter": "ter",
    "trail": "trl",
    "trl": "trl",
    "way": "way",
    "wy": "way",
}

ADDRESS_DEDUP_MAX_DISTANCE_M = 30.0


def normalize_digits(text: str) -> str:
    return (text or "").translate(PERSIAN_ARABIC_DIGITS)


def normalize_house_number(number: str) -> str:
    cleaned = normalize_digits(number).strip().lower()
    cleaned = re.sub(r"[^0-9a-z\-/]+", "", cleaned)
    return cleaned


def normalize_street(street: str) -> str:
    """
    Normalize a US street name for matching & FTS indexing:
    - Converts Persian/Arabic digits, lowercases, strips punctuation
    - Normalizes directionals (North -> n, Northeast -> ne, etc.)
    - Normalizes street suffixes (Street -> st, Avenue -> ave, Parkway -> pkwy, etc.)
    """
    raw = normalize_digits(street).strip().lower()
    if not raw:
        return ""
    tokens = re.sub(r"[^\w]+", " ", raw.replace("_", " ")).split()
    if not tokens:
        return ""
    out: list[str] = []
    n = len(tokens)
    for idx, tok in enumerate(tokens):
        if tok in DIRECTIONAL_MAP and (idx == 0 or idx == n - 1):
            out.append(DIRECTIONAL_MAP[tok])
        elif tok in STREET_SUFFIX_MAP and idx > 0:
            out.append(STREET_SUFFIX_MAP[tok])
        elif tok in DIRECTIONAL_MAP and idx > 0 and idx == n - 2 and tokens[-1] in STREET_SUFFIX_MAP:
            out.append(DIRECTIONAL_MAP[tok])
        else:
            out.append(tok)
    return " ".join(out)


def _haversine_meters(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    r = 6_371_000.0
    phi1 = math.radians(lat1)
    phi2 = math.radians(lat2)
    dphi = math.radians(lat2 - lat1)
    dlambda = math.radians(lon2 - lon1)
    a = math.sin(dphi / 2.0) ** 2 + math.cos(phi1) * math.cos(phi2) * math.sin(dlambda / 2.0) ** 2
    return 2.0 * r * math.atan2(math.sqrt(a), math.sqrt(max(0.0, 1.0 - a)))


def deduplicate_addresses(
    overture_rows: list[tuple],
    osm_rows: list[tuple],
    max_distance_m: float = ADDRESS_DEDUP_MAX_DISTANCE_M,
) -> tuple[list[tuple], int]:
    """
    Deduplicate address tuples of shape:
      (number, street, unit, city, state, postcode, lat, lon, source)
    Same normalized (number, street) within `max_distance_m` (30 m) collapses to one row,
    preferring Overture coordinates over OSM.
    """
    cell_deg = 0.0005  # ~55 m lat / ~40 m lon; 3x3 neighborhood covers 30 m
    grid: dict[tuple[str, str, int, int], list[int]] = {}
    kept: list[tuple] = []
    removed = 0

    # Insert Overture rows first so Overture coordinates are always preferred
    for row in overture_rows + osm_rows:
        norm_num = normalize_house_number(row[0])
        norm_st = normalize_street(row[1])
        if not norm_num or not norm_st:
            continue
        lat, lon = row[6], row[7]
        clat = int(math.floor(lat / cell_deg))
        clon = int(math.floor(lon / cell_deg))

        is_dup = False
        for dlat in (-1, 0, 1):
            if is_dup:
                break
            for dlon in (-1, 0, 1):
                for existing_idx in grid.get((norm_num, norm_st, clat + dlat, clon + dlon), ()):
                    ex = kept[existing_idx]
                    if _haversine_meters(lat, lon, ex[6], ex[7]) <= max_distance_m:
                        is_dup = True
                        break
                if is_dup:
                    break

        if is_dup:
            removed += 1
        else:
            idx = len(kept)
            kept.append(row)
            grid.setdefault((norm_num, norm_st, clat, clon), []).append(idx)

    return kept, removed


def init_address_staging_schema(stage_conn) -> None:
    """Create the on-disk staging table used for low-memory streaming address deduplication."""
    stage_conn.execute(
        """
        CREATE TABLE IF NOT EXISTS stage_addresses (
            seq INTEGER PRIMARY KEY AUTOINCREMENT,
            src_order INTEGER NOT NULL,
            norm_num TEXT NOT NULL,
            norm_st TEXT NOT NULL,
            number TEXT NOT NULL,
            street TEXT NOT NULL,
            unit TEXT NOT NULL,
            city TEXT NOT NULL,
            state TEXT NOT NULL,
            postcode TEXT NOT NULL,
            lat REAL NOT NULL,
            lon REAL NOT NULL,
            source TEXT NOT NULL
        )
        """
    )


def stage_address_rows(
    stage_cur,
    rows,
    src_order: int,
    batch_size: int = 25_000,
) -> int:
    """
    Normalize and stage address tuples of shape:
      (number, street, unit, city, state, postcode, lat, lon, source)
    into `stage_addresses` in bounded batches. Rows missing a normalized house
    number or normalized street name are skipped (matching `deduplicate_addresses`).
    """
    insert_sql = (
        "INSERT INTO stage_addresses "
        "(src_order, norm_num, norm_st, number, street, unit, city, state, postcode, lat, lon, source) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
    )
    buf: list[tuple] = []
    staged = 0
    for row in rows:
        num, st, unit, city, state, postcode, lat, lon, source = row
        norm_num = normalize_house_number(num)
        norm_st = normalize_street(st)
        if not norm_num or not norm_st:
            continue
        buf.append((
            src_order,
            norm_num,
            norm_st,
            num,
            st,
            unit,
            city,
            state,
            postcode,
            lat,
            lon,
            source,
        ))
        if len(buf) >= batch_size:
            stage_cur.executemany(insert_sql, buf)
            staged += len(buf)
            buf.clear()
    if buf:
        stage_cur.executemany(insert_sql, buf)
        staged += len(buf)
        buf.clear()
    return staged


def deduplicate_staged_addresses_to_sqlite(
    stage_conn,
    out_conn,
    max_distance_m: float = ADDRESS_DEDUP_MAX_DISTANCE_M,
    batch_size: int = 25_000,
) -> tuple[int, int]:
    """
    Stream addresses from `stage_addresses` ordered by `(norm_num, norm_st, src_order, seq)`
    and deduplicate one `(norm_num, norm_st)` group at a time using a tiny per-group
    spatial grid. Kept rows are batch-inserted directly into `out_conn`'s `addresses`
    table.

    Because `src_order=0` (Overture) sorts strictly before `src_order=1` (OSM) and
    `seq` preserves original insertion order within each source, deduplication results
    are mathematically identical to `deduplicate_addresses` while using O(group_size) RAM.
    """
    cell_deg = 0.0005  # ~55 m lat / ~40 m lon; 3x3 neighborhood covers 30 m
    read_cur = stage_conn.cursor()
    write_cur = out_conn.cursor()

    insert_sql = (
        "INSERT INTO addresses (number, street, unit, city, state, postcode, lat, lon, source) "
        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
    )

    read_cur.execute(
        """
        SELECT norm_num, norm_st, number, street, unit, city, state, postcode, lat, lon, source
        FROM stage_addresses
        ORDER BY norm_num, norm_st, src_order, seq
        """
    )

    current_key: tuple[str, str] | None = None
    group_grid: dict[tuple[int, int], list[tuple[float, float]]] = {}
    out_batch: list[tuple] = []
    kept_count = 0
    removed_count = 0

    while True:
        rows = read_cur.fetchmany(batch_size)
        if not rows:
            break
        for row in rows:
            norm_num, norm_st, num, st, unit, city, state, postcode, lat, lon, source = row
            key = (norm_num, norm_st)
            if key != current_key:
                current_key = key
                group_grid.clear()

            clat = int(math.floor(lat / cell_deg))
            clon = int(math.floor(lon / cell_deg))

            is_dup = False
            for dlat in (-1, 0, 1):
                if is_dup:
                    break
                for dlon in (-1, 0, 1):
                    for ex_lat, ex_lon in group_grid.get((clat + dlat, clon + dlon), ()):
                        if _haversine_meters(lat, lon, ex_lat, ex_lon) <= max_distance_m:
                            is_dup = True
                            break
                    if is_dup:
                        break

            if is_dup:
                removed_count += 1
            else:
                group_grid.setdefault((clat, clon), []).append((lat, lon))
                out_batch.append((num, st, unit, city, state, postcode, lat, lon, source))
                kept_count += 1
                if len(out_batch) >= batch_size:
                    write_cur.executemany(insert_sql, out_batch)
                    out_batch.clear()

    if out_batch:
        write_cur.executemany(insert_sql, out_batch)
        out_batch.clear()

    group_grid.clear()
    read_cur.close()
    write_cur.close()
    return kept_count, removed_count


def populate_addresses_fts(conn, batch_size: int = 25_000) -> int:
    """
    Populate `addresses_fts` from `addresses` using separate read and write cursors
    with `fetchmany(batch_size)` so Python sqlite3 never resets the read cursor mid-loop.
    Asserts that the number of rows inserted into `addresses_fts` equals `COUNT(*) FROM addresses`.
    """
    read_cur = conn.cursor()
    write_cur = conn.cursor()
    read_cur.execute("SELECT id, number, street, city, postcode FROM addresses")

    inserted = 0
    while True:
        rows = read_cur.fetchmany(batch_size)
        if not rows:
            break
        batch = [
            (
                row_id,
                normalize_house_number(num),
                normalize_street(st),
                (city_val or "").strip(),
                (postcode_val or "").strip(),
            )
            for row_id, num, st, city_val, postcode_val in rows
        ]
        write_cur.executemany(
            "INSERT INTO addresses_fts(rowid, number, street, city, postcode) VALUES (?, ?, ?, ?, ?)",
            batch,
        )
        inserted += len(batch)

    total_addresses = write_cur.execute("SELECT COUNT(*) FROM addresses").fetchone()[0]
    read_cur.close()
    write_cur.close()

    print(
        f"[sqlite] addresses_fts populated: inserted={inserted:,}, addresses_table={total_addresses:,}.",
        flush=True,
    )
    if inserted != total_addresses:
        raise AssertionError(
            f"addresses_fts row count mismatch: inserted {inserted} != addresses table {total_addresses}"
        )
    return inserted


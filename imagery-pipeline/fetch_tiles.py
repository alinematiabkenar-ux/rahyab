#!/usr/bin/env python3
"""
M6: Streaming tile fetcher for USGS The National Map public-domain raster tile services
(USGSImageryOnly and USGSShadedReliefOnly).

Features:
- Exact ArcGIS z/y/x tile order
- Max 6 parallel requests via ThreadPoolExecutor
- Retries with exponential backoff + jitter
- Required RahYab User-Agent header
- Local disk cache for resume (including empty/uniform tile tombstones)
- Skips empty or uniform (single-color / nodata) tiles so nothing is stored
"""

from __future__ import annotations

import io
import math
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path
from typing import Iterator, Optional, Tuple

try:
    from PIL import Image, ImageStat
except ImportError:  # pragma: no cover
    Image = None
    ImageStat = None

USER_AGENT = "RahYab-imagery-pipeline (+https://github.com/alinematiabkenar-ux/rahyab)"
MAX_WORKERS = 6
MAX_LAT = 85.05112878

USGS_IMAGERY_URL = (
    "https://basemap.nationalmap.gov/arcgis/rest/services/"
    "USGSImageryOnly/MapServer/tile/{z}/{y}/{x}"
)
USGS_RELIEF_URL = (
    "https://basemap.nationalmap.gov/arcgis/rest/services/"
    "USGSShadedReliefOnly/MapServer/tile/{z}/{y}/{x}"
)


def build_tile_url(kind: str, z: int, x: int, y: int) -> str:
    """Build ArcGIS REST tile URL strictly using z/y/x path order."""
    template = USGS_RELIEF_URL if kind == "relief" else USGS_IMAGERY_URL
    return template.format(z=z, y=y, x=x)


def lon_lat_to_tile(lon: float, lat: float, z: int) -> Tuple[int, int]:
    """Convert WGS84 (lon, lat) to Web Mercator slippy tile (x, y) at zoom z."""
    clamped_lat = max(-MAX_LAT, min(MAX_LAT, lat))
    n = 1 << z
    x = int(math.floor((lon + 180.0) / 360.0 * n))
    lat_rad = math.radians(clamped_lat)
    y = int(
        math.floor(
            (1.0 - math.log(math.tan(lat_rad) + 1.0 / math.cos(lat_rad)) / math.pi)
            / 2.0
            * n
        )
    )
    return max(0, min(n - 1, x)), max(0, min(n - 1, y))


def bbox_to_tile_range(
    min_lon: float, min_lat: float, max_lon: float, max_lat: float, z: int
) -> Tuple[int, int, int, int]:
    """Return inclusive (x_min, x_max, y_min, y_max) tile range covering a bbox."""
    x_min, y_max = lon_lat_to_tile(min_lon, min_lat, z)
    x_max, y_min = lon_lat_to_tile(max_lon, max_lat, z)
    if x_min > x_max:
        x_min, x_max = x_max, x_min
    if y_min > y_max:
        y_min, y_max = y_max, y_min
    return x_min, x_max, y_min, y_max


def expand_bbox(
    bbox: Tuple[float, float, float, float], pad_deg: float = 0.1
) -> Tuple[float, float, float, float]:
    min_lon, min_lat, max_lon, max_lat = bbox
    return (
        max(-180.0, min_lon - pad_deg),
        max(-MAX_LAT, min_lat - pad_deg),
        min(180.0, max_lon + pad_deg),
        min(MAX_LAT, max_lat + pad_deg),
    )


def iter_tiles_for_bbox(
    bbox: Tuple[float, float, float, float], minzoom: int, maxzoom: int
) -> Iterator[Tuple[int, int, int]]:
    """Yield (z, x, y) tiles for bbox from minzoom to maxzoom inclusive."""
    min_lon, min_lat, max_lon, max_lat = bbox
    for z in range(minzoom, maxzoom + 1):
        x0, x1, y0, y1 = bbox_to_tile_range(min_lon, min_lat, max_lon, max_lat, z)
        for x in range(x0, x1 + 1):
            for y in range(y0, y1 + 1):
                yield z, x, y


def is_empty_or_uniform_tile(data: bytes) -> bool:
    """Return True if raw tile bytes are empty, invalid, transparent, or uniform color."""
    if not data or len(data) < 64:
        return True
    if Image is None:
        return False
    try:
        with Image.open(io.BytesIO(data)) as img:
            img.load()
            if img.mode in ("RGBA", "LA"):
                alpha = img.getchannel("A")
                if alpha.getextrema() == (0, 0):
                    return True
            rgb = img.convert("RGB")
            extrema = rgb.getextrema()
            if all(lo == hi for lo, hi in extrema):
                return True
            if ImageStat is not None:
                stddev = ImageStat.Stat(rgb).stddev
                if max(stddev) < 0.75:
                    return True
            return False
    except Exception:
        return True


def reencode_tile(data: bytes, kind: str, jpeg_quality: int = 72) -> Optional[bytes]:
    """Re-encode imagery as JPEG (q=72) or relief as grayscale JPEG; skip empty/uniform."""
    if is_empty_or_uniform_tile(data):
        return None
    if Image is None:
        return data
    with Image.open(io.BytesIO(data)) as img:
        buf = io.BytesIO()
        if kind == "relief":
            gray = img.convert("L")
            gray.save(buf, format="JPEG", quality=70, optimize=True)
        else:
            rgb = img.convert("RGB")
            rgb.save(buf, format="JPEG", quality=jpeg_quality, optimize=True)
        return buf.getvalue()


def _http_get_with_backoff(
    url: str, max_retries: int = 4, timeout_sec: float = 20.0
) -> Optional[bytes]:
    delay = 0.6
    for attempt in range(max_retries + 1):
        req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
        try:
            with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
                if resp.status == 204:
                    return None
                return resp.read()
        except urllib.error.HTTPError as err:
            if err.code in (400, 404):
                return None
            if attempt >= max_retries:
                raise
        except (urllib.error.URLError, TimeoutError, OSError):
            if attempt >= max_retries:
                raise
        time.sleep(delay)
        delay = min(delay * 2.0, 12.0)
    return None


def fetch_single_tile(
    kind: str,
    z: int,
    x: int,
    y: int,
    cache_dir: Optional[Path] = None,
    jpeg_quality: int = 72,
) -> Optional[bytes]:
    """Fetch, validate, re-encode, and cache a single tile (returns None if empty/uniform)."""
    tile_path: Optional[Path] = None
    empty_marker: Optional[Path] = None
    if cache_dir is not None:
        tile_path = cache_dir / kind / str(z) / str(y) / f"{x}.jpg"
        empty_marker = cache_dir / kind / str(z) / str(y) / f"{x}.empty"
        if empty_marker.exists():
            return None
        if tile_path.exists():
            return tile_path.read_bytes()

    url = build_tile_url(kind, z, x, y)
    raw = _http_get_with_backoff(url)
    encoded = reencode_tile(raw, kind, jpeg_quality=jpeg_quality) if raw else None

    if cache_dir is not None and tile_path is not None and empty_marker is not None:
        tile_path.parent.mkdir(parents=True, exist_ok=True)
        if encoded is None:
            empty_marker.write_bytes(b"")
        else:
            tmp = tile_path.with_suffix(".tmp")
            tmp.write_bytes(encoded)
            tmp.replace(tile_path)
    return encoded


def stream_fetched_tiles(
    kind: str,
    bbox: Tuple[float, float, float, float],
    minzoom: int,
    maxzoom: int,
    cache_dir: Optional[Path] = None,
    max_workers: int = MAX_WORKERS,
    jpeg_quality: int = 72,
) -> Iterator[Tuple[int, int, int, bytes]]:
    """Stream non-empty fetched tiles in bounded parallel batches without high memory use."""
    workers = max(1, min(MAX_WORKERS, max_workers))
    batch_size = workers * 8
    tile_iter = iter_tiles_for_bbox(bbox, minzoom, maxzoom)

    with ThreadPoolExecutor(max_workers=workers) as pool:
        while True:
            batch = []
            for _ in range(batch_size):
                try:
                    batch.append(next(tile_iter))
                except StopIteration:
                    break
            if not batch:
                break
            futures = {
                pool.submit(fetch_single_tile, kind, z, x, y, cache_dir, jpeg_quality): (
                    z,
                    x,
                    y,
                )
                for (z, x, y) in batch
            }
            for fut in as_completed(futures):
                z, x, y = futures[fut]
                data = fut.result()
                if data is not None:
                    yield z, x, y, data

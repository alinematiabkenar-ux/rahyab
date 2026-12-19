#!/usr/bin/env python3
"""Geometry normalization, WGS84 validation, polyline6 encoding, and bearing helpers."""
from __future__ import annotations

import math
from typing import Iterable, Sequence

# Expanded tolerance (~5 km) around nominal region bbox to accommodate border segments.
BBOX_PAD_DEG = 0.05


def is_valid_wgs84_point(lat: float | None, lon: float | None) -> bool:
    if lat is None or lon is None:
        return False
    try:
        la = float(lat)
        lo = float(lon)
    except (TypeError, ValueError):
        return False
    if not (math.isfinite(la) and math.isfinite(lo)):
        return False
    if abs(la) < 1e-6 and abs(lo) < 1e-6:
        return False
    # Reject projected state-plane coordinates accidentally untagged as WGS84
    if not (-90.0 <= la <= 90.0 and -180.0 <= lo <= 180.0):
        return False
    return True


def point_in_bbox(
    lat: float,
    lon: float,
    bbox: tuple[float, float, float, float],
    pad_deg: float = BBOX_PAD_DEG,
) -> bool:
    min_lon, min_lat, max_lon, max_lat = bbox
    return (min_lat - pad_deg) <= lat <= (max_lat + pad_deg) and (min_lon - pad_deg) <= lon <= (max_lon + pad_deg)


def bbox_intersects_bbox(
    a_min_lat: float,
    a_min_lon: float,
    a_max_lat: float,
    a_max_lon: float,
    bbox: tuple[float, float, float, float],
    pad_deg: float = 0.0,
) -> bool:
    min_lon, min_lat, max_lon, max_lat = bbox
    if a_max_lon < (min_lon - pad_deg) or a_min_lon > (max_lon + pad_deg):
        return False
    if a_max_lat < (min_lat - pad_deg) or a_min_lat > (max_lat + pad_deg):
        return False
    return True


def _segment_intersects_bbox(
    lat1: float,
    lon1: float,
    lat2: float,
    lon2: float,
    min_lon: float,
    min_lat: float,
    max_lon: float,
    max_lat: float,
) -> bool:
    """Liang-Barsky exact line segment vs axis-aligned rectangle intersection test."""
    dx = lon2 - lon1
    dy = lat2 - lat1
    t0 = 0.0
    t1 = 1.0
    for p, q in (
        (-dx, lon1 - min_lon),
        (dx, max_lon - lon1),
        (-dy, lat1 - min_lat),
        (dy, max_lat - lat1),
    ):
        if abs(p) < 1e-15:
            if q < 0.0:
                return False
        else:
            r = q / p
            if p < 0.0:
                if r > t1:
                    return False
                if r > t0:
                    t0 = r
            else:
                if r < t0:
                    return False
                if r < t1:
                    t1 = r
    return t0 <= t1


def polyline_intersects_bbox(
    lat_lon_pts: Sequence[tuple[float, float]],
    bbox: tuple[float, float, float, float],
    pad_deg: float = 0.0,
) -> bool:
    """Return True if any vertex or segment of a polyline intersects the padded (min_lon, min_lat, max_lon, max_lat) bbox."""
    if not lat_lon_pts:
        return False
    min_lon, min_lat, max_lon, max_lat = (
        bbox[0] - pad_deg,
        bbox[1] - pad_deg,
        bbox[2] + pad_deg,
        bbox[3] + pad_deg,
    )
    if len(lat_lon_pts) == 1:
        lat, lon = lat_lon_pts[0]
        return min_lat <= lat <= max_lat and min_lon <= lon <= max_lon
    for i in range(len(lat_lon_pts) - 1):
        lat1, lon1 = lat_lon_pts[i]
        lat2, lon2 = lat_lon_pts[i + 1]
        if _segment_intersects_bbox(lat1, lon1, lat2, lon2, min_lon, min_lat, max_lon, max_lat):
            return True
    return False


def encode_polyline6(coords: Sequence[tuple[float, float]]) -> str:
    """Encode a list of (lat, lon) points using Valhalla/Google precision-6 polyline."""
    out: list[str] = []
    prev_lat = 0
    prev_lon = 0
    for lat, lon in coords:
        ilat = int(round(lat * 1_000_000.0))
        ilon = int(round(lon * 1_000_000.0))
        _encode_signed(ilat - prev_lat, out)
        _encode_signed(ilon - prev_lon, out)
        prev_lat = ilat
        prev_lon = ilon
    return "".join(out)


def _encode_signed(v: int, out: list[str]) -> None:
    s = ~(v << 1) if v < 0 else (v << 1)
    while s >= 0x20:
        out.append(chr((0x20 | (s & 0x1F)) + 63))
        s >>= 5
    out.append(chr(s + 63))


def decode_polyline6(encoded: str) -> list[tuple[float, float]]:
    coords: list[tuple[float, float]] = []
    index = 0
    lat = 0
    lon = 0
    length = len(encoded)
    while index < length:
        for is_lon in (False, True):
            result = 0
            shift = 0
            while index < length:
                b = ord(encoded[index]) - 63
                index += 1
                result |= (b & 0x1F) << shift
                shift += 5
                if b < 0x20:
                    break
            delta = ~(result >> 1) if (result & 1) else (result >> 1)
            if is_lon:
                lon += delta
            else:
                lat += delta
        coords.append((lat / 1e6, lon / 1e6))
    return coords


def bearing_degrees(lat1: float, lon1: float, lat2: float, lon2: float) -> float | None:
    if abs(lat1 - lat2) < 1e-8 and abs(lon1 - lon2) < 1e-8:
        return None
    phi1 = math.radians(lat1)
    phi2 = math.radians(lat2)
    dlon = math.radians(lon2 - lon1)
    y = math.sin(dlon) * math.cos(phi2)
    x = math.cos(phi1) * math.sin(phi2) - math.sin(phi1) * math.cos(phi2) * math.cos(dlon)
    deg = math.degrees(math.atan2(y, x))
    return (deg + 360.0) % 360.0


def polyline_bbox_and_bearing(
    lat_lon_pts: Iterable[tuple[float, float]]
) -> tuple[list[tuple[float, float]], tuple[float, float, float, float], float | None] | None:
    pts: list[tuple[float, float]] = []
    for lat, lon in lat_lon_pts:
        if not is_valid_wgs84_point(lat, lon):
            return None
        f_lat, f_lon = float(lat), float(lon)
        if not pts or (abs(pts[-1][0] - f_lat) > 1e-7 or abs(pts[-1][1] - f_lon) > 1e-7):
            pts.append((f_lat, f_lon))
    if len(pts) < 2:
        return None
    min_lat = min(p[0] for p in pts)
    max_lat = max(p[0] for p in pts)
    min_lon = min(p[1] for p in pts)
    max_lon = max(p[1] for p in pts)
    brg = bearing_degrees(pts[0][0], pts[0][1], pts[-1][0], pts[-1][1])
    return pts, (min_lat, min_lon, max_lat, max_lon), brg


def haversine_meters(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    r = 6_371_000.0
    p1 = math.radians(lat1)
    p2 = math.radians(lat2)
    dp = math.radians(lat2 - lat1)
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp / 2.0) ** 2 + math.cos(p1) * math.cos(p2) * (math.sin(dl / 2.0) ** 2)
    return 2.0 * r * math.atan2(math.sqrt(a), math.sqrt(max(0.0, 1.0 - a)))

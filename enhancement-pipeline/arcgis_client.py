#!/usr/bin/env python3
"""Resilient stdlib ArcGIS REST FeatureServer / MapServer client with EPSG:4326 output and disk cache."""
from __future__ import annotations

import hashlib
import json
import ssl
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Callable, Iterator

USER_AGENT = "RahYab-EnhancementPipeline/1.0 (+https://github.com/alinematiabkenar-ux/rahyab)"
SSL_CTX = ssl.create_default_context()


def http_get_json(
    url: str,
    timeout_sec: int = 30,
    max_retries: int = 3,
    backoff_sec: float = 1.5,
) -> dict[str, Any]:
    last_err: Exception | None = None
    for attempt in range(max_retries):
        try:
            req = urllib.request.Request(
                url,
                headers={"User-Agent": USER_AGENT, "Accept": "application/json"},
            )
            with urllib.request.urlopen(req, timeout=timeout_sec, context=SSL_CTX) as resp:
                raw = resp.read().decode("utf-8", errors="replace")
            data = json.loads(raw)
            if isinstance(data, dict) and "error" in data and data["error"]:
                raise RuntimeError(f"ArcGIS REST error: {data['error']}")
            return data
        except (urllib.error.URLError, TimeoutError, RuntimeError, json.JSONDecodeError) as exc:
            last_err = exc
            if attempt + 1 < max_retries:
                time.sleep(backoff_sec * (attempt + 1))
    raise RuntimeError(f"Failed GET {url}: {last_err}")


def fetch_layer_metadata(layer_url: str, cache_dir: Path | None = None) -> dict[str, Any]:
    clean = layer_url.rstrip("/")
    cache_file = _cache_path(cache_dir, f"meta_{clean}")
    if cache_file and cache_file.is_file():
        return json.loads(cache_file.read_text(encoding="utf-8"))
    meta = http_get_json(f"{clean}?f=json")
    if cache_file:
        cache_file.parent.mkdir(parents=True, exist_ok=True)
        cache_file.write_text(json.dumps(meta), encoding="utf-8")
    return meta


def iter_arcgis_features(
    layer_url: str,
    where: str = "1=1",
    out_fields: str = "*",
    bbox: tuple[float, float, float, float] | None = None,
    page_size: int | None = None,
    cache_dir: Path | None = None,
    progress_cb: Callable[[int], None] | None = None,
) -> Iterator[dict[str, Any]]:
    """
    Page through an ArcGIS REST MapServer/FeatureServer layer in WGS84 (outSR=4326).
    Uses deterministic ObjectID pagination when `exceededTransferLimit` or offset paging is active,
    falling back to `resultOffset` cleanly.
    """
    clean = layer_url.rstrip("/")
    meta = fetch_layer_metadata(clean, cache_dir=cache_dir)
    max_rec = int(meta.get("maxRecordCount") or 1000)
    batch = min(page_size or max_rec, max_rec, 2000)
    oid_field = _resolve_oid_field(meta)

    offset = 0
    total_yielded = 0
    while True:
        params: dict[str, str] = {
            "where": where,
            "outFields": out_fields,
            "outSR": "4326",
            "returnGeometry": "true",
            "resultOffset": str(offset),
            "resultRecordCount": str(batch),
            "orderByFields": f"{oid_field} ASC" if oid_field else "",
            "f": "json",
        }
        if not params["orderByFields"]:
            params.pop("orderByFields")
        if bbox is not None:
            min_lon, min_lat, max_lon, max_lat = bbox
            params["geometry"] = f"{min_lon},{min_lat},{max_lon},{max_lat}"
            params["geometryType"] = "esriGeometryEnvelope"
            params["inSR"] = "4326"
            params["spatialRel"] = "esriSpatialRelIntersects"

        qs = urllib.parse.urlencode(params)
        page_url = f"{clean}/query?{qs}"
        cache_file = _cache_path(cache_dir, page_url)
        if cache_file and cache_file.is_file():
            payload = json.loads(cache_file.read_text(encoding="utf-8"))
        else:
            payload = http_get_json(page_url, timeout_sec=45)
            if cache_file:
                cache_file.parent.mkdir(parents=True, exist_ok=True)
                cache_file.write_text(json.dumps(payload), encoding="utf-8")

        features = payload.get("features") or []
        if not features:
            break

        for feat in features:
            yield feat
        total_yielded += len(features)
        if progress_cb:
            progress_cb(total_yielded)

        exceeded = bool(payload.get("exceededTransferLimit"))
        if len(features) < batch and not exceeded:
            break
        offset += len(features)


def _resolve_oid_field(meta: dict[str, Any]) -> str | None:
    if meta.get("objectIdField"):
        return str(meta["objectIdField"])
    for f in meta.get("fields") or []:
        if f.get("type") == "esriFieldTypeOID":
            return str(f.get("name"))
    return None


def _cache_path(cache_dir: Path | None, key: str) -> Path | None:
    if cache_dir is None:
        return None
    digest = hashlib.sha256(key.encode("utf-8")).hexdigest()[:24]
    return cache_dir / f"{digest}.json"


def format_arcgis_pub_date(meta: dict[str, Any], attr_date: Any = None) -> str:
    """Extract readable ISO-like publication/edit date from feature or layer metadata."""
    if attr_date is not None:
        if isinstance(attr_date, (int, float)) and attr_date > 1_000_000_000:
            import datetime
            sec = float(attr_date) / 1000.0 if attr_date > 1e11 else float(attr_date)
            # Clamp absurd timestamps
            if 631152000 <= sec <= 2524608000:
                return datetime.datetime.fromtimestamp(sec, datetime.timezone.utc).strftime("%Y-%m-%d")
        s = str(attr_date).strip()
        if s and s.lower() != "none":
            return s
    editing = meta.get("editingInfo") or {}
    raw_ts = editing.get("dataLastEditDate") or editing.get("lastEditDate")
    if isinstance(raw_ts, (int, float)) and raw_ts > 1_000_000_000:
        import datetime
        sec = float(raw_ts) / 1000.0 if raw_ts > 1e11 else float(raw_ts)
        if 631152000 <= sec <= 2524608000:
            return datetime.datetime.fromtimestamp(sec, datetime.timezone.utc).strftime("%Y-%m-%d")
    return ""

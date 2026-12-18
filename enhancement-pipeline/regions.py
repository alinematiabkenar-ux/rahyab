#!/usr/bin/env python3
"""Region definitions matching RahYab `data-pipeline/states.py` and `UsStatesCatalog.kt`."""
from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class RegionSpec:
    region_id: str
    state_abbr: str
    name_en: str
    name_fa: str
    # (min_lon, min_lat, max_lon, max_lat)
    bbox: tuple[float, float, float, float]


REGIONS: dict[str, RegionSpec] = {
    "or": RegionSpec(
        region_id="or",
        state_abbr="OR",
        name_en="Oregon",
        name_fa="اورگن",
        bbox=(-124.5662, 41.9918, -116.4635, 46.2920),
    ),
    "wa": RegionSpec(
        region_id="wa",
        state_abbr="WA",
        name_en="Washington",
        name_fa="واشینگتن",
        bbox=(-124.7631, 45.5435, -116.9156, 49.0025),
    ),
    "ca-north": RegionSpec(
        region_id="ca-north",
        state_abbr="CA",
        name_en="Northern California",
        name_fa="کالیفرنیای شمالی",
        bbox=(-124.4096, 36.8000, -118.0000, 42.0095),
    ),
    "ca-south": RegionSpec(
        region_id="ca-south",
        state_abbr="CA",
        name_en="Southern California",
        name_fa="کالیفرنیای جنوبی",
        bbox=(-121.6000, 32.5342, -114.1312, 37.2000),
    ),
}


ALL_REGION_IDS: tuple[str, ...] = ("or", "wa", "ca-north", "ca-south")


def get_region_spec(region_id: str) -> RegionSpec:
    key = region_id.strip().lower()
    if key not in REGIONS:
        raise ValueError(f"Unsupported advanced road region '{region_id}'. Supported: {sorted(REGIONS)}")
    return REGIONS[key]


def expand_region_list(raw_states: str) -> list[str]:
    """Expand comma-separated state selector, mapping 'all' to or,wa,ca-north,ca-south."""
    tokens = [s.strip().lower() for s in (raw_states or "").split(",") if s.strip()]
    if not tokens:
        raise ValueError("No regions specified. Use 'all' or comma-separated: or,wa,ca-north,ca-south")
    expanded: list[str] = []
    seen: set[str] = set()
    for token in tokens:
        candidates = list(ALL_REGION_IDS) if token == "all" else [token]
        for reg in candidates:
            if reg not in REGIONS:
                raise ValueError(f"Unsupported region '{reg}'. Valid: {list(ALL_REGION_IDS)} or 'all'")
            if reg not in seen:
                seen.add(reg)
                expanded.append(reg)
    return expanded

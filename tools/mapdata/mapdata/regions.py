"""Plans the map regions from Natural Earth outlines (public domain).

Input is two GeoJSON files from https://www.naturalearthdata.com (10m scale):
- `ne_10m_admin_0_countries.geojson`: one feature for each country.
- `ne_10m_admin_1_states_provinces.geojson`: one feature for each state or province.

A large country is split into its states or provinces. A small country is one region. Each outline is
simplified to about 1 km and rounded, so the manifest stays small and the same input always gives the
same text.
"""

from __future__ import annotations

import json
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from . import geometry
from .manifest import MAX_NAME_CHARS, ManifestError, slugify

# A country above this area is split into states or provinces (India: about 3.2 million km2).
LARGE_COUNTRY_KM2 = 150_000.0

_COUNTRY_KEYS = ("ISO_A2_EH", "ISO_A2", "iso_a2")
_UNKNOWN_COUNTRY = "ZZ"


@dataclass(frozen=True)
class RegionDef:
    id: str
    name: str
    country: str
    rings: list[geometry.Ring]

    @property
    def bbox(self) -> tuple[float, float, float, float]:
        return geometry.bounds(self.rings)

    @property
    def area_km2(self) -> float:
        return geometry.area_km2(self.rings)


def _read_features(path: Path) -> list[dict[str, Any]]:
    document = json.loads(path.read_text(encoding="utf-8"))
    features = document.get("features")
    if not isinstance(features, list):
        raise ManifestError(f"{path} is not a GeoJSON feature collection")
    return features


def _country_code(properties: dict[str, Any]) -> str:
    for key in _COUNTRY_KEYS:
        value = properties.get(key)
        if isinstance(value, str) and re.fullmatch(r"[A-Z]{2}", value):
            return value
    return _UNKNOWN_COUNTRY


def _name(properties: dict[str, Any]) -> str:
    for key in ("NAME", "name", "ADMIN", "admin"):
        value = properties.get(key)
        if isinstance(value, str) and value.strip():
            return value.strip()[:MAX_NAME_CHARS]
    raise ManifestError("A feature has no name")


def _outline(feature: dict[str, Any], tolerance: float) -> list[geometry.Ring]:
    rings = geometry.outer_rings_of_geometry(feature.get("geometry") or {})
    return geometry.simplify_outline(rings, tolerance)


def plan_regions(
    admin0: Path,
    admin1: Path,
    large_country_km2: float = LARGE_COUNTRY_KM2,
    tolerance: float = geometry.DEFAULT_TOLERANCE_DEG,
) -> list[RegionDef]:
    """The regions to build, sorted by id."""
    countries: dict[str, tuple[str, list[geometry.Ring]]] = {}
    for feature in _read_features(admin0):
        props = feature.get("properties") or {}
        rings = _outline(feature, tolerance)
        if not rings:
            continue
        code = _country_code(props)
        name = _name(props)
        # A country can be split into several features (a few territories share a code). Join them.
        if code in countries and code != _UNKNOWN_COUNTRY:
            countries[code] = (countries[code][0], countries[code][1] + rings)
        else:
            countries[f"{code}:{name}" if code == _UNKNOWN_COUNTRY else code] = (name, rings)

    provinces: dict[str, list[tuple[str, list[geometry.Ring]]]] = {}
    for feature in _read_features(admin1):
        props = feature.get("properties") or {}
        rings = _outline(feature, tolerance)
        if not rings:
            continue
        code = _country_code(props)
        provinces.setdefault(code, []).append((_name(props), rings))

    planned: list[RegionDef] = []
    used: set[str] = set()

    def add(base_id: str, name: str, code: str, rings: list[geometry.Ring]) -> None:
        candidate = base_id
        n = 2
        while candidate in used:
            suffix = f"-{n}"
            candidate = base_id[: 48 - len(suffix)].rstrip("-") + suffix
            n += 1
        used.add(candidate)
        planned.append(RegionDef(candidate, name, code, rings))

    for key in sorted(countries):
        name, rings = countries[key]
        code = key.split(":")[0]
        area = geometry.area_km2(rings)
        parts = provinces.get(code) if code != _UNKNOWN_COUNTRY else None
        if area > large_country_km2 and parts:
            for part_name, part_rings in sorted(parts, key=lambda p: p[0]):
                add(slugify(f"{code}-{part_name}"), part_name, code, part_rings)
        else:
            add(slugify(f"{code}-{name}") if code == _UNKNOWN_COUNTRY else code.lower(), name, code, rings)
    return sorted(planned, key=lambda r: r.id)

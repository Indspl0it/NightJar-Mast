"""The region manifest: build it, write it as canonical bytes, sign it, check it.

The manifest tells the app which region files exist, where each region lies (a simplified outline)
and how to check each file (bytes and SHA-256). The app reads the signature of the exact manifest
bytes, so the bytes written here are the bytes that are signed and served.

The limits in [validate] are the same limits the app applies when it reads the manifest. A manifest
that passes [validate] passes the app. Keep both lists equal.

Host layout (everything under `/v1/`):
    manifest.json
    manifest.json.sig                      the raw 64-byte Ed25519 signature of manifest.json
    regions/<id>/<build>.pmtiles           one file for each region
"""

from __future__ import annotations

import hashlib
import json
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from . import ed25519

SCHEMA = 1

SLUG = re.compile(r"^[a-z0-9]([a-z0-9-]{0,46}[a-z0-9])?$")
# At most 9 digits: the app request auditor treats a run of 10 digits as a possible identifier.
BUILD = re.compile(r"^[0-9]{1,9}$")
SHA256_HEX = re.compile(r"^[0-9a-f]{64}$")
COUNTRY = re.compile(r"^[A-Z]{2}$")

MAX_MANIFEST_BYTES = 8 * 1024 * 1024
MAX_REGIONS = 2000
MAX_NAME_CHARS = 80
MAX_RINGS = 256
MAX_POINTS_PER_REGION = 50_000
MAX_REGION_BYTES = 4 * 1024 * 1024 * 1024
MAX_ZOOM = 15


class ManifestError(ValueError):
    """The manifest breaks a rule."""


@dataclass(frozen=True)
class RegionEntry:
    id: str
    name: str
    country: str
    bbox: tuple[float, float, float, float]  # west, south, east, north
    polygon: list[list[tuple[float, float]]]  # outer rings, (lon, lat)
    bytes: int
    sha256: str
    build: str
    maxzoom: int = MAX_ZOOM

    @property
    def path(self) -> str:
        return f"regions/{self.id}/{self.build}.pmtiles"

    def to_json(self) -> dict[str, Any]:
        return {
            "id": self.id,
            "name": self.name,
            "country": self.country,
            "bbox": list(self.bbox),
            "polygon": [[[lon, lat] for lon, lat in ring] for ring in self.polygon],
            "bytes": self.bytes,
            "sha256": self.sha256,
            "build": self.build,
            "maxzoom": self.maxzoom,
            "path": self.path,
        }


def slugify(text: str) -> str:
    """A region id from a name: lower-case ASCII letters, digits and single hyphens, at most 48 characters."""
    folded = text.encode("ascii", "ignore").decode("ascii").lower()
    slug = re.sub(r"[^a-z0-9]+", "-", folded).strip("-")[:48].strip("-")
    if not slug:
        raise ManifestError(f"No usable id in the name {text!r}")
    return slug


def file_sha256(path: Path, chunk: int = 1 << 20) -> tuple[int, str]:
    """The size in bytes and the SHA-256 of a file, read in chunks."""
    digest = hashlib.sha256()
    total = 0
    with path.open("rb") as handle:
        while True:
            block = handle.read(chunk)
            if not block:
                break
            total += len(block)
            digest.update(block)
    return total, digest.hexdigest()


def build_manifest(build: str, regions: list[RegionEntry]) -> dict[str, Any]:
    """The manifest document. Regions are sorted by id, so the same input gives the same bytes."""
    document = {
        "schema": SCHEMA,
        "build": build,
        "regions": [r.to_json() for r in sorted(regions, key=lambda r: r.id)],
    }
    validate(document)
    return document


def canonical_bytes(document: dict[str, Any]) -> bytes:
    """The exact bytes that are signed and served: sorted keys, no spaces, ASCII, one final newline."""
    text = json.dumps(document, sort_keys=True, separators=(",", ":"), ensure_ascii=True)
    return (text + "\n").encode("ascii")


def validate(document: dict[str, Any]) -> None:
    """Raises [ManifestError] when a rule is broken. These are the limits the app applies."""
    if document.get("schema") != SCHEMA:
        raise ManifestError("Unknown schema")
    build = document.get("build")
    if not isinstance(build, str) or not BUILD.match(build):
        raise ManifestError("The build is 1 to 9 digits")
    regions = document.get("regions")
    if not isinstance(regions, list) or not regions or len(regions) > MAX_REGIONS:
        raise ManifestError("The manifest holds 1 to 2000 regions")
    seen: set[str] = set()
    for region in regions:
        _validate_region(region, seen)
    if len(canonical_bytes(document)) > MAX_MANIFEST_BYTES:
        raise ManifestError("The manifest is too large")


def _validate_region(region: dict[str, Any], seen: set[str]) -> None:
    rid = region.get("id")
    if not isinstance(rid, str) or not SLUG.match(rid):
        raise ManifestError(f"Bad region id {rid!r}")
    if rid in seen:
        raise ManifestError(f"Region {rid} is listed twice")
    seen.add(rid)
    name = region.get("name")
    if not isinstance(name, str) or not name.strip() or len(name) > MAX_NAME_CHARS:
        raise ManifestError(f"Bad name in region {rid}")
    if not isinstance(region.get("country"), str) or not COUNTRY.match(region["country"]):
        raise ManifestError(f"Bad country in region {rid}")
    if not isinstance(region.get("build"), str) or not BUILD.match(region["build"]):
        raise ManifestError(f"Bad build in region {rid}")
    size = region.get("bytes")
    if not isinstance(size, int) or isinstance(size, bool) or not 0 < size <= MAX_REGION_BYTES:
        raise ManifestError(f"Bad size in region {rid}")
    if not isinstance(region.get("sha256"), str) or not SHA256_HEX.match(region["sha256"]):
        raise ManifestError(f"Bad SHA-256 in region {rid}")
    zoom = region.get("maxzoom")
    if not isinstance(zoom, int) or isinstance(zoom, bool) or not 0 <= zoom <= MAX_ZOOM:
        raise ManifestError(f"Bad zoom in region {rid}")
    if region.get("path") != f"regions/{rid}/{region['build']}.pmtiles":
        raise ManifestError(f"Bad path in region {rid}")
    bbox = region.get("bbox")
    if not (isinstance(bbox, list) and len(bbox) == 4 and all(isinstance(v, (int, float)) for v in bbox)):
        raise ManifestError(f"Bad bounds in region {rid}")
    west, south, east, north = bbox
    if not (-180 <= west <= east <= 180 and -90 <= south <= north <= 90):
        raise ManifestError(f"Bounds of region {rid} are outside the world")
    polygon = region.get("polygon")
    if not isinstance(polygon, list) or not polygon or len(polygon) > MAX_RINGS:
        raise ManifestError(f"Bad outline in region {rid}")
    points = 0
    for ring in polygon:
        if not isinstance(ring, list) or len(ring) < 4 or ring[0] != ring[-1]:
            raise ManifestError(f"A ring of region {rid} is not closed")
        points += len(ring)
        if points > MAX_POINTS_PER_REGION:
            raise ManifestError(f"The outline of region {rid} is too large")
        for point in ring:
            if not (isinstance(point, list) and len(point) == 2):
                raise ManifestError(f"Bad point in region {rid}")
            lon, lat = point
            if not (west <= lon <= east and south <= lat <= north):
                raise ManifestError(f"A point of region {rid} is outside its bounds")


def sign_manifest(seed: bytes, manifest_bytes: bytes) -> bytes:
    """The raw 64-byte signature that goes in `manifest.json.sig`."""
    return ed25519.sign(seed, manifest_bytes)


def verify_manifest(public: bytes, manifest_bytes: bytes, signature: bytes) -> bool:
    return ed25519.verify(public, manifest_bytes, signature)


def write_signed(directory: Path, document: dict[str, Any], seed: bytes) -> tuple[Path, Path]:
    """Writes `manifest.json` and `manifest.json.sig` into [directory]."""
    directory.mkdir(parents=True, exist_ok=True)
    data = canonical_bytes(document)
    manifest_path = directory / "manifest.json"
    signature_path = directory / "manifest.json.sig"
    manifest_path.write_bytes(data)
    signature_path.write_bytes(sign_manifest(seed, data))
    return manifest_path, signature_path

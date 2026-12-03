"""Builds the region files and the signed manifest for the host. Run it on the build machine.

Commands (run from `tools/mapdata`, Python 3.10 or newer, no third-party package):

    python -m mapdata keygen --out signing-seed.hex
        Makes a new Ed25519 key. The seed file stays on the build machine, never in a repository.
        Prints the public key as base64 text, which goes in the app asset `regions/manifest_key.txt`.

    python -m mapdata build --planet planet.pmtiles --admin0 ne_10m_admin_0_countries.geojson
            --admin1 ne_10m_admin_1_states_provinces.geojson --build 20261201 --key signing-seed.hex
            --out site [--only in-karnataka,lu] [--budget-mb 500] [--dry-run] [--reuse]
        Cuts one file for each region with `pmtiles extract` (go-pmtiles) and writes the host tree
        `site/v1/...` with the signed manifest. `--dry-run` only lists the regions. A region over
        the size budget at zoom 15 is cut again at zoom 14.

    python -m mapdata verify --site site/v1 --public <base64 public key>
        Checks the manifest signature and the size and SHA-256 of every region file.

Monthly cadence: this is a host job. The app has no timer for it. Region sizes are measured by the build
and written to `site/build-report.json` (not served), so the size budget is set from real numbers.
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import subprocess
import sys
from pathlib import Path
from typing import Callable, Sequence

from . import ed25519, geometry
from .manifest import (
    MAX_ZOOM,
    ManifestError,
    RegionEntry,
    build_manifest,
    canonical_bytes,
    file_sha256,
    validate,
    verify_manifest,
    write_signed,
)
from .regions import RegionDef, plan_regions

DEFAULT_BUDGET_BYTES = 500 * 1024 * 1024
FALLBACK_ZOOM = 14

# Runs one extract: (planet, region outline file, output file, max zoom). Tests give a fake.
Extractor = Callable[[Path, Path, Path, int], None]


def pmtiles_extractor(binary: str = "pmtiles") -> Extractor:
    """The go-pmtiles `extract` command. The arguments are a list, never a shell string."""

    def run(planet: Path, region_file: Path, output: Path, max_zoom: int) -> None:
        output.parent.mkdir(parents=True, exist_ok=True)
        command = [binary, "extract", str(planet), str(output), f"--region={region_file}", f"--maxzoom={max_zoom}"]
        subprocess.run(command, check=True)

    return run


def region_geojson(region: RegionDef) -> dict:
    """The outline as a GeoJSON MultiPolygon feature, the input of `pmtiles extract --region`."""
    return {
        "type": "Feature",
        "properties": {"id": region.id},
        "geometry": {
            "type": "MultiPolygon",
            "coordinates": [[[[lon, lat] for lon, lat in ring]] for ring in region.rings],
        },
    }


def build_region(
    region: RegionDef,
    planet: Path,
    site: Path,
    work: Path,
    build: str,
    extract: Extractor,
    budget_bytes: int,
    reuse: bool,
) -> tuple[RegionEntry, dict]:
    """Cuts one region and measures it. Returns the manifest entry and a line for the report."""
    target = site / "v1" / "regions" / region.id / f"{build}.pmtiles"
    outline_file = work / f"{region.id}.geojson"
    outline_file.parent.mkdir(parents=True, exist_ok=True)
    outline_file.write_text(json.dumps(region_geojson(region), separators=(",", ":")), encoding="utf-8")

    zoom = MAX_ZOOM
    attempts: list[dict] = []
    while True:
        if not (reuse and target.is_file() and zoom == MAX_ZOOM):
            if target.exists():
                target.unlink()
            extract(planet, outline_file, target, zoom)
        size, digest = file_sha256(target)
        attempts.append({"maxzoom": zoom, "bytes": size})
        if size <= budget_bytes or zoom <= FALLBACK_ZOOM:
            break
        zoom = FALLBACK_ZOOM
        reuse = False
    entry = RegionEntry(
        id=region.id,
        name=region.name,
        country=region.country,
        bbox=region.bbox,
        polygon=region.rings,
        bytes=size,
        sha256=digest,
        build=build,
        maxzoom=zoom,
    )
    line = {
        "id": region.id,
        "bytes": size,
        "maxzoom": zoom,
        "area_km2": round(region.area_km2),
        "over_budget": size > budget_bytes,
        "attempts": attempts,
    }
    return entry, line


def run_build(
    planet: Path,
    admin0: Path,
    admin1: Path,
    build: str,
    seed: bytes,
    out: Path,
    extract: Extractor,
    only: Sequence[str] = (),
    budget_bytes: int = DEFAULT_BUDGET_BYTES,
    dry_run: bool = False,
    reuse: bool = False,
) -> dict:
    """The whole build. Returns the report."""
    regions = plan_regions(admin0, admin1)
    if only:
        wanted = set(only)
        unknown = wanted - {r.id for r in regions}
        if unknown:
            raise ManifestError(f"Unknown region ids: {', '.join(sorted(unknown))}")
        regions = [r for r in regions if r.id in wanted]
    report: dict = {"build": build, "budget_bytes": budget_bytes, "regions": []}
    if dry_run:
        report["regions"] = [{"id": r.id, "area_km2": round(r.area_km2)} for r in regions]
        return report
    work = out / "work"
    entries: list[RegionEntry] = []
    for region in regions:
        entry, line = build_region(region, planet, out, work, build, extract, budget_bytes, reuse)
        entries.append(entry)
        report["regions"].append(line)
    document = build_manifest(build, entries)
    write_signed(out / "v1", document, seed)
    (out / "build-report.json").write_text(json.dumps(report, indent=2, sort_keys=True), encoding="utf-8")
    return report


def read_seed(path: Path) -> bytes:
    seed = bytes.fromhex(path.read_text(encoding="ascii").strip())
    if len(seed) != ed25519.SEED_BYTES:
        raise ManifestError("The seed file holds 64 hex digits")
    return seed


def verify_site(site: Path, public_spki_b64: str) -> list[str]:
    """Problems found in a host tree. Empty when the tree is good."""
    problems: list[str] = []
    spki = base64.b64decode(public_spki_b64)
    public = spki[-ed25519.PUBLIC_BYTES:]
    manifest_bytes = (site / "manifest.json").read_bytes()
    signature = (site / "manifest.json.sig").read_bytes()
    if not verify_manifest(public, manifest_bytes, signature):
        problems.append("The manifest signature does not match")
    document = json.loads(manifest_bytes)
    try:
        validate(document)
    except ManifestError as error:
        problems.append(str(error))
    if canonical_bytes(document) != manifest_bytes:
        problems.append("The manifest is not in canonical form")
    for region in document.get("regions", []):
        path = site / region["path"]
        if not path.is_file():
            problems.append(f"{region['id']}: file is missing")
            continue
        size, digest = file_sha256(path)
        if size != region["bytes"] or digest != region["sha256"]:
            problems.append(f"{region['id']}: size or SHA-256 does not match")
    return problems


def _parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(prog="mapdata")
    sub = parser.add_subparsers(dest="command", required=True)

    keygen = sub.add_parser("keygen")
    keygen.add_argument("--out", type=Path, required=True)

    build = sub.add_parser("build")
    build.add_argument("--planet", type=Path, required=True)
    build.add_argument("--admin0", type=Path, required=True)
    build.add_argument("--admin1", type=Path, required=True)
    build.add_argument("--build", required=True, help="Build id: digits, for example 20261201")
    build.add_argument("--key", type=Path, required=True)
    build.add_argument("--out", type=Path, required=True)
    build.add_argument("--only", default="")
    build.add_argument("--budget-mb", type=int, default=DEFAULT_BUDGET_BYTES // (1024 * 1024))
    build.add_argument("--pmtiles-bin", default="pmtiles")
    build.add_argument("--dry-run", action="store_true")
    build.add_argument("--reuse", action="store_true")

    verify = sub.add_parser("verify")
    verify.add_argument("--site", type=Path, required=True)
    verify.add_argument("--public", required=True)
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    args = _parser().parse_args(argv)
    if args.command == "keygen":
        seed = os.urandom(ed25519.SEED_BYTES)
        fd = os.open(args.out, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "w", encoding="ascii") as handle:
            handle.write(seed.hex() + "\n")
        print(base64.b64encode(ed25519.public_key_spki(ed25519.public_key(seed))).decode("ascii"))
        return 0
    if args.command == "build":
        report = run_build(
            planet=args.planet,
            admin0=args.admin0,
            admin1=args.admin1,
            build=args.build,
            seed=read_seed(args.key),
            out=args.out,
            extract=pmtiles_extractor(args.pmtiles_bin),
            only=[x for x in args.only.split(",") if x],
            budget_bytes=args.budget_mb * 1024 * 1024,
            dry_run=args.dry_run,
            reuse=args.reuse,
        )
        print(json.dumps(report, indent=2, sort_keys=True))
        return 0
    problems = verify_site(args.site, args.public)
    for problem in problems:
        print(problem, file=sys.stderr)
    return 1 if problems else 0


if __name__ == "__main__":
    raise SystemExit(main())

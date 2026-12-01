#!/usr/bin/env python3
"""Finds and runs the cargo-fuzz targets of the root bridge.

Fuzz folders live in two places:
  bridge/fuzz            fuzz targets of the whole bridge (optional)
  bridge/crates/*/fuzz   fuzz targets of one crate, outside the bridge workspace

Subcommands:
  discover   Prints every fuzz target found, one line each, then the total. With
             --github-output it also writes these step outputs:
               has_targets  "true" or "false"
               dirs         JSON list of the fuzz folders
               targets      JSON list of {"dir", "project", "target", "id"} objects
             No fuzz folder at all prints "no targets" and passes.
  smoke      For one fuzz folder: checks that `cargo fuzz list` names the same targets
             as its Cargo.toml, then runs every target for --seconds. Every target runs,
             also after a failure; the exit code is 1 when any target failed.

A fuzz folder without a Cargo.toml, a Cargo.toml that cannot be read, a fuzz folder
without targets, a target whose source file is missing, and a name used twice in one
folder are layout errors: the script prints each one and exits with code 1.

Standard library only (Python 3.11 or later for tomllib).
"""
from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import tomllib
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Sequence

BRIDGE = "bridge"
TOOLCHAIN = "+nightly"
ID_UNSAFE = re.compile(r"[^A-Za-z0-9_.-]")


class LayoutError(Exception):
    """A fuzz folder that does not have the expected layout."""


@dataclass(frozen=True)
class Target:
    dir: str
    """The fuzz folder, relative to the repository root, with forward slashes."""

    project: str
    """The folder that holds the fuzz folder. cargo-fuzz runs from here."""

    target: str
    """The fuzz target name, the [[bin]] name in the fuzz Cargo.toml."""

    @property
    def id(self) -> str:
        """A name that is unique across folders, for artefact and cache keys."""
        owner = Path(self.project).name
        return ID_UNSAFE.sub("_", f"{owner}-{self.target}")

    def as_json(self) -> dict[str, str]:
        return {"dir": self.dir, "project": self.project, "target": self.target, "id": self.id}


def fuzz_dirs(root: Path) -> list[Path]:
    """The fuzz folders under [root], in a fixed order: bridge/fuzz first, then each crate."""
    bridge = root / BRIDGE
    if not bridge.is_dir():
        return []
    found: list[Path] = []
    if (bridge / "fuzz").is_dir():
        found.append(bridge / "fuzz")
    crates = bridge / "crates"
    if crates.is_dir():
        found.extend(sorted(p for p in crates.glob("*/fuzz") if p.is_dir()))
    return found


def manifest_targets(fuzz_dir: Path) -> list[str]:
    """The [[bin]] names in the Cargo.toml of [fuzz_dir]. Raises LayoutError for a bad layout."""
    manifest = fuzz_dir / "Cargo.toml"
    if not manifest.is_file():
        raise LayoutError(f"{fuzz_dir.as_posix()} exists but has no Cargo.toml")
    try:
        data = tomllib.loads(manifest.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, tomllib.TOMLDecodeError) as error:
        raise LayoutError(f"{manifest.as_posix()} cannot be read: {error}") from error
    bins = data.get("bin", [])
    if not isinstance(bins, list):
        raise LayoutError(f"{manifest.as_posix()}: [[bin]] is not a list of tables")
    names: list[str] = []
    for entry in bins:
        if not isinstance(entry, dict) or not isinstance(entry.get("name"), str) or not entry["name"]:
            raise LayoutError(f"{manifest.as_posix()}: a [[bin]] entry has no name")
        name = entry["name"]
        if name in names:
            raise LayoutError(f"{manifest.as_posix()}: fuzz target {name} is named twice")
        path = entry.get("path", f"fuzz_targets/{name}.rs")
        if not isinstance(path, str) or not (fuzz_dir / path).is_file():
            raise LayoutError(f"{manifest.as_posix()}: the source of fuzz target {name} is missing")
        names.append(name)
    if not names:
        raise LayoutError(f"{fuzz_dir.as_posix()} has a Cargo.toml but no fuzz targets")
    return names


def discover(root: Path) -> tuple[list[Target], list[str]]:
    """Every fuzz target under [root], and the layout errors found."""
    targets: list[Target] = []
    errors: list[str] = []
    for fuzz_dir in fuzz_dirs(root):
        relative = fuzz_dir.relative_to(root)
        try:
            names = manifest_targets(fuzz_dir)
        except LayoutError as error:
            errors.append(str(error).replace(fuzz_dir.as_posix(), relative.as_posix()))
            continue
        targets.extend(Target(relative.as_posix(), relative.parent.as_posix(), name) for name in names)
    return targets, errors


Runner = Callable[[Sequence[str], Path, bool], "subprocess.CompletedProcess[str]"]


def run_command(command: Sequence[str], cwd: Path, capture: bool) -> "subprocess.CompletedProcess[str]":
    """Runs [command] in [cwd]. With [capture] the output is returned, else it goes to the log."""
    return subprocess.run(list(command), cwd=cwd, text=True, capture_output=capture, check=False)


def smoke(root: Path, fuzz_dir: Path, seconds: int, runner: Runner = run_command) -> int:
    """Runs every target of [fuzz_dir] for [seconds]. Returns the exit code."""
    try:
        expected = manifest_targets(root / fuzz_dir)
    except LayoutError as error:
        print(f"::error::{error}")
        return 1
    project = (root / fuzz_dir).parent
    listed = runner(["cargo", TOOLCHAIN, "fuzz", "list"], project, True)
    if listed.returncode != 0:
        print(f"::error::cargo fuzz list failed in {project.as_posix()}")
        if listed.stderr:
            print(listed.stderr)
        return 1
    names = [line.strip() for line in (listed.stdout or "").splitlines() if line.strip()]
    if sorted(names) != sorted(expected):
        print(f"::error::cargo fuzz list names {sorted(names)}, Cargo.toml names {sorted(expected)}")
        return 1
    failed: list[str] = []
    for name in expected:
        print(f"::group::fuzz {fuzz_dir.as_posix()} {name}")
        result = runner(
            ["cargo", TOOLCHAIN, "fuzz", "run", name, "--", f"-max_total_time={seconds}"],
            project,
            False,
        )
        print("::endgroup::")
        if result.returncode != 0:
            print(f"::error::fuzz target {name} in {fuzz_dir.as_posix()} failed with code {result.returncode}")
            failed.append(name)
    print(f"{len(expected) - len(failed)} of {len(expected)} fuzz targets passed in {fuzz_dir.as_posix()}")
    return 1 if failed else 0


def write_outputs(path: str, targets: list[Target]) -> None:
    dirs = sorted({t.dir for t in targets})
    with open(path, "a", encoding="utf-8") as out:
        out.write(f"has_targets={'true' if targets else 'false'}\n")
        out.write(f"dirs={json.dumps(dirs, separators=(',', ':'))}\n")
        out.write(f"targets={json.dumps([t.as_json() for t in targets], separators=(',', ':'))}\n")


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--root", type=Path, default=Path.cwd(), help="repository root (default: current folder)")
    commands = parser.add_subparsers(dest="command", required=True)
    found = commands.add_parser("discover", help="print every fuzz target")
    found.add_argument("--github-output", action="store_true", help="also write the step outputs")
    run = commands.add_parser("smoke", help="run every target of one fuzz folder")
    run.add_argument("--dir", type=Path, required=True, help="the fuzz folder, relative to the root")
    run.add_argument("--seconds", type=int, default=60)
    args = parser.parse_args(argv)
    root = args.root.resolve()

    if args.command == "discover":
        targets, errors = discover(root)
        for target in targets:
            print(f"fuzz target: {target.dir} {target.target}")
        for error in errors:
            print(f"::error::{error}")
        if not targets and not errors:
            print("no targets")
        else:
            print(f"{len(targets)} fuzz targets in {len({t.dir for t in targets})} folders")
        if args.github_output:
            output = os.environ.get("GITHUB_OUTPUT")
            if not output:
                print("::error::GITHUB_OUTPUT is not set")
                return 1
            write_outputs(output, targets)
        return 1 if errors else 0

    if args.seconds < 1:
        print("::error::--seconds must be 1 or more")
        return 1
    if args.dir.is_absolute() or ".." in args.dir.parts:
        print("::error::--dir must be a path inside the repository")
        return 1
    return smoke(root, args.dir, args.seconds)


if __name__ == "__main__":
    sys.exit(main())

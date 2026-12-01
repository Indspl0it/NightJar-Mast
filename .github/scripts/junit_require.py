#!/usr/bin/env python3
"""Checks that named tests ran and passed in a folder of JUnit XML reports.

A test that uses an assumption is reported as skipped when its input is absent (for
example the release APK or the nightly results). Gradle counts a skipped test as a
pass, so a CI step that must not pass without its input calls this script after Gradle.

Usage:
  junit_require.py --reports DIR --case "CLASS#TEST NAME" [--case ...]

For each case, the reports must hold at least one test case with that class name and
test name, and no copy of it may be skipped, failed or in error. Exit code 0 means
every case passed, 1 means at least one did not (each problem is printed).

Standard library only. The reports are files that the build wrote in this job.
"""
from __future__ import annotations

import argparse
import sys
import xml.etree.ElementTree as ElementTree
from dataclasses import dataclass
from pathlib import Path
from typing import Sequence

MAX_FILES = 5_000
MAX_FILE_BYTES = 32 * 1024 * 1024


@dataclass(frozen=True)
class Case:
    class_name: str
    name: str
    skipped: bool
    failed: bool


def read_cases(reports: Path) -> tuple[list[Case], list[str]]:
    """The test cases in the XML files under [reports], and the files that cannot be read."""
    cases: list[Case] = []
    unreadable: list[str] = []
    files = sorted(p for p in reports.rglob("*.xml") if p.is_file())[:MAX_FILES]
    for path in files:
        try:
            if path.stat().st_size > MAX_FILE_BYTES:
                unreadable.append(f"{path}: larger than {MAX_FILE_BYTES} bytes")
                continue
            root = ElementTree.parse(path).getroot()
        except (OSError, ElementTree.ParseError) as error:
            unreadable.append(f"{path}: {error}")
            continue
        for element in root.iter("testcase"):
            children = {child.tag for child in element}
            cases.append(
                Case(
                    class_name=element.get("classname", ""),
                    name=element.get("name", ""),
                    skipped="skipped" in children,
                    failed="failure" in children or "error" in children,
                )
            )
    return cases, unreadable


def problems(cases: list[Case], unreadable: list[str], required: list[tuple[str, str]]) -> list[str]:
    """Every reason why the [required] cases did not all pass."""
    found = [f"unreadable report {entry}" for entry in unreadable]
    for class_name, name in required:
        matches = [c for c in cases if c.class_name == class_name and c.name == name]
        label = f"{class_name}#{name}"
        if not matches:
            found.append(f"{label} did not run")
        elif any(c.failed for c in matches):
            found.append(f"{label} failed")
        elif any(c.skipped for c in matches):
            found.append(f"{label} was skipped: its input is missing, so the check did not decide")
    return found


def parse_case(text: str) -> tuple[str, str]:
    class_name, separator, name = text.partition("#")
    if not separator or not class_name or not name:
        raise argparse.ArgumentTypeError(f"not CLASS#TEST NAME: {text!r}")
    return class_name, name


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--reports", type=Path, required=True, help="folder of JUnit XML reports")
    parser.add_argument("--case", type=parse_case, action="append", required=True, help="CLASS#TEST NAME")
    args = parser.parse_args(argv)
    if not args.reports.is_dir():
        print(f"::error::{args.reports} is not a folder: no test reports")
        return 1
    cases, unreadable = read_cases(args.reports)
    found = problems(cases, unreadable, args.case)
    for problem in found:
        print(f"::error::{problem}")
    if found:
        return 1
    for class_name, name in args.case:
        print(f"passed: {class_name}#{name}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

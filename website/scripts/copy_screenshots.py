"""Copy the documentation screenshots from the app build to the website.

Each UI module has a ``DocsScreenshotTest`` class. Under the Roborazzi record task, it writes PNG files to
``<module>/build/outputs/docs-screens/``. This script collects the PNG files of every module (``app`` and
``ui/*``), copies them to ``website/src/assets/screens/``, and deletes the PNG files in that folder that no
module wrote.

The script stops and copies nothing when:

* no module has images (the record task did not run),
* two modules wrote an image with the same name,
* an image name is not lower-case words joined by hyphens (``status-alert.png``).

Usage, from the repository root:

    ./gradlew <module>:recordRoborazziDebug --tests "*DocsScreenshotTest"
    python website/scripts/copy_screenshots.py [--dry-run]
"""

from __future__ import annotations

import argparse
import re
import shutil
import sys
from pathlib import Path
from typing import Sequence

OUTPUT = Path("build") / "outputs" / "docs-screens"
TARGET = Path("website") / "src" / "assets" / "screens"
# Module folders below the repository root that can hold documentation images.
MODULE_PATTERNS = ("app", "ui/*")
NAME = re.compile(r"[a-z0-9]+(?:-[a-z0-9]+)*\.png")


def default_root() -> Path:
    return Path(__file__).resolve().parents[2]


def collect(root: Path) -> tuple[dict[str, Path], list[str]]:
    """Return the images by file name, and the problems that block the copy."""
    images: dict[str, Path] = {}
    problems: list[str] = []
    for pattern in MODULE_PATTERNS:
        for module in sorted(root.glob(pattern)):
            folder = module / OUTPUT
            if not folder.is_dir():
                continue
            for image in sorted(folder.glob("*.png")):
                if not image.is_file():
                    continue
                if not NAME.fullmatch(image.name):
                    problems.append(f"{rel(image, root)}: name must be lower-case words joined by hyphens")
                    continue
                first = images.get(image.name)
                if first is not None:
                    problems.append(f"{image.name}: written by {rel(first, root)} and {rel(image, root)}")
                    continue
                images[image.name] = image
    return images, problems


def rel(path: Path, root: Path) -> str:
    try:
        return path.relative_to(root).as_posix()
    except ValueError:
        return path.as_posix()


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Copy the documentation screenshots to the website.")
    parser.add_argument("--root", type=Path, default=None, help="repository root (default: found from this file)")
    parser.add_argument("--dry-run", action="store_true", help="print the changes without making them")
    args = parser.parse_args(argv)

    root = (args.root or default_root()).resolve()
    images, problems = collect(root)
    if problems:
        for problem in problems:
            print(f"error: {problem}", file=sys.stderr)
        print("Nothing copied.", file=sys.stderr)
        return 2
    if not images:
        print(f"No images in {'/'.join(MODULE_PATTERNS)} under {OUTPUT.as_posix()}. Run the record task first.",
              file=sys.stderr)
        return 1

    target = root / TARGET
    stale = sorted(old for old in target.glob("*.png") if old.name not in images) if target.is_dir() else []
    prefix = "Would delete" if args.dry_run else "Deleted"
    for old in stale:
        if not args.dry_run:
            old.unlink()
        print(f"{prefix} {old.name}")

    if not args.dry_run:
        target.mkdir(parents=True, exist_ok=True)
    changed = 0
    for name, image in sorted(images.items()):
        destination = target / name
        if destination.is_file() and destination.read_bytes() == image.read_bytes():
            continue
        changed += 1
        if not args.dry_run:
            shutil.copy2(image, destination)
        print(f"{'Would copy' if args.dry_run else 'Copied'} {rel(image, root)}")
    print(f"{len(images)} images, {changed} changed, {len(stale)} deleted: {TARGET.as_posix()}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

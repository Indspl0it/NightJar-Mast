#!/usr/bin/env python3
"""Cut the empty bottom of the tall documentation screenshots.

A tall screenshot ("<name>-whole.png") is recorded in a window of a fixed height, so the image holds the
screen content and then empty background down to the window end. This script cuts each image of
``website/src/assets/screens/`` after its last row that differs from the background, and keeps a margin.
An image that is one phone screen high or lower stays as it is. A second run changes nothing.

Usage, from the repository root, after ``copy_screenshots.py``:

    python website/scripts/trim_screenshots.py [--dry-run]

It needs the Pillow package.
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path
from typing import Sequence

TARGET = Path("website") / "src" / "assets" / "screens"
# One phone screen of the design size at xxhdpi. A lower image is never cut, and no image is cut below it.
PHONE_HEIGHT = 2532
# Rows of background that stay under the content.
MARGIN = 72
# A channel difference up to this value counts as background (PNG encoders keep exact values, this is for safety).
TOLERANCE = 2


def content_bottom(image) -> int:
    """Return the index after the last row that holds something other than the background of the last row."""
    rgb = image.convert("RGB")
    width, height = rgb.size
    background = rgb.getpixel((width // 2, height - 1))
    pixels = rgb.load()
    step = max(1, width // 195)
    for y in range(height - 1, -1, -1):
        for x in range(0, width, step):
            pixel = pixels[x, y]
            if any(abs(pixel[c] - background[c]) > TOLERANCE for c in range(3)):
                return y + 1
    return 0


def new_height(image) -> int | None:
    """Return the height to cut the image to, or None when the image stays."""
    height = image.size[1]
    if height <= PHONE_HEIGHT:
        return None
    wanted = max(PHONE_HEIGHT, min(height, content_bottom(image) + MARGIN))
    return wanted if wanted < height else None


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Cut the empty bottom of the tall documentation screenshots.")
    parser.add_argument("--root", type=Path, default=None, help="repository root (default: found from this file)")
    parser.add_argument("--dry-run", action="store_true", help="print the changes without making them")
    args = parser.parse_args(argv)
    try:
        from PIL import Image
    except ImportError:
        print("error: the Pillow package is missing. Install it with: python -m pip install Pillow", file=sys.stderr)
        return 2

    root = (args.root or Path(__file__).resolve().parents[2]).resolve()
    target = root / TARGET
    if not target.is_dir():
        print(f"error: {TARGET.as_posix()} is missing.", file=sys.stderr)
        return 1
    cut = 0
    for path in sorted(target.glob("*.png")):
        with Image.open(path) as image:
            image.load()
            height = new_height(image)
            if height is None:
                continue
            cut += 1
            print(f"{'Would cut' if args.dry_run else 'Cut'} {path.name}: {image.size[1]} to {height} rows")
            if not args.dry_run:
                image.crop((0, 0, image.size[0], height)).save(path, optimize=True)
    print(f"{cut} images cut: {TARGET.as_posix()}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

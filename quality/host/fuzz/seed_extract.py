#!/usr/bin/env python3
"""Seed corpus extractor for the bridge fuzz targets. Standard library only.

It reads quality/fuzz-corpus/recipes.json, cuts inputs from the scrubbed captures and golden
frames that each recipe names, zeroes identifier-shaped bytes, and writes one file per seed to
quality/fuzz-corpus/<target>/<sha256 prefix>.bin. The output is deterministic: the same sources
give the same files.

Subcommands:
    extract   Write the seeds. Files of a target that no recipe gives any more are listed, never
              deleted (remove them by hand with git rm).
    check     Extract in memory and compare with the committed files. Fails when a file is
              missing or different, or when a target has fewer real seeds than its minimum.

Source kinds in a recipe:
    hdlc       a file of 0x7E-separated HDLC frames (QMDL, mask config). Each frame is unescaped
               and its CRC removed. Option group: frames per seed, joined with 0x7E.
    hexconst   Rust `const NAME: &str = "<hex>";` lines in a test source.
    qmi        "frame <name> <hex>" lines of the QMI golden file. Option tlv_values: one seed per
               TLV value, with each selector byte in tlv_selectors put before it.
    lines      a text file cut into windows of `window` lines, with the first `keep_head` lines
               put before each window.
    whole      the whole file, optionally with prefix. Option truncations: also the first N
               bytes for N in the list.
    literal    seeds written in the recipe (hex or text), for inputs that the device gives as
               short fixed values. They do not count as real seeds.

Options for every kind: prefix (hex bytes put before each seed) and echo_prefix (seed = 0x00,
the first byte, the input: the selector/echo/reply layout of the DIAG reply target).

Identifier zeroing (on unless a source sets "scrub": false or "scrub_bcd": false, each with a
"scrub_reason"): a run of 10 or more
ASCII digits becomes zero bytes (ASCII '0' in text sources), and a run of 7 or more bytes whose
nibbles are all decimal digits (BCD, 14 or more digits: the size of an IMSI, IMEI or ICCID)
becomes zero bytes. A run of only 0x00 bytes is left as it is.

Exit codes: 0 success, 1 check failed, 2 bad recipe or unreadable source.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable, Sequence

REPO = Path(__file__).resolve().parents[3]
CORPUS = REPO / "quality" / "fuzz-corpus"
RECIPES = CORPUS / "recipes.json"

HDLC_FLAG = 0x7E
HDLC_ESCAPE = 0x7D
HDLC_XOR = 0x20

MAX_SEED_BYTES = 64 * 1024
MAX_SEEDS_PER_TARGET = 400
MAX_SOURCE_BYTES = 16 * 1024 * 1024
DEFAULT_MIN_REAL = 20

ASCII_RUN = re.compile(rb"[0-9]{10,}")


class RecipeError(ValueError):
    """The recipe file or a source is not usable."""


@dataclass(frozen=True)
class Seed:
    data: bytes
    real: bool  # cut from a capture or golden file in the repository, not written in the recipe

    @property
    def name(self) -> str:
        return hashlib.sha256(self.data).hexdigest()[:16] + ".bin"


# ---------------------------------------------------------------------------------------------
# Identifier zeroing


def _bcd_byte(value: int) -> bool:
    return (value & 0x0F) <= 9 and (value >> 4) <= 9


def scrub(data: bytes, text: bool = False, bcd: bool = True) -> tuple[bytes, int]:
    """Zero identifier-shaped runs. Returns the new bytes and the number of bytes changed."""
    out = bytearray(data)
    changed = 0
    for match in ASCII_RUN.finditer(data):
        fill = ord("0") if text else 0
        for index in range(match.start(), match.end()):
            if out[index] != fill:
                out[index] = fill
                changed += 1
    if bcd and not text:
        start = None
        for index in range(len(out) + 1):
            inside = index < len(out) and _bcd_byte(out[index])
            if inside and start is None:
                start = index
            elif not inside and start is not None:
                run = out[start:index]
                # ASCII digits and spaces (0x20 to 0x39) are also BCD-shaped. Plain text is
                # handled by the ASCII rule above, so a run of only such bytes stays.
                ascii_text = all(0x20 <= value <= 0x39 for value in run)
                if len(run) >= 7 and any(run) and not ascii_text:
                    for zero_at in range(start, index):
                        if out[zero_at]:
                            changed += 1
                        out[zero_at] = 0
                start = None
    return bytes(out), changed


# ---------------------------------------------------------------------------------------------
# Source readers


def hdlc_frames(data: bytes) -> list[bytes]:
    """Unescaped HDLC frames without the 2-byte CRC. Empty and too-short frames are skipped."""
    frames = []
    for chunk in data.split(bytes([HDLC_FLAG])):
        if not chunk:
            continue
        payload = bytearray()
        escape = False
        broken = False
        for byte in chunk:
            if escape:
                payload.append(byte ^ HDLC_XOR)
                escape = False
            elif byte == HDLC_ESCAPE:
                escape = True
            else:
                payload.append(byte)
        if escape:
            broken = True
        if broken or len(payload) < 3:
            continue
        frames.append(bytes(payload[:-2]))
    return frames


HEX_CONST = re.compile(r'const\s+[A-Z0-9_]+\s*:\s*&str\s*=\s*"([0-9a-fA-F]+)"\s*;')


def hex_consts(text: str) -> list[bytes]:
    out = []
    for match in HEX_CONST.finditer(text):
        value = match.group(1)
        if len(value) % 2 == 0:
            out.append(bytes.fromhex(value))
    return out


def qmi_frames(text: str) -> list[bytes]:
    out = []
    for line in text.splitlines():
        parts = line.split()
        if len(parts) == 3 and parts[0] == "frame" and re.fullmatch(r"(?:[0-9a-fA-F]{2})+", parts[2]):
            out.append(bytes.fromhex(parts[2]))
    return out


def qmi_tlv_values(frame: bytes) -> list[bytes]:
    """TLV values of one QMI message (header: 1 type, 2 txn, 2 msg id, 2 length). Bounded."""
    values = []
    if len(frame) < 7:
        return values
    area_len = int.from_bytes(frame[5:7], "little")
    area = frame[7:7 + area_len]
    offset = 0
    while offset + 3 <= len(area) and len(values) < 64:
        length = int.from_bytes(area[offset + 1:offset + 3], "little")
        value = area[offset + 3:offset + 3 + length]
        if len(value) != length:
            break
        values.append(value)
        offset += 3 + length
    return values


def read_source(path: Path) -> bytes:
    if not path.is_file():
        raise RecipeError(f"source {path} does not exist")
    if path.stat().st_size > MAX_SOURCE_BYTES:
        raise RecipeError(f"source {path} is larger than {MAX_SOURCE_BYTES} bytes")
    return path.read_bytes()


def _hex_bytes(value: str, what: str) -> bytes:
    if not re.fullmatch(r"(?:[0-9a-fA-F]{2})*", value or ""):
        raise RecipeError(f"{what} is not hex")
    return bytes.fromhex(value or "")


def seeds_from_source(source: dict, repo: Path) -> tuple[list[Seed], int]:
    """Seeds of one recipe source, and the number of bytes zeroed."""
    kind = source.get("kind")
    use_scrub = source.get("scrub", True)
    # Literal seeds are written by hand in the recipe, so only the ASCII rule applies to them:
    # the BCD rule would zero their magic numbers and small fields.
    use_bcd = source.get("scrub_bcd", kind != "literal")
    if (use_scrub is False or (use_bcd is False and kind != "literal")) and not source.get("scrub_reason"):
        raise RecipeError(f"source {source.get('path')}: turning zeroing off needs a scrub_reason")
    prefix = _hex_bytes(source.get("prefix", ""), "prefix")
    raw: list[bytes] = []
    text = False
    if kind == "literal":
        for item in source.get("hex", []):
            raw.append(_hex_bytes(item, "literal hex"))
        for item in source.get("text", []):
            raw.append(item.encode("utf-8"))
        real = False
    else:
        real = True
        path_text = source.get("path")
        if not isinstance(path_text, str) or ".." in Path(path_text).parts:
            raise RecipeError(f"source path {path_text!r} must be a path inside the repository")
        data = read_source(repo / path_text)
        if kind == "hdlc":
            frames = hdlc_frames(data)
            group = int(source.get("group", 1))
            if group < 1:
                raise RecipeError("group must be 1 or more")
            raw = [bytes([HDLC_FLAG]).join(frames[i:i + group]) for i in range(0, len(frames), group)]
        elif kind == "hexconst":
            raw = hex_consts(data.decode("utf-8", errors="replace"))
        elif kind == "qmi":
            frames = qmi_frames(data.decode("utf-8", errors="replace"))
            if source.get("tlv_values"):
                selectors = [int(s) for s in source.get("tlv_selectors", [0])]
                raw = [bytes([sel & 0xFF]) + value for frame in frames for value in qmi_tlv_values(frame)
                       for sel in selectors]
            else:
                raw = frames
        elif kind == "lines":
            text = True
            lines = data.decode("utf-8", errors="replace").splitlines(keepends=True)
            head = int(source.get("keep_head", 0))
            window = int(source.get("window", 10))
            if head < 0 or window < 1:
                raise RecipeError("keep_head must be 0 or more and window 1 or more")
            body = lines[head:]
            raw = ["".join(lines[:head] + body[i:i + window]).encode("utf-8")
                   for i in range(0, len(body), window)]
        elif kind == "whole":
            text = bool(source.get("text", False))
            raw = [data] + [data[:n] for n in source.get("truncations", []) if 0 < int(n) < len(data)]
        else:
            raise RecipeError(f"unknown source kind {kind!r}")
    if source.get("echo_prefix"):
        # Selector 0 means a 1-byte echo: the reply's first byte, then the reply itself.
        raw = [b"\x00" + item[:1] + item for item in raw if item]
    seeds = []
    zeroed = 0
    for item in raw:
        data_out = prefix + item
        if use_scrub:
            data_out, changed = scrub(data_out, text=text, bcd=use_bcd)
            zeroed += changed
        if 0 < len(data_out) <= MAX_SEED_BYTES:
            seeds.append(Seed(data_out, real))
    return seeds, zeroed


def build_target(recipe: dict, repo: Path) -> tuple[list[Seed], int]:
    seen: dict[str, Seed] = {}
    zeroed = 0
    for source in recipe.get("sources", []):
        seeds, changed = seeds_from_source(source, repo)
        zeroed += changed
        for seed in seeds:
            if seed.name not in seen and len(seen) < MAX_SEEDS_PER_TARGET:
                seen[seed.name] = seed
    return sorted(seen.values(), key=lambda s: s.name), zeroed


def load_recipes(path: Path) -> dict:
    try:
        recipes = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as error:
        raise RecipeError(f"cannot read {path}: {error}") from None
    targets = recipes.get("targets")
    if not isinstance(targets, dict) or not targets:
        raise RecipeError("recipes need a non-empty 'targets' object")
    for name in targets:
        if not re.fullmatch(r"[a-z0-9_]+", name):
            raise RecipeError(f"bad target name {name!r}")
    return recipes


# ---------------------------------------------------------------------------------------------


def cmd_extract(args) -> int:
    recipes = load_recipes(Path(args.recipes))
    corpus = Path(args.corpus)
    for target, recipe in sorted(recipes["targets"].items()):
        seeds, zeroed = build_target(recipe, REPO)
        folder = corpus / target
        folder.mkdir(parents=True, exist_ok=True)
        for seed in seeds:
            path = folder / seed.name
            if not path.exists() or path.read_bytes() != seed.data:
                path.write_bytes(seed.data)
        wanted = {seed.name for seed in seeds}
        stale = sorted(p.name for p in folder.glob("*.bin") if p.name not in wanted)
        real = sum(seed.real for seed in seeds)
        print(f"{target}: {len(seeds)} seeds ({real} real), {zeroed} bytes zeroed"
              + (f", stale: {', '.join(stale)}" if stale else ""))
    return 0


def cmd_check(args) -> int:
    recipes = load_recipes(Path(args.recipes))
    corpus = Path(args.corpus)
    failures = []
    for target, recipe in sorted(recipes["targets"].items()):
        seeds, _ = build_target(recipe, REPO)
        minimum = int(recipe.get("min_real", recipes.get("min_real", DEFAULT_MIN_REAL)))
        real = sum(seed.real for seed in seeds)
        if real < minimum:
            failures.append(f"{target}: {real} real seeds, needs {minimum}")
        for seed in seeds:
            path = corpus / target / seed.name
            if not path.is_file():
                failures.append(f"{target}: {seed.name} is missing (run extract)")
            elif path.read_bytes() != seed.data:
                failures.append(f"{target}: {seed.name} differs from its sources")
    for failure in failures:
        print(f"FAIL: {failure}")
    if failures:
        return 1
    print(f"OK: {len(recipes['targets'])} targets")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--recipes", default=str(RECIPES))
    parser.add_argument("--corpus", default=str(CORPUS))
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("extract").set_defaults(func=cmd_extract)
    sub.add_parser("check").set_defaults(func=cmd_check)
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    try:
        return args.func(args)
    except RecipeError as error:
        print(f"ERROR: {error}")
        return 2


if __name__ == "__main__":
    sys.exit(main())

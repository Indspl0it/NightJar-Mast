#!/usr/bin/env python3
"""Scan the documentation for personal identifiers and internal text.

Run from the repository root:

    python website/scripts/privacy_scan.py [--json] [--prose-only] [paths...]

By default every line of every file is scanned, code blocks, D2 blocks,
frontmatter and URLs included: an identifier in a code sample or a link leaks the
same way as one in prose. ``--prose-only`` scans only the prose that the other
checks read (same skip list as prose_check.py).

Rules:
  identifier-digits   a run of 14 to 22 digits (IMSI, IMEI, ICCID or another long
                      number). Synthetic values that start with 00101 are allowed.
  imei-like           an IMEI written in groups, such as 35-123456-123456-1
  mac-address         six hex pairs joined by ":" or "-" (00:00:00:00:00:00,
                      02:00:00:00:00:00 and ff:ff:ff:ff:ff:ff are allowed)
  phone-number        an international number (+country code), a (123) 456-7890
                      style number, or a 10-digit mobile number that starts with 6-9
  cell-id             a decimal number of 6 or more digits near cell, cell ID, CID,
                      ECI or NCI. A line that contains "example" is allowed.
  coordinates         a latitude and longitude pair, decimal or with degree signs
  requirement-id      ST-, TK-, R-, DET-, ENF-, LOG-, SAF-, EMG- or PRD- and a digit
  internal-name       an internal workspace folder or file name. The list is kept as
                      SHA-256 digests, so this public file does not name the terms.
  absolute-path       a Windows drive or UNC path, or /home/<name> or /Users/<name>
  email               an e-mail address other than a GitHub noreply address

Each finding prints as ``path:line: rule: text``. The exit code is 1 when there is
at least one finding and 0 when the files are clean.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path
from typing import Iterator, Sequence

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from doc_common import Finding, digest, display_path, frontmatter_segments, masked_body, read_lines, run

SYNTHETIC_PREFIX = "00101"
SYNTHETIC_IMSI = "001010000000001"
ALLOWED_MACS = frozenset({"00:00:00:00:00:00", "02:00:00:00:00:00", "ff:ff:ff:ff:ff:ff"})
NOREPLY_EMAIL = re.compile(r"(?i)^(?:[\w.+-]+@users\.noreply\.github\.com|noreply@github\.com|git@github\.com)$")

# Number ranges reserved for fiction: North America 555-0100 to 555-0199 (any area
# code), and the UK drama range 07700 900000 to 07700 900999.
_FICTIONAL_PHONE = re.compile(r"^(?:(?:00)?1)?(?:\d{3})?55501\d\d$|^(?:(?:00)?44|0)?7700900\d{3}$")

_TOKEN = re.compile(r"[0-9A-Za-z]+")
_IMEI_GROUPS = re.compile(r"(?<![\d-])\d{2}[- ]\d{6}[- ]\d{6}(?:[- ]\d{1,2})?(?![\d-])")
_MAC = re.compile(r"(?<![0-9A-Fa-f:-])[0-9A-Fa-f]{2}([:-])(?:[0-9A-Fa-f]{2}\1){4}[0-9A-Fa-f]{2}(?![0-9A-Fa-f:-])")
_PHONE_PATTERNS = (
    re.compile(r"(?<![\w+])\+\d{1,3}(?:[\s.-]?\(?\d{1,5}\)?){2,6}(?![\w])"),
    re.compile(r"(?<![\w.#-])\(?\d{3}\)?[\s.-]\d{3}[\s.-]\d{4}(?![\w-]|\.\d)"),
    re.compile(r"(?<![\w.#+-])0?[6-9]\d{4}[\s-]?\d{5}(?![\w-]|\.\d)"),
)
_CELL_WORD = re.compile(r"(?i)\b(?:cell(?:[\s_-]*(?:id|identity))?|cid|eci|nci)\b")
_DECIMAL6 = re.compile(r"(?<![\w#.])\d{6,}(?![\w])(?!\.\d)")
_COORD_DECIMAL = re.compile(
    r"(?<![\w.])([-+]?\d{1,2}\.\d{3,})\s*(?:,|;|/|\s)\s*([-+]?\d{1,3}\.\d{3,})(?!\w|\.\d)"
)
_COORD_DEGREES = re.compile(
    r"(?i)\b\d{1,2}(?:\.\d+)?\s*\u00b0(?:\s*\d{1,2}\s*['\u2032])?(?:\s*\d{1,2}(?:\.\d+)?\s*[\"\u2033])?\s*[NS]"
    r"[\s,;/]+\d{1,3}(?:\.\d+)?\s*\u00b0(?:\s*\d{1,2}\s*['\u2032])?(?:\s*\d{1,2}(?:\.\d+)?\s*[\"\u2033])?\s*[EW]\b"
)
_REQUIREMENT = re.compile(r"\b(?:ST|TK|R|DET|ENF|LOG|SAF|EMG|PRD)-\d[\w.]*")
# Internal workspace folder and file names, as SHA-256 digests so this public file
# does not name them. Case-insensitive terms are hashed in lower case.
_INTERNAL_ANY_CASE = frozenset(
    {
        "5417dcf3515cce99d317b6d1e22915f647f195e0f1cd9578534cf18a6d353895",
        "e5b58dd76050e30d15db46136e1852367e49f2d16169d7c1551a0de274cb9a95",
        "fbf037a1b73463e9ddd53cc73f1e866343a97a9a152e0332ba790b89dfffe218",
        "6ae551c4c3f779c6acc39961a39f9aa63b16c3806f6e867bc0e6b4af7ba70194",
        "9b9df3b717549eb50e5291ef9ca3715fd76b4d5b1ca32cee801926435d59dc8f",
        "bccc86317c281a19e56f3f941077ea61b3fb37d5bd527c518b92b188c4461251",
        "b951327c37d8a1ed4d5ed18908681f6aca718ecdfe174aa39cf2237547f92fe7",
        "4ea6ea41ce76bb862e52c5002e1bf2edbde80ef35f02712e02ed8db01d6bb405",
    }
)
# Upper-case only terms: the lower-case words are ordinary English.
_INTERNAL_EXACT_CASE = frozenset(
    {
        "9d4bacb4376916256e3e9f7f63f189bf9dd20499747f653562b6f5585841d1e8",
        "0902e967a79fd69081cf82ef6b7635139c3ab0cb5117253ea56757ff014488d7",
    }
)
_NAME_TOKEN = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]*")
_NAME_PARTS = re.compile(r"[._-]+")


def _internal_name_findings(line: str) -> Iterator[tuple[str, str]]:
    for match in _NAME_TOKEN.finditer(line):
        token = match.group(0).rstrip("._-")
        candidates = [token, *(_NAME_PARTS.split(token) if _NAME_PARTS.search(token) else [])]
        for candidate in candidates:
            if not candidate:
                continue
            if digest(candidate.lower()) in _INTERNAL_ANY_CASE or digest(candidate) in _INTERNAL_EXACT_CASE:
                yield "internal-name", candidate
                break
_PATHS = (
    re.compile(r"(?<![A-Za-z0-9])[A-Za-z]:[\\/](?![\\/])[^\s\"'`<>|]*"),
    re.compile(r"(?<![\w\\])\\\\[\w.$-]+\\[^\s\"'`<>|]+"),
    re.compile(r"(?<![\w.~])/(?:home|Users)/[\w.-]+[^\s\"'`<>|)]*"),
)
_EMAIL = re.compile(r"(?<![\w.+-])[\w.+-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,}(?![\w-])")


def _digit_findings(line: str) -> Iterator[tuple[str, str]]:
    for match in _TOKEN.finditer(line):
        token = match.group(0)
        if not token.isdigit() or not 14 <= len(token) <= 22:
            continue
        start = match.start()
        # The fraction part of a decimal number, such as 3.14159265358979.
        if start >= 2 and line[start - 1] == "." and line[start - 2].isdigit():
            continue
        if token.startswith(SYNTHETIC_PREFIX) or token == SYNTHETIC_IMSI or _FICTIONAL_PHONE.match(token):
            continue
        if len(token) == 15:
            kind = "IMSI or IMEI"
        elif len(token) >= 18 and token.startswith("89"):
            kind = "ICCID"
        else:
            kind = "long number"
        yield "identifier-digits", f"{token} ({kind})"
    for match in _IMEI_GROUPS.finditer(line):
        digits = re.sub(r"\D", "", match.group(0))
        if not digits.startswith(SYNTHETIC_PREFIX):
            yield "imei-like", match.group(0)


def _phone_findings(line: str) -> Iterator[tuple[str, str]]:
    seen: list[tuple[int, int]] = []
    for pattern in _PHONE_PATTERNS:
        for match in pattern.finditer(line):
            span = match.span()
            if any(span[0] < end and start < span[1] for start, end in seen):
                continue
            digits = re.sub(r"\D", "", match.group(0))
            if not 10 <= len(digits) <= 15 and not (match.group(0).startswith("+") and 8 <= len(digits) <= 15):
                continue
            if len(digits) >= 14 and match.group(0).isdigit():
                continue  # already reported as identifier-digits
            seen.append(span)
            if digits.startswith(SYNTHETIC_PREFIX) or _FICTIONAL_PHONE.match(digits):
                continue
            yield "phone-number", match.group(0).strip()


def _cell_findings(line: str) -> Iterator[tuple[str, str]]:
    if "example" in line.lower():
        return
    words = [m.span() for m in _CELL_WORD.finditer(line)]
    if not words:
        return
    for match in _DECIMAL6.finditer(line):
        number = match.group(0)
        if len(number) >= 14 or number.startswith(SYNTHETIC_PREFIX):
            continue
        start, end = match.span()
        if any(abs(start - w_end) <= 30 or abs(w_start - end) <= 30 for w_start, w_end in words):
            yield "cell-id", number


def _coordinate_findings(line: str) -> Iterator[tuple[str, str]]:
    for match in _COORD_DECIMAL.finditer(line):
        try:
            lat, lon = float(match.group(1)), float(match.group(2))
        except ValueError:
            continue
        if abs(lat) <= 90 and abs(lon) <= 180 and not (lat == 0 and lon == 0):
            yield "coordinates", match.group(0)
    for match in _COORD_DEGREES.finditer(line):
        yield "coordinates", match.group(0)


def scan_line(line: str) -> list[tuple[str, str]]:
    """Return (rule, matched text) for each finding in one line."""
    hits: list[tuple[str, str]] = []
    hits.extend(_digit_findings(line))
    for match in _MAC.finditer(line):
        if match.group(0).lower().replace("-", ":") not in ALLOWED_MACS:
            hits.append(("mac-address", match.group(0)))
    hits.extend(_phone_findings(line))
    hits.extend(_cell_findings(line))
    hits.extend(_coordinate_findings(line))
    for match in _REQUIREMENT.finditer(line):
        hits.append(("requirement-id", match.group(0)))
    hits.extend(_internal_name_findings(line))
    for pattern in _PATHS:
        for match in pattern.finditer(line):
            hits.append(("absolute-path", match.group(0)))
    for match in _EMAIL.finditer(line):
        if not NOREPLY_EMAIL.match(match.group(0)):
            hits.append(("email", match.group(0)))
    return hits


def scan_lines(lines: Sequence[str], display: str) -> list[Finding]:
    findings: list[Finding] = []
    for number, line in enumerate(lines, start=1):
        for rule, text in scan_line(line):
            findings.append(Finding(display, number, rule, text))
    return findings


def prose_lines(lines: Sequence[str], mdx: bool) -> list[str]:
    """Return the lines with everything the prose checks skip blanked out."""
    masked, _drop = masked_body(lines, mdx)
    out = list(masked)
    for segment in frontmatter_segments(lines):
        for number, text in segment.pieces:
            out[number - 1] = text
    return out


def check_file(path: Path, root: Path, args: argparse.Namespace) -> list[Finding]:
    lines = read_lines(path)
    if args.prose_only:
        lines = prose_lines(lines, path.suffix.lower() == ".mdx")
    return scan_lines(lines, display_path(path, root))


def _extra(parser: argparse.ArgumentParser) -> None:
    parser.add_argument(
        "--prose-only",
        action="store_true",
        help="Skip code blocks, inline code, tags, URLs and frontmatter keys other than title and description.",
    )


def main(argv: list[str] | None = None) -> int:
    return run(
        "privacy_scan",
        "Scan the documentation for personal identifiers and internal text.",
        check_file,
        argv,
        extra_args=_extra,
    )


if __name__ == "__main__":
    sys.exit(main())

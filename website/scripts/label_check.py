#!/usr/bin/env python3
"""Check that every bold run in the documentation is a real UI label.

Run from the repository root:

    python website/scripts/label_check.py [--json] [--allow FILE] [paths...]

A bold run (``**text**`` or ``__text__``) must equal one English string in the app.
The script reads every ``<string>`` and every ``<item>`` (string arrays and plurals)
in ``res/values*/strings*.xml`` under the repository root. It skips build output,
``node_modules``, hidden folders and locale folders such as ``values-fr`` or
``values-b+sr+Latn``. Folders such as ``values-night`` or ``values-v31`` count.

Before the comparison both sides are normalised: XML entities and Android escapes
(\\' \\" \\n \\t \\@ \\? \\uXXXX) are decoded, unescaped double quotes are removed,
white space is collapsed, curly quotes become straight quotes and "\u2026" becomes
"...". A format placeholder such as ``%1$s`` or ``%d`` matches any text.

Bold text that is not a UI label goes in the allow-list file
``website/scripts/label_allow.txt``: one term per line, ``#`` starts a comment.

Each finding prints as ``path:line: unknown-label: text``. The exit code is 1 when
there is at least one finding and 0 when every bold run is a known label.
"""

from __future__ import annotations

import argparse
import difflib
import os
import re
import sys
import xml.etree.ElementTree as ElementTree
from dataclasses import dataclass, field
from pathlib import Path

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from doc_common import PLACEHOLDER, Finding, Page, display_path, load_page, run, unescape_markdown

DEFAULT_ALLOW = Path(__file__).resolve().parent / "label_allow.txt"

SKIP_DIRS = frozenset({"build", "node_modules", "dist", "target", "out", "intermediates"})
# values-<lang>, values-<lang>-r<REGION>, values-b+<tag>, optionally followed by more qualifiers.
_LOCALE_DIR = re.compile(r"^values-(?:[a-z]{2,3}(?:-r[A-Z]{2})?|b\+[A-Za-z0-9+]+)(?:-.*)?$")
_NON_LOCALE_TWO_LETTER = frozenset({"ldrtl", "ldltr", "night", "land", "port", "watch", "car", "desk", "television", "appliance", "vrheadset"})
_STRINGS_FILE = re.compile(r"^strings.*\.xml$")

_BOLD = re.compile(r"(?<![\\*])\*\*(?!\s)(.+?)(?<![\s\\])\*\*(?!\*)|(?<![\w\\_])__(?!\s)(.+?)(?<![\s\\])__(?![\w_])")
_PLACEHOLDER_FMT = re.compile(r"%(?:\d+\$)?[-#+ 0,(]*\d*(?:\.\d+)?[sdfxXoceEgGbBhHaAtT%]")
_ANDROID_ESCAPE = re.compile(r"\\(u[0-9A-Fa-f]{4}|.)", re.DOTALL)


# ------------------------------------------------------------------ normalising


def normalize(text: str) -> str:
    """Normalise text from either side so trivial differences do not count."""
    text = (
        text.replace("\u2018", "'")
        .replace("\u2019", "'")
        .replace("\u201c", '"')
        .replace("\u201d", '"')
        .replace("\u2026", "...")
        .replace("\u00a0", " ")
        .replace("\u202f", " ")
    )
    return " ".join(text.split())


def android_text(raw: str) -> str:
    """Decode Android string resource escapes. ElementTree already decoded XML entities."""
    out: list[str] = []
    index = 0
    while index < len(raw):
        char = raw[index]
        if char == "\\" and index + 1 < len(raw):
            nxt = raw[index + 1]
            if nxt == "u" and re.fullmatch(r"[0-9A-Fa-f]{4}", raw[index + 2 : index + 6] or ""):
                out.append(chr(int(raw[index + 2 : index + 6], 16)))
                index += 6
                continue
            out.append({"n": " ", "t": " "}.get(nxt, nxt))
            index += 2
            continue
        if char == '"':
            index += 1  # unescaped double quotes are removed by aapt
            continue
        out.append(char)
        index += 1
    return "".join(out)


def is_values_dir(name: str) -> bool:
    if name == "values":
        return True
    if not name.startswith("values-"):
        return False
    first = name[len("values-") :].split("-", 1)[0]
    if first in _NON_LOCALE_TWO_LETTER:
        return True
    return not _LOCALE_DIR.match(name)


@dataclass
class LabelIndex:
    exact: set[str] = field(default_factory=set)
    patterns: list[tuple[re.Pattern[str], str]] = field(default_factory=list)
    files: int = 0
    errors: list[str] = field(default_factory=list)

    def add(self, raw: str) -> None:
        value = normalize(android_text(raw))
        if not value:
            return
        if "%" not in value:
            self.exact.add(value)
            return
        parts: list[str] = []
        last = 0
        has_wildcard = False
        for match in _PLACEHOLDER_FMT.finditer(value):
            parts.append(re.escape(value[last : match.start()]))
            if match.group(0) == "%%":
                parts.append("%")
            else:
                parts.append(".+?")
                has_wildcard = True
            last = match.end()
        parts.append(re.escape(value[last:]))
        literal = value.replace("%%", "%")
        if has_wildcard:
            self.patterns.append((re.compile("".join(parts), re.DOTALL), value))
        self.exact.add(literal)

    def matches(self, label: str) -> bool:
        if label in self.exact:
            return True
        return any(pattern.fullmatch(label) for pattern, _ in self.patterns)

    def closest(self, label: str) -> str | None:
        found = difflib.get_close_matches(label, self.exact, n=1, cutoff=0.8)
        return found[0] if found else None


def strings_files(root: Path) -> list[Path]:
    found: list[Path] = []
    for current, dirs, files in os.walk(root):
        dirs[:] = sorted(d for d in dirs if d not in SKIP_DIRS and not d.startswith("."))
        folder = Path(current)
        if folder.parent.name != "res" or not is_values_dir(folder.name):
            continue
        for name in sorted(files):
            if _STRINGS_FILE.match(name):
                found.append(folder / name)
    return found


def build_index(root: Path) -> LabelIndex:
    index = LabelIndex()
    for path in strings_files(root):
        index.files += 1
        try:
            tree = ElementTree.parse(path)
        except (ElementTree.ParseError, OSError) as error:
            index.errors.append(f"{display_path(path, root)}: {error}")
            continue
        for element in tree.getroot().iter():
            if element.tag in ("string", "item"):
                index.add("".join(element.itertext()))
    return index


def load_allow(path: Path) -> set[str]:
    allowed: set[str] = set()
    if not path.is_file():
        return allowed
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        entry = line.split("#", 1)[0].strip()
        if entry:
            allowed.add(normalize(entry))
    return allowed


# ----------------------------------------------------------------------- checking


def bold_spans(text: str) -> list[tuple[int, int, str]]:
    """Return (start, end, inner text) for each bold run in ``text``, markers included in the span."""
    spans: list[tuple[int, int, str]] = []
    for match in _BOLD.finditer(text):
        inner = match.group(1) if match.group(1) is not None else match.group(2)
        spans.append((match.start(), match.end(), inner))
    return spans


def bold_runs(text: str) -> list[tuple[int, str]]:
    """Return (offset, inner text) for each bold run in ``text``."""
    return [(start, inner) for start, _end, inner in bold_spans(text)]


def clean_label(inner: str) -> str:
    inner = inner.strip("*_ ")
    return normalize(unescape_markdown(inner))


def check_page(page: Page, index: LabelIndex, allowed: set[str]) -> list[Finding]:
    findings: list[Finding] = []
    for segment in page.segments:
        text = segment.text
        for offset, inner in bold_runs(text):
            if PLACEHOLDER in inner:
                continue  # bold inline code or a URL: not a UI label
            label = clean_label(inner)
            if not label or label in allowed or index.matches(label):
                continue
            hint = index.closest(label)
            message = f'"{label}"' + (f' (closest string: "{hint}")' if hint else "")
            findings.append(Finding(page.display, segment.line_at(offset), "unknown-label", message))
    return findings


_CACHE: dict[tuple[str, str], tuple[LabelIndex, set[str]]] = {}


def label_context(root: Path, allow: Path) -> tuple[LabelIndex, set[str]]:
    """Return the label index and the allow-list for ``root``, built once per process."""
    key = (str(root.resolve()), str(allow.resolve()))
    if key not in _CACHE:
        index = build_index(root)
        for error in index.errors:
            print(f"label_check: cannot read {error}", file=sys.stderr)
        if index.files == 0:
            print("label_check: no res/values*/strings*.xml file found under the root", file=sys.stderr)
        _CACHE[key] = (index, load_allow(allow))
    return _CACHE[key]


def check_file(path: Path, root: Path, args: argparse.Namespace) -> list[Finding]:
    index, allowed = label_context(root, Path(args.allow))
    return check_page(load_page(path, root), index, allowed)


def _extra(parser: argparse.ArgumentParser) -> None:
    parser.add_argument(
        "--allow",
        default=str(DEFAULT_ALLOW),
        help="Allow-list of bold terms that are not UI labels. Default: website/scripts/label_allow.txt.",
    )


def main(argv: list[str] | None = None) -> int:
    return run(
        "label_check",
        "Check that every bold run in the documentation is an English UI string of the app.",
        check_file,
        argv,
        extra_args=_extra,
    )


if __name__ == "__main__":
    sys.exit(main())

"""Shared Markdown scanning for the documentation check scripts.

The check scripts run from the repository root. They read the website pages in
``website/src/content/docs`` (``.md`` and ``.mdx``) and the public Markdown files at
the repository root. This module finds those files, turns each page into prose
segments with line numbers, and prints findings in one format.

A prose segment is one title, description, heading, paragraph, list item, table
cell or aside title. The extractor removes frontmatter keys other than ``title``
and ``description``, fenced code blocks (D2 blocks included), inline code, MDX
import and export lines, HTML comments, HTML and JSX tags with their attributes,
MDX expressions, link targets, images and URLs. Inline code and URLs become one
placeholder character, so word counts stay close to the rendered text.
"""

from __future__ import annotations

import argparse
import hashlib
import html
import json
import re
import sys
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Callable, Iterable, Iterator, Sequence

DOCS_DIR = Path("website") / "src" / "content" / "docs"
ROOT_FILES = ("README.md", "CHANGELOG.md", "CONTRIBUTING.md", "SECURITY.md")
PAGE_SUFFIXES = (".md", ".mdx")

# One private-use character stands for removed inline code or a removed URL.
PLACEHOLDER = "\ue000"

# Longest span the tag scanner reads before it treats a "<" as plain text.
_MAX_TAG_LEN = 20_000


# --------------------------------------------------------------------------- data


@dataclass(frozen=True, order=True)
class Finding:
    path: str
    line: int
    rule: str
    text: str
    level: str = "error"

    def format(self) -> str:
        return f"{self.path}:{self.line}: {self.rule}: {self.text}"


@dataclass
class Segment:
    """One unit of prose. ``pieces`` holds (line number, text) for each source line."""

    kind: str
    pieces: list[tuple[int, str]] = field(default_factory=list)

    def add(self, line: int, text: str) -> None:
        self.pieces.append((line, text))

    @property
    def text(self) -> str:
        return " ".join(piece for _, piece in self.pieces)

    @property
    def line(self) -> int:
        return self.pieces[0][0] if self.pieces else 0

    def line_at(self, offset: int) -> int:
        """Return the source line of character ``offset`` in ``self.text``."""
        position = 0
        for line, piece in self.pieces:
            end = position + len(piece)
            if offset <= end:
                return line
            position = end + 1  # the joining space
        return self.pieces[-1][0] if self.pieces else 0


@dataclass
class Page:
    path: Path
    display: str
    lines: list[str]
    segments: list[Segment]


# ---------------------------------------------------------------------- discovery


def display_path(path: Path, root: Path) -> str:
    try:
        return path.resolve().relative_to(root.resolve()).as_posix()
    except ValueError:
        return path.as_posix()


def discover(root: Path, explicit: Sequence[str] = ()) -> list[Path]:
    """Return the files to scan.

    With no explicit paths: every ``.md``/``.mdx`` under the docs folder, then the
    public root files that exist. Explicit directories are searched recursively.
    """
    found: list[Path] = []
    if explicit:
        for item in explicit:
            path = Path(item)
            if not path.is_absolute():
                path = root / path
            if path.is_dir():
                found.extend(
                    sorted(p for p in path.rglob("*") if p.is_file() and p.suffix in PAGE_SUFFIXES)
                )
            elif path.is_file():
                found.append(path)
            else:
                raise FileNotFoundError(f"no such file or folder: {item}")
    else:
        docs = root / DOCS_DIR
        if docs.is_dir():
            found.extend(
                sorted(p for p in docs.rglob("*") if p.is_file() and p.suffix in PAGE_SUFFIXES)
            )
        for name in ROOT_FILES:
            candidate = root / name
            if candidate.is_file():
                found.append(candidate)
    unique: list[Path] = []
    seen: set[Path] = set()
    for path in found:
        key = path.resolve()
        if key not in seen:
            seen.add(key)
            unique.append(path)
    return unique


def read_lines(path: Path) -> list[str]:
    return split_lines(path.read_text(encoding="utf-8-sig", errors="replace"))


# -------------------------------------------------------------------- frontmatter

_FM_KEY = re.compile(r"^(?P<key>[A-Za-z_][\w-]*)\s*:\s*(?P<value>.*)$")
_BLOCK_SCALAR = re.compile(r"^[|>][+-]?\d*\s*$")


def frontmatter_end(lines: Sequence[str]) -> int:
    """Return the index of the line after the closing ``---``, or 0 if none."""
    if not lines or lines[0].strip() != "---":
        return 0
    for index in range(1, len(lines)):
        if lines[index].strip() in ("---", "..."):
            return index + 1
    return 0


def _unquote_pieces(pieces: list[tuple[int, str]]) -> list[tuple[int, str]]:
    if not pieces:
        return pieces
    first_line, first = pieces[0]
    last_line, last = pieces[-1]
    for quote in ('"', "'"):
        if first.startswith(quote) and last.endswith(quote) and (len(pieces) > 1 or len(first) >= 2):
            out = list(pieces)
            if len(pieces) == 1:
                inner = first[1:-1]
                out[0] = (first_line, inner)
            else:
                out[0] = (first_line, first[1:])
                out[-1] = (last_line, last[:-1])
            if quote == "'":
                return [(n, t.replace("''", "'")) for n, t in out]
            return [(n, t.replace('\\"', '"').replace("\\\\", "\\")) for n, t in out]
    # Plain scalar: " #" starts a YAML comment.
    return [(n, re.split(r"\s#", t, maxsplit=1)[0].rstrip()) for n, t in pieces]


def frontmatter_segments(lines: Sequence[str], keys: Iterable[str] = ("title", "description")) -> list[Segment]:
    """Return one segment per wanted top-level key. Line numbers are 1-based."""
    end = frontmatter_end(lines)
    if not end:
        return []
    wanted = set(keys)
    segments: list[Segment] = []
    index = 1
    while index < end - 1:
        line = lines[index]
        match = _FM_KEY.match(line)
        if not match or match.group("key") not in wanted:
            index += 1
            continue
        key = match.group("key")
        value = match.group("value").strip()
        pieces: list[tuple[int, str]] = []
        block = bool(_BLOCK_SCALAR.match(value))
        if value and not block:
            pieces.append((index + 1, value))
        index += 1
        while index < end - 1:
            follow = lines[index]
            if follow.strip() and not follow[:1].isspace():
                break
            if follow.strip():
                pieces.append((index + 1, follow.strip()))
            index += 1
        if not block:
            pieces = _unquote_pieces(pieces)
        segment = Segment(key)
        for number, text in pieces:
            if text:
                segment.add(number, html.unescape(text))
        if segment.pieces:
            segments.append(segment)
    return segments


# ------------------------------------------------------------------ body masking

_FENCE_OPEN = re.compile(r"^\s*(?P<fence>`{3,}|~{3,})(?P<info>.*)$")
_IMPORT = re.compile(r"^(import|export)\s")
_IMPORT_DONE = re.compile(r"""(from\s*['"][^'"]*['"]\s*;?\s*$)|(^import\s+['"][^'"]*['"]\s*;?\s*$)""")
_REF_DEF = re.compile(r"^\s{0,3}\[[^\]]+\]:\s*\S+.*$")
_TAG_START = re.compile(r"<(?:/?[A-Za-z][\w.:-]*(?=[\s/>])|/?>)")
_IMAGE = re.compile(r"!\[[^\]\n]*\]\((?:[^()\s]|\([^()\s]*\))*(?:\s+\"[^\"]*\")?\)")
_LINK = re.compile(r"\[([^\]\n]*)\]\((?:[^()\s]|\([^()\s]*\))*(?:\s+\"[^\"]*\")?\)")
_REF_LINK = re.compile(r"\[([^\]\n]+)\]\[[^\]\n]*\]")
_BLANK_AFTER = re.compile(r"\n[ \t]*\n")
_URL = re.compile(r"(?:(?:https?|ftp|file)://|mailto:|www\.)[^\s<>()\[\]\"'`]*[^\s<>()\[\]\"'`.,;:!?]")


def fenced_lines(lines: Sequence[str]) -> list[bool]:
    """Mark the lines of fenced code blocks (fences included) after the frontmatter."""
    fenced = [False] * len(lines)
    fence: tuple[str, int] | None = None
    for index in range(frontmatter_end(lines), len(lines)):
        line = lines[index]
        if fence is not None:
            fenced[index] = True
            stripped = line.strip()
            char, size = fence
            if stripped and set(stripped) == {char} and len(stripped) >= size:
                fence = None
            continue
        opened = _FENCE_OPEN.match(line)
        if opened:
            marker = opened.group("fence")
            if not (marker[0] == "`" and "`" in opened.group("info")):
                fence = (marker[0], len(marker))
                fenced[index] = True
    return fenced


_TAG_NAME = re.compile(r"</?([A-Za-z][\w.:-]*)")


def iter_tags(text: str) -> Iterator[tuple[int, str, str]]:
    """Yield (start offset, tag name, full tag text) for each opening HTML or JSX tag.

    Inline code spans and HTML comments are skipped. A tag may span lines.
    """
    index = 0
    length = len(text)
    while index < length:
        char = text[index]
        if char == "\\" and index + 1 < length:
            index += 2
            continue
        if char == "`":
            run_end = index
            while run_end < length and text[run_end] == "`":
                run_end += 1
            close = _find_code_close(text, run_end, run_end - index)
            index = close + (run_end - index) if close >= 0 else run_end
            continue
        if char == "<":
            if text.startswith("<!--", index):
                close = text.find("-->", index + 4)
                index = close + 3 if close >= 0 else length
                continue
            if _TAG_START.match(text, index):
                end = _scan_tag(text, index)
                if end > 0:
                    name = _TAG_NAME.match(text, index)
                    if name and not text.startswith("</", index):
                        yield index, name.group(1), text[index:end]
                    index = end
                    continue
        index += 1


def line_of(text: str, offset: int) -> int:
    """1-based line number of ``offset`` in ``text``."""
    return text.count("\n", 0, offset) + 1


def dropped_lines(lines: Sequence[str], mdx: bool) -> list[bool]:
    """Mark frontmatter, fenced code, MDX import/export and link definitions."""
    drop = [False] * len(lines)
    end = frontmatter_end(lines)
    for index in range(end):
        drop[index] = True
    index = end
    fence: tuple[str, int] | None = None
    in_import = False
    while index < len(lines):
        line = lines[index]
        if fence is not None:
            drop[index] = True
            stripped = line.strip()
            char, size = fence
            if stripped and set(stripped) == {char} and len(stripped) >= size:
                fence = None
            index += 1
            continue
        if in_import:
            drop[index] = True
            if _IMPORT_DONE.search(line) or line.rstrip().endswith(";"):
                in_import = False
            index += 1
            continue
        opened = _FENCE_OPEN.match(line)
        if opened:
            marker = opened.group("fence")
            if not (marker[0] == "`" and "`" in opened.group("info")):
                fence = (marker[0], len(marker))
                drop[index] = True
                index += 1
                continue
        if mdx and _IMPORT.match(line):
            drop[index] = True
            if line.startswith("import") and not (_IMPORT_DONE.search(line) or line.rstrip().endswith(";")):
                in_import = True
            elif line.startswith("export") and line.rstrip().endswith(("{", "(", "[", "=")):
                in_import = True
            index += 1
            continue
        if _REF_DEF.match(line):
            drop[index] = True
        index += 1
    return drop


def _keep_newlines(span: str, filler: str) -> str:
    """Replace ``span`` by ``filler`` but keep every newline, so line numbers stay."""
    count = span.count("\n")
    if not count:
        return filler
    return filler + "\n" * count


def _scan_tag(text: str, start: int) -> int:
    """Return the index after the ``>`` closing the tag at ``start``, or -1."""
    quote = ""
    depth = 0
    limit = min(len(text), start + _MAX_TAG_LEN)
    index = start + 1
    while index < limit:
        char = text[index]
        if quote:
            if char == quote:
                quote = ""
        elif char in "\"'`":
            quote = char
        elif char == "{":
            depth += 1
        elif char == "}":
            depth = max(0, depth - 1)
        elif char == ">" and depth == 0:
            return index + 1
        elif char == "\n" and depth == 0 and _BLANK_AFTER.match(text, index):
            return -1  # a blank line ends the paragraph: this "<" was text
        index += 1
    return -1


def _scan_braces(text: str, start: int) -> int:
    """Return the index after the ``}`` matching the ``{`` at ``start``, or -1."""
    depth = 0
    quote = ""
    limit = min(len(text), start + _MAX_TAG_LEN)
    index = start
    while index < limit:
        char = text[index]
        if quote:
            if char == "\\":
                index += 2
                continue
            if char == quote:
                quote = ""
        elif char in "\"'`":
            quote = char
        elif char == "{":
            depth += 1
        elif char == "}":
            depth -= 1
            if depth == 0:
                return index + 1
        index += 1
    return -1


def _find_code_close(text: str, start: int, size: int) -> int:
    """Return the start of the closing backtick run of exactly ``size``, or -1."""
    index = start
    while True:
        found = text.find("`" * size, index)
        if found < 0:
            return -1
        if "\n\n" in text[start:found] or re.search(r"\n[ \t]*\n", text[start:found]):
            return -1
        run_end = found
        while run_end < len(text) and text[run_end] == "`":
            run_end += 1
        if run_end - found == size and (found == 0 or text[found - 1] != "`"):
            return found
        index = run_end


def mask_inline(text: str, mdx: bool) -> str:
    """Remove inline code, HTML comments, tags, MDX expressions, links' targets and URLs."""
    out: list[str] = []
    index = 0
    length = len(text)
    while index < length:
        char = text[index]
        if char == "\\" and index + 1 < length and text[index + 1] in "`<{":
            out.append(text[index : index + 2])
            index += 2
            continue
        if char == "`":
            run_end = index
            while run_end < length and text[run_end] == "`":
                run_end += 1
            size = run_end - index
            close = _find_code_close(text, run_end, size)
            if close >= 0:
                out.append(_keep_newlines(text[index : close + size], PLACEHOLDER))
                index = close + size
                continue
            out.append(text[index:run_end])
            index = run_end
            continue
        if char == "<":
            if text.startswith("<!--", index):
                close = text.find("-->", index + 4)
                end = close + 3 if close >= 0 else length
                out.append(_keep_newlines(text[index:end], " "))
                index = end
                continue
            if _TAG_START.match(text, index):
                end = _scan_tag(text, index)
                if end > 0:
                    out.append(_keep_newlines(text[index:end], " "))
                    index = end
                    continue
        if mdx and char == "{":
            end = _scan_braces(text, index)
            if end > 0:
                out.append(_keep_newlines(text[index:end], " "))
                index = end
                continue
        out.append(char)
        index += 1
    masked = "".join(out)
    masked = _IMAGE.sub(lambda m: _keep_newlines(m.group(0), " "), masked)
    masked = _LINK.sub(lambda m: m.group(1), masked)
    masked = _REF_LINK.sub(lambda m: m.group(1), masked)
    masked = _URL.sub(PLACEHOLDER, masked)
    return masked


def masked_body(lines: Sequence[str], mdx: bool) -> tuple[list[str], list[bool]]:
    """Return masked lines (same count as ``lines``) and the dropped-line flags."""
    drop = dropped_lines(lines, mdx)
    kept = ["" if drop[i] else line for i, line in enumerate(lines)]
    masked = mask_inline("\n".join(kept), mdx).split("\n")
    if len(masked) != len(lines):  # defensive: never shift line numbers
        masked = (masked + [""] * len(lines))[: len(lines)]
    masked = [_unescape_entities(line) for line in masked]
    return masked, drop


def _unescape_entities(line: str) -> str:
    return html.unescape(line).replace("\n", " ")


# -------------------------------------------------------------- structure parsing

_HEADING = re.compile(r"^\s{0,3}(#{1,6})\s+(.*?)\s*#*\s*$")
_EMPTY_HEADING = re.compile(r"^\s{0,3}#{1,6}\s*$")
_ASIDE = re.compile(r"^\s*:{3,}\s*([\w-]*)\s*(?:\[(.*)\])?\s*(?:\{.*\})?\s*$")
_RULE = re.compile(r"^\s{0,3}([-*_])(?:\s*\1){2,}\s*$")
_LIST = re.compile(r"^(\s*)(?:[-*+]|\d{1,9}[.)])\s+(?:\[[ xX]\]\s+)?(.*)$")
_BLOCKQUOTE = re.compile(r"^\s{0,3}>\s?")
_TABLE_SEP = re.compile(r"^\s*\|?\s*:?-+:?\s*(\|\s*:?-+:?\s*)*\|?\s*$")


def split_table_row(row: str) -> list[str]:
    """Split one table row on unescaped pipes. Leading and trailing pipes are optional."""
    cells: list[str] = []
    current: list[str] = []
    index = 0
    while index < len(row):
        char = row[index]
        if char == "\\" and index + 1 < len(row) and row[index + 1] == "|":
            current.append("|")
            index += 2
            continue
        if char == "|":
            cells.append("".join(current))
            current = []
        else:
            current.append(char)
        index += 1
    cells.append("".join(current))
    stripped = row.strip()
    if stripped.startswith("|") and cells:
        cells = cells[1:]
    if stripped.endswith("|") and not stripped.endswith("\\|") and cells:
        cells = cells[:-1]
    return [cell.strip() for cell in cells]


def body_segments(masked: Sequence[str], drop: Sequence[bool]) -> list[Segment]:
    segments: list[Segment] = []
    current: Segment | None = None

    def close() -> None:
        nonlocal current
        if current is not None and any(text.strip() for _, text in current.pieces):
            segments.append(current)
        current = None

    for index, raw in enumerate(masked):
        number = index + 1
        if drop[index]:
            close()
            continue
        line = raw
        while _BLOCKQUOTE.match(line):
            line = _BLOCKQUOTE.sub("", line, count=1)
        if not line.strip():
            close()
            continue
        if _EMPTY_HEADING.match(line):
            close()
            continue
        heading = _HEADING.match(line)
        if heading:
            close()
            segments.append(Segment("heading", [(number, heading.group(2))]))
            continue
        aside = _ASIDE.match(line)
        if aside:
            close()
            if aside.group(2):
                segments.append(Segment("aside-title", [(number, aside.group(2).strip())]))
            continue
        if _RULE.match(line):
            close()
            continue
        stripped = line.strip()
        if stripped.startswith("|"):
            close()
            if _TABLE_SEP.match(stripped):
                continue
            for cell in split_table_row(stripped):
                if cell:
                    segments.append(Segment("table-cell", [(number, cell)]))
            continue
        listed = _LIST.match(line)
        if listed:
            close()
            current = Segment("list-item", [(number, listed.group(2).strip())])
            continue
        if current is None:
            current = Segment("paragraph")
        current.add(number, stripped)
    close()
    return segments


def split_lines(text: str) -> list[str]:
    if text.startswith("\ufeff"):
        text = text[1:]
    return text.replace("\r\n", "\n").replace("\r", "\n").split("\n")


def parse_lines(lines: list[str], display: str, mdx: bool, path: Path | None = None) -> Page:
    segments = frontmatter_segments(lines)
    masked, drop = masked_body(lines, mdx)
    segments.extend(body_segments(masked, drop))
    return Page(path=path or Path(display), display=display, lines=lines, segments=segments)


def parse_text(text: str, display: str = "page.md", mdx: bool | None = None) -> Page:
    """Parse page source held in memory. ``mdx`` defaults to the suffix of ``display``."""
    if mdx is None:
        mdx = display.lower().endswith(".mdx")
    return parse_lines(split_lines(text), display, mdx)


def load_page(path: Path, root: Path) -> Page:
    return parse_lines(read_lines(path), display_path(path, root), path.suffix.lower() == ".mdx", path)


# ------------------------------------------------------------------- text helpers

_SENTENCE_END = re.compile(r"[.!?]+[\"'\u201d\u2019)\]*_]*(?=\s|$)")
_EMPHASIS = re.compile(r"(?<![\w\\])[*_]+|(?<!\\)[*_]+(?![\w])")
_ESCAPE = re.compile(r"\\([\\`*_{}\[\]()#+\-.!|<>~\"'])")
_WORD = re.compile(r"[\w" + PLACEHOLDER + r"]+(?:['\u2019.\-][\w" + PLACEHOLDER + r"]+)*")


def sentences(text: str) -> Iterator[tuple[int, str]]:
    """Yield (start offset, sentence) pairs. Sentence ends: . ! ? before a space or the end."""
    start = 0
    for match in _SENTENCE_END.finditer(text):
        end = match.end()
        chunk = text[start:end]
        lead = len(chunk) - len(chunk.lstrip())
        if chunk.strip():
            yield start + lead, chunk.strip()
        start = end
    tail = text[start:]
    if tail.strip():
        yield start + len(tail) - len(tail.lstrip()), tail.strip()


def strip_emphasis(text: str) -> str:
    return _EMPHASIS.sub("", text)


def unescape_markdown(text: str) -> str:
    return _ESCAPE.sub(r"\1", text)


def word_count(text: str) -> int:
    return len(_WORD.findall(strip_emphasis(text)))


def digest(text: str) -> str:
    """SHA-256 hex digest. Block lists store digests so the public repo never names the terms."""
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def show(text: str, limit: int = 110) -> str:
    """Make a short, printable version of prose for a finding."""
    shown = " ".join(text.replace(PLACEHOLDER, "`...`").split())
    if len(shown) > limit:
        shown = shown[: limit - 3].rstrip() + "..."
    return shown


# ----------------------------------------------------------------------- running


def build_parser(description: str) -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=description)
    parser.add_argument(
        "paths",
        nargs="*",
        help="Files or folders to scan. Default: the docs pages and the public root Markdown files.",
    )
    parser.add_argument("--root", default=".", help="Repository root. Default: the current folder.")
    parser.add_argument("--json", action="store_true", help="Print the findings as JSON.")
    return parser


def configure_output() -> None:
    for stream in (sys.stdout, sys.stderr):
        reconfigure = getattr(stream, "reconfigure", None)
        if reconfigure is not None:
            try:
                reconfigure(encoding="utf-8", errors="replace")
            except (ValueError, OSError):
                pass


def run(
    tool: str,
    description: str,
    check: Callable[[Path, Path, argparse.Namespace], list[Finding]],
    argv: Sequence[str] | None = None,
    extra_args: Callable[[argparse.ArgumentParser], None] | None = None,
) -> int:
    """Parse arguments, run ``check`` on each file, print findings, return the exit code."""
    configure_output()
    parser = build_parser(description)
    if extra_args is not None:
        extra_args(parser)
    args = parser.parse_args(argv)
    root = Path(args.root)
    if not root.is_dir():
        parser.error(f"root folder not found: {args.root}")
    try:
        files = discover(root, args.paths)
    except FileNotFoundError as error:
        parser.error(str(error))
    findings: list[Finding] = []
    for path in files:
        try:
            findings.extend(check(path, root, args))
        except OSError as error:
            findings.append(Finding(display_path(path, root), 0, "read-error", str(error)))
    findings = sorted(set(findings), key=lambda f: (f.path, f.line, f.rule, f.text))
    if args.json:
        payload = {
            "tool": tool,
            "files": len(files),
            "count": len(findings),
            "findings": [asdict(f) for f in findings],
        }
        print(json.dumps(payload, indent=2, ensure_ascii=False))
    else:
        for finding in findings:
            print(finding.format())
        flagged = len({f.path for f in findings})
        print(
            f"{tool}: {len(findings)} finding(s) in {flagged} of {len(files)} file(s)",
            file=sys.stderr,
        )
    return 1 if findings else 0

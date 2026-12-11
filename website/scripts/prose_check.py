#!/usr/bin/env python3
"""Check the documentation prose against the site writing rules.

Run from the repository root:

    python website/scripts/prose_check.py [--json] [paths...]

Each finding prints as ``path:line: rule: text``. The exit code is 1 when there is
at least one finding (long sentences included) and 0 when the pages are clean.

Rules:
  question-mark    a "?" in prose, a heading, a table cell, the title or the description
  opener           a sentence, heading, table cell or list item that starts with
                   What, How, Why, When, Where, Who, Not or No
  first-person     we, our, ours, ourselves, us, I, let's
  filler           simply, just, basically, easily, seamless, powerful, robust,
                   note that, in order to, very, really, actually
  incident         "incident" or "incidents" (the app word is "alert")
  phone-maker      "phone maker" (the app word is "OEM")
  semicolon        a ";" in prose
  self-reference   "This page", "In this section", "Below you"
  meta-text        text about the page: "listed below", "shown above", "see below",
                   "as above", "below lists", "the table below", "the following",
                   "here is", "here are", "of equal weight", "this guide",
                   "this document". "below 2 dBm" and "above 30 dBm" are fine.
  frontmatter-yaml an unquoted title or description value that holds ": " (or ends
                   in ":"). It is not valid YAML and breaks the site build.
  other-project    a project the pages must not mention (the brief names it; the
                   list is kept as SHA-256 digests so this file does not name it)
  abbreviation     "e.g." or "i.e."
  long-sentence    a sentence of more than 25 words (level "warn", still exit 1)
  visual           a colourful chip: a <Badge> with variant=, a <Card> or <LinkCard>
                   with icon=, the classes nj-tag-threat, nj-tag-suspicious,
                   nj-tag-secure or nj-net-*, an emoji, or a shield or badge image
                   (img.shields.io). Fenced code is skipped.

Exemptions:
  - A bold run that is an exact app string (as label_check.py matches it) is exempt
    from every prose rule. The exemption covers only that bold run: the rest of the
    sentence is still checked, a label never splits a sentence, and for the length
    rule the label counts as one word. Allow-listed bold terms are not exempt.
  - A table cell or a heading whose whole text is exactly one app string (bold or
    not) is exempt from every prose rule.
  - A table cell that is only "Yes" or "No" (optional trailing punctuation) is
    exempt from the opener rule.
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

if __package__ in (None, ""):
    sys.path.insert(0, str(Path(__file__).resolve().parent))

from label_check import DEFAULT_ALLOW, LabelIndex, bold_spans, clean_label, label_context
from doc_common import (
    PLACEHOLDER,
    Finding,
    Page,
    Segment,
    digest,
    fenced_lines,
    frontmatter_end,
    iter_tags,
    line_of,
    load_page,
    run,
    sentences,
    show,
    strip_emphasis,
    word_count,
)

MAX_WORDS = 25

OPENERS = frozenset({"what", "how", "why", "when", "where", "who", "not", "no"})

# (rule, pattern). Each pattern runs on one sentence with Markdown emphasis kept.
PATTERNS: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("question-mark", re.compile(r"\?")),
    ("first-person", re.compile(r"(?i)\b(?:we|our|ours|ourselves|let['\u2019]s)\b")),
    # "us" in any case except "US" (the country code).
    ("first-person", re.compile(r"\b(?:us|Us|uS)\b")),
    # "I" as a word, but not in "I/O" or "I-frame".
    ("first-person", re.compile(r"(?<![\w/\-])I(?![\w/\-])")),
    (
        "filler",
        re.compile(
            r"(?i)\b(?:simply|just|basically|easily|seamless(?:ly)?|powerful|robust|"
            r"note\s+that|in\s+order\s+to|very|really|actually)\b"
        ),
    ),
    ("incident", re.compile(r"(?i)\bincidents?\b")),
    ("phone-maker", re.compile(r"(?i)\bphone[\s-]+makers?\b")),
    ("semicolon", re.compile(r";")),
    ("self-reference", re.compile(r"(?i)\b(?:this\s+page|in\s+this\s+section|below\s+you)\b")),
    # Text about the page. "below" and "above" count only as page directions, so
    # "below 2 dBm" and "above 30 dBm" stay allowed.
    (
        "meta-text",
        re.compile(
            r"(?i)\b(?:"
            r"(?:listed|shown|described|explained|given|detailed|noted|mentioned|see|seen)\s+(?:below|above)"
            r"|as\s+(?:below|above)"
            r"|(?:below|above)\s+(?:lists?|shows?|describes?|explains?|gives?)"
            r"|the\s+(?:table|list|section|steps?|examples?|diagram|figure|image)\s+(?:below|above)"
            r"|the\s+following"
            r"|here\s+(?:is|are)"
            r"|of\s+equal\s+weight"
            r"|this\s+(?:guide|document)"
            r")\b"
        ),
    ),
    ("abbreviation", re.compile(r"(?i)(?<![\w.])(?:e\.\s?g|i\.\s?e)(?:\.|\b)")),
)

# Project names the pages must not mention, as SHA-256 digests of the lower-case
# name with spaces and hyphens removed, so this public file does not name them.
OTHER_PROJECTS = frozenset({"e9e5f472905b006564ccd30ef42556f0033aae47aa859d02cc6ae9d77bbd5fae"})
_NAME_WORD = re.compile(r"[A-Za-z0-9]+")


def other_project_matches(sentence: str) -> list[tuple[int, str]]:
    """Return (offset, text) for each banned project name, written as one word or two."""
    words = list(_NAME_WORD.finditer(sentence))
    found: list[tuple[int, str]] = []
    for index, word in enumerate(words):
        if digest(word.group(0).lower()) in OTHER_PROJECTS:
            found.append((word.start(), word.group(0)))
            continue
        if index + 1 < len(words):
            nxt = words[index + 1]
            gap = sentence[word.end() : nxt.start()]
            if re.fullmatch(r"[\s-]{1,3}", gap):
                joined = (word.group(0) + nxt.group(0)).lower()
                if digest(joined) in OTHER_PROJECTS:
                    found.append((word.start(), sentence[word.start() : nxt.end()]))
    return found


_LEAD = re.compile(r"^[\s*_\"'\u201c\u201d\u2018\u2019(\[\u00ab#>~|:\-\u2013\u2014]+")
_FIRST_WORD = re.compile(r"[A-Za-z]+")


def opener_word(sentence: str) -> str | None:
    """Return the banned opening word of ``sentence``, or None."""
    rest = _LEAD.sub("", strip_emphasis(sentence))
    match = _FIRST_WORD.match(rest)
    if not match:
        return None
    word = match.group(0)
    # Whole word only: "Note" and "Nowhere" are fine, "No." and "No-op" are not.
    end = match.end()
    if end < len(rest) and (rest[end].isalnum() or rest[end] == "_"):
        return None
    return word if word.lower() in OPENERS else None


_YES_NO_CELL = re.compile(r"(?i)(?:yes|no)[.!,;:]*")
_LETTER = re.compile(r"[A-Za-z]")


def label_spans(text: str, labels: LabelIndex | None) -> list[tuple[int, int]]:
    """Return the (start, end) spans of bold runs that are exact app strings.

    Exact labels win over the prose rules, so findings inside these spans are dropped.
    Bold text that is only on the allow-list is not exempt.
    """
    if labels is None:
        return []
    spans: list[tuple[int, int]] = []
    for start, end, inner in bold_spans(text):
        if PLACEHOLDER in inner:
            continue
        label = clean_label(inner)
        if label and labels.matches(label):
            spans.append((start, end))
    return spans


# Segment kinds whose whole text may be an app label without bold.
WHOLE_LABEL_KINDS = frozenset({"table-cell", "heading"})


def is_whole_label(text: str, labels: LabelIndex | None) -> bool:
    """True when the whole text of a table cell or heading is exactly one app string."""
    if labels is None or PLACEHOLDER in text:
        return False
    label = clean_label(text)
    return bool(label) and labels.matches(label)


def _inside(offset: int, spans: list[tuple[int, int]]) -> bool:
    return any(start <= offset < end for start, end in spans)


def _neutral_labels(text: str, spans: list[tuple[int, int]]) -> str:
    """Hide sentence ends inside exempt labels, so a label never splits a sentence."""
    if not spans:
        return text
    chars = list(text)
    for start, end in spans:
        for index in range(start, end):
            if chars[index] in ".!?":
                chars[index] = "x"
    return "".join(chars)


def _without_labels(sentence: str, offset: int, spans: list[tuple[int, int]]) -> str:
    """Return ``sentence`` with each exempt label replaced by one placeholder word."""
    out: list[str] = []
    index = 0
    for start, end in sorted(spans):
        local_start, local_end = start - offset, end - offset
        if local_end <= 0 or local_start >= len(sentence):
            continue
        local_start, local_end = max(0, local_start), min(len(sentence), local_end)
        out.append(sentence[index:local_start])
        out.append(PLACEHOLDER)
        index = local_end
    out.append(sentence[index:])
    return "".join(out)


def check_segment(segment: Segment, display: str, labels: LabelIndex | None = None) -> list[Finding]:
    findings: list[Finding] = []
    text = segment.text
    spans = label_spans(text, labels)
    if segment.kind in WHOLE_LABEL_KINDS and is_whole_label(text, labels):
        spans = [(0, len(text))]
    split_text = _neutral_labels(text, spans)
    yes_no_cell = segment.kind == "table-cell" and bool(_YES_NO_CELL.fullmatch(strip_emphasis(text).strip()))
    for start, chunk in sentences(split_text):
        sentence = text[start : start + len(chunk)]
        word = None if yes_no_cell else opener_word(sentence)
        if word is not None:
            first = _LETTER.search(sentence)
            if first is None or not _inside(start + first.start(), spans):
                findings.append(
                    Finding(display, segment.line_at(start), "opener", f'"{word}" opens: {show(sentence)}')
                )
        for rule, pattern in PATTERNS:
            for match in pattern.finditer(sentence):
                if _inside(start + match.start(), spans):
                    continue
                line = segment.line_at(start + match.start())
                findings.append(Finding(display, line, rule, f'"{match.group(0)}" in: {show(sentence)}'))
        for offset, name in other_project_matches(sentence):
            if _inside(start + offset, spans):
                continue
            line = segment.line_at(start + offset)
            findings.append(Finding(display, line, "other-project", f'"{name}" in: {show(sentence)}'))
        words = word_count(_without_labels(sentence, start, spans))
        if words > MAX_WORDS:
            findings.append(
                Finding(
                    display,
                    segment.line_at(start),
                    "long-sentence",
                    f"{words} words (max {MAX_WORDS}): {show(sentence)}",
                    level="warn",
                )
            )
    return findings


# ------------------------------------------------------------------ visual rule
# Owner rule: no colourful chips. Plain <Badge text="..."/> and the plain "nj-tag"
# class stay allowed. Fenced code blocks are not checked.

_ATTR_VARIANT = re.compile(r"\svariant\s*=")
_ATTR_ICON = re.compile(r"\sicon\s*=")
_COLOUR_CLASS = re.compile(r"(?<![\w-])(?:nj-tag-(?:threat|suspicious|secure)(?![\w-])|nj-net-[\w-]*)")
_SHIELD = re.compile(r"(?i)\b(?:img\.)?shields\.io\b|\bbadgen\.net\b|\bbadge\.fury\.io\b")
# Pictographic emoji, dingbats, symbols with emoji presentation, regional
# indicator flags, keycap and emoji variation selectors, zero-width joiner.
_EMOJI = re.compile(
    "["
    "\U0001F000-\U0001FAFF"  # mahjong .. symbols and pictographs extended-A (flags, faces, objects)
    "\u2600-\u27bf"  # miscellaneous symbols and dingbats (sun, warning, check marks, crosses)
    "\u2b05-\u2b07\u2b1b\u2b1c\u2b50\u2b55"  # arrows and shapes with emoji presentation
    "\u231a\u231b\u2328\u23cf\u23e9-\u23f3\u23f8-\u23fa"  # watch, hourglass, media keys
    "\u25aa\u25ab\u25b6\u25c0\u25fb-\u25fe"  # small squares, play and reverse buttons
    "\u2934\u2935\u3030\u303d\u3297\u3299\u24c2\u2139"
    "\ufe0f\u20e3\u200d"  # emoji variation selector, keycap, zero-width joiner
    "]"
)


def check_visual(page: Page) -> list[Finding]:
    """Flag colourful chips: Badge variants, Card icons, colour classes, emoji and shield images."""
    findings: list[Finding] = []
    fenced = fenced_lines(page.lines)
    kept = ["" if fenced[i] else line for i, line in enumerate(page.lines)]
    text = "\n".join(kept)
    for start, name, tag in iter_tags(text):
        if name == "Badge" and _ATTR_VARIANT.search(tag):
            findings.append(Finding(page.display, line_of(text, start), "visual", f"Badge with a variant: {show(tag)}"))
        if name in ("Card", "LinkCard") and _ATTR_ICON.search(tag):
            findings.append(Finding(page.display, line_of(text, start), "visual", f"{name} with an icon: {show(tag)}"))
    for number, line in enumerate(kept, start=1):
        for match in _COLOUR_CLASS.finditer(line):
            findings.append(Finding(page.display, number, "visual", f"colour class: {match.group(0)}"))
        for match in _SHIELD.finditer(line):
            findings.append(Finding(page.display, number, "visual", f"shield or badge image: {match.group(0)}"))
        emoji = "".join(dict.fromkeys(_EMOJI.findall(line)))
        visible = emoji.replace("\ufe0f", "").replace("\u200d", "").replace("\u20e3", "")
        if emoji:
            codes = " ".join(f"U+{ord(c):04X}" for c in emoji)
            label = f"emoji {visible} ({codes})" if visible else f"emoji code point ({codes})"
            findings.append(Finding(page.display, number, "visual", label))
    return findings


# ------------------------------------------------------------ frontmatter YAML
# An unquoted title or description that holds ": " is not valid YAML, and the
# site build fails on it. Quote the value instead.

_FM_TEXT_KEY = re.compile(r"^(title|description)\s*:(?:\s+(.*))?$")
_YAML_COLON = re.compile(r":(?:[ \t]|$)")
_FM_BLOCK = re.compile(r"^[|>][+-]?\d*\s*(?:#.*)?$")


def check_frontmatter_yaml(page: Page) -> list[Finding]:
    findings: list[Finding] = []
    end = frontmatter_end(page.lines)
    if not end:
        return findings
    key: str | None = None  # the key of the plain (unquoted) scalar being read
    for index in range(1, end - 1):
        line = page.lines[index]
        number = index + 1
        if line.strip() and not line[:1].isspace():
            key = None
            match = _FM_TEXT_KEY.match(line)
            if not match:
                continue
            value = (match.group(2) or "").strip()
            if not value or value[0] in "\"'" or _FM_BLOCK.match(value):
                continue
            key = match.group(1)
            if _YAML_COLON.search(value):
                findings.append(
                    Finding(page.display, number, "frontmatter-yaml", f'unquoted {key} holds ": ", quote it: {show(value)}')
                )
        elif key is not None and line.strip():
            value = line.strip()  # continuation line of the same plain scalar
            if _YAML_COLON.search(value):
                findings.append(
                    Finding(page.display, number, "frontmatter-yaml", f'unquoted {key} holds ": ", quote it: {show(value)}')
                )
    return findings


def check_page(page: Page, labels: LabelIndex | None = None) -> list[Finding]:
    findings: list[Finding] = []
    for segment in page.segments:
        findings.extend(check_segment(segment, page.display, labels))
    findings.extend(check_visual(page))
    findings.extend(check_frontmatter_yaml(page))
    return findings


def check_file(path: Path, root: Path, _args: argparse.Namespace) -> list[Finding]:
    labels, _allowed = label_context(root, DEFAULT_ALLOW)
    return check_page(load_page(path, root), labels)


def main(argv: list[str] | None = None) -> int:
    return run("prose_check", "Check documentation prose against the site writing rules.", check_file, argv)


if __name__ == "__main__":
    sys.exit(main())

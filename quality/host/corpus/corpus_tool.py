#!/usr/bin/env python3
"""Replay corpus tool. Standard library only.

Subcommands:
    check    Validate quality/corpus/manifest.yaml: every field of every entry, unique IDs, the
             sha256 of each committed fixture, and that no GPL public capture is committed.
    redact   Convert a recorder event export (NormalizedEvent proto3 JSON, one per line, with an
             optional first {"context": ...} line) into a replay fixture `<name>.events.jsonl`.
             Identifier hashes become test-salt hashes of synthetic labels, PLMNs become test
             PLMNs, cell identities become small synthetic numbers, and location and raw payload
             fields are removed. The output is checked again before it is written: a string or
             number with 10 or more digits that is not a time or sequence field stops the tool.
    hash     Print the test-salt IdHash (base64, as in proto3 JSON) of a synthetic label.

Exit codes: 0 success, 1 a check failed or redaction refused, 2 bad usage or unreadable input.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import hmac
import json
import re
import sys
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Sequence

TEST_SALT = b"nightjar-test-salt"
ID_HASH_BYTES = 16

REPO_CORPUS = Path(__file__).resolve().parents[2] / "corpus"

SOURCES = (
    "reference-device",
    "lab-srsran",
    "lab-open5gs",
    "devilray-style",
    "snoopsnitch-public",
    "rayhunter-public",
)
GPL_PUBLIC = ("snoopsnitch-public", "rayhunter-public")
ENTRY_KEYS = {"id", "sha256", "source", "license", "labels", "days", "redacted", "path", "url", "fast"}
REQUIRED_KEYS = ("id", "sha256", "source", "license", "labels", "redacted")

MAX_LINE_BYTES = 1024 * 1024
MAX_LINES = 10_000_000
MAX_DEPTH = 64
MAX_ERRORS_SHOWN = 50


# ---------------------------------------------------------------------------------------------
# Restricted YAML reader (the manifest subset only)


class ManifestError(ValueError):
    """The manifest text is outside the supported subset or breaks a rule."""


def _scalar(text: str, line_no: int) -> Any:
    text = text.strip()
    if text == "":
        raise ManifestError(f"line {line_no}: empty value")
    if text[0] in "\"'":
        quote = text[0]
        if len(text) < 2 or text[-1] != quote:
            raise ManifestError(f"line {line_no}: unclosed quote")
        body = text[1:-1]
        if quote == '"':
            try:
                return json.loads(text)
            except json.JSONDecodeError as error:
                raise ManifestError(f"line {line_no}: bad quoted string") from error
        return body.replace("''", "'")
    if text.startswith("["):
        if not text.endswith("]"):
            raise ManifestError(f"line {line_no}: unclosed flow list")
        inner = text[1:-1].strip()
        return [] if inner == "" else [_scalar(part, line_no) for part in inner.split(",")]
    if text in ("true", "false"):
        return text == "true"
    if text in ("null", "~"):
        return None
    if re.fullmatch(r"-?\d+", text):
        return int(text)
    if re.fullmatch(r"-?\d+\.\d+", text):
        return float(text)
    if text[0] in "{&*!|>%@`":
        raise ManifestError(f"line {line_no}: unsupported YAML feature")
    return text


def _strip_comment(line: str) -> str:
    out = []
    quote = ""
    for index, char in enumerate(line):
        if quote:
            if char == quote:
                quote = ""
        elif char in "\"'":
            quote = char
        elif char == "#" and (index == 0 or line[index - 1] in " \t"):
            break
        out.append(char)
    return "".join(out).rstrip()


def parse_manifest_yaml(text: str) -> dict:
    """Parse `entries:` followed by a list of flat mappings. Values are scalars or lists."""
    lines = []
    for number, raw in enumerate(text.splitlines(), start=1):
        if "\t" in raw[: len(raw) - len(raw.lstrip())]:
            raise ManifestError(f"line {number}: tab in indentation")
        stripped = _strip_comment(raw)
        if stripped.strip():
            lines.append((number, len(stripped) - len(stripped.lstrip()), stripped.strip()))
    if not lines:
        raise ManifestError("the manifest is empty")
    number, indent, content = lines[0]
    match = re.fullmatch(r"entries:\s*(.*)", content)
    if indent != 0 or not match:
        raise ManifestError(f"line {number}: the manifest must start with 'entries:'")
    if match.group(1):
        value = _scalar(match.group(1), number)
        if value != [] or len(lines) > 1:
            raise ManifestError(f"line {number}: 'entries' inline value must be [] with nothing after it")
        return {"entries": []}
    entries: list[dict] = []
    current: dict | None = None
    item_indent = -1
    key_indent = -1
    open_list: list | None = None
    open_list_indent = -1
    for number, indent, content in lines[1:]:
        if open_list is not None and indent >= open_list_indent and content.startswith("- ") \
                and indent > key_indent:
            open_list.append(_scalar(content[2:], number))
            continue
        open_list = None
        if content.startswith("- "):
            if item_indent == -1:
                item_indent = indent
            if indent != item_indent:
                raise ManifestError(f"line {number}: list item at the wrong indentation")
            current = {}
            entries.append(current)
            content = content[2:]
            indent = indent + 2
            key_indent = indent
        if current is None:
            raise ManifestError(f"line {number}: expected a list item")
        if indent != key_indent:
            raise ManifestError(f"line {number}: key at the wrong indentation")
        pair = re.fullmatch(r"([A-Za-z_][A-Za-z0-9_]*):(?:\s+(.*))?", content)
        if not pair:
            raise ManifestError(f"line {number}: expected 'key: value'")
        key, value = pair.group(1), pair.group(2)
        if key in current:
            raise ManifestError(f"line {number}: duplicate key {key}")
        if value is None or value == "":
            current[key] = []
            open_list = current[key]
            open_list_indent = indent
        else:
            current[key] = _scalar(value, number)
    return {"entries": entries}


# ---------------------------------------------------------------------------------------------
# Manifest rules


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for block in iter(lambda: handle.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def check_entry(entry: dict, index: int, corpus_dir: Path | None) -> list[str]:
    where = f"entry {index}"
    errors = []
    if not isinstance(entry, dict):
        return [f"{where}: not a mapping"]
    if isinstance(entry.get("id"), str):
        where = f"entry {index} ({entry['id']})"
    for key in sorted(set(entry) - ENTRY_KEYS):
        errors.append(f"{where}: unknown key {key}")
    for key in REQUIRED_KEYS:
        if key not in entry:
            errors.append(f"{where}: missing {key}")
    value = entry.get("id")
    if "id" in entry and not (isinstance(value, str) and re.fullmatch(r"[a-z0-9][a-z0-9-]{2,79}", value)):
        errors.append(f"{where}: id must be lower-case words with dashes")
    value = entry.get("sha256")
    if "sha256" in entry and not (isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value)):
        errors.append(f"{where}: sha256 must be 64 lower-case hex characters")
    source = entry.get("source")
    if "source" in entry and source not in SOURCES:
        errors.append(f"{where}: unknown source {source!r}")
    if "license" in entry and not (isinstance(entry["license"], str) and entry["license"].strip()):
        errors.append(f"{where}: license must be text")
    labels = entry.get("labels")
    if "labels" in entry:
        if not isinstance(labels, list) or not labels:
            errors.append(f"{where}: labels must be a non-empty list")
            labels = []
        elif len(set(map(str, labels))) != len(labels):
            errors.append(f"{where}: labels must be unique")
        for label in labels:
            if not (isinstance(label, str) and re.fullmatch(r"[A-Z][A-Z0-9_]*|benign", label)):
                errors.append(f"{where}: bad label {label!r}")
        if "benign" in labels:
            if len(labels) != 1:
                errors.append(f"{where}: benign cannot be mixed with incident labels")
            days = entry.get("days")
            if isinstance(days, bool) or not isinstance(days, (int, float)) or days <= 0:
                errors.append(f"{where}: benign entries need days > 0")
    if "days" in entry and "benign" not in (labels or []):
        days = entry["days"]
        if isinstance(days, bool) or not isinstance(days, (int, float)) or days <= 0:
            errors.append(f"{where}: days must be > 0")
    if "redacted" in entry and entry["redacted"] is not True:
        errors.append(f"{where}: redacted must be true")
    if "fast" in entry and not isinstance(entry["fast"], bool):
        errors.append(f"{where}: fast must be true or false")
    if source in GPL_PUBLIC:
        if "path" in entry:
            errors.append(f"{where}: GPL public captures are never committed: remove path")
        url = entry.get("url")
        if not (isinstance(url, str) and url.startswith("https://")):
            errors.append(f"{where}: GPL public captures need an https url")
    elif source in SOURCES:
        if "url" in entry:
            errors.append(f"{where}: url is only for GPL public captures")
        path = entry.get("path")
        if not (isinstance(path, str) and re.fullmatch(r"[a-z0-9][a-z0-9._/-]*", path)) or ".." in str(path):
            errors.append(f"{where}: path must be a relative path below quality/corpus")
        elif corpus_dir is not None:
            target = corpus_dir / path
            if not target.is_file():
                errors.append(f"{where}: {path} does not exist")
            elif isinstance(entry.get("sha256"), str) and sha256_file(target) != entry["sha256"]:
                errors.append(f"{where}: sha256 does not match {path}")
    return errors


def check_manifest(manifest: dict, corpus_dir: Path | None) -> list[str]:
    entries = manifest.get("entries")
    if not isinstance(entries, list):
        return ["entries must be a list"]
    errors = []
    seen: set[str] = set()
    for index, entry in enumerate(entries):
        errors += check_entry(entry, index, corpus_dir)
        entry_id = entry.get("id") if isinstance(entry, dict) else None
        if isinstance(entry_id, str):
            if entry_id in seen:
                errors.append(f"entry {index}: duplicate id {entry_id}")
            seen.add(entry_id)
    if corpus_dir is not None and corpus_dir.is_dir():
        gpl = {e.get("sha256") for e in entries if isinstance(e, dict) and e.get("source") in GPL_PUBLIC}
        gpl.discard(None)
        if gpl:
            for file in sorted(corpus_dir.rglob("*")):
                if file.is_file() and sha256_file(file) in gpl:
                    errors.append(f"{file.relative_to(corpus_dir)} is a GPL public capture: never commit it")
    return errors


# ---------------------------------------------------------------------------------------------
# Redaction


class RedactionError(ValueError):
    """The input cannot be redacted safely. The message never holds the offending value."""


def test_salt_hash(label: str) -> str:
    digest = hmac.new(TEST_SALT, label.encode("utf-8"), hashlib.sha256).digest()[:ID_HASH_BYTES]
    return base64.b64encode(digest).decode("ascii")


def _norm(key: str) -> str:
    """snake_case and lowerCamelCase keys to one form: lower case without underscores."""
    return key.replace("_", "").lower()


LOCATION_KEYS = {"lat", "lon", "lng", "latitude", "longitude", "altitude", "accuracy", "location",
                 "gps", "gpsfix", "fix", "bearing", "speed"}
DROP_KEYS = {"raw", "rawpdu", "pdu", "payload", "frame", "bytes", "text", "f3text", "message", "args",
             "rawargs", "imsi", "imei", "msisdn", "iccid", "supi", "suci", "phonenumber", "number",
             "ssid", "bssid", "macaddress"}
CELL_KEYS = {"ci", "eci", "nci", "cid", "cellid", "cellidentity", "lac", "tac", "gci", "ecgi", "ncgi"}
PLMN_STRING_KEYS = {"plmn", "homeplmn", "registeredplmn", "servingplmn", "plmnid"}
DIGIT_RUN = re.compile(r"\d{10,}")


def _is_time_or_seq(key: str) -> bool:
    norm = _norm(key)
    return norm.startswith("ts") or norm.endswith(("ns", "ms", "us", "seq", "seqs", "time")) \
        or norm in ("seq", "version", "count")


def _same_type(original: Any, text: str) -> Any:
    """A number stays a number (proto3 JSON uint32), a string stays a string."""
    return int(text) if isinstance(original, int) and not isinstance(original, bool) else text


@dataclass
class Redactor:
    hashes: dict[tuple[str, str], str] = field(default_factory=dict)
    hash_counts: dict[str, int] = field(default_factory=dict)
    mccs: dict[str, str] = field(default_factory=dict)
    mncs: dict[tuple[str, str], str] = field(default_factory=dict)
    cells: dict[tuple[str, Any], int] = field(default_factory=dict)
    dropped: dict[str, int] = field(default_factory=dict)

    def _drop(self, key: str) -> None:
        self.dropped[key] = self.dropped.get(key, 0) + 1

    def _hash(self, key: str, value: Any) -> dict:
        original = json.dumps(value, sort_keys=True)
        kind = _norm(key)
        mapping_key = (kind, original)
        if mapping_key not in self.hashes:
            count = self.hash_counts.get(kind, 0) + 1
            self.hash_counts[kind] = count
            self.hashes[mapping_key] = test_salt_hash(f"{kind}-{count}")
        return {"value": self.hashes[mapping_key]}

    def _mcc(self, mcc: str) -> str:
        if mcc not in self.mccs:
            self.mccs[mcc] = f"{len(self.mccs) + 1:03d}"
        return self.mccs[mcc]

    def _mnc(self, mcc: str, mnc: str) -> str:
        if (mcc, mnc) not in self.mncs:
            used = sum(1 for (m, _) in self.mncs if m == mcc)
            self.mncs[(mcc, mnc)] = f"{used + 1:02d}"
        return self.mncs[(mcc, mnc)]

    def _plmn_string(self, value: str) -> str:
        match = re.fullmatch(r"(\d{3})[-/ ]?(\d{2,3})", value.strip())
        if not match:
            raise RedactionError("a PLMN field has an unknown form")
        mcc, mnc = match.groups()
        return f"{self._mcc(mcc)}{self._mnc(mcc, mnc)}"

    def _cell(self, key: str, value: Any) -> Any:
        mapping_key = (_norm(key), json.dumps(value))
        if mapping_key not in self.cells:
            self.cells[mapping_key] = sum(1 for (k, _) in self.cells if k == mapping_key[0]) + 1
        number = self.cells[mapping_key]
        return str(number) if isinstance(value, str) else number

    def redact(self, value: Any, key: str = "", depth: int = 0) -> Any:
        if depth > MAX_DEPTH:
            raise RedactionError("the event nests too deep")
        if isinstance(value, dict):
            out: dict = {}
            has_mcc = "mcc" in value and "mnc" in value
            for child_key, child in value.items():
                norm = _norm(child_key)
                if norm in LOCATION_KEYS or norm in DROP_KEYS:
                    self._drop(child_key)
                    continue
                if norm.endswith("hash") and isinstance(child, dict):
                    out[child_key] = self._hash(child_key, child)
                elif norm.endswith("hash") and isinstance(child, list):
                    out[child_key] = [self._hash(child_key, item) for item in child]
                elif has_mcc and norm == "mcc":
                    out[child_key] = _same_type(child, self._mcc(str(child)))
                elif has_mcc and norm == "mnc":
                    out[child_key] = _same_type(child, self._mnc(str(value["mcc"]), str(child)))
                elif norm in PLMN_STRING_KEYS and isinstance(child, str):
                    out[child_key] = self._plmn_string(child)
                elif norm in CELL_KEYS and isinstance(child, (int, str)) and not isinstance(child, bool):
                    out[child_key] = self._cell(child_key, child)
                else:
                    out[child_key] = self.redact(child, child_key, depth + 1)
            return out
        if isinstance(value, list):
            return [self.redact(item, key, depth + 1) for item in value]
        return value


def verify_clean(value: Any, path: str = "$", key: str = "") -> None:
    """Refuse any long digit run that is not a time or sequence value or a generated hash."""
    if isinstance(value, dict):
        for child_key, child in value.items():
            if _norm(child_key).endswith("hash"):
                continue
            verify_clean(child, f"{path}.{child_key}", child_key)
    elif isinstance(value, list):
        for index, item in enumerate(value):
            verify_clean(item, f"{path}[{index}]", key)
    elif isinstance(value, bool) or value is None:
        return
    elif isinstance(value, (int, float, str)):
        if not _is_time_or_seq(key) and DIGIT_RUN.search(str(value)):
            raise RedactionError(f"{path} holds a run of 10 or more digits (possible identifier)")


def redact_lines(lines, redactor: Redactor) -> list[str]:
    out = []
    for number, line in enumerate(lines, start=1):
        if number > MAX_LINES:
            raise RedactionError(f"more than {MAX_LINES} lines")
        if len(line.encode("utf-8")) > MAX_LINE_BYTES:
            raise RedactionError(f"line {number}: longer than {MAX_LINE_BYTES} bytes")
        if not line.strip():
            continue
        try:
            event = json.loads(line)
        except json.JSONDecodeError as error:
            raise RedactionError(f"line {number}: not JSON ({error.msg})") from None
        if not isinstance(event, dict):
            raise RedactionError(f"line {number}: not a JSON object")
        if "context" in event and number != 1:
            raise RedactionError(f"line {number}: a context line is allowed only as line 1")
        try:
            cleaned = redactor.redact(event)
            verify_clean(cleaned)
        except RedactionError as error:
            raise RedactionError(f"line {number}: {error}") from None
        out.append(json.dumps(cleaned, ensure_ascii=False, separators=(",", ":")))
    if not out:
        raise RedactionError("the export holds no events")
    return out


# ---------------------------------------------------------------------------------------------
# Commands


def cmd_check(args) -> int:
    manifest_path = Path(args.manifest)
    try:
        manifest = parse_manifest_yaml(manifest_path.read_text(encoding="utf-8"))
    except OSError as error:
        print(f"cannot read {manifest_path}: {error}")
        return 2
    except ManifestError as error:
        print(f"FAIL: {error}")
        return 1
    errors = check_manifest(manifest, Path(args.corpus_dir))
    for error in errors[:MAX_ERRORS_SHOWN]:
        print(f"FAIL: {error}")
    if len(errors) > MAX_ERRORS_SHOWN:
        print(f"and {len(errors) - MAX_ERRORS_SHOWN} more")
    if errors:
        return 1
    print(f"OK: {len(manifest['entries'])} entries")
    return 0


def cmd_redact(args) -> int:
    if not re.fullmatch(r"[a-z0-9][a-z0-9-]{2,79}", args.name):
        print("the name must be lower-case words with dashes")
        return 2
    source = Path(args.input)
    out_dir = Path(args.out_dir)
    target = out_dir / f"{args.name}.events.jsonl"
    if target.exists():
        print(f"{target} exists. Choose another name.")
        return 2
    try:
        with open(source, encoding="utf-8") as handle:
            lines = redact_lines(handle, Redactor())
    except OSError as error:
        print(f"cannot read {source}: {error}")
        return 2
    except UnicodeDecodeError:
        print(f"{source} is not UTF-8 text")
        return 2
    except RedactionError as error:
        print(f"REFUSED: {error}")
        return 1
    out_dir.mkdir(parents=True, exist_ok=True)
    target.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")
    digest = sha256_file(target)
    print(f"Wrote {target} ({len(lines)} lines).")
    print("Manifest entry (set labels, days and fast):")
    print(f"  - id: {args.name}")
    print(f"    sha256: {digest}")
    print(f"    source: {args.source}")
    print(f"    license: {args.license}")
    print("    labels: [benign]")
    print("    days: 1")
    print("    redacted: true")
    print(f"    path: {args.name}.events.jsonl")
    return 0


def cmd_hash(args) -> int:
    print(test_salt_hash(args.label))
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)
    check = sub.add_parser("check", help="validate the corpus manifest")
    check.add_argument("--manifest", default=str(REPO_CORPUS / "manifest.yaml"))
    check.add_argument("--corpus-dir", default=str(REPO_CORPUS))
    check.set_defaults(func=cmd_check)
    redact = sub.add_parser("redact", help="turn a recorder export into a replay fixture")
    redact.add_argument("input")
    redact.add_argument("out_dir")
    redact.add_argument("--name", required=True)
    redact.add_argument("--source", default="reference-device",
                        choices=[s for s in SOURCES if s not in GPL_PUBLIC])
    redact.add_argument("--license", default="GPL-3.0-only")
    redact.set_defaults(func=cmd_redact)
    hashing = sub.add_parser("hash", help="test-salt IdHash of a synthetic label")
    hashing.add_argument("label")
    hashing.set_defaults(func=cmd_hash)
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())

#!/usr/bin/env bash
# Checks the committed golden test sets of the bridge decoders for personal identifiers.
#
# Usage: ci/golden-redaction-check.sh
#
# The golden sets are frames from real device captures. The extractor that made them removed
# or replaced every identifier with a fixed test value before the files were written. This
# check scans the committed files again, so a golden file with a real identifier cannot merge.
# It reads only files under the golden folders of this checkout, never a path outside it.
#
# It scans these folders:
#   crates/nj-f3/tests/golden, crates/nj-meta/tests/golden,
#   crates/nj-logpkt/tests/golden, crates/nj-diag/tests/golden
#
# A file fails the check when it holds any of these:
#   * an identifier name (IMSI, IMEI, IMEISV, MSISDN, ICCID, TMSI, P-TMSI, GUTI, SUCI, SUPI)
#     followed within a few characters by a number that is not a fixed test value;
#   * an ICCID-shaped number: 19 or 20 digits that start with 89 and pass the Luhn check.
# A 15-digit number alone is not a hit: the decoded debug lines start with 15-digit modem
# timestamps. An identifier value is found by the identifier name in front of it.
# The fixed test values are the test network (MCC 001, MNC 01), for example the IMSI
# 001010000000001, and numbers that are only zeros.
#
# Binary files (.qmdl, .bin, .cfg) are scanned as text after HDLC unescaping, so printable
# identifiers inside frames are found too.
#
# Exit status: 0 when no file has a hit, 1 when a file has a hit, 2 on a usage or input error.
# The hit lines show the file, the line number and the rule, never the value itself.
set -euo pipefail

cd "$(dirname "$0")/.."

folders=(
    crates/nj-f3/tests/golden
    crates/nj-meta/tests/golden
    crates/nj-logpkt/tests/golden
    crates/nj-diag/tests/golden
)

if [[ "$#" -gt 0 ]]; then
    echo "golden-redaction-check: takes no arguments" >&2
    exit 2
fi

if ! command -v python3 > /dev/null 2>&1; then
    echo "golden-redaction-check: python3 is required" >&2
    exit 2
fi

python3 -I - "${folders[@]}" << 'PY'
import os
import re
import sys

NAMES = r"(?:imeisv|imsi|imei|msisdn|iccid|p-?tmsi|tmsi|guti|suci|supi)"
# An identifier name, then up to 16 characters that are not digits or line ends, then a number.
NAMED_NUMBER = re.compile(NAMES + r"[^0-9\r\n]{0,16}?(0x[0-9a-f]+|[0-9]{4,})", re.IGNORECASE)
LONG_NUMBER = re.compile(r"(?<![0-9])([0-9]{15,20})(?![0-9])")
BINARY_SUFFIXES = (".qmdl", ".bin", ".cfg")
MAX_FILE_BYTES = 64 * 1024 * 1024


def is_test_value(value: str) -> bool:
    digits = value.lower()
    if digits.startswith("0x"):
        digits = digits[2:]
        return set(digits) <= {"0"} or set(digits) <= {"f"}
    if set(digits) <= {"0"}:
        return True
    # The test network: MCC 001 and MNC 01 (also as 001 01 with a three-digit MNC 010).
    return digits.startswith("00101")


def luhn_ok(digits: str) -> bool:
    total = 0
    for index, char in enumerate(reversed(digits)):
        value = ord(char) - 48
        if index % 2 == 1:
            value *= 2
            if value > 9:
                value -= 9
        total += value
    return total % 10 == 0


def hdlc_unescape(data: bytes) -> bytes:
    out = bytearray()
    escaped = False
    for byte in data:
        if escaped:
            out.append(byte ^ 0x20)
            escaped = False
        elif byte == 0x7D:
            escaped = True
        elif byte == 0x7E:
            out.append(0x0A)
        else:
            out.append(byte)
    return bytes(out)


def scan_text(path: str, text: str, hits: list) -> None:
    for number, line in enumerate(text.splitlines(), start=1):
        for match in NAMED_NUMBER.finditer(line):
            if not is_test_value(match.group(1)):
                hits.append(f"{path}:{number}: identifier name followed by a value that is not a test value")
        for match in LONG_NUMBER.finditer(line):
            value = match.group(1)
            if is_test_value(value):
                continue
            if len(value) in (19, 20) and value.startswith("89") and luhn_ok(value):
                hits.append(f"{path}:{number}: ICCID-shaped number")


def main() -> int:
    hits = []
    scanned = 0
    for folder in sys.argv[1:]:
        if not os.path.isdir(folder):
            continue
        for root, dirs, files in os.walk(folder):
            dirs.sort()
            for name in sorted(files):
                path = os.path.join(root, name)
                if os.path.islink(path):
                    hits.append(f"{path}: is a symbolic link")
                    continue
                size = os.path.getsize(path)
                if size > MAX_FILE_BYTES:
                    hits.append(f"{path}: larger than {MAX_FILE_BYTES} bytes, not scanned")
                    continue
                with open(path, "rb") as handle:
                    data = handle.read()
                if name.lower().endswith(BINARY_SUFFIXES):
                    data = hdlc_unescape(data)
                scan_text(path, data.decode("latin-1"), hits)
                scanned += 1
    for hit in hits:
        print(f"golden-redaction-check: {hit}", file=sys.stderr)
    if hits:
        print(f"golden-redaction-check: {len(hits)} hits in {scanned} files", file=sys.stderr)
        return 1
    print(f"golden-redaction-check: {scanned} files, no identifier found")
    return 0


sys.exit(main())
PY

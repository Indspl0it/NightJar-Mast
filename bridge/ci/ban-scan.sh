#!/usr/bin/env bash
# Scans the bridge source tree for `unsafe` code outside the one crate that may hold it.
#
# Usage: ci/ban-scan.sh
#
# The bridge keeps one write ban: the IMEI. The guarded writer and the DIAG allow-list refuse
# it, and their tests prove it. This scan covers the memory-safety rule:
#
#   * the `unsafe` keyword in any crate except nj-qrtr (the socket and FFI crate, which also holds
#     the memory map and the atomic store of the ring buffer in `mapping.rs`), and
#     `allow(unsafe_code)` anywhere except the files of that crate that hold those blocks.
#
# Test and fuzz folders are not scanned.
#
# Exit status: 0 when nothing is found, 1 when a file has a hit, 2 on a usage error. A hit line
# shows the file, the line number and the rule.
set -euo pipefail

cd "$(dirname "$0")/.."

if [[ "$#" -gt 0 ]]; then
    echo "ban-scan: takes no arguments" >&2
    exit 2
fi

if ! command -v python3 > /dev/null 2>&1; then
    echo "ban-scan: python3 is required" >&2
    exit 2
fi

python3 -I - << 'PY'
import os
import re
import sys

# The crates that may hold `unsafe` blocks. Each block needs a `// SAFETY:` comment (clippy).
UNSAFE_CRATES = ("crates/nj-qrtr/",)
# The only files that may allow the `unsafe_code` lint below the crate level.
UNSAFE_ALLOW_FILES = {
    "crates/nj-qrtr/src/mapping.rs",
    "crates/nj-qrtr/src/props.rs",
    "crates/nj-qrtr/src/sys.rs",
    "crates/nj-qrtr/src/uevent.rs",
}
UNSAFE_WORD = re.compile(r"\bunsafe\b")
# A string on one line. The text of a string is not code: an error text can hold the word.
STRING_LITERAL = re.compile(r'"(?:[^"\\]|\\.)*"')
UNSAFE_ALLOW = re.compile(r"allow\(\s*unsafe_code\b")
SKIP_DIRS = {"tests", "fuzz", "target", "benches"}
# A top-level test module: `#[cfg(test)]`, maybe more attribute lines, then `mod tests`.
TEST_MODULE = re.compile(r"^#\[cfg\(test\)\][ \t]*\r?\n(?:[ \t]*#.*\r?\n)*(?:pub(?:\([^)]*\))?[ \t]+)?mod tests\b", re.MULTILINE
)


def scanned_files():
    for root, dirs, files in os.walk("crates"):
        dirs[:] = sorted(d for d in dirs if d not in SKIP_DIRS)
        for name in sorted(files):
            if name.endswith(".rs"):
                yield os.path.join(root, name).replace(os.sep, "/")
    for root, dirs, files in os.walk("ci"):
        dirs.sort()
        for name in sorted(files):
            if name.endswith(".sh") and name != "ban-scan.sh":
                yield os.path.join(root, name).replace(os.sep, "/")


def strip_test_module(text: str) -> str:
    """Drops a trailing `#[cfg(test)]` module: unit tests hold banned values on purpose."""
    match = TEST_MODULE.search(text)
    return text if match is None else text[: match.start()]


def main() -> int:
    hits = []
    count = 0
    for path in scanned_files():
        with open(path, encoding="utf-8", errors="replace") as handle:
            text = handle.read()
        count += 1
        if path.endswith(".rs"):
            text = strip_test_module(text)
        lines = text.splitlines()
        for number, line in enumerate(lines, start=1):
            stripped = line.lstrip()
            # An attribute line starts with "#": the allow rule reads it before the comment skip.
            if path.endswith(".rs") and UNSAFE_ALLOW.search(line) and path not in UNSAFE_ALLOW_FILES:
                hits.append(f"{path}:{number}: allows unsafe_code outside the files that hold unsafe blocks")
            if stripped.startswith("//") or stripped.startswith("#"):
                continue
            if path.endswith(".rs") and not path.startswith(UNSAFE_CRATES):
                code = STRING_LITERAL.sub('""', line).split("//", 1)[0]
                if UNSAFE_WORD.search(code):
                    hits.append(f"{path}:{number}: unsafe code outside nj-qrtr")
    for hit in hits:
        print(f"ban-scan: {hit}", file=sys.stderr)
    if hits:
        print(f"ban-scan: {len(hits)} hits in {count} files", file=sys.stderr)
        return 1
    print(f"ban-scan: {count} files, no unsafe code outside nj-qrtr")
    return 0


sys.exit(main())
PY

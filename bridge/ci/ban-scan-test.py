#!/usr/bin/env python3
"""Self-test of ci/ban-scan.sh: the unsafe rules and the allow rule, on small fake trees.

Run: python3 ci/ban-scan-test.py   (from the bridge folder; exit 0 when every case behaves)

It extracts the Python body of ban-scan.sh, builds a fake `crates/` tree in a temporary folder and
checks that the scan exits 0 or 1 as the rules say. Nothing in the real tree is read or changed.
"""

import os
import subprocess
import sys
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = (HERE / "ban-scan.sh").read_text(encoding="utf-8")
BODY = SCRIPT.split("<< 'PY'\n", 1)[1].rsplit("\nPY", 1)[0]


def scan(files: dict[str, str]) -> tuple[int, str]:
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        (root / "ci").mkdir()
        for rel, text in files.items():
            path = root / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding="utf-8")
        script = root / "scan.py"
        script.write_text(BODY, encoding="utf-8")
        result = subprocess.run(
            [sys.executable, "-I", str(script)], cwd=root, capture_output=True, text=True
        )
        return result.returncode, result.stderr


CASES = [
    # name, files, expected exit code
    ("unsafe in the socket crate passes", {"crates/nj-qrtr/src/sys.rs": "fn a() { unsafe { x() } }\n"}, 0),
    (
        "the word in a string is not code",
        {"crates/nj-other/src/lib.rs": 'pub const OP: &str = "folder unsafe";\n'},
        0,
    ),
    (
        "the keyword after a string is still found",
        {"crates/nj-other/src/lib.rs": 'fn a() { let s = "x"; unsafe { y() } }\n'},
        1,
    ),
    (
        "the map statements in the socket crate pass",
        {"crates/nj-qrtr/src/mapping.rs": "#[allow(unsafe_code)]\nlet m = unsafe { y() };\n"},
        0,
    ),
    (
        "unsafe in the ring crate fails",
        {"crates/nj-ringbuf/src/ring/mod.rs": "#[allow(unsafe_code)]\nlet m = unsafe { y() };\n"},
        1,
    ),
    ("unsafe in another crate fails", {"crates/nj-core/src/lib.rs": "fn a() { unsafe { x() } }\n"}, 1),
    ("a crate-level allow elsewhere fails", {"crates/nj-core/src/lib.rs": "#![allow(unsafe_code)]\n"}, 1),
    (
        "a module-wide allow in the ring crate root fails",
        {"crates/nj-ringbuf/src/lib.rs": "#[allow(unsafe_code)]\npub mod ring;\n"},
        1,
    ),
    (
        "forbid, comments and names that contain the word pass",
        {
            "crates/nj-core/src/lib.rs": "#![forbid(unsafe_code)]\n// unsafe in a comment\n"
            "/// the unsafe word\nfn unsafe_ok() {}\n"
        },
        0,
    ),
    (
        "unsafe in a test module of another crate passes",
        {"crates/nj-core/src/lib.rs": "fn a() {}\n#[cfg(test)]\nmod tests {\n    fn t() { unsafe { x() } }\n}\n"},
        0,
    ),
]


def main() -> int:
    failed = 0
    for name, files, expected in CASES:
        code, err = scan(files)
        ok = code == expected
        failed += 0 if ok else 1
        print(f"{'ok  ' if ok else 'FAIL'} {name} (exit {code}, want {expected})")
        if not ok:
            print(err, file=sys.stderr)
    return 1 if failed else 0


if __name__ == "__main__":
    os.chdir(HERE.parent)
    sys.exit(main())

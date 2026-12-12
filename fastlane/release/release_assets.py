#!/usr/bin/env python3
"""Release helper for the release workflow.

Commands (every failure exits with a non-zero code and a one-line reason on stderr):

  check-unsigned  APK            Fail when the APK holds any signature.
  sums            DIR            Write SHA256SUMS for every file in DIR.

The script never reads or prints a private key. It needs only Python 3.9+.
"""

from __future__ import annotations

import argparse
import hashlib
import re
import struct
import sys
import zipfile
from pathlib import Path

SUMS_NAME = "SHA256SUMS"
SIGNING_BLOCK_MAGIC = b"APK Sig Block 42"
EOCD_SIGNATURE = b"PK\x05\x06"
EOCD_LENGTH = 22
ZIP64_MARKER = 0xFFFFFFFF
SIGNATURE_ENTRY = re.compile(r"^META-INF/[^/]+\.(SF|RSA|DSA|EC)$", re.IGNORECASE)


class ReleaseError(Exception):
    """A condition that must stop the release."""


# ---------------------------------------------------------------- commands


def find_end_record(tail: bytes) -> int:
    """Index of the last end-of-archive record in the tail that is valid.

    A record is valid when its comment length reaches exactly the end of the data. This skips
    a lookalike inside the archive comment.
    """
    end = len(tail)
    while True:
        index = tail.rfind(EOCD_SIGNATURE, 0, end)
        if index < 0:
            raise ReleaseError("The APK has no end-of-archive record.")
        if index + EOCD_LENGTH <= len(tail):
            (comment_length,) = struct.unpack_from("<H", tail, index + 20)
            if index + EOCD_LENGTH + comment_length == len(tail):
                return index
        end = index + len(EOCD_SIGNATURE) - 1  # search again below this position


def has_signing_block(apk: Path) -> bool:
    """True when the APK holds an APK Signature Scheme v2 or later block before its central directory."""
    size = apk.stat().st_size
    with apk.open("rb") as handle:
        window = min(size, 65535 + 22)
        handle.seek(size - window)
        tail = handle.read()
        eocd = find_end_record(tail)
        (directory_offset,) = struct.unpack_from("<I", tail, eocd + 16)
        if directory_offset == ZIP64_MARKER:
            raise ReleaseError("The APK uses Zip64 offsets. This check cannot read them, so the release stops.")
        if directory_offset < len(SIGNING_BLOCK_MAGIC) + 8 or directory_offset > size:
            return False
        handle.seek(directory_offset - len(SIGNING_BLOCK_MAGIC))
        return handle.read(len(SIGNING_BLOCK_MAGIC)) == SIGNING_BLOCK_MAGIC


def check_unsigned(apk: Path) -> None:
    if not apk.is_file():
        raise ReleaseError(f"The APK {apk} does not exist.")
    try:
        with zipfile.ZipFile(apk) as archive:
            names = [info.filename for info in archive.infolist()]
    except zipfile.BadZipFile as error:
        raise ReleaseError(f"Cannot read the APK {apk.name}.") from error
    signed = [name for name in names if SIGNATURE_ENTRY.match(name)]
    if signed:
        raise ReleaseError(f"The APK holds a signature file ({signed[0]}). CI must never sign the APK.")
    if has_signing_block(apk):
        raise ReleaseError("The APK holds an APK signing block. CI must never sign the APK.")


def write_sums(directory: Path) -> None:
    if not directory.is_dir():
        raise ReleaseError(f"The folder {directory} does not exist.")
    files = sorted(
        (p for p in directory.iterdir() if p.name != SUMS_NAME),
        key=lambda p: p.name.encode("utf-8"),
    )
    if not files:
        raise ReleaseError("There are no files to list in SHA256SUMS.")
    lines = []
    for path in files:
        if path.is_symlink() or not path.is_file():
            raise ReleaseError(f"{path.name} is not a plain file.")
        if " " in path.name or "\n" in path.name or "*" in path.name:
            raise ReleaseError(f"The file name {path.name!r} is not allowed in SHA256SUMS.")
        digest = hashlib.sha256()
        with path.open("rb") as handle:
            for block in iter(lambda: handle.read(1024 * 1024), b""):
                digest.update(block)
        lines.append(f"{digest.hexdigest()}  {path.name}\n")
    (directory / SUMS_NAME).write_text("".join(lines), encoding="ascii", newline="\n")


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = parser.add_subparsers(dest="command", required=True)
    unsigned = sub.add_parser("check-unsigned")
    unsigned.add_argument("apk", type=Path)
    sums = sub.add_parser("sums")
    sums.add_argument("directory", type=Path)
    args = parser.parse_args(argv)
    try:
        if args.command == "check-unsigned":
            check_unsigned(args.apk)
        else:
            write_sums(args.directory)
    except ReleaseError as error:
        print(f"::error::{error}", file=sys.stderr)
        return 1
    except OSError as error:
        print(f"::error::File error: {error.__class__.__name__}.", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

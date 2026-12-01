#!/usr/bin/env python3
"""Release helper for the release workflow.

Commands (every failure exits with a non-zero code and a one-line reason on stderr):

  check-unsigned  APK            Fail when the APK holds any signature.
  verify-data     APK ...        Check the data signatures and the data public key in the APK.
                                 Write the data bundle and the key fingerprint file.
  sums            DIR            Write SHA256SUMS for every file in DIR.

The script never reads or prints a private key. It needs only Python 3.9+ and OpenSSL 3.
"""

from __future__ import annotations

import argparse
import base64
import fnmatch
import hashlib
import re
import struct
import subprocess
import sys
import tempfile
import time
import zipfile
from pathlib import Path

# Ed25519 SubjectPublicKeyInfo: this fixed header, then the 32-byte key.
SPKI_PREFIX = bytes.fromhex("302a300506032b6570032100")
SPKI_LENGTH = len(SPKI_PREFIX) + 32
ASSETS_PREFIX = "assets/"
PUBLIC_KEY_ENTRY = "assets/security/data-signing.pub"
SIGNATURE_SUFFIX = ".sig"
SIGNATURE_LENGTH = 64
DATA_BUNDLE_NAME = "nightjar-mast-data-signed.zip"
FINGERPRINT_NAME = "data-signing-key.fingerprint"
SUMS_NAME = "SHA256SUMS"
SIGNING_BLOCK_MAGIC = b"APK Sig Block 42"
EOCD_SIGNATURE = b"PK\x05\x06"
EOCD_LENGTH = 22
ZIP64_MARKER = 0xFFFFFFFF
MAX_ENTRY_BYTES = 256 * 1024 * 1024
MAX_EPOCH_DIGITS = 12
ZIP_MIN_EPOCH = 315532800  # 1980-01-01, the earliest time a zip entry can hold.
SIGNATURE_ENTRY = re.compile(r"^META-INF/[^/]+\.(SF|RSA|DSA|EC)$", re.IGNORECASE)


class ReleaseError(Exception):
    """A condition that must stop the release."""


# ---------------------------------------------------------------- key handling


def parse_public_key(text: str) -> bytes:
    """Return the DER bytes of a base64 Ed25519 SubjectPublicKeyInfo, or raise."""
    compact = "".join(text.split())
    try:
        der = base64.b64decode(compact, validate=True)
    except ValueError as error:
        raise ReleaseError("The data public key is not valid base64.") from error
    if len(der) != SPKI_LENGTH or not der.startswith(SPKI_PREFIX):
        raise ReleaseError("The data public key is not an Ed25519 SubjectPublicKeyInfo value.")
    return der


def fingerprint(der: bytes) -> str:
    """SHA-256 of the DER key, as upper-case hex pairs separated by colons."""
    digest = hashlib.sha256(der).hexdigest().upper()
    return ":".join(digest[i : i + 2] for i in range(0, len(digest), 2))


def to_pem(der: bytes) -> str:
    body = base64.b64encode(der).decode("ascii")
    lines = [body[i : i + 64] for i in range(0, len(body), 64)]
    return "-----BEGIN PUBLIC KEY-----\n" + "\n".join(lines) + "\n-----END PUBLIC KEY-----\n"


def require_openssl3() -> None:
    try:
        out = subprocess.run(["openssl", "version"], capture_output=True, text=True, check=False, timeout=30).stdout
    except (OSError, subprocess.SubprocessError) as error:
        raise ReleaseError("OpenSSL is not available.") from error
    match = re.search(r"OpenSSL\s+(\d+)\.", out)
    if match is None or int(match.group(1)) < 3:
        raise ReleaseError("OpenSSL 3 or later is required to check Ed25519 signatures.")


def verify_signature(pem_path: Path, data: bytes, signature: bytes, scratch: Path) -> bool:
    """True when the Ed25519 signature is valid for the data."""
    if len(signature) != SIGNATURE_LENGTH:
        return False
    data_path = scratch / "data.bin"
    sig_path = scratch / "data.sig"
    data_path.write_bytes(data)
    sig_path.write_bytes(signature)
    try:
        result = subprocess.run(
            ["openssl", "pkeyutl", "-verify", "-pubin", "-inkey", str(pem_path), "-rawin", "-in", str(data_path), "-sigfile", str(sig_path)],
            capture_output=True,
            check=False,
            timeout=120,
        )
    except (OSError, subprocess.SubprocessError) as error:
        raise ReleaseError("OpenSSL failed while it checked a signature.") from error
    return result.returncode == 0


# ---------------------------------------------------------------- zip handling


def safe_entry_name(name: str) -> bool:
    if not name or name.startswith("/") or "\\" in name or "\x00" in name:
        return False
    return all(part not in ("", ".", "..") for part in name.rstrip("/").split("/"))


def read_entries(apk: Path, prefix: str) -> dict[str, bytes]:
    """Read every file entry below the prefix. Fails on duplicates, unsafe names and huge entries."""
    entries: dict[str, bytes] = {}
    try:
        archive = zipfile.ZipFile(apk)
    except (OSError, zipfile.BadZipFile) as error:
        raise ReleaseError(f"Cannot read the APK {apk.name}.") from error
    with archive:
        for info in archive.infolist():
            if not info.filename.startswith(prefix) or info.is_dir():
                continue
            if not safe_entry_name(info.filename):
                raise ReleaseError(f"The APK holds an entry with an unsafe name: {info.filename!r}.")
            if info.filename in entries:
                raise ReleaseError(f"The APK holds the entry {info.filename} twice.")
            if info.file_size > MAX_ENTRY_BYTES:
                raise ReleaseError(f"The APK entry {info.filename} is too large.")
            entries[info.filename] = archive.read(info)
    return entries


def parse_epoch(text: str) -> int:
    value = text.strip()
    if not value or len(value) > MAX_EPOCH_DIGITS or not value.isdigit():
        raise ReleaseError("The build time must be a whole number of seconds.")
    return int(value)


def write_deterministic_zip(target: Path, files: dict[str, bytes], epoch: int) -> None:
    """Zip with sorted entries, a fixed time and fixed permissions, so equal input gives equal bytes."""
    stamp = time.gmtime(max(epoch, ZIP_MIN_EPOCH))[:6]
    # A zip stores even seconds only.
    stamp = (*stamp[:5], stamp[5] - stamp[5] % 2)
    with zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for name in sorted(files):
            info = zipfile.ZipInfo(name, date_time=stamp)
            info.compress_type = zipfile.ZIP_DEFLATED
            info.create_system = 3
            info.external_attr = 0o644 << 16
            archive.writestr(info, files[name], compresslevel=9)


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


def read_exempt_patterns(path: Path | None) -> list[str]:
    """Patterns (relative to assets/) of files that need no signature. One per line, # starts a comment."""
    if path is None:
        return []
    try:
        lines = path.read_text(encoding="utf-8").splitlines()
    except OSError as error:
        raise ReleaseError(f"Cannot read the exempt list {path}.") from error
    return [line.strip() for line in lines if line.strip() and not line.strip().startswith("#")]


def verify_data(apk: Path, pinned_public_key: str, out_dir: Path, epoch_text: str, exempt: list[str] | None = None) -> None:
    """Check data signatures and key in the APK. Write the data bundle and the fingerprint file.

    Every file under assets/ needs a detached signature, except the public key, signature files
    and files that match a pattern in `exempt`.
    """
    exempt = exempt or []
    epoch = parse_epoch(epoch_text)
    pinned = parse_public_key(pinned_public_key)
    require_openssl3()
    entries = read_entries(apk, ASSETS_PREFIX)

    embedded = entries.get(PUBLIC_KEY_ENTRY)
    if embedded is None:
        raise ReleaseError("The APK has no data public key (assets/security/data-signing.pub). The data files are not signed.")
    if parse_public_key(embedded.decode("ascii", errors="replace")) != pinned:
        raise ReleaseError("The data public key in the APK is not the release data public key.")

    signatures = {n: d for n, d in entries.items() if n.endswith(SIGNATURE_SUFFIX)}
    unsigned = sorted(
        name
        for name in entries
        if name != PUBLIC_KEY_ENTRY
        and not name.endswith(SIGNATURE_SUFFIX)
        and name + SIGNATURE_SUFFIX not in entries
        and not any(fnmatch.fnmatchcase(name[len(ASSETS_PREFIX) :], pattern) for pattern in exempt)
    )
    if unsigned:
        shown = ", ".join(unsigned[:5])
        raise ReleaseError(f"{len(unsigned)} data file(s) have no signature (first: {shown}). Sign them or list them as exempt.")
    bundle: dict[str, bytes] = {}
    with tempfile.TemporaryDirectory() as scratch_text:
        scratch = Path(scratch_text)
        pem = scratch / "key.pem"
        pem.write_text(to_pem(pinned), encoding="ascii")
        for sig_name in sorted(signatures):
            data_name = sig_name[: -len(SIGNATURE_SUFFIX)]
            data = entries.get(data_name)
            if data is None:
                raise ReleaseError(f"The signature {sig_name} has no data file.")
            if not verify_signature(pem, data, signatures[sig_name], scratch):
                raise ReleaseError(f"The signature of {data_name} does not verify with the release data public key.")
            bundle[data_name[len(ASSETS_PREFIX) :]] = data
            bundle[sig_name[len(ASSETS_PREFIX) :]] = signatures[sig_name]
    if not signatures:
        print("::warning::The APK holds no signed data files yet. The data bundle holds only the public key.", file=sys.stderr)
    bundle[PUBLIC_KEY_ENTRY[len(ASSETS_PREFIX) :]] = base64.b64encode(pinned)

    out_dir.mkdir(parents=True, exist_ok=True)
    write_deterministic_zip(out_dir / DATA_BUNDLE_NAME, bundle, epoch)
    (out_dir / FINGERPRINT_NAME).write_text(
        fingerprint(pinned) + "\n",
        encoding="ascii",
    )
    print(f"Verified {len(signatures)} data signature(s). Key fingerprint {fingerprint(pinned)}.")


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
    data = sub.add_parser("verify-data")
    data.add_argument("apk", type=Path)
    data.add_argument("--public-key", required=True, help="Release data public key, base64 SubjectPublicKeyInfo.")
    data.add_argument("--out-dir", required=True, type=Path)
    data.add_argument("--epoch", required=True, help="Build time in seconds (SOURCE_DATE_EPOCH).")
    data.add_argument("--exempt-file", type=Path, help="List of asset patterns that need no signature.")
    sums = sub.add_parser("sums")
    sums.add_argument("directory", type=Path)
    args = parser.parse_args(argv)
    try:
        if args.command == "check-unsigned":
            check_unsigned(args.apk)
        elif args.command == "verify-data":
            verify_data(args.apk, args.public_key, args.out_dir, args.epoch, read_exempt_patterns(args.exempt_file))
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

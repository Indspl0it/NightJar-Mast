"""Tests for release_assets.py. Run: python -m unittest discover -s fastlane/release

The signature tests need OpenSSL 3 and skip when it is missing.
"""

from __future__ import annotations

import base64
import hashlib
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import release_assets as ra  # noqa: E402

EPOCH = "1700000000"


def openssl3() -> bool:
    try:
        out = subprocess.run(["openssl", "version"], capture_output=True, text=True, check=False).stdout
    except OSError:
        return False
    return out.startswith("OpenSSL 3")


def make_key(folder: Path, name: str) -> tuple[Path, str]:
    """A throw-away Ed25519 key. Returns the private key path and the base64 public key."""
    private = folder / f"{name}.pem"
    subprocess.run(["openssl", "genpkey", "-algorithm", "ed25519", "-out", str(private)], check=True, capture_output=True)
    der = subprocess.run(["openssl", "pkey", "-in", str(private), "-pubout", "-outform", "DER"], check=True, capture_output=True).stdout
    return private, base64.b64encode(der).decode("ascii")


def sign(folder: Path, private: Path, data: bytes) -> bytes:
    source = folder / "to-sign.bin"
    source.write_bytes(data)
    return subprocess.run(
        ["openssl", "pkeyutl", "-sign", "-inkey", str(private), "-rawin", "-in", str(source)],
        check=True,
        capture_output=True,
    ).stdout


def write_apk(path: Path, entries: dict[str, bytes]) -> None:
    with zipfile.ZipFile(path, "w") as archive:
        for name, data in entries.items():
            archive.writestr(name, data)


class PublicKeyTest(unittest.TestCase):
    GOOD = "MCowBQYDK2VwAyEArqnJQnHXo+DNjKVYJblAhtyu5Cw5FZ1OBMopLP55D6g="

    def test_release_key_parses(self) -> None:
        self.assertEqual(len(ra.parse_public_key(self.GOOD)), ra.SPKI_LENGTH)

    def test_whitespace_is_ignored(self) -> None:
        self.assertEqual(ra.parse_public_key(self.GOOD + "\n"), ra.parse_public_key(self.GOOD))

    def test_rejects_empty_text(self) -> None:
        with self.assertRaises(ra.ReleaseError):
            ra.parse_public_key("")

    def test_rejects_bad_base64(self) -> None:
        with self.assertRaises(ra.ReleaseError):
            ra.parse_public_key("not base64 !!")

    def test_rejects_wrong_length(self) -> None:
        with self.assertRaises(ra.ReleaseError):
            ra.parse_public_key(base64.b64encode(b"short").decode())

    def test_rejects_other_key_type(self) -> None:
        other = bytes([0x30, 0x2A, 0x30, 0x05, 0x06, 0x03, 0x2B, 0x65, 0x6F, 0x03, 0x21, 0x00]) + bytes(32)
        with self.assertRaises(ra.ReleaseError):
            ra.parse_public_key(base64.b64encode(other).decode())

    def test_fingerprint_is_colon_separated_upper_case_sha256(self) -> None:
        der = ra.parse_public_key(self.GOOD)
        text = ra.fingerprint(der)
        self.assertEqual(text.replace(":", "").lower(), hashlib.sha256(der).hexdigest())
        self.assertEqual(len(text), 32 * 3 - 1)
        self.assertEqual(text, text.upper())

    def test_pem_round_trip_has_markers(self) -> None:
        pem = ra.to_pem(ra.parse_public_key(self.GOOD))
        self.assertTrue(pem.startswith("-----BEGIN PUBLIC KEY-----\n"))
        self.assertTrue(pem.endswith("-----END PUBLIC KEY-----\n"))


class UnsignedCheckTest(unittest.TestCase):
    def setUp(self) -> None:
        self._dir = tempfile.TemporaryDirectory()
        self.dir = Path(self._dir.name)

    def tearDown(self) -> None:
        self._dir.cleanup()

    def test_plain_apk_passes(self) -> None:
        apk = self.dir / "a.apk"
        write_apk(apk, {"classes.dex": b"dex", "META-INF/com/android/build/gradle/app-metadata.properties": b"x"})
        ra.check_unsigned(apk)

    def test_signature_file_is_rejected(self) -> None:
        apk = self.dir / "a.apk"
        write_apk(apk, {"classes.dex": b"dex", "META-INF/CERT.RSA": b"x"})
        with self.assertRaises(ra.ReleaseError):
            ra.check_unsigned(apk)

    def add_signing_block(self, apk: Path, comment: bytes = b"") -> None:
        raw = apk.read_bytes()
        eocd = raw.rfind(ra.EOCD_SIGNATURE, 0, len(raw) - len(comment))
        (directory_offset,) = struct.unpack_from("<I", raw, eocd + 16)
        block = b"\x00" * 8 + ra.SIGNING_BLOCK_MAGIC
        patched = bytearray(raw[:directory_offset] + block + raw[directory_offset:])
        struct.pack_into("<I", patched, eocd + len(block) + 16, directory_offset + len(block))
        apk.write_bytes(bytes(patched))

    def test_signing_block_is_rejected(self) -> None:
        apk = self.dir / "a.apk"
        write_apk(apk, {"classes.dex": b"dex"})
        self.add_signing_block(apk)
        with self.assertRaises(ra.ReleaseError):
            ra.check_unsigned(apk)

    def test_lookalike_end_record_in_comment_does_not_hide_signing_block(self) -> None:
        apk = self.dir / "a.apk"
        comment = ra.EOCD_SIGNATURE + bytes(16) + bytes(2) + b"tail"
        with zipfile.ZipFile(apk, "w") as archive:
            archive.writestr("classes.dex", b"dex")
            archive.comment = comment
        self.add_signing_block(apk, comment)
        with self.assertRaises(ra.ReleaseError):
            ra.check_unsigned(apk)

    def test_comment_with_lookalike_does_not_break_plain_apk(self) -> None:
        apk = self.dir / "a.apk"
        with zipfile.ZipFile(apk, "w") as archive:
            archive.writestr("classes.dex", b"dex")
            archive.comment = ra.EOCD_SIGNATURE + bytes(16) + bytes(2) + b"tail"
        ra.check_unsigned(apk)

    def test_zip64_directory_offset_is_rejected(self) -> None:
        apk = self.dir / "a.apk"
        write_apk(apk, {"classes.dex": b"dex"})
        raw = bytearray(apk.read_bytes())
        eocd = raw.rfind(ra.EOCD_SIGNATURE)
        struct.pack_into("<I", raw, eocd + 16, ra.ZIP64_MARKER)
        apk.write_bytes(bytes(raw))
        with self.assertRaises(ra.ReleaseError):
            ra.has_signing_block(apk)

    def test_missing_end_record_is_rejected(self) -> None:
        apk = self.dir / "a.apk"
        apk.write_bytes(b"x" * 100)
        with self.assertRaises(ra.ReleaseError):
            ra.has_signing_block(apk)

    def test_missing_file_is_rejected(self) -> None:
        with self.assertRaises(ra.ReleaseError):
            ra.check_unsigned(self.dir / "missing.apk")

    def test_corrupt_archive_is_rejected(self) -> None:
        apk = self.dir / "a.apk"
        apk.write_bytes(b"not a zip")
        with self.assertRaises(ra.ReleaseError):
            ra.check_unsigned(apk)


@unittest.skipUnless(openssl3(), "OpenSSL 3 is needed")
class VerifyDataTest(unittest.TestCase):
    def setUp(self) -> None:
        self._dir = tempfile.TemporaryDirectory()
        self.dir = Path(self._dir.name)
        self.private, self.public = make_key(self.dir, "release")
        self.out = self.dir / "out"

    def tearDown(self) -> None:
        self._dir.cleanup()

    def apk(self, files: dict[str, bytes], public: str | None = None, sign_with: Path | None = None) -> Path:
        entries: dict[str, bytes] = {"classes.dex": b"dex"}
        for name, data in files.items():
            entries["assets/" + name] = data
            entries["assets/" + name + ".sig"] = sign(self.dir, sign_with or self.private, data)
        entries[ra.PUBLIC_KEY_ENTRY] = (public or self.public).encode()
        path = self.dir / "app.apk"
        write_apk(path, entries)
        return path

    def run_verify(self, apk: Path, pinned: str | None = None) -> None:
        ra.verify_data(apk, pinned or self.public, self.out, EPOCH)

    def test_valid_signatures_pass_and_outputs_are_written(self) -> None:
        self.run_verify(self.apk({"profiles/a.json": b"{}", "maps/f3.bin": b"\x00\x01"}))
        with zipfile.ZipFile(self.out / ra.DATA_BUNDLE_NAME) as bundle:
            self.assertEqual(
                bundle.namelist(),
                ["maps/f3.bin", "maps/f3.bin.sig", "profiles/a.json", "profiles/a.json.sig", "security/data-signing.pub"],
            )
        text = (self.out / ra.FINGERPRINT_NAME).read_text()
        self.assertEqual(text, ra.fingerprint(ra.parse_public_key(self.public)) + "\n")

    def test_bundle_is_byte_identical_on_a_second_run(self) -> None:
        apk = self.apk({"profiles/a.json": b"{}"})
        self.run_verify(apk)
        first = (self.out / ra.DATA_BUNDLE_NAME).read_bytes()
        self.run_verify(apk)
        self.assertEqual(first, (self.out / ra.DATA_BUNDLE_NAME).read_bytes())

    def test_tampered_data_is_rejected(self) -> None:
        apk = self.apk({"profiles/a.json": b"{}"})
        entries = {i.filename: zipfile.ZipFile(apk).read(i) for i in zipfile.ZipFile(apk).infolist()}
        entries["assets/profiles/a.json"] = b'{"x":1}'
        write_apk(apk, entries)
        with self.assertRaises(ra.ReleaseError):
            self.run_verify(apk)

    def test_signature_from_another_key_is_rejected(self) -> None:
        other, _ = make_key(self.dir, "other")
        with self.assertRaises(ra.ReleaseError):
            self.run_verify(self.apk({"profiles/a.json": b"{}"}, sign_with=other))

    def test_embedded_key_different_from_pinned_key_is_rejected(self) -> None:
        _, other_public = make_key(self.dir, "other")
        with self.assertRaises(ra.ReleaseError):
            self.run_verify(self.apk({"profiles/a.json": b"{}"}, public=other_public))

    def test_missing_embedded_key_is_rejected(self) -> None:
        path = self.dir / "app.apk"
        write_apk(path, {"classes.dex": b"dex"})
        with self.assertRaises(ra.ReleaseError):
            self.run_verify(path)

    def test_signature_without_data_file_is_rejected(self) -> None:
        path = self.dir / "app.apk"
        write_apk(path, {"assets/x.json.sig": bytes(64), ra.PUBLIC_KEY_ENTRY: self.public.encode()})
        with self.assertRaises(ra.ReleaseError):
            self.run_verify(path)

    def test_short_signature_is_rejected(self) -> None:
        path = self.dir / "app.apk"
        write_apk(path, {"assets/x.json": b"{}", "assets/x.json.sig": b"short", ra.PUBLIC_KEY_ENTRY: self.public.encode()})
        with self.assertRaises(ra.ReleaseError):
            self.run_verify(path)

    def test_data_file_without_signature_is_rejected(self) -> None:
        path = self.dir / "app.apk"
        write_apk(path, {"assets/fonts/a.ttf": b"x", ra.PUBLIC_KEY_ENTRY: self.public.encode()})
        with self.assertRaises(ra.ReleaseError):
            self.run_verify(path)

    def test_exempt_pattern_allows_unsigned_file(self) -> None:
        path = self.dir / "app.apk"
        write_apk(path, {"assets/fonts/a.ttf": b"x", ra.PUBLIC_KEY_ENTRY: self.public.encode()})
        ra.verify_data(path, self.public, self.out, EPOCH, ["fonts/*"])

    def test_exempt_pattern_does_not_cover_other_files(self) -> None:
        path = self.dir / "app.apk"
        write_apk(path, {"assets/fonts/a.ttf": b"x", "assets/maps/b.bin": b"y", ra.PUBLIC_KEY_ENTRY: self.public.encode()})
        with self.assertRaises(ra.ReleaseError):
            ra.verify_data(path, self.public, self.out, EPOCH, ["fonts/*"])

    def test_exempt_file_is_parsed_without_comments_and_blank_lines(self) -> None:
        listing = self.dir / "exempt.txt"
        listing.write_text("# note\n\n  fonts/*  \n#x\nlicences/*\n")
        self.assertEqual(ra.read_exempt_patterns(listing), ["fonts/*", "licences/*"])
        self.assertEqual(ra.read_exempt_patterns(None), [])

    def test_missing_exempt_file_is_rejected(self) -> None:
        with self.assertRaises(ra.ReleaseError):
            ra.read_exempt_patterns(self.dir / "none.txt")

    def test_no_signed_files_still_writes_key_bundle(self) -> None:
        self.run_verify(self.apk({}))
        with zipfile.ZipFile(self.out / ra.DATA_BUNDLE_NAME) as bundle:
            self.assertEqual(bundle.namelist(), ["security/data-signing.pub"])

    def test_bad_pinned_key_is_rejected(self) -> None:
        with self.assertRaises(ra.ReleaseError):
            self.run_verify(self.apk({}), pinned="AAAA")

    def test_bad_epoch_is_rejected(self) -> None:
        for bad in ("", "abc", "-1", "9" * 13):
            with self.assertRaises(ra.ReleaseError, msg=bad):
                ra.verify_data(self.apk({}), self.public, self.out, bad)

    def test_unsafe_entry_name_is_rejected(self) -> None:
        path = self.dir / "app.apk"
        write_apk(path, {"assets/../evil": b"x", ra.PUBLIC_KEY_ENTRY: self.public.encode()})
        with self.assertRaises(ra.ReleaseError):
            self.run_verify(path)

    def test_duplicate_entry_is_rejected(self) -> None:
        path = self.dir / "app.apk"
        with zipfile.ZipFile(path, "w") as archive:
            archive.writestr("assets/a", b"1")
            with self.assertWarns(UserWarning):
                archive.writestr("assets/a", b"2")
        with self.assertRaises(ra.ReleaseError):
            ra.read_entries(path, ra.ASSETS_PREFIX)


class SumsTest(unittest.TestCase):
    def setUp(self) -> None:
        self._dir = tempfile.TemporaryDirectory()
        self.dir = Path(self._dir.name)

    def tearDown(self) -> None:
        self._dir.cleanup()

    def test_lists_sorted_files_in_two_space_format(self) -> None:
        (self.dir / "b.bin").write_bytes(b"b")
        (self.dir / "a.bin").write_bytes(b"a")
        ra.write_sums(self.dir)
        lines = (self.dir / ra.SUMS_NAME).read_text().splitlines()
        self.assertEqual(lines, [f"{hashlib.sha256(b'a').hexdigest()}  a.bin", f"{hashlib.sha256(b'b').hexdigest()}  b.bin"])

    def test_old_sums_file_is_replaced_and_not_listed(self) -> None:
        (self.dir / "a.bin").write_bytes(b"a")
        (self.dir / ra.SUMS_NAME).write_text("stale\n")
        ra.write_sums(self.dir)
        text = (self.dir / ra.SUMS_NAME).read_text()
        self.assertNotIn("stale", text)
        self.assertNotIn(ra.SUMS_NAME, text)

    def test_empty_folder_is_rejected(self) -> None:
        with self.assertRaises(ra.ReleaseError):
            ra.write_sums(self.dir)

    def test_missing_folder_is_rejected(self) -> None:
        with self.assertRaises(ra.ReleaseError):
            ra.write_sums(self.dir / "none")

    def test_subfolder_is_rejected(self) -> None:
        (self.dir / "sub").mkdir()
        with self.assertRaises(ra.ReleaseError):
            ra.write_sums(self.dir)

    def test_file_name_with_space_is_rejected(self) -> None:
        (self.dir / "a b").write_bytes(b"x")
        with self.assertRaises(ra.ReleaseError):
            ra.write_sums(self.dir)


class MainTest(unittest.TestCase):
    def test_failure_gives_exit_code_one(self) -> None:
        self.assertEqual(ra.main(["check-unsigned", "does-not-exist.apk"]), 1)

    def test_unknown_command_exits(self) -> None:
        with self.assertRaises(SystemExit):
            ra.main(["nothing"])


if __name__ == "__main__":
    unittest.main()

"""Tests for release_assets.py. Run: python -m unittest discover -s fastlane/release"""

from __future__ import annotations

import hashlib
import struct
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import release_assets as ra  # noqa: E402


def write_apk(path: Path, entries: dict[str, bytes]) -> None:
    with zipfile.ZipFile(path, "w") as archive:
        for name, data in entries.items():
            archive.writestr(name, data)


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

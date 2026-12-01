"""Tests for the export verify script. Standard library only, offline.

Run: python3 -m unittest discover -s core/store/src/test/resources/export -p "test_*.py"

The bundles next to this file hold synthetic data only. bundle-kotlin-golden holds the record
lines of the app's chain unit test, so the script is checked against the app's chain output.
"""

import contextlib
import hashlib
import importlib.util
import io
import os
import shutil
import stat
import tempfile
import unittest
import warnings
import zipfile
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

HERE = Path(__file__).resolve().parent
SCRIPT = HERE.parents[2] / "main" / "assets" / "export" / "verify_chain.py"

_spec = importlib.util.spec_from_file_location("verify_chain", SCRIPT)
vc = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(vc)

GOOD = HERE / "bundle-good"
GOOD_ZIP = HERE / "bundle-good.zip"
KOTLIN = HERE / "bundle-kotlin-golden"
EMPTY = HERE / "bundle-empty"

KOTLIN_NONCE = "test-nonce-0001"
KOTLIN_GENESIS = "7df47d779b1b33af4fcee8d85041fa76f694254410f82ddfc2835afa8a903c78"
KOTLIN_HEAD = "1c96d2c0dd13dfe2593a68997310d3bba89b6737260787f3c4f2acd7f2d04310"

# RFC 6979 A.2.5: P-256 key and the SHA-256 signature of "sample".
RFC_X = 0x60FED4BA255A9D31C961EB74C6356D68C049B8923B61FA6CE669622E60F29FB6
RFC_Y = 0x7903FE1008B8BC99A41AE9E95628BC64F2F1B20C2D7E9F5177A3C294D4462299
RFC_R = 0xEFD48B2AACB6A8FD1140DD9CD45E81D69D2C877B56AAF991C34D0EA84EAF3716
RFC_S = 0xF7CB1C942D657C41D436C7A1B6E29F65F3E900DBB9AFF4064DC4AB2F843ACDA8


def run(path):
    """Runs the script on path. Returns (exit status, printed text)."""
    out = io.StringIO()
    err = io.StringIO()
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
        status = vc.main([str(path)])
    return status, out.getvalue() + err.getvalue()


def check(path):
    bundle = vc.open_bundle(Path(path))
    try:
        return vc.check_bundle(bundle)
    finally:
        bundle.close()


class MapRaw:
    """Raw files for verify_records, as a dict of path to bytes."""

    def __init__(self, files=None):
        self.files = dict(files or {})

    def paths(self):
        return frozenset(self.files)

    def hash_raw(self, path):
        data = self.files.get(path)
        return None if data is None else hashlib.sha256(data).hexdigest()


def kotlin_lines():
    return (KOTLIN / "records.jsonl").read_bytes().split(b"\n")[:-1]


def records(lines, nonce=KOTLIN_NONCE, head=KOTLIN_HEAD, count=3, raw=None):
    return vc.verify_records(lines, nonce, head, count, raw or MapRaw())


def build(nonce, items):
    """Builds record lines with the script's own helpers, for reason tests."""
    prev = vc.genesis(nonce)
    lines = []
    for index, (kind, data) in enumerate(items):
        record = {"i": index, "type": kind, "ts": 1000 + index, "data": data, "prev": prev.hex()}
        digest = vc.link(prev, record)
        record["hash"] = digest.hex()
        lines.append(vc.canonical(record).encode("utf-8"))
        prev = digest
    return lines, prev.hex()


class TempCopy:
    """A writable copy of a bundle folder."""

    def __enter__(self):
        self.dir = Path(tempfile.mkdtemp(prefix="nj-export-test-"))
        return self

    def copy(self, source):
        target = self.dir / source.name
        shutil.copytree(source, target)
        return target

    def __exit__(self, *exc):
        shutil.rmtree(self.dir, ignore_errors=True)


class CanonicalJsonTest(unittest.TestCase):
    def test_keys_sort_by_utf16_code_units(self):
        # U+1F600 is D83D DE00 in UTF-16, which sorts before U+FF5E.
        value = vc.parse_json('{"～":1,"\U0001F600":2}')
        self.assertEqual(vc.canonical(value), '{"\U0001F600":2,"～":1}')

    def test_app_jcs_vectors(self):
        self.assertEqual(vc.canonical({"c": [1, None], "a": "x", "b": 2}), '{"a":"x","b":2,"c":[1,null]}')
        self.assertEqual(vc.canonical(0), "0")
        self.assertEqual(vc.canonical(-17), "-17")
        self.assertEqual(vc.canonical(9007199254740991), "9007199254740991")
        self.assertEqual(vc.canonical({}), "{}")
        self.assertEqual(vc.canonical([]), "[]")
        self.assertEqual(vc.canonical(vc.parse_json(' { "b" : 2 , "a" : [ 1 , 2 ] } ')), '{"a":[1,2],"b":2}')

    def test_string_escapes(self):
        text = "q\" b\\ \b\t\n\f\r \x00\x1f \x7f é \U0001F600 /"
        expected = '"q\\" b\\\\ \\b\\t\\n\\f\\r \\u0000\\u001f \x7f é \U0001F600 /"'
        self.assertEqual(vc.canonical(text), expected)
        self.assertEqual(vc.parse_json(expected), text)

    def test_escaped_surrogate_pair_is_joined(self):
        self.assertEqual(vc.parse_json('"\\ud83d\\ude00"'), "\U0001F600")

    def test_parser_refuses_what_the_app_refuses(self):
        bad = [
            '{"a":1,"a":2}',
            "1.5",
            "1e3",
            "01",
            "-",
            '"\\ud83d"',
            '"\\ude00x"',
            '"\\ud83dx"',
            '"a\nb"',
            '"\\x"',
            '"\\u12g4"',
            '"abc',
            "[1,]",
            "{1:2}",
            "tru",
            "1 2",
            "9007199254740992",
            "-9007199254740992",
            "123456789012345678901234567890",
            "",
        ]
        for text in bad:
            with self.subTest(text=text):
                with self.assertRaises(vc.JsonError):
                    vc.parse_json(text)

    def test_nesting_limit(self):
        self.assertIsInstance(vc.parse_json("[" * 33 + "]" * 33), list)
        with self.assertRaises(vc.JsonError):
            vc.parse_json("[" * 34 + "]" * 34)

    def test_minus_zero_parses_but_is_not_canonical(self):
        self.assertEqual(vc.parse_json("-0"), 0)
        self.assertEqual(vc.canonical(vc.parse_json("-0")), "0")


class ChainTest(unittest.TestCase):
    def test_genesis_matches_the_app(self):
        self.assertEqual(vc.genesis(KOTLIN_NONCE).hex(), KOTLIN_GENESIS)

    def test_app_golden_lines_verify(self):
        result = records(kotlin_lines())
        self.assertTrue(result.ok)
        self.assertEqual(result.count, 3)
        self.assertEqual(result.head, KOTLIN_HEAD)

    def test_empty_chain_head_is_the_genesis(self):
        result = records([], head=KOTLIN_GENESIS, count=0)
        self.assertTrue(result.ok)

    def test_every_changed_byte_reports_its_line(self):
        data = (KOTLIN / "records.jsonl").read_bytes()
        starts = [0] + [i + 1 for i, b in enumerate(data) if b == 0x0A]
        for position in range(len(data)):
            line_index = max(i for i, start in enumerate(starts) if start <= position)
            for replacement in (data[position] ^ 0x01, 0x0A, 0x20):
                if replacement == data[position]:
                    continue
                with self.subTest(position=position, replacement=replacement):
                    changed = bytearray(data)
                    changed[position] = replacement
                    result = records(vc.iter_lines(io.BytesIO(bytes(changed))))
                    self.assertFalse(result.ok)
                    self.assertEqual(result.index, min(line_index, 3))

    def test_wrong_nonce_breaks_record_zero(self):
        result = records(kotlin_lines(), nonce="another-nonce")
        self.assertEqual((result.index, result.reason), (0, "WRONG_PREV"))

    def test_count_and_head_must_match_the_manifest(self):
        self.assertEqual(records(kotlin_lines(), count=4).reason, "COUNT_MISMATCH")
        self.assertEqual(records(kotlin_lines()[:2], count=2).reason, "HEAD_MISMATCH")
        result = records(kotlin_lines(), head=KOTLIN_GENESIS)
        self.assertEqual((result.index, result.reason), (3, "HEAD_MISMATCH"))

    def test_reordered_or_dropped_lines(self):
        lines = kotlin_lines()
        self.assertEqual(records([lines[1], lines[0], lines[2]]).reason, "WRONG_INDEX")
        dropped = records([lines[0], lines[2]], count=2)
        self.assertEqual((dropped.index, dropped.reason), (1, "WRONG_INDEX"))

    def test_reason_codes(self):
        nonce = "n"
        cases = []
        good, head = build(nonce, [("event", {"a": 1})])
        cases.append(([b"not json"], "NOT_JSON"))
        cases.append(([b"\xff\xfe"], "NOT_JSON"))
        cases.append(([b"[1]"], "BAD_FIELDS"))
        cases.append(([good[0].replace(b"{", b"{ ", 1)], "NOT_CANONICAL"))
        # An extra key that sorts first: the canonical form puts it at the front.
        cases.append(([good[0][:-1] + b',"a":1}'], "NOT_CANONICAL"))
        unknown, _ = build(nonce, [("note", {})])
        cases.append((unknown, "UNKNOWN_TYPE"))
        for lines, reason in cases:
            with self.subTest(reason=reason, line=lines[0][:40]):
                result = vc.verify_records(lines, nonce, head, 1, MapRaw())
                self.assertEqual((result.index, result.reason), (0, reason))

    def test_field_types(self):
        nonce = "n"
        prev = vc.genesis(nonce).hex()
        bad_records = [
            {"i": True, "type": "event", "ts": 1, "data": {}, "prev": prev},
            {"i": 0, "type": "event", "ts": "1", "data": {}, "prev": prev},
            {"i": 0, "type": "event", "ts": 1, "data": [], "prev": prev},
            {"i": 0, "type": "event", "ts": 1, "data": {}, "prev": prev.upper()},
            {"i": 0, "type": "event", "ts": 1, "data": {}, "prev": prev[:-1]},
        ]
        for record in bad_records:
            record = dict(record)
            record["hash"] = "0" * 64
            line = vc.canonical(record).encode("utf-8")
            with self.subTest(record=record):
                result = vc.verify_records([line], nonce, prev, 1, MapRaw())
                self.assertEqual(result.reason, "BAD_FIELDS")

    def test_wrong_hash(self):
        lines, head = build("n", [("event", {"a": 1})])
        record = vc.parse_json(lines[0].decode("utf-8"))
        record["hash"] = "0" * 64
        result = vc.verify_records([vc.canonical(record).encode("utf-8")], "n", head, 1, MapRaw())
        self.assertEqual(result.reason, "WRONG_HASH")

    def test_raw_file_rules(self):
        data = b"raw bytes"
        digest = hashlib.sha256(data).hexdigest()

        def run_raw(record_data, files, extra=None):
            items = [("raw_file", d) for d in record_data] + list(extra or [])
            lines, head = build("n", items)
            return vc.verify_records(lines, "n", head, len(lines), MapRaw(files))

        ok = run_raw([{"path": "raw/a.bin", "sha256": digest}], {"raw/a.bin": data})
        self.assertTrue(ok.ok)
        self.assertEqual(
            run_raw([{"path": "raw/a.bin", "sha256": digest}], {"raw/a.bin": b"other"}).reason,
            "RAW_FILE_HASH",
        )
        self.assertEqual(
            run_raw([{"path": "raw/a.bin", "sha256": digest.upper()}], {"raw/a.bin": data}).reason,
            "RAW_FILE_HASH",
        )
        self.assertEqual(run_raw([{"path": "raw/a.bin", "sha256": digest}], {}).reason, "RAW_FILE_MISSING")
        self.assertEqual(run_raw([{"path": "raw/a.bin"}], {"raw/a.bin": data}).reason, "BAD_FIELDS")
        for path in ["raw/", "raw/../x", "raw//a", "raw/./a", "/raw/a", "raw\\a", "raw/a:b", "raw/a\x00", "other/a"]:
            with self.subTest(path=path):
                result = run_raw([{"path": path, "sha256": digest}], {path: data})
                self.assertEqual(result.reason, "RAW_FILE_PATH")
        twice = run_raw(
            [{"path": "raw/a.bin", "sha256": digest}, {"path": "raw/a.bin", "sha256": digest}],
            {"raw/a.bin": data},
        )
        self.assertEqual((twice.index, twice.reason), (1, "RAW_FILE_PATH"))
        unlisted = run_raw([], {"raw/a.bin": data}, extra=[("event", {})])
        self.assertEqual((unlisted.index, unlisted.reason), (1, "RAW_FILE_UNLISTED"))

    def test_long_line_and_unreadable_stream(self):
        lines = list(vc.iter_lines(io.BytesIO(b"abc\n" + b"x" * 50 + b"\nlast"), max_line=10))
        self.assertEqual(lines, [b"abc", None, b"last"])
        result = records([None], count=1)
        self.assertEqual((result.index, result.reason), (0, "LINE_TOO_LONG"))

        class Failing(io.RawIOBase):
            def read(self, size=-1):
                raise OSError("disk error")

        result = records(vc.iter_lines(Failing()))
        self.assertEqual((result.index, result.reason), (0, "UNREADABLE"))

    def test_missing_final_line_feed_is_accepted(self):
        data = (KOTLIN / "records.jsonl").read_bytes().rstrip(b"\n")
        self.assertTrue(records(vc.iter_lines(io.BytesIO(data))).ok)

    def test_crlf_line_is_not_canonical(self):
        data = (KOTLIN / "records.jsonl").read_bytes().replace(b"\n", b"\r\n")
        result = records(vc.iter_lines(io.BytesIO(data)))
        self.assertEqual((result.index, result.reason), (0, "NOT_CANONICAL"))


class SignatureTest(unittest.TestCase):
    def test_rfc6979_vector(self):
        self.assertTrue(vc.ecdsa_p256_verify((RFC_X, RFC_Y), b"sample", RFC_R, RFC_S))
        self.assertFalse(vc.ecdsa_p256_verify((RFC_X, RFC_Y), b"samplf", RFC_R, RFC_S))
        self.assertFalse(vc.ecdsa_p256_verify((RFC_X, RFC_Y), b"sample", RFC_S, RFC_R))

    def test_out_of_range_values_are_refused(self):
        n = vc._N
        for r, s in [(0, RFC_S), (RFC_R, 0), (n, RFC_S), (RFC_R, n)]:
            self.assertFalse(vc.ecdsa_p256_verify((RFC_X, RFC_Y), b"sample", r, s))
        self.assertFalse(vc.ecdsa_p256_verify((RFC_X, RFC_Y ^ 1), b"sample", RFC_R, RFC_S))
        self.assertFalse(vc.on_curve(0, 0))

    def test_der_signature_rules(self):
        good = bytes.fromhex("3006020101020101")
        self.assertEqual(vc.parse_der_signature(good), (1, 1))
        bad = [
            "3006020181020101",  # negative r
            "300702020001020101",  # non-minimal r
            "3007020101020101" + "00",  # wrong outer length
            "300602010102010100",  # trailing byte
            "3106020101020101",  # not a sequence
            "3006020101030101",  # s is not an integer
            "30",
        ]
        for text in bad:
            with self.subTest(text=text):
                with self.assertRaises(vc.FormatError):
                    vc.parse_der_signature(bytes.fromhex(text))

    def test_spki_rules(self):
        point = b"\x04" + RFC_X.to_bytes(32, "big") + RFC_Y.to_bytes(32, "big")
        alg = bytes.fromhex("301306072a8648ce3d020106082a8648ce3d030107")
        body = alg + b"\x03\x42\x00" + point
        spki = b"\x30" + bytes([len(body)]) + body
        self.assertEqual(vc.parse_spki_p256(spki), (RFC_X, RFC_Y))
        with self.assertRaises(vc.FormatError):
            vc.parse_spki_p256(spki + b"\x00")
        with self.assertRaises(vc.FormatError):
            vc.parse_spki_p256(spki.replace(b"\x03\x01\x07", b"\x03\x01\x08"))
        off_curve = spki[:-1] + bytes([spki[-1] ^ 1])
        with self.assertRaises(vc.FormatError):
            vc.parse_spki_p256(off_curve)

    def test_strict_base64(self):
        self.assertEqual(vc.strict_base64("AAEC"), b"\x00\x01\x02")
        for text in ["AAE", "AA EC", "AAE=C", "AAF=", "Aé==", "AAEC\n"]:
            with self.subTest(text=text):
                with self.assertRaises(vc.FormatError):
                    vc.strict_base64(text)


class BundleTest(unittest.TestCase):
    def assert_ok(self, path):
        status, text = run(path)
        self.assertEqual(status, 0, text)
        self.assertIn("Result: OK", text)
        return text

    def assert_failed(self, path, problem=None, index=None, reason=None):
        status, text = run(path)
        self.assertEqual(status, 1, text)
        self.assertIn("Result: FAILED", text)
        report = check(path)
        if problem is not None:
            self.assertTrue(any(problem in p for p in report.problems), report.problems)
        if reason is not None:
            self.assertEqual((report.chain.index, report.chain.reason), (index, reason))
        return report

    def test_good_bundles_pass(self):
        text = self.assert_ok(GOOD)
        fingerprint = (HERE / "test-key-fingerprint.txt").read_text().strip()
        self.assertIn(fingerprint, text)
        self.assertIn("Records checked: 7", text)
        self.assert_ok(GOOD_ZIP)
        self.assert_ok(KOTLIN)
        self.assert_ok(EMPTY)

    def test_kotlin_golden_bundle_reports_the_app_chain_head(self):
        self.assertIn(KOTLIN_HEAD, self.assert_ok(KOTLIN))

    def test_changed_record_byte_in_folder_and_zip(self):
        with TempCopy() as tmp:
            bundle = tmp.copy(GOOD)
            path = bundle / "records.jsonl"
            data = bytearray(path.read_bytes())
            third = [i for i, b in enumerate(data) if b == 0x0A][1] + 10
            data[third] ^= 0x01
            path.write_bytes(bytes(data))
            self.assert_failed(bundle, index=2, reason=None)
            self.assertEqual(check(bundle).chain.index, 2)

            zipped = tmp.dir / "changed.zip"
            with zipfile.ZipFile(GOOD_ZIP) as source, zipfile.ZipFile(zipped, "w") as target:
                for info in source.infolist():
                    content = source.read(info)
                    if info.filename == "records.jsonl":
                        content = bytes(data)
                    target.writestr(info, content)
            self.assertEqual(check(zipped).chain.index, 2)

    def test_changed_raw_byte_reports_its_record(self):
        with TempCopy() as tmp:
            bundle = tmp.copy(GOOD)
            raw = bundle / "raw" / "pcap" / "capture-0001.bin"
            data = bytearray(raw.read_bytes())
            data[0] ^= 0x01
            raw.write_bytes(bytes(data))
            self.assert_failed(bundle, index=5, reason="RAW_FILE_HASH")

    def test_missing_and_extra_raw_files(self):
        with TempCopy() as tmp:
            bundle = tmp.copy(GOOD)
            os.remove(bundle / "raw" / "frames-0001.bin")
            self.assert_failed(bundle, index=3, reason="RAW_FILE_MISSING")
        with TempCopy() as tmp:
            bundle = tmp.copy(GOOD)
            (bundle / "raw" / "extra.bin").write_bytes(b"not listed")
            self.assert_failed(bundle, index=7, reason="RAW_FILE_UNLISTED")

    def test_linked_raw_file_is_never_followed(self):
        with TempCopy() as tmp:
            bundle = tmp.copy(GOOD)
            target = bundle / "raw" / "frames-0001.bin"
            moved = tmp.dir / "outside.bin"
            os.replace(target, moved)
            try:
                os.symlink(moved, target)
            except (OSError, NotImplementedError):
                self.skipTest("this system cannot make symbolic links")
            self.assert_failed(bundle, index=3, reason="RAW_FILE_MISSING")

    def test_changed_manifest_field_breaks_the_signature(self):
        with TempCopy() as tmp:
            bundle = tmp.copy(GOOD)
            path = bundle / "manifest.json"
            text = path.read_text(encoding="utf-8")
            path.write_text(text.replace('"TEST-DEVICE"', '"OTHER-DEVICE"'), encoding="utf-8")
            report = self.assert_failed(bundle, problem="signature is not valid")
            self.assertTrue(report.chain.ok)

    def test_reformatted_manifest_still_verifies(self):
        with TempCopy() as tmp:
            bundle = tmp.copy(GOOD)
            path = bundle / "manifest.json"
            value = vc.parse_json(path.read_text(encoding="utf-8"))
            path.write_text(vc.canonical(value), encoding="utf-8")
            self.assert_ok(bundle)

    def test_bad_manifests(self):
        good_text = (GOOD / "manifest.json").read_text(encoding="utf-8")
        value = vc.parse_json(good_text)
        variants = {
            "duplicate key": good_text.replace('"format"', '"tier": "T9",\n  "format"', 1),
            "not JSON": good_text[:-3],
            "fraction": good_text.replace('"created_ms": 1767225600000', '"created_ms": 1.5'),
            "not an object": "[]",
        }
        for name in ["format", "nonce", "chain_head", "record_count", "public_key", "signature"]:
            changed = dict(value)
            del changed[name]
            variants["no " + name] = vc.canonical(changed)
        wrong = dict(value)
        wrong["format"] = "nightjar-export/2"
        variants["wrong format"] = vc.canonical(wrong)
        bad_key = dict(value)
        bad_key["public_key"] = "AAEC"
        variants["bad key"] = vc.canonical(bad_key)
        bad_head = dict(value)
        bad_head["chain_head"] = value["chain_head"].upper()
        variants["bad head"] = vc.canonical(bad_head)
        count_type = dict(value)
        count_type["record_count"] = True
        variants["bool count"] = vc.canonical(count_type)
        for name, text in variants.items():
            with self.subTest(name=name), TempCopy() as tmp:
                bundle = tmp.copy(GOOD)
                (bundle / "manifest.json").write_text(text, encoding="utf-8")
                report = self.assert_failed(bundle)
                self.assertTrue(report.problems)

    def test_missing_files(self):
        with TempCopy() as tmp:
            bundle = tmp.copy(GOOD)
            os.remove(bundle / "records.jsonl")
            self.assert_failed(bundle, problem="records.jsonl is missing")
        with TempCopy() as tmp:
            bundle = tmp.copy(GOOD)
            os.remove(bundle / "manifest.json")
            self.assert_failed(bundle, problem="manifest.json is missing")

    def test_oversized_manifest_is_refused_unread(self):
        with TempCopy() as tmp:
            bundle = tmp.copy(GOOD)
            with open(bundle / "manifest.json", "ab") as handle:
                handle.write(b" " * (vc.MAX_MANIFEST_BYTES + 1))
            self.assert_failed(bundle, problem="larger than the limit")

    def test_zip_with_two_entries_of_one_name(self):
        with TempCopy() as tmp:
            zipped = tmp.dir / "twice.zip"
            with zipfile.ZipFile(GOOD_ZIP) as source, zipfile.ZipFile(zipped, "w") as target:
                for info in source.infolist():
                    target.writestr(info, source.read(info))
                with warnings.catch_warnings():
                    warnings.simplefilter("ignore")
                    target.writestr("records.jsonl", b"")
            status, text = run(zipped)
            self.assertEqual(status, 1, text)
            self.assertIn("two entries", text)

    def test_unreadable_input_is_exit_status_2(self):
        with TempCopy() as tmp:
            not_zip = tmp.dir / "not.zip"
            not_zip.write_bytes(b"plain text")
            self.assertEqual(run(not_zip)[0], 2)
            self.assertEqual(run(tmp.dir / "missing")[0], 2)
        out = io.StringIO()
        with contextlib.redirect_stderr(out):
            self.assertEqual(vc.main(["a", "b"]), 2)
        with contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(vc.main(["--help"]), 0)

    def test_unreadable_manifest_or_records_is_exit_status_2(self):
        real_open = open

        def failing_for(suffix):
            def fake_open(path, *args, **kwargs):
                if str(path).endswith(suffix):
                    raise PermissionError(13, "Permission denied", str(path))
                return real_open(path, *args, **kwargs)
            return fake_open

        for name in ["manifest.json", "records.jsonl"]:
            with self.subTest(name=name), mock.patch.object(vc, "open", failing_for(name), create=True):
                status, text = run(GOOD)
                self.assertEqual(status, 2, text)
                self.assertIn("Error: %s cannot be read" % name, text)
                self.assertNotIn("Traceback", text)

    def test_unexpected_failure_is_exit_status_2(self):
        with mock.patch.object(vc, "check_bundle", side_effect=RuntimeError("boom")):
            status, text = run(GOOD)
        self.assertEqual(status, 2, text)
        self.assertIn("Error: boom", text)
        with mock.patch.object(vc, "open_bundle", side_effect=MemoryError("no memory")):
            status, text = run(GOOD)
        self.assertEqual(status, 2, text)
        self.assertIn("Error: no memory", text)

    def test_unreadable_raw_folder_is_a_problem(self):
        with TempCopy() as tmp:
            bundle = tmp.copy(GOOD)
            denied = bundle / "raw" / "pcap"

            def fake_walk(top, topdown=True, onerror=None, followlinks=False):
                onerror(PermissionError(13, "Permission denied", str(denied)))
                return iter(())

            with mock.patch("os.walk", fake_walk):
                report = self.assert_failed(bundle, problem="raw/pcap cannot be read")
            self.assertIsNone(report.chain)

    def test_zip_entry_names_that_change_when_read_are_refused(self):
        with TempCopy() as tmp:
            for bad in [b"raw/a\\b.bin", b"raw/a\x00b.bin"]:
                with self.subTest(name=bad):
                    zipped = tmp.dir / "names.zip"
                    with zipfile.ZipFile(GOOD_ZIP) as source, zipfile.ZipFile(zipped, "w") as target:
                        for info in source.infolist():
                            target.writestr(info, source.read(info))
                        target.writestr("raw/aXb.bin", b"x")
                    data = zipped.read_bytes()
                    self.assertEqual(data.count(b"raw/aXb.bin"), 2)
                    zipped.write_bytes(data.replace(b"raw/aXb.bin", bad))
                    status, text = run(zipped)
                    self.assertEqual(status, 1, text)
                    self.assertIn("name is not safe", text)

    def test_reparse_point_counts_as_a_link(self):
        regular = SimpleNamespace(st_mode=stat.S_IFREG | 0o644, st_file_attributes=0)
        reparse = SimpleNamespace(
            st_mode=stat.S_IFDIR | 0o755, st_file_attributes=stat.FILE_ATTRIBUTE_REPARSE_POINT
        )
        posix_link = SimpleNamespace(st_mode=stat.S_IFLNK | 0o777)
        self.assertFalse(vc.is_link_stat(regular))
        self.assertTrue(vc.is_link_stat(reparse))
        self.assertTrue(vc.is_link_stat(posix_link))

    def test_junction_raw_folder_is_never_entered(self):
        try:
            import _winapi
        except ImportError:
            self.skipTest("junctions exist only on Windows")
        with TempCopy() as tmp:
            bundle = tmp.copy(GOOD)
            folder = bundle / "raw" / "pcap"
            outside = tmp.dir / "outside-pcap"
            os.replace(folder, outside)
            try:
                _winapi.CreateJunction(str(outside), str(folder))
            except OSError:
                self.skipTest("this system cannot make junctions")
            # The junction is listed as one entry and its target is never read.
            self.assertIn("raw/pcap", vc.FolderBundle(bundle).paths())
            self.assert_failed(bundle, index=5, reason="RAW_FILE_MISSING")

    def test_unreadable_raw_file_has_one_reason_in_both_kinds(self):
        with TempCopy() as tmp:
            bundle = tmp.copy(GOOD)
            real_open = open

            def fake_open(path, *args, **kwargs):
                if str(path).endswith("frames-0001.bin"):
                    raise PermissionError(13, "Permission denied", str(path))
                return real_open(path, *args, **kwargs)

            with mock.patch.object(vc, "open", fake_open, create=True):
                self.assert_failed(bundle, index=3, reason="RAW_FILE_MISSING")

            content = (GOOD / "raw" / "frames-0001.bin").read_bytes()
            zipped = tmp.dir / "damaged.zip"
            with zipfile.ZipFile(GOOD_ZIP) as source, zipfile.ZipFile(zipped, "w", zipfile.ZIP_STORED) as target:
                for info in source.infolist():
                    info.compress_type = zipfile.ZIP_STORED
                    target.writestr(info, source.read(info))
            data = bytearray(zipped.read_bytes())
            at = data.find(content)
            self.assertGreaterEqual(at, 0)
            data[at] ^= 0x01
            zipped.write_bytes(bytes(data))
            self.assert_failed(zipped, index=3, reason="RAW_FILE_MISSING")

    def test_total_raw_bytes_are_capped(self):
        with mock.patch.object(vc, "MAX_RAW_TOTAL_BYTES", 1):
            self.assert_failed(GOOD, index=3, reason="RAW_FILE_TOO_LARGE")
            self.assert_failed(GOOD_ZIP, index=3, reason="RAW_FILE_TOO_LARGE")

    def test_no_argument_checks_the_folder_above_the_script(self):
        with TempCopy() as tmp:
            bundle = tmp.copy(GOOD)
            (bundle / "verify").mkdir()
            shutil.copy(SCRIPT, bundle / "verify" / "verify_chain.py")
            spec = importlib.util.spec_from_file_location("copied", bundle / "verify" / "verify_chain.py")
            copied = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(copied)
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                status = copied.main([])
            self.assertEqual(status, 0, out.getvalue())


class NoNetworkTest(unittest.TestCase):
    def test_script_imports_no_network_module(self):
        source = SCRIPT.read_text(encoding="utf-8")
        for name in ["socket", "urllib", "http", "ssl", "ftplib", "smtplib", "subprocess", "requests"]:
            self.assertNotIn("import %s" % name, source)
            self.assertNotIn("from %s" % name, source)


if __name__ == "__main__":
    unittest.main()

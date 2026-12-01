"""Tests for seed_extract.py. Standard library only. All bytes are synthetic."""

import json
import tempfile
import unittest
from pathlib import Path

import seed_extract as se


def hdlc(payload: bytes) -> bytes:
    """Escape one payload and add a dummy 2-byte CRC and the flag."""
    body = payload + b"\xaa\xbb"
    out = bytearray()
    for byte in body:
        if byte in (0x7E, 0x7D):
            out += bytes([0x7D, byte ^ 0x20])
        else:
            out.append(byte)
    return bytes(out) + b"\x7e"


class Scrub(unittest.TestCase):
    def test_ascii_digit_runs_are_zeroed(self):
        data, changed = se.scrub(b"id=001010000000001;")
        self.assertEqual(b"id=" + b"\x00" * 15 + b";", data)
        self.assertEqual(15, changed)
        text, _ = se.scrub(b"id=001010000000001;", text=True)
        self.assertEqual(b"id=000000000000000;", text)

    def test_short_digit_runs_stay(self):
        self.assertEqual((b"mcc 001 mnc 01 123456789", 0), se.scrub(b"mcc 001 mnc 01 123456789"))

    def test_bcd_runs_of_seven_bytes_are_zeroed(self):
        bcd = bytes.fromhex("00011000000010")
        data, changed = se.scrub(b"\xff" + bcd + b"\xff")
        self.assertEqual(b"\xff" + b"\x00" * 7 + b"\xff", data)
        self.assertEqual(3, changed)

    def test_six_bcd_bytes_or_bcd_off_stay(self):
        six = b"\xff" + bytes.fromhex("123456789012") + b"\xff"
        self.assertEqual((six, 0), se.scrub(six))
        seven = b"\xff" + bytes.fromhex("12345678901234") + b"\xff"
        self.assertEqual((seven, 0), se.scrub(seven, bcd=False))

    def test_zero_runs_are_not_counted(self):
        self.assertEqual((b"\xff" + b"\x00" * 9, 0), se.scrub(b"\xff" + b"\x00" * 9))


class Readers(unittest.TestCase):
    def test_hdlc_frames_unescape_and_drop_the_crc(self):
        data = b"\x7e" + hdlc(b"\x10\x7e\x7d\x01") + hdlc(b"\x4b\x12") + b"\x7e"
        self.assertEqual([b"\x10\x7e\x7d\x01", b"\x4b\x12"], se.hdlc_frames(data))

    def test_broken_and_short_frames_are_skipped(self):
        self.assertEqual([], se.hdlc_frames(b"\x7e\x01\x02\x7e\x05\x7d\x7e"))

    def test_hex_consts_and_qmi_frames(self):
        rust = 'const A: &str = "0a0b";\nconst B: &str = "abc";\nconst C: &str = "not hex";\n'
        self.assertEqual([b"\x0a\x0b"], se.hex_consts(rust))
        qmi = "# comment\nframe X 0001002200 \nframe Y zz\ntlvs Z 01:00\n"
        self.assertEqual([bytes.fromhex("0001002200")], se.qmi_frames(qmi))

    def test_qmi_tlv_values_are_bounded_by_the_area(self):
        self.assertEqual([], se.qmi_tlv_values(b"\x02\x01"))
        good = bytes.fromhex("02010024000a00" "02" "0400" "00000000" "11" "0000")
        self.assertEqual([b"\x00\x00\x00\x00", b""], se.qmi_tlv_values(good))
        truncated = bytes.fromhex("020100240009000204000000")
        self.assertEqual([], se.qmi_tlv_values(truncated))

    def test_ascii_text_with_digits_is_not_treated_as_bcd(self):
        text = b"\xffMPSS 1 2026 012345678\xff"
        self.assertEqual((text, 0), se.scrub(text))


class Sources(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self.tmp.name)
        frames = hdlc(b"\x10\x00\x01") + hdlc(b"\x10\x00\x02") + hdlc(b"\x10\x00\x03")
        (self.repo / "cap.qmdl").write_bytes(b"\x7e" + frames)
        (self.repo / "db.txt").write_text("H1\nH2\na\nb\nc\n", encoding="utf-8")

    def tearDown(self):
        self.tmp.cleanup()

    def seeds(self, source):
        return se.seeds_from_source(source, self.repo)[0]

    def test_hdlc_group_and_echo_prefix(self):
        self.assertEqual(3, len(self.seeds({"kind": "hdlc", "path": "cap.qmdl"})))
        grouped = self.seeds({"kind": "hdlc", "path": "cap.qmdl", "group": 2})
        self.assertEqual([b"\x10\x00\x01\x7e\x10\x00\x02", b"\x10\x00\x03"], [s.data for s in grouped])
        echo = self.seeds({"kind": "hdlc", "path": "cap.qmdl", "echo_prefix": True})
        self.assertEqual(b"\x00\x10\x10\x00\x01", echo[0].data)
        self.assertTrue(all(s.real for s in echo))

    def test_lines_keep_the_head(self):
        seeds = self.seeds({"kind": "lines", "path": "db.txt", "keep_head": 2, "window": 2})
        self.assertEqual([b"H1\nH2\na\nb\n", b"H1\nH2\nc\n"], [s.data for s in seeds])

    def test_whole_prefix_truncations_and_literals(self):
        seeds = self.seeds({"kind": "whole", "path": "db.txt", "prefix": "ff", "truncations": [2, 999]})
        self.assertEqual([b"\xffH1\nH2\na\nb\nc\n", b"\xffH1"], [s.data for s in seeds])
        literal = self.seeds({"kind": "literal", "hex": ["0102"], "text": ["ok", ""]})
        self.assertEqual([b"\x01\x02", b"ok"], [s.data for s in literal])
        self.assertFalse(any(s.real for s in literal))

    def test_bad_sources_are_refused(self):
        for source in (
            {"kind": "nope", "path": "db.txt"},
            {"kind": "whole", "path": "missing.bin"},
            {"kind": "whole", "path": "../outside.bin"},
            {"kind": "whole", "path": "db.txt", "scrub": False},
            {"kind": "whole", "path": "db.txt", "prefix": "zz"},
            {"kind": "hdlc", "path": "cap.qmdl", "group": 0},
            {"kind": "lines", "path": "db.txt", "window": 0},
        ):
            with self.assertRaises(se.RecipeError, msg=repr(source)):
                se.seeds_from_source(source, self.repo)

    def test_duplicates_are_merged_and_names_are_content_hashes(self):
        recipe = {"sources": [{"kind": "hdlc", "path": "cap.qmdl"}, {"kind": "hdlc", "path": "cap.qmdl"}]}
        seeds, _ = se.build_target(recipe, self.repo)
        self.assertEqual(3, len(seeds))
        self.assertEqual(sorted(s.name for s in seeds), [s.name for s in seeds])
        self.assertTrue(all(s.name.endswith(".bin") and len(s.name) == 20 for s in seeds))


class Recipes(unittest.TestCase):
    def test_the_committed_recipes_load_and_name_existing_sources(self):
        recipes = se.load_recipes(se.RECIPES)
        for target, recipe in recipes["targets"].items():
            for source in recipe["sources"]:
                if source["kind"] != "literal":
                    self.assertTrue((se.REPO / source["path"]).is_file(), f"{target}: {source['path']}")

    def test_bad_recipe_files_are_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "r.json"
            for text in ("not json", json.dumps({"targets": {}}), json.dumps({"targets": {"Bad-Name": {}}})):
                path.write_text(text, encoding="utf-8")
                with self.assertRaises(se.RecipeError):
                    se.load_recipes(path)


if __name__ == "__main__":
    unittest.main()

"""Tests for privacy_scan.py.

Values that the scan must flag are built at run time from parts, so this file
itself holds no identifier, internal name or requirement ID in plain form.
"""

from __future__ import annotations

import json
import unittest

import helpers
import privacy_scan
from doc_common import split_lines


def hits(line: str) -> list[tuple[str, str]]:
    return privacy_scan.scan_line(line)


def rules(line: str) -> set[str]:
    return {rule for rule, _ in hits(line)}


FIFTEEN = "4" + "9" * 14
ICCID = "89" + "1" * 17
SIXTEEN = "5" + "2" * 15


class DigitsTest(unittest.TestCase):
    def test_flags_identifier_lengths(self) -> None:
        self.assertIn(("identifier-digits", f"{FIFTEEN} (IMSI or IMEI)"), hits(f"IMSI {FIFTEEN}."))
        self.assertIn(("identifier-digits", f"{ICCID} (ICCID)"), hits(f"ICCID {ICCID}"))
        self.assertIn(("identifier-digits", f"{SIXTEEN} (long number)"), hits(f"Card {SIXTEEN}"))
        self.assertIn("identifier-digits", rules("1" * 14))

    def test_allows_synthetic_short_fraction_hex(self) -> None:
        clean = "IMSI 001010000000001, 001019999999999, 1234567890123, 3.14159265358979, 0x" + "1" * 16
        self.assertNotIn("identifier-digits", rules(clean))

    def test_imei_groups(self) -> None:
        grouped = "35-" + "1" * 6 + "-" + "2" * 6 + "-3"
        self.assertIn("imei-like", rules(f"IMEI {grouped}"))
        self.assertNotIn("imei-like", rules("Range 12-34 and 2026-12-04."))


class MacTest(unittest.TestCase):
    def test_flags_mac(self) -> None:
        mac = ":".join(["a4", "5e", "60", "c1", "22", "33"])
        self.assertIn("mac-address", rules(f"Wi-Fi {mac}"))
        self.assertIn("mac-address", rules("Wi-Fi " + mac.replace(":", "-").upper()))

    def test_allows_placeholders_and_times(self) -> None:
        self.assertEqual(rules("Android reports 02:00:00:00:00:00 at 12:30:45, ff:ff:ff:ff:ff:ff, fe80::1"), set())


class PhoneTest(unittest.TestCase):
    def test_flags_phone_forms(self) -> None:
        for number in ("+91 " + "90000 00000", "+4" + "9 30 1234 5678", "(212) " + "678-9012", "9" + "000000000", "0" + "9000000000"):
            with self.subTest(number=number):
                self.assertIn("phone-number", rules(f"Call {number} now."))
                self.assertIn("phone-number", rules(f"Call {number}."))

    def test_allows_fictional_dates_versions(self) -> None:
        clean = "Call +1 555-0123, +44 7700 900123 or 07700 900456. Version 1.2.3 on 2026-12-04, 4096 bytes, #111318."
        self.assertNotIn("phone-number", rules(clean))
        self.assertNotIn("identifier-digits", rules("+447700900123 and 00447700900123"))


class CellIdTest(unittest.TestCase):
    def test_flags_decimal_cell_id_near_word(self) -> None:
        for line in ("Cell ID 1234567 shows.", "The CID is 9876543.", "ECI: 123456", "NCI = 1234567890", "7654321 is the cell"):
            with self.subTest(line=line):
                self.assertIn("cell-id", rules(line))

    def test_allows_example_hex_short_far(self) -> None:
        self.assertNotIn("cell-id", rules("Cell ID 1234567 (example)."))
        self.assertNotIn("cell-id", rules("Cell ID 0x01A2B3 and cell 12345."))
        self.assertNotIn("cell-id", rules("The cell list holds many rows and also, far away, 1234567."))
        self.assertNotIn("cell-id", rules("A battery of 1234567 mAh."))


class CoordinatesTest(unittest.TestCase):
    def test_flags_pairs(self) -> None:
        # Made-up positions, built from parts.
        self.assertIn("coordinates", rules("At " + "11.1111" + ", " + "22.2222" + "."))
        self.assertIn("coordinates", rules("At -" + "44.4444" + " " + "133.3333"))
        self.assertIn("coordinates", rules("At 11\u00b0" + "11\u2032N " + "22\u00b0" + "22\u2032E"))

    def test_allows_short_or_out_of_range(self) -> None:
        self.assertNotIn("coordinates", rules("Values 1.2, 3.4 and 95.1234, 10.1234 and 0.000, 0.000."))


class RequirementIdTest(unittest.TestCase):
    def test_flags_each_prefix(self) -> None:
        for prefix in ("ST", "TK", "R", "DET", "ENF", "LOG", "SAF", "EMG", "PRD"):
            with self.subTest(prefix=prefix):
                self.assertIn("requirement-id", rules(f"See {prefix}-" + "01.2 now."))

    def test_allows_similar_text(self) -> None:
        self.assertNotIn("requirement-id", rules("R-type, LOG-file, ST- and the STR-1 setting."))


class InternalNameTest(unittest.TestCase):
    def test_flags_names(self) -> None:
        names = (
            "Scratch" + "pad", "scratch" + "pad", "Work" + "Products", "knowledge" + "base",
            "PRODUCT" + ".md", "P" + "RD", "TRACK" + "ER",
        )
        for name in names:
            with self.subTest(name=name):
                self.assertIn("internal-name", rules(f"Open {name} now."))

    def test_allows_common_words(self) -> None:
        self.assertNotIn("internal-name", rules("A tracker, a prd value, the product page and README.md."))


class PathTest(unittest.TestCase):
    def test_flags_paths(self) -> None:
        for path in ("C:" + "\\Users\\x\\file", "D:" + "/work/app", "\\\\" + "server\\share", "/ho" + "me/alice/x", "/Us" + "ers/bob"):
            with self.subTest(path=path):
                self.assertIn("absolute-path", rules(f"Open {path} now."))

    def test_allows_urls_device_and_relative_paths(self) -> None:
        clean = "See https://example.org/a, file /data/vendor/x, ~/.gradle/gradle.properties and ./gradlew."
        self.assertNotIn("absolute-path", rules(clean))


class EmailTest(unittest.TestCase):
    def test_flags_email(self) -> None:
        self.assertIn("email", rules("Mail alice" + "@example.com now."))

    def test_allows_noreply_and_packages(self) -> None:
        clean = "1234+bob@users.noreply.github.com, noreply@github.com, react@18.3.1, @astrojs/starlight, git@github.com"
        self.assertNotIn("email", rules(clean))


class ModeTest(unittest.TestCase):
    SOURCE = "---\ntitle: T\nauthor: alice" + "@example.com\n---\n\n```sh\nmail bob" + "@example.com\n```\n\nText.\n"

    def test_default_scans_code_and_all_frontmatter(self) -> None:
        findings = privacy_scan.scan_lines(split_lines(self.SOURCE), "page.md")
        self.assertEqual([(f.line, f.rule) for f in findings], [(3, "email"), (7, "email")])

    def test_prose_only_skips_code_and_other_keys(self) -> None:
        lines = privacy_scan.prose_lines(split_lines(self.SOURCE), mdx=False)
        self.assertEqual(privacy_scan.scan_lines(lines, "page.md"), [])


class CommandLineTest(unittest.TestCase):
    def test_clean_page_exits_zero(self) -> None:
        code, out, _ = helpers.run_main(
            privacy_scan.main, ["--root", str(helpers.FIXTURE_REPO), "website/src/content/docs/clean.md"]
        )
        self.assertEqual((code, out), (0, ""))

    def test_findings_exit_one(self) -> None:
        code, out, _ = helpers.run_main(privacy_scan.main, ["--root", str(helpers.FIXTURE_REPO)])
        self.assertEqual(code, 1)
        self.assertIn("website/src/content/docs/guide/bad.mdx:12: email: someone@example.com", out)

    def test_json_output(self) -> None:
        code, out, _ = helpers.run_main(privacy_scan.main, ["--root", str(helpers.FIXTURE_REPO), "--json", "--prose-only"])
        payload = json.loads(out)
        self.assertEqual(code, 1)
        self.assertEqual([f["rule"] for f in payload["findings"]], ["email"])


if __name__ == "__main__":
    unittest.main()

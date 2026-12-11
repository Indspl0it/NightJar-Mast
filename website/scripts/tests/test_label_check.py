"""Tests for label_check.py."""

from __future__ import annotations

import json
import unittest

import helpers
import label_check
from doc_common import parse_text

ALLOW_FILE = helpers.FIXTURES / "label_allow_test.txt"


class LabelTestBase(unittest.TestCase):
    index: label_check.LabelIndex
    allowed: set[str]

    @classmethod
    def setUpClass(cls) -> None:
        cls.index = label_check.build_index(helpers.FIXTURE_REPO)
        cls.allowed = label_check.load_allow(ALLOW_FILE)

    def unknown(self, source: str, display: str = "page.md") -> list[str]:
        page = parse_text(source, display)
        return [f.text for f in label_check.check_page(page, self.index, self.allowed)]

    def assertKnown(self, source: str) -> None:
        self.assertEqual(self.unknown(source), [], source)

    def assertUnknown(self, source: str) -> None:
        self.assertTrue(self.unknown(source), source)


class IndexTest(LabelTestBase):
    def test_reads_values_and_qualifier_folders_only(self) -> None:
        self.assertEqual(self.index.files, 2)  # values/strings_demo.xml and values-night/strings_night.xml
        self.assertEqual(self.index.errors, [])

    def test_values_dir_rules(self) -> None:
        for name in ("values", "values-night", "values-v31", "values-sw600dp", "values-land", "values-ldrtl", "values-car"):
            with self.subTest(name=name):
                self.assertTrue(label_check.is_values_dir(name))
        for name in ("values-fr", "values-en-rGB", "values-b+sr+Latn", "values-hi-night", "drawable", "valuesx"):
            with self.subTest(name=name):
                self.assertFalse(label_check.is_values_dir(name))

    def test_android_text_escapes(self) -> None:
        self.assertEqual(label_check.android_text(r"Don\'t \"go\" \@ \? \u00e9"), "Don't \"go\" @ ? \u00e9")
        self.assertEqual(label_check.android_text('"quoted"'), "quoted")


class MatchTest(LabelTestBase):
    def test_exact_and_normalised_matches(self) -> None:
        for source in (
            "Select **Start monitoring**.",
            "Select **Don't ask again**.",
            "Select **Don\u2019t ask again**.",
            "Select **Tom &amp; Jerry**.",
            "Select **Tom & Jerry**.",
            "Read **Battery at 50%**.",
            "Read **Quoted value**.",
            "Read **Loading...**.",
            "Read **Loading\u2026**.",
            "Read **Line one line two**.",
            "Read **Caf\u00e9 mode**.",
            "Read **NightJar**.",
            "Pick **Detect** or **Prevent**.",
            "Read **Night label**.",
            "Select __Start monitoring__.",
            "Select **[Start monitoring](/NightJar-Mast/guide/monitoring/)**.",
            "Select **Start\nmonitoring** now.",
        ):
            with self.subTest(source=source):
                self.assertKnown(source)

    def test_placeholders_match_any_text(self) -> None:
        self.assertKnown("Read **3 alerts on SIM 1**.")
        self.assertKnown("Read **Restore all settings**.")
        self.assertKnown("Read **2 days**.")
        self.assertUnknown("Read **alerts on SIM 1**.")
        self.assertUnknown("Read **Restore settings**.")

    def test_unknown_labels(self) -> None:
        self.assertUnknown("Select **Stop everything**.")
        self.assertUnknown("Select **start monitoring**.")  # case matters
        self.assertUnknown("Select **D\u00e9marrer la surveillance**.")  # locale folder skipped
        self.assertUnknown("Select **Build only label**.")  # build folder skipped

    def test_closest_hint(self) -> None:
        self.assertEqual(self.unknown("Select **Start monitorng**."), ['"Start monitorng" (closest string: "Start monitoring")'])

    def test_allow_list(self) -> None:
        self.assertKnown("**On the phone:** open the app.")
        self.assertKnown("**Lead-in term** here.")
        self.assertUnknown("**# a lead-in, not a UI label** here.")

    def test_bold_in_code_and_inline_code_ignored(self) -> None:
        self.assertKnown("Run `**Not a label**` and **`code`**.\n\n```md\n**Also not**\n```\n")

    def test_line_number(self) -> None:
        page = parse_text("First line\nsecond **Stop everything** line.")
        findings = label_check.check_page(page, self.index, self.allowed)
        self.assertEqual([(f.line, f.rule) for f in findings], [(2, "unknown-label")])

    def test_italic_and_single_star_not_bold(self) -> None:
        self.assertKnown("An *emphasis* and a 2 * 3 sum and snake_case_name.")


class CommandLineTest(unittest.TestCase):
    def test_clean_page_exits_zero(self) -> None:
        code, out, _ = helpers.run_main(
            label_check.main,
            ["--root", str(helpers.FIXTURE_REPO), "--allow", str(ALLOW_FILE), "website/src/content/docs/clean.md"],
        )
        self.assertEqual((code, out), (0, ""))

    def test_findings_exit_one(self) -> None:
        code, out, _ = helpers.run_main(label_check.main, ["--root", str(helpers.FIXTURE_REPO), "--allow", str(ALLOW_FILE)])
        self.assertEqual(code, 1)
        self.assertIn('website/src/content/docs/guide/bad.mdx:10: unknown-label: "Stop everything"', out)

    def test_json_output(self) -> None:
        code, out, _ = helpers.run_main(
            label_check.main, ["--root", str(helpers.FIXTURE_REPO), "--allow", str(ALLOW_FILE), "--json"]
        )
        payload = json.loads(out)
        self.assertEqual(code, 1)
        self.assertEqual(payload["count"], 1)
        self.assertEqual(payload["findings"][0]["rule"], "unknown-label")

    def test_allow_list_holds_only_the_template_lead_ins(self) -> None:
        # The detector and action sections open their plain lines with these lead-ins. Any other
        # bold text must be a string of the app.
        self.assertEqual(
            label_check.load_allow(label_check.DEFAULT_ALLOW),
            {"Normal causes", "Severity", "Needs", "Limits", "Changes", "Calls and data", "Revert"},
        )


if __name__ == "__main__":
    unittest.main()

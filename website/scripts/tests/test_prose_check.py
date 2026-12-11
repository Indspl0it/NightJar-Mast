"""Tests for prose_check.py: one positive and one negative case for each rule."""

from __future__ import annotations

import json
import unittest

import helpers
import label_check
import prose_check
from doc_common import parse_text


def rules(source: str, display: str = "page.md") -> list[tuple[int, str]]:
    return [(f.line, f.rule) for f in prose_check.check_page(parse_text(source, display))]


def rule_names(source: str, display: str = "page.md") -> set[str]:
    return {rule for _, rule in rules(source, display)}


class QuestionMarkTest(unittest.TestCase):
    def test_flags_prose_heading_cell_title_description(self) -> None:
        self.assertIn("question-mark", rule_names("Open the app?"))
        self.assertIn("question-mark", rule_names("## Setup steps?"))
        self.assertIn("question-mark", rule_names("| Value? | x |\n|---|---|"))
        self.assertIn((2, "question-mark"), rules("---\ntitle: Setup?\n---\n"))
        self.assertIn((2, "question-mark"), rules("---\ndescription: Setup?\n---\n"))

    def test_skips_code_urls_tags_other_keys(self) -> None:
        clean = (
            "---\ntitle: Setup\ntagline: Ready?\n---\n"
            "Run `a?b` and open https://x.org/?q=1 now.\n\n"
            '<a title="Ready?">Open the link.</a>\n\n```sh\necho ok?\n```\n'
        )
        self.assertNotIn("question-mark", rule_names(clean))


class OpenerTest(unittest.TestCase):
    def test_each_banned_opener(self) -> None:
        for word in ("What", "How", "Why", "When", "Where", "Who", "Not", "No", "no", "NOT"):
            with self.subTest(word=word):
                self.assertIn("opener", rule_names(f"{word} the modem logs show a sign."))

    def test_flags_heading_cell_list_item_aside_and_second_sentence(self) -> None:
        self.assertIn((1, "opener"), rules("## How monitoring works"))
        self.assertIn((3, "opener"), rules("| A | B |\n|---|---|\n| No data | x |"))
        self.assertIn((1, "opener"), rules("- Why it matters"))
        self.assertIn((1, "opener"), rules(":::note[When to use it]\nText.\n:::"))
        self.assertIn((2, "opener"), rules("Open the app.\nNot every phone shows it."))
        self.assertIn("opener", rule_names("**No** signal."))
        self.assertIn("opener", rule_names('"Not available" shows here.'))

    def test_allows_similar_words(self) -> None:
        source = "Notes go here. Nowhere else. Know the limits. Whole cells. However it runs. Whenever."
        self.assertNotIn("opener", rule_names(source))

    def test_allows_word_inside_sentence(self) -> None:
        self.assertNotIn("opener", rule_names("Mast shows no fault when the log is encrypted."))


class FirstPersonTest(unittest.TestCase):
    def test_flags_each_form(self) -> None:
        for text in ("Then we open it.", "Our app runs.", "Tell us more.", "Then I open it.", "Let's start.", "Let\u2019s start."):
            with self.subTest(text=text):
                self.assertIn("first-person", rule_names(text))

    def test_allows_us_country_io_and_words(self) -> None:
        self.assertNotIn("first-person", rule_names("US carriers use I/O ports. The user owns weights, tours and focus."))


class FillerTest(unittest.TestCase):
    def test_flags_each_filler(self) -> None:
        words = (
            "simply", "just", "basically", "easily", "seamless", "seamlessly", "powerful",
            "robust", "note that", "Note that", "in order to", "very", "really", "actually",
        )
        for word in words:
            with self.subTest(word=word):
                self.assertIn("filler", rule_names(f"Mast {word} records the sign."))

    def test_allows_longer_words(self) -> None:
        self.assertNotIn("filler", rule_names("Justify the robustness of every notebook entry."))


class WordRulesTest(unittest.TestCase):
    def test_incident(self) -> None:
        self.assertIn("incident", rule_names("Each incident shows a verdict."))
        self.assertIn("incident", rule_names("Incidents show a verdict."))
        self.assertNotIn("incident", rule_names("Each alert shows a verdict. Incidental data stays."))

    def test_phone_maker(self) -> None:
        self.assertIn("phone-maker", rule_names("The phone maker sets it."))
        self.assertIn("phone-maker", rule_names("Phone-makers set it."))
        self.assertNotIn("phone-maker", rule_names("The OEM sets it. The phone makes a call."))

    def test_semicolon(self) -> None:
        self.assertIn("semicolon", rule_names("Open it; then close it."))
        self.assertNotIn("semicolon", rule_names("Tom &amp; Jerry use `a; b` here."))

    def test_self_reference(self) -> None:
        for text in ("This page lists the steps.", "In this section, open it.", "Below you find the steps."):
            with self.subTest(text=text):
                self.assertIn("self-reference", rule_names(text))
        self.assertNotIn("self-reference", rule_names("Open the page. The section below lists steps."))

    def test_other_project(self) -> None:
        name = "Graphene" + "OS"
        self.assertIn("other-project", rule_names(f"{name} does it."))
        self.assertIn("other-project", rule_names(f"{name.lower()} does it."))
        self.assertIn("other-project", rule_names("Graphene " + "OS does it."))
        self.assertNotIn("other-project", rule_names("Graphene sheets conduct. The OS boots."))

    def test_abbreviation(self) -> None:
        self.assertIn("abbreviation", rule_names("Use a value, e.g. three."))
        self.assertIn("abbreviation", rule_names("Use a value, i.e. three."))
        self.assertIn("abbreviation", rule_names("Use a value (E.g. three)."))
        self.assertNotIn("abbreviation", rule_names("Use the egress view. The ie flag stays."))


class LongSentenceTest(unittest.TestCase):
    def test_over_limit_is_warn(self) -> None:
        sentence = " ".join(["word"] * 26) + "."
        findings = prose_check.check_page(parse_text(sentence))
        long = [f for f in findings if f.rule == "long-sentence"]
        self.assertEqual(len(long), 1)
        self.assertEqual(long[0].level, "warn")

    def test_at_limit_is_fine(self) -> None:
        self.assertNotIn("long-sentence", rule_names(" ".join(["word"] * 25) + "."))


class LineNumberTest(unittest.TestCase):
    def test_finding_points_at_the_word_line(self) -> None:
        source = "---\ntitle: T\n---\n\nThe first line\nhas the word really in it."
        self.assertIn((6, "filler"), rules(source))

    def test_mdx_import_and_d2_skipped(self) -> None:
        source = "import we from './we.astro';\n\n```d2\nwhy: \"No?\"; we\n```\n\nMast records the sign.\n"
        self.assertEqual(rules(source, "page.mdx"), [])


def visual(source: str, display: str = "page.mdx") -> list[tuple[int, str]]:
    findings = prose_check.check_page(parse_text(source, display))
    return [(f.line, f.text) for f in findings if f.rule == "visual"]


class VisualTest(unittest.TestCase):
    def test_badge_variant_flagged_plain_badge_allowed(self) -> None:
        self.assertEqual(len(visual('<Badge text="Root" variant="tip" />')), 1)
        self.assertEqual(visual('<Badge text="Root" />'), [])

    def test_multiline_badge_reports_tag_line(self) -> None:
        source = 'Text.\n\n<Badge\n  text="Root"\n  variant="caution"\n/>\n'
        self.assertEqual([line for line, _ in visual(source)], [3])

    def test_card_and_linkcard_icon(self) -> None:
        self.assertEqual(len(visual('<Card title="Monitor" icon="star">\nBody.\n</Card>')), 1)
        self.assertEqual(len(visual('<LinkCard title="Install" href="/NightJar-Mast/install/" icon="right-arrow" />')), 1)
        self.assertEqual(visual('<Card title="Monitor">\nBody.\n</Card>\n<LinkCard title="Install" href="/x/" />'), [])
        self.assertEqual(visual('<CardGrid icon="x">\n</CardGrid>'), [])  # only Card and LinkCard

    def test_colour_classes(self) -> None:
        for cls in ("nj-tag-threat", "nj-tag-suspicious", "nj-tag-secure", "nj-net-2g", "nj-net-lte"):
            with self.subTest(cls=cls):
                found = visual(f'| <span class="nj-tag {cls}">X</span> | y |\n|---|---|')
                self.assertEqual(found, [(1, f"colour class: {cls}")])
        self.assertEqual(visual('<span class="nj-tag">Info</span> <span class="nj-tag-threats">X</span>'), [])

    def test_emoji(self) -> None:
        for char in ("\u2705", "\u274c", "\u26a0\ufe0f", "\U0001F600", "\U0001F1EE\U0001F1F3", "\u2b50", "\u2713"):
            with self.subTest(char=char):
                self.assertEqual(len(visual(f"Status {char} here.", "page.md")), 1)
        self.assertEqual(len(visual("---\ntitle: Title \U0001F680\n---\n", "page.md")), 1)
        self.assertEqual(visual("Arrows \u2192 and \u2190, \u00b0C, \u2264 5, \u00e9, \u2014 and \u2026 stay.", "page.md"), [])

    def test_shield_images(self) -> None:
        source = "[![Build](https://img.shields.io/badge/x-y-green)](https://x.org)\n\n[b]: https://badgen.net/badge/a/b\n"
        self.assertEqual(len(visual(source, "README.md")), 2)
        self.assertEqual(visual("![Logo](logo.svg)", "README.md"), [])

    def test_code_and_inline_code_skipped(self) -> None:
        source = (
            '```mdx\n<Badge text="x" variant="tip" />\n<span class="nj-tag-threat">\u2705</span>\n```\n\n'
            'Write `<Badge variant="tip" />` never.\n'
        )
        self.assertEqual(visual(source), [])

    def test_visual_findings_exit_one(self) -> None:
        findings = prose_check.check_page(parse_text('<Badge text="Root" variant="tip" />', "page.mdx"))
        self.assertEqual([f.rule for f in findings], ["visual"])


class LabelExemptionTest(unittest.TestCase):
    labels: label_check.LabelIndex

    @classmethod
    def setUpClass(cls) -> None:
        cls.labels = label_check.build_index(helpers.FIXTURE_REPO)

    def found(self, source: str) -> list[str]:
        findings = prose_check.check_page(parse_text(source), self.labels)
        return [f.rule for f in findings]

    def test_first_person_inside_label_exempt(self) -> None:
        self.assertEqual(self.found("Select **Until I leave here** to keep it."), [])
        self.assertEqual(self.found("Then I select **Until I leave here**."), ["first-person"])

    def test_question_mark_inside_label_exempt_and_sentence_not_split(self) -> None:
        self.assertEqual(self.found("The app asks **User-initiated?** in a dialog."), [])
        self.assertEqual(self.found("The app asks **User-initiated?** in a dialog?"), ["question-mark"])

    def test_opener_inside_label_exempt(self) -> None:
        self.assertEqual(self.found("**No signal** shows on the card."), [])
        self.assertEqual(self.found("The card shows **Block 2G is on. No cross-check possible.**"), [])
        self.assertEqual(self.found("**No signal** shows. No card opens."), ["opener"])

    def test_long_label_counts_as_one_word(self) -> None:
        label = (
            "Each SIM is compared with the last SIM in the same slot and only a hash of the SIM data is kept on the phone"
        )
        self.assertEqual(self.found(f"The sheet shows **{label}** at the top."), [])
        padding = " ".join(["word"] * 24)
        self.assertEqual(self.found(f"The sheet shows **{label}** {padding}."), ["long-sentence"])

    def test_unknown_bold_and_allow_list_are_not_exempt(self) -> None:
        self.assertEqual(self.found("Select **Until we leave**."), ["first-person"])
        self.assertEqual(self.found("**No such label** shows."), ["opener"])

    def test_whole_cell_or_heading_label_exempt(self) -> None:
        self.assertEqual(self.found("| Option | Result |\n|---|---|\n| Until I leave here | Lockdown ends. |"), [])
        self.assertEqual(self.found("### Until I leave here"), [])
        self.assertEqual(self.found("## User-initiated?"), [])
        self.assertEqual(self.found("| **No signal** | x |\n|---|---|"), [])

    def test_partial_cell_heading_and_paragraph_not_exempt(self) -> None:
        self.assertEqual(self.found("| Until I leave here now | x |\n|---|---|"), ["first-person"])
        self.assertEqual(self.found("### Until I leave"), ["first-person"])
        self.assertEqual(self.found("Until I leave here"), ["first-person"])  # a paragraph needs bold
        self.assertEqual(self.found("- Until I leave here"), ["first-person"])  # so does a list item

    def test_without_index_nothing_is_exempt(self) -> None:
        findings = prose_check.check_page(parse_text("Select **Until I leave here**."))
        self.assertEqual([f.rule for f in findings], ["first-person"])


class YesNoCellTest(unittest.TestCase):
    def test_yes_no_cells_exempt_from_opener(self) -> None:
        for cell in ("No", "no", "No.", "Yes", "**No**", "No:"):
            with self.subTest(cell=cell):
                self.assertNotIn("opener", rule_names(f"| Feature | Root |\n|---|---|\n| Map | {cell} |"))

    def test_longer_cells_and_prose_still_flagged(self) -> None:
        self.assertIn("opener", rule_names("| Feature | Root |\n|---|---|\n| Map | No root needed |"))
        self.assertIn("opener", rule_names("No."))  # a paragraph, not a table cell
        self.assertIn("opener", rule_names("- No"))  # a list item, not a table cell


class MetaTextTest(unittest.TestCase):
    def test_flags_each_phrase(self) -> None:
        phrases = (
            "The table below lists the steps.",
            "The steps are listed below.",
            "The values are shown above.",
            "See below for the steps.",
            "Set it as above.",
            "The list below shows the values.",
            "Below lists the values.",
            "Above shows the values.",
            "Open the following screens.",
            "Here is the list.",
            "Here are the steps.",
            "Both checks are of equal weight.",
            "This guide covers the setup.",
            "This document covers the setup.",
            "THE FOLLOWING values apply.",
        )
        for phrase in phrases:
            with self.subTest(phrase=phrase):
                self.assertIn("meta-text", rule_names(phrase))

    def test_allows_measurements_and_similar_words(self) -> None:
        clean = (
            "Mast flags a signal above 30 dBm. A level below 2 dB is weak. "
            "Mast follows the cell. Where is fine in a table. There are three. "
            "The guide button opens the app. Equal values stay."
        )
        self.assertNotIn("meta-text", rule_names(clean))

    def test_label_with_meta_phrase_is_exempt(self) -> None:
        labels = label_check.LabelIndex()
        labels.add("Here is the list")
        findings = prose_check.check_page(parse_text("Select **Here is the list** to open it."), labels)
        self.assertEqual(findings, [])


class FrontmatterYamlTest(unittest.TestCase):
    def yaml_lines(self, source: str) -> list[int]:
        return [line for line, rule in rules(source) if rule == "frontmatter-yaml"]

    def test_unquoted_colon_flagged(self) -> None:
        self.assertEqual(self.yaml_lines("---\ntitle: Setup: steps\n---\n"), [2])
        self.assertEqual(self.yaml_lines("---\ntitle: T\ndescription: Two parts: one and two.\n---\n"), [3])
        self.assertEqual(self.yaml_lines("---\ntitle: Setup:\n---\n"), [2])
        self.assertEqual(self.yaml_lines("---\ntitle: Setup:\tsteps\n---\n"), [2])

    def test_continuation_line_flagged(self) -> None:
        self.assertEqual(self.yaml_lines("---\ndescription: First line\n  then two: parts\n---\n"), [3])

    def test_valid_values_allowed(self) -> None:
        clean = (
            '---\ntitle: "Setup: steps"\ndescription: \'Two parts: one\'\n'
            "sidebar:\n  label: Other: key\n---\n\nBody text.\n"
        )
        self.assertEqual(self.yaml_lines(clean), [])
        self.assertEqual(self.yaml_lines("---\ntitle: Time 10:30 and a:b\n---\n"), [])
        self.assertEqual(self.yaml_lines("---\ndescription: >\n  Folded: value\n---\n"), [])
        self.assertEqual(self.yaml_lines("Body: text with a colon.\n"), [])


class CommandLineTest(unittest.TestCase):
    def test_clean_page_exits_zero(self) -> None:
        code, out, _ = helpers.run_main(
            prose_check.main, ["--root", str(helpers.FIXTURE_REPO), "website/src/content/docs/clean.md"]
        )
        self.assertEqual((code, out), (0, ""))

    def test_findings_exit_one_with_text_format(self) -> None:
        code, out, err = helpers.run_main(prose_check.main, ["--root", str(helpers.FIXTURE_REPO)])
        self.assertEqual(code, 1)
        self.assertIn('website/src/content/docs/guide/bad.mdx:10: filler: "really"', out)
        self.assertIn("prose_check: 1 finding(s) in 1 of 2 file(s)", err)

    def test_json_output(self) -> None:
        code, out, _ = helpers.run_main(prose_check.main, ["--root", str(helpers.FIXTURE_REPO), "--json"])
        payload = json.loads(out)
        self.assertEqual(code, 1)
        self.assertEqual(payload["tool"], "prose_check")
        self.assertEqual(payload["files"], 2)
        self.assertEqual(payload["findings"][0]["rule"], "filler")
        self.assertEqual(payload["findings"][0]["line"], 10)


if __name__ == "__main__":
    unittest.main()

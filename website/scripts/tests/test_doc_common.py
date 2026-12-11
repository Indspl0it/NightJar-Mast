"""Tests for the shared Markdown extractor."""

from __future__ import annotations

import unittest

import helpers  # noqa: F401  (sets the import path)
from doc_common import PLACEHOLDER, discover, parse_text, sentences, split_table_row, word_count


def texts(source: str, display: str = "page.md") -> list[tuple[str, int, str]]:
    return [(s.kind, s.line, s.text) for s in parse_text(source, display).segments]


class FrontmatterTest(unittest.TestCase):
    def test_title_and_description_kept_other_keys_skipped(self) -> None:
        source = '---\ntitle: "Quoted title"\ndescription: \'It\'\'s fine\'\nsidebar:\n  label: Skip me\n---\nBody.\n'
        segments = texts(source)
        self.assertIn(("title", 2, "Quoted title"), segments)
        self.assertIn(("description", 3, "It's fine"), segments)
        self.assertNotIn("Skip me", " ".join(t for _, _, t in segments))
        self.assertIn(("paragraph", 7, "Body."), segments)

    def test_folded_and_continued_scalars(self) -> None:
        source = "---\ntitle: >\n  Folded\n  title\ndescription: First\n  second\n---\n"
        segments = texts(source)
        self.assertIn(("title", 3, "Folded title"), segments)
        self.assertIn(("description", 5, "First second"), segments)

    def test_comment_after_plain_scalar_removed(self) -> None:
        self.assertIn(("title", 2, "Name"), texts("---\ntitle: Name # comment\n---\n"))

    def test_no_frontmatter(self) -> None:
        self.assertEqual(texts("Plain text."), [("paragraph", 1, "Plain text.")])


class MaskingTest(unittest.TestCase):
    def test_fenced_code_dropped_including_longer_close_and_tilde(self) -> None:
        source = "A.\n\n````md\n```\ninside\n```\n````\n\n~~~d2\nbox: x\n~~~\nB.\n"
        self.assertEqual([t for _, _, t in texts(source)], ["A.", "B."])

    def test_unclosed_fence_runs_to_end(self) -> None:
        self.assertEqual([t for _, _, t in texts("A.\n```\nhidden\n")], ["A."])

    def test_inline_code_becomes_placeholder(self) -> None:
        segments = texts("Run `a; b?` and ``x ` y`` now.")
        self.assertEqual(segments[0][2], f"Run {PLACEHOLDER} and {PLACEHOLDER} now.")

    def test_unmatched_backtick_stays(self) -> None:
        self.assertEqual(texts("A ` alone.")[0][2], "A ` alone.")

    def test_tags_and_attributes_removed_children_kept(self) -> None:
        source = '<figure>\n<Image src={x} alt="Why? we;" />\n<figcaption>Caption text</figcaption>\n</figure>\n'
        joined = " ".join(t for _, _, t in texts(source, "page.mdx"))
        self.assertIn("Caption text", joined)
        self.assertNotIn("Why", joined)

    def test_multiline_tag_keeps_line_numbers(self) -> None:
        source = '<Card\n  title="Why?"\n  icon="x">\n</Card>\n\nAfter.\n'
        self.assertIn(("paragraph", 6, "After."), texts(source, "page.mdx"))

    def test_less_than_in_prose_is_text(self) -> None:
        self.assertEqual(texts("Signal <5 dB and a < b.")[0][2], "Signal <5 dB and a < b.")

    def test_html_comment_removed(self) -> None:
        self.assertEqual([t for _, _, t in texts("<!-- why?\nwe -->\nText.")], ["Text."])

    def test_mdx_import_and_expression_removed(self) -> None:
        source = "import { A,\n  B } from 'x';\nexport const y = 1;\n\nText {/* why? */} here.\n"
        self.assertEqual([t for _, _, t in texts(source, "page.mdx")], ["Text   here."])

    def test_md_keeps_braces_and_import_word(self) -> None:
        self.assertEqual(texts("import this {word}.")[0][2], "import this {word}.")

    def test_links_urls_images(self) -> None:
        source = "See [the guide](/NightJar-Mast/install/ \"T\") and https://x.org/a?b=1, ![alt?](p.png) [ref][r].\n\n[r]: https://x.org\n"
        self.assertEqual(" ".join(texts(source)[0][2].split()), f"See the guide and {PLACEHOLDER}, ref.")

    def test_entities_unescaped(self) -> None:
        self.assertEqual(texts("Tom &amp; Jerry")[0][2], "Tom & Jerry")


class StructureTest(unittest.TestCase):
    def test_headings_lists_tables_asides(self) -> None:
        source = (
            "# Head\n\nPara one\ncontinues.\n\n- Item one\n  more\n1. Item two\n\n"
            "| A | B \\| C |\n|---|:-:|\n| x | y |\n\n:::note[Aside title]\nInside.\n:::\n\n> Quote.\n\n---\n"
        )
        segments = texts(source)
        self.assertEqual(
            segments,
            [
                ("heading", 1, "Head"),
                ("paragraph", 3, "Para one continues."),
                ("list-item", 6, "Item one more"),
                ("list-item", 8, "Item two"),
                ("table-cell", 10, "A"),
                ("table-cell", 10, "B | C"),
                ("table-cell", 12, "x"),
                ("table-cell", 12, "y"),
                ("aside-title", 14, "Aside title"),
                ("paragraph", 15, "Inside."),
                ("paragraph", 18, "Quote."),
            ],
        )

    def test_line_at_spans_lines(self) -> None:
        segment = parse_text("First line\nsecond line\nthird.").segments[0]
        self.assertEqual(segment.line_at(0), 1)
        self.assertEqual(segment.line_at(segment.text.index("second")), 2)
        self.assertEqual(segment.line_at(segment.text.index("third")), 3)

    def test_split_table_row(self) -> None:
        self.assertEqual(split_table_row("| a | b |"), ["a", "b"])
        self.assertEqual(split_table_row("a | b"), ["a", "b"])


class TextHelpersTest(unittest.TestCase):
    def test_sentences(self) -> None:
        got = list(sentences('One. Two! "Three?" Four 3.5 five'))
        self.assertEqual([s for _, s in got], ["One.", "Two!", '"Three?"', "Four 3.5 five"])
        self.assertEqual(got[1][0], 5)

    def test_word_count(self) -> None:
        self.assertEqual(word_count("**Turn on** the read-only mode, version 3.5."), 7)
        self.assertEqual(word_count(f"Run {PLACEHOLDER} now"), 3)


class DiscoverTest(unittest.TestCase):
    def test_default_discovery_finds_docs_pages(self) -> None:
        names = sorted(p.name for p in discover(helpers.FIXTURE_REPO))
        self.assertEqual(names, ["bad.mdx", "clean.md"])

    def test_explicit_missing_path_raises(self) -> None:
        with self.assertRaises(FileNotFoundError):
            discover(helpers.FIXTURE_REPO, ["missing.md"])


if __name__ == "__main__":
    unittest.main()

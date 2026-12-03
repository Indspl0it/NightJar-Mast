package dev.nightjar.mast.app.help

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.help.HelpBlock.Bullets
import dev.nightjar.mast.app.help.HelpBlock.CodeBlock
import dev.nightjar.mast.app.help.HelpBlock.Heading
import dev.nightjar.mast.app.help.HelpBlock.Image
import dev.nightjar.mast.app.help.HelpBlock.Numbered
import dev.nightjar.mast.app.help.HelpBlock.Paragraph
import dev.nightjar.mast.app.help.HelpBlock.Quote
import dev.nightjar.mast.app.help.HelpBlock.Table
import dev.nightjar.mast.app.help.HelpInline.Bold
import dev.nightjar.mast.app.help.HelpInline.Code
import dev.nightjar.mast.app.help.HelpInline.PageLink
import dev.nightjar.mast.app.help.HelpInline.Text
import org.junit.Test

/** The Markdown subset of the user guide. */
class HelpMarkdownTest {

    @Test
    fun `headings, paragraphs and joined paragraph lines`() {
        val blocks = HelpMarkdown.parse("# Title\n\nFirst line\nsecond line.\n\n## Part ##\nNext.")
        assertThat(blocks).containsExactly(
            Heading(1, listOf(Text("Title"))),
            Paragraph(listOf(Text("First line second line."))),
            Heading(2, listOf(Text("Part"))),
            Paragraph(listOf(Text("Next."))),
        ).inOrder()
    }

    @Test
    fun `bullets and numbered lists keep their order and start`() {
        val blocks = HelpMarkdown.parse("- One\n- Two\n\n3. Three\n4) Four\n")
        assertThat(blocks).containsExactly(
            Bullets(listOf(listOf(Text("One")), listOf(Text("Two")))),
            Numbered(3, listOf(listOf(Text("Three")), listOf(Text("Four")))),
        ).inOrder()
    }

    @Test
    fun `a table gets as many cells per row as the header`() {
        val blocks = HelpMarkdown.parse("| A | B |\n|---|:---:|\n| 1 | 2 |\n| 3 |\n| 4 | 5 | 6 |\n")
        val table = blocks.single() as Table
        assertThat(table.header).containsExactly(listOf(Text("A")), listOf(Text("B"))).inOrder()
        assertThat(table.rows).containsExactly(
            listOf(listOf(Text("1")), listOf(Text("2"))),
            listOf(listOf(Text("3")), emptyList()),
            listOf(listOf(Text("4")), listOf(Text("5"))),
        ).inOrder()
    }

    @Test
    fun `an escaped pipe stays inside its cell`() {
        val table = HelpMarkdown.parse("| A |\n|---|\n| x \\| y |\n").single() as Table
        assertThat(table.rows.single().single()).containsExactly(Text("x | y"))
    }

    @Test
    fun `a line with pipes but no separator is a paragraph`() {
        assertThat(HelpMarkdown.parse("| not a table |").single()).isInstanceOf(Paragraph::class.java)
    }

    @Test
    fun `quotes and fenced code`() {
        val blocks = HelpMarkdown.parse("> Quoted\n> text.\n\n```\nline 1\n  line 2\n```\n")
        assertThat(blocks).containsExactly(
            Quote(listOf(Text("Quoted text."))),
            CodeBlock("line 1\n  line 2"),
        ).inOrder()
    }

    @Test
    fun `an unclosed fence takes the rest of the page`() {
        assertThat(HelpMarkdown.parse("```\na\nb").single()).isEqualTo(CodeBlock("a\nb"))
    }

    @Test
    fun `an image on its own line maps to a bundled asset, a web image does not`() {
        val blocks = HelpMarkdown.parse(
            "![The Status screen](../../ui/feature-status/src/test/snapshots/status/status_dark.png)\n\n" +
                "![Remote](https://example.com/a.png)",
        )
        assertThat(blocks).containsExactly(
            Image("The Status screen", "help/images/ui/feature-status/src/test/snapshots/status/status_dark.png"),
            Image("Remote", null),
        ).inOrder()
    }

    @Test
    fun `strong text, code spans and page links`() {
        val inlines = HelpMarkdown.inlines("Tap **Restore**, see [Privacy](privacy.md) and `com.android.phone`.")
        assertThat(inlines).containsExactly(
            Text("Tap "),
            Bold("Restore"),
            Text(", see "),
            PageLink("Privacy", "privacy"),
            Text(" and "),
            Code("com.android.phone"),
            Text("."),
        ).inOrder()
    }

    @Test
    fun `a link to something that is not bundled becomes plain text`() {
        assertThat(HelpMarkdown.inlines("Read [the law](https://example.com) now."))
            .containsExactly(Text("Read the law now."))
    }

    @Test
    fun `broken marks read as text`() {
        assertThat(HelpMarkdown.inlines("a ** b ` c [d] (e) [f](")).containsExactly(Text("a ** b ` c [d] (e) [f]("))
        assertThat(HelpMarkdown.inlines("\\*\\*not bold\\*\\*")).containsExactly(Text("**not bold**"))
    }

    @Test
    fun `CRLF line ends read the same as LF`() {
        assertThat(HelpMarkdown.parse("# A\r\n\r\nB\r\n")).isEqualTo(HelpMarkdown.parse("# A\n\nB\n"))
    }

    @Test
    fun `a huge page is cut, and the block count is capped`() {
        val many = "x\n\n".repeat(HelpMarkdown.MAX_BLOCKS + 10)
        assertThat(HelpMarkdown.parse(many)).hasSize(HelpMarkdown.MAX_BLOCKS)
        val long = "a".repeat(HelpMarkdown.MAX_CHARS + 100)
        val text = (HelpMarkdown.parse(long).single() as Paragraph).inlines.single() as Text
        assertThat(text.text.length).isEqualTo(HelpMarkdown.MAX_CHARS)
    }

    @Test
    fun `empty input has no block`() {
        assertThat(HelpMarkdown.parse("")).isEmpty()
        assertThat(HelpMarkdown.parse("\n\n  \n")).isEmpty()
    }
}

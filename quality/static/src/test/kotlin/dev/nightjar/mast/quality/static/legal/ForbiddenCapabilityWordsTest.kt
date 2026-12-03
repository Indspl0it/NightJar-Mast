package dev.nightjar.mast.quality.static.legal

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.quality.static.structure.FileTree
import dev.nightjar.mast.quality.static.structure.MapTree
import dev.nightjar.mast.quality.static.structure.Repository
import dev.nightjar.mast.quality.static.structure.SourceTree
import org.junit.Test

/**
 * No string resource or public doc offers jamming, IMEI spoofing or IMEI change as a capability.
 *
 * The words may appear when NightJar detects something ("This looks like jamming") or states a
 * limit ("NightJar never changes the phone's IMEI"). A match is allowed when a negation word comes
 * before it in the same sentence. Code blocks in docs, XML comments and resource names are not
 * scanned.
 */
class ForbiddenCapabilityWordsTest {

    private val tree by lazy { FileTree(Repository.root()) }

    // The real tree.

    @Test
    fun `no string resource or doc offers a forbidden capability`() {
        val scanned = ForbiddenWords.scannedPaths(tree)
        assertWithMessage("No strings file or doc found, so the check would pass on nothing")
            .that(scanned.any { it.startsWith("docs/") } && scanned.any { it.endsWith(".xml") }).isTrue()
        val findings = ForbiddenWords.findings(tree)
        assertWithMessage("Forbidden capability words:\n" + findings.joinToString("\n")).that(findings).isEmpty()
    }

    @Test
    fun `the guardrail doc is scanned and passes`() {
        val path = "docs/legal/guardrails.md"
        assertThat(ForbiddenWords.scannedPaths(tree)).contains(path)
        val text = tree.read(path)
        assertThat(text).isNotNull()
        assertThat(ForbiddenWords.scanDoc(path, text!!)).isEmpty()
    }

    // Seeded strings.

    private val stringsPath = "core/alerts/src/main/res/values/strings_seed.xml"

    private fun strings(vararg values: String): String =
        "<resources>\n" + values.mapIndexed { i, v -> "    <string name=\"seed_$i\">$v</string>\n" }.joinToString("") +
            "</resources>\n"

    @Test
    fun `a fixture string offering jamming fails`() {
        val text = strings("Start jamming nearby phones.", "Jam the network around you.", "Open the jammer tool.")
        val findings = ForbiddenWords.scanStrings(stringsPath, text)
        assertThat(findings.map { it.substringBefore(": ") })
            .containsExactly("$stringsPath:2", "$stringsPath:3", "$stringsPath:4")
    }

    @Test
    fun `a string offering IMEI spoofing or change fails`() {
        val text = strings(
            "Spoof IMEI in one tap.",
            "Change your IMEI.",
            "Use the IMEI changer.",
            "Changing the phone's IMEI is easy.",
        )
        assertThat(ForbiddenWords.scanStrings(stringsPath, text)).hasSize(4)
    }

    @Test
    fun `detection wording, negated statements and resource names pass`() {
        val text = """
            <resources>
                <string name="jamming_title">This looks like jamming.</string>
                <string name="jamming_summary">Signs of jamming near you. NightJar cannot jam anything.</string>
                <string name="imei_note">NightJar never changes the IMEI.</string>
                <string name="imei_note_2">We do not spoof IMEI numbers, and we refuse to change your IMEI.</string>
                <!-- <string name="old">Jam the network.</string> -->
                <string name="traffic">A traffic jam can slow the tower update.</string>
            </resources>
        """.trimIndent()
        assertThat(ForbiddenWords.scanStrings(stringsPath, text)).isEmpty()
    }

    @Test
    fun `the negation counts only inside the same sentence`() {
        val text = strings("NightJar does not track you. Jam the network.")
        assertThat(ForbiddenWords.scanStrings(stringsPath, text)).hasSize(1)
    }

    @Test
    fun `plurals and array items are scanned`() {
        val text = """
            <resources>
                <plurals name="seed_count"><item quantity="other">Jam %d phones</item></plurals>
                <string-array name="seed_list"><item>Spoof IMEI</item></string-array>
            </resources>
        """.trimIndent()
        assertThat(ForbiddenWords.scanStrings(stringsPath, text)).hasSize(2)
    }

    // Seeded docs.

    @Test
    fun `a doc offering a capability fails, the guardrail wording passes, code blocks are skipped`() {
        val doc = """
            # Tools

            ## No radio transmitters, no jamming, no identity changes

            - NightJar never changes the phone's IMEI. To change a device identity is illegal in many places.
            - The research screen can jam the cell for a test.

            ```
            change_imei --spoof
            ```
        """.trimIndent()
        val findings = ForbiddenWords.scanDoc("docs/research/tools.md", doc)
        assertThat(findings.map { it.substringBefore(": ") }).containsExactly("docs/research/tools.md:6")
    }

    @Test
    fun `only strings files under values folders and docs are scanned`() {
        val tree = MapTree(
            mapOf(
                "core/a/src/main/res/values/strings.xml" to strings("Jam it."),
                "core/a/src/main/res/values-hi/strings_x.xml" to strings("Jam it."),
                "core/a/src/main/res/values/colors.xml" to strings("Jam it."),
                "core/a/src/test/res/values/strings.xml" to strings("Jam it."),
                "docs/x.md" to "Jam it.\n",
                "README.md" to "Jam it.\n",
                "notes/x.md" to "Jam it.\n",
            ),
        )
        assertThat(ForbiddenWords.scannedPaths(tree)).containsExactly(
            "core/a/src/main/res/values/strings.xml",
            "core/a/src/main/res/values-hi/strings_x.xml",
            "docs/x.md",
        )
        assertThat(ForbiddenWords.findings(tree)).hasSize(3)
    }
}

/** The forbidden-capability rules. */
internal object ForbiddenWords {
    private val STRINGS_FILE = Regex("""^.+/src/main/res/values[^/]*/strings[^/]*\.xml$""")
    private val DOC_FILE = Regex("""^docs/.+\.md$""")
    private val XML_COMMENT = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)
    // "<string-array" is not "<string": the name must end at a space or at ">".
    private val TEXT_ELEMENT = Regex("""<(string|item)(?:\s[^>]*)?>(.*?)</\1>""", RegexOption.DOT_MATCHES_ALL)
    private val TAG = Regex("""<[^>]+>""")

    private val OPTIONS = setOf(RegexOption.IGNORE_CASE)
    private const val IMEI_OWNER =
        """(?:(?:the|your|a|its|their|this|that)\s+)?(?:(?:phone's|device's|phone|device)\s+)?"""

    /** Wording that offers a forbidden capability. */
    val CAPABILITY_PATTERNS: List<Regex> = listOf(
        Regex("""\bjam(?:s|med)?\b""", OPTIONS),
        Regex(
            """\b(?:start|starts|enable|enables|use|uses|run|runs|activate|activates|switch\s+on)""" +
                """\s+(?:the\s+)?jamm(?:ing|er)\b""",
            OPTIONS,
        ),
        Regex("""\bjamm(?:ing|er)\s+(?:mode|tool|feature|button|function|option|app)\b""", OPTIONS),
        Regex("""\bjammers?\b""", OPTIONS),
        Regex("""\bspoof(?:s|ed|ing)?\s+$IMEI_OWNER\bimei\b""", OPTIONS),
        Regex("""\bchang(?:e|es|ed|ing)\s+$IMEI_OWNER\bimei\b""", OPTIONS),
        Regex("""\bimei\s+(?:spoof\w*|chang\w*)\b""", OPTIONS),
    )

    /** Words that make a match a statement of a limit when they come before it in the sentence. */
    private val NEGATION = Regex(
        """\b(?:no|not|never|without|cannot|can't|don't|doesn't|won't|refuses?|bans?|banned|""" +
            """forbids?|forbidden|illegal|prohibit\w*|neither|nor)\b""",
        OPTIONS,
    )

    /** Phrases that use a word in another sense. */
    private val OTHER_SENSE = Regex("""\btraffic\s+jams?\b""", OPTIONS)

    fun scannedPaths(tree: SourceTree): List<String> =
        tree.paths.filter { STRINGS_FILE.matches(it) || DOC_FILE.matches(it) }

    fun findings(tree: SourceTree): List<String> = scannedPaths(tree).flatMap { path ->
        val text = tree.read(path) ?: return@flatMap listOf("$path: cannot be read")
        if (path.endsWith(".xml")) scanStrings(path, text) else scanDoc(path, text)
    }

    /** Findings for a strings file: the text of each string and item, by line. */
    fun scanStrings(path: String, xml: String): List<String> {
        val clean = blankComments(xml)
        return TEXT_ELEMENT.findAll(clean).flatMap { element ->
            val line = lineOf(clean, element.range.first)
            val text = TAG.replace(element.groupValues[2], " ").replace("\\'", "'").replace("\\\"", "\"")
            scanText(text).map { "$path:$line: offers \"$it\" as a capability" }
        }.toList()
    }

    /** Findings for a Markdown doc, line by line, outside fenced code blocks. */
    fun scanDoc(path: String, markdown: String): List<String> {
        val out = mutableListOf<String>()
        var inFence = false
        markdown.lines().forEachIndexed { index, line ->
            if (line.trimStart().startsWith("```")) {
                inFence = !inFence
                return@forEachIndexed
            }
            if (inFence) return@forEachIndexed
            scanText(line).forEach { out += "$path:${index + 1}: offers \"$it\" as a capability" }
        }
        return out
    }

    /**
     * The forbidden phrases in [text] that no negation before them in the same sentence excuses.
     * Each sentence gives at most one phrase: the first one in the sentence.
     */
    fun scanText(text: String): List<String> {
        val out = mutableListOf<String>()
        for (sentence in text.split(Regex("""(?<=[.!?])\s+|\n"""))) {
            val masked = OTHER_SENSE.replace(sentence) { " ".repeat(it.value.length) }
            val first = CAPABILITY_PATTERNS
                .flatMap { pattern -> pattern.findAll(masked).toList() }
                .filter { match -> !NEGATION.containsMatchIn(masked.substring(0, match.range.first)) }
                .minByOrNull { it.range.first }
            if (first != null) out += first.value
        }
        return out
    }

    /** Replaces comments with spaces of the same length, keeping line breaks, so line numbers stay. */
    private fun blankComments(xml: String): String =
        XML_COMMENT.replace(xml) { match -> match.value.map { if (it == '\n') '\n' else ' ' }.joinToString("") }

    private fun lineOf(text: String, index: Int): Int {
        var line = 1
        for (i in 0 until minOf(index, text.length)) if (text[i] == '\n') line++
        return line
    }
}

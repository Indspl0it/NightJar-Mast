package dev.nightjar.mast.quality.static.content

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.quality.static.structure.FileTree
import dev.nightjar.mast.quality.static.structure.MapTree
import dev.nightjar.mast.quality.static.structure.Repository
import dev.nightjar.mast.quality.static.structure.SourceTree
import org.junit.Test
import java.io.File

/**
 * The plain-English rules of the voice guide, run on the public docs in flavoured mode: the
 * sentence rules fail, the word-choice rules warn.
 *
 * Failures: a sentence over the word cap (20 words for an instruction, 25 for a description), a
 * semicolon, a listed phrasal verb, the present perfect, a paragraph of more than 6 sentences.
 * Warnings: passive voice, noun clusters of more than 3 words and marketing adjectives (all three
 * are heuristics), and a second name for a glossary concept.
 *
 * Not scanned: fenced code blocks, inline code, tables (identifier tables), block quotes (quoted
 * firmware text), HTML comments, quoted text in double quotes, link targets, and list items that
 * start with "Before:" (examples that break a rule on purpose).
 */
class PlainEnglishDocsTest {

    // The real docs.

    @Test
    fun `the current public docs are scanned and reported`() {
        val root = Repository.root()
        val docs = PlainEnglishDocs.publicDocs(FileTree(root), root)
        assertWithMessage("No public doc found, so the check would report nothing").that(docs).isNotEmpty()
        val report = docs.flatMap { (path, text) -> PlainEnglishDocs.check(path, text) }
        val failures = report.filter { it.severity == Severity.FAIL }
        val warnings = report.filter { it.severity == Severity.WARN }
        // The report goes to the test output. The docs written before the plain-English rule are
        // rewritten by their own task. That task makes this test strict (STRICT_ON_REAL_DOCS).
        println("Plain-English docs report: ${docs.size} docs, ${failures.size} failures, ${warnings.size} warnings")
        report.forEach { println(it) }
        if (PlainEnglishDocs.STRICT_ON_REAL_DOCS) {
            assertWithMessage("Plain-English failures in the public docs:\n" + failures.joinToString("\n"))
                .that(failures).isEmpty()
        }
    }

    // Seeded docs.

    private fun failures(text: String) =
        PlainEnglishDocs.check("docs/seed.md", text).filter { it.severity == Severity.FAIL }

    private fun warnings(text: String) =
        PlainEnglishDocs.check("docs/seed.md", text).filter { it.severity == Severity.WARN }

    @Test
    fun `a seeded bad doc fails on every sentence rule`() {
        val bad = """
            # Seed

            NightJar watches the modem log; it keeps the result.

            The bridge reads the modem log and the app shows the result on the status screen
            with a calm chart and short text for you to read.

            Open Settings and set the 2G switch to Off and then check the switch and wait for the next check again.

            If the setting comes back, turn off the switch.

            The phone has moved to an older network.

            One. Two. Three. Four. Five. Six. Seven.
        """.trimIndent()
        val rules = failures(bad).map { it.rule }
        assertThat(rules).containsAtLeast(
            Rule.SEMICOLON,
            Rule.LONG_SENTENCE,
            Rule.LONG_INSTRUCTION,
            Rule.PHRASAL_VERB,
            Rule.PRESENT_PERFECT,
            Rule.LONG_PARAGRAPH,
        )
        assertThat(failures(bad).first { it.rule == Rule.SEMICOLON }.line).isEqualTo(3)
    }

    @Test
    fun `a clean doc passes`() {
        val good = """
            # Seed

            NightJar watches the modem log. It keeps the result.

            - Open Settings.
            - Set 2G to Off.
            - Contact your carrier if the setting comes back.

            The modem may have restarted. This can happen near a new tower.
        """.trimIndent()
        assertThat(failures(good)).isEmpty()
    }

    @Test
    fun `sentences wrap over lines and a list item is its own block`() {
        val wrapped = "This sentence has\nmany words that wrap over two lines of\nthe file; it has a semicolon.\n"
        assertThat(failures(wrapped).single().line).isEqualTo(1)
        val list = "- First item.\n  It continues here.\n- Second item.\n"
        assertThat(PlainEnglishDocs.blocks(list).map { it.text })
            .containsExactly("First item. It continues here.", "Second item.").inOrder()
    }

    @Test
    fun `code, tables, quotes, comments, Before examples and quoted text are skipped`() {
        val skipped = """
            ```
            a; b; c; d
            ```

            | Value | Meaning; with a semicolon |
            |---|---|
            | x | y; z |

            > Firmware text; it is quoted as is.

            <!-- a; b -->

            - Before: "The modem restarted; this can happen."
              It continues; this line is part of the example.
            - After: "The modem restarted. This can happen."

            Write `a;b` in the field. The guide says "turn off; turn on" here.
        """.trimIndent()
        assertThat(failures(skipped)).isEmpty()
    }

    @Test
    fun `an instruction has a cap of 20 words, a description 25`() {
        val instruction = "Open " + List(20) { "word" }.joinToString(" ") + "."
        val description = "The " + List(23) { "word" }.joinToString(" ") + "."
        val longDescription = "The " + List(25) { "word" }.joinToString(" ") + "."
        assertThat(failures(instruction).single().rule).isEqualTo(Rule.LONG_INSTRUCTION)
        assertThat(failures(description)).isEmpty()
        assertThat(failures(longDescription).single().rule).isEqualTo(Rule.LONG_SENTENCE)
    }

    @Test
    fun `abbreviations and decimals do not end a sentence`() {
        val text = "Use a short form, e.g. the network type. The value is 3.5 dB. Stop."
        assertThat(PlainEnglishDocs.sentences(text)).hasSize(3)
    }

    @Test
    fun `present perfect after a modal is allowed`() {
        assertThat(failures("The modem may have restarted.")).isEmpty()
        assertThat(failures("The modem has restarted.").single().rule).isEqualTo(Rule.PRESENT_PERFECT)
        assertThat(failures("The tests have been green.").single().rule).isEqualTo(Rule.PRESENT_PERFECT)
    }

    @Test
    fun `word-choice rules warn and do not fail`() {
        val text = "Your calls were sent somewhere else by the network. NightJar gives robust protection. " +
            "Set the radio mode to Off. Open the tower history download page list."
        assertThat(failures(text)).isEmpty()
        assertThat(warnings(text).map { it.rule })
            .containsAtLeast(Rule.PASSIVE, Rule.MARKETING, Rule.GLOSSARY, Rule.NOUN_CLUSTER)
    }

    @Test
    fun `the public doc set follows the plain-English scope`() {
        val tree = MapTree(
            mapOf(
                "docs/a.md" to "A.", "docs/sub/b.md" to "B.", "README.md" to "R.", "CHANGELOG.md" to "C.",
                "CONTRIBUTING.md" to "C.", "SECURITY.md" to "S.", "notes/x.md" to "N.", "docs/c.txt" to "T.",
                "core/README.md" to "M.",
            ),
        )
        val missingRoot = File(System.getProperty("java.io.tmpdir"), "nj-no-such-root-${System.nanoTime()}")
        assertThat(PlainEnglishDocs.publicDocs(tree, missingRoot).map { it.first }).containsExactly(
            "CHANGELOG.md", "CONTRIBUTING.md", "README.md", "SECURITY.md", "docs/a.md", "docs/sub/b.md",
        )
    }
}

internal enum class Severity { FAIL, WARN }

internal enum class Rule(val text: String, val severity: Severity) {
    LONG_SENTENCE("sentence over 25 words", Severity.FAIL),
    LONG_INSTRUCTION("instruction over 20 words", Severity.FAIL),
    SEMICOLON("semicolon", Severity.FAIL),
    PHRASAL_VERB("phrasal verb", Severity.FAIL),
    PRESENT_PERFECT("present perfect", Severity.FAIL),
    LONG_PARAGRAPH("paragraph over 6 sentences", Severity.FAIL),
    PASSIVE("passive voice (check the actor)", Severity.WARN),
    NOUN_CLUSTER("possible noun cluster over 3 words", Severity.WARN),
    MARKETING("marketing adjective", Severity.WARN),
    GLOSSARY("second name for a glossary concept", Severity.WARN),
}

internal data class DocFinding(val path: String, val line: Int, val rule: Rule, val detail: String) {
    val severity: Severity get() = rule.severity

    override fun toString(): String = "${rule.severity} $path:$line: ${rule.text}: $detail"
}

/** One block of prose: a paragraph, a list item or a heading, with its first line. */
internal data class Block(val line: Int, val text: String, val isParagraph: Boolean)

internal object PlainEnglishDocs {
    /** Set to true by the task that rewrites the docs written before the plain-English rule. */
    val STRICT_ON_REAL_DOCS: Boolean = false

    const val INSTRUCTION_CAP: Int = 20
    const val DESCRIPTION_CAP: Int = 25
    const val PARAGRAPH_CAP: Int = 6
    const val MAX_DOC_CHARS: Int = 2 * 1024 * 1024
    private const val PULL_REQUEST_TEMPLATE = ".github/PULL_REQUEST_TEMPLATE.md"
    private val ROOT_DOCS = setOf("README.md", "CHANGELOG.md", "CONTRIBUTING.md", "SECURITY.md")

    private val OPTIONS = setOf(RegexOption.IGNORE_CASE)

    /** Verbs that start an instruction sentence. */
    private val IMPERATIVES = setOf(
        "add", "always", "ask", "build", "check", "choose", "close", "contact", "copy", "create", "delete", "do",
        "don't", "edit", "enter", "find", "give", "install", "keep", "let", "make", "move", "never", "open",
        "pick", "press", "push", "put", "read", "record", "remove", "run", "select", "send", "set", "start",
        "stop", "tap", "test", "type", "update", "use", "wait", "write",
    )

    /** The listed phrasal verbs (verb forms plus particle). */
    val PHRASAL_VERBS: Regex = Regex(
        "\\b(?:" + listOf(
            "turn(?:s|ed|ing)? (?:on|off|up|down)", "switch(?:es|ed|ing)? (?:on|off)", "find(?:s|ing)? out",
            "found out", "set(?:s|ting)? up", "look(?:s|ed|ing)? (?:up|into)", "carr(?:y|ies|ied|ying) out",
            "point(?:s|ed|ing)? out", "reach(?:es|ed|ing)? out", "figur(?:e|es|ed|ing) out",
            "fill(?:s|ed|ing)? (?:in|out)", "giv(?:e|es|ing) up",
            "gave up", "log(?:s|ged|ging)? (?:in|out)", "sign(?:s|ed|ing)? up", "back(?:s|ed|ing)? up",
            "pick(?:s|ed|ing)? up", "shut(?:s|ting)? down", "check(?:s|ed|ing)? out", "hand(?:s|ed|ing)? over",
            "sort(?:s|ed|ing)? out", "wip(?:e|es|ed|ing) out", "end(?:s|ed|ing)? up", "break(?:s|ing)? down",
            "broke down", "spin(?:s|ning)? up", "spun up", "kick(?:s|ed|ing)? off", "div(?:e|es|ed|ing) into",
            "circl(?:e|es|ed|ing) back", "touch(?:es|ed|ing)? base", "throw(?:s|ing)? away", "threw away",
            "writ(?:e|es|ing) down", "wrote down", "cut(?:s|ting)? off", "mak(?:e|es|ing) up", "made up",
            "set(?:s)? off", "put(?:s|ting)? off", "run(?:s|ning)? into", "ran into", "hold(?:s|ing)? on",
        ).joinToString("|") + ")\\b",
        OPTIONS,
    )

    private val PAST_PARTICIPLE = "(?:\\w+ed|" + listOf(
        "been", "known", "seen", "done", "gone", "made", "taken", "given", "shown", "written", "begun", "found",
        "got", "gotten", "become", "left", "kept", "held", "built", "sent", "put", "read", "met", "said", "told",
        "thought", "brought", "bought", "come", "run", "set", "lost", "won", "chosen", "grown",
    ).joinToString("|") + ")"
    private val PRESENT_PERFECT =
        Regex("""\b(has|have|hasn't|haven't)\s+(?:not\s+|\w+ly\s+)?$PAST_PARTICIPLE\b""", OPTIONS)
    private val MODAL_BEFORE =
        Regex("""\b(may|might|must|could|should|would|will|can|shall)\s+(?:not\s+)?$""", OPTIONS)
    private val PASSIVE = Regex(
        """\b(is|are|was|were|be|been|being)\s+(?:\w+ly\s+)?""" +
            """(\w+ed|sent|made|done|shown|given|taken|kept|held|built|known|seen|written|found)\b""",
        OPTIONS,
    )
    private val MARKETING = Regex(
        """\b(seamless(?:ly)?|robust(?:ly)?|cutting-edge|effortless(?:ly)?|blazing[- ]fast|world-class|""" +
            """state-of-the-art|powerful|revolutionary|best-in-class|ultimate)\b""",
        OPTIONS,
    )

    /** Second names for glossary concepts: the name to use, then the names to avoid. */
    val GLOSSARY_ALTERNATIVES: Map<String, List<String>> = mapOf(
        "network type" to listOf("radio mode", "connection class", "network mode", "radio type"),
    )

    /** Small words that end a noun cluster. A cluster is 4 or more words in a row with none of them. */
    private val CLUSTER_BREAKERS = setOf(
        "a", "an", "the", "and", "or", "but", "nor", "of", "to", "in", "on", "at", "by", "for", "from", "with",
        "without", "into", "onto", "over", "under", "after", "before", "about", "as", "if", "then", "than",
        "when", "while", "that", "this", "these", "those", "it", "its", "you", "your", "we", "our", "they",
        "their", "he", "she", "is", "are", "was", "were", "be", "been", "has", "have", "had", "do", "does",
        "did", "can", "cannot", "may", "might", "must", "will", "would", "should", "could", "not", "no", "never",
        "each", "every", "all", "some", "any", "which", "who", "what", "where", "how", "only", "also", "so",
        "per", "via", "up", "down", "out", "more", "less", "most", "one", "two", "three", "set", "use", "open",
        "shows", "show", "uses", "reads", "read", "runs", "run", "sends", "send", "gets", "get", "keeps", "keep",
    )

    private val ABBREVIATIONS = Regex("""\b(e\.g|i\.e|etc|vs|approx)\.""", OPTIONS)

    /** The public docs: every Markdown file under docs, the standard root files and the pull request template. */
    fun publicDocs(tree: SourceTree, root: File): List<Pair<String, String>> {
        val out = tree.paths
            .filter { (it.startsWith("docs/") && it.endsWith(".md")) || it in ROOT_DOCS }
            .mapNotNull { path -> tree.read(path)?.let { path to it } }
            .toMutableList()
        // The tree walk skips hidden folders, so the template under .github is read directly.
        val template = File(root, PULL_REQUEST_TEMPLATE)
        if (template.isFile && template.length() <= MAX_DOC_CHARS) out += PULL_REQUEST_TEMPLATE to template.readText()
        return out.sortedBy { it.first }
    }

    fun check(path: String, markdown: String): List<DocFinding> {
        if (markdown.length > MAX_DOC_CHARS) {
            return listOf(DocFinding(path, 0, Rule.LONG_PARAGRAPH, "the doc is too large to check"))
        }
        val out = mutableListOf<DocFinding>()
        for (block in blocks(markdown)) {
            val sentences = sentences(block.text)
            if (block.isParagraph && sentences.size > PARAGRAPH_CAP) {
                out += DocFinding(path, block.line, Rule.LONG_PARAGRAPH, "${sentences.size} sentences")
            }
            for (sentence in sentences) out += checkSentence(path, block.line, sentence)
        }
        return out
    }

    private fun checkSentence(path: String, line: Int, sentence: String): List<DocFinding> {
        val out = mutableListOf<DocFinding>()
        val words = sentence.split(Regex("""\s+""")).filter { word -> word.any { it.isLetterOrDigit() } }
        val first = words.firstOrNull()?.lowercase()?.trim { !it.isLetter() && it != '\'' }
        val isInstruction = first in IMPERATIVES
        val cap = if (isInstruction) INSTRUCTION_CAP else DESCRIPTION_CAP
        val preview = sentence.take(60) + if (sentence.length > 60) "..." else ""
        if (words.size > cap) {
            val rule = if (isInstruction) Rule.LONG_INSTRUCTION else Rule.LONG_SENTENCE
            out += DocFinding(path, line, rule, "${words.size} words: \"$preview\"")
        }
        if (';' in sentence) out += DocFinding(path, line, Rule.SEMICOLON, "\"$preview\"")
        PHRASAL_VERBS.find(sentence)?.let { out += DocFinding(path, line, Rule.PHRASAL_VERB, "\"${it.value}\"") }
        PRESENT_PERFECT.findAll(sentence)
            .firstOrNull { !MODAL_BEFORE.containsMatchIn(sentence.substring(0, it.range.first)) }
            ?.let { out += DocFinding(path, line, Rule.PRESENT_PERFECT, "\"${it.value}\"") }
        PASSIVE.find(sentence)?.let { out += DocFinding(path, line, Rule.PASSIVE, "\"${it.value}\"") }
        MARKETING.find(sentence)?.let { out += DocFinding(path, line, Rule.MARKETING, "\"${it.value}\"") }
        for ((preferred, others) in GLOSSARY_ALTERNATIVES) {
            others.firstOrNull { Regex("""\b${Regex.escape(it)}\b""", OPTIONS).containsMatchIn(sentence) }
                ?.let { out += DocFinding(path, line, Rule.GLOSSARY, "\"$it\": use \"$preferred\"") }
        }
        nounCluster(words)?.let { out += DocFinding(path, line, Rule.NOUN_CLUSTER, "\"$it\"") }
        return out
    }

    /**
     * The first run of 4 or more words that look like nouns (no small word, no -ly, -ed or -ing form),
     * or null. Punctuation before a word starts a new run. Punctuation after a word ends the run
     * after that word.
     */
    fun nounCluster(words: List<String>): String? {
        val run = mutableListOf<String>()
        for (raw in words) {
            val word = raw.lowercase()
            val clean = word.trim { !it.isLetterOrDigit() && it != '-' }
            val leadingMark = word.isNotEmpty() && !word.first().isLetterOrDigit()
            val nounLike = clean.isNotEmpty() && clean.all { it.isLetter() || it == '-' } &&
                clean !in CLUSTER_BREAKERS && !clean.endsWith("ly") && !clean.endsWith("ed") && !clean.endsWith("ing")
            if (nounLike && !leadingMark) {
                run += clean
                if (run.size >= 4) return run.joinToString(" ")
            } else {
                run.clear()
            }
            if (clean != word) run.clear()
        }
        return null
    }

    /** Splits [text] into sentences. Abbreviations and decimals do not end a sentence. */
    fun sentences(text: String): List<String> {
        val masked = ABBREVIATIONS.replace(text) { it.value.replace('.', '\u0000') }
        return masked.split(Regex("""(?<=[.!?])\s+"""))
            .map { it.replace('\u0000', '.').trim() }
            .filter { sentence -> sentence.any { it.isLetterOrDigit() } }
    }

    /** The prose blocks of [markdown], with skipped parts removed. */
    fun blocks(markdown: String): List<Block> {
        val out = mutableListOf<Block>()
        var current: StringBuilder? = null
        var currentLine = 0
        var currentIsParagraph = false
        var fence: String? = null
        var inComment = false
        // True after a "Before:" list item, until its indented continuation lines end.
        var inBeforeItem = false

        fun flush() {
            current?.let { text ->
                val clean = cleanInline(text.toString()).trim()
                if (clean.any { it.isLetterOrDigit() }) out += Block(currentLine, clean, currentIsParagraph)
            }
            current = null
        }

        fun start(line: Int, text: String, paragraph: Boolean) {
            flush()
            current = StringBuilder(text)
            currentLine = line
            currentIsParagraph = paragraph
        }

        markdown.lines().forEachIndexed { index, raw ->
            val lineNumber = index + 1
            val trimmed = raw.trim()
            if (fence != null) {
                if (trimmed.startsWith(fence!!)) fence = null
                return@forEachIndexed
            }
            if (inComment) {
                if ("-->" in trimmed) inComment = false
                return@forEachIndexed
            }
            if (inBeforeItem) {
                if (raw.startsWith(" ") && trimmed.isNotEmpty() && !LIST_ITEM.containsMatchIn(trimmed)) {
                    return@forEachIndexed
                }
                inBeforeItem = false
            }
            when {
                trimmed.startsWith("```") || trimmed.startsWith("~~~") -> {
                    flush()
                    fence = trimmed.take(3)
                }
                trimmed.startsWith("<!--") -> {
                    flush()
                    if ("-->" !in trimmed) inComment = true
                }
                trimmed.isEmpty() || trimmed.startsWith("|") || trimmed.startsWith(">") -> flush()
                trimmed.startsWith("#") -> {
                    start(lineNumber, trimmed.trimStart('#').trim(), paragraph = false)
                    flush()
                }
                LIST_ITEM.containsMatchIn(trimmed) -> {
                    val body = LIST_ITEM.replace(trimmed, "")
                    if (body.startsWith("Before:")) {
                        flush()
                        inBeforeItem = true
                    } else {
                        start(lineNumber, body, paragraph = false)
                    }
                }
                current != null && (currentIsParagraph || raw.startsWith(" ")) ->
                    current?.append(' ')?.append(trimmed)
                else -> start(lineNumber, trimmed, paragraph = true)
            }
        }
        flush()
        return out
    }

    private val LIST_ITEM = Regex("""^(?:[-*+]|\d+[.)])\s+""")
    private val INLINE_CODE = Regex("""`[^`]*`""")
    private val LINK = Regex("""\[([^\]]*)]\([^)]*\)""")
    private val URL = Regex("""https?://\S+""")
    private val QUOTED = Regex(""""[^"]*"|“[^”]*”""")
    private val EMPHASIS = Regex("""[*_]{1,3}""")

    /** Removes inline code, link targets, URLs, quoted text and emphasis marks. Code and quotes become one word. */
    private fun cleanInline(text: String): String {
        var out = INLINE_CODE.replace(text, " code ")
        out = LINK.replace(out) { it.groupValues[1] }
        out = URL.replace(out, " link ")
        out = QUOTED.replace(out, " quote ")
        out = EMPHASIS.replace(out, "")
        return out.replace(Regex("""\s+"""), " ")
    }
}

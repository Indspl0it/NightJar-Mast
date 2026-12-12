package dev.nightjar.mast.app.content

import dev.nightjar.mast.app.content.VoiceLintTest.Entry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Checks every English string resource against the plain-English rules in strict mode (see
 * docs/content/voice.md). Each of these fails:
 * - a sentence over the word cap: 20 words for an instruction, 25 for a description;
 * - a semicolon;
 * - a phrasal verb from [PHRASAL_VERBS];
 * - a noun cluster of more than 3 words;
 * - the present perfect (a negated form such as "has not checked" states what is true now, so it passes);
 * - a second name for a glossary concept ([CONCEPTS]).
 *
 * Passive voice is only a warning, because the check has false positives. The test prints the
 * warnings and does not fail on them.
 *
 * The noun cluster check runs on labels (text without end punctuation, at most 8 words). In a
 * sentence the check cannot tell a noun from a verb without a dictionary, so review covers it.
 */
class PlainEnglishStringsTest {

    @Test
    fun theCurrentStringsPass() {
        val entries = VoiceLintTest.englishStrings(VoiceLintTest.repoRoot())
        assertTrue(entries.size > MIN_EXPECTED_STRINGS, "The scan found only ${entries.size} strings. Check the resource folders.")
        val findings = entries.flatMap { entry -> check(entry).map { entry to it } }
        val warnings = entries.flatMap { entry -> warnings(entry).map { entry to it } }
        warnings.forEach { (entry, warning) -> println("warning: $warning: ${entry.file} ${entry.name}: \"${entry.text}\"") }
        if (findings.isNotEmpty()) {
            fail(
                "Plain-English rules broken in ${findings.size} places:\n" +
                    findings.joinToString("\n") { (entry, rule) -> "$rule: ${entry.file} ${entry.name}: \"${entry.text}\"" },
            )
        }
    }

    @Test
    fun eachSeededBadStringFailsItsRule() {
        val seeds = listOf(
            "long instruction" to "Open Settings and set 2G to Off and then check that the switch stays Off after you restart the phone today.",
            "long description" to "NightJar saw that your phone left a strong network and joined an older network that protects calls less well than the network before it did today.",
            "semicolon" to "The modem restarted; this can happen near a new tower.",
            "phrasal verb" to "Reach out to your carrier if the setting comes back.",
            "phrasal verb" to "Turn off 2G.",
            "phrasal verb" to "Did you set up forwarding?",
            "noun cluster" to "Modem log mask file",
            "noun cluster" to "Network location requests log",
            "present perfect" to "Your phone has moved to a weaker network.",
            "present perfect" to "The towers have changed.",
            "glossary" to "Set the radio mode to Off.",
            "glossary" to "Pick a connection class.",
            "glossary" to "A fake base station is near.",
            "glossary" to "A fake cell is near.",
            "glossary" to "The phone left a cell tower.",
            "glossary" to "Ask the phone maker for an update.",
        )
        for ((rule, text) in seeds) {
            val found = check(Entry("seed.xml", "seed", text))
            assertTrue(found.any { it.startsWith(rule) }, "\"$text\" must fail the rule \"$rule\". Found: $found")
        }
    }

    @Test
    fun plainStringsPass() {
        val good = listOf(
            "Your phone moved to an older network. This network protects calls less well. You can set lockdown to On.",
            "Open Settings. Set 2G to Off. Check that the switch is Off.",
            "The setting that downloads tower history",
            "NightJar has not checked this phone yet.",
            "Contact your carrier if the setting comes back.",
            "Pick a network type.",
            "International Mobile Subscriber Identity",
            "Base Station Identity Code",
            "%1\$d events on SIM %2\$d",
            "Hide SIM ID from unknown towers",
            "Cell ID",
            "Physical cell ID out of range",
            "Needs plain modem logs of cell broadcasts",
            "Home or office small cell",
        )
        good.forEach { assertEquals(emptyList(), check(Entry("seed.xml", "seed", it)), it) }
    }

    @Test
    fun passiveVoiceIsOnlyAWarning() {
        val entry = Entry("seed.xml", "seed", "Your calls were sent somewhere else by the network.")

        assertEquals(emptyList(), check(entry))
        assertTrue(warnings(entry).isNotEmpty())
        assertEquals(emptyList(), warnings(Entry("seed.xml", "seed", "The network sent your calls somewhere else.")))
    }

    @Test
    fun theWordCapCountsWordsNotPlaceholders() {
        val twentyOne = "Tap " + List(20) { "word" }.joinToString(" ") + "."
        val twentyFive = "This " + List(24) { "word" }.joinToString(" ") + "."
        assertTrue(check(Entry("seed.xml", "seed", twentyOne)).any { it.startsWith("long instruction") })
        assertEquals(emptyList(), check(Entry("seed.xml", "seed", twentyFive)))
        assertTrue(check(Entry("seed.xml", "seed", "$twentyFive Then")).isEmpty(), "a new sentence starts a new count")
        val placeholders = "Tap " + List(19) { "%1${'$'}s" }.joinToString(" ") + "."
        assertEquals(emptyList(), check(Entry("seed.xml", "seed", placeholders)), "a placeholder counts as one word")
    }

    companion object {
        private const val MIN_EXPECTED_STRINGS = 500
        private const val INSTRUCTION_CAP = 20
        private const val DESCRIPTION_CAP = 25
        private const val CLUSTER_MAX = 3
        private const val LABEL_MAX_WORDS = 8

        /** Java format placeholders such as %1$s or %d. They count as one word. */
        private val PLACEHOLDER = Regex("%(\\d+\\$)?[-#+ 0,(]*\\d*(\\.\\d+)?[sSdfxXeEgGcCbBoaAhHn]")
        private val SENTENCE_END = Regex("(?<=[.!?])\\s+(?=[A-Z0-9\"(])")
        private val WORD = Regex("[A-Za-z0-9][A-Za-z0-9'\\-/.]*")

        /** The first words that make a sentence an instruction. */
        private val IMPERATIVES = setOf(
            "tap", "open", "set", "allow", "select", "check", "install", "restart", "grant", "use", "press",
            "choose", "pick", "add", "remove", "keep", "make", "move", "try", "wait", "read", "give", "contact",
            "update", "save", "delete", "export", "import", "share", "copy", "type", "enter", "clear", "stop",
            "start", "find", "ask", "leave", "close", "review", "change", "follow", "hide", "block", "turn",
            "go", "look", "do", "don't", "never", "always",
        )

        /** The listed phrasal verbs, with their verb forms. Each needs a plain verb instead. */
        val PHRASAL_VERBS: List<String> = listOf(
            "turn on", "turn off", "switch on", "switch off", "set up", "find out", "reach out", "carry out",
            "figure out", "point out", "pick up", "look up", "give up", "shut down", "fill in", "fill out",
            "sign in", "sign up", "sign out", "log in", "log out", "end up", "try out", "work out", "run out",
            "wipe out", "show up", "pop up", "put off", "turn up", "turn down", "check out",
        )

        private val PHRASAL_PATTERNS: List<Pair<String, Regex>> = PHRASAL_VERBS.map { phrase ->
            val (verb, particle) = phrase.split(' ')
            phrase to Regex("\\b${forms(verb)}\\s+$particle\\b", RegexOption.IGNORE_CASE)
        }

        /** The verb forms of [verb] as a regex group: base, -s, -ed, -ing and the irregular past. */
        private fun forms(verb: String): String {
            val irregular = mapOf(
                "set" to listOf("set", "sets", "setting"),
                "find" to listOf("find", "finds", "found", "finding"),
                "shut" to listOf("shut", "shuts", "shutting"),
                "give" to listOf("give", "gives", "gave", "given", "giving"),
                "run" to listOf("run", "runs", "ran", "running"),
                "put" to listOf("put", "puts", "putting"),
                "show" to listOf("show", "shows", "showed", "shown", "showing"),
                "pop" to listOf("pop", "pops", "popped", "popping"),
                "log" to listOf("log", "logs", "logged", "logging"),
                "end" to listOf("end", "ends", "ended", "ending"),
                "try" to listOf("try", "tries", "tried", "trying"),
                "carry" to listOf("carry", "carries", "carried", "carrying"),
                "pick" to listOf("pick", "picks", "picked", "picking"),
                "wipe" to listOf("wipe", "wipes", "wiped", "wiping"),
                "figure" to listOf("figure", "figures", "figured", "figuring"),
            )
            val list = irregular[verb] ?: listOf(verb, verb + "s", verb + "ed", verb + "ing")
            return list.joinToString("|", "(", ")")
        }

        /**
         * Standard technical names that keep the word "cell" in user text. The glossary check
         * ignores these. Every other use of "cell" must be "tower".
         */
        val FIXED_TECHNICAL_TERMS: List<String> = listOf(
            "physical cell id", "physical cell identity", "cell identity", "cell id", "cell broadcast",
            "small cell", "cell info",
        )

        private val FIXED_TERM_PATTERNS: List<Regex> =
            FIXED_TECHNICAL_TERMS.map { Regex("\\b${Regex.escape(it)}s?\\b", RegexOption.IGNORE_CASE) }

        /**
         * The glossary concepts: the term in docs/l10n and the other names that must not be used
         * for it. A match inside a proper name in title case (for example the long form of an
         * identifier) does not count. A match inside a fixed technical name
         * ([FIXED_TECHNICAL_TERMS]) does not count either.
         */
        val CONCEPTS: Map<String, List<String>> = mapOf(
            "network type" to listOf("radio mode", "connection class", "radio access technology", "network generation"),
            "tower" to listOf("base station", "cell", "cell tower", "cell site", "cell-site simulator"),
            "carrier" to listOf("operator", "mobile operator", "network operator"),
            "encryption" to listOf("ciphering"),
            "OEM" to listOf("phone maker", "handset maker"),
            "incident" to listOf("security event"),
            // 3GPP terms stay as the standard writes them: one short form for each.
            "CID" to listOf("cell number"),
            "SIB" to listOf("system information block"),
            "RAT" to listOf("radio access type"),
        )

        private val CONCEPT_PATTERNS: List<Triple<String, String, Regex>> = CONCEPTS.flatMap { (term, others) ->
            others.map { other ->
                val options = if (other.any { it.isLowerCase() }) setOf(RegexOption.IGNORE_CASE) else emptySet()
                Triple(term, other, Regex("\\b${Regex.escape(other)}s?\\b", options))
            }
        }

        /** Function words, verbs and adjectives that end a noun cluster. */
        private val NOT_NOUNS: Set<String> = """
            a an the and or but nor so if then than that this these those there here it its is are was were be been
            being am do does did has have had not no to of in on at by for from with without into over under about
            after before during until while as per via up down out off only also just still yet again more most less
            least very too all any each every some many few much other another such own same both either neither one
            two three what which who when where why how can could may might must shall should will would you your we
            our they their them he she his her i me my
            show shows see sees find finds block blocks stop stops use uses set sets read reads send sends ask asks
            get gets make makes keep keeps move moves turn turns open opens close closes start starts check checks tap
            taps hide hides allow allows let lets need needs run runs say says try tries wait waits change changes
            restore restores apply applies record records list lists look looks mean means help helps give gives take
            takes work works stay stays protect protects report reports join joins leave leaves come comes go goes
            know knows watch watches cause causes drop drops add adds remove removes update updates download downloads
            compare compares collect collects skip skips appear appears ignore ignores disable disables enable enables
            require requires replay replays store stores handle handles match matches identify identifies answer
            answers put puts lost saw got sent left came went found
            new old unusual hidden fake real weak strong short long known unknown earlier previous last next first
            high low local mobile normal good bad closed safe likely possible usual different full partial quiet loud
            precise legacy older newer encrypted unencrypted secure insecure private public active inactive available
            unavailable emergency
        """.trim().split(Regex("\\s+")).toSet()

        private val PERFECT_PARTICIPLES = setOf(
            "been", "done", "gone", "seen", "made", "taken", "given", "found", "left", "kept", "lost", "sent",
            "shown", "known", "run", "begun", "broken", "chosen", "come", "got", "gotten", "held", "heard", "led",
            "met", "paid", "put", "read", "said", "sold", "set", "shut", "spent", "stood", "told", "thought",
            "understood", "won", "written", "become", "grown", "drawn", "driven", "fallen", "felt", "flown", "hidden",
        )
        private val PRESENT_PERFECT = Regex(
            "\\b(has|have|'ve)\\s+(\\w+ly\\s+)?(\\w+ed|${PERFECT_PARTICIPLES.joinToString("|")})\\b",
            RegexOption.IGNORE_CASE,
        )
        private val PASSIVE = Regex(
            "\\b(is|are|was|were|be|been|being)\\s+(\\w+ly\\s+)?(\\w+ed|${PERFECT_PARTICIPLES.joinToString("|")})\\b(\\s+by\\b)?",
            RegexOption.IGNORE_CASE,
        )

        /** The text with placeholders replaced by one neutral word. */
        private fun plain(text: String): String = PLACEHOLDER.replace(text, "X")

        private fun sentences(text: String): List<String> = plain(text).split(SENTENCE_END).map { it.trim() }.filter { it.isNotEmpty() }

        private fun words(sentence: String): List<String> = WORD.findAll(sentence).map { it.value.trimEnd('.') }.filter { it.isNotEmpty() }.toList()

        /** The broken rules of [entry], each starting with the rule name. */
        fun check(entry: Entry): List<String> {
            val text = entry.text
            val found = ArrayList<String>()
            for (sentence in sentences(text)) {
                val words = words(sentence)
                val instruction = words.firstOrNull()?.lowercase() in IMPERATIVES
                val cap = if (instruction) INSTRUCTION_CAP else DESCRIPTION_CAP
                if (words.size > cap) {
                    found += "${if (instruction) "long instruction" else "long description"}: ${words.size} words, cap $cap"
                }
            }
            if (';' in text) found += "semicolon"
            for ((phrase, pattern) in PHRASAL_PATTERNS) {
                if (pattern.containsMatchIn(text)) found += "phrasal verb: $phrase"
            }
            clusterIn(text)?.let { found += "noun cluster: $it" }
            for (match in PRESENT_PERFECT.findAll(text)) {
                found += "present perfect: ${match.value}"
            }
            val properNames = properNameSpans(text)
            // The fixed technical names are blanked with the same length, so the spans stay valid.
            val glossaryText = FIXED_TERM_PATTERNS.fold(text) { rest, fixed ->
                fixed.replace(rest) { match -> "_".repeat(match.value.length) }
            }
            for ((term, other, pattern) in CONCEPT_PATTERNS) {
                val inText = pattern.findAll(glossaryText).any { m -> properNames.none { m.range.first >= it.first && m.range.last <= it.last } }
                if (inText) found += "glossary: \"$other\" is a second name for \"$term\""
            }
            return found
        }

        /** Passive voice: a warning only. */
        fun warnings(entry: Entry): List<String> = PASSIVE.findAll(entry.text).map { "passive voice: ${it.value}" }.toList()

        /** A noun cluster of more than [CLUSTER_MAX] words in a label, or null. */
        private fun clusterIn(text: String): String? {
            val label = plain(text).trim()
            if (label.isEmpty() || label.last() in ".?!:" || label.split(Regex("\\s+")).size > LABEL_MAX_WORDS) return null
            val run = ArrayList<String>()
            val tokens = Regex("[A-Za-z0-9][A-Za-z0-9'\\-/]*|[^\\sA-Za-z0-9]").findAll(label).map { it.value }.toList() + ","
            for (token in tokens) {
                val word = token.lowercase()
                val noun = word.first().isLetter() && word !in NOT_NOUNS && word != "x" &&
                    !word.endsWith("ed") && !word.endsWith("ing") && !word.endsWith("ly")
                if (noun) {
                    run += token
                    continue
                }
                if (run.size > CLUSTER_MAX && !run.all { it.first().isUpperCase() }) return run.joinToString(" ")
                run.clear()
            }
            return null
        }

        /** The spans of runs of 3 or more capitalised words, such as "Base Station Identity Code". */
        private fun properNameSpans(text: String): List<IntRange> =
            Regex("\\b[A-Z][A-Za-z0-9]*(\\s+[A-Z][A-Za-z0-9]*){2,}\\b").findAll(text).map { it.range }.toList()
    }
}

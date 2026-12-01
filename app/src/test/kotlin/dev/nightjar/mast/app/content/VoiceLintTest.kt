package dev.nightjar.mast.app.content

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Element

/**
 * Keeps the copy calm and free of scores: scans every English string resource of the repository
 * (each `src/main/res/values` folder) and fails on alarmist or score-based wording.
 *
 * The rules:
 * - no "you are being tracked" and no "handset manipulated", in any case;
 * - no "RUN" in capitals;
 * - no exclamation mark in alert strings;
 * - no percent sign in verdict or reason strings (format placeholders are not percent signs);
 * - no "score", in any case;
 * - no version label such as "v2" or "v3".
 *
 * The About version line is the one exemption.
 */
class VoiceLintTest {

    @get:Rule
    val temp = TemporaryFolder()

    /** One string, plural item or array item of an English resource file. */
    data class Entry(val file: String, val name: String, val text: String)

    /** One broken rule. */
    data class Finding(val rule: String, val entry: Entry)

    @Test
    fun theCurrentStringsPass() {
        val entries = englishStrings(repoRoot())
        assertTrue(entries.size > MIN_EXPECTED_STRINGS, "The scan found only ${entries.size} strings. Check the resource folders.")
        val findings = entries.flatMap(::check)
        if (findings.isNotEmpty()) {
            fail(
                "Voice rules broken in ${findings.size} strings:\n" +
                    findings.joinToString("\n") { "${it.rule}: ${it.entry.file} ${it.entry.name}: \"${it.entry.text}\"" },
            )
        }
    }

    @Test
    fun eachSeededBadStringFails() {
        val bad = mapOf(
            "tracked" to Entry("seed.xml", "status_line", "You are being tracked."),
            "tracked_upper" to Entry("seed.xml", "status_line_upper", "YOU ARE BEING TRACKED"),
            "run" to Entry("seed.xml", "incident_action", "RUN to a safe place."),
            "handset" to Entry("seed.xml", "incident_title", "Handset manipulated by the network"),
            "alert_exclamation" to Entry("seed.xml", "alert_title_fake_tower", "Fake tower nearby!"),
            "verdict_percent" to Entry("seed.xml", "verdict_line", "92% sure this is an attack"),
            "reason_percent" to Entry("seed.xml", "reason_signal", "Signal fell by 40%%"),
            "score" to Entry("seed.xml", "detail_line", "Threat score 7 of 10"),
            "score_case" to Entry("seed.xml", "detail_score", "SCORE: high"),
            "version" to Entry("seed.xml", "analyzer_name", "Downgrade check v2"),
            "version_upper" to Entry("seed.xml", "analyzer_name_v3", "Paging check V3"),
        )
        for ((seed, entry) in bad) {
            assertTrue(check(entry).isNotEmpty(), "The seeded bad string \"$seed\" must fail: ${entry.text}")
        }
    }

    @Test
    fun calmStringsAndPlaceholdersPass() {
        val good = listOf(
            Entry("seed.xml", "verdict_line", "This looks like a fake tower. %1\$s"),
            Entry("seed.xml", "reason_count", "%1\$d events in %2\$s"),
            Entry("seed.xml", "status_line", "NightJar runs in the background."),
            Entry("seed.xml", "alert_title", "This looks like a fake tower nearby"),
            Entry("seed.xml", "battery_line", "Battery use is 3% today"),
            Entry("seed.xml", "detail_line", "Encrypted 4G and 5G only"),
            Entry("seed.xml", "network_line", "Running on LTE"),
        )
        good.forEach { assertEquals(emptyList(), check(it), it.text) }
    }

    @Test
    fun theAboutVersionLineIsTheOneExemption() {
        assertEquals(emptyList(), check(Entry("strings_settings.xml", ABOUT_VERSION, "Version v2.1")))
        assertTrue(check(Entry("strings_settings.xml", "settings_about_build", "Build v2")).isNotEmpty())
    }

    @Test
    fun theReaderFindsStringsPluralsAndArraysAndSkipsTranslations() {
        val root = temp.newFolder("repo")
        val values = File(root, "mod/src/main/res/values").apply { mkdirs() }
        File(values, "strings_seed.xml").writeText(
            """
            <resources>
                <string name="a">Plain <b>bold</b> text</string>
                <plurals name="b"><item quantity="one">%1${'$'}d item</item><item quantity="other">%1${'$'}d items</item></plurals>
                <string-array name="c"><item>First</item><item>Second</item></string-array>
            </resources>
            """.trimIndent(),
        )
        val hindi = File(root, "mod/src/main/res/values-hi").apply { mkdirs() }
        File(hindi, "strings_seed.xml").writeText("<resources><string name=\"a\">score</string></resources>")
        File(root, "mod/build/res/values").apply { mkdirs() }.resolve("x.xml")
            .writeText("<resources><string name=\"z\">score</string></resources>")

        val entries = englishStrings(root)

        assertEquals(listOf("Plain bold text", "%1\$d item", "%1\$d items", "First", "Second"), entries.map { it.text })
    }

    companion object {
        /** The About version line: the one string that may show a version. */
        const val ABOUT_VERSION: String = "settings_about_version"

        private const val MIN_EXPECTED_STRINGS = 500

        private val TRACKED = Regex("you are being tracked", RegexOption.IGNORE_CASE)
        private val RUN = Regex("\\bRUN\\b")
        private val HANDSET = Regex("handset manipulated", RegexOption.IGNORE_CASE)
        private val SCORE = Regex("score", RegexOption.IGNORE_CASE)
        private val VERSION = Regex("\\bv\\d+(\\.\\d+)*\\b", RegexOption.IGNORE_CASE)

        /** Java format placeholders such as %1$s, %d or %.1f. "%%" is a literal percent sign. */
        // The space flag is left out: with it, "92% sure" would read as the placeholder "% s".
        private val PLACEHOLDER = Regex("%(\\d+\\$)?[-#+0,(]*\\d*(\\.\\d+)?[sSdfxXeEgGcCbBoaAhHn]")

        /** The broken rules of [entry]. */
        fun check(entry: Entry): List<Finding> {
            if (entry.name == ABOUT_VERSION) return emptyList()
            val name = entry.name.lowercase()
            val text = entry.text
            val rules = buildList {
                if (TRACKED.containsMatchIn(text)) add("alarmist: you are being tracked")
                if (RUN.containsMatchIn(text)) add("alarmist: RUN")
                if (HANDSET.containsMatchIn(text)) add("alarmist: handset manipulated")
                if ("alert" in name && '!' in text) add("exclamation mark in an alert string")
                if (("verdict" in name || "reason" in name) && '%' in PLACEHOLDER.replace(text, "")) {
                    add("percent sign in a verdict or reason string")
                }
                if (SCORE.containsMatchIn(text)) add("score wording")
                if (VERSION.containsMatchIn(text)) add("version label")
            }
            return rules.map { Finding(it, entry) }
        }

        /** Every string of every English resource folder under [root], build output excluded. */
        fun englishStrings(root: File): List<Entry> = root.walkTopDown()
            .onEnter { dir -> dir.name !in SKIPPED_DIRS }
            .filter { it.isFile && it.extension == "xml" && it.parentFile?.name == "values" && it.parentFile?.parentFile?.name == "res" }
            .sortedBy { it.path }
            .flatMap { file -> read(root, file) }
            .toList()

        private val SKIPPED_DIRS = setOf("build", ".git", ".gradle", "node_modules", ".idea")

        private fun read(root: File, file: File): List<Entry> {
            val doc = try {
                DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = false
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                }.newDocumentBuilder().parse(file)
            } catch (e: Exception) {
                fail("${file.path} is not valid XML: ${e.message}")
            }
            val path = file.relativeTo(root).invariantSeparatorsPath
            val top = doc.documentElement ?: return emptyList()
            if (top.tagName != "resources") return emptyList()
            val result = ArrayList<Entry>()
            val children = top.childNodes
            for (i in 0 until children.length) {
                val el = children.item(i) as? Element ?: continue
                val name = el.getAttribute("name")
                when (el.tagName) {
                    "string" -> result += Entry(path, name, clean(el.textContent))
                    "plurals", "string-array" -> {
                        val items = el.getElementsByTagName("item")
                        for (j in 0 until items.length) result += Entry(path, name, clean(items.item(j).textContent))
                    }
                }
            }
            return result
        }

        /** The text as Android shows it: resource escapes resolved and spaces collapsed. */
        private fun clean(raw: String): String = raw
            .replace("\\'", "'")
            .replace("\\\"", "\"")
            .replace("\\n", " ")
            .replace("\\t", " ")
            .trim()
            .removeSurrounding("\"")
            .replace(Regex("\\s+"), " ")
            .trim()

        fun repoRoot(): File {
            var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
            while (dir != null && !File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
            return dir ?: fail("The repository root is not found")
        }
    }
}

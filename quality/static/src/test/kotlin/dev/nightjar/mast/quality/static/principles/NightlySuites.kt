package dev.nightjar.mast.quality.static.principles

import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The write-gate suite must have run green in the last nightly run.
 *
 * The nightly job points [RESULTS_ENV] at a folder of JUnit XML reports. For each suite, the
 * reports must hold at least one test of the suite that ran (not skipped), no failure or error,
 * and a suite time no older than [MAX_AGE]. A missing or unreadable time counts as too old.
 */
internal object NightlySuites {
    const val RESULTS_ENV: String = "NIGHTJAR_NIGHTLY_RESULTS"
    val MAX_AGE: Duration = Duration.ofHours(36)
    const val MAX_FILES: Int = 2_000
    const val MAX_FILE_BYTES: Long = 16L * 1024 * 1024

    data class Suite(val name: String, val classPrefix: String)

    val SUITES: List<Suite> = listOf(
        Suite("write gate", "dev.nightjar.mast.quality.tests.writegate."),
    )

    /** One test case from a report. [suiteTime] is the time of its test suite, or null. */
    data class Case(val className: String, val failed: Boolean, val skipped: Boolean, val suiteTime: Instant?)

    /** Reads the JUnit XML files in [dir]. A file that cannot be parsed is returned in the second list. */
    fun readReports(dir: File): Pair<List<Case>, List<String>> {
        val files = dir.walkTopDown().maxDepth(4).filter { it.isFile && it.extension == "xml" }.take(MAX_FILES).toList()
        val cases = mutableListOf<Case>()
        val unreadable = mutableListOf<String>()
        for (file in files) {
            if (file.length() > MAX_FILE_BYTES) {
                unreadable += file.name
                continue
            }
            val parsed = parse(file.readBytes())
            if (parsed == null) unreadable += file.name else cases += parsed
        }
        return cases to unreadable
    }

    /** The test cases of one JUnit XML report, or null when it is not valid XML. */
    fun parse(bytes: ByteArray): List<Case>? {
        val document = try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            factory.isExpandEntityReferences = false
            factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
        } catch (_: Exception) {
            return null
        }
        val out = mutableListOf<Case>()
        val suites = document.getElementsByTagName("testsuite")
        for (s in 0 until suites.length) {
            val suite = suites.item(s) as? Element ?: continue
            val time = parseTime(suite.getAttribute("timestamp"))
            val cases = suite.getElementsByTagName("testcase")
            for (c in 0 until cases.length) {
                val case = cases.item(c) as? Element ?: continue
                out += Case(
                    className = case.getAttribute("classname"),
                    failed = hasChild(case, "failure") || hasChild(case, "error"),
                    skipped = hasChild(case, "skipped"),
                    suiteTime = time,
                )
            }
        }
        return out
    }

    private fun hasChild(element: Element, tag: String): Boolean = element.getElementsByTagName(tag).length > 0

    /** JUnit timestamps have no zone (Gradle writes UTC). A zone, when present, is used. */
    fun parseTime(text: String?): Instant? {
        if (text.isNullOrBlank()) return null
        return try {
            OffsetDateTime.parse(text).toInstant()
        } catch (_: DateTimeParseException) {
            try {
                LocalDateTime.parse(text).toInstant(ZoneOffset.UTC)
            } catch (_: DateTimeParseException) {
                null
            }
        }
    }

    /** The problems of each suite. Empty when both suites ran green and recently. */
    fun problems(cases: List<Case>, now: Instant): List<String> {
        val out = mutableListOf<String>()
        for (suite in SUITES) {
            val mine = cases.filter { it.className.startsWith(suite.classPrefix) }
            if (mine.isEmpty()) {
                out += "${suite.name}: no test of the suite (${suite.classPrefix}*) in the nightly results"
                continue
            }
            val failed = mine.count { it.failed }
            if (failed > 0) {
                out += "${suite.name}: $failed test(s) failed"
            } else if (mine.all { it.skipped }) {
                out += "${suite.name}: no test ran (all skipped)"
            }
            val newest = mine.mapNotNull { it.suiteTime }.maxOrNull()
            when {
                newest == null -> out += "${suite.name}: the run time is not known"
                Duration.between(newest, now) > MAX_AGE ->
                    out += "${suite.name}: the last run is older than ${MAX_AGE.toHours()} h"
                newest.isAfter(now.plus(Duration.ofHours(1))) -> out += "${suite.name}: the run time is in the future"
            }
        }
        return out
    }
}

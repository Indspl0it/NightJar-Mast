package dev.nightjar.mast.core.api.fixtures

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.Verdict
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import kotlin.test.assertFailsWith

class FixtureFormatsTest {

    // -----------------------------------------------------------------------------------------
    // JSON lines.

    @Test
    fun jsonKeepsKeyOrderAndNumberText() {
        val value = FixtureJson.parse("""{"b":1,"a":[true,false,null,"x"],"n":-0.5e3}""")
        assertThat(value).isEqualTo(
            FixtureValue.Obj(
                linkedMapOf(
                    "b" to FixtureValue.Num("1"),
                    "a" to FixtureValue.Arr(
                        listOf(
                            FixtureValue.Bool(true),
                            FixtureValue.Bool(false),
                            FixtureValue.Null,
                            FixtureValue.Str("x"),
                        ),
                    ),
                    "n" to FixtureValue.Num("-0.5e3"),
                ),
            ),
        )
        assertThat((value as FixtureValue.Obj).fields.keys.toList()).containsExactly("b", "a", "n").inOrder()
        assertThat(FixtureJson.write(value)).isEqualTo("""{"b":1,"a":[true,false,null,"x"],"n":-0.5e3}""")
    }

    @Test
    fun jsonRefusesDuplicateKeys() {
        assertFailsWith<ValueProblem> { FixtureJson.parse("""{"a":1,"a":2}""") }
        // The same key written with an escape is still the same key.
        assertFailsWith<ValueProblem> { FixtureJson.parse("""{"a":1,"\u0061":2}""") }
        assertFailsWith<ValueProblem> { FixtureJson.parse("""{"x":{"a":1, "a" :2}}""") }
    }

    @Test
    fun jsonAllowsTheSameKeyInDifferentObjects() {
        val value = FixtureJson.parse("""{"a":{"a":1},"b":[{"a":2},{"a":3}]}""")
        assertThat((value as FixtureValue.Obj).fields.keys).containsExactly("a", "b")
    }

    @Test
    fun jsonKeyTextInsideStringsIsNotAKey() {
        // A string value that looks like a key, and brackets inside strings, change nothing.
        val value = FixtureJson.parse("""{"a":"\"a\":[{","b":"}]"}""")
        assertThat((value as FixtureValue.Obj).fields["a"]).isEqualTo(FixtureValue.Str("\"a\":[{"))
    }

    @Test
    fun jsonRefusesNestingPastTheLimit() {
        val atLimit = "[".repeat(FixtureJson.MAX_DEPTH) + "]".repeat(FixtureJson.MAX_DEPTH)
        assertThat(FixtureJson.parse(atLimit)).isInstanceOf(FixtureValue.Arr::class.java)
        val tooDeep = "[".repeat(FixtureJson.MAX_DEPTH + 1) + "]".repeat(FixtureJson.MAX_DEPTH + 1)
        assertFailsWith<ValueProblem> { FixtureJson.parse(tooDeep) }
        // A very deep line fails fast instead of overflowing the stack.
        assertFailsWith<ValueProblem> { FixtureJson.parse("[".repeat(100_000)) }
    }

    @Test
    fun jsonRefusesBadText() {
        val bad = listOf(
            "",
            "{",
            "{} x",
            "{\"a\":01}",
            "{\"a\":abc}",
            "{\"a\":1,}",
            "[1 2]",
            "{'a':1}",
            "\"a\u0001b\"",
            "\"\\ud800\"",
            "\"\\udc00x\"",
            "NaN",
        )
        for (text in bad) {
            assertFailsWith<ValueProblem>("accepted: $text") { FixtureJson.parse(text) }
        }
    }

    @Test
    fun jsonStringsRoundTrip() {
        val texts = listOf(
            "",
            "plain",
            "quote \" and back \\ slash",
            "line\nfeed\ttab\r",
            "\u0000\u001f",
            "\uD83D\uDE00 é",
        )
        for (text in texts) {
            val line = FixtureJson.write(FixtureValue.Str(text))
            assertThat(line).doesNotContain("\n")
            assertThat(FixtureJson.parse(line)).isEqualTo(FixtureValue.Str(text))
        }
    }

    @Test
    fun jsonWriterRefusesANumberThatIsNotJson() {
        assertFailsWith<IllegalArgumentException> { FixtureJson.write(FixtureValue.Num("0x10")) }
    }

    @Test
    fun eventsFileRoundTrips() {
        val file = EventsFile(
            context = linkedMapOf("note" to FixtureValue.Str("synthetic"), "count" to FixtureValue.Num("2")),
            events = listOf(NormalizedEvent(seq = 1L, sim = 0), NormalizedEvent(seq = 2L, sim = 1, backend = "test")),
        )
        val text = FixtureWriter.eventsText(file)
        assertThat(text).startsWith("{\"context\":{\"note\":\"synthetic\",\"count\":2}}\n")
        assertThat(FixtureReader.parseEvents(text)).isEqualTo(file)
    }

    @Test
    fun eventsFileReportsTheLineOfADuplicateKey() {
        val text = "{\"seq\":\"1\"}\n{\"seq\":\"2\",\"seq\":\"3\"}\n"
        val e = assertFailsWith<FixtureFormatException> { FixtureReader.parseEvents(text, "dup.events.jsonl") }
        assertThat(e.line).isEqualTo(2)
        assertThat(e.problem).contains("duplicate key")
    }

    // -----------------------------------------------------------------------------------------
    // YAML.

    private val finding = ExpectedFinding(
        analyzer = "probe_analyzer",
        version = 2,
        reason = "true",
        severity = RawSeverity.HIGH,
        evidenceSeqs = listOf(1L, 5L),
    )

    @Test
    fun expectedFileRoundTrips() {
        val findings = listOf(
            finding,
            finding.copy(reason = "null", severity = RawSeverity.INFO, evidenceSeqs = emptyList()),
        )
        val text = FixtureWriter.expectedText(findings)
        // Words that a YAML reader can take as another type are quoted.
        assertThat(text).contains("reason: \"true\"")
        assertThat(text).contains("reason: \"null\"")
        assertThat(FixtureReader.parseExpected(text)).isEqualTo(findings)
    }

    @Test
    fun emptyExpectedListIsANegativeFixture() {
        assertThat(FixtureReader.parseExpected("findings: []\n")).isEmpty()
        assertThat(FixtureReader.parseExpected(FixtureWriter.expectedText(emptyList()))).isEmpty()
    }

    @Test
    fun incidentsFileRoundTrips() {
        val incidents = listOf(
            ExpectedIncident(
                type = IncidentType.entries.first(),
                verdict = Verdict.entries.last(),
                foldCount = 3,
                gates = GateId.entries.take(2),
            ),
        )
        val text = FixtureWriter.incidentsText(incidents)
        assertThat(FixtureReader.parseIncidents(text)).isEqualTo(incidents)
    }

    @Test
    fun yamlScalarsAreReadByTheFieldType() {
        val text = """
            findings:
              - analyzer: "probe_analyzer"
                version: "2"
                reason: 'true'
                severity: HIGH
                evidence_seqs: [1, "5"]
        """.trimIndent()
        assertThat(FixtureReader.parseExpected(text)).containsExactly(finding)
    }

    @Test
    fun yamlRefusesDuplicateKeysWithTheLine() {
        val text = "findings:\n  - analyzer: a\n    analyzer: b\n"
        val e = assertFailsWith<FixtureFormatException> { FixtureReader.parseExpected(text, "dup.expected.yaml") }
        assertThat(e.line).isEqualTo(3)
    }

    @Test
    fun yamlRefusesAnchorsAliasesAndTags() {
        val anchors = "findings: &list []\nother: *list\n"
        assertFailsWith<FixtureFormatException> { FixtureReader.parseExpected(anchors) }
        val tagged = "findings: !!seq []\n"
        val e = assertFailsWith<FixtureFormatException> { FixtureReader.parseExpected(tagged) }
        assertThat(e.problem).contains("tags")
    }

    @Test
    fun yamlRefusesNestingPastTheLimit() {
        val deep = "findings: " + "[".repeat(FixtureYaml.MAX_DEPTH + 1) + "]".repeat(FixtureYaml.MAX_DEPTH + 1) + "\n"
        val e = assertFailsWith<FixtureFormatException> { FixtureReader.parseExpected(deep) }
        assertThat(e.problem).contains("nesting")
        val dashes = "findings:\n" + "- ".repeat(FixtureYaml.MAX_DEPTH + 1) + "x\n"
        assertFailsWith<FixtureFormatException> { FixtureReader.parseExpected(dashes) }
        // Brackets in a comment or a quoted value do not count.
        val quiet = "findings: [] # " + "[".repeat(FixtureYaml.MAX_DEPTH + 1) + "\n"
        assertThat(FixtureReader.parseExpected(quiet)).isEmpty()
    }

    /**
     * A findings file with one entry that has every field, then the [extra] lines. [field] replaces
     * the line of the same key.
     */
    private fun entry(field: String = "", extra: String = ""): String {
        val lines = listOf("analyzer: a", "version: 1", "reason: r", "severity: HIGH", "evidence_seqs: []")
            .map { if (field.isNotEmpty() && it.substringBefore(':') == field.substringBefore(':')) field else it }
        val body = lines.mapIndexed { i, l -> (if (i == 0) "  - " else "    ") + l + "\n" }.joinToString("")
        return "findings:\n" + body + extra
    }

    @Test
    fun entryHelperBuildsAValidEntry() {
        assertThat(FixtureReader.parseExpected(entry())).hasSize(1)
    }

    @Test
    fun yamlReportsStructureProblems() {
        val cases = listOf(
            "",
            "# only a comment\n",
            "findings:\n",
            "findings: x\n",
            "other: []\n",
            "findings: []\nextra: 1\n",
            "findings:\n  - analyzer: a\n",
            "findings:\n  - [1, 2]\n",
            entry(field = "analyzer: Bad-Name"),
            entry(field = "version: 0"),
            entry(field = "version: 1.5"),
            entry(field = "reason: [r]"),
            entry(field = "severity: SEVERE"),
            entry(field = "evidence_seqs: [-1]"),
            entry(field = "evidence_seqs: [x]"),
            entry(field = "evidence_seqs: 1"),
            entry(extra = "    more: 1\n"),
            "findings: [\n",
            "findings: []\n---\nfindings: []\n",
        )
        for (text in cases) {
            assertFailsWith<FixtureFormatException>("accepted: $text") {
                FixtureReader.parseExpected(text, "case.yaml")
            }
        }
    }
}

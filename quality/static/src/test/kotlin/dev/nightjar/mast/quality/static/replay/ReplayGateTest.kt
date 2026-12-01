package dev.nightjar.mast.quality.static.replay

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.IncidentType.FORCED_2G
import dev.nightjar.mast.core.api.model.detection.IncidentType.SIM_ID_REQUESTED
import dev.nightjar.mast.core.api.model.detection.IncidentType.LOCATION_REQUESTED
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.detection.Verdict.LIKELY_ATTACK
import dev.nightjar.mast.core.api.model.detection.Verdict.WORTH_A_LOOK
import java.io.File
import java.nio.file.Files
import org.junit.Test

/** A scripted engine: each fixture id maps to the runs it returns, in order (the last one repeats). */
private class FakeDriver(
    override val analyzerVersions: Map<String, Int> = mapOf("downgrade" to 2, "identity" to 1),
) : ReplayDriver {
    val runs: MutableMap<String, MutableList<ReplayRun>> = HashMap()
    val failOn: MutableSet<String> = HashSet()
    val calls: MutableList<String> = ArrayList()
    var stepMs: Long = 0
    var clock: Long = 0

    fun script(id: String, vararg run: ReplayRun) {
        runs[id] = run.toMutableList()
    }

    override fun run(fixture: ReplayFixture): ReplayRun {
        calls += fixture.id
        clock += stepMs
        if (fixture.id in failOn) throw IllegalStateException("engine broke")
        val list = runs[fixture.id] ?: return ReplayRun(emptyList(), emptyList(), setOf(0), "h-empty")
        return if (list.size > 1) list.removeAt(0) else list.single()
    }
}

private fun finding(analyzer: String, type: IncidentType, sim: Int = 0, version: Int = 2) =
    ReplayFinding(analyzer, version, type, sim)

private fun incident(type: IncidentType, verdict: Verdict, sim: Int = 0) = ReplayIncident(type, verdict, sim, 1_000L)

private fun run(findings: List<ReplayFinding> = emptyList(), incidents: List<ReplayIncident> = emptyList(), sims: Set<Int> = setOf(0), hash: String = "h1") =
    ReplayRun(findings, incidents, sims, hash)

class ReplayGateTest {

    private val dir: File = Files.createTempDirectory("replay-gate").toFile()
    private val driver = FakeDriver()

    /** A fixture with a real file, so the sha256 check passes. */
    private fun fixture(
        id: String,
        expected: Set<IncidentType> = emptySet(),
        benign: Boolean = expected.isEmpty(),
        days: Double? = if (benign) 7.0 else null,
        fast: Boolean = true,
        source: CorpusSource = CorpusSource.REFERENCE_DEVICE,
    ): ReplayFixture {
        val file = File(dir, "$id.events.jsonl").apply { writeText("{\"seq\":\"1\"}\n") }
        return ReplayFixture(id, file, ReplayGate.sha256(file), source, expected, benign, days, fast)
    }

    private fun gate(baseline: ReplayBaseline = ReplayBaseline.EMPTY) = ReplayGate(driver, baseline, clockMs = { driver.clock })

    // ----- Fast subset: expected incidents and unexpected Threats.

    @Test
    fun aFixtureWithEveryExpectedIncidentAndNoUnexpectedLikelyAttackPasses() {
        driver.script("dg", run(incidents = listOf(incident(FORCED_2G, LIKELY_ATTACK), incident(LOCATION_REQUESTED, WORTH_A_LOOK))))

        val result = gate().run(listOf(fixture("dg", setOf(FORCED_2G))), ReplayMode.FAST)

        assertThat(result.failures).isEmpty()
        assertThat(result.passed).isTrue()
    }

    @Test
    fun aMissingExpectedIncidentFailsTheFastSubset() {
        driver.script("dg", run(incidents = listOf(incident(LOCATION_REQUESTED, WORTH_A_LOOK))))

        val result = gate().run(listOf(fixture("dg", setOf(FORCED_2G, SIM_ID_REQUESTED))), ReplayMode.FAST)

        assertThat(result.failures).containsExactly("dg: expected incident missing: FORCED_2G, SIM_ID_REQUESTED")
    }

    @Test
    fun anUnexpectedLikelyAttackFailsTheFastSubset() {
        driver.script("dg", run(incidents = listOf(incident(FORCED_2G, LIKELY_ATTACK), incident(SIM_ID_REQUESTED, LIKELY_ATTACK, sim = 1))))

        val result = gate().run(listOf(fixture("dg", setOf(FORCED_2G))), ReplayMode.FAST)

        assertThat(result.failures).containsExactly("dg: unexpected Threat SIM_ID_REQUESTED on SIM 1")
    }

    @Test
    fun theFastSubsetReplaysOnlyFastEntries() {
        gate().run(listOf(fixture("a"), fixture("b", fast = false)), ReplayMode.FAST)

        assertThat(driver.calls.toSet()).containsExactly("a")
    }

    @Test
    fun aFastSubsetOverTenMinutesFails() {
        driver.stepMs = 4 * 60 * 1000L // Two replays per fixture: 8 minutes each.

        val result = gate().run(listOf(fixture("a"), fixture("b")), ReplayMode.FAST)

        assertThat(result.failures.single()).contains("the fast subset took 960 s, more than 600 s")
    }

    // ----- Inputs that cannot be replayed are failures, never skips.

    @Test
    fun aMissingOrChangedFixtureFileFails() {
        val missing = fixture("gone").also { it.file.delete() }
        val changed = fixture("changed").also { it.file.writeText("other") }
        val downloaded = fixture("public", source = CorpusSource.SNOOPSNITCH_PUBLIC).also { it.file.delete() }

        val result = gate().run(listOf(missing, changed, downloaded), ReplayMode.FAST)

        assertThat(result.failures).hasSize(3)
        assertThat(result.failures[0]).startsWith("gone: fixture file")
        assertThat(result.failures[1]).isEqualTo("changed: sha256 of the fixture file does not match the manifest")
        assertThat(result.failures[2]).contains("the replay job downloads it")
        assertThat(driver.calls).isEmpty()
    }

    @Test
    fun anEngineErrorFailsTheFixture() {
        driver.failOn += "dg"

        val result = gate().run(listOf(fixture("dg", setOf(FORCED_2G))), ReplayMode.FAST)

        assertThat(result.failures).containsExactly("dg: replay failed: IllegalStateException: engine broke")
    }

    // ----- Determinism.

    @Test
    fun twoReplaysWithDifferentOutputFail() {
        driver.script(
            "dg",
            run(incidents = listOf(incident(FORCED_2G, LIKELY_ATTACK))),
            run(incidents = listOf(incident(FORCED_2G, WORTH_A_LOOK))),
        )

        val result = gate().run(listOf(fixture("dg", setOf(FORCED_2G))), ReplayMode.FAST)

        assertThat(result.failures).containsExactly("dg: two replays gave different output")
        assertThat(result.fixtures.single().deterministic).isFalse()
    }

    @Test
    fun aDifferentEngineHashAloneFails() {
        driver.script("dg", run(hash = "h1"), run(hash = "h2"))

        val result = gate().run(listOf(fixture("dg")), ReplayMode.FAST)

        assertThat(result.failures).containsExactly("dg: two replays gave different output")
    }

    @Test
    fun theFindingOrderIsPartOfTheBytes() {
        val a = finding("downgrade", FORCED_2G)
        val b = finding("identity", SIM_ID_REQUESTED)

        assertThat(run(findings = listOf(a, b)).canonicalBytes()).isNotEqualTo(run(findings = listOf(b, a)).canonicalBytes())
        assertThat(run(findings = listOf(a, b)).canonicalBytes()).isEqualTo(run(findings = listOf(a, b)).canonicalBytes())
    }

    // ----- Full run: precision and recall against the baseline.

    private val baseline = ReplayBaseline(
        mapOf("downgrade" to BaselineEntry("downgrade", 1, setOf(FORCED_2G), precision = 100.0, recall = 100.0)),
    )

    /**
     * Two labelled fixtures and a 7-day benign one; the downgrade analyzer finds [found] of the two.
     * Correlation still opens the expected incident (from other signals), so only the analyzer
     * metrics change.
     */
    private fun fullCorpus(found: Int, falseAlarmOnBenign: Boolean = false): List<ReplayFixture> {
        val labelled = (1..2).map { fixture("dg$it", setOf(FORCED_2G)) }
        labelled.forEachIndexed { i, f ->
            val findings = if (i < found) listOf(finding("downgrade", FORCED_2G)) else emptyList()
            driver.script(f.id, run(findings = findings, incidents = listOf(incident(FORCED_2G, LIKELY_ATTACK))))
        }
        val benign = fixture("quiet", benign = true, days = 7.0)
        if (falseAlarmOnBenign) driver.script(benign.id, run(findings = listOf(finding("downgrade", FORCED_2G))))
        return labelled + benign
    }

    @Test
    fun precisionAndRecallAreCountedPerAnalyzerVersion() {
        val result = gate(baseline).run(fullCorpus(found = 2, falseAlarmOnBenign = true), ReplayMode.FULL)

        val m = result.analyzers.single { it.analyzerId == "downgrade" }
        assertThat(m.version).isEqualTo(2)
        assertThat(m.truePositives).isEqualTo(2)
        assertThat(m.falsePositives).isEqualTo(1)
        assertThat(m.falseNegatives).isEqualTo(0)
        assertThat(m.precision!!).isWithin(1e-9).of(200.0 / 3)
        assertThat(m.recall!!).isWithin(1e-9).of(100.0)
        assertThat(result.failures).containsExactly(
            "analyzer downgrade version 2: precision 66.67 dropped more than 5.0 points from 100.00",
        )
    }

    @Test
    fun aRecallDropOfMoreThanFivePointsFails() {
        val result = gate(baseline).run(fullCorpus(found = 1), ReplayMode.FULL)

        assertThat(result.failures).containsExactly(
            "analyzer downgrade version 2: recall 50.00 dropped more than 5.0 points from 100.00",
        )
    }

    @Test
    fun aDropOfExactlyFivePointsPasses() {
        val b = ReplayBaseline(mapOf("downgrade" to BaselineEntry("downgrade", 1, setOf(FORCED_2G), 100.0, 55.0)))

        val result = gate(b).run(fullCorpus(found = 1), ReplayMode.FULL)

        assertThat(result.failures).isEmpty()
    }

    @Test
    fun anAnalyzerThatStopsRaisingLosesItsRecall() {
        val result = gate(baseline).run(fullCorpus(found = 0), ReplayMode.FULL)

        // No finding: no precision data and zero recall.
        assertThat(result.failures).containsExactly(
            "analyzer downgrade version 2: no precision data, baseline 100.00",
            "analyzer downgrade version 2: recall 0.00 dropped more than 5.0 points from 100.00",
        )
    }

    @Test
    fun aBaselineAnalyzerThatDidNotRunFails() {
        val b = ReplayBaseline(mapOf("gone" to BaselineEntry("gone", 1, setOf(FORCED_2G), 90.0, 90.0)))

        val result = gate(b).run(fullCorpus(found = 2), ReplayMode.FULL)

        assertThat(result.failures).containsExactly("analyzer gone is in the baseline but did not run")
    }

    // ----- Full run: benign false-alarm check.

    @Test
    fun aBenignWeekWithOneWorthALookPerSimPasses() {
        val quiet = fixture("quiet", days = 7.0)
        driver.script(quiet.id, run(incidents = listOf(incident(LOCATION_REQUESTED, WORTH_A_LOOK, 0), incident(LOCATION_REQUESTED, WORTH_A_LOOK, 1)), sims = setOf(0, 1)))

        val result = gate().run(listOf(quiet), ReplayMode.FULL)

        assertThat(result.failures).isEmpty()
        assertThat(result.benign.map { it.sim }).containsExactly(0, 1)
        assertThat(result.benign.first().worthALookPerWeek).isWithin(1e-9).of(1.0)
    }

    @Test
    fun twoWorthALookInABenignWeekFail() {
        val quiet = fixture("quiet", days = 7.0)
        driver.script(
            quiet.id,
            run(
                findings = listOf(finding("paging", LOCATION_REQUESTED), finding("second", LOCATION_REQUESTED)),
                incidents = listOf(incident(LOCATION_REQUESTED, WORTH_A_LOOK), incident(LOCATION_REQUESTED, WORTH_A_LOOK)),
            ),
        )

        val result = gate().run(listOf(quiet), ReplayMode.FULL)

        assertThat(result.failures).containsExactly(
            "benign corpus: 2.00 Suspicious per week on SIM 0, at most 1",
        )
    }

    @Test
    fun anyLikelyAttackOnTheBenignCorpusFails() {
        val quiet = fixture("quiet", days = 14.0)
        driver.script(quiet.id, run(incidents = listOf(incident(FORCED_2G, LIKELY_ATTACK))))

        val result = gate().run(listOf(quiet), ReplayMode.FULL)

        assertThat(result.failures).contains("benign corpus: 1 Threat on SIM 0")
        // A Threat on a benign fixture is also unexpected for that fixture.
        assertThat(result.failures).contains("quiet: unexpected Threat FORCED_2G on SIM 0")
    }

    @Test
    fun aBenignCorpusShorterThanSevenDaysPerSimFails() {
        val a = fixture("a", days = 5.0)
        val b = fixture("b", days = 5.0)
        driver.script(a.id, run(sims = setOf(0, 1)))
        driver.script(b.id, run(sims = setOf(0)))

        val result = gate().run(listOf(a, b), ReplayMode.FULL)

        assertThat(result.benign.single { it.sim == 0 }.days).isWithin(1e-9).of(10.0)
        assertThat(result.failures).containsExactly("benign corpus for SIM 1 has 5.00 days, needs 7.0")
    }

    @Test
    fun aFullRunWithoutABenignCorpusFails() {
        driver.script("dg", run(incidents = listOf(incident(FORCED_2G, LIKELY_ATTACK))))

        val result = gate().run(listOf(fixture("dg", setOf(FORCED_2G))), ReplayMode.FULL)

        assertThat(result.failures.single()).startsWith("no benign corpus")
    }

    // ----- Report.

    @Test
    fun theReportHoldsTheResultsAndABaselineCandidate() {
        val result = gate(baseline).run(fullCorpus(found = 1), ReplayMode.FULL)
        val out = File(dir, "report")

        ReplayReport.write(result, baseline, out)

        val json = File(out, ReplayReport.JSON_FILE).readText()
        val parsed = com.charleskorn.kaml.Yaml.default.parseToYamlNode(json)
        assertThat(parsed).isInstanceOf(com.charleskorn.kaml.YamlMap::class.java)
        assertThat(json).contains("\"mode\": \"full\"")
        assertThat(json).contains("\"passed\": false")
        assertThat(json).contains("\"recall\": 50.00")
        assertThat(json).contains("\"recall_delta\": -50.00")
        assertThat(json).contains("\"baseline_candidate\"")
        // The candidate reads back as a baseline.
        val candidate = json.substringAfter("\"baseline_candidate\": ").substringBeforeLast("}")
        val reread = ReplayBaseline.read(candidate)
        assertThat(reread.entries.getValue("downgrade").recall).isWithin(1e-9).of(50.0)
        assertThat(File(out, ReplayReport.TEXT_FILE).readText()).contains("Replay gate (full): FAILED")
    }

    @Test
    fun aGateThatDidNotRunIsNotAvailableNeverPassed() {
        val result = GateResult.notAvailable(ReplayMode.FAST, GateResult.NO_ENGINE)
        val out = File(dir, "na")

        ReplayReport.write(result, ReplayBaseline.EMPTY, out)

        assertThat(result.passed).isFalse()
        assertThat(result.status).isEqualTo("not available: no replay engine")
        val json = File(out, ReplayReport.JSON_FILE).readText()
        assertThat(json).contains("\"status\": \"not available: no replay engine\"")
        assertThat(json).contains("\"passed\": null")
        assertThat(File(out, ReplayReport.TEXT_FILE).readText())
            .contains("Replay gate (fast): not available: no replay engine")
        // A gate that ran and found nothing wrong passes.
        assertThat(gate().run(listOf(fixture("a")), ReplayMode.FAST).status).isEqualTo("passed")
    }

    @Test
    fun theReportIsTheSameForTheSameResult() {
        val result = gate().run(listOf(fixture("a")), ReplayMode.FAST)

        assertThat(ReplayReport.json(result, ReplayBaseline.EMPTY)).isEqualTo(ReplayReport.json(result, ReplayBaseline.EMPTY))
    }

    // ----- Manifest and baseline files.

    @Test
    fun theManifestReaderAcceptsEveryRuleOfTheSchema() {
        val text = """
            entries:
              - id: ref-forced-2g
                sha256: "${"a".repeat(64)}"
                source: reference-device
                license: CC0-1.0
                labels: [FORCED_2G, SIM_ID_REQUESTED]
                redacted: true
                path: feas/ref.events.jsonl
                fast: true
              - id: public-capture
                sha256: "${"b".repeat(64)}"
                source: rayhunter-public
                license: GPL-3.0
                labels: [benign]
                days: 7
                redacted: true
                url: https://example.invalid/capture.qmdl
        """.trimIndent()

        val fixtures = CorpusManifest.read(text, File("corpus"), File("downloads"))

        assertThat(fixtures.map { it.id }).containsExactly("ref-forced-2g", "public-capture").inOrder()
        assertThat(fixtures[0].expected).containsExactly(FORCED_2G, SIM_ID_REQUESTED)
        assertThat(fixtures[0].file.path).isEqualTo(File("corpus", "feas/ref.events.jsonl").path)
        assertThat(fixtures[1].benign).isTrue()
        assertThat(fixtures[1].file.path).isEqualTo(File("downloads", "public-capture").path)
    }

    @Test
    fun badManifestEntriesAreRefused() {
        val good = mapOf(
            "id" to "ref-one",
            "sha256" to "\"${"a".repeat(64)}\"",
            "source" to "reference-device",
            "license" to "CC0-1.0",
            "labels" to "[FORCED_2G]",
            "redacted" to "true",
            "path" to "feas/a.jsonl",
        )
        val bad = listOf(
            good + ("redacted" to "false"),
            good + ("labels" to "[NOT_A_TYPE]"),
            good + ("labels" to "[benign]"), // benign needs days
            good + ("labels" to "[benign, FORCED_2G]") + ("days" to "7"),
            good + ("source" to "somewhere"),
            good + ("path" to "../outside.jsonl"),
            good + ("url" to "https://example.invalid/a"),
            good + ("source" to "snoopsnitch-public"), // GPL source with a path
            good + ("sha256" to "abc"),
            good + ("id" to "X"),
            good + ("extra" to "1"),
            good - "license",
        )
        for (entry in bad) {
            val text = "entries:\n  - " + entry.entries.joinToString("\n    ") { "${it.key}: ${it.value}" }
            val error = runCatching { CorpusManifest.read(text, File("c"), File("d")) }.exceptionOrNull()
            assertThat(error).isInstanceOf(ReplayInputException::class.java)
        }
        val twice = "entries:\n" + List(2) { "  - " + good.entries.joinToString("\n    ") { "${it.key}: ${it.value}" } }.joinToString("\n")
        assertThat(runCatching { CorpusManifest.read(twice, File("c"), File("d")) }.exceptionOrNull())
            .isInstanceOf(ReplayInputException::class.java)
    }

    @Test
    fun theBaselineReaderRefusesBadValues() {
        val ok = ReplayBaseline.read("""{"format": 1, "analyzers": {"a": {"version": 2, "types": ["FORCED_2G"], "precision": 90.5, "recall": null}}}""")
        assertThat(ok.entries.getValue("a").recall).isNull()
        assertThat(ok.entries.getValue("a").precision).isWithin(1e-9).of(90.5)

        for (bad in listOf(
            """{"format": 2, "analyzers": {}}""",
            """{"format": 1, "analyzers": {"a": {"version": -1, "types": [], "precision": 1, "recall": 1}}}""",
            """{"format": 1, "analyzers": {"a": {"version": 1, "types": ["NOPE"], "precision": 1, "recall": 1}}}""",
            """{"format": 1, "analyzers": {"a": {"version": 1, "types": [], "precision": 101, "recall": 1}}}""",
            "not: [json",
        )) {
            assertThat(runCatching { ReplayBaseline.read(bad) }.exceptionOrNull()).isInstanceOf(ReplayInputException::class.java)
        }
    }

    @Test
    fun theCommittedBaselineReads() {
        val text = checkNotNull(javaClass.getResource("/replay-baseline.json")).readText()

        ReplayBaseline.read(text)
    }
}

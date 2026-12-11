package dev.nightjar.mast.replay.cli

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.replay.engine.FORCING_REJECT
import dev.nightjar.mast.replay.engine.MINUTE_NS
import dev.nightjar.mast.replay.engine.SECOND_NS
import dev.nightjar.mast.replay.engine.delimited
import dev.nightjar.mast.replay.engine.identityRequest
import dev.nightjar.mast.replay.engine.reject
import dev.nightjar.mast.replay.report.ReplayReport
import dev.nightjar.mast.replay.report.ReportAnalyzer
import dev.nightjar.mast.replay.report.ReportJson
import nightjar.contract.v1.NormalizedEvent
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

class ReplayCliTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val stdout = ByteArrayOutputStream()
    private val stderr = ByteArrayOutputStream()

    // The unit test runs in the module folder. The command line runs from the repository root.
    private val cli = ReplayCli(File("..").absoluteFile, PrintStream(stdout, true), PrintStream(stderr, true))

    private fun run(vararg args: String): Int = cli.run(args.asList())

    private fun events(name: String, vararg events: NormalizedEvent): File =
        temp.newFile(name).apply { writeBytes(delimited(*events.map { NormalizedEvent.ADAPTER.encode(it) }.toTypedArray())) }

    private fun text(name: String, text: String): File = temp.newFile(name).apply { writeText(text) }

    private fun forcingInput(name: String = "forcing.pb"): File =
        events(name, identityRequest(1, 10 * SECOND_NS), reject(2, 10 * SECOND_NS + MINUTE_NS))

    private fun runForcing(input: File, out: File, vararg extra: String): Int = run(
        "run", "--in", input.path, "--profile", PROFILE, "--analyzers", FORCING_REJECT, "--out", out.path, *extra,
    )

    // --- run ---------------------------------------------------------------------------------------

    @Test
    fun `run replays a delimited event stream and writes the report`() {
        val out = File(temp.root, "out/report.json")

        val code = runForcing(forcingInput(), out)

        assertThat(code).isEqualTo(ReplayCli.EXIT_OK)
        val report = ReportJson.decode(out.readText())
        assertThat(report.eventsReplayed).isEqualTo(2L)
        assertThat(report.analyzers.map { it.id }).containsExactly(FORCING_REJECT)
        assertThat(report.analyzers.single().findings).isEqualTo(1L)
        assertThat(report.score).isNull()
        // The profile version rises with every profile change, so only its form is checked.
        assertThat(stdout.toString()).containsMatch("Profile ${Regex.escape(PROFILE)} v\\d+\\.")
        assertThat(File(temp.root, "out/report.json.tmp").exists()).isFalse()
    }

    @Test
    fun `run with an expected file that the report breaks fails the check`() {
        val expected = text(
            "expected.json",
            """{"incidents": [{"sim": 0, "type": "forced_2g", "verdict": "likely_attack", "gatesFired": []}]}""",
        )
        val out = File(temp.root, "report.json")

        val code = runForcing(forcingInput(), out, "--expected", expected.path)

        assertThat(code).isEqualTo(ReplayCli.EXIT_FAILED)
        val score = ReportJson.decode(out.readText()).score
        assertThat(score).isNotNull()
        assertThat(score!!.passed).isFalse()
        assertThat(score.missing).hasSize(1)
        assertThat(stdout.toString()).contains("Score: failed")
    }

    @Test
    fun `run with no events and an empty expected file passes`() {
        val input = events("empty.pb")
        val expected = text("expected.json", """{"incidents": [], "maxLikelyAttack": 0, "maxWorthALookPerWeekPerSim": 0}""")
        val out = File(temp.root, "report.json")

        val code = runForcing(input, out, "--expected", expected.path)

        assertThat(code).isEqualTo(ReplayCli.EXIT_OK)
        assertThat(ReportJson.decode(out.readText()).score!!.passed).isTrue()
    }

    @Test
    fun `run reads proto3 JSON lines from the committed corpus`() {
        val out = File(temp.root, "corpus.json")

        val code = run(
            "run", "--in", "replay/src/test/resources/corpus/feas/cap4-full-mask-idle.events.jsonl",
            "--profile", PROFILE, "--out", out.path,
        )

        assertThat(code).isEqualTo(ReplayCli.EXIT_OK)
        assertThat(ReportJson.decode(out.readText()).eventsReplayed).isGreaterThan(0L)
    }

    @Test
    fun `a bad command line exits with the usage code and writes nothing`() {
        val input = forcingInput()
        val out = File(temp.root, "report.json")

        assertThat(run()).isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(run("replay")).isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(run("run", "--in", input.path, "--out", out.path)).isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(run("run", "--in", input.path, "--profile", PROFILE, "--out", out.path, "--colour", "red"))
            .isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(run("run", "--in", input.path, "--in", input.path, "--profile", PROFILE, "--out", out.path))
            .isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(run("run", "--in", input.path, "--profile", "no-such-phone", "--out", out.path)).isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(run("run", "--in", input.path, "--profile", "../etc", "--out", out.path)).isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(runForcing(input, out, "--analyzers", "Not-An-Id")).isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(runForcing(input, out, "--sims", "0,9")).isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(runForcing(input, input)).isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(run("run", "--in", File(temp.root, "missing.pb").path, "--profile", PROFILE, "--out", out.path))
            .isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(out.exists()).isFalse()
    }

    @Test
    fun `two analyzer pins with one ID are refused`() {
        val code = run(
            "run", "--in", forcingInput().path, "--profile", PROFILE,
            "--analyzers", "$FORCING_REJECT@1,$FORCING_REJECT@2", "--out", File(temp.root, "r.json").path,
        )

        assertThat(code).isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(stderr.toString()).contains("more than once")
    }

    @Test
    fun `only a replay with no baseline is possible`() {
        val input = forcingInput()
        val out = File(temp.root, "report.json")
        val seed = text("seed.json", "{}")

        assertThat(runForcing(input, out, "--baseline-days", "0")).isEqualTo(ReplayCli.EXIT_OK)
        assertThat(runForcing(input, out, "--baseline-days", "14")).isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(runForcing(input, out, "--baseline-days", seed.path)).isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(stderr.toString()).contains("baseline seed file")
    }

    @Test
    fun `a QMDL file is refused with the way to decode it`() {
        val qmdl = text("capture.qmdl", "x")

        val code = run("run", "--in", qmdl.path, "--profile", PROFILE, "--out", File(temp.root, "r.json").path)

        assertThat(code).isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(stderr.toString()).contains("bridge host decoder")
    }

    @Test
    fun `a broken event stream is an input error, not a crash`() {
        // A length of 100 bytes, then the stream ends.
        val broken = temp.newFile("broken.pb").apply { writeBytes(byteArrayOf(100, 1, 2)) }

        val code = run("run", "--in", broken.path, "--profile", PROFILE, "--out", File(temp.root, "r.json").path)

        assertThat(code).isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(stderr.toString()).contains("stopped")
    }

    @Test
    fun `an archived descriptor version that is not in the archive is a report problem`() {
        val archive = temp.newFolder("archive")
        val out = File(temp.root, "report.json")

        val code = run(
            "run", "--in", forcingInput().path, "--profile", PROFILE, "--analyzers", "$FORCING_REJECT@999",
            "--archive", archive.path, "--out", out.path,
        )

        assertThat(code).isEqualTo(ReplayCli.EXIT_OK)
        val report = ReportJson.decode(out.readText())
        assertThat(report.analyzers).isEmpty()
        assertThat(report.problems.joinToString()).contains("$FORCING_REJECT@999")
    }

    // --- diff --------------------------------------------------------------------------------------

    @Test
    fun `diff of two equal reports passes`() {
        val a = text("a.json", ReportJson.encode(report(findings = 1)))
        val b = text("b.json", ReportJson.encode(report(findings = 1)))

        assertThat(run("diff", "--a", a.path, "--b", b.path)).isEqualTo(ReplayCli.EXIT_OK)
        assertThat(stdout.toString()).contains("the same incidents")
    }

    @Test
    fun `diff of two different reports fails and writes the diff`() {
        val a = text("a.json", ReportJson.encode(report(findings = 1)))
        val b = text("b.json", ReportJson.encode(report(findings = 4)))
        val out = File(temp.root, "diff.json")

        val code = run("diff", "--a", a.path, "--b", b.path, "--out=${out.path}")

        assertThat(code).isEqualTo(ReplayCli.EXIT_FAILED)
        val written = out.readText()
        assertThat(written).contains("\"same\": false")
        assertThat(written).contains("\"findingsB\": 4")
    }

    @Test
    fun `diff of a file that is not a report is an input error`() {
        val a = text("a.json", "{\"format\": 99}")
        val b = text("b.json", ReportJson.encode(report(findings = 1)))

        assertThat(run("diff", "--a", a.path, "--b", b.path)).isEqualTo(ReplayCli.EXIT_USAGE)
        assertThat(stderr.toString()).contains("is not valid")
    }

    // --- suite -------------------------------------------------------------------------------------

    @Test
    fun `suite scores every input and fails when one input fails`() {
        val dir = temp.newFolder("fixtures")
        File(dir, "quiet.events.pb").writeBytes(delimited())
        File(dir, "loud.events.pb").writeBytes(
            delimited(
                NormalizedEvent.ADAPTER.encode(identityRequest(1, 10 * SECOND_NS)),
                NormalizedEvent.ADAPTER.encode(reject(2, 10 * SECOND_NS + MINUTE_NS)),
            ),
        )
        // The loud input must give a forced 2G incident, which it does not.
        File(dir, "loud.expected.json").writeText(
            """{"incidents": [{"sim": 0, "type": "forced_2g", "verdict": "worth_a_look"}]}""",
        )
        File(dir, "notes.txt").writeText("not an input")
        val outDir = File(temp.root, "reports")

        val code = run("suite", "--dir", dir.path, "--profile", PROFILE, "--analyzers", FORCING_REJECT, "--out", outDir.path)

        assertThat(code).isEqualTo(ReplayCli.EXIT_FAILED)
        assertThat(outDir.list()!!.sorted()).containsExactly("loud.report.json", "quiet.report.json")
        assertThat(stdout.toString()).contains("FAIL loud")
        assertThat(stdout.toString()).contains("PASS quiet")
        assertThat(stdout.toString()).contains("1 of 2 inputs passed")
    }

    @Test
    fun `suite with the default expected file and Info allowed passes quiet inputs`() {
        val dir = temp.newFolder("fixtures")
        File(dir, "quiet.events.pb").writeBytes(delimited())
        val expected = text("all.expected.json", """{"incidents": [], "maxLikelyAttack": 0, "maxWorthALookPerWeekPerSim": 0}""")

        val code = run(
            "suite", "--dir", dir.path, "--profile", PROFILE, "--expected", expected.path, "--allow-info",
            "--out", File(temp.root, "reports").path,
        )

        assertThat(code).isEqualTo(ReplayCli.EXIT_OK)
    }

    @Test
    fun `suite of a folder with no input is an input error`() {
        val dir = temp.newFolder("empty")

        val code = run("suite", "--dir", dir.path, "--profile", PROFILE, "--out", File(temp.root, "reports").path)

        assertThat(code).isEqualTo(ReplayCli.EXIT_USAGE)
    }

    @Test
    fun `a QMDL file in a suite fails that input only`() {
        val dir = temp.newFolder("fixtures")
        File(dir, "quiet.events.pb").writeBytes(delimited())
        File(dir, "raw.qmdl").writeText("x")

        val code = run("suite", "--dir", dir.path, "--profile", PROFILE, "--out", File(temp.root, "reports").path)

        assertThat(code).isEqualTo(ReplayCli.EXIT_FAILED)
        assertThat(stdout.toString()).contains("PASS quiet")
        assertThat(stdout.toString()).contains("FAIL raw")
    }

    // --- helpers -----------------------------------------------------------------------------------

    @Test
    fun `input kinds and base names follow the file suffix`() {
        assertThat(ReplayCli.inputKind("a.events.jsonl")).isEqualTo(ReplayCli.InputKind.NDJSON)
        assertThat(ReplayCli.inputKind("A.NDJSON")).isEqualTo(ReplayCli.InputKind.NDJSON)
        assertThat(ReplayCli.inputKind("a.pb")).isEqualTo(ReplayCli.InputKind.DELIMITED)
        assertThat(ReplayCli.inputKind("export.zip")).isEqualTo(ReplayCli.InputKind.BUNDLE)
        assertThat(ReplayCli.inputKind("cap.qmdl")).isEqualTo(ReplayCli.InputKind.QMDL)
        assertThat(ReplayCli.inputKind("a.expected.json")).isNull()
        assertThat(ReplayCli.baseName("cap4-full-mask-idle.events.jsonl")).isEqualTo("cap4-full-mask-idle")
        assertThat(ReplayCli.baseName("x.events.pb")).isEqualTo("x")
        assertThat(ReplayCli.baseName("export.zip")).isEqualTo("export")
    }

    @Test
    fun `options take a value after a space or an equals sign`() {
        val args = CliArgs.parse(listOf("run", "--in", "a", "--out=b", "--allow-info"), setOf("in", "out"), setOf("allow-info"))

        assertThat(args.command).isEqualTo("run")
        assertThat(args.required("in")).isEqualTo("a")
        assertThat(args.value("out")).isEqualTo("b")
        assertThat(args.flag("allow-info")).isTrue()
        assertThat(args.value("missing")).isNull()
    }

    @Test(expected = UsageException::class)
    fun `an option without a value is refused`() {
        CliArgs.parse(listOf("run", "--in", "--out", "b"), setOf("in", "out"), emptySet())
    }

    @Test(expected = UsageException::class)
    fun `a flag with a value is refused`() {
        CliArgs.parse(listOf("run", "--allow-info=yes"), emptySet(), setOf("allow-info"))
    }

    private fun report(findings: Long) = ReplayReport(
        incidents = emptyList(),
        analyzers = listOf(ReportAnalyzer(FORCING_REJECT, 1, "assets", findings)),
        eventsReplayed = 2,
        firstNs = 0,
        lastNs = SECOND_NS,
        problems = emptyList(),
    )

    private companion object {
        const val PROFILE = "oneplus13-cph2649"
    }
}

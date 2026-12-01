package dev.nightjar.mast.dal.registry.cli

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonParser
import dev.nightjar.mast.dal.registry.lint.LintFixtures
import dev.nightjar.mast.dal.registry.lint.LintSource
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import dev.nightjar.mast.dal.registry.probe.draft.BridgeIntegrity
import dev.nightjar.mast.dal.registry.probe.draft.DraftOutput
import dev.nightjar.mast.dal.registry.probe.draft.ProbeDraftService
import org.junit.Test
import java.io.File

class ProbeCliTest {

    private val rig = CliRig()

    @Test
    fun `a run starts the service as root, pulls the draft and writes a profile that lints clean`() {
        val made = makeDraft()
        rig.scriptRun(made)

        val code = rig.run()

        assertThat(code).isEqualTo(ExitCodes.OK)
        val profile = JsonParser().parse(rig.outFile.readBytes()) as JsonObject
        assertThat(profile.members.keys).contains("nv_allowlist")
        val report = ProfileLinter(LintFixtures.contract).lint(
            listOf(LintSource("devices/${made.profileId}.json", rig.outFile.readBytes())),
            listOf(LintSource("f3maps/${LintFixtures.MAP_ID}.json", File(rig.maps, "${LintFixtures.MAP_ID}.json").readBytes())),
        )
        assertThat(report.errors).isEmpty()
        assertThat(File(rig.outDir, "draft.probe.json").readBytes()).isEqualTo(made.draft)
        assertThat(rig.out).contains("lints with no error")
        assertThat(rig.out).contains("warning: nv_allowlist_empty")
        assertThat(rig.adb.calls).contains(
            listOf(
                "shell", "su", "-c",
                "'am start-foreground-service -n dev.nightjar.mast/${ProbeDraftService::class.java.name} --es mode draft'",
            ),
        )
    }

    @Test
    fun `the CLI sends only read commands and the service start to the phone`() {
        rig.scriptRun(makeDraft())

        rig.run()

        val suCommands = rig.adb.calls.filter { it.contains("su") }.map { it.last() }
        assertThat(suCommands).isNotEmpty()
        val allowed = Regex(
            "'(id -u|cat /data/user/0/dev\\.nightjar\\.mast/files/probe/(draft-status|draft)\\.json 2>/dev/null|" +
                "am start-foreground-service -n dev\\.nightjar\\.mast/[\\w.]+ --es mode draft)'",
        )
        suCommands.forEach { assertThat(it).matches(allowed.pattern) }
    }

    @Test
    fun `a draft made with an untrusted bridge on a release build is refused and not written`() {
        val made = makeDraft { draftSources.bridge = BridgeIntegrity(releaseSigned = false, debugKey = true) }
        rig.scriptRun(made)

        val code = rig.run()

        assertThat(code).isEqualTo(ExitCodes.REFUSED)
        assertThat(rig.err).contains("without a known release signature")
        assertThat(rig.outFile.exists()).isFalse()
    }

    @Test
    fun `an unknown bridge state in the status is refused`() {
        val made = makeDraft()
        val status = made.status.replace("\"bridge_trusted\": true", "\"bridge_trusted\": null")
        assertThat(status).isNotEqualTo(made.status)
        rig.adb.statusReads.addAll(listOf(null, runningStatus(5L), status))
        rig.adb.draft = made.draft

        assertThat(rig.run()).isEqualTo(ExitCodes.REFUSED)
        assertThat(rig.outFile.exists()).isFalse()
    }

    @Test
    fun `a failed run on the phone stops the CLI with its reason`() {
        rig.adb.statusReads.addAll(listOf(null, runningStatus(5L), "{\"state\": \"failed\", \"reason\": \"timeout\"}"))

        assertThat(rig.run()).isEqualTo(ExitCodes.REFUSED)
        assertThat(rig.err).contains("could not make the draft: timeout")
        assertThat(rig.outFile.exists()).isFalse()
    }

    @Test
    fun `the done status of an older run is not taken as the result`() {
        val old = makeDraft()
        val new = makeDraft { probeRig.sources.properties["ro.product.model"] = "TM-2" }
        rig.adb.statusReads.addAll(listOf(old.status, old.status, old.status, runningStatus(9L), new.status))
        rig.adb.draft = new.draft

        assertThat(rig.run()).isEqualTo(ExitCodes.OK)
        assertThat(rig.waiter.sleeps).isAtLeast(4)
    }

    @Test
    fun `a stale running status from a crashed run never ends the wait`() {
        val crashed = runningStatus(1L)
        rig.adb.statusReads.addAll(listOf(crashed, crashed))

        assertThat(rig.run("--timeout", "3")).isEqualTo(ExitCodes.TIMEOUT)
        assertThat(rig.err).contains("did not finish in time (last state: running)")
    }

    @Test
    fun `no phone, no root and no adb stop the CLI before anything runs on the phone`() {
        rig.adb.state = FakeAdb.ok("unauthorized")
        assertThat(rig.run()).isEqualTo(ExitCodes.DEVICE)
        assertThat(rig.adb.calls).hasSize(1)

        val noRoot = CliRig().apply { adb.id = AdbResult.Finished(1, ByteArray(0), "su: not found") }
        assertThat(noRoot.run()).isEqualTo(ExitCodes.DEVICE)
        assertThat(noRoot.err).contains("Root access")
        assertThat(noRoot.adb.calls.none { it.last().contains("start-foreground-service") }).isTrue()

        val noAdb = CliRig().apply { adb.notStarted = "No such file" }
        assertThat(noAdb.run()).isEqualTo(ExitCodes.DEVICE)
        assertThat(noAdb.err).contains("adb did not start")
    }

    @Test
    fun `a service start error is reported`() {
        rig.adb.start = FakeAdb.ok("Error: Not found; no service started.")

        assertThat(rig.run()).isEqualTo(ExitCodes.DEVICE)
        assertThat(rig.err).contains("Error: Not found")
    }

    @Test
    fun `a draft that is not a draft of this format, or of another run, is refused`() {
        val made = makeDraft()
        val cases = listOf(
            "not json".toByteArray(),
            "[]".toByteArray(),
            made.draft.toString(Charsets.UTF_8).replace("\"format\": 1", "\"format\": 2").toByteArray(),
            made.draft.toString(Charsets.UTF_8).replace(made.profileId, "other-phone").toByteArray(),
        )
        for (draft in cases) {
            val case = CliRig()
            case.adb.statusReads.addAll(listOf(null, runningStatus(5L), made.status))
            case.adb.draft = draft
            assertThat(case.run()).isEqualTo(ExitCodes.REFUSED)
            assertThat(case.outFile.exists()).isFalse()
        }
    }

    @Test
    fun `a done status without a draft file is a read problem`() {
        val made = makeDraft()
        rig.adb.statusReads.addAll(listOf(null, runningStatus(5L), made.status))

        assertThat(rig.run()).isEqualTo(ExitCodes.DEVICE)
        assertThat(rig.err).contains("no draft file")
    }

    @Test
    fun `lint errors keep the draft but give exit code 1`() {
        rig.scriptRun(
            makeDraft {
                maps = emptyMap()
                draftSources.qdb = null
            },
        )

        assertThat(rig.run()).isEqualTo(ExitCodes.LINT_ERRORS)
        assertThat(rig.outFile.exists()).isTrue()
        assertThat(rig.err).contains("lint error:")
    }

    @Test
    fun `without maps the CLI stops before it starts the probe`() {
        assertThat(rig.run(withMaps = false)).isEqualTo(ExitCodes.USAGE)
        assertThat(rig.err).contains("No F3 maps found")
        assertThat(rig.adb.calls).isEmpty()

        val missing = CliRig()
        assertThat(missing.runArgs(listOf("--out", missing.outFile.path, "--maps", "/no/such/folder"))).isEqualTo(ExitCodes.USAGE)
        assertThat(missing.adb.calls).isEmpty()
    }

    @Test
    fun `the bundled maps are used when no map folder is given`() {
        rig.bundled = Result.success(
            listOf(LintSource("f3maps/${LintFixtures.MAP_ID}.json", LintFixtures.toJson(LintFixtures.map()))),
        )
        rig.scriptRun(makeDraft())

        assertThat(rig.run(withMaps = false)).isEqualTo(ExitCodes.OK)
    }

    @Test
    fun `bad command lines are refused with the usage text`() {
        val bad = listOf(
            listOf("--maps", "x"),
            listOf("--out"),
            listOf("--out", "a.json", "--serial", "bad serial;rm"),
            listOf("--out", "a.json", "--package", "not a package"),
            listOf("--out", "a.json", "--timeout", "0"),
            listOf("--out", "a.json", "--timeout", "many"),
            listOf("--out", "a.json", "--what"),
            emptyList(),
        )
        for (args in bad) {
            val case = CliRig()
            assertThat(case.runArgs(args)).isEqualTo(ExitCodes.USAGE)
            assertThat(case.adb.calls).isEmpty()
        }
        assertThat(CliRig().runArgs(listOf("--help"))).isEqualTo(ExitCodes.OK)
    }

    @Test
    fun `options parse with their defaults`() {
        val options = CliOptions.parse(listOf("--out", "d.json", "-s", "emulator-5554")).getOrThrow()

        assertThat(options.serial).isEqualTo("emulator-5554")
        assertThat(options.packageName).isEqualTo(CliOptions.DEFAULT_PACKAGE)
        assertThat(options.adbPath).isEqualTo("adb")
        assertThat(options.timeoutSeconds).isEqualTo(CliOptions.DEFAULT_TIMEOUT_S)
        assertThat(options.mapsDir).isNull()
    }

    @Test
    fun `the probe evidence file sits next to the profile file`() {
        assertThat(ProbeCli.evidenceFileOf(File("out/x.json")).name).isEqualTo("x.probe.json")
        assertThat(ProbeCli.evidenceFileOf(File("out/x")).name).isEqualTo("x.probe.json")
    }

    @Test
    fun `the names the CLI uses are the names of the draft service`() {
        assertThat(DeviceNames.SERVICE_CLASS).isEqualTo(ProbeDraftService::class.java.name)
        assertThat(DeviceNames.EXTRA_MODE).isEqualTo(ProbeDraftService.EXTRA_MODE)
        assertThat(DeviceNames.MODE_DRAFT).isEqualTo(ProbeDraftService.MODE_DRAFT)
        assertThat(DeviceNames.OUTPUT_DIR).isEqualTo(ProbeDraftService.OUTPUT_DIR)
        assertThat(DeviceNames.STATUS_FILE).isEqualTo(DraftOutput.STATUS_FILE)
        assertThat(DeviceNames.DRAFT_FILE).isEqualTo(DraftOutput.DRAFT_FILE)
        assertThat(DeviceNames.STATES)
            .containsExactly(DraftOutput.STATE_RUNNING, DraftOutput.STATE_DONE, DraftOutput.STATE_FAILED)
        assertThat(CliOptions.DEFAULT_PACKAGE).isEqualTo("dev.nightjar.mast")
    }

    @Test
    fun `the JSON writer escapes text and keeps key order`() {
        val parsed = JsonParser().parse("{\"b\": \"q\\\"\\\\\\n\\u0001\", \"a\": [1, true, null, {}], \"c\": []}")

        val text = CliJson.write(parsed)

        assertThat(JsonParser().parse(text)).isEqualTo(parsed)
        assertThat(text.indexOf("\"b\"")).isLessThan(text.indexOf("\"a\""))
        assertThat(text).contains("\\u0001")
    }
}

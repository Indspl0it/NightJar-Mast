package dev.nightjar.mast.dal.registry.cli

import dev.nightjar.mast.dal.registry.lint.LintFixtures
import dev.nightjar.mast.dal.registry.lint.LintSource
import dev.nightjar.mast.dal.registry.lint.ProfileLinter
import dev.nightjar.mast.dal.registry.probe.draft.DraftOutput
import dev.nightjar.mast.dal.registry.probe.draft.DraftRig
import kotlinx.coroutines.test.runTest
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files

/**
 * A scripted adb. Each call is matched by its arguments: `get-state`, `id -u`, the service start,
 * or a `cat` of the status or draft file. The status reads return the scripted texts in order and
 * then repeat the last one.
 */
internal class FakeAdb : Adb {
    var state: AdbResult = ok("device")
    var id: AdbResult = ok("0")
    var start: AdbResult = ok("Starting service: Intent { cmp=dev.nightjar.mast/... }")
    val statusReads: ArrayDeque<String?> = ArrayDeque()
    var draft: ByteArray? = null
    var notStarted: String? = null
    val calls: MutableList<List<String>> = ArrayList()
    private var lastStatus: String? = null

    override fun run(args: List<String>, timeoutMs: Long): AdbResult {
        calls += args
        notStarted?.let { return AdbResult.NotStarted(it) }
        val command = args.last()
        return when {
            args == listOf("get-state") -> state
            command == "'id -u'" -> id
            command.startsWith("'am start-foreground-service") -> start
            command.contains(DeviceNames.STATUS_FILE) -> {
                if (statusReads.isNotEmpty()) lastStatus = statusReads.removeFirst()
                lastStatus?.let { ok(it) } ?: AdbResult.Finished(0, ByteArray(0), "")
            }
            command.contains(DeviceNames.DRAFT_FILE) ->
                draft?.let { AdbResult.Finished(0, it, "") } ?: AdbResult.Finished(0, ByteArray(0), "")
            else -> AdbResult.Finished(127, ByteArray(0), "not scripted: $args")
        }
    }

    companion object {
        fun ok(text: String): AdbResult = AdbResult.Finished(0, text.toByteArray(Charsets.UTF_8), "")
    }
}

/** A clock that moves only when the CLI sleeps. */
internal class FakeWaiter : Waiter {
    var now: Long = 0L
    var sleeps: Int = 0

    override fun nowMs(): Long = now

    override fun sleep(ms: Long) {
        sleeps += 1
        now += ms
    }
}

/** One draft made by the real drafter with synthetic phone values, and its real status file. */
internal class MadeDraft(val status: String, val draft: ByteArray, val profileId: String)

internal fun makeDraft(configure: DraftRig.() -> Unit = {}): MadeDraft {
    var made: MadeDraft? = null
    runTest {
        val rig = DraftRig().apply(configure)
        val result = rig.drafter().draftProfile()
        val dir = Files.createTempDirectory("probe-out").toFile()
        val output = DraftOutput(dir)
        output.markRunning(1L)
        output.writeDone(result)
        made = MadeDraft(output.statusFile.readText(), output.draftFile.readBytes(), result.profileId)
    }
    return checkNotNull(made)
}

/** The running status text of a new run. */
internal fun runningStatus(startedAtMs: Long): String = "{\"state\": \"running\", \"started_at_ms\": $startedAtMs}\n"

/** The F3 map of the lint fixtures in a new temporary folder. */
internal fun mapsDir(): File {
    val dir = Files.createTempDirectory("f3maps").toFile()
    File(dir, "${LintFixtures.MAP_ID}.json").writeText(LintFixtures.toJson(LintFixtures.map()))
    return dir
}

/** The CLI with fakes, and the captured output. */
internal class CliRig {
    val adb = FakeAdb()
    val waiter = FakeWaiter()
    private val outBytes = ByteArrayOutputStream()
    private val errBytes = ByteArrayOutputStream()
    val outDir: File = Files.createTempDirectory("probe-cli").toFile()
    val outFile: File = File(outDir, "draft.json")
    val maps: File = mapsDir()
    var bundled: Result<List<LintSource>> = Result.success(emptyList())

    val out: String get() = outBytes.toString(Charsets.UTF_8)
    val err: String get() = errBytes.toString(Charsets.UTF_8)

    fun run(vararg extra: String, withMaps: Boolean = true): Int {
        val args = buildList {
            add("--out")
            add(outFile.path)
            if (withMaps) {
                add("--maps")
                add(maps.path)
            }
            addAll(extra)
        }
        return runArgs(args)
    }

    fun runArgs(args: List<String>): Int = ProbeCli.run(
        args,
        CliDeps(
            adb = { adb },
            waiter = waiter,
            linter = ProfileLinter(LintFixtures.contract),
            bundledMaps = { bundled },
            out = PrintStream(outBytes, true, "UTF-8"),
            err = PrintStream(errBytes, true, "UTF-8"),
        ),
    )

    /** Scripts a normal run: no old status, then running, then the done status of [made]. */
    fun scriptRun(made: MadeDraft) {
        adb.statusReads.addAll(listOf(null, runningStatus(5L), made.status))
        adb.draft = made.draft
    }
}

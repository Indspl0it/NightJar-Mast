package dev.nightjar.mast.dal.registry.cli

import dev.nightjar.mast.dal.registry.lint.JsonArray
import dev.nightjar.mast.dal.registry.lint.JsonBoolean
import dev.nightjar.mast.dal.registry.lint.JsonObject
import dev.nightjar.mast.dal.registry.lint.JsonParseException
import dev.nightjar.mast.dal.registry.lint.JsonParser
import dev.nightjar.mast.dal.registry.lint.JsonString

/** The time source and the pause of the wait loop. Tests give a fake one. */
interface Waiter {
    fun nowMs(): Long

    fun sleep(ms: Long)

    companion object {
        val SYSTEM: Waiter = object : Waiter {
            override fun nowMs(): Long = System.nanoTime() / NANOS_PER_MS

            override fun sleep(ms: Long) = Thread.sleep(ms)
        }

        private const val NANOS_PER_MS = 1_000_000L
    }
}

/** The status file of the draft service, read. */
data class DraftStatus(
    val state: String,
    val profileId: String?,
    val bridgeTrusted: Boolean?,
    val warnings: List<String>,
    val reason: String?,
)

/** Why the device part stopped. Each has the exit code of the CLI. */
sealed class DeviceProblem(val exitCode: Int, val message: String) {
    class AdbMissing(reason: String) : DeviceProblem(ExitCodes.DEVICE, "adb did not start: $reason")
    class NoDevice(state: String) : DeviceProblem(ExitCodes.DEVICE, "No phone is ready (adb state: $state).")
    class NoRoot : DeviceProblem(ExitCodes.DEVICE, "Root access through su is not available on the phone.")
    class StartFailed(detail: String) :
        DeviceProblem(ExitCodes.DEVICE, "The phone did not start the draft service: $detail")
    class AdbTimedOut(what: String) : DeviceProblem(ExitCodes.DEVICE, "adb did not answer in time ($what).")
    class DraftFailed(reason: String) : DeviceProblem(ExitCodes.REFUSED, "The phone could not make the draft: $reason")
    class Timeout(lastState: String?) : DeviceProblem(
        ExitCodes.TIMEOUT,
        "The draft did not finish in time" + (lastState?.let { " (last state: $it)." } ?: "."),
    )
    class PullFailed(detail: String) : DeviceProblem(ExitCodes.DEVICE, "The draft could not be read: $detail")
}

/** The result of the device part: the status and the draft bytes, or the problem. */
sealed interface DeviceOutcome {
    class Pulled(val status: DraftStatus, val draft: ByteArray) : DeviceOutcome

    class Stopped(val problem: DeviceProblem) : DeviceOutcome
}

/**
 * Starts the draft service of the app as root, waits for its status and pulls the draft.
 *
 * Every command on the phone is fixed text built from validated names: `id -u`, the service start
 * and two `cat` reads of the app files folder. The CLI writes nothing on the phone.
 *
 * A status file from an older run is never taken as the result: the result is a final status
 * (`done` or `failed`) that differs from the file before the start, or that follows a new
 * `running` status.
 */
class DeviceDraft(
    private val adb: Adb,
    private val packageName: String,
    private val timeoutMs: Long,
    private val waiter: Waiter = Waiter.SYSTEM,
    private val pollMs: Long = POLL_MS,
) {
    private val outputDir = "/data/user/0/$packageName/files/${DeviceNames.OUTPUT_DIR}"

    /** The commands sent to su on the phone, in order, for the record and for tests. */
    val suCommands: MutableList<String> = ArrayList()

    fun run(): DeviceOutcome {
        checkReady()?.let { return DeviceOutcome.Stopped(it) }
        val before = when (val read = readFile(DeviceNames.STATUS_FILE)) {
            is FileRead.Text -> read.text
            FileRead.Absent -> null
            is FileRead.Problem -> return DeviceOutcome.Stopped(read.problem)
        }
        start()?.let { return DeviceOutcome.Stopped(it) }
        val status = waitForResult(before)
        val final = when (status) {
            is Waited.Problem -> return DeviceOutcome.Stopped(status.problem)
            is Waited.Final -> status.status
        }
        if (final.state == DeviceNames.STATE_FAILED) {
            return DeviceOutcome.Stopped(DeviceProblem.DraftFailed(final.reason ?: "unknown"))
        }
        return when (val draft = readFile(DeviceNames.DRAFT_FILE)) {
            is FileRead.Text -> DeviceOutcome.Pulled(final, draft.bytes)
            FileRead.Absent -> DeviceOutcome.Stopped(DeviceProblem.PullFailed("the phone has no draft file"))
            is FileRead.Problem -> DeviceOutcome.Stopped(draft.problem)
        }
    }

    private fun checkReady(): DeviceProblem? {
        when (val state = adb.run(listOf("get-state"), COMMAND_TIMEOUT_MS)) {
            is AdbResult.NotStarted -> return DeviceProblem.AdbMissing(state.reason)
            AdbResult.TimedOut -> return DeviceProblem.AdbTimedOut("get-state")
            is AdbResult.Finished -> if (state.exitCode != 0 || state.text.trim() != "device") {
                return DeviceProblem.NoDevice(state.text.trim().ifEmpty { state.stderr.trim().ifEmpty { "unknown" } })
            }
        }
        return when (val id = su(ID_COMMAND)) {
            is AdbResult.NotStarted -> DeviceProblem.AdbMissing(id.reason)
            AdbResult.TimedOut -> DeviceProblem.AdbTimedOut("su")
            is AdbResult.Finished -> if (id.exitCode == 0 && id.text.trim() == "0") null else DeviceProblem.NoRoot()
        }
    }

    private fun start(): DeviceProblem? {
        val command = "am start-foreground-service -n $packageName/${DeviceNames.SERVICE_CLASS} " +
            "--es ${DeviceNames.EXTRA_MODE} ${DeviceNames.MODE_DRAFT}"
        return when (val result = su(command)) {
            is AdbResult.NotStarted -> DeviceProblem.AdbMissing(result.reason)
            AdbResult.TimedOut -> DeviceProblem.AdbTimedOut("service start")
            is AdbResult.Finished -> {
                val output = (result.text + "\n" + result.stderr).trim()
                val error = output.lineSequence().firstOrNull { it.contains("Error", ignoreCase = true) }
                when {
                    result.exitCode != 0 -> DeviceProblem.StartFailed(firstLine(output, "exit code ${result.exitCode}"))
                    error != null -> DeviceProblem.StartFailed(error.trim())
                    else -> null
                }
            }
        }
    }

    private sealed interface Waited {
        class Final(val status: DraftStatus) : Waited

        class Problem(val problem: DeviceProblem) : Waited
    }

    private fun waitForResult(before: String?): Waited {
        val deadline = waiter.nowMs() + timeoutMs
        var sawNewRun = false
        var lastState: String? = null
        while (waiter.nowMs() < deadline) {
            waiter.sleep(pollMs)
            val text = when (val read = readFile(DeviceNames.STATUS_FILE)) {
                is FileRead.Text -> read.text
                FileRead.Absent -> continue
                is FileRead.Problem -> {
                    // One slow read is not the end of the run: try again until the deadline.
                    if (read.problem is DeviceProblem.AdbTimedOut) continue
                    return Waited.Problem(read.problem)
                }
            }
            val status = parseStatus(text) ?: continue
            lastState = status.state
            val fresh = text != before
            when (status.state) {
                DeviceNames.STATE_RUNNING -> if (fresh) sawNewRun = true
                DeviceNames.STATE_DONE, DeviceNames.STATE_FAILED -> if (fresh || sawNewRun) return Waited.Final(status)
            }
        }
        return Waited.Problem(DeviceProblem.Timeout(lastState))
    }

    private sealed interface FileRead {
        class Text(val bytes: ByteArray) : FileRead {
            val text: String get() = bytes.toString(Charsets.UTF_8)
        }

        data object Absent : FileRead

        class Problem(val problem: DeviceProblem) : FileRead
    }

    private fun readFile(name: String): FileRead {
        // The error text of a missing file goes away, so a missing file reads as empty output.
        val command = "cat $outputDir/$name 2>/dev/null"
        suCommands += command
        val result = adb.run(listOf("exec-out", "su", "-c", "'$command'"), COMMAND_TIMEOUT_MS)
        return when (result) {
            is AdbResult.NotStarted -> FileRead.Problem(DeviceProblem.AdbMissing(result.reason))
            AdbResult.TimedOut -> FileRead.Problem(DeviceProblem.AdbTimedOut("read $name"))
            is AdbResult.Finished -> when {
                result.truncated -> FileRead.Problem(DeviceProblem.PullFailed("$name is too large"))
                result.exitCode != 0 || result.stdout.isEmpty() -> FileRead.Absent
                else -> FileRead.Text(result.stdout)
            }
        }
    }

    // Host-only: [command] is one of the closed read set above (id -u, the cat reads of the app
    // probe folder) or the fixed service start. The only option text in it is the package name,
    // which CliOptions checks against a strict package-name pattern (letters, digits, _ and dots).
    private fun su(command: String): AdbResult {
        suCommands += command
        return adb.run(listOf("shell", "su", "-c", "'$command'"), COMMAND_TIMEOUT_MS)
    }

    private fun firstLine(text: String, fallback: String): String =
        text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: fallback

    companion object {
        /** The pause between two status reads. */
        const val POLL_MS: Long = 500L

        /** The longest wait for one adb call. */
        const val COMMAND_TIMEOUT_MS: Long = 30_000L

        const val ID_COMMAND: String = "id -u"

        /** The status of [text], or null when it is not a status object with a known state. */
        fun parseStatus(text: String): DraftStatus? {
            val parsed = try {
                JsonParser().parse(text.toByteArray(Charsets.UTF_8))
            } catch (_: JsonParseException) {
                return null
            }
            val root = parsed as? JsonObject ?: return null
            val state = (root.members["state"] as? JsonString)?.value ?: return null
            if (state !in DeviceNames.STATES) return null
            return DraftStatus(
                state = state,
                profileId = (root.members["profile"] as? JsonString)?.value,
                bridgeTrusted = (root.members["bridge_trusted"] as? JsonBoolean)?.value,
                warnings = (root.members["warnings"] as? JsonArray)
                    ?.items?.mapNotNull { (it as? JsonString)?.value }.orEmpty(),
                reason = (root.members["reason"] as? JsonString)?.value,
            )
        }
    }
}

/**
 * Names that the draft service on the phone uses. A test checks them against the service, so a
 * rename there fails the build here.
 */
object DeviceNames {
    const val SERVICE_CLASS: String = "dev.nightjar.mast.dal.registry.probe.draft.ProbeDraftService"
    const val EXTRA_MODE: String = "mode"
    const val MODE_DRAFT: String = "draft"
    const val OUTPUT_DIR: String = "probe"
    const val STATUS_FILE: String = "draft-status.json"
    const val DRAFT_FILE: String = "draft.json"
    const val STATE_RUNNING: String = "running"
    const val STATE_DONE: String = "done"
    const val STATE_FAILED: String = "failed"
    val STATES: Set<String> = setOf(STATE_RUNNING, STATE_DONE, STATE_FAILED)
}

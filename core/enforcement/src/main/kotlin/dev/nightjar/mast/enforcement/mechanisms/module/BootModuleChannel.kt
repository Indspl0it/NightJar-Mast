package dev.nightjar.mast.enforcement.mechanisms.module

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Runs one fixed root shell script. The app binds it to the root shell of the bridge launcher. */
fun interface ModuleShell {
    /** The exit code and output of [script], or null when the root shell did not start. */
    suspend fun run(script: String): ShellRun?
}

/** The end of one root shell script. */
data class ShellRun(val exitCode: Int, val stdout: String)

/** A request that the boot module knows. */
enum class ModuleOp(val wire: String) {
    /** Reports the module state. It changes nothing. */
    STATUS("status"),

    /** Runs the restore of the module: modem settings, overlay flags, firewall chains, hook switches. */
    RESTORE("restore"),

    /**
     * Wakes the telemetry firewall watch of the module for one full check, or starts one new watch
     * when none runs. It changes no rule by itself.
     */
    FIREWALL_CHECK("firewall_check"),
}

/** The answer of the boot module to one request. */
sealed interface ModuleReply {
    /**
     * The module wrote a report.
     *
     * @property result `ok`, `refused`, `failed`, or `busy` (another bridge process held the modem; retry later).
     * @property detail a short technical text for logs.
     * @property fields the other report lines, for example the status of the module.
     */
    data class Report(val result: String, val detail: String, val fields: Map<String, String>) : ModuleReply {
        /** True when the module ran the request. */
        val ok: Boolean get() = result == RESULT_OK
    }

    /** No report: [reason] is one of the reason keys of [BootModuleChannel]. */
    data class Unavailable(val reason: String) : ModuleReply

    companion object {
        /** The result of a request that ran. */
        const val RESULT_OK: String = "ok"
    }
}

/**
 * The request channel from the app to the boot module (the module helper `lib/request.sh`).
 *
 * One request at a time: the channel writes the request file through the root shell, runs the
 * module handler, reads the report back and removes it. The script is built only from fixed text,
 * a request number and a [ModuleOp] name, so no caller text reaches the shell.
 *
 * - No root shell: [NO_ROOT]. The module is not installed: [MODULE_ABSENT]. The root manager
 *   disabled it: [MODULE_DISABLED].
 * - The handler wrote no report, or one for another request: [NO_REPORT].
 *
 * @param shell The root shell.
 * @param nextId Gives the next request number (positive).
 * @param moduleDir The module folder of the root manager.
 * @param dataDir The data folder of the module.
 */
class BootModuleChannel(
    private val shell: ModuleShell,
    private val nextId: () -> Long,
    private val moduleDir: String = MODULE_DIR,
    private val dataDir: String = DATA_DIR,
) {
    private val mutex = Mutex()

    /** Asks the module for its state. */
    suspend fun status(): ModuleReply = send(ModuleOp.STATUS)

    /** Asks the module to restore everything that NightJar changed. */
    suspend fun restore(): ModuleReply = send(ModuleOp.RESTORE)

    /** Asks the module for one telemetry firewall check, and for a new watch when none runs. */
    suspend fun firewallCheck(): ModuleReply = send(ModuleOp.FIREWALL_CHECK)

    /** Sends [op] and returns the report. */
    suspend fun send(op: ModuleOp): ModuleReply = mutex.withLock {
        val id = nextId()
        require(id > 0L) { "A request number is positive." }
        val run = try {
            shell.run(scriptOf(id, op))
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            null
        } ?: return@withLock ModuleReply.Unavailable(NO_ROOT)
        when {
            run.stdout.contains(MARK_NO_MODULE) -> ModuleReply.Unavailable(MODULE_ABSENT)
            run.stdout.contains(MARK_DISABLED) -> ModuleReply.Unavailable(MODULE_DISABLED)
            else -> parse(run.stdout, id, op)
        }
    }

    /** The script of request [id] with [op]. */
    internal fun scriptOf(id: Long, op: ModuleOp): String {
        val dir = "$dataDir/requests"
        val req = "$dir/$id.req"
        val report = "$dir/$id.report"
        return listOf(
            "m='$moduleDir'",
            "[ -f \"\$m/lib/request.sh\" ] || { echo $MARK_NO_MODULE; exit 3; }",
            "[ -f \"\$m/disable\" ] && { echo $MARK_DISABLED; exit 4; }",
            "mkdir -p '$dir' && chmod 0700 '$dir' || exit 5",
            "printf 'version=1\\nid=%s\\nop=%s\\n' '$id' '${op.wire}' > '$req' || exit 5",
            "export NJ_MODDIR=\"\$m\" NJ_DATA_DIR='$dataDir'",
            ". \"\$m/lib/request.sh\" && nj_request_run '$req'",
            "cat '$report' 2>/dev/null",
            "rm -f '$report' '$req'",
        ).joinToString("\n")
    }

    companion object {
        /** The module folder of Magisk, KernelSU and APatch. */
        const val MODULE_DIR: String = "/data/adb/modules/nightjar_mast"

        /** The data folder of the module. */
        const val DATA_DIR: String = "/data/adb/nightjar-mast"

        /** The root shell did not start or was refused. */
        const val NO_ROOT: String = "no_root"

        /** The boot module is not installed. */
        const val MODULE_ABSENT: String = "module_absent"

        /** The root manager disabled the boot module. */
        const val MODULE_DISABLED: String = "module_disabled"

        /** The module wrote no usable report. */
        const val NO_REPORT: String = "no_report"

        private const val MARK_NO_MODULE = "NJ_NO_MODULE"
        private const val MARK_DISABLED = "NJ_MODULE_DISABLED"
        private val LINE = Regex("^([a-z_]+)=(.*)$")

        /** The report of request [id] with [op] in [stdout], or [NO_REPORT]. */
        internal fun parse(stdout: String, id: Long, op: ModuleOp): ModuleReply {
            val lines = stdout.lineSequence().mapNotNull { LINE.matchEntire(it.trim()) }
                .associate { it.groupValues[1] to it.groupValues[2] }
            if (lines["version"] != "1" || lines["id"] != id.toString() || lines["op"] != op.wire) {
                return ModuleReply.Unavailable(NO_REPORT)
            }
            val result = lines["result"] ?: return ModuleReply.Unavailable(NO_REPORT)
            val fields = lines - setOf("version", "id", "op", "result", "detail")
            return ModuleReply.Report(result, lines["detail"].orEmpty(), fields)
        }
    }
}

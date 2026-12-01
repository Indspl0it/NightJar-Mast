package dev.nightjar.mast.app.wiring.restart

import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.blocksChanges
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Receives the markers of the restart actions of [RootRestartActions]: one when an action starts
 * and one when it ends, with the same transaction ID.
 */
fun interface RestartMarkers {
    /**
     * Sends one marker for the action [actionId] ([RootRestartActions.MODEM_ACTION] or
     * [RootRestartActions.PHONE_ACTION]) and the transaction [txn]. [outcome] is null for the start
     * marker and the result of the action for the end marker.
     */
    suspend fun mark(actionId: String, txn: Long, outcome: RestartOutcome?)

    companion object {
        /** Sends nothing: for tests and for a build with no event bus. */
        val NONE: RestartMarkers = RestartMarkers { _, _, _ -> }
    }
}

/**
 * The restart actions of the app, with fixed root scripts through the root shell of the bridge
 * launcher. No caller text reaches the shell: the only value in a script is the remote processor
 * folder name, and it must match `remoteproc` and one to three digits.
 *
 * Modem restart:
 * 1. A read script lists each remote processor folder and its `name`. The modem processor names
 *    come from the device profile (for example `mss`, `modem`, `mpss`); with no names there, the
 *    built-in [MODEM_NAMES] apply. The modem processor is the one whose name is one of them. When
 *    none has that exact name, one processor whose name holds one of them is used (for example
 *    `4080000.remoteproc-mss`). Two or more such processors, or none, give
 *    [RestartOutcome.NOT_FOUND].
 * 2. A start script writes "restarting" to a status file, then starts a separate root process
 *    (`setsid`) that writes `stop` and then `start` to the `state` file of the processor, and then
 *    writes the final processor state to the status file. When the first `start` fails, it tries
 *    once more after 2 seconds. The separate process ends its work also when the app stops, the
 *    shell times out or the caller is cancelled, so the modem is never left stopped by the app.
 * 3. A read script polls the status file once a second until it holds the final state. `running`
 *    gives [RestartOutcome.DONE]. Any other state, or no final state within the poll time, gives
 *    [RestartOutcome.FAILED].
 * The debug file system crash path is never used.
 *
 * Phone process restart: one script reads the process IDs of `com.android.phone`, stops them with
 * `kill` and waits up to 30 seconds until the system started a new process. The system restarts
 * the persistent phone process itself. The device profile lists no other radio service, so no
 * other service is restarted.
 *
 * While a call is active, an action does nothing and returns [RestartOutcome.CALL_ACTIVE]: a
 * restart would drop the call (the one call rule). Otherwise an action runs at once. Only one
 * action runs at a time; a second call while one runs returns [RestartOutcome.ALREADY_RUNNING] at
 * once.
 *
 * Markers: an action that runs sends a start marker to [markers] before its first script and an
 * end marker with its outcome after its last one. The detectors read them as NightJar's own
 * change, so the crash of the phone process or the modem restart that follows is not reported as
 * a fault. The start marker goes out before the phone is touched, so it always comes before the
 * crash event. A marker that cannot be sent is logged and does not stop the restart.
 *
 * @param shell the root shell of the bridge launcher.
 * @param ioDispatcher runs the blocking shell calls.
 * @param modemNames the modem processor names of the device profile, read at each restart.
 * @param calls the call context of the phone.
 * @param markers receives the start and end markers of each action that runs.
 * @param wallMs the wall clock, for the marker transaction IDs.
 */
class RootRestartActions(
    private val shell: BridgeLauncher.RootShell,
    private val ioDispatcher: CoroutineDispatcher,
    private val modemNames: () -> Set<String> = { emptySet() },
    private val calls: CallContext = CallContext.NONE,
    private val markers: RestartMarkers = RestartMarkers.NONE,
    private val wallMs: () -> Long = System::currentTimeMillis,
) : RestartActions {
    private val running = Mutex()
    private val lastTxn = AtomicLong(0L)

    override suspend fun restartModem(): RestartOutcome = guarded("modem", MODEM_ACTION) { modemRestart() }

    override suspend fun restartPhoneProcess(): RestartOutcome =
        guarded("phone process", PHONE_ACTION) { phoneRestart() }

    /**
     * Runs [action] alone, at once, between its start and end markers. The action runs in
     * [NonCancellable], so a cancelled caller cannot stop it between its stop and its start, and
     * the end marker is always sent.
     */
    private suspend fun guarded(label: String, actionId: String, action: () -> RestartOutcome): RestartOutcome {
        if (calls.blocksChanges) return RestartOutcome.CALL_ACTIVE
        if (!running.tryLock()) return RestartOutcome.ALREADY_RUNNING
        try {
            val outcome = withContext(NonCancellable + ioDispatcher) {
                val txn = nextTxn()
                mark(actionId, txn, null)
                val result = runShell(action)
                mark(actionId, txn, result)
                result
            }
            NjLog.i(TAG, "The $label restart ended: $outcome.")
            return outcome
        } finally {
            running.unlock()
        }
    }

    /** Sends one marker. A failure is logged: the restart goes on. */
    private suspend fun mark(actionId: String, txn: Long, outcome: RestartOutcome?) {
        try {
            markers.mark(actionId, txn, outcome)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "A restart marker was not sent.", e)
        }
    }

    /**
     * The next marker transaction ID: [TXN_BASE] plus the wall time in microseconds, or one more
     * than the last ID when the clock did not move or went back. Journal IDs are the wall time in
     * microseconds, far below [TXN_BASE], so a marker never closes a journal transaction.
     */
    private fun nextTxn(): Long {
        val micros = wallMs().coerceIn(0L, MAX_WALL_MS) * MICROS_PER_MS
        val base = TXN_BASE + micros
        return lastTxn.updateAndGet { previous -> if (base > previous) base else previous + 1 }
    }

    /** Runs [action]. An error of the shell counts as a failed restart, never as done. */
    private fun runShell(action: () -> RestartOutcome): RestartOutcome = try {
        action()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "A restart script failed.", e)
        RestartOutcome.FAILED
    }

    private fun modemRestart(): RestartOutcome {
        val list = shell.run(LIST_SCRIPT, LIST_TIMEOUT_MS)
        if (list.exitCode != 0) return RestartOutcome.NO_ROOT
        val names = namesOrDefault(modemNames())
        val folder = modemProcessor(list.stdout, names) ?: run {
            // Kernel names of remote processors hold no personal data; the log shows why no single one matched.
            val seen = list.stdout.lineSequence().map { it.trim().take(MAX_LOG_LINE) }.filter { it.isNotEmpty() }
                .take(MAX_PROCESSORS * 3).joinToString("; ")
            NjLog.w(TAG, "No single modem processor matched $names in: ${seen.ifEmpty { "(nothing listed)" }}")
            return RestartOutcome.NOT_FOUND
        }
        val start = shell.run(modemStartScript(folder), START_TIMEOUT_MS)
        if (start.exitCode != 0 || !start.stdout.lines().any { it.trim() == STARTED_MARK }) {
            // The status file could not be written or the separate process did not start. The
            // processor is not touched before both have worked.
            return if (start.exitCode == SHELL_NOT_STARTED) RestartOutcome.NO_ROOT else RestartOutcome.FAILED
        }
        val poll = shell.run(POLL_SCRIPT, POLL_TIMEOUT_MS)
        return when (pollResult(poll)) {
            RUNNING_STATE -> RestartOutcome.DONE
            else -> RestartOutcome.FAILED
        }
    }

    private fun phoneRestart(): RestartOutcome {
        val result = shell.run(PHONE_SCRIPT, PHONE_TIMEOUT_MS)
        val mark = result.stdout.lines().map { it.trim() }.lastOrNull { it in PHONE_MARKS }
        return when {
            result.exitCode == 0 && mark == PHONE_RESTARTED -> RestartOutcome.DONE
            mark == PHONE_NONE -> RestartOutcome.NOT_FOUND
            mark == PHONE_WAITING || mark == PHONE_KILL_FAILED -> RestartOutcome.FAILED
            // No mark: the shell did not start, timed out or the root manager refused it.
            else -> RestartOutcome.NO_ROOT
        }
    }

    companion object {
        private const val TAG: String = "RestartActions"

        /** The feature ID of the restart markers. */
        const val MARKER_FEATURE: String = "restart"

        /** The action ID of the modem restart markers. */
        const val MODEM_ACTION: String = "restart_modem"

        /** The action ID of the phone process restart markers. */
        const val PHONE_ACTION: String = "restart_phone_process"

        /** The lowest marker transaction ID: 2 to the power 62. */
        const val TXN_BASE: Long = 1L shl 62

        private const val MICROS_PER_MS: Long = 1_000L

        /** The highest wall time that keeps [TXN_BASE] plus the microseconds below the Long limit. */
        private const val MAX_WALL_MS: Long = (Long.MAX_VALUE - TXN_BASE) / MICROS_PER_MS / 2

        private const val SHELL_NOT_STARTED: Int = -1

        /** The folder of the remote processors. */
        const val REMOTEPROC_DIR: String = "/sys/class/remoteproc"

        /** The status file of the modem restart, in the private root folder of the app. */
        const val STATUS_FILE: String = "${BridgeLauncher.DATA_DIR}/modem-restart.status"

        /** The names of the modem processor when the device profile gives none. */
        val MODEM_NAMES: Set<String> = setOf("modem", "mpss", "mss")

        /** [names] in lower case without blanks, or [MODEM_NAMES] when none is left. */
        fun namesOrDefault(names: Set<String>): Set<String> =
            names.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet().ifEmpty { MODEM_NAMES }

        /** The longest list of remote processors that is read. A phone has far fewer. */
        const val MAX_PROCESSORS: Int = 64

        private const val MAX_LOG_LINE: Int = 80

        /** The poll time of the modem state, in seconds. A modem boot takes some seconds. */
        const val POLL_SECONDS: Int = 90

        private const val STARTED_MARK = "started"
        private const val RESTARTING_STATE = "restarting"
        private const val RUNNING_STATE = "running"

        private const val PHONE_RESTARTED = "restarted"
        private const val PHONE_NONE = "none"
        private const val PHONE_KILL_FAILED = "kill_failed"
        private const val PHONE_WAITING = "waiting"
        private val PHONE_MARKS = setOf(PHONE_RESTARTED, PHONE_NONE, PHONE_KILL_FAILED, PHONE_WAITING)

        private const val LIST_TIMEOUT_MS = 20_000L
        private const val START_TIMEOUT_MS = 20_000L
        private const val POLL_TIMEOUT_MS = (POLL_SECONDS + 15) * 1_000L
        private const val PHONE_TIMEOUT_MS = 50_000L

        private val FOLDER = Regex("remoteproc[0-9]{1,3}")

        /**
         * Prints, for each processor that has a `state` file, the folder name, one space and the
         * processor name; then, when the kernel gives them, a line `folder @firmware <file name>` and
         * a line `folder @device <device folder name>`. The names of a phone differ: one has `modem`,
         * another `4080000.remoteproc-mss`, so the firmware and device names also identify the modem.
         */
        const val LIST_SCRIPT: String =
            "for d in $REMOTEPROC_DIR/remoteproc*; do\n" +
                "  [ -e \"\$d/state\" ] || continue\n" +
                "  n=\${d##*/}\n" +
                "  echo \"\$n \$(cat \"\$d/name\" 2>/dev/null)\"\n" +
                "  f=\$(cat \"\$d/firmware\" 2>/dev/null)\n" +
                "  if [ -n \"\$f\" ]; then echo \"\$n @firmware \$f\"; fi\n" +
                "  l=\$(readlink \"\$d/device\" 2>/dev/null)\n" +
                "  if [ -n \"\$l\" ]; then echo \"\$n @device \${l##*/}\"; fi\n" +
                "done\n" +
                "exit 0\n"

        /**
         * Polls [STATUS_FILE] until it holds the final processor state, then prints it. Prints
         * [RESTARTING_STATE] when the poll time ends first.
         */
        const val POLL_SCRIPT: String =
            "i=0\n" +
                "while [ \$i -lt $POLL_SECONDS ]; do\n" +
                "  s=\$(cat $STATUS_FILE 2>/dev/null)\n" +
                "  if [ -n \"\$s\" ] && [ \"\$s\" != $RESTARTING_STATE ]; then echo \"\$s\"; exit 0; fi\n" +
                "  sleep 1\n" +
                "  i=\$((i+1))\n" +
                "done\n" +
                "echo $RESTARTING_STATE\n" +
                "exit 0\n"

        /**
         * Stops the phone process and waits until the system started a new one. Prints one mark:
         * [PHONE_RESTARTED], [PHONE_NONE] (no process), [PHONE_KILL_FAILED] or [PHONE_WAITING].
         */
        const val PHONE_SCRIPT: String =
            "old=\$(pidof com.android.phone)\n" +
                "if [ -z \"\$old\" ]; then echo $PHONE_NONE; exit 3; fi\n" +
                "kill \$old || { echo $PHONE_KILL_FAILED; exit 4; }\n" +
                "i=0\n" +
                "while [ \$i -lt 30 ]; do\n" +
                "  sleep 1\n" +
                "  new=\$(pidof com.android.phone)\n" +
                "  if [ -n \"\$new\" ] && [ \"\$new\" != \"\$old\" ]; then echo $PHONE_RESTARTED; exit 0; fi\n" +
                "  i=\$((i+1))\n" +
                "done\n" +
                "echo $PHONE_WAITING\n" +
                "exit 5\n"

        /**
         * The folder name of the modem processor in the output of [LIST_SCRIPT], or null when
         * there is no single modem processor. [names] are the modem processor names. A processor
         * is known by its name, its firmware name and its device folder name. Lines that do not
         * have the form "folder name" or "folder @kind name" are skipped. At most [MAX_PROCESSORS]
         * processors are read.
         *
         * The match goes in steps, and a step that finds exactly one processor ends the search:
         * 1. a processor whose own name is one of [names];
         * 2. a processor whose firmware or device name is one of [names];
         * 3. a processor whose own name holds one of [names];
         * 4. a processor whose firmware or device name holds one of [names].
         * A step with two or more processors gives null: it is not sure which one is the modem.
         */
        fun modemProcessor(listing: String, names: Set<String> = MODEM_NAMES): String? {
            val own = LinkedHashMap<String, String>()
            val extra = LinkedHashMap<String, MutableList<String>>()
            for (raw in listing.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }) {
                val folder = raw.substringBefore(' ')
                if (!FOLDER.matches(folder)) continue
                val rest = raw.substringAfter(' ', missingDelimiterValue = "").trim()
                if (rest.startsWith("@")) {
                    val kind = rest.substringBefore(' ')
                    val value = rest.substringAfter(' ', missingDelimiterValue = "").trim().lowercase()
                    if ((kind == "@firmware" || kind == "@device") && value.isNotEmpty() &&
                        (own.size < MAX_PROCESSORS || folder in own || folder in extra)
                    ) {
                        extra.getOrPut(folder) { ArrayList() } += value
                    }
                } else if (rest.isNotEmpty() && (own.size < MAX_PROCESSORS || folder in own)) {
                    own.putIfAbsent(folder, rest.lowercase())
                }
            }
            val folders = (own.keys + extra.keys).distinct().take(MAX_PROCESSORS)
            val steps: List<(String) -> Boolean> = listOf(
                { f -> own[f] in names },
                { f -> extra[f].orEmpty().any { it in names } },
                { f -> own[f]?.let { n -> names.any { n.contains(it) } } == true },
                { f -> extra[f].orEmpty().any { v -> names.any { v.contains(it) } } },
            )
            for (step in steps) {
                val found = folders.filter(step)
                if (found.size == 1) return found.single()
                if (found.size > 1) return null
            }
            return null
        }

        /**
         * The start script for the processor folder [folder]. It refuses any folder name that is
         * not `remoteproc` and one to three digits.
         */
        fun modemStartScript(folder: String): String {
            require(FOLDER.matches(folder)) { "Not a remote processor folder: $folder" }
            val state = "$REMOTEPROC_DIR/$folder/state"
            val work = "echo stop > $state; " +
                "echo start > $state || { sleep 2; echo start > $state; }; " +
                "cat $state > $STATUS_FILE"
            return "mkdir -p ${BridgeLauncher.DATA_DIR} || exit 6\n" +
                "echo $RESTARTING_STATE > $STATUS_FILE || exit 7\n" +
                "setsid sh -c '$work' </dev/null >/dev/null 2>&1 &\n" +
                "echo $STARTED_MARK\n" +
                "exit 0\n"
        }

        /** The final processor state that [POLL_SCRIPT] printed, or null when the poll failed. */
        fun pollResult(result: BridgeLauncher.ShellResult): String? {
            if (result.exitCode != 0) return null
            return result.stdout.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }
        }
    }
}

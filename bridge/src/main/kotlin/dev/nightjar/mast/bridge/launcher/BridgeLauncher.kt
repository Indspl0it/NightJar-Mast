package dev.nightjar.mast.bridge.launcher

import dev.nightjar.mast.bridge.module.RootModuleFiles
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** The root provider found on the phone. */
public enum class RootProvider { Magisk, KernelSu, APatch, Unknown }

/** The end of one [BridgeLauncher.ensureRunning] call. */
public sealed interface LaunchResult {
    /** A bridge with the expected binary already answered. No second instance was started. */
    public data class AlreadyRunning(val provider: RootProvider) : LaunchResult

    /** The bridge was installed or was current, and it now answers. [updated] is true after a new binary. */
    public data class Started(val provider: RootProvider, val updated: Boolean) : LaunchResult

    /** Root is denied or missing. The app goes framework-only with the degraded banner. */
    public data object RootUnavailable : LaunchResult

    /** This build has no bridge binary (a debug build without the native step). */
    public data object NotBuilt : LaunchResult

    /** The binary in the APK does not match the sha256 in BuildConfig. Nothing was installed. */
    public data object PackagedHashMismatch : LaunchResult

    /** The install step failed, or the installed copy did not match after the copy. */
    public data class InstallFailed(val reason: String) : LaunchResult

    /** The bridge was started but did not answer in time. */
    public data object StartTimedOut : LaunchResult
}

/** Asks the running bridge whether it is there: connect and `Hello`. */
public fun interface BridgeProbe {
    public fun isAlive(): Boolean
}

/** Asks the running bridge to stop through the IPC `Shutdown` request. Returns true when it was sent. */
public fun interface BridgeStopper {
    public fun requestShutdown(): Boolean
}

/** Receives the detected root provider, for the provider matrix and Health. */
public fun interface ProviderRecorder {
    public fun record(provider: RootProvider, versionText: String)
}

/**
 * Starts the bridge with root from the app, and keeps it current.
 *
 * Every root command is a fixed script built here from constants and checked values: the
 * install folder, the binary name, a validated native library path, a hex sha256 and the numeric
 * app uid. No other text reaches the shell. This is the only class allowed to run a process.
 *
 * Call [ensureRunning] off the main thread: it blocks while root commands run.
 */
public class BridgeLauncher(
    private val shell: RootShell,
    private val nativeLibraryDir: File,
    private val expectedSha256: String,
    private val appUid: Int,
    private val probe: BridgeProbe,
    private val stopper: BridgeStopper,
    private val recorder: ProviderRecorder = ProviderRecorder { _, _ -> },
    /**
     * Blocks until the app has a live connection to the bridge, or the time in milliseconds is
     * over, and tells which. It waits for an event (the connection state of the client), never in
     * a loop. The default has no event source and answers false at once.
     */
    private val awaitAlive: (Long) -> Boolean = { false },
    /** Called once after the start script ran, so the client can connect without a timer. */
    private val onStarted: () -> Unit = {},
    /** The path of the packaged binary as the root shell sees it. Tests on a non-Android host map it. */
    private val shellPath: (File) -> String = { it.absolutePath },
    /**
     * The SHA-256 digest of the installed app's signing certificate, 64 lowercase hex digits, or
     * null to keep the pin built into the bridge. The app reads it from the installed package.
     */
    private val certPin: String? = null,
    /**
     * Starts the daemon with its standard output on a pipe that this class reads. The daemon writes
     * one ready line ([READY_LINE]) after its socket is bound, so the launcher connects on that
     * event and not on a guess. Null (or a shell that does not start) keeps the old start without a
     * ready line: the connection event of the client then ends the wait.
     */
    private val startShell: RootStreamShell? = null,
    /** How long to wait for the ready line. The one start timeout. Tests use a short value. */
    private val readyWaitMs: Long = START_WAIT_MS,
) {

    /** Runs one root script. The real one pipes the script into `su`; tests use a fake. */
    public interface RootShell {
        public fun run(script: String, timeoutMs: Long): ShellResult
    }

    /** The exit code and standard output of one script. A code of -1 means the shell did not start. */
    public data class ShellResult(val exitCode: Int, val stdout: String)

    /**
     * The output of one long-lived root script, read line by line. [close] ends the root process;
     * a [readLine] that waits in another thread then returns null.
     */
    public interface RootStream : java.io.Closeable {
        /** The next line of the output, or null at its end. It waits for the line. */
        public fun readLine(): String?
    }

    /** Starts long-lived root scripts. The real one pipes the script into `su`; tests use a fake. */
    public fun interface RootStreamShell {
        /** The output stream of [script], or null when the root shell does not start. */
        public fun open(script: String): RootStream?
    }

    /**
     * A long-lived root process with both standard streams: the caller writes to [input] and reads
     * from [output]. The standard error of `su` is read and dropped, so a full pipe can never stop
     * the process. [destroy] ends the process; a read that waits in another thread then ends.
     */
    public interface RootDuplex {
        /** The standard input of the process. */
        public val input: java.io.OutputStream

        /** The standard output of the process. */
        public val output: java.io.InputStream

        /** True while the process runs. */
        public fun isAlive(): Boolean

        /** Ends the process and closes its streams. It never throws. */
        public fun destroy()
    }

    /** Starts long-lived root processes with both streams. The real one pipes into `su`. */
    public fun interface RootDuplexShell {
        /**
         * Writes [script] to a new `su` and gives the process, or null when the root shell does not
         * start. The script should end with an `exec` of the long-running command, so the command
         * gets the rest of the standard input and no shell stays in between.
         */
        public fun openDuplex(script: String): RootDuplex?
    }

    /** Makes sure one current bridge runs. Safe to call at every app start. */
    public fun ensureRunning(): LaunchResult {
        if (expectedSha256.isEmpty()) return LaunchResult.NotBuilt
        require(certPin == null || SHA256.matches(certPin)) { "The certificate pin is not 64 lowercase hex digits." }
        require(SHA256.matches(expectedSha256)) { "The expected sha256 is not 64 lowercase hex digits." }
        val source = File(nativeLibraryDir, LIBRARY_NAME)
        if (!source.isFile || sha256(source) != expectedSha256) return LaunchResult.PackagedHashMismatch
        val sourcePath = shellPath(source)
        if (!isSafePath(sourcePath)) return LaunchResult.InstallFailed("unsafe library path")

        val id = shell.run(SCRIPT_ID, SHORT_TIMEOUT_MS)
        if (id.exitCode != 0 || id.stdout.trim() != "0") return LaunchResult.RootUnavailable
        val provider = detectProvider()

        val installed = installedSha256()
        val current = installed == expectedSha256
        // The daemon reads the app files (pin, uid) at start, so a daemon that runs with
        // other values (an older or other-signed app) must restart after the files are written.
        val stale = appFiles().filter { (path, value) -> readAppFile(path) != value }
        if (current && stale.isEmpty() && probe.isAlive()) return LaunchResult.AlreadyRunning(provider)

        for ((path, value) in stale) {
            if (shell.run(appFileScript(path, value), SHORT_TIMEOUT_MS).exitCode != 0 || readAppFile(path) != value) {
                return LaunchResult.InstallFailed("app file not written")
            }
        }
        // The new file goes in first, through a partial file and one atomic move, so every later
        // start (this one, the next boot of the module) finds the new file. The running old
        // process keeps its old file until it ends.
        if (!current) {
            val install = shell.run(installScript(sourcePath, expectedSha256), INSTALL_TIMEOUT_MS)
            if (install.exitCode != 0) return LaunchResult.InstallFailed(installReason(install.exitCode))
            if (installedSha256() != expectedSha256) return LaunchResult.InstallFailed("installed copy does not match")
        }
        // A daemon that does not answer but holds the lock (an old build, or one that refuses
        // this app after a reinstall) is stopped too: a new daemon would only exit at once.
        if (probe.isAlive() || processRunning()) stopOld()

        val ready = startDaemon()
        onStarted()
        val alive = if (ready == DaemonStart.EXITED) probe.isAlive() else waitAlive()
        return if (alive) LaunchResult.Started(provider, updated = !current) else LaunchResult.StartTimedOut
    }

    /**
     * Keeps the installed bridge current. Call it once at app start, before the first client
     * connection; it blocks while root commands run.
     *
     * The boot module starts the bridge at boot and never starts it again, and the app does not
     * start a module-owned bridge, so without this call an app update that carries a new bridge
     * takes effect only at the next boot. Without the boot module, the same check runs before the
     * first connection, so the client never connects to the old bridge that the check replaces. The check is by content: the sha256 of the installed file
     * against the packaged one, never a version name or code (a rebuild keeps both).
     *
     * - The installed file is current and the app files hold this app's values: nothing changes
     *   ([LaunchResult.AlreadyRunning]), also when the module has not started the bridge yet.
     * - Otherwise the app files and the new binary go in first, through a partial file and one atomic
     *   move. A running old bridge is then asked to stop over IPC and, when it does not, stopped
     *   with SIGTERM: both are its normal shutdown, which puts the original DIAG log mask back. Only
     *   a process that ignores both is killed.
     * - The bridge starts again through the module's own supervisor ([moduleStartScript]), at the
     *   module level, so the module keeps owning it. When the module start script cannot run (the
     *   module is gone or disabled), the app starts the bridge itself so it never stays down.
     */
    public fun refreshModuleBridge(): LaunchResult {
        if (expectedSha256.isEmpty()) return LaunchResult.NotBuilt
        require(certPin == null || SHA256.matches(certPin)) { "The certificate pin is not 64 lowercase hex digits." }
        require(SHA256.matches(expectedSha256)) { "The expected sha256 is not 64 lowercase hex digits." }
        val source = File(nativeLibraryDir, LIBRARY_NAME)
        if (!source.isFile || sha256(source) != expectedSha256) return LaunchResult.PackagedHashMismatch
        val sourcePath = shellPath(source)
        if (!isSafePath(sourcePath)) return LaunchResult.InstallFailed("unsafe library path")

        val id = shell.run(SCRIPT_ID, SHORT_TIMEOUT_MS)
        if (id.exitCode != 0 || id.stdout.trim() != "0") return LaunchResult.RootUnavailable
        val provider = detectProvider()

        val current = installedSha256() == expectedSha256
        val stale = appFiles().filter { (path, value) -> readAppFile(path) != value }
        if (current && stale.isEmpty()) return LaunchResult.AlreadyRunning(provider)

        for ((path, value) in stale) {
            if (shell.run(appFileScript(path, value), SHORT_TIMEOUT_MS).exitCode != 0 || readAppFile(path) != value) {
                return LaunchResult.InstallFailed("app file not written")
            }
        }
        if (!current) {
            val install = shell.run(installScript(sourcePath, expectedSha256), INSTALL_TIMEOUT_MS)
            if (install.exitCode != 0) return LaunchResult.InstallFailed(installReason(install.exitCode))
            if (installedSha256() != expectedSha256) return LaunchResult.InstallFailed("installed copy does not match")
        }
        if (probe.isAlive() || processRunning()) stopOld()

        val module = shell.run(moduleStartScript(), SHORT_TIMEOUT_MS)
        val alive = if (module.exitCode == 0) {
            onStarted()
            waitAlive()
        } else {
            val ready = startDaemon()
            onStarted()
            if (ready == DaemonStart.EXITED) probe.isAlive() else waitAlive()
        }
        return if (alive) LaunchResult.Started(provider, updated = !current) else LaunchResult.StartTimedOut
    }

    /** How the start ended, seen from the ready pipe of the daemon. */
    private enum class DaemonStart {
        /** The daemon wrote its ready line: its socket is bound. */
        READY,

        /** The daemon closed its output before the ready line: it exited, for example on a held lock. */
        EXITED,

        /** No ready line came within the start wait. An older daemon writes none. */
        SILENT,

        /** No ready pipe: the daemon started with its output dropped. */
        NO_PIPE,
    }

    /**
     * Starts the daemon and waits for its ready line, an event, with one start timeout. The pipe is
     * closed after the line, so the daemon never writes to it again.
     */
    private fun startDaemon(): DaemonStart {
        val stream = startShell?.open(startScriptWithReadyPipe(appUid))
        if (stream == null) {
            shell.run(startScript(appUid), SHORT_TIMEOUT_MS)
            return DaemonStart.NO_PIPE
        }
        val result = java.util.concurrent.atomic.AtomicReference(DaemonStart.SILENT)
        val closedByUs = java.util.concurrent.atomic.AtomicBoolean(false)
        val reader = Thread(
            {
                var lines = 0
                while (lines < MAX_READY_LINES) {
                    val line = try {
                        stream.readLine()
                    } catch (e: java.io.IOException) {
                        null
                    }
                    if (line == null) {
                        if (!closedByUs.get()) result.set(DaemonStart.EXITED)
                        return@Thread
                    }
                    if (line.trim() == READY_LINE) {
                        result.set(DaemonStart.READY)
                        return@Thread
                    }
                    lines += 1
                }
            },
            "bridge-ready",
        )
        reader.isDaemon = true
        reader.start()
        try {
            // The one start timeout. The thread ends at the ready line, at the end of the output,
            // or when the stream is closed below.
            reader.join(readyWaitMs)
        } finally {
            closedByUs.set(true)
            try {
                stream.close()
            } catch (e: java.io.IOException) {
                // The root process is gone already.
            }
        }
        reader.join(CLOSE_JOIN_MS)
        return result.get()
    }

    /** Detects Magisk, KernelSU or APatch and records it. */
    internal fun detectProvider(): RootProvider {
        for ((provider, script) in PROVIDER_SCRIPTS) {
            val result = shell.run(script, SHORT_TIMEOUT_MS)
            if (result.exitCode == 0 && result.stdout.isNotBlank()) {
                recorder.record(provider, result.stdout.trim().take(MAX_VERSION_CHARS))
                return provider
            }
        }
        recorder.record(RootProvider.Unknown, "")
        return RootProvider.Unknown
    }

    private fun installedSha256(): String? {
        val result = shell.run(SCRIPT_INSTALLED_HASH, SHORT_TIMEOUT_MS)
        if (result.exitCode != 0) return null
        val hex = result.stdout.trim().substringBefore(' ').lowercase()
        return hex.takeIf { SHA256.matches(it) }
    }

    /** The files that tell the daemon about the installed app: path and wanted content. */
    private fun appFiles(): List<Pair<String, String>> =
        listOfNotNull(
            certPin?.let { PIN_PATH to it },
            // The uid that the daemon started for. A reinstall gives the app a new uid, so a
            // different value here is stale and the daemon restarts with the new one.
            (UID_PATH to appUid.toString()).takeIf { appUid in 0..MAX_UID },
        )

    private fun readAppFile(path: String): String? {
        val result = shell.run(readAppFileScript(path), SHORT_TIMEOUT_MS)
        if (result.exitCode != 0) return null
        val text = result.stdout.trim().lowercase()
        return text.takeIf { appFileValueFits(path, it) }
    }

    /**
     * Asks the old daemon to stop, and stops its process when it does not. The request goes over
     * the app session, which an old daemon with another pin refuses. A request that does not go
     * out (no session yet: the start-up check runs before the first connection) or that the daemon
     * refuses goes straight to SIGTERM, the daemon's normal shutdown, without a wait for an exit
     * that nothing asked for.
     */
    private fun stopOld() {
        if (stopper.requestShutdown() && waitGone()) return
        shell.run(SCRIPT_KILL, SHORT_TIMEOUT_MS)
        waitGone()
    }

    /**
     * Waits until the old daemon has exited. The socket closes before the process ends, and a new
     * daemon that starts while the old process still holds the instance lock stops at once. So
     * the wait covers the process, not only the socket. The root script blocks on the instance
     * lock: the kernel releases it when the old process exits, so no loop checks the process.
     */
    private fun waitGone(): Boolean {
        shell.run(SCRIPT_WAIT_RELEASE, STOP_WAIT_MS + SHORT_TIMEOUT_MS)
        return !probe.isAlive() && !processRunning()
    }

    /** True while a bridge process exists. A shell that does not start counts as no process. */
    private fun processRunning(): Boolean = shell.run(SCRIPT_PIDOF, SHORT_TIMEOUT_MS).stdout.isNotBlank()

    /** Waits for the connection event of the client. One check first, in case the bridge is up already. */
    private fun waitAlive(): Boolean = probe.isAlive() || awaitAlive(START_WAIT_MS)

    /**
     * The real shell: starts `su`, writes the script on its standard input and reads the output.
     *
     * [open] keeps the root process running and gives its output line by line. Lines longer than
     * [MAX_STREAM_LINE_CHARS] are cut. A script for [open] should start its long-running command
     * with `exec`, so that no shell stays between `su` and the command: after [RootStream.close]
     * the command then ends at its next write (a broken pipe).
     */
    public class SuShell : RootShell, RootStreamShell, RootDuplexShell {
        override fun openDuplex(script: String): RootDuplex? {
            val process = try {
                ProcessBuilder(SU_BINARY).start()
            } catch (e: IOException) {
                return null
            }
            return try {
                // Not closed: after the exec in the script, the command reads the rest of it.
                process.outputStream.write(script.toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
                val drain = Thread {
                    try {
                        val dropped = ByteArray(ERROR_BUFFER_BYTES)
                        process.errorStream.use { err ->
                            while (err.read(dropped) >= 0) {
                                // Dropped: nothing reads the error text.
                            }
                        }
                    } catch (_: IOException) {
                        // The process ended.
                    }
                }
                drain.isDaemon = true
                drain.start()
                ProcessDuplex(process)
            } catch (e: IOException) {
                process.destroyForcibly()
                null
            }
        }

        private class ProcessDuplex(private val process: Process) : RootDuplex {
            override val input: java.io.OutputStream = process.outputStream
            override val output: java.io.InputStream = process.inputStream

            override fun isAlive(): Boolean = process.isAlive

            override fun destroy() {
                process.destroyForcibly()
                try {
                    input.close()
                } catch (_: IOException) {
                    // Already closed.
                }
                try {
                    output.close()
                } catch (_: IOException) {
                    // Already closed.
                }
            }
        }

        override fun open(script: String): RootStream? {
            val process = try {
                ProcessBuilder(SU_BINARY).redirectErrorStream(true).start()
            } catch (e: IOException) {
                return null
            }
            return try {
                process.outputStream.bufferedWriter().use { it.write(script) }
                ProcessStream(process)
            } catch (e: IOException) {
                process.destroyForcibly()
                null
            }
        }

        private class ProcessStream(private val process: Process) : RootStream {
            private val reader = process.inputStream.bufferedReader()

            override fun readLine(): String? = try {
                reader.readLine()?.take(MAX_STREAM_LINE_CHARS)
            } catch (e: IOException) {
                // close() from another thread ends the stream.
                null
            }

            override fun close() {
                process.destroyForcibly()
                try {
                    reader.close()
                } catch (_: IOException) {
                    // The process is gone; nothing more to read.
                }
            }
        }

        override fun run(script: String, timeoutMs: Long): ShellResult {
            val process = try {
                ProcessBuilder(SU_BINARY).redirectErrorStream(true).start()
            } catch (e: IOException) {
                return ShellResult(-1, "")
            }
            return try {
                process.outputStream.bufferedWriter().use { it.write(script) }
                val output = StringBuffer()
                val drain = Thread {
                    try {
                        process.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { if (output.length < MAX_OUTPUT_CHARS) output.append(it).append('\n') }
                        }
                    } catch (_: IOException) {
                        // The timeout path closed the stream. The caller already returns a failure.
                    }
                }
                drain.start()
                if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    drain.join(DRAIN_JOIN_MS)
                    return ShellResult(-1, "")
                }
                drain.join(DRAIN_JOIN_MS)
                ShellResult(process.exitValue(), output.toString())
            } catch (e: IOException) {
                process.destroyForcibly()
                ShellResult(-1, "")
            }
        }
    }

    public companion object {
        /** The bridge binary inside the APK native library folder. */
        public const val LIBRARY_NAME: String = "libnjbridge.so"

        /** The private folder that holds the installed bridge. The boot module uses the same one. */
        public const val DATA_DIR: String = "/data/adb/nightjar-mast"
        public const val BRIDGE_PATH: String = "$DATA_DIR/bin/nightjar-mast-bridge"

        /** The file name that earlier builds used. A process with this path is stopped once. */
        internal const val LEGACY_BRIDGE_PATH: String = "$DATA_DIR/bin/nightjar-bridge"

        /**
         * The command line start of a bridge process, as an extended expression for `pgrep -f`
         * and `pkill -f`. Only the exact installed paths match (the current one and the one of
         * earlier builds), never a bare name, so no other program or other NightJar app is hit.
         */
        internal const val BRIDGE_PROCESS_PATTERN: String =
            "^$DATA_DIR/bin/nightjar(-mast)?-bridge( |\$)"

        internal const val SHORT_TIMEOUT_MS = 10_000L
        internal const val INSTALL_TIMEOUT_MS = 30_000L
        internal const val START_WAIT_MS = 5_000L

        /** The one line that the daemon writes to its standard output after its socket is bound. */
        public const val READY_LINE: String = "NJ_BRIDGE_READY"

        /** The most output lines read before the ready line. Anything else is ignored. */
        private const val MAX_READY_LINES = 64

        /** How long to wait for the reader thread after the stream is closed. */
        private const val CLOSE_JOIN_MS = 1_000L
        internal const val STOP_WAIT_MS = 5_000L
        private const val MAX_VERSION_CHARS = 64
        private const val MAX_OUTPUT_CHARS = 16_384

        /** The longest line that [SuShell.open] gives; a longer line is cut. */
        public const val MAX_STREAM_LINE_CHARS: Int = 4_096
        private const val DRAIN_JOIN_MS = 1_000L
        private const val SU_BINARY = "su"
        private const val ERROR_BUFFER_BYTES = 512

        /** Exit codes of the install script. */
        internal const val INSTALL_COPY_FAILED = 10
        internal const val INSTALL_HASH_FAILED = 11
        internal const val INSTALL_MOVE_FAILED = 12

        private val SHA256 = Regex("[0-9a-f]{64}")

        private const val MAX_UID = 99_999

        /** A one-line command that is safe inside single quotes: no quote, no line break. */
        private val QUOTABLE_COMMAND = Regex("[^'\\r\\n]{1,512}")

        /**
         * The root shell script that runs [command] as [uid]. A root shell runs some service calls
         * as another uid (for example the phone uid, for a getter that checks the caller package).
         * This class is the only place that names the su command, so the uid switch is here.
         *
         * @throws IllegalArgumentException when [uid] is not a valid uid or [command] is not one
         *   line without single quotes.
         */
        public fun scriptAsUid(uid: Int, command: String): String {
            require(uid in 0..MAX_UID) { "Not a valid uid." }
            require(QUOTABLE_COMMAND.matches(command)) { "The command must be one line without single quotes." }
            return "$SU_BINARY $uid -c '$command'\n"
        }

        /** A native library path: absolute, plain characters only, no `..`. */
        private val SAFE_PATH = Regex("/(?:[A-Za-z0-9._=~+-]+/)*[A-Za-z0-9._=~+-]+")

        internal const val SCRIPT_ID = "id -u\n"
        /** Prints the process IDs of running bridge daemons, nothing when none runs. */
        internal const val SCRIPT_PIDOF = "pgrep -f '$BRIDGE_PROCESS_PATTERN'\n"
        internal const val SCRIPT_INSTALLED_HASH = "[ -f $BRIDGE_PATH ] && sha256sum < $BRIDGE_PATH\n"

        /** The pin file that the daemon reads at start, in its state folder. */
        public const val PIN_PATH: String = "$DATA_DIR/app.pin"

        /** The uid that the daemon was started for, in its state folder. */
        public const val UID_PATH: String = "$DATA_DIR/app.uid"

        private val APP_FILES = setOf(PIN_PATH, UID_PATH)

        private val DIGITS = Regex("[0-9]{1,5}")

        /** True when [value] has the shape that the file [path] holds: a uid, or a 64 digit hex digest. */
        private fun appFileValueFits(path: String, value: String): Boolean =
            if (path == UID_PATH) DIGITS.matches(value) else SHA256.matches(value)

        internal fun readAppFileScript(path: String): String {
            require(path in APP_FILES) { "Not an app file." }
            return "[ -f $path ] && cat $path\n"
        }

        /** The lock file of the daemon. The daemon holds an exclusive lock on it while it runs. */
        internal const val LOCK_PATH: String = "$DATA_DIR/run/bridge.lock"

        /**
         * Blocks until the daemon releases its instance lock, which the kernel does when the
         * process exits, for at most 5 s. A missing lock file means no daemon runs.
         */
        internal val SCRIPT_WAIT_RELEASE: String = """
            |[ -e $LOCK_PATH ] || exit 0
            |timeout 5 flock -x $LOCK_PATH true
            |exit 0
            |""".trimMargin()

        /**
         * Stops the daemon process by its exact path: first a normal stop, then a forced one after
         * 5 s. A bare process name is never used.
         */
        internal val SCRIPT_KILL: String = """
            |pkill -TERM -f '$BRIDGE_PROCESS_PATTERN'
            |[ -e $LOCK_PATH ] && timeout 5 flock -x $LOCK_PATH true
            |pkill -KILL -f '$BRIDGE_PROCESS_PATTERN'
            |exit 0
            |""".trimMargin()

        /** The folder of the active boot module. */
        internal const val MODULE_DIR: String = "/data/adb/modules/${RootModuleFiles.MODULE_ID}"

        /** Exit codes of [moduleStartScript] when the module cannot start the bridge. */
        internal const val MODULE_START_MISSING = 30
        internal const val MODULE_START_DISABLED = 31
        internal const val MODULE_START_OLD = 32

        /**
         * Starts the bridge again through the supervisor of the boot module (`nj_bridge_restart` in
         * the module's `lib/bridge.sh`), as the module does at boot: the level 2 daemon, owned by
         * the module. A module that is missing, disabled, marked for removal or too old for the
         * restart call gives a non-zero exit code, and the caller starts the bridge itself.
         */
        internal fun moduleStartScript(): String = """
            |M=$MODULE_DIR
            |[ -f "${'$'}M/lib/events.sh" ] && [ -f "${'$'}M/lib/bridge.sh" ] || exit $MODULE_START_MISSING
            |if [ -e "${'$'}M/disable" ] || [ -e "${'$'}M/remove" ]; then exit $MODULE_START_DISABLED; fi
            |umask 077
            |MODDIR="${'$'}M"
            |NJ_DATA_DIR=$DATA_DIR
            |export MODDIR NJ_DATA_DIR
            |cd / || exit $MODULE_START_MISSING
            |. "${'$'}M/lib/events.sh" && . "${'$'}M/lib/bridge.sh" || exit $MODULE_START_MISSING
            |command -v nj_bridge_restart >/dev/null 2>&1 || exit $MODULE_START_OLD
            |nj_bridge_restart $BRIDGE_PATH
            |""".trimMargin()

        /** Writes one app file as root, mode 0600, through a partial file. */
        internal fun appFileScript(path: String, value: String): String {
            require(path in APP_FILES) { "Not an app file." }
            require(appFileValueFits(path, value)) { "Not the value shape of this file." }
            return """
                |umask 077
                |mkdir -p $DATA_DIR || exit 1
                |echo $value > $path.partial || exit 1
                |chown 0:0 $path.partial && chmod 0600 $path.partial || exit 1
                |mv $path.partial $path || exit 1
                |""".trimMargin()
        }

        internal val PROVIDER_SCRIPTS: List<Pair<RootProvider, String>> = listOf(
            RootProvider.Magisk to "command -v magisk >/dev/null 2>&1 && magisk -v\n",
            RootProvider.KernelSu to "command -v ksud >/dev/null 2>&1 && ksud -V\n",
            RootProvider.APatch to "command -v apd >/dev/null 2>&1 && apd -V\n",
        )

        /** Copies the binary to a partial file, checks its hash, then moves it in place as 0700 root. */
        internal fun installScript(sourcePath: String, sha: String): String {
            require(isSafePath(sourcePath)) { "Unsafe path." }
            require(SHA256.matches(sha)) { "Not a sha256." }
            return """
                |umask 077
                |mkdir -p $DATA_DIR/bin $DATA_DIR/log $DATA_DIR/run || exit $INSTALL_COPY_FAILED
                |chmod 0700 $DATA_DIR $DATA_DIR/bin
                |rm -f $BRIDGE_PATH.partial
                |cp '$sourcePath' $BRIDGE_PATH.partial || exit $INSTALL_COPY_FAILED
                |[ "${'$'}(sha256sum < $BRIDGE_PATH.partial | cut -d ' ' -f 1)" = "$sha" ] || { rm -f $BRIDGE_PATH.partial; exit $INSTALL_HASH_FAILED; }
                |chown 0:0 $BRIDGE_PATH.partial && chmod 0700 $BRIDGE_PATH.partial || exit $INSTALL_MOVE_FAILED
                |mv -f $BRIDGE_PATH.partial $BRIDGE_PATH || exit $INSTALL_MOVE_FAILED
                |""".trimMargin()
        }

        /**
         * Starts the daemon detached with setsid, so it outlives the app process. A second instance
         * exits at once because it cannot take the instance lock.
         */
        internal fun startScript(uid: Int): String {
            require(uid >= 0) { "The app uid must not be negative." }
            return "cd / && setsid $BRIDGE_PATH daemon --app-uid $uid --level l1 </dev/null >/dev/null 2>&1 &\n"
        }

        /**
         * The start script with the standard output of the daemon left on the pipe of the root
         * shell, which the launcher reads for [READY_LINE]. The standard error stays dropped.
         */
        internal fun startScriptWithReadyPipe(uid: Int): String {
            require(uid >= 0) { "The app uid must not be negative." }
            return "cd / && setsid $BRIDGE_PATH daemon --app-uid $uid --level l1 </dev/null 2>/dev/null &\n"
        }

        private fun isSafePath(path: String): Boolean = SAFE_PATH.matches(path) && !path.contains("..")

        private fun installReason(code: Int): String = when (code) {
            INSTALL_COPY_FAILED -> "copy failed"
            INSTALL_HASH_FAILED -> "copied file does not match"
            INSTALL_MOVE_FAILED -> "permission or move failed"
            else -> "install script exit $code"
        }

        /** The sha256 of a file, in lowercase hex. */
        public fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

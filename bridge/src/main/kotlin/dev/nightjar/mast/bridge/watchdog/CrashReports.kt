package dev.nightjar.mast.bridge.watchdog

import dev.nightjar.mast.bridge.launcher.BridgeLauncher

/** Gives the newest bridge panic report. */
public fun interface CrashReports {
    /** The newest report, or null when there is none or it cannot be read. Blocks: call it off the main thread. */
    public fun latest(): CrashReport?
}

/**
 * Reads the newest `crash/panic-*.txt` of the bridge folder with root.
 *
 * Both scripts are fixed text built from constants. The second one adds only a file name that
 * matches [PANIC_NAME], so no other text reaches the shell. The scripts only read.
 */
public class RootCrashReports(
    private val shell: BridgeLauncher.RootShell,
) : CrashReports {

    override fun latest(): CrashReport? {
        val list = shell.run(SCRIPT_LIST, TIMEOUT_MS)
        if (list.exitCode != 0) return null
        val name = newestName(list.stdout) ?: return null
        val read = shell.run(readScript(name), TIMEOUT_MS)
        if (read.exitCode != 0) return null
        return CrashReport(name, read.stdout.take(MAX_TEXT_CHARS))
    }

    public companion object {
        /** The folder of the panic reports. */
        public const val CRASH_DIR: String = "${BridgeLauncher.DATA_DIR}/crash"

        /**
         * A panic report name: `panic-<time ms>.txt`, or `panic-<time ms>-<n>.txt` for a second
         * report in the same millisecond.
         */
        internal val PANIC_NAME = Regex("panic-[0-9]{1,20}(-[0-9]{1,6})?\\.txt")

        internal const val TIMEOUT_MS = 10_000L

        /** The longest report text kept. */
        internal const val MAX_TEXT_CHARS = 16_384

        /** Lists the folder, newest file first. A missing folder gives no output. */
        internal const val SCRIPT_LIST = "ls -1t $CRASH_DIR 2>/dev/null\n"

        /** The first panic report name in a newest-first listing, or null. */
        internal fun newestName(listing: String): String? =
            listing.lineSequence().map { it.trim() }.firstOrNull { PANIC_NAME.matches(it) }

        /** Reads the start of one report. */
        internal fun readScript(name: String): String {
            require(PANIC_NAME.matches(name)) { "Not a panic report name." }
            return "head -c $MAX_TEXT_CHARS $CRASH_DIR/$name\n"
        }
    }
}

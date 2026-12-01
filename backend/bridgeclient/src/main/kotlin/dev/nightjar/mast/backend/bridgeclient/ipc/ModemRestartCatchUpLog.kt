package dev.nightjar.mast.backend.bridgeclient.ipc

import dev.nightjar.mast.core.api.security.NjLog

/**
 * The log lines of the modem restart catch-up. Each line has fixed text, a restart count and the
 * kind of restart. No line has a name, an identifier or a time.
 */
internal object ModemRestartCatchUpLog {
    const val TAG: String = "ModemRestartCatchUp"

    /** The bridge sent no restart record, so nothing can be compared. */
    const val NO_RECORD: String = "No restart record in the bridge answer. No catch-up was made."

    /** The stream resumes at the saved point and carries the restarts itself. */
    const val RESUME_CARRIES: String =
        "The event stream resumes at the saved point. It carries the modem restarts, so no catch-up was made."

    /** The comparison found no restart that the app did not see. */
    const val NOTHING_MISSED: String = "No modem restart was missed while the app did not see the stream."

    /** The info line of each caught-up restart, oldest first. */
    fun lines(missed: List<MissedRestart>): List<String> = missed.map { restart ->
        val kind = if (restart.entry.after_crash) "after a crash" else "clean"
        val unseen = if (restart.unseenBefore > 0) ", ${restart.unseenBefore} older without entry" else ""
        "Caught up a missed modem restart: count ${restart.countAfter}, kind $kind$unseen."
    }

    /** Writes the info lines for [missed]: one per restart, or [NOTHING_MISSED] when the list is empty. */
    fun write(missed: List<MissedRestart>) {
        if (missed.isEmpty()) {
            NjLog.i(TAG, NOTHING_MISSED)
        } else {
            lines(missed).forEach { NjLog.i(TAG, it) }
        }
    }
}

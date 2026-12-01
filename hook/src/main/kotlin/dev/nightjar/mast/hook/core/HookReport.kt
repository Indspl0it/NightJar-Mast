package dev.nightjar.mast.hook.core

/**
 * Status reports from the hook framework. They carry hook ids, member names and exception class
 * names only, never exception messages or argument values, so no identifier can leak.
 */
sealed interface HookReport {
    /** The plug-in id, or the plug-in class name when the plug-in could not be created. */
    val hookId: String

    /** The plug-in installed. [hooks] callbacks are active and [unresolved] targets were skipped. */
    data class Installed(override val hookId: String, val hooks: Int, val unresolved: Int) : HookReport

    /** One target was hooked. A plug-in with several targets sends one report for each. */
    data class Hooked(override val hookId: String, val target: String, val note: String = "") : HookReport

    /** A callback, background task or install step threw. The original call ran unmodified. */
    data class Failed(
        override val hookId: String,
        val where: String,
        val error: String,
        val failures: Int,
    ) : HookReport

    /** The hook switched itself off for the rest of the process lifetime. */
    data class Disabled(override val hookId: String, val reason: String) : HookReport

    /** A target method or class does not exist on this firmware. The plug-in skipped that hook. */
    data class Unresolved(override val hookId: String, val target: String, val reason: String) : HookReport

    /**
     * Background work was dropped because the hook's queue was full. [dropped] is the total so far.
     * Sent when the total reaches 1, 2, 4, 8 and so on, so a flood gives few reports.
     */
    data class BackgroundDropped(override val hookId: String, val dropped: Long) : HookReport

    /** The plug-in did not load: bad id, duplicate id, or its creation or match check threw. */
    data class Skipped(override val hookId: String, val reason: String) : HookReport

    companion object {
        /**
         * The target name that the runtime uses for a plug-in that hooked nothing and named no
         * missing target. A later [Hooked] report (a plug-in that hooks when the device profile
         * arrives) removes it.
         */
        const val NO_HOOK_TARGET: String = "install"
    }
}

/** Receives reports. Implementations must return fast and must not throw. */
fun interface HookReporter {
    fun report(report: HookReport)
}

/**
 * Keeps the newest [capacity] reports until the app connection drains them, and logs each one.
 * The oldest report goes first when the buffer is full. Thread safe.
 *
 * [report] runs on the hooked thread, so it only takes a short lock. The log line is written by
 * [dispatch], which by default is a single daemon thread with a bounded queue. A log line that
 * does not fit in that queue is dropped and counted.
 */
class HookReportBuffer(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val dispatch: (Runnable) -> Boolean = defaultDispatcher(),
    private val log: (String) -> Unit,
) : HookReporter {
    private val reports = ArrayDeque<HookReport>()
    private var dropped = 0L
    private var droppedLogs = 0L

    /**
     * Called after each report is added. It must return fast and hand the work to another thread.
     * The health reporter uses it to send a changed manifest at once, so nothing polls.
     */
    @Volatile
    var onReport: (() -> Unit)? = null

    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    override fun report(report: HookReport) {
        synchronized(reports) {
            if (reports.size >= capacity) {
                reports.removeFirst()
                dropped++
            }
            reports.addLast(report)
        }
        try {
            onReport?.invoke()
        } catch (_: Throwable) {
            // A listener never breaks the hooked thread.
        }
        val queued = try {
            dispatch(Runnable { writeLog(report) })
        } catch (_: Throwable) {
            false
        }
        if (!queued) synchronized(reports) { droppedLogs++ }
    }

    private fun writeLog(report: HookReport) {
        try {
            log("NightJar hook: $report")
        } catch (_: Throwable) {
            // Logging is best effort.
        }
    }

    /** Returns and removes every buffered report, oldest first. */
    fun drain(): List<HookReport> = synchronized(reports) {
        val out = reports.toList()
        reports.clear()
        out
    }

    /** Number of reports lost because the buffer was full. */
    val droppedCount: Long get() = synchronized(reports) { dropped }

    /** Number of log lines not written because the log queue was full. */
    val droppedLogCount: Long get() = synchronized(reports) { droppedLogs }

    companion object {
        const val DEFAULT_CAPACITY: Int = 256

        private fun defaultDispatcher(): (Runnable) -> Boolean {
            val runner = BackgroundRunner("reports")
            return runner::submit
        }
    }
}

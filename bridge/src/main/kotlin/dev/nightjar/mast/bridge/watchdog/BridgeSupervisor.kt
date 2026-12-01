package dev.nightjar.mast.bridge.watchdog

/** Who restarts a bridge that stopped. */
public enum class RestartOwner {
    /** Install level 1: the app starts the bridge again through the launcher. */
    APP,

    /**
     * Install level 2: the boot module supervisor restarts the bridge. The app only connects
     * again and never starts a second instance.
     */
    MODULE,
}

/** Why the supervisor sees the bridge as down. */
public enum class DownReason {
    /** No connection was made yet since the supervisor started. */
    NOT_CONNECTED,

    /** The bridge closed the socket. */
    SOCKET_CLOSED,
}

/** The newest bridge panic report, read from `crash/panic-*.txt` in the bridge folder. */
public data class CrashReport(
    /** The file name, for example `panic-1700000000000.txt`. */
    val fileName: String,
    /** The start of the report text. */
    val text: String,
)

/** What the supervisor reports to Health. */
public sealed interface WatchdogStatus {
    /** The bridge answers. [sinceMs] is the time of the connection. */
    public data class Running(val sinceMs: Long) : WatchdogStatus

    /**
     * The bridge is down. [nextAttemptAtMs] is the time of a known attempt (only at the start), or
     * null while an attempt runs or while the supervisor waits for an event
     * ([BridgeSupervisor.onTrigger]). A dead bridge is reported here. There is no attempt count
     * and no limit on crashes: each loss gives one restart attempt, and the next attempt waits for
     * an event. [latestCrash] is null until the report is read, or when there is none.
     */
    public data class Degraded(
        val reason: DownReason,
        val nextAttemptAtMs: Long?,
        val latestCrash: CrashReport? = null,
    ) : WatchdogStatus
}

/**
 * The state for Health.
 *
 * [bridgeRunning] is null until the first connection result, never a value that looks healthy.
 */
public data class WatchdogState(
    val bridgeRunning: Boolean?,
    val status: WatchdogStatus,
    val owner: RestartOwner,
)

/**
 * The work that the supervisor asks for. None of them changes radio state: there is no revert,
 * no apply and no log mask change. A crash only leads to a start, a reconnect or a report read.
 */
public sealed interface WatchdogAction {
    /** Start the bridge through the launcher. The launcher never starts a second instance. */
    public data object StartBridge : WatchdogAction

    /** Ask the IPC client to connect now. */
    public data object Reconnect : WatchdogAction

    /** Read the newest panic report and give it to [BridgeSupervisor.onCrashReport]. */
    public data object LoadCrashReport : WatchdogAction
}

/**
 * The app-side bridge supervisor: a state machine without threads or clocks.
 *
 * The caller gives every input with the monotonic time in milliseconds and runs the returned
 * actions in order:
 *
 * 1. [onConnected] when the IPC set-up is complete.
 * 2. [onSocketClosed] when the socket reaches end of file. A bridge that dies closes its socket,
 *    so this is the only sign of a lost bridge: there is no heartbeat and no timer while it runs.
 * 3. [onStartResult] after each [WatchdogAction.StartBridge].
 * 4. [onTrigger] for an event that can bring the bridge back: the screen turns on, the user
 *    unlocks the device, power connects.
 * 5. [tick] at [nextCheckAtMs], and at any other time (an early tick does nothing).
 *
 * Rules:
 *
 * - A connection loss while running gives one restart attempt at once. A failed attempt (the
 *   start failed, or no connection came in [WatchdogPolicy.CONNECT_WAIT_MS]) is reported as
 *   [WatchdogStatus.Degraded] and waits for the next [onTrigger] or [manualRestart]. There is no
 *   attempt count, no crash window, no retry delay and no backoff.
 *
 * The class is safe to call from more than one thread.
 */
public class BridgeSupervisor(
    initialOwner: RestartOwner,
    nowMs: Long,
) {
    private var currentOwner: RestartOwner = initialOwner

    /** Who starts the bridge after a crash. It follows the boot module: see [setOwner]. */
    public val owner: RestartOwner
        @Synchronized get() = currentOwner

    private var running: Boolean? = null
    private var status: WatchdogStatus = WatchdogStatus.Degraded(DownReason.NOT_CONNECTED, nowMs)

    /** The time limit of the running attempt, or null when no attempt runs. */
    private var attemptDeadlineMs: Long? = null

    /** The current state. */
    @get:Synchronized
    public val state: WatchdogState
        get() = WatchdogState(running, status, owner)

    /**
     * Sets who starts the bridge. The app uses [RestartOwner.MODULE] while the boot module is
     * active, so the module and the app never start the bridge at the same time. It does not
     * change a running attempt.
     */
    @Synchronized
    public fun setOwner(next: RestartOwner) {
        currentOwner = next
    }

    /** The IPC set-up is complete: the bridge runs. */
    @Synchronized
    public fun onConnected(nowMs: Long): List<WatchdogAction> {
        running = true
        status = WatchdogStatus.Running(nowMs)
        attemptDeadlineMs = null
        return emptyList()
    }

    /** The socket reached end of file. */
    @Synchronized
    public fun onSocketClosed(nowMs: Long): List<WatchdogAction> = lost(DownReason.SOCKET_CLOSED, nowMs)

    /**
     * The result of a [WatchdogAction.StartBridge]. [started] is true when the bridge answers.
     * Then the supervisor asks the client to connect and waits for [onConnected].
     */
    @Synchronized
    public fun onStartResult(started: Boolean, nowMs: Long): List<WatchdogAction> {
        if (status is WatchdogStatus.Running || attemptDeadlineMs == null) return emptyList()
        if (!started) return attemptFailed(nowMs)
        attemptDeadlineMs = nowMs + WatchdogPolicy.CONNECT_WAIT_MS
        return listOf(WatchdogAction.Reconnect)
    }

    /** The newest panic report, or null when there is none. */
    @Synchronized
    public fun onCrashReport(report: CrashReport?) {
        val current = status
        if (current is WatchdogStatus.Degraded) status = current.copy(latestCrash = report)
    }

    /** The user asks for a restart. It starts at once. A running bridge is left alone. */
    @Synchronized
    public fun manualRestart(nowMs: Long): List<WatchdogAction> {
        if (status is WatchdogStatus.Running) return emptyList()
        attemptDeadlineMs = null
        val reason = (status as? WatchdogStatus.Degraded)?.reason ?: DownReason.SOCKET_CLOSED
        status = WatchdogStatus.Degraded(reason, nowMs)
        return tick(nowMs)
    }

    /**
     * An event that can bring the bridge back (the screen turns on, the user unlocks the device,
     * power connects). While an attempt runs, and while the bridge runs, it does nothing. While
     * the bridge is down it starts one attempt.
     */
    @Synchronized
    public fun onTrigger(nowMs: Long): List<WatchdogAction> {
        if (attemptDeadlineMs != null) return emptyList()
        return when (val current = status) {
            is WatchdogStatus.Running -> emptyList()
            is WatchdogStatus.Degraded -> beginAttempt(current.reason, nowMs)
        }
    }

    /**
     * The monotonic time of the next deadline that [tick] must check, or null when none runs (for
     * example while the supervisor waits for an event). Each input can change it, so ask again
     * after each call.
     */
    @Synchronized
    public fun nextCheckAtMs(): Long? = when (val current = status) {
        // While the bridge runs, no timer runs. The only deadline is the wait for a connection
        // after a start, which is a request timeout.
        is WatchdogStatus.Running -> null
        is WatchdogStatus.Degraded -> attemptDeadlineMs ?: current.nextAttemptAtMs
    }

    /** Checks the timers. Call it at [nextCheckAtMs]; a call at another time is safe. */
    @Synchronized
    public fun tick(nowMs: Long): List<WatchdogAction> = when (val current = status) {
        is WatchdogStatus.Running -> emptyList()
        is WatchdogStatus.Degraded -> tickDegraded(current, nowMs)
    }

    private fun tickDegraded(current: WatchdogStatus.Degraded, nowMs: Long): List<WatchdogAction> {
        val deadline = attemptDeadlineMs
        if (deadline != null) return if (nowMs >= deadline) attemptFailed(nowMs) else emptyList()
        val due = current.nextAttemptAtMs ?: return emptyList()
        if (nowMs < due) return emptyList()
        return beginAttempt(current.reason, nowMs)
    }

    private fun lost(reason: DownReason, nowMs: Long): List<WatchdogAction> {
        if (status !is WatchdogStatus.Running) {
            // Already down: an end of file during an attempt only fails that attempt.
            return if (attemptDeadlineMs != null && status is WatchdogStatus.Degraded) {
                attemptFailed(nowMs)
            } else {
                emptyList()
            }
        }
        running = false
        attemptDeadlineMs = null
        // One restart attempt at once, and the newest panic report is read. The next attempt
        // waits for an event.
        return beginAttempt(reason, nowMs) + WatchdogAction.LoadCrashReport
    }

    private fun beginAttempt(reason: DownReason, nowMs: Long): List<WatchdogAction> {
        status = WatchdogStatus.Degraded(reason, nextAttemptAtMs = null)
        attemptDeadlineMs = nowMs + WatchdogPolicy.CONNECT_WAIT_MS
        return when (owner) {
            RestartOwner.APP -> listOf(WatchdogAction.StartBridge)
            RestartOwner.MODULE -> listOf(WatchdogAction.Reconnect)
        }
    }

    private fun attemptFailed(nowMs: Long): List<WatchdogAction> {
        attemptDeadlineMs = null
        running = false
        val reason = (status as? WatchdogStatus.Degraded)?.reason ?: DownReason.SOCKET_CLOSED
        // The failed attempt is reported. The next attempt waits for an event.
        val latest = (status as? WatchdogStatus.Degraded)?.latestCrash
        status = WatchdogStatus.Degraded(reason, nextAttemptAtMs = null, latestCrash = latest)
        return emptyList()
    }
}

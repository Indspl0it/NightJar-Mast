package dev.nightjar.mast.bridge.watchdog

import dev.nightjar.mast.bridge.launcher.BridgeLauncher
import dev.nightjar.mast.bridge.launcher.LaunchResult
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** The work that the watchdog can do. None of it changes radio state. */
public interface WatchdogActions {
    /**
     * Starts the bridge when it does not run. Never starts a second instance. Returns true when
     * the bridge answers. Blocks.
     */
    public fun startBridge(): Boolean

    /** Asks the IPC client to connect now. Must not block. */
    public fun reconnect()

    /** The newest panic report, or null. Blocks. */
    public fun latestCrash(): CrashReport?

    /**
     * Makes the installed bridge current: installs the packaged bridge when it differs by content
     * from the installed one and starts it again, through the boot module when the module can start
     * it, else as the app. Returns true when a bridge was started. Blocks. The default does nothing.
     */
    public fun refreshModuleBridge(): Boolean = false
}

/**
 * [WatchdogActions] on the launcher: a start is [BridgeLauncher.ensureRunning], which returns at
 * once when a current bridge already answers.
 */
public class LauncherActions(
    private val launcher: BridgeLauncher,
    private val crashReports: CrashReports,
    private val connectNow: () -> Unit,
) : WatchdogActions {
    override fun startBridge(): Boolean = when (launcher.ensureRunning()) {
        is LaunchResult.Started, is LaunchResult.AlreadyRunning -> true
        else -> false
    }

    override fun reconnect() {
        connectNow()
    }

    override fun latestCrash(): CrashReport? = crashReports.latest()

    override fun refreshModuleBridge(): Boolean = launcher.refreshModuleBridge() is LaunchResult.Started
}

/**
 * Runs a [BridgeSupervisor] on one scheduled thread.
 *
 * The IPC client calls [onConnected] and [onSocketClosed] from its own thread.
 * Each call updates the state and calls [listener] at once, so a closed socket shows as degraded
 * without waiting for a tick. The timer is one task on [executor] that runs at the next time the
 * supervisor must check ([BridgeSupervisor.nextCheckAtMs]), a deadline of a known time, never a
 * period: each input moves it. While the bridge runs with no recent restart attempts, or while the
 * supervisor waits for [onTrigger], no timer is set. The executor also runs the
 * blocking actions (start, report read). While an action blocks, the state is
 * already degraded, so no timeout is missed.
 *
 * The watchdog never reverts, applies or changes a log mask: a crash leaves the radio as it is.
 *
 * @param clock Monotonic time in milliseconds, for example `SystemClock.elapsedRealtime`.
 * @param listener Gets every new state. It runs on the calling thread and must not block.
 * @param startGate Holds the first client connection until [checkBeforeConnect] has ended. The
 *   default gate is open: nothing waits.
 */
public class BridgeWatchdog(
    private val supervisor: BridgeSupervisor,
    private val actions: WatchdogActions,
    private val executor: ScheduledExecutorService,
    private val clock: () -> Long,
    private val listener: (WatchdogState) -> Unit,
    private val startGate: BridgeStartGate = BridgeStartGate.opened(),
) {
    private var timer: ScheduledFuture<*>? = null
    private var started = false
    private var checked = false
    private var lastPublished: WatchdogState? = null

    /** The current state. */
    public val state: WatchdogState get() = supervisor.state

    /**
     * Starts the timers. A second call does nothing. It also makes the supervisor take its first
     * attempt now, so a bridge that an older app version installed is replaced by the packaged one
     * and restarted. The launcher does nothing when the installed bridge is current and alive.
     * The attempt goes through the supervisor, so it has a connect deadline, a failed result is
     * not dropped, and no timer step starts it a second time. With [RestartOwner.MODULE] the
     * first attempt is a reconnect: the module starts the bridge.
     */
    @Synchronized
    public fun start() {
        if (started) return
        started = true
        publish()
        handle(supervisor.tick(clock()))
    }

    /** The boot module became active or inactive: it, or the app, starts the bridge from now on. */
    public fun setRestartOwner(owner: RestartOwner) {
        supervisor.setOwner(owner)
        publish()
    }

    /**
     * The start-up check of the bridge binary, once per app process. The first client connection
     * calls it and waits for [startGate]; later calls do nothing.
     *
     * On the executor, it makes the installed bridge current ([WatchdogActions.refreshModuleBridge]):
     * a bridge that differs by content is replaced and started again before any client connects, so
     * no client ever sees the old bridge. Then the gate opens, whatever the result (a failed check
     * must never hold the client), and the client is asked to connect when a bridge was started. The
     * check runs on the event of the first connection, never on a timer, and for both owners: the
     * launcher starts the new bridge through the boot module when the module can start it.
     */
    public fun checkBeforeConnect() {
        if (!claimCheck()) return
        try {
            executor.execute {
                val started = try {
                    runCatching { actions.refreshModuleBridge() }.getOrDefault(false)
                } finally {
                    startGate.open()
                }
                if (started) runCatching { actions.reconnect() }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // The executor is shut down: the app process ends. The client must not wait for it.
            startGate.open()
        }
    }

    @Synchronized
    private fun claimCheck(): Boolean {
        if (checked) return false
        checked = true
        return true
    }

    /** Stops the timers. The bridge keeps running. */
    @Synchronized
    public fun stop() {
        started = false
        timer?.cancel(false)
        timer = null
    }

    /** Moves the one timer task to the next time the supervisor must check. */
    @Synchronized
    private fun reschedule() {
        timer?.cancel(false)
        timer = null
        if (!started) return
        val at = supervisor.nextCheckAtMs() ?: return
        val waitMs = (at - clock()).coerceAtLeast(WatchdogPolicy.TICK_MS)
        timer = try {
            executor.schedule({ runTick() }, waitMs, TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // The executor is shut down: no more timers.
            null
        }
    }

    /** The IPC set-up is complete. */
    public fun onConnected() {
        handle(supervisor.onConnected(clock()))
    }

    /** The socket reached end of file. */
    public fun onSocketClosed() {
        handle(supervisor.onSocketClosed(clock()))
    }

    /**
     * An event that can bring the bridge back: the screen turns on, the user unlocks the device,
     * power connects. It starts one attempt while the bridge is down and no attempt runs.
     */
    public fun onTrigger() {
        handle(supervisor.onTrigger(clock()))
    }

    /** The user asks for a restart, for example after "Bridge keeps crashing". */
    public fun manualRestart() {
        handle(supervisor.manualRestart(clock()))
    }

    /** One timer step. Internal for tests, which call it directly with a manual clock. */
    internal fun runTick() {
        handle(supervisor.tick(clock()))
    }

    private fun handle(next: List<WatchdogAction>) {
        publish()
        reschedule()
        if (next.isEmpty()) return
        // The actions run on the executor, never on the IPC client thread.
        executor.execute { run(next) }
    }

    /** Runs actions in order. Internal for tests. */
    internal fun run(next: List<WatchdogAction>) {
        for (action in next) {
            val more = when (action) {
                WatchdogAction.StartBridge -> {
                    val started = runCatching { actions.startBridge() }.getOrDefault(false)
                    supervisor.onStartResult(started, clock())
                }
                WatchdogAction.Reconnect -> {
                    runCatching { actions.reconnect() }
                    emptyList()
                }
                WatchdogAction.LoadCrashReport -> {
                    supervisor.onCrashReport(runCatching { actions.latestCrash() }.getOrNull())
                    emptyList()
                }
            }
            publish()
            reschedule()
            if (more.isNotEmpty()) run(more)
        }
    }

    @Synchronized
    private fun publish() {
        val now = supervisor.state
        if (now == lastPublished) return
        lastPublished = now
        listener(now)
    }
}

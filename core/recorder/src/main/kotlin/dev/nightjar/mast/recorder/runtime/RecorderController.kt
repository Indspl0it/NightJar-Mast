package dev.nightjar.mast.recorder.runtime

import dev.nightjar.mast.core.api.service.platform.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import nightjar.contract.v1.MonitoringGap
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Starts and stops the recorder with the monitoring setting.
 *
 * - While monitoring is on, every [RecorderComponent] runs, each in its own child coroutine. A
 *   component that fails never stops the others. It starts again at the next restart event: an
 *   emission of [restartTriggers] (for example the screen turns on) or a call of [restartFailed].
 *   There is no back-off timer and no retry loop.
 * - No timer writes a mark. A mark with the boot ID goes to [heartbeat] when monitoring starts and
 *   when the app goes to the background ([markAlive]). When monitoring goes off, a final mark
 *   shows the normal stop.
 * - A process that is killed gives no event. At start, the controller reads the mark of the
 *   previous run. When that run did not stop normally, it asks [exits] when that process ended
 *   (the system keeps the exit time and the reason). It reports a gap to [gapSink] from that time:
 *   an app process death when the boot ID is the same, a reboot when it is not. Without an exit
 *   record, the gap starts at the last mark. A mark file that cannot be read gives a gap with an
 *   unknown start, or the exit time when there is one. A missing file (first run, cleared data)
 *   gives no gap.
 * - An error of the monitoring setting keeps the last known setting (on before the first value). The
 *   setting is read again at the next restart event, so one read error never locks the switch.
 *
 * The recorder data and the heartbeat stay on the phone.
 *
 * @param components the recorder components.
 * @param monitoringOn the monitoring setting, for example the preference
 *   [RecorderPrefs.MONITORING_ON].
 * @param heartbeat where the heartbeat is kept.
 * @param bootIdSource the boot ID of the phone.
 * @param gapSink receives the gaps found at start.
 * @param clock the time source.
 * @param exits where the end time of an earlier process comes from.
 * @param restartTriggers the events that start failed components again.
 */
class RecorderController(
    components: Collection<RecorderComponent>,
    private val monitoringOn: Flow<Boolean>,
    private val heartbeat: HeartbeatStore,
    private val bootIdSource: BootIdSource,
    private val gapSink: MonitoringGapSink,
    private val clock: Clock,
    private val exits: ProcessExitSource = NoProcessExits,
    private val restartTriggers: Flow<Unit> = emptyFlow(),
) {
    @Volatile
    private var currentBootId: String? = null

    /** When the app went to the background with no foreground service; null when no such time is open. */
    @Volatile
    private var unwatchedSince: Mark? = null

    private val components: List<RecorderComponent> = components.toList()
    private val started = AtomicBoolean(false)
    private val mutableRunning = MutableStateFlow(false)
    private val componentFailureCount = AtomicLong(0L)
    private val heartbeatFailureCount = AtomicLong(0L)
    private val gapFailureCount = AtomicLong(0L)
    private val settingFailureCount = AtomicLong(0L)

    /** Counts the restart events. A failed component waits until the count differs from its start. */
    private val restartEvents = MutableStateFlow(0L)

    /** True while monitoring is on and the components run. */
    val running: StateFlow<Boolean> = mutableRunning.asStateFlow()

    /** How often a component failed and was started again. */
    val componentFailures: Long get() = componentFailureCount.get()

    /** How often a heartbeat could not be written. */
    val heartbeatFailures: Long get() = heartbeatFailureCount.get()

    /** How often a gap could not be reported. */
    val gapFailures: Long get() = gapFailureCount.get()

    /** How often the monitoring setting failed. */
    val settingFailures: Long get() = settingFailureCount.get()

    /**
     * Starts the controller in [scope]. It runs until [scope] is cancelled. Returns false when it
     * was already started. Cancelling [scope] is like a process death: no stop heartbeat is
     * written, so the next start reports the gap.
     */
    fun start(scope: CoroutineScope): Boolean {
        if (!started.compareAndSet(false, true)) return false
        scope.launch { runController(this) }
        return true
    }

    private suspend fun runController(scope: CoroutineScope) {
        val bootId = bootIdSource.readSafely()
        currentBootId = bootId
        reportPreviousGap(bootId)
        var session: Job? = null
        var last: Boolean? = null
        suspend fun apply(on: Boolean) {
            if (on && session == null) {
                session = scope.launch { runSession(bootId) }
                mutableRunning.value = true
            } else if (!on && session != null) {
                session?.cancelAndJoin()
                session = null
                mutableRunning.value = false
                writeHeartbeat(bootId, stopped = true)
            }
        }
        try {
            while (true) {
                val eventsAtRead = restartEvents.value
                try {
                    monitoringOn
                        .onEach { last = it }
                        .distinctUntilChanged()
                        .collect { apply(it) }
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    settingFailureCount.incrementAndGet()
                    // Keep the last known setting (on before the first value) and read the setting
                    // again at the next restart event. No timer.
                    apply(last ?: RecorderPrefs.MONITORING_ON.default)
                }
                awaitRestartEvent(eventsAtRead)
            }
            // The setting flow ended: the session keeps the last setting.
            session?.join()
        } finally {
            mutableRunning.value = false
        }
    }

    /**
     * Waits for the next restart event after the monitoring setting failed. The restart triggers are
     * collected here too, because no session runs while monitoring is off.
     */
    private suspend fun awaitRestartEvent(eventsAtRead: Long) = coroutineScope {
        val triggers = launch { restartTriggers.collect { restartFailed() } }
        try {
            restartEvents.first { it != eventsAtRead }
        } finally {
            triggers.cancel()
        }
    }

    /** Starts the components that failed again, now. For example when the user opens the app. */
    fun restartFailed() {
        restartEvents.update { it + 1L }
    }

    /**
     * Writes a mark that the recorder is alive now. The app calls it when it goes to the background
     * (lifecycle stop). It does nothing while monitoring is off, because the stop mark holds then.
     */
    fun markAlive() {
        if (mutableRunning.value) writeHeartbeat(currentBootId, stopped = false)
    }

    /**
     * The app goes to the background. Writes the alive mark ([markAlive]). When no foreground service
     * keeps the process running ([processHeld] false), Android may freeze the process: it gets no CPU
     * and records nothing, and it gives no event when that starts or ends. The time until the app
     * comes back ([markForeground]) is then unknown, so it is reported as a monitoring gap from now.
     * When the process is held, no gap starts. Does nothing while monitoring is off.
     */
    fun markBackground(processHeld: Boolean) {
        markAlive()
        unwatchedSince = if (mutableRunning.value && !processHeld) {
            Mark(clock.wallMs().coerceAtLeast(0L), clock.elapsedNs().coerceAtLeast(0L))
        } else {
            null
        }
    }

    /**
     * The app comes to the foreground. When a background time with no foreground service is open
     * ([markBackground]), reports it as an app-not-running gap, from the background mark to now.
     * A report that fails is counted; the gap is not kept for a retry.
     */
    suspend fun markForeground() {
        val start = unwatchedSince ?: return
        unwatchedSince = null
        val endWall = clock.wallMs().coerceAtLeast(0L)
        if (endWall <= start.wallMs) return
        val gap = RecorderGap(
            startWallMs = start.wallMs,
            endWallMs = endWall,
            startElapsedNs = start.elapsedNs,
            endElapsedNs = maxOf(start.elapsedNs, clock.elapsedNs().coerceAtLeast(0L)),
            reason = MonitoringGap.Reason.REASON_APP_KILLED,
        )
        try {
            gapSink.report(gap)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            gapFailureCount.incrementAndGet()
        }
    }

    private class Mark(val wallMs: Long, val elapsedNs: Long)

    private suspend fun runSession(bootId: String?) = supervisorScope {
        launch { restartTriggers.collect { restartFailed() } }
        writeHeartbeat(bootId, stopped = false)
        for (component in components) {
            launch { runComponent(component) }
        }
    }

    private suspend fun runComponent(component: RecorderComponent) {
        while (true) {
            val eventsAtStart = restartEvents.value
            try {
                component.run()
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: VirtualMachineError) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Throwable) {
                componentFailureCount.incrementAndGet()
            }
            // No timer: the component waits for the next restart event.
            restartEvents.first { it != eventsAtStart }
        }
    }

    private fun writeHeartbeat(bootId: String?, stopped: Boolean) {
        val beat = Heartbeat(
            bootId = bootId,
            wallMs = clock.wallMs().coerceAtLeast(0L),
            elapsedMs = (clock.elapsedNs() / NS_PER_MS).coerceAtLeast(0L),
            stopped = stopped,
        )
        try {
            heartbeat.write(beat)
        } catch (e: IOException) {
            heartbeatFailureCount.incrementAndGet()
        } catch (e: SecurityException) {
            heartbeatFailureCount.incrementAndGet()
        }
    }

    private suspend fun reportPreviousGap(bootId: String?) {
        val previous = try {
            heartbeat.read()
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            HeartbeatRead.Unreadable
        }
        val exit = lastExitFor(previous)
        val gap = gapFor(previous, bootId, clock.wallMs(), clock.elapsedNs(), exit) ?: return
        try {
            gapSink.report(gap)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            gapFailureCount.incrementAndGet()
        }
    }

    /** The end of the previous process, asked only when its mark does not show a normal stop. */
    private fun lastExitFor(previous: HeartbeatRead): ProcessExit? {
        val after = when (previous) {
            HeartbeatRead.Missing -> return null
            HeartbeatRead.Unreadable -> 0L
            is HeartbeatRead.Found -> if (previous.heartbeat.stopped) return null else previous.heartbeat.wallMs
        }
        return try {
            exits.lastExitAfter(after)
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            null
        }
    }

    private fun BootIdSource.readSafely(): String? = try {
        read()
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        null
    }

    companion object {
        private const val NS_PER_MS: Long = 1_000_000L

        /**
         * The gap that the previous run left, or null when there is none.
         *
         * - No heartbeat file, or a heartbeat of a normal stop: no gap.
         * - A heartbeat file that cannot be read: a gap with an unknown start. The cause is an app
         *   process death, because a reboot cannot be proved.
         * - The same boot ID, or (when a boot ID is not known) an elapsed time that is not after
         *   now: an app process death, from the end of that process ([exit]) to now. Without an
         *   exit record it starts at the last mark.
         * - Otherwise: a reboot, from the wall time of the last mark to now. The exit record of an
         *   earlier boot is not used.
         */
        fun gapFor(
            previous: HeartbeatRead,
            bootId: String?,
            nowWallMs: Long,
            nowElapsedNs: Long,
            exit: ProcessExit? = null,
        ): RecorderGap? {
            val endWall = nowWallMs.coerceAtLeast(0L)
            val endElapsed = nowElapsedNs.coerceAtLeast(0L)
            return when (previous) {
                HeartbeatRead.Missing -> null
                HeartbeatRead.Unreadable -> RecorderGap(
                    startWallMs = exit?.wallMs?.coerceIn(0L, endWall),
                    endWallMs = endWall,
                    startElapsedNs = null,
                    endElapsedNs = endElapsed,
                    reason = MonitoringGap.Reason.REASON_APP_KILLED,
                )
                is HeartbeatRead.Found -> {
                    val beat = previous.heartbeat
                    if (beat.stopped) return null
                    val beatElapsedNs = beat.elapsedMs.saturatingTimes(NS_PER_MS)
                    val sameBoot = if (bootId != null && beat.bootId != null) {
                        bootId == beat.bootId
                    } else {
                        beatElapsedNs <= endElapsed
                    }
                    // The exit time is never before the mark that the same process wrote.
                    val exitAfterMark = exit?.wallMs?.takeIf { sameBoot && it >= beat.wallMs }
                    val startWall = minOf(exitAfterMark ?: beat.wallMs, endWall)
                    val startElapsed = beatElapsedNs
                        .saturatingPlus(((startWall - beat.wallMs).coerceAtLeast(0L)).saturatingTimes(NS_PER_MS))
                    RecorderGap(
                        startWallMs = if (sameBoot) startWall else minOf(beat.wallMs, endWall),
                        endWallMs = endWall,
                        startElapsedNs = if (sameBoot) minOf(startElapsed, endElapsed) else null,
                        endElapsedNs = endElapsed,
                        reason = if (sameBoot) {
                            MonitoringGap.Reason.REASON_APP_KILLED
                        } else {
                            MonitoringGap.Reason.REASON_BOOT_GAP
                        },
                    )
                }
            }
        }

        private fun Long.saturatingPlus(other: Long): Long =
            if (this > Long.MAX_VALUE - other) Long.MAX_VALUE else this + other

        private fun Long.saturatingTimes(factor: Long): Long =
            if (this > Long.MAX_VALUE / factor) Long.MAX_VALUE else this * factor
    }
}

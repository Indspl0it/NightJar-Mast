package dev.nightjar.mast.replay.engine

import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.correlation.group.ElapsedClock
import dev.nightjar.mast.detection.runtime.exec.MonotonicClock
import dev.nightjar.mast.detection.runtime.exec.ThreadCpuClock
import kotlinx.coroutines.CoroutineDispatcher
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.CoroutineContext
import dev.nightjar.mast.correlation.incident.WallClock as CorrelationWallClock
import dev.nightjar.mast.detection.runtime.exec.WallClock as DetectionWallClock

/**
 * The clock of a replay. It reads event time only: it moves forward when the replay says so and
 * never by itself, so the `after:` timers, the windows, the gate timers and the correlator times
 * run on the time of the recording, as fast as the events can be read.
 *
 * - The elapsed time never goes back: [advanceTo] with an earlier time does nothing.
 * - The wall time is the wall time of the last event that had one, plus the elapsed time since
 *   that event. Before such an event it is [baseWallMs] plus the elapsed time. It is never negative.
 *
 * One replay uses it from one thread.
 */
class VirtualClock(private val baseWallMs: Long = DEFAULT_BASE_WALL_MS) :
    MonotonicClock, DetectionWallClock, Clock, ElapsedClock, CorrelationWallClock {

    /** The virtual elapsed time in nanoseconds. */
    var nowNs: Long = 0L
        private set

    private var anchorWallMs: Long = baseWallMs
    private var anchorNs: Long = 0L

    /** Moves the elapsed time to [ns] when it is later than now. */
    fun advanceTo(ns: Long) {
        if (ns > nowNs) nowNs = ns
    }

    /** Ties the wall time to [wallMs] at the elapsed time [atNs]. A wall time of 0 or less is not known and does nothing. */
    fun anchorWall(wallMs: Long, atNs: Long) {
        if (wallMs <= 0L) return
        anchorWallMs = wallMs
        anchorNs = atNs
    }

    /** The virtual wall time in milliseconds. */
    fun wallNow(): Long {
        val sinceMs = (nowNs - anchorNs) / NANOS_PER_MS
        val wall = if (sinceMs > 0 && anchorWallMs > Long.MAX_VALUE - sinceMs) Long.MAX_VALUE else anchorWallMs + sinceMs
        return wall.coerceAtLeast(0L)
    }

    override fun elapsedNanos(): Long = nowNs

    override fun nowMillis(): Long = wallNow()

    override fun elapsedNs(): Long = nowNs

    override fun wallMs(): Long = wallNow()

    override fun nowMs(): Long = wallNow()

    companion object {
        /** 2023-11-14, the wall time of a replay before any event gives one. */
        const val DEFAULT_BASE_WALL_MS: Long = 1_700_000_000_000L
        private const val NANOS_PER_MS = 1_000_000L

        /**
         * A CPU clock that never moves. No analyzer ever runs over its budget in a replay, so the
         * result never depends on the speed of the machine.
         */
        val FROZEN_CPU: ThreadCpuClock = ThreadCpuClock { 0L }
    }
}

/**
 * A dispatcher that only queues. [drain] runs the queued work on the calling thread until nothing
 * is left, so the correlator coroutines finish each step before the replay reads the next event.
 * A timer that another thread ends puts its work in the queue too; the queue is safe for that.
 */
internal class StepDispatcher : CoroutineDispatcher() {
    private val tasks = ConcurrentLinkedQueue<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        tasks.add(block)
    }

    /**
     * Runs queued work until the queue is empty. Throws [ReplayException] after [maxTasks] tasks
     * in one call: the work does not settle.
     */
    fun drain(maxTasks: Int = DEFAULT_MAX_TASKS) {
        var count = 0
        while (true) {
            val task = tasks.poll() ?: return
            count++
            if (count > maxTasks) throw ReplayException("The correlator did not settle after $maxTasks steps.")
            task.run()
        }
    }

    companion object {
        const val DEFAULT_MAX_TASKS: Int = 1_000_000
    }
}

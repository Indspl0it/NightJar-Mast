package dev.nightjar.mast.app.debugcontrol

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.quality.overload.OverloadLoad
import dev.nightjar.mast.quality.overload.OverloadSwitch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import nightjar.contract.v1.Confidence

/**
 * One analyzer overload run of the device tests: the busy analyzer switch, the load events and the
 * health notes that the scheduler puts on the bus while the run lasts.
 *
 * A new [start] replaces the run in progress. [stop] turns the switch off and stops the load at
 * once; the notes stay for a last read. The switch also turns itself off at the end of its time,
 * so a test that dies never leaves the analyzer busy.
 *
 * @param scope The scope of the load and the note collector.
 * @param wallMs The wall clock, in UTC epoch milliseconds.
 */
internal class OverloadSession(
    private val switch: OverloadSwitch,
    private val load: OverloadLoad,
    private val bus: EventBus,
    private val scope: CoroutineScope,
    private val wallMs: () -> Long,
) {
    private val lock = Any()
    private val notes = HealthNotes()

    // Guarded by lock.
    private var loadJob: Job? = null
    private var notesJob: Job? = null
    private var lastReport: OverloadLoad.Report? = null
    private var request: DebugControlCommands.BusyOn? = null

    /** Starts a run with [busy]. */
    fun start(busy: DebugControlCommands.BusyOn) {
        synchronized(lock) {
            cancelJobs()
            notes.clear()
            lastReport = null
            request = busy
            switch.turnOn(busy.cpuMsPerEvent, busy.durationMs)
            notesJob = scope.launch {
                bus.events(HEALTH_FILTER).collect { event ->
                    HealthNote.of(event, wallMs())?.let(notes::add)
                }
            }
            loadJob = scope.launch {
                val report = load.run(OverloadLoad.TYPE_LOAD, busy.sim, busy.ratePerSecond, busy.durationMs)
                synchronized(lock) { lastReport = report }
            }
        }
    }

    /** Stops the run: the switch goes off and the load and the note collector stop. */
    fun stop() {
        synchronized(lock) {
            switch.turnOff()
            cancelJobs()
        }
    }

    /** The state of the run as a JSON map. */
    fun json(): Map<String, Any?> {
        val snapshot = switch.snapshot()
        val (kept, seen) = notes.snapshot()
        val (running, report, busy) = synchronized(lock) { Triple(loadJob?.isActive == true, lastReport, request) }
        return mapOf(
            "switch" to mapOf(
                "on" to snapshot.on,
                "cpuMsPerEvent" to snapshot.cpuMsPerEvent,
                "remainingMs" to snapshot.remainingMs,
                "busySteps" to snapshot.busySteps,
                "busyCpuMs" to snapshot.busyCpuMs,
                "ignoredSteps" to snapshot.ignoredSteps,
            ),
            "request" to busy?.let {
                mapOf(
                    "cpuMs" to it.cpuMsPerEvent,
                    "durationMs" to it.durationMs,
                    "rate" to it.ratePerSecond,
                    "sim" to it.sim,
                )
            },
            "loadRunning" to running,
            "load" to report?.let {
                mapOf("offered" to it.offered, "accepted" to it.accepted, "refused" to it.refused)
            },
            "healthNotesSeen" to seen,
            "healthNotes" to kept.map { it.toJson() },
        )
    }

    /** Called with [lock] held. */
    private fun cancelJobs() {
        loadJob?.cancel()
        notesJob?.cancel()
        loadJob = null
        notesJob = null
    }

    private companion object {
        // Health notes have high confidence. The filter takes every confidence, so none is missed.
        val HEALTH_FILTER =
            EventFilter(types = setOf(EventType.PIPELINE_HEALTH), minConfidence = Confidence.CONFIDENCE_LOW)
    }
}

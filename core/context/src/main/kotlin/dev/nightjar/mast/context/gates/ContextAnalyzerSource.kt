package dev.nightjar.mast.context.gates

import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.NormalizedEvent

/**
 * The production context for the detector scheduler: the SIM context and the context functions
 * that analyzer rules read. The detection module adapts it to its analyzer context source.
 *
 * Call [observe] for each event in the ordered context stage, before the analyzer runtime gets the
 * event. The history then holds every earlier event. The checked event itself never counts in its
 * own `seen` or `count`.
 *
 * Every method reads only memory and returns at once.
 */
class ContextAnalyzerSource(
    private val records: ContextRecords,
    private val histories: EventHistories,
    private val clock: Clock,
) {
    /** Adds [event] to the event history of its SIM, or of every SIM for a device-wide event. */
    fun observe(event: NormalizedEvent) {
        histories.record(event)
    }

    /**
     * Marks the history of every SIM as lost before now. Call it at start when the app ran before
     * and its history is gone, for example after the process was stopped.
     */
    fun markHistoryLost() {
        histories.markLost(clock.elapsedNs())
    }

    /** The current context of [sim], or null when it is not known or [sim] is the device. */
    fun simContext(sim: SimSlot): SimContext? =
        if (sim.isDevice) null else records.simContext(sim, clock.elapsedNs())

    /**
     * The context functions of [sim] for one step: at the time of [event], or now for a timer tick
     * (null event). For the device slot nothing is known.
     */
    fun functions(event: NormalizedEvent?, sim: SimSlot): ContextFunctions {
        val nowNs = event?.ts_elapsed_ns ?: clock.elapsedNs()
        val record = if (sim.isDevice) null else records.record(sim)?.value
        val history = if (sim.isDevice) null else histories.of(sim)
        return ContextFunctions(record, nowNs, history, event?.seq)
    }
}

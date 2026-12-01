package dev.nightjar.mast.app.wiring.contextbus

import dev.nightjar.mast.context.enrich.ContextEnrichmentStage
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.ContextSnapshotStore
import dev.nightjar.mast.detection.bus.BusClock
import dev.nightjar.mast.detection.bus.BusConfig
import dev.nightjar.mast.detection.bus.BusLog
import dev.nightjar.mast.detection.bus.ReorderingEventBus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Joins the event bus and the context stage.
 *
 * - The analyzers read [analyzerBus]: each event goes through the context stage first.
 * - The context records come back from [ContextSnapshotStore] before the first event, and are
 *   saved after that, by [ContextSnapshotSaver].
 *
 * @property bus the bus that orders the events. Producers and general subscribers use it.
 * @property analyzerBus the bus as the analyzers see it, after the context stage.
 * @property records the context records of the SIM slots.
 */
class ContextBusWiring private constructor(
    val bus: ReorderingEventBus,
    val analyzerBus: ContextEnrichedEventBus,
    val records: ContextRecords,
    private val saver: ContextSnapshotSaver,
    private val store: ContextSnapshotStore,
    private val wallMs: () -> Long,
    private val elapsedNs: () -> Long,
) {
    private val started = AtomicBoolean(false)
    private val restored = MutableStateFlow<Set<Int>>(emptySet())

    /** True after [start]. */
    val isStarted: Boolean get() = started.get()

    /** The SIM slot indexes whose context came back from a snapshot. Empty until the restore ran. */
    val restoredSlots: StateFlow<Set<Int>> get() = restored

    /**
     * Starts the context stage and the snapshot saves in [workScope]. Returns false when it was
     * already started.
     */
    fun start(workScope: CoroutineScope): Boolean {
        if (!started.compareAndSet(false, true)) return false
        analyzerBus.start(workScope) {
            val slots = records.restore(store, wallMs(), elapsedNs())
            restored.value = slots.map { it.index }.toSet()
        }
        workScope.launch { saver.run() }
        return true
    }

    companion object {
        /**
         * Builds the joined parts. Nothing runs until [start].
         *
         * @param records the context records.
         * @param stage the context stage over [records].
         * @param store the context snapshot store.
         * @param busScope the scope of the bus lanes and subscribers. It must have a job.
         * @param busClock the elapsed real-time clock of the bus, in nanoseconds.
         * @param laneDispatcher the dispatcher of each bus lane.
         * @param log the warnings of the bus.
         * @param wallMs the wall clock in milliseconds.
         * @param elapsedNs the elapsed real-time clock in nanoseconds.
         * @param busConfig the window and the queue limits of the bus.
         * @param stops one value each time the app leaves the foreground, which saves the context.
         */
        @Suppress("LongParameterList")
        fun create(
            records: ContextRecords,
            stage: ContextEnrichmentStage,
            store: ContextSnapshotStore,
            busScope: CoroutineScope,
            busClock: BusClock,
            laneDispatcher: (Int) -> CoroutineDispatcher,
            log: BusLog,
            wallMs: () -> Long,
            elapsedNs: () -> Long,
            busConfig: BusConfig = BusConfig(),
            stops: Flow<Unit> = emptyFlow(),
        ): ContextBusWiring {
            val bus = ReorderingEventBus(
                scope = busScope,
                config = busConfig,
                clock = busClock,
                laneDispatcher = laneDispatcher,
                log = log,
            )
            return ContextBusWiring(
                bus = bus,
                analyzerBus = ContextEnrichedEventBus(bus, stage),
                records = records,
                saver = ContextSnapshotSaver(records, store, wallMs, elapsedNs, stops),
                store = store,
                wallMs = wallMs,
                elapsedNs = elapsedNs,
            )
        }
    }
}

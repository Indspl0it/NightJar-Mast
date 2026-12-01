package dev.nightjar.mast.recorder.events

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.recorder.runtime.BootIdSource
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import nightjar.contract.v1.NormalizedEvent
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/**
 * Records every event of the bus, from every SIM, in the events table.
 *
 * - Each event is stamped with the current serving cell key of its SIM. A serving
 *   `CellObserved` event sets the key of its SIM before the event itself is stamped.
 * - Rows go to [writer] without suspending, so the sink never slows the bus. The writer keeps
 *   events longer than every other row class when its queue is full.
 * - The data stays on the phone: the writer is the local store.
 *
 * @param bus the event bus.
 * @param writer the events-table writer.
 * @param bootIdSource the boot ID, read once at each start of the sink.
 * @param clock the time source, for events without a wall-clock time.
 */
class EventSink @Inject constructor(
    private val bus: EventBus,
    private val writer: RecordedEventWriter,
    private val bootIdSource: BootIdSource,
    private val clock: Clock,
) : RecorderComponent {
    override val name: String = "event_sink"

    private val recordedCount = AtomicLong(0L)
    private val droppedCount = AtomicLong(0L)

    /** Events that the writer accepted. */
    val recorded: Long get() = recordedCount.get()

    /** Events that the writer dropped. */
    val dropped: Long get() = droppedCount.get()

    override suspend fun run() {
        val bootId = bootIdSource.read()
        val cells = ServingCells()
        bus.events(EventFilter.ALL).collect { event -> record(event, bootId, cells) }
    }

    private fun record(event: NormalizedEvent, bootId: String?, cells: ServingCells) {
        cells.update(event)
        val row = EventRowMapper.map(event, bootId, cells.keyOf(event.sim), clock.wallMs())
        if (writer.offer(row)) recordedCount.incrementAndGet() else droppedCount.incrementAndGet()
    }
}

/**
 * The serving cell key of each SIM, from serving `CellObserved` events. Bounded to
 * [MAX_SIMS] SIM slots. Device-wide events have no serving cell.
 */
internal class ServingCells {
    private val keys = LinkedHashMap<Int, String>()

    fun update(event: NormalizedEvent) {
        val cell = event.cell_observed ?: return
        if (!cell.serving || event.sim < 0) return
        val key = cell.cell?.let(CellKeys::fromProto) ?: return
        keys.remove(event.sim)
        keys[event.sim] = key
        while (keys.size > MAX_SIMS) keys.remove(keys.keys.first())
    }

    fun keyOf(sim: Int): String? = if (sim < 0) null else keys[sim]

    companion object {
        const val MAX_SIMS: Int = 8
    }
}

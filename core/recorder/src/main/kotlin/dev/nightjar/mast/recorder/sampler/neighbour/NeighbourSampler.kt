package dev.nightjar.mast.recorder.sampler.neighbour

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SystemInfoObserved
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/**
 * Time limits of the neighbour sampler.
 *
 * @property throttleNs the shortest time between two report rows of one SIM.
 * @property reportWindowNs neighbour observations within this time of the first one form one report.
 */
data class NeighbourTiming(
    val throttleNs: Long = 2_000_000_000L,
    val reportWindowNs: Long = 250_000_000L,
) {
    init {
        require(throttleNs > 0 && reportWindowNs > 0) { "Neighbour timing must be positive." }
    }
}

/**
 * Records neighbour cells.
 *
 * - A measurement report is the neighbour observations (`CellObserved` with `serving` false) of one
 *   SIM within [NeighbourTiming.reportWindowNs] of the first one. It becomes one `neighbour_reports`
 *   row. A report starts only when the last row of that SIM is at least
 *   [NeighbourTiming.throttleNs] old. Observations during the throttle are not recorded.
 * - For each neighbour of a written report that has a cell key, one [NeighbourSighting] goes to the
 *   writer. The app turns it into a `cell_sightings` row and a `cells` update.
 * - When the serving cell of a SIM changes, the first neighbour system information block of the new
 *   cell gives exactly one `sib_neighbour_lists` row.
 *
 * No timer closes a report. The first event whose elapsed time is outside the window of an open
 * report closes it, whatever the event is and whichever SIM it belongs to. When the sampler stops,
 * the open reports are written (flush at stop).
 *
 * Times come from the event: the elapsed clock for the throttle and the window, the wall clock for
 * the rows. Rows carry the SIM slot. The rows stay on the phone.
 */
class NeighbourSampler @Inject constructor(
    private val bus: EventBus,
    private val writer: NeighbourSampleWriter,
) : RecorderComponent {
    internal var timing: NeighbourTiming = NeighbourTiming()

    override val name: String = "neighbour_sampler"

    private val lock = Mutex()
    private val sims = HashMap<Int, SimState>()
    private val droppedRows = AtomicLong(0L)

    /** How many rows the writer dropped. */
    val dropped: Long get() = droppedRows.get()

    private class SimState {
        var servingKey: String? = null
        var awaitingSibFor: String? = null
        var lastReportNs: Long? = null
        var open: OpenReport? = null
    }

    private class OpenReport(val firstNs: Long, val firstWallMs: Long, val servingKey: String?) {
        val entries = LinkedHashMap<String, NeighbourEntry>()
    }

    override suspend fun run() {
        try {
            bus.events(FILTER).collect { onEvent(it) }
        } finally {
            // Monitoring stopped or the component failed: keep what was observed.
            withContext(NonCancellable) { flushAll() }
        }
    }

    /** Handles one event. Public for tests that drive the sampler without a bus. */
    suspend fun onEvent(event: NormalizedEvent) {
        // An event outside the window of an open report ends that report. Event time, no timer.
        if (event.ts_elapsed_ns > 0L) flushDue(event.ts_elapsed_ns)
        event.cell_observed?.let { onCell(event, it) }
        event.system_info_observed?.let { onSystemInfo(event, it) }
    }

    /** Writes every open report whose window ended at [nowNs] or earlier. */
    suspend fun flushDue(nowNs: Long) {
        val due = lock.withLock {
            sims.mapNotNull { (sim, state) ->
                val open = state.open ?: return@mapNotNull null
                if (nowNs - open.firstNs < timing.reportWindowNs) return@mapNotNull null
                state.open = null
                sim to open
            }
        }
        due.forEach { (sim, report) -> write(sim, report) }
    }

    private suspend fun flushAll() {
        val all = lock.withLock {
            sims.mapNotNull { (sim, state) ->
                val open = state.open ?: return@mapNotNull null
                state.open = null
                sim to open
            }
        }
        all.forEach { (sim, report) -> write(sim, report) }
    }

    private suspend fun onCell(event: NormalizedEvent, cell: CellObserved) {
        val sim = event.sim
        if (sim < 0) return
        val key = cell.cell?.let { CellKeys.fromProto(it) }
        val closed = ArrayList<OpenReport>(1)
        lock.withLock {
            val state = sims.getOrPut(sim) { SimState() }
            if (cell.serving) {
                // A serving observation ends the report: the next report belongs to this cell.
                state.open?.let { closed += it }
                state.open = null
                if (key != null && key != state.servingKey) {
                    state.servingKey = key
                    state.awaitingSibFor = key
                }
                return@withLock
            }
            val now = event.ts_elapsed_ns
            state.open?.let { open ->
                if (now - open.firstNs >= timing.reportWindowNs || now < open.firstNs) {
                    closed += open
                    state.open = null
                }
            }
            if (state.open == null) {
                val last = state.lastReportNs
                // An earlier time than the last report (a new boot or a reordered event) starts again.
                if (last != null && now >= last && now - last < timing.throttleNs) return@withLock
                state.open = OpenReport(now, event.ts_wall_ms, state.servingKey)
                // The throttle counts from the start of the report that becomes the row.
                state.lastReportNs = now
            }
            val open = state.open ?: return@withLock
            val id = entryId(cell, key)
            if (open.entries.size >= NeighbourBlobs.MAX_NEIGHBOURS && id !in open.entries) return@withLock
            open.entries[id] = entryOf(cell, key)
        }
        closed.forEach { write(sim, it) }
    }

    private suspend fun onSystemInfo(event: NormalizedEvent, info: SystemInfoObserved) {
        val sim = event.sim
        if (sim < 0 || !carriesNeighbours(info)) return
        val row = lock.withLock {
            val state = sims[sim] ?: return@withLock null
            val awaiting = state.awaitingSibFor ?: return@withLock null
            val cellKey = info.cell?.let { CellKeys.fromProto(it) } ?: state.servingKey
            if (cellKey != awaiting) return@withLock null
            state.awaitingSibFor = null
            SibNeighbourList(
                tsMs = event.ts_wall_ms,
                sim = SimSlot(sim),
                servingCellKey = awaiting,
                advertised = NeighbourBlobs.packAdvertised(
                    AdvertisedNeighbours(
                        netType = CellKeys.netTypeOf(awaiting),
                        count = maxOf(info.neighbour_count, info.neighbour_tacs.size),
                        areaCodes = info.neighbour_tacs.map { it.toLong() and 0xFFFF_FFFFL },
                    ),
                ),
            )
        } ?: return
        count(writer.offer(row))
    }

    private fun write(sim: Int, report: OpenReport) {
        if (report.entries.isEmpty()) return
        val slot = SimSlot(sim)
        val entries = report.entries.values.toList()
        count(writer.offer(NeighbourReport(report.firstWallMs, slot, report.servingKey, NeighbourBlobs.packReport(entries))))
        entries.forEach { entry ->
            val key = entry.cellKey ?: return@forEach
            val sighting = NeighbourSighting(
                tsMs = report.firstWallMs,
                sim = slot,
                cellKey = key,
                netType = CellKeys.netTypeOf(key) ?: entry.netType,
                pci = entry.pci,
                arfcn = entry.arfcn,
                rsrp = entry.rsrp?.toDouble(),
            )
            count(writer.offer(sighting))
        }
    }

    private fun count(accepted: Boolean) {
        if (!accepted) droppedRows.incrementAndGet()
    }

    private fun entryId(cell: CellObserved, key: String?): String =
        key ?: "${cell.cell?.net_type}:${cell.cell?.arfcn}:${cell.cell?.pci}"

    private fun entryOf(cell: CellObserved, key: String?): NeighbourEntry {
        val proto = cell.cell
        return NeighbourEntry(
            netType = proto?.net_type?.let { CellKeys.netTypeKey(it) },
            arfcn = proto?.arfcn,
            pci = proto?.pci,
            rsrp = cell.rsrp.takeIf { it != 0 },
            rsrq = cell.rsrq.takeIf { it != 0 },
            cellKey = key,
        )
    }

    companion object {

        /** System information blocks that list neighbours, upper case. */
        val NEIGHBOUR_BLOCKS: Set<String> = setOf(
            "SIB3", "SIB4", "SIB5", "SIB6", "SIB7", "SIB8", "SIB11", "SIB12", "SIB24",
            "SI2", "SI2BIS", "SI2TER", "SI2QUATER",
        )

        /** True when [info] is a block that lists neighbours, also with an empty list. */
        fun carriesNeighbours(info: SystemInfoObserved): Boolean =
            info.sib.trim().uppercase().replace(" ", "") in NEIGHBOUR_BLOCKS ||
                info.neighbour_count > 0 ||
                info.neighbour_tacs.isNotEmpty()

        private val FILTER = EventFilter(types = setOf(EventType.CELL_OBSERVED, EventType.SYSTEM_INFO_OBSERVED))
    }
}

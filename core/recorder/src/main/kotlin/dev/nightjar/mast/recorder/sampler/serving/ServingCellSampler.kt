package dev.nightjar.mast.recorder.sampler.serving

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import dev.nightjar.mast.recorder.runtime.ScreenStateSource
import dev.nightjar.mast.recorder.health.GapCauseKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/**
 * Records the serving cell of each registered SIM into `cell_samples`.
 *
 * - A row is written for each serving `CellObserved` event of a registered SIM: when the cell
 *   changes and when the signal changes. Nothing runs between events, with the screen on or off.
 * - A sample is a step. It holds until the next sample of the SIM, so charts and rollups weigh a
 *   value by the time it held (see the minute rollups). A report that repeats the last row with
 *   no change writes nothing.
 * - When the serving cell key of a SIM changes, the change goes to the cell history. A change that
 *   could not be written is written again with the next report of that cell.
 *
 * - When a SIM loses service, and when the sampler stops, a gap marker is written, so no reader
 *   stretches the last sample over the gap. The first sample after it closes the gap.
 *
 * Recorded data stays on the phone.
 */
class ServingCellSampler @Inject constructor(
    private val bus: EventBus,
    private val screen: ScreenStateSource,
    private val writer: ServingSampleWriter,
    private val clock: Clock,
) : RecorderComponent {

    override val name: String = "serving_cell_sampler"

    private val lock = Any()
    private val state = ServingState()
    private val writtenCount = AtomicLong(0L)
    private val droppedCount = AtomicLong(0L)
    private val historyFailureCount = AtomicLong(0L)

    /** Samples that the writer accepted. */
    val written: Long get() = writtenCount.get()

    /** Samples that the writer dropped. */
    val dropped: Long get() = droppedCount.get()

    /** Cell changes that could not be written to the cell history. */
    val historyFailures: Long get() = historyFailureCount.get()

    /** SIMs with a gap marker open, or with no sample since the sampler started. */
    private val gapOpen = HashSet<SimSlot>()

    /** SIMs that have had a sample since the sampler started. */
    private val sampled = HashSet<SimSlot>()

    override suspend fun run() {
        try {
            bus.events(EventFilter(types = setOf(EventType.CELL_OBSERVED, EventType.REGISTRATION_STATE)))
                .collect { onEvent(it) }
        } finally {
            // Monitoring stops: the last sample of each SIM ends here.
            withContext(NonCancellable) {
                val now = clock.wallMs().coerceAtLeast(0L)
                val open = synchronized(lock) { sampled.filter { gapOpen.add(it) } }
                open.forEach { guardedGap { writer.gapOpened(it, now, GapCauseKey.MONITORING_OFF.key) } }
            }
        }
    }

    private suspend fun guardedGap(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            historyFailureCount.incrementAndGet()
        }
    }

    private suspend fun onEvent(event: NormalizedEvent) {
        if (event.sim < 0) return
        val sim = SimSlot(event.sim)
        event.registration_state?.let { registration ->
            synchronized(lock) { state.registration[sim] = registration.state }
            if (registration.state != RegistrationState.State.STATE_UNSPECIFIED && !ServingState.isRegistered(registration.state)) {
                val open = synchronized(lock) { sampled.contains(sim) && gapOpen.add(sim) }
                if (open) guardedGap { writer.gapOpened(sim, wallOf(event), GapCauseKey.NO_SERVICE.key) }
            }
            return
        }
        val cell = event.cell_observed ?: return
        if (!cell.serving) return
        val wallMs = wallOf(event)
        val (change, sample) = synchronized(lock) {
            state.onServingCell(sim, cell) to state.sampleOf(sim, cell, wallMs, screen.screenOn.value)
        }
        if (sample != null) {
            val reopened = synchronized(lock) { val first = sampled.add(sim); gapOpen.remove(sim) || first }
            if (reopened) guardedGap { writer.gapClosed(sim, wallMs) }
            if (writer.offer(sample)) writtenCount.incrementAndGet() else droppedCount.incrementAndGet()
        }
        if (change == null) return
        try {
            writer.cellChanged(change.copy(tsMs = wallMs))
            // Only a written change counts as recorded: after a failed write the next report of
            // the same cell tries again, so one failed write never loses the cell for good.
            synchronized(lock) { state.markRecorded(sim, change.cellKey) }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            historyFailureCount.incrementAndGet()
        }
    }

    private fun wallOf(event: NormalizedEvent): Long =
        if (event.ts_wall_ms > 0) event.ts_wall_ms else clock.wallMs().coerceAtLeast(0L)
}

/** The sampler state. Not thread safe: the sampler holds its lock. */
internal class ServingState {
    val registration = LinkedHashMap<SimSlot, RegistrationState.State>()

    /** The serving cell key of a SIM that the cell history holds. */
    private val recordedKey = LinkedHashMap<SimSlot, String>()

    /** The last row that was handed to the writer, per SIM, without its time. */
    private val lastRow = LinkedHashMap<SimSlot, CellSample>()

    /** Returns the cell change when the serving cell key of [sim] differs from the recorded one. */
    fun onServingCell(sim: SimSlot, cell: CellObserved): ServingCellChange? {
        val key = cell.cell?.let(CellKeys::fromProto)
        val before = recordedKey[sim]
        if (key == null || key == before) return null
        val proto = cell.cell ?: return null
        val netKey = CellKeys.netTypeKey(proto.net_type) ?: return null
        return ServingCellChange(
            tsMs = 0L,
            sim = sim,
            cellKey = key,
            netType = netKey,
            mcc = proto.mcc.toIntOrNull(),
            mnc = proto.mnc.toIntOrNull(),
            area = if (proto.mcc.isEmpty()) null else proto.tac_or_lac.toLong() and UINT32_MASK,
            cid = if (proto.mcc.isEmpty()) null else proto.cell_id,
            pci = proto.pci,
            arfcn = proto.arfcn,
            band = proto.band.ifBlank { null },
            rsrp = signal(cell.rsrp),
        )
    }

    /** Notes that the cell history holds [cellKey] as the serving cell of [sim]. */
    fun markRecorded(sim: SimSlot, cellKey: String) {
        recordedKey[sim] = cellKey
        bound(recordedKey)
    }

    /**
     * The row for a serving cell report, or null when the SIM is not registered, the network type
     * has no key, or the report repeats the last row of the SIM.
     */
    fun sampleOf(sim: SimSlot, report: CellObserved, wallMs: Long, screenOn: Boolean): CellSample? {
        if (!registered(sim, report)) return null
        val proto = report.cell
        val netType = proto?.net_type ?: NetType.NET_TYPE_UNSPECIFIED
        if (CellKeys.netTypeKey(netType) == null) return null
        val sample = CellSample(
            tsMs = wallMs,
            sim = sim,
            netType = netType,
            band = proto?.band?.ifBlank { null },
            arfcn = proto?.arfcn,
            pci = proto?.pci,
            cellKey = proto?.let(CellKeys::fromProto),
            tac = proto?.takeIf { it.mcc.isNotEmpty() }?.let { it.tac_or_lac.toLong() and UINT32_MASK },
            rsrp = signal(report.rsrp),
            rsrq = signal(report.rsrq),
            sinr = signal(report.sinr),
            ta = report.timing_advance,
            nrState = nrState(netType),
            screenOn = screenOn,
        )
        val previous = lastRow[sim]
        if (previous != null && previous.copy(tsMs = wallMs, screenOn = screenOn) == sample) return null
        lastRow[sim] = sample
        bound(lastRow)
        return sample
    }

    private fun registered(sim: SimSlot, cell: CellObserved): Boolean = when (registration[sim]) {
        null, RegistrationState.State.STATE_UNSPECIFIED -> cell.registered
        else -> isRegistered(registration[sim])
    }

    private fun <V> bound(map: LinkedHashMap<SimSlot, V>) {
        while (map.size > MAX_SIMS) map.remove(map.keys.first())
    }

    companion object {
        /** True for the registration states that give service. */
        fun isRegistered(state: RegistrationState.State?): Boolean = when (state) {
            RegistrationState.State.STATE_REGISTERED_HOME,
            RegistrationState.State.STATE_REGISTERED_ROAMING,
            RegistrationState.State.STATE_CONNECTED,
            RegistrationState.State.STATE_IDLE,
            -> true
            else -> false
        }

        const val MAX_SIMS: Int = 8
        private const val ABSENT: Int = Int.MIN_VALUE
        private const val UINT32_MASK: Long = 0xFFFF_FFFFL

        fun signal(value: Int): Double? = if (value == ABSENT) null else value.toDouble()

        fun nrState(netType: NetType): String = when (netType) {
            NetType.NET_TYPE_NR_SA -> "sa"
            NetType.NET_TYPE_NR_NSA -> "nsa"
            else -> "none"
        }
    }
}

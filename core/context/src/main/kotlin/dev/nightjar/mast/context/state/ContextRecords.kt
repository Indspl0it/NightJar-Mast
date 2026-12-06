package dev.nightjar.mast.context.state

import dev.nightjar.mast.core.api.model.detection.Familiarity
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState

/**
 * The context records of all SIMs: one continuously updated record per SIM.
 *
 * It is safe to call from several threads. Each update is atomic for its SIM. The event bus calls
 * [apply] in event order for each SIM, so the records follow the events in order.
 *
 * @param slots the SIM slots of the phone. At most [MAX_SLOTS], never the device slot.
 */
class ContextRecords(
    slots: Collection<SimSlot>,
    private val reducer: ContextReducer = ContextReducer(),
) {
    private val flows: Map<SimSlot, MutableStateFlow<ContextRecord>>

    init {
        val distinct = slots.distinct()
        require(distinct.isNotEmpty()) { "The phone has at least one SIM slot." }
        require(distinct.size <= MAX_SLOTS) { "At most $MAX_SLOTS SIM slots: ${distinct.size}" }
        require(distinct.none { it.isDevice }) { "The device slot is not a SIM slot." }
        flows = distinct.associateWith { MutableStateFlow(ContextRecord(it)) }
    }

    /** The SIM slots, in the order given. */
    val slots: List<SimSlot> = flows.keys.toList()

    /** The record of [sim], or null when the phone has no such slot. */
    fun record(sim: SimSlot): StateFlow<ContextRecord>? = flows[sim]?.asStateFlow()

    /**
     * Applies [event] to the record of its SIM, or to every record for a device-wide event.
     * Returns the number of records that changed. An event for an unknown slot changes nothing.
     */
    fun apply(event: NormalizedEvent): Int {
        var changed = 0
        for (flow in targets(event)) {
            var didChange = false
            flow.update { before ->
                val after = reducer.reduce(before, event)
                didChange = after !== before
                after
            }
            if (didChange) changed++
        }
        return changed
    }

    /** Sets the home network of [sim]. It is kept in memory only. */
    fun setHomePlmn(sim: SimSlot, home: Plmn?) {
        flows[sim]?.update { reducer.withHomePlmn(it, home) }
    }

    /** Sets the learned 2G presence of [sim] at [atNs]. */
    fun setTwoGPresence(sim: SimSlot, presence: TwoGPresence, atNs: Long) {
        flows[sim]?.update { it.copy(twoGPresence = Stamped(presence, atNs)) }
    }

    /** Sets what the phone knows about the place of [sim], at [atNs]. */
    fun setFamiliarity(sim: SimSlot, familiarity: Familiarity, atNs: Long) {
        flows[sim]?.update { it.copy(familiarity = Stamped(familiarity, atNs)) }
    }

    /**
     * Sets the cells of the open tower incidents of [sim]. Null means the open incidents are not
     * known. At most [SimContext.MAX_SUSPECT_CELLS] cells are kept, in the given order.
     */
    fun setSuspectCells(sim: SimSlot, cells: Collection<CellKey>?) {
        val kept = cells?.distinct()?.take(SimContext.MAX_SUSPECT_CELLS)?.toSet()
        flows[sim]?.update { if (it.suspectCells == kept) it else it.copy(suspectCells = kept) }
    }

    /**
     * The context of [sim] for analyzers, at [nowNs]. The other SIM is the first other slot that is
     * registered or in a connected state. When no other slot is, it is the first other slot that is
     * known to hold a SIM (it has a home network) and has reported a registration state before: it
     * may be out of service, and its state then reads as such, or as unknown when the state is too
     * old. It is null when no other slot is known to hold a SIM that reports, so a phone with one
     * SIM differs from a phone whose second SIM has no service.
     */
    fun simContext(sim: SimSlot, nowNs: Long): SimContext? {
        val record = flows[sim]?.value ?: return null
        val others = flows.entries.filter { it.key != sim }.map { it.value.value }
        val other = others.firstOrNull { it.registrationState.freshOrNull(nowNs) in ACTIVE }
            ?: others.firstOrNull { it.homePlmn != null && it.registrationState != null }
        return record.toSimContext(nowNs, other)
    }

    /** One snapshot per SIM, for saving. The home network is left out. */
    fun snapshots(wallMs: Long, elapsedNs: Long): List<ContextSnapshot> =
        flows.values.map { ContextSnapshot.of(it.value, wallMs, elapsedNs) }

    /**
     * Rebuilds the records from [store] at start. A SIM without a usable snapshot (none, too old,
     * from the future, for another slot, or unreadable) starts empty. Returns the slots that were
     * restored. Call it before the first event: a record that already has events is not replaced.
     */
    suspend fun restore(store: ContextSnapshotStore, nowWallMs: Long, nowElapsedNs: Long): Set<SimSlot> {
        val restored = mutableSetOf<SimSlot>()
        for ((sim, flow) in flows) {
            val snapshot = try {
                store.load(sim)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                // An unreadable snapshot is the same as no snapshot: the record starts empty.
                null
            } ?: continue
            if (snapshot.record.sim != sim) continue
            val record = ContextRestore.restore(snapshot, nowWallMs, nowElapsedNs) ?: continue
            var replaced = false
            flow.update { current ->
                if (current.lastEventNs == null) {
                    replaced = true
                    record.copy(homePlmn = current.homePlmn)
                } else {
                    current
                }
            }
            if (replaced) restored += sim
        }
        return restored
    }

    private fun targets(event: NormalizedEvent): Collection<MutableStateFlow<ContextRecord>> =
        if (event.sim == ContextReducer.DEVICE_SIM) {
            flows.values
        } else {
            // Looked up by index, so a malformed SIM index never builds an invalid slot.
            flows.entries.filter { it.key.index == event.sim }.map { it.value }
        }

    companion object {
        /** The most SIM slots a phone can have. */
        const val MAX_SLOTS: Int = 4

        private val ACTIVE = setOf(
            RegistrationState.State.STATE_REGISTERED_HOME,
            RegistrationState.State.STATE_REGISTERED_ROAMING,
            RegistrationState.State.STATE_CONNECTED,
            RegistrationState.State.STATE_IDLE,
        )
    }
}

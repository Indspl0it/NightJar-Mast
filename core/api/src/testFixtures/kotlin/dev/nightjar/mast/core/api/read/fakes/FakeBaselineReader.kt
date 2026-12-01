package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.read.BaselineReader
import dev.nightjar.mast.core.api.read.IdentityRateBaseline
import dev.nightjar.mast.core.api.read.SignalBaseline
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * An in-memory [BaselineReader].
 *
 * A SIM with no stored identity baseline reads as a baseline that is still learning, with no
 * normal band and no counts. A cell with no stored signal baseline reads as null. A bad SIM or cell
 * key throws at the call, before a flow exists.
 */
public class FakeBaselineReader(
    identity: List<IdentityRateBaseline> = emptyList(),
    signal: List<SignalBaseline> = emptyList(),
) : BaselineReader {
    private val state = MutableStateFlow(Data(identity.associateBy { it.sim }, signal.associateBy { it.cellKey to it.sim }))

    init {
        require(identity.size == state.value.identity.size) { "Each SIM has one identity baseline." }
        require(signal.size == state.value.signal.size) { "Each cell and SIM has one signal baseline." }
    }

    override fun identityRequests(sim: SimSlot): Flow<IdentityRateBaseline> {
        require(!sim.isDevice) { "This read needs one SIM slot, not the device." }
        return state.map { it.identity[sim] ?: learning(sim) }.distinctUntilChanged()
    }

    override fun signal(cellKey: String, sim: SimSlot): Flow<SignalBaseline?> {
        require(CellKeys.isValid(cellKey)) { "A baseline needs a canonical cell key: $cellKey" }
        require(!sim.isDevice) { "This read needs one SIM slot, not the device." }
        return state.map { it.signal[cellKey to sim] }.distinctUntilChanged()
    }

    /** Adds [baseline], or replaces the stored identity baseline of the same SIM. */
    public fun setIdentity(baseline: IdentityRateBaseline) {
        state.update { it.copy(identity = it.identity + (baseline.sim to baseline)) }
    }

    /** Adds [baseline], or replaces the stored signal baseline of the same cell and SIM. */
    public fun setSignal(baseline: SignalBaseline) {
        state.update { it.copy(signal = it.signal + ((baseline.cellKey to baseline.sim) to baseline)) }
    }

    private data class Data(
        val identity: Map<SimSlot, IdentityRateBaseline>,
        val signal: Map<Pair<String, SimSlot>, SignalBaseline>,
    )

    public companion object {
        /** A reader seeded with a learned identity baseline for SIM 1 and a signal baseline for the home cell. */
        public fun seeded(): FakeBaselineReader = FakeBaselineReader(
            identity = listOf(ReadModelSeed.identityBaseline()),
            signal = listOf(ReadModelSeed.signalBaseline()),
        )

        private fun learning(sim: SimSlot): IdentityRateBaseline = IdentityRateBaseline(
            sim = sim,
            normal = emptyList(),
            observed = emptyList(),
            learningDays = 0,
            learning = true,
        )
    }
}

package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.read.RadioLive
import dev.nightjar.mast.core.api.read.RadioLiveFeed
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * An in-memory [RadioLiveFeed].
 *
 * A SIM with no stored live state emits a state with no service, no carriers and no neighbours,
 * with [RadioLive.stale] true and an update time of 0: the fake has no data for it. [markStale]
 * keeps the last state and sets it stale, like the real feed when the data sources stop. A
 * [SimSlot.DEVICE] argument throws at the call, before a flow exists.
 */
public class FakeRadioLiveFeed(
    live: List<RadioLive> = emptyList(),
    samples: List<CellSample> = emptyList(),
) : RadioLiveFeed {
    private val liveState = MutableStateFlow(toLiveMap(live))
    private val sampleState = MutableStateFlow(samples.toList())

    override fun live(sim: SimSlot): Flow<RadioLive> {
        ReadLimits.oneSim(sim)
        return liveState.map { it[sim] ?: RadioLive(sim = sim, updatedMs = 0, stale = true) }.distinctUntilChanged()
    }

    override fun signalHistory(sim: SimSlot, span: TimeSpan): Flow<List<CellSample>> {
        ReadLimits.oneSim(sim)
        return sampleState.map { all ->
            all.filter { it.sim == sim && it.tsMs in span }
                .sortedBy { it.tsMs }
                .takeLast(ReadLimits.MAX_ITEMS)
        }.distinctUntilChanged()
    }

    /** Sets the live state of its SIM. */
    public fun setLive(live: RadioLive) {
        liveState.update { it + (live.sim to live) }
    }

    /** Keeps the last live state of [sim] and marks it stale. A SIM with no state changes nothing. */
    public fun markStale(sim: SimSlot) {
        ReadLimits.oneSim(sim)
        liveState.update { map ->
            val last = map[sim] ?: return@update map
            map + (sim to last.copy(stale = true))
        }
    }

    /** Adds serving cell samples. A sample with the same time and SIM as a stored one is kept as well. */
    public fun addSamples(samples: List<CellSample>) {
        sampleState.update { it + samples }
    }

    /** Removes all samples. */
    public fun clearSamples() {
        sampleState.value = emptyList()
    }

    public companion object {
        /** A feed seeded with the design radio screen of both SIMs at 14:10 and the last 60 minutes of samples. */
        public fun seeded(): FakeRadioLiveFeed = FakeRadioLiveFeed(
            live = listOf(DesignSeed.radioLive(DesignSeed.SIM_1), DesignSeed.radioLive(DesignSeed.SIM_2)),
            samples = DesignSeed.signalSamples(DesignSeed.SIM_1) + DesignSeed.signalSamples(DesignSeed.SIM_2),
        )

        private fun toLiveMap(live: List<RadioLive>): Map<SimSlot, RadioLive> {
            val map = live.associateBy { it.sim }
            require(map.size == live.size) { "Each SIM appears once." }
            return map
        }
    }
}

package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.read.StatusSummary
import dev.nightjar.mast.core.api.read.VerdictFeed
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * An in-memory [VerdictFeed]. [status] emits the current value at once, then each new value.
 * Setting a value equal to the current one emits nothing.
 *
 * The default value is [DesignSeed.statusStarting]: no data yet, every check not seen.
 */
public class FakeVerdictFeed(
    initial: StatusSummary = DesignSeed.statusStarting(),
) : VerdictFeed {
    private val state = MutableStateFlow(initial)

    /** The current status. */
    public val current: StatusSummary
        get() = state.value

    override fun status(): Flow<StatusSummary> = state.asStateFlow()

    /** Replaces the status. */
    public fun setStatus(status: StatusSummary) {
        state.value = status
    }

    public companion object {
        /** A feed seeded with the design status screen of the attack day: "Threat". */
        public fun seeded(): FakeVerdictFeed = FakeVerdictFeed(DesignSeed.statusAttack())
    }
}

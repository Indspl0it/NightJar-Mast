package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * An in-memory [ProtectionStateReader]. [state] emits the current value at once, then each new
 * value.
 *
 * The default value has no stored policy and no shields.
 */
public class FakeProtectionStateReader(
    initial: ProtectionState = ProtectionState(
        policies = emptyList(),
        shields = emptyList(),
        updatedMs = 0,
    ),
) : ProtectionStateReader {
    private val mutableState = MutableStateFlow(initial)

    /** The current protection state. */
    public val current: ProtectionState
        get() = mutableState.value

    override fun state(): Flow<ProtectionState> = mutableState.asStateFlow()

    /** Replaces the protection state. */
    public fun setState(state: ProtectionState) {
        mutableState.value = state
    }

    public companion object {
        /** A reader seeded with the design protect screen: Guard, 5 of 6 shields on, 1 attack blocked. */
        public fun seeded(): FakeProtectionStateReader = FakeProtectionStateReader(DesignSeed.protection())
    }
}

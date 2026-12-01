package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.read.MapDataStatus
import dev.nightjar.mast.core.api.read.MapDataStatusFeed
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * An in-memory [MapDataStatusFeed]. [status] emits the current value at once, then each new value.
 * The default value is [MapDataStatus.Ready].
 */
public class FakeMapDataStatusFeed(
    initial: MapDataStatus = MapDataStatus.Ready,
) : MapDataStatusFeed {
    private val state = MutableStateFlow(initial)

    /** The current state. */
    public val current: MapDataStatus
        get() = state.value

    override fun status(): Flow<MapDataStatus> = state.asStateFlow()

    /** Replaces the state. */
    public fun setStatus(status: MapDataStatus) {
        state.value = status
    }
}

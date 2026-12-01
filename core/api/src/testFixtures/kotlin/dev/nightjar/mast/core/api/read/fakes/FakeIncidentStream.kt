package dev.nightjar.mast.core.api.read.fakes

import dev.nightjar.mast.core.api.read.IncidentStream
import dev.nightjar.mast.core.api.read.IncidentUpdate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * An in-memory [IncidentStream]. The flow is hot and does not replay, like the real stream: an
 * update sent while nobody collects is lost.
 *
 * [emit] suspends until every collector has room for the update, so a test that sends updates
 * in order receives them in order. Wait for [subscriberCount] before you send, so that the
 * collector is ready.
 */
public class FakeIncidentStream : IncidentStream {
    private val shared = MutableSharedFlow<IncidentUpdate>(replay = 0, extraBufferCapacity = BUFFER)

    /** The number of collectors now. */
    public val subscriberCount: StateFlow<Int>
        get() = shared.subscriptionCount

    override fun updates(): Flow<IncidentUpdate> = shared.asSharedFlow()

    /** Sends [update] to the current collectors. */
    public suspend fun emit(update: IncidentUpdate) {
        shared.emit(update)
    }

    /**
     * Sends [update] without waiting. Returns false when a collector has no room, and then no
     * collector gets it. With no collector, the update is lost and the result is true.
     */
    public fun tryEmit(update: IncidentUpdate): Boolean = shared.tryEmit(update)

    /** Sends the design attack updates in order: opened, raised to "threat", closed. */
    public suspend fun emitSeedAttack() {
        DesignSeed.attackUpdates().forEach { emit(it) }
    }

    private companion object {
        const val BUFFER: Int = 64
    }
}

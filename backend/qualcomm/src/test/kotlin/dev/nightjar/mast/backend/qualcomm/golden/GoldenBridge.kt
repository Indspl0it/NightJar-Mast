package dev.nightjar.mast.backend.qualcomm.golden

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClientStats
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.backend.qualcomm.observe.BridgeLink
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import nightjar.contract.v1.EventBatch
import nightjar.contract.v1.NormalizedEvent

/**
 * A bridge link that delivers recorded events the way the bridge sends them: grouped in
 * `EventBatch` frames, encoded to bytes and decoded again, so the events pass the wire form.
 */
internal class GoldenBridge(capacity: Int = Channel.UNLIMITED) : BridgeLink {
    override val health = MutableStateFlow(BridgeHealth(BridgeState.UP, sessionId = 1L))
    override val stats = MutableStateFlow(BridgeClientStats())
    private val channel = Channel<NormalizedEvent>(capacity)
    override val events: Flow<NormalizedEvent> = channel.receiveAsFlow()

    override fun start() = Unit

    override suspend fun stop() {
        health.value = BridgeHealth(BridgeState.STOPPED)
    }

    /** Sends [events] as one batch frame. Returns the encoded frame size in bytes. */
    suspend fun sendBatch(events: List<NormalizedEvent>): Int {
        val frame = EventBatch(
            first_seq = events.firstOrNull()?.seq,
            last_seq = events.lastOrNull()?.seq,
            events = events,
        )
        val bytes = EventBatch.ADAPTER.encode(frame)
        for (event in EventBatch.ADAPTER.decode(bytes).events) channel.send(event)
        return bytes.size
    }

    /** Ends the event stream. */
    fun close() {
        channel.close()
    }

    companion object {
        /** Events per batch frame in the golden replay. */
        const val BATCH_SIZE: Int = 16
    }
}

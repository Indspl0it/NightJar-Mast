package dev.nightjar.mast.backend.qualcomm.observe

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClientStats
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import nightjar.contract.v1.NormalizedEvent

/** The part of the bridge client that the Qualcomm provider uses. Tests use a fake. */
internal interface BridgeLink {
    /** The bridge status as the client sees it. */
    val health: StateFlow<BridgeHealth>

    /** The client counters. */
    val stats: StateFlow<BridgeClientStats>

    /** The normalized events from the bridge, in bridge order. One collector at a time. */
    val events: Flow<NormalizedEvent>

    /** Starts the connection loop. A second call while it runs does nothing. */
    fun start()

    /** Stops the connection loop. The bridge restores the modem log masks when the session ends. */
    suspend fun stop()
}

/** The link over the shared bridge client. */
internal class ClientBridgeLink(private val client: BridgeClient) : BridgeLink {
    override val health: StateFlow<BridgeHealth> get() = client.health
    override val stats: StateFlow<BridgeClientStats> get() = client.stats
    override val events: Flow<NormalizedEvent> get() = client.events

    override fun start() {
        client.start()
    }

    /**
     * Leaves the shared client running. The app owns the client lifecycle: other parts (the
     * enforcement watchdog, commands, backups) use the same connection, and a provider restart
     * after new capabilities must not end their session.
     */
    override suspend fun stop() = Unit
}

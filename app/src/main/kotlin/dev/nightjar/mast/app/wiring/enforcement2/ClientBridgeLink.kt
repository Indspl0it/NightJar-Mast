package dev.nightjar.mast.app.wiring.enforcement2

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.enforcement.watchdog.BridgeLink
import dev.nightjar.mast.enforcement.watchdog.BridgeLinkEvent
import dev.nightjar.mast.enforcement.watchdog.BridgeWatchdog
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

/**
 * The bridge link of the enforcement watchdog, made from the bridge client.
 *
 * - [BridgeLinkEvent.Connected] when the client health becomes up.
 * - [BridgeLinkEvent.Alive] on each activity signal of the client (each received event batch).
 *   There is no periodic signal: the bridge protocol has no check-in, and the watchdog keeps a
 *   quiet bridge connected. A bridge that dies closes the socket, and the health leaves up.
 * - [BridgeLinkEvent.Lost] when the health leaves up (down, refused, stopped, connecting again),
 *   and between two sessions when the session changes without a visible down.
 *
 * Before the first up nothing is sent: the watchdog then stays at "not connected" and enforcement
 * stays frozen.
 *
 * @param health the client health.
 * @param activity a signal that changes on each received batch, for example the client counters.
 * @param restart starts the bridge connection again. Must not throw for a normal failure.
 * @param restartTriggers system events (unlock, screen on, power connected) that justify one more
 *   restart request while the bridge is down. No timer.
 */
internal class ClientBridgeLink(
    private val health: Flow<BridgeHealth>,
    private val activity: Flow<Any?>,
    private val restart: suspend () -> Unit,
    override val restartTriggers: Flow<Unit> = emptyFlow(),
) : BridgeLink {

    override val events: Flow<BridgeLinkEvent> = channelFlow {
        var up = false
        var session: Long? = null
        var alive: Job? = null
        health.collect { value ->
            if (value.state == BridgeState.UP) {
                if (up && value.sessionId != session) {
                    alive?.cancel()
                    alive = null
                    up = false
                    send(BridgeLinkEvent.Lost(SESSION_CHANGED))
                }
                if (!up) {
                    up = true
                    session = value.sessionId
                    send(BridgeLinkEvent.Connected)
                    alive = launch { activity.collect { send(BridgeLinkEvent.Alive) } }
                }
            } else if (up) {
                alive?.cancel()
                alive = null
                up = false
                session = null
                send(BridgeLinkEvent.Lost(reasonOf(value.state)))
            }
        }
    }

    override suspend fun requestRestart() {
        restart()
    }

    companion object {
        /** The session changed between two health values that were both up. */
        const val SESSION_CHANGED: String = "session_changed"

        /** The bridge refused the app. */
        const val REFUSED: String = "bridge_refused"

        /** The client was stopped. */
        const val STOPPED: String = "bridge_stopped"

        /** The watchdog reason for a health that left up. */
        fun reasonOf(state: BridgeState): String = when (state) {
            BridgeState.REFUSED -> REFUSED
            BridgeState.STOPPED -> STOPPED
            BridgeState.UP, BridgeState.DOWN, BridgeState.UNKNOWN, BridgeState.CONNECTING -> BridgeWatchdog.SOCKET_CLOSED
        }
    }
}

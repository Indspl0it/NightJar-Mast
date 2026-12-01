package dev.nightjar.mast.app.wiring.bringup

import dev.nightjar.mast.backend.bridgeclient.health.BridgeAvailability
import dev.nightjar.mast.backend.bridgeclient.health.RootCheck
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.bridge.watchdog.BridgeWatchdog
import dev.nightjar.mast.bridge.watchdog.WatchdogStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/** The calls that [BridgeKeeper] makes on the launcher watchdog. [WatchdogPort.of] wraps the real one. */
interface WatchdogPort {
    /**
     * Starts the watchdog. It makes its first attempt at once, which starts the bridge when it does
     * not answer. After that it sets a deadline only while a restart attempt is recent.
     */
    fun start()

    /** Stops the watchdog and clears its deadline. The bridge keeps running. */
    fun stop()

    /** A new bridge session is up. */
    fun onConnected()

    /** The bridge session ended. */
    fun onSocketClosed()

    /** True while the watchdog counts the bridge as running. */
    fun isRunning(): Boolean

    /** An event that can bring the bridge back (unlock, screen on, power connected). One start request. */
    fun onTrigger() {}

    companion object {
        /** The port on the launcher watchdog of the bridge module. */
        fun of(watchdog: BridgeWatchdog): WatchdogPort = object : WatchdogPort {
            override fun isRunning(): Boolean = watchdog.state.status is WatchdogStatus.Running

            override fun start() = watchdog.start()

            override fun stop() = watchdog.stop()

            override fun onConnected() = watchdog.onConnected()

            override fun onSocketClosed() = watchdog.onSocketClosed()

            override fun onTrigger() = watchdog.onTrigger()
        }
    }
}

/**
 * Keeps the root bridge running for the life of the process.
 *
 * - It waits until the root check of the bridge health monitor says [RootCheck.GRANTED]. Without
 *   root it starts nothing, so the root manager never gets a second request from this class. When
 *   the user grants root later, the monitor checks again and the keeper starts then.
 * - Then it starts the launcher watchdog. Its first attempt runs the launcher, which installs the
 *   packaged bridge when needed and starts it. A bridge that already runs is left alone.
 * - It gives the watchdog the session events of the bridge client: a new session is a connection,
 *   and the end of a session is a closed socket. Nothing else: a bridge that dies closes its
 *   socket, so the client ends the session at once. No timer runs while the bridge is healthy.
 * - After the OEM freezer thaws the process, the session can be down while the client waits for
 *   its next connect event (the client has no retry timer). Each app start (the process start is
 *   the keeper start; later ones come from [wakeups], for example the app coming to the
 *   foreground) then asks the client to connect at once. The keeper asks one time per wakeup and
 *   runs no timer: the next wakeup asks again. A session that is up but that the watchdog counts
 *   as down is reported as connected again.
 * - A stopped client (the user stopped monitoring) stops the watchdog, so nothing starts the
 *   bridge again. A later session starts the watchdog again.
 *
 * The keeper never changes radio state. The bridge restores the DIAG log mask when it stops.
 */
class BridgeKeeper(
    private val availability: StateFlow<BridgeAvailability>,
    private val health: StateFlow<BridgeHealth>,
    private val watchdog: WatchdogPort,
    private val scope: CoroutineScope,
    /** App lifecycle events after which a lost session is tried again at once. */
    private val wakeups: Flow<Unit> = emptyFlow(),
    /** Asks the client to connect at once instead of after its retry wait. */
    private val reconnectNow: () -> Unit = {},
    /** System events that justify one more start request of the launcher watchdog. */
    private val triggers: Flow<Unit> = emptyFlow(),
) {
    private val started = AtomicBoolean(false)

    /** Starts the keeper. Returns false when it was already started. */
    fun start(): Boolean {
        if (!started.compareAndSet(false, true)) return false
        scope.launch {
            availability.first { it.rootCheck == RootCheck.GRANTED }
            watchdog.start()
            launch { followSessions() }
            launch { wakeups.collect { onWakeup() } }
            launch { triggers.collect { if (health.value.state != BridgeState.STOPPED) watchdog.onTrigger() } }
        }
        return true
    }

    private suspend fun followSessions() {
        var up = false
        var session: Long? = null
        var stopped = false
        health.collect { value ->
            when (value.state) {
                BridgeState.UP -> {
                    if (stopped) {
                        watchdog.start()
                        stopped = false
                    }
                    val newSession = !up || value.sessionId != session
                    // A new session without a down state between: the old one ended first.
                    if (up && newSession) watchdog.onSocketClosed()
                    if (newSession) watchdog.onConnected()
                    up = true
                    session = value.sessionId
                }
                BridgeState.STOPPED -> {
                    if (!stopped) {
                        watchdog.stop()
                        stopped = true
                    }
                    up = false
                    session = null
                }
                BridgeState.UNKNOWN, BridgeState.CONNECTING, BridgeState.DOWN, BridgeState.REFUSED -> {
                    if (up) watchdog.onSocketClosed()
                    up = false
                    session = null
                }
            }
        }
    }

    /**
     * One app start. A session that is up needs nothing, unless the watchdog counts it as down:
     * then it is reported as connected again. A session that is down is asked to connect at once,
     * one time. The next wakeup asks again.
     */
    private fun onWakeup() {
        when (health.value.state) {
            BridgeState.STOPPED -> return
            BridgeState.UP -> {
                if (!watchdog.isRunning()) watchdog.onConnected()
                return
            }
            BridgeState.UNKNOWN, BridgeState.CONNECTING, BridgeState.DOWN, BridgeState.REFUSED -> Unit
        }
        reconnectNow()
    }
}

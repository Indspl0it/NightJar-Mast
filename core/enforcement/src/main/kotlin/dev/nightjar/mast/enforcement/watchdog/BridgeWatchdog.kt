package dev.nightjar.mast.enforcement.watchdog

import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.core.api.service.control.ReconcilerApi
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.enforcement.R
import dev.nightjar.mast.enforcement.journal.JournalStartupResolver
import dev.nightjar.mast.enforcement.journal.ResolutionReport
import dev.nightjar.mast.enforcement.runtime.AndroidEnforcementLog
import dev.nightjar.mast.enforcement.runtime.EnforcementLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton

/** One signal from the bridge connection. The app adapts the bridge client to these. */
sealed interface BridgeLinkEvent {
    /** The connection is set up: the bridge accepted the app. */
    data object Connected : BridgeLinkEvent

    /** A heartbeat, or any other frame from the bridge. */
    data object Alive : BridgeLinkEvent

    /** The socket closed (end of stream) or the connection failed. [reason] is a short key. */
    data class Lost(val reason: String) : BridgeLinkEvent
}

/** What the watchdog sees of the bridge, and how it asks for a restart. */
interface BridgeLink {
    /** The signals of the connection. A flow that ends counts as a lost connection. */
    val events: Flow<BridgeLinkEvent>

    /** Asks for a start of the bridge process. Returns at once; [events] reports the result. */
    suspend fun requestRestart()

    /**
     * Events that justify one more restart request while the bridge is lost: the screen turns on,
     * the user unlocks the device, power connects, the user asks for a restart. A lost link and
     * the start of the watchdog also give one request. Never a timer. The default has none.
     */
    val restartTriggers: Flow<Unit>
        get() = emptyFlow()
}

/** The bridge state that enforcement uses. */
sealed interface BridgeLinkState {
    /** Since when the state holds, in wall-clock UTC milliseconds. */
    val sinceMs: Long

    /** The bridge is connected and alive. Enforcement runs. */
    data class Connected(override val sinceMs: Long) : BridgeLinkState

    /**
     * The bridge is lost or not yet connected. No new plan of an action that needs the bridge runs
     * ([BridgeLinkCheck]), nothing is reverted by the watchdog, and committed changes stay as they
     * are. Actions that do not need the bridge still run.
     *
     * @property reason a key of [BridgeWatchdog] (for example [BridgeWatchdog.HEARTBEAT_MISSED]).
     * @property restarts the restart requests made since the bridge was lost.
     * @property nextRestartInMs always null: no timer plans a restart. The next request comes from
     *   an event ([BridgeLink.restartTriggers] or a new loss).
     */
    data class Degraded(
        val reason: String,
        override val sinceMs: Long,
        val restarts: Int = 0,
        val nextRestartInMs: Long? = null,
    ) : BridgeLinkState {
        /** The banner text resource for [reason]. */
        val label: Int
            get() = when (reason) {
                BridgeWatchdog.HEARTBEAT_MISSED -> R.string.enforcement_watchdog_heartbeat_missed
                BridgeWatchdog.SOCKET_CLOSED -> R.string.enforcement_watchdog_socket_closed
                BridgeWatchdog.NOT_CONNECTED, BridgeWatchdog.NO_LINK -> R.string.enforcement_watchdog_not_connected
                else -> R.string.enforcement_watchdog_lost
            }
    }
}

/**
 * Watches the bridge connection and holds the actions that need the bridge while it is lost.
 *
 * - A lost socket makes the state [BridgeLinkState.Degraded]. The bridge protocol has no periodic
 *   check-in, so a quiet bridge stays connected: a bridge that dies closes the socket, and the
 *   link reports it at once. The watchdog itself never touches the radio: committed
 *   changes stay, and [BridgeLinkCheck] refuses each new plan of an action that needs the bridge.
 * - When the bridge is lost, and at the start of the watchdog, it asks for one bridge restart at
 *   once. While degraded it asks again for each element of [BridgeLink.restartTriggers]. There is
 *   no retry timer, no backoff and no loop.
 * - When the bridge connects again, the open journal transactions are resolved, then the state
 *   becomes connected, and a reconcile run is requested.
 *
 * Before the first connection the state is degraded with [NOT_CONNECTED]. Without a bound
 * [BridgeLink] it stays so: actions that need the bridge stay refused, and every other action runs.
 */
@Singleton
class BridgeWatchdog internal constructor(
    private val link: BridgeLink?,
    private val resolveJournal: suspend () -> ResolutionReport?,
    private val reconciler: ReconcilerApi?,
    private val clock: Clock,
    private val log: EnforcementLog,
) {
    /**
     * The resolver comes through a [Provider]: it needs the enforcement runtime, whose bridge
     * check needs this watchdog. It is first read when the bridge connects, after the graph is
     * built. A failure to get it counts as a failed resolution.
     */
    @Inject
    constructor(
        link: Optional<BridgeLink>,
        resolver: Provider<JournalStartupResolver>,
        reconciler: Optional<ReconcilerApi>,
        clock: Clock,
        log: AndroidEnforcementLog,
    ) : this(
        link = link.orElse(null),
        resolveJournal = { resolver.get().resolveOnce() },
        reconciler = reconciler.orElse(null),
        clock = clock,
        log = log,
    )

    private val stateFlow = MutableStateFlow<BridgeLinkState>(
        BridgeLinkState.Degraded(if (link == null) NO_LINK else NOT_CONNECTED, clock.wallMs()),
    )
    private var job: Job? = null
    private var restartJob: Job? = null

    /** True from the connect event to the next loss, also while the journal is resolved before "Connected". */
    @Volatile
    private var linkUp: Boolean = false

    /** The bridge state, with the degraded reason and time for the Health page and the banner. */
    val state: StateFlow<BridgeLinkState> = stateFlow.asStateFlow()

    /** True while the bridge is not connected: actions that need the bridge are refused. */
    val frozen: Boolean
        get() = stateFlow.value !is BridgeLinkState.Connected

    /** Starts watching in [scope]. A second call returns the same job. */
    @Synchronized
    fun start(scope: CoroutineScope): Job {
        job?.let { return it }
        val started = scope.launch {
            val source = link ?: return@launch
            launch { source.restartTriggers.collect { requestRestart(scope) } }
            requestRestart(scope)
            watch(source.events.produceIn(this), scope)
        }
        job = started
        return started
    }

    private suspend fun watch(events: ReceiveChannel<BridgeLinkEvent>, scope: CoroutineScope) {
        while (scope.isActive) {
            val connected = stateFlow.value is BridgeLinkState.Connected
            val next = events.receiveCatching()
            when {
                next.isClosed -> {
                    lose(LINK_ENDED, scope)
                    return
                }
                else -> when (val event = next.getOrNull()) {
                    BridgeLinkEvent.Connected -> onConnected()
                    BridgeLinkEvent.Alive -> if (!connected) onConnected()
                    is BridgeLinkEvent.Lost -> lose(event.reason.ifBlank { SOCKET_CLOSED }.take(MAX_REASON), scope)
                    null -> Unit
                }
            }
        }
    }

    /**
     * The bridge is back. The open journal transactions are resolved first, while enforcement is
     * still frozen, and only then the state becomes [BridgeLinkState.Connected]. A reconcile that
     * waits for the connected state (or for the reconcile request below) therefore never runs on a
     * setting whose crash leftover is still open. A record that stays open (its value cannot be
     * read) does not hold the connection back: it never refuses a new change.
     */
    private suspend fun onConnected() {
        if (stateFlow.value is BridgeLinkState.Connected) return
        restartJob?.cancel()
        restartJob = null
        // The bridge is up: no restart request while the journal is resolved.
        linkUp = true
        val report = try {
            resolveJournal()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn("watchdog: the journal resolution failed after the bridge returned.", e)
            null
        }
        if (report != null && !report.complete) {
            log.warn("watchdog: ${report.open.size} journal records stay open after the bridge returned.")
        }
        stateFlow.value = BridgeLinkState.Connected(clock.wallMs())
        try {
            reconciler?.requestRun(ReconcileReason.CAPABILITY_CHANGED)
        } catch (e: RuntimeException) {
            log.warn("watchdog: the reconcile request failed.", e)
        }
    }

    private fun lose(reason: String, scope: CoroutineScope) {
        val current = stateFlow.value
        if (current is BridgeLinkState.Degraded) {
            // Keep the first reason and time of this loss.
            return
        }
        log.warn("watchdog: the bridge is lost ($reason). Actions that need the bridge are held.")
        linkUp = false
        stateFlow.value = BridgeLinkState.Degraded(reason, clock.wallMs())
        requestRestart(scope)
    }

    /** Asks the link for one restart while the bridge is lost. A request that runs already counts. */
    private fun requestRestart(scope: CoroutineScope) {
        if (restartJob?.isActive == true || linkUp) return
        val source = link ?: return
        if (stateFlow.value !is BridgeLinkState.Degraded) return
        restartJob = scope.launch {
            try {
                source.requestRestart()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn("watchdog: the restart request failed.", e)
            }
            update { it.copy(restarts = it.restarts + 1) }
        }
    }

    private fun update(change: (BridgeLinkState.Degraded) -> BridgeLinkState.Degraded) {
        val current = stateFlow.value as? BridgeLinkState.Degraded ?: return
        stateFlow.compareAndSet(current, change(current))
    }

    companion object {
        /**
         * The bridge stopped answering. The watchdog no longer sets it, because the bridge protocol
         * has no periodic check-in. It stays so that a stored reason keeps its text.
         */
        const val HEARTBEAT_MISSED: String = "heartbeat_missed"

        /** The socket closed. */
        const val SOCKET_CLOSED: String = "socket_closed"

        /** The bridge was not connected yet. */
        const val NOT_CONNECTED: String = "not_connected"

        /** The app has no bridge link. */
        const val NO_LINK: String = "no_link"

        /** The event flow of the link ended. */
        const val LINK_ENDED: String = "link_ended"

        private const val MAX_REASON: Int = 64
    }
}

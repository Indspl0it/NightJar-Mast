package dev.nightjar.mast.backend.bridgeclient.health

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import dev.nightjar.mast.core.api.security.NjLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Publishes the bridge availability, including the two absence states.
 *
 * - [start] runs the root check first. When root is not [RootCheck.GRANTED], the bridge is not
 *   started and the state is [BridgeAvailabilityState.NO_ROOT]. The app then runs on framework
 *   sources alone. A root check that throws or does not finish within [rootCheckTimeoutMs] counts
 *   as [RootCheck.UNKNOWN], which is also "no root".
 * - With root, the monitor starts the bridge connection and follows its status. On each new
 *   session (a new session ID in the UP state) it runs the DIAG probe once. A report without the
 *   DIAG service gives [BridgeAvailabilityState.NO_DIAG]. A probe that fails or does not finish
 *   within [probeTimeoutMs] gives the DIAG presence [DiagPresence.NO_ANSWER] and the state UP;
 *   the capabilities then stay as the registry probed them. Evidence beats the probe: a Health push
 *   with decoder frame counts above zero sets [DiagPresence.PRESENT], and a kept NO_ANSWER is
 *   probed again when the modem comes back or the first decoder statistics arrive.
 * - [recheckRoot] runs the root check again, for example after the user granted root later. When
 *   root is now granted, the bridge starts without an app restart.
 * - [stop] stops the bridge connection and publishes [BridgeAvailabilityState.STOPPED].
 *
 * The monitor never throws from its loop: a failed input maps to an unknown or absent state.
 */
class BridgeHealthMonitor(
    private val rootAccess: RootAccess,
    private val connection: BridgeConnection,
    private val diagProbe: DiagProbe,
    private val scope: CoroutineScope,
    private val rootCheckTimeoutMs: Long = DEFAULT_ROOT_CHECK_TIMEOUT_MS,
    private val probeTimeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS,
) {
    init {
        require(rootCheckTimeoutMs > 0) { "The root check timeout must be positive: $rootCheckTimeoutMs" }
        require(probeTimeoutMs > 0) { "The probe timeout must be positive: $probeTimeoutMs" }
    }

    private val state = MutableStateFlow(BridgeAvailability.INITIAL)
    private val mutex = Mutex()

    // Guarded by mutex.
    private var followJob: Job? = null
    private var stopped = false

    // Written only by the follow loop and the probe jobs it starts, under probeLock.
    private val probeLock = Any()
    private var probeJob: Job? = null
    private var probedSession: Long? = null
    private var diag: DiagPresence = DiagPresence.UNKNOWN
    private var decoderSeen = false
    private var lastModemState: String? = null

    /** The bridge availability. It starts as [BridgeAvailability.INITIAL]. */
    val availability: StateFlow<BridgeAvailability> = state.asStateFlow()

    /** Runs the root check and, with root, starts the bridge. A second call does nothing. */
    fun start() {
        scope.launch {
            mutex.withLock {
                if (stopped || followJob != null || state.value.rootCheck != null) return@withLock
                checkRootAndStartLocked()
            }
        }
    }

    /**
     * Runs the root check again when the last result was not [RootCheck.GRANTED]. With root now
     * granted, it starts the bridge. Returns the new availability. Does nothing after [stop] or
     * while the bridge is already started.
     */
    suspend fun recheckRoot(): BridgeAvailability {
        // The user asks again: a failed probe that is kept must not answer for this request.
        diagProbe.requestFresh()
        mutex.withLock {
            if (!stopped && followJob == null) checkRootAndStartLocked()
        }
        return state.value
    }

    /** Stops the bridge connection. The monitor cannot start again. */
    suspend fun stop() {
        val job = mutex.withLock {
            stopped = true
            followJob.also { followJob = null }
        }
        job?.cancel()
        synchronized(probeLock) { probeJob?.cancel() }
        if (job != null) connection.stop()
        state.value = state.value.copy(
            state = BridgeAvailabilityState.STOPPED,
            reason = null,
            connection = if (job != null) connection.health.value else state.value.connection,
        )
    }

    private suspend fun checkRootAndStartLocked() {
        state.update { it.copy(state = BridgeAvailabilityState.UNKNOWN, reason = null) }
        val root = runRootCheck()
        if (root != RootCheck.GRANTED) {
            state.value = BridgeAvailability(
                state = BridgeAvailabilityState.NO_ROOT,
                reason = BridgeAvailabilityReasons.NO_ROOT,
                rootCheck = root,
            )
            return
        }
        state.value = BridgeAvailability(BridgeAvailabilityState.CONNECTING, rootCheck = RootCheck.GRANTED)
        connection.start()
        followJob = scope.launch { connection.health.collect { onConnection(it) } }
    }

    private suspend fun runRootCheck(): RootCheck = try {
        withTimeoutOrNull(rootCheckTimeoutMs) { rootAccess.check() } ?: RootCheck.UNKNOWN
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        RootCheck.UNKNOWN
    }

    private fun onConnection(health: BridgeHealth) {
        val session = health.sessionId
        val known = synchronized(probeLock) {
            val up = health.state == BridgeState.UP && session != null
            if (up && session != probedSession) {
                probedSession = session
                diag = DiagPresence.UNKNOWN
                decoderSeen = false
                lastModemState = null
                NjLog.i(TAG, "New bridge session: the DIAG probe starts.")
                startProbeLocked(session!!)
                followEvidenceLocked(health, session)
            } else if (up) {
                followEvidenceLocked(health, session!!)
            }
            diag
        }
        publish(health, known)
    }

    /**
     * Uses events of the current session to correct or refresh the DIAG presence. A Health push
     * whose decoder counted modem frames is proof that DIAG works. A modem that comes back, or the
     * first decoder statistics, while the kept result is "no answer", start the probe again.
     * Called under [probeLock].
     */
    private fun followEvidenceLocked(health: BridgeHealth, session: Long) {
        val decoder = health.status?.decoder
        val frames = if (decoder == null) 0L else decoder.f3_total.toLong() + decoder.meta_total.toLong()
        if (frames > 0L && diag != DiagPresence.PRESENT) {
            NjLog.i(TAG, "Modem log frames are flowing: DIAG is present (was $diag).")
            diag = DiagPresence.PRESENT
            decoderSeen = true
            return
        }
        val modem = health.status?.remoteproc_state?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val modemBack = modem == RUNNING && lastModemState != null && lastModemState != RUNNING
        if (modem != null) lastModemState = modem
        val firstDecoder = decoder != null && !decoderSeen
        if (decoder != null) decoderSeen = true
        if (diag == DiagPresence.NO_ANSWER && (modemBack || firstDecoder)) {
            NjLog.i(TAG, "A new event can change the DIAG answer (modem back: $modemBack): the probe runs again.")
            diagProbe.requestFresh()
            startProbeLocked(session)
        }
    }

    /** Starts the probe for [session] and drops one that still runs. Called under [probeLock]. */
    private fun startProbeLocked(session: Long) {
        probeJob?.cancel()
        probeJob = scope.launch { runProbe(session) }
    }

    private suspend fun runProbe(session: Long) {
        var failure: String? = null
        val report = try {
            withTimeoutOrNull(probeTimeoutMs) { diagProbe.probe() }.also {
                if (it == null) failure = "no report or timeout"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = "exception ${e.javaClass.simpleName}"
            null
        }
        // A probe that failed or timed out is a result: "DIAG not seen", not "still starting".
        val presence = if (report == null) DiagPresence.NO_ANSWER else DiagDetection.presenceOf(report)
        val current = synchronized(probeLock) {
            // A newer session started its own probe: drop this result.
            if (probedSession != session) return
            if (diag == DiagPresence.PRESENT && presence != DiagPresence.PRESENT) {
                // Modem frames already proved DIAG; a probe that disagrees does not undo that.
                NjLog.w(TAG, "The DIAG probe said $presence, but modem frames flow: DIAG stays present.")
            } else {
                diag = presence
            }
            diag
        }
        if (presence == DiagPresence.NO_ANSWER) {
            NjLog.w(TAG, "The DIAG probe gave no answer ($failure). Shown as: DIAG not seen. State: $current.")
        } else {
            NjLog.i(TAG, "The DIAG probe answered: $presence.")
        }
        publish(connection.health.value, current)
    }

    /**
     * Publishes [health] with the DIAG presence [presence]. Between sessions the last answer is
     * kept, as DIAG presence is a property of the device. A new session resets it to unknown
     * until its own probe answers.
     */
    private fun publish(health: BridgeHealth, presence: DiagPresence) {
        state.update { previous ->
            if (previous.state == BridgeAvailabilityState.STOPPED) {
                previous
            } else {
                BridgeAvailability.fromConnection(health, presence)
            }
        }
    }

    companion object {
        private const val TAG = "BridgeHealthMonitor"
        private const val RUNNING = "running"

        /** The default root check time limit. The root manager prompt can take a while. */
        const val DEFAULT_ROOT_CHECK_TIMEOUT_MS: Long = 30_000L

        /** The default DIAG probe time limit. */
        const val DEFAULT_PROBE_TIMEOUT_MS: Long = 15_000L
    }
}

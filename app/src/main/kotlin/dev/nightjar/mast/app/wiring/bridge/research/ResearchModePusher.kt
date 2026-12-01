package dev.nightjar.mast.app.wiring.bridge.research

import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.map
import nightjar.contract.v1.Command
import nightjar.contract.v1.CommandResult
import nightjar.contract.v1.Health
import nightjar.contract.v1.ResearchModePayload

/**
 * Pushes the research-mode setting of the app to the bridge with `KIND_RESEARCH_MODE`.
 *
 * The bridge keeps the setting in memory only and reads it as off after a restart or a lost
 * connection. Each push holds until the connection ends ([VALID_MS]), so the app pushes only:
 * - after each connect (each new bridge session),
 * - after each change of the setting.
 * No timer pushes again while the setting stays the same.
 *
 * A push that the bridge does not accept (not connected yet, guard state not sent yet, a time-out
 * or a refusal) waits for the next event that can change the answer: a health frame from the
 * bridge that shows a state change (for example the guard state arrived; counters and uptime do not
 * count), or
 * a [resume] event (app in the foreground, phone unlocked). No timer pushes again. After the bridge
 * accepts a push, nothing more is sent until the next change or connect. When the setting cannot be read, the app pushes off: an unknown setting never reads as
 * on.
 *
 * @param health the bridge connection state; a push goes out only while it is [BridgeState.UP].
 * @param enabled the research-mode setting.
 * @param requests the bridge command channel.
 * @param resume the events after which a refused push is tried again.
 * @param elapsedNanos the boot clock (`SystemClock.elapsedRealtimeNanos`), the clock of the
 *   guard state.
 */
class ResearchModePusher(
    private val health: Flow<BridgeHealth>,
    private val enabled: Flow<Boolean>,
    private val requests: BridgeRequests,
    private val resume: ResumeSignal,
    private val elapsedNanos: () -> Long,
) {
    /** One bridge session and the setting to hold in it. */
    private data class Target(val sessionId: Long?, val on: Boolean)

    /** Up-session marker: the session ID while the bridge is up, or null while it is not. */
    private data class Session(val id: Long?)

    /** Runs until the caller cancels it. */
    suspend fun run() {
        val sessions = health
            .map { if (it.state == BridgeState.UP) Session(it.sessionId) else null }
            .distinctUntilChanged()
        val setting = enabled
            .catch { emit(false) }
            .distinctUntilChanged()
        combine(sessions, setting) { session, on -> session?.let { Target(it.id, on) } }
            .distinctUntilChanged()
            .collectLatest { target -> if (target != null) hold(target.on) }
    }

    /** Pushes [on] in the current session. A refused push waits for an event, then goes again. */
    private suspend fun hold(on: Boolean) {
        while (true) {
            val generation = resume.generation.value
            val statusAtPush = stateOf(health.first())
            if (pushOnce(on)) break
            // Refused: wait for a new health frame of the bridge or for a resume event.
            merge(
                resume.generation.filter { it > generation }.map { },
                health.map { stateOf(it) }.filter { it != statusAtPush }.map { },
            ).first()
        }
        awaitCancellation()
    }

    /** The health frame without the values that change on every frame (uptime and counters). */
    private fun stateOf(value: BridgeHealth): Health? =
        value.status?.copy(uptime_ms = 0L, ring_fill_pct = 0, dropped_total = 0L, decoder = null)

    /** Sends one push. Returns true when the bridge answered `STATUS_OK`. */
    internal suspend fun pushOnce(on: Boolean): Boolean {
        val payload = ResearchModePayload(on = on, sent_elapsed_ns = elapsedNanos(), valid_ms = VALID_MS)
        val reply = requests.sendCommand(
            kind = Command.Kind.KIND_RESEARCH_MODE,
            payload = ResearchModePayload.ADAPTER.encodeByteString(payload),
            timeoutMs = COMMAND_TIMEOUT_MS,
            readOnly = false,
        )
        return reply is BridgeReply.Answered && reply.value.status == CommandResult.Status.STATUS_OK
    }

    companion object {
        /**
         * The validity of a push: the largest uint32 value (sent as -1), which the bridge reads as
         * "until the connection ends".
         */
        const val VALID_MS: Int = -1

        /** The time limit of one push. */
        const val COMMAND_TIMEOUT_MS: Long = 2_000L
    }
}

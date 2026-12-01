package dev.nightjar.mast.recorder.nettypespan

import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SecurityModeObserved
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

/**
 * The radio state of one `net_type_spans` row.
 *
 * @property netType "nr", "lte", "umts", "gsm" or "none".
 * @property nrState "none", "nsa" or "sa".
 * @property cipher "on", "off" or "unknown".
 */
data class SpanState(val netType: String, val nrState: String, val cipher: String)

/**
 * Keeps `net_type_spans` for the network-type strip.
 *
 * - A `NetTypeChanged` event closes the open span of the SIM and opens a new one with the new
 *   network type, NR state and cipher state.
 * - An accepted `SecurityModeObserved` event with a cipher state that differs from the open span
 *   closes it and opens a span with the new cipher state.
 * - A `MonitoringGap` closes the open spans at the gap start: during a gap the state is not known.
 *   A device-wide gap closes the spans of every SIM.
 * - When a SIM has no open span (at start or after a gap), a serving `CellObserved` or a
 *   `RegistrationState` with a known network type opens one.
 * - At start, spans that a previous run left open are closed at the start time. When monitoring
 *   stops, the open spans are closed.
 *
 * The spans of one SIM never overlap: a span closes before the next one opens, the new span starts
 * where the old one ended, and a dropped close opens no new span.
 */
class NetTypeSpanRecorder @Inject constructor(
    private val bus: EventBus,
    private val writer: NetTypeSpanWriter,
    private val clock: Clock,
) : RecorderComponent {

    override val name: String = "net_type_spans"

    private val lock = Mutex()
    private val open = HashMap<Int, OpenSpan>()
    private val servingKeys = HashMap<Int, String>()

    /** The end of the last closed span per SIM slot. A new span never starts before it. */
    private val lastEnd = HashMap<Int, Long>()

    /** The wall time to close spans that a previous run left open, while that close is not accepted. */
    private var leftOpenAtMs: Long? = null

    /** The end of the spans that a previous run left open. No span of this run starts before it. */
    private var staleEndMs: Long? = null
    private val droppedChanges = AtomicLong(0L)

    /** How many changes the writer dropped. */
    val dropped: Long get() = droppedChanges.get()

    private data class OpenSpan(val startMs: Long, val state: SpanState)

    override suspend fun run() {
        try {
            lock.withLock {
                leftOpenAtMs = clock.wallMs()
                closeLeftOpen()
            }
            bus.events(FILTER).collect { onEvent(it) }
        } finally {
            withContext(NonCancellable) { closeAll(clock.wallMs()) }
        }
    }

    /** Handles one event. Public for tests that drive the recorder without a bus. */
    suspend fun onEvent(event: NormalizedEvent) {
        val sim = event.sim
        lock.withLock {
            event.monitoring_gap?.let { gap ->
                val atMs = gapStartWallMs(event, gap.start_elapsed_ns)
                val targets = if (sim < 0) open.keys.toList() else listOf(sim)
                targets.forEach { close(it, atMs) }
                return@withLock
            }
            if (sim < 0) return@withLock
            event.cell_observed?.let { cell ->
                if (!cell.serving) return@let
                cell.cell?.let { CellKeys.fromProto(it) }?.let { servingKeys[sim] = it }
                if (sim !in open) stateOf(cell.cell?.net_type)?.let { openSpan(sim, event.ts_wall_ms, it) }
            }
            event.registration_state?.let { registration ->
                if (sim !in open) stateOf(registration.net_type)?.let { openSpan(sim, event.ts_wall_ms, it) }
            }
            event.net_type_changed?.let { change ->
                val next = stateOf(change.to_net_type) ?: return@let
                val current = open[sim]?.state
                val cipher = if (current != null && sameSecurityContext(current, next)) current.cipher else CIPHER_UNKNOWN
                change(sim, event.ts_wall_ms, next.copy(cipher = cipher))
            }
            event.security_mode_observed?.let { mode ->
                val cipher = cipherOf(mode) ?: return@let
                val current = open[sim] ?: return@let
                if (current.state.cipher != cipher) change(sim, event.ts_wall_ms, current.state.copy(cipher = cipher))
            }
        }
    }

    /** Closes the open span of [sim], if any, and opens one with [state]. Call under the lock. */
    private fun change(sim: Int, atMs: Long, state: SpanState) {
        val current = open[sim]
        if (current != null && current.state == state) return
        if (current != null && !close(sim, atMs)) return
        openSpan(sim, atMs, state)
    }

    /**
     * Closes the open span of [sim] at [atMs], never before its start. Returns false when the close
     * was dropped: the span then stays open here, and the next change tries again. Call under the lock.
     */
    private fun close(sim: Int, atMs: Long): Boolean {
        val current = open[sim] ?: return true
        val endMs = maxOf(atMs, current.startMs)
        if (!offer(SpanClosed(SimSlot(sim), endMs))) return false
        open.remove(sim)
        lastEnd[sim] = maxOf(endMs, lastEnd[sim] ?: Long.MIN_VALUE)
        return true
    }

    /** Opens a span for [sim]. It does nothing while the old spans are not closed. Call under the lock. */
    private fun openSpan(sim: Int, atMs: Long, state: SpanState) {
        if (!closeLeftOpen()) return
        // A clock step back or a late event never starts a span inside the last one.
        val startMs = maxOf(atMs, lastEnd[sim] ?: Long.MIN_VALUE, staleEndMs ?: Long.MIN_VALUE)
        val opened = SpanOpened(SimSlot(sim), startMs, state.netType, state.nrState, state.cipher, servingKeys[sim])
        if (offer(opened)) open[sim] = OpenSpan(startMs, state)
    }

    /** Closes the spans that a previous run left open, once. False while that close is not accepted. */
    private fun closeLeftOpen(): Boolean {
        val atMs = leftOpenAtMs ?: return true
        if (!offer(OpenSpansClosed(atMs))) return false
        leftOpenAtMs = null
        staleEndMs = atMs
        return true
    }

    private suspend fun closeAll(atMs: Long) {
        lock.withLock { open.keys.toList().forEach { close(it, atMs) } }
    }

    private fun offer(change: NetTypeSpanChange): Boolean =
        writer.offer(change).also { if (!it) droppedChanges.incrementAndGet() }

    private fun gapStartWallMs(event: NormalizedEvent, startElapsedNs: Long): Long {
        val back = event.ts_elapsed_ns - startElapsedNs
        // A gap start that is not on this boot's clock, or after the event, closes at the event time.
        if (startElapsedNs <= 0 || back < 0) return event.ts_wall_ms
        return event.ts_wall_ms - back / NS_PER_MS
    }

    companion object {
        const val CIPHER_ON: String = "on"
        const val CIPHER_OFF: String = "off"
        const val CIPHER_UNKNOWN: String = "unknown"

        private const val NS_PER_MS = 1_000_000L
        private const val NR_NONE = "none"

        private val FILTER = EventFilter(
            types = setOf(
                EventType.NET_TYPE_CHANGED,
                EventType.SECURITY_MODE_OBSERVED,
                EventType.CELL_OBSERVED,
                EventType.REGISTRATION_STATE,
                EventType.MONITORING_GAP,
            ),
        )

        private val NULL_CIPHERS = setOf(
            CipherAlg.CIPHER_ALG_EEA0,
            CipherAlg.CIPHER_ALG_NEA0,
            CipherAlg.CIPHER_ALG_A5_0,
            CipherAlg.CIPHER_ALG_GEA0,
            CipherAlg.CIPHER_ALG_UEA0,
        )

        /**
         * The span state of a network type with an unknown cipher, or null when the type is not known.
         * A satellite NR cell counts as standalone NR. A satellite IoT cell counts as LTE, its base.
         * Wi-Fi calling uses no cell, so it counts as no network.
         */
        fun stateOf(type: NetType?): SpanState? = when (type) {
            NetType.NET_TYPE_GSM -> SpanState("gsm", NR_NONE, CIPHER_UNKNOWN)
            NetType.NET_TYPE_UMTS -> SpanState("umts", NR_NONE, CIPHER_UNKNOWN)
            NetType.NET_TYPE_LTE, NetType.NET_TYPE_NTN_NB_IOT -> SpanState("lte", NR_NONE, CIPHER_UNKNOWN)
            NetType.NET_TYPE_NR_NSA -> SpanState("nr", "nsa", CIPHER_UNKNOWN)
            NetType.NET_TYPE_NR_SA, NetType.NET_TYPE_NTN_NR -> SpanState("nr", "sa", CIPHER_UNKNOWN)
            NetType.NET_TYPE_NONE, NetType.NET_TYPE_IWLAN -> SpanState("none", NR_NONE, CIPHER_UNKNOWN)
            NetType.NET_TYPE_UNSPECIFIED, null -> null
        }

        /**
         * The cipher state that an accepted security mode gives, or null when it gives none. The
         * explicit ciphering flag wins. Otherwise a null algorithm is off and a real one is on.
         */
        fun cipherOf(mode: SecurityModeObserved): String? {
            if (!mode.accepted) return null
            mode.ciphering_on?.let { return if (it) CIPHER_ON else CIPHER_OFF }
            return when (mode.enc_alg) {
                CipherAlg.CIPHER_ALG_UNSPECIFIED, CipherAlg.CIPHER_ALG_NOT_SIGNALLED -> null
                in NULL_CIPHERS -> CIPHER_OFF
                else -> CIPHER_ON
            }
        }

        /** True when [next] keeps the security context of [current]: LTE and NR with an LTE anchor share it. */
        fun sameSecurityContext(current: SpanState, next: SpanState): Boolean {
            val anchored = setOf(SpanState("lte", NR_NONE, ""), SpanState("nr", "nsa", ""))
            return current.copy(cipher = "") in anchored && next.copy(cipher = "") in anchored
        }
    }
}

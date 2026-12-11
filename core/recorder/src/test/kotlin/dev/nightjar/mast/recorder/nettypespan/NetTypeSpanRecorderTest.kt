package dev.nightjar.mast.recorder.nettypespan

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SecurityModeObserved
import org.junit.Test
import kotlin.random.Random

/** Network-type spans: open and close on changes, cipher state, gaps, drops, and no overlap per SIM. */
@OptIn(ExperimentalCoroutinesApi::class)
class NetTypeSpanRecorderTest {

    private val clock = object : Clock {
        var wall = WALL0
        override fun elapsedNs(): Long = 0L
        override fun wallMs(): Long = wall
    }
    private val table = SpanTable()
    private val recorder = NetTypeSpanRecorder(FakeEventBus(), table, clock)

    @Test
    fun `a network-type change closes the open span and opens a new one`() = runTest {
        recorder.onEvent(change(0, NetType.NET_TYPE_LTE))
        recorder.onEvent(change(10_000, NetType.NET_TYPE_NR_NSA))
        val spans = table.spans(0)
        assertThat(spans).hasSize(2)
        assertThat(spans[0].endMs).isEqualTo(WALL0 + 10_000)
        assertThat(spans[1]).isEqualTo(Span(SpanOpened(SimSlot(0), WALL0 + 10_000, "nr", "nsa", "unknown", null), endMs = null))
    }

    @Test
    fun `network types map to the stored type and NR state`() {
        assertThat(NetTypeSpanRecorder.stateOf(NetType.NET_TYPE_NR_SA)).isEqualTo(SpanState("nr", "sa", "unknown"))
        assertThat(NetTypeSpanRecorder.stateOf(NetType.NET_TYPE_GSM)).isEqualTo(SpanState("gsm", "none", "unknown"))
        assertThat(NetTypeSpanRecorder.stateOf(NetType.NET_TYPE_NONE)).isEqualTo(SpanState("none", "none", "unknown"))
        assertThat(NetTypeSpanRecorder.stateOf(NetType.NET_TYPE_UNSPECIFIED)).isNull()
    }

    @Test
    fun `a change to an unknown type or to the same state changes nothing`() = runTest {
        recorder.onEvent(change(0, NetType.NET_TYPE_LTE))
        recorder.onEvent(change(1_000, NetType.NET_TYPE_UNSPECIFIED))
        recorder.onEvent(change(2_000, NetType.NET_TYPE_LTE))
        assertThat(table.spans(0)).hasSize(1)
    }

    // Cipher.

    @Test
    fun `a security mode with another cipher state opens a span with that state`() = runTest {
        recorder.onEvent(change(0, NetType.NET_TYPE_LTE))
        recorder.onEvent(security(1_000, CipherAlg.CIPHER_ALG_EEA2))
        recorder.onEvent(security(2_000, CipherAlg.CIPHER_ALG_EEA2))
        recorder.onEvent(security(3_000, CipherAlg.CIPHER_ALG_EEA0))
        assertThat(table.spans(0).map { it.opened.cipher }).containsExactly("unknown", "on", "off").inOrder()
    }

    @Test
    fun `a rejected or unsignalled security mode does not change the cipher state`() = runTest {
        recorder.onEvent(change(0, NetType.NET_TYPE_LTE))
        recorder.onEvent(security(1_000, CipherAlg.CIPHER_ALG_EEA0, accepted = false))
        recorder.onEvent(security(2_000, CipherAlg.CIPHER_ALG_NOT_SIGNALLED))
        assertThat(table.spans(0)).hasSize(1)
    }

    @Test
    fun `the ciphering flag wins over the algorithm`() {
        val mode = SecurityModeObserved(enc_alg = CipherAlg.CIPHER_ALG_EEA2, ciphering_on = false, accepted = true)
        assertThat(NetTypeSpanRecorder.cipherOf(mode)).isEqualTo("off")
    }

    @Test
    fun `LTE to NR with an LTE anchor keeps the cipher state, another change resets it`() = runTest {
        recorder.onEvent(change(0, NetType.NET_TYPE_LTE))
        recorder.onEvent(security(1_000, CipherAlg.CIPHER_ALG_EEA2))
        recorder.onEvent(change(2_000, NetType.NET_TYPE_NR_NSA))
        recorder.onEvent(change(3_000, NetType.NET_TYPE_GSM))
        assertThat(table.spans(0).map { it.opened.netType to it.opened.cipher })
            .containsExactly("lte" to "unknown", "lte" to "on", "nr" to "on", "gsm" to "unknown").inOrder()
    }

    // Gaps, start and stop.

    @Test
    fun `a gap closes the span at the gap start and the next serving cell opens one`() = runTest {
        recorder.onEvent(change(0, NetType.NET_TYPE_LTE))
        recorder.onEvent(gap(atMs = 20_000, startMs = 5_000, sim = -1))
        assertThat(table.spans(0).single().endMs).isEqualTo(WALL0 + 5_000)
        recorder.onEvent(serving(30_000, NetType.NET_TYPE_LTE, cid = 4))
        val last = table.spans(0).last()
        assertThat(last.opened.startMs).isEqualTo(WALL0 + 30_000)
        assertThat(last.opened.cellKey).isEqualTo("lte:001-01:1:4")
        assertThat(last.endMs).isNull()
    }

    @Test
    fun `a registration state opens a span only when none is open`() = runTest {
        recorder.onEvent(registration(0, NetType.NET_TYPE_UMTS))
        recorder.onEvent(registration(1_000, NetType.NET_TYPE_LTE))
        assertThat(table.spans(0).single().opened.netType).isEqualTo("umts")
    }

    @Test
    fun `a gap of one SIM leaves the other SIM open`() = runTest {
        recorder.onEvent(change(0, NetType.NET_TYPE_LTE, sim = 0))
        recorder.onEvent(change(0, NetType.NET_TYPE_LTE, sim = 1))
        recorder.onEvent(gap(atMs = 1_000, startMs = 500, sim = 0))
        assertThat(table.spans(0).single().endMs).isNotNull()
        assertThat(table.spans(1).single().endMs).isNull()
    }

    @Test
    fun `spans left open by a previous run close at start, and open spans close at stop`() = runTest {
        table.offer(SpanOpened(SimSlot(0), WALL0 - 60_000, "lte", "none", "unknown", null))
        val bus = FakeEventBus()
        val component = NetTypeSpanRecorder(bus, table, clock)
        val job = launch { component.run() }
        runCurrent()
        assertThat(table.spans(0).single().endMs).isEqualTo(WALL0)
        bus.publish(listOf(change(1_000, NetType.NET_TYPE_NR_SA)))
        runCurrent()
        clock.wall = WALL0 + 9_000
        job.cancel()
        advanceUntilIdle()
        assertThat(table.spans(0).last().endMs).isEqualTo(WALL0 + 9_000)
        assertThat(table.spans(0).none { it.endMs == null }).isTrue()
    }

    // Drops.

    @Test
    fun `a dropped close keeps the span open and opens no new one, the next change tries again`() = runTest {
        recorder.onEvent(change(0, NetType.NET_TYPE_LTE))
        table.accept = false
        recorder.onEvent(change(1_000, NetType.NET_TYPE_GSM))
        assertThat(recorder.dropped).isEqualTo(1)
        assertThat(table.spans(0).single().endMs).isNull()
        table.accept = true
        recorder.onEvent(change(2_000, NetType.NET_TYPE_UMTS))
        assertThat(table.spans(0).map { it.opened.netType }).containsExactly("lte", "umts").inOrder()
        assertThat(table.spans(0).first().endMs).isEqualTo(WALL0 + 2_000)
    }

    @Test
    fun `a dropped open leaves the SIM without a span until the next change`() = runTest {
        table.accept = false
        recorder.onEvent(change(0, NetType.NET_TYPE_LTE))
        table.accept = true
        recorder.onEvent(security(500, CipherAlg.CIPHER_ALG_EEA2)) // No open span: nothing to change.
        assertThat(table.spans(0)).isEmpty()
        recorder.onEvent(change(1_000, NetType.NET_TYPE_NR_SA))
        assertThat(table.spans(0).single().opened.netType).isEqualTo("nr")
    }

    // No overlap.

    @Test
    fun `spans never overlap per SIM, also with clock steps back, drops and random events`() = runTest {
        val random = Random(7)
        val types = NetType.entries
        val algs = CipherAlg.entries
        repeat(500) { step ->
            val atMs = step * 1_000L + random.nextLong(-5_000, 5_000)
            val sim = random.nextInt(0, 2)
            table.accept = random.nextInt(10) != 0
            val event = when (random.nextInt(5)) {
                0, 1 -> change(atMs, types.random(random), sim)
                2 -> security(atMs, algs.random(random), sim = sim)
                3 -> serving(atMs, types.random(random), cid = random.nextLong(1, 9), sim = sim)
                else -> gap(atMs, atMs - random.nextLong(0, 3_000), sim = if (random.nextBoolean()) -1 else sim)
            }
            recorder.onEvent(event)
        }
        for (sim in 0..1) {
            val spans = table.spans(sim)
            assertThat(spans.count { it.endMs == null }).isAtMost(1)
            spans.forEach { span -> span.endMs?.let { assertThat(it).isAtLeast(span.opened.startMs) } }
            spans.sortedBy { it.opened.startMs }.zipWithNext().forEach { (a, b) ->
                val aEnd = a.endMs ?: error("Only the last span may be open: $a")
                assertThat(b.opened.startMs).isAtLeast(aEnd)
            }
        }
    }

    // Helpers.

    private data class Span(val opened: SpanOpened, var endMs: Long?)

    /** Applies the changes in order, as the app adapter does. It fails the test when one SIM gets two open spans. */
    private class SpanTable : NetTypeSpanWriter {
        var accept = true
        private val rows = mutableListOf<Span>()

        fun spans(sim: Int): List<Span> = rows.filter { it.opened.sim == SimSlot(sim) }

        override fun offer(change: NetTypeSpanChange): Boolean {
            if (!accept) return false
            when (change) {
                is SpanOpened -> {
                    check(rows.none { it.opened.sim == change.sim && it.endMs == null }) { "Two open spans: $change" }
                    rows += Span(change, null)
                }
                is SpanClosed -> rows.filter { it.opened.sim == change.sim && it.endMs == null }
                    .forEach { it.endMs = maxOf(change.endMs, it.opened.startMs) }
                is OpenSpansClosed -> rows.filter { it.endMs == null }
                    .forEach { it.endMs = maxOf(change.endMs, it.opened.startMs) }
            }
            return true
        }
    }

    private fun change(atMs: Long, to: NetType, sim: Int = 0) =
        event(atMs, sim).copy(net_type_changed = NetTypeChanged(to_net_type = to))

    private fun security(atMs: Long, alg: CipherAlg, accepted: Boolean = true, sim: Int = 0) =
        event(atMs, sim).copy(security_mode_observed = SecurityModeObserved(enc_alg = alg, accepted = accepted))

    private fun serving(atMs: Long, type: NetType, cid: Long, sim: Int = 0) = event(atMs, sim).copy(
        cell_observed = CellObserved(
            cell = CellKey(net_type = type, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = cid),
            serving = true,
        ),
    )

    private fun registration(atMs: Long, type: NetType) =
        event(atMs, 0).copy(registration_state = RegistrationState(state = RegistrationState.State.STATE_REGISTERED_HOME, net_type = type))

    private fun gap(atMs: Long, startMs: Long, sim: Int) = event(atMs, sim).copy(
        monitoring_gap = MonitoringGap(
            start_elapsed_ns = (startMs + BOOT_MS) * MS_NS,
            end_elapsed_ns = (atMs + BOOT_MS) * MS_NS,
            reason = MonitoringGap.Reason.REASON_BRIDGE_DOWN,
        ),
    )

    private fun event(atMs: Long, sim: Int) = NormalizedEvent(
        seq = atMs + 1,
        ts_elapsed_ns = (atMs + BOOT_MS) * MS_NS,
        ts_wall_ms = WALL0 + atMs,
        sim = sim,
    )

    private companion object {
        const val MS_NS = 1_000_000L

        /** The elapsed clock is this far past boot at the first event, so gap starts stay positive. */
        const val BOOT_MS = 100_000L
        const val WALL0 = 1_790_000_000_000L
    }
}

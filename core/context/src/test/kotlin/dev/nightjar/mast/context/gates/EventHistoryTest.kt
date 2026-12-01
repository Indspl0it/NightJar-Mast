package dev.nightjar.mast.context.gates

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.context.state.Ev
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.MonitoringGap
import org.junit.Test

class EventHistoryTest {
    private val enforcement = EventType.ENFORCEMENT_EVENT

    private fun applied(at: Long, sim: Int = 0) =
        Ev.enforcement(at, "block_2g", EnforcementEvent.Phase.PHASE_APPLIED, sim)

    @Test
    fun `an empty history gives a known false and zero`() {
        val history = EventHistory()
        assertThat(history.seen(enforcement, 60 * S, T)).isFalse()
        assertThat(history.seen(enforcement, null, T)).isFalse()
        assertThat(history.count(enforcement, 60 * S, T)).isEqualTo(0L)
    }

    @Test
    fun `seen and count read the events inside the window`() {
        val history = EventHistory()
        history.record(applied(T - 90 * S))
        history.record(applied(T - 30 * S))
        history.record(applied(T - 10 * S))
        assertThat(history.seen(enforcement, 60 * S, T)).isTrue()
        assertThat(history.count(enforcement, 60 * S, T)).isEqualTo(2L)
        assertThat(history.count(enforcement, 5 * S, T)).isEqualTo(0L)
        assertThat(history.seen(enforcement, 5 * S, T)).isFalse()
        // Events after the checked time are not history yet.
        assertThat(history.count(enforcement, 60 * S, T - 20 * S)).isEqualTo(1L)
    }

    @Test
    fun `the checked event does not count in its own history`() {
        val history = EventHistory()
        val event = applied(T)
        history.record(event)
        assertThat(history.seen(enforcement, 60 * S, T, excludeSeq = event.seq)).isFalse()
        assertThat(history.seen(enforcement, 60 * S, T)).isTrue()
    }

    @Test
    fun `the same event added twice is kept once`() {
        val history = EventHistory()
        val event = applied(T)
        history.record(event)
        history.record(event)
        assertThat(history.count(enforcement, M, T)).isEqualTo(1L)
    }

    @Test
    fun `a monitoring gap in the window makes the answer unknown, but an event inside stays known`() {
        val history = EventHistory()
        history.record(
            Ev.gap(T - 20 * S).copy(
                monitoring_gap = MonitoringGap(
                    start_elapsed_ns = T - 40 * S,
                    end_elapsed_ns = T - 20 * S,
                    reason = MonitoringGap.Reason.REASON_BRIDGE_DOWN,
                ),
            ),
        )
        assertThat(history.seen(enforcement, 60 * S, T)).isNull()
        assertThat(history.count(enforcement, 60 * S, T)).isNull()
        // A window after the gap is complete.
        assertThat(history.seen(enforcement, 10 * S, T)).isFalse()
        history.record(applied(T - 5 * S))
        assertThat(history.seen(enforcement, 60 * S, T)).isTrue()
        assertThat(history.count(enforcement, 60 * S, T)).isNull()
    }

    @Test
    fun `a gap without times makes everything before it unknown`() {
        val history = EventHistory()
        history.record(
            Ev.gap(T).copy(monitoring_gap = MonitoringGap(reason = MonitoringGap.Reason.REASON_APP_KILLED)),
        )
        assertThat(history.seen(enforcement, M, T + 10 * S)).isNull()
        assertThat(history.seen(enforcement, 5 * S, T + 10 * S)).isFalse()
    }

    @Test
    fun `a lost history after a restart is unknown until it fills again`() {
        val history = EventHistory()
        history.markLost(T)
        assertThat(history.seen(enforcement, 60 * S, T + 30 * S)).isNull()
        assertThat(history.count(enforcement, 60 * S, T + 30 * S)).isNull()
        assertThat(history.seen(enforcement, 60 * S, T + 61 * S)).isFalse()
        assertThat(history.seen(enforcement, null, T + 61 * S)).isNull()
    }

    @Test
    fun `dropped events make a window that reaches them unknown`() {
        val history = EventHistory(maxPerType = 2)
        history.record(applied(T - 30 * S))
        history.record(applied(T - 20 * S))
        history.record(applied(T - 10 * S))
        assertThat(history.count(enforcement, 15 * S, T)).isEqualTo(1L)
        assertThat(history.count(enforcement, 25 * S, T)).isEqualTo(2L)
        assertThat(history.count(enforcement, 60 * S, T)).isNull()
        // Another type is not affected.
        assertThat(history.count(EventType.CELL_OBSERVED, 60 * S, T)).isEqualTo(0L)
    }

    @Test
    fun `events older than the age limit are dropped and read as unknown`() {
        val history = EventHistory(maxAgeNs = 10 * M)
        history.record(applied(T))
        history.record(applied(T + 11 * M))
        assertThat(history.count(enforcement, 5 * M, T + 12 * M)).isEqualTo(1L)
        assertThat(history.count(enforcement, 20 * M, T + 12 * M)).isNull()
    }

    @Test
    fun `out of order events are kept in time order`() {
        val history = EventHistory()
        history.record(applied(T - 10 * S))
        history.record(applied(T - 50 * S))
        assertThat(history.count(enforcement, 20 * S, T)).isEqualTo(1L)
        assertThat(history.count(enforcement, 60 * S, T)).isEqualTo(2L)
    }

    @Test
    fun `a negative window is unknown`() {
        val history = EventHistory()
        assertThat(history.seen(enforcement, -1L, T)).isNull()
        assertThat(history.count(enforcement, -1L, T)).isNull()
    }

    @Test
    fun `device-wide events go into every SIM history and SIM events only into their own`() {
        val histories = EventHistories(listOf(SimSlot(0), SimSlot(1)))
        histories.record(Ev.radio(T - S, airplane = false, on = true))
        histories.record(applied(T - S, sim = 1))
        histories.record(applied(T - S, sim = 7))
        val radio = EventType.RADIO_POWER_CHANGED
        assertThat(histories.of(SimSlot(0))?.seen(radio, M, T)).isTrue()
        assertThat(histories.of(SimSlot(1))?.seen(radio, M, T)).isTrue()
        assertThat(histories.of(SimSlot(0))?.seen(enforcement, M, T)).isFalse()
        assertThat(histories.of(SimSlot(1))?.seen(enforcement, M, T)).isTrue()
        assertThat(histories.of(SimSlot(2))).isNull()
    }
}

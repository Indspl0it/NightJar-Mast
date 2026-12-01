package dev.nightjar.mast.detection.analyzers.support

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RadioPowerChanged
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

class ReplayHistoryTest {
    private fun event(seq: Long, s: Long, radio: Boolean = false): NormalizedEvent {
        val base = NormalizedEvent(seq = seq, ts_elapsed_ns = s * NS_PER_SECOND, sim = 0, confidence = Confidence.CONFIDENCE_MEDIUM, backend = "aosp")
        return if (radio) base.copy(radio_power_changed = RadioPowerChanged(airplane_mode = true)) else base.copy(enforcement_event = EnforcementEvent(txn_id = 1))
    }

    @Test
    fun `an empty history gives known answers`() {
        val history = ReplayHistory()
        assertThat(history.seen("EnforcementEvent", 60.seconds, 100L * NS_PER_SECOND, null)).isFalse()
        assertThat(history.count("EnforcementEvent", 60.seconds, 100L * NS_PER_SECOND, null)).isEqualTo(0)
    }

    @Test
    fun `the window includes its start and only matching types count`() {
        val history = ReplayHistory()
        history.record(event(1, 40))
        history.record(event(2, 50, radio = true))
        val now = 100L * NS_PER_SECOND
        assertThat(history.count("EnforcementEvent", 60.seconds, now, null)).isEqualTo(1)
        assertThat(history.count("EnforcementEvent", 59.seconds, now, null)).isEqualTo(0)
        assertThat(history.count("RadioPowerChanged", null, now, null)).isEqualTo(1)
        assertThat(history.seen("SimChanged", null, now, null)).isFalse()
    }

    @Test
    fun `the checked event and later events at the same time do not count`() {
        val history = ReplayHistory()
        history.record(event(1, 10))
        history.record(event(2, 10))
        history.record(event(3, 10))
        val now = 10L * NS_PER_SECOND
        assertThat(history.count("EnforcementEvent", 60.seconds, now, 2)).isEqualTo(1)
        assertThat(history.count("EnforcementEvent", 60.seconds, now, null)).isEqualTo(3)
        // Events after now never count.
        assertThat(history.count("EnforcementEvent", 60.seconds, 5L * NS_PER_SECOND, null)).isEqualTo(0)
    }

    @Test
    fun `an unknown history or a negative window is unknown`() {
        val history = ReplayHistory()
        history.record(event(1, 10))
        assertThat(history.count("EnforcementEvent", (-1).seconds, 20L * NS_PER_SECOND, null)).isNull()
        history.known = false
        assertThat(history.seen("EnforcementEvent", 60.seconds, 20L * NS_PER_SECOND, null)).isNull()
        assertThat(history.count("EnforcementEvent", 60.seconds, 20L * NS_PER_SECOND, null)).isNull()
    }

    @Test
    fun `an event without a body is not recorded`() {
        val history = ReplayHistory()
        history.record(NormalizedEvent(seq = 1, ts_elapsed_ns = NS_PER_SECOND, sim = 0))
        assertThat(history.count("EnforcementEvent", null, 2L * NS_PER_SECOND, null)).isEqualTo(0)
    }
}

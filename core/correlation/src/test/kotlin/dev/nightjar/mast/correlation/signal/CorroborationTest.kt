package dev.nightjar.mast.correlation.signal

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import org.junit.Test

/** Different phenomena count separately. Repeats of one phenomenon count once. */
class CorroborationTest {

    @Test
    fun `a redirect and a fake base station are two independent strong signals`() {
        val signals = signalsOf(redirect(atNs = 0), fakeBs(atNs = 30 * SECOND_NS))
        assertThat(signals.map { it.signalClass }).containsExactly(SignalClass.STRONG, SignalClass.STRONG)
        assertThat(independentSignals(signals)).hasSize(2)
        assertThat(SignalSummary.of(signals)).isEqualTo(SignalSummary(2, 0, 0, 0, 0))
    }

    @Test
    fun `a redirect, a drop to 2G and a fake base station are still only two strong signals`() {
        val signals = signalsOf(redirect(atNs = 0), netTypeDrop(atNs = MINUTE_NS), fakeBs(atNs = 2 * MINUTE_NS))
        assertThat(SignalSummary.of(signals)).isEqualTo(SignalSummary(2, 0, 0, 0, 0))
    }

    @Test
    fun `repeats of one phenomenon outside the window are two signals but count once`() {
        val signals = signalsOf(pagingRate(atNs = 0), pagingRate(atNs = 5 * MINUTE_NS))
        assertThat(signals).hasSize(2)
        assertThat(SignalSummary.of(signals)).isEqualTo(SignalSummary(0, 1, 0, 0, 0))
    }

    @Test
    fun `a repeat counts once with its highest class`() {
        // A drop to 2G at 0, then a redirect 20 min later: same phenomenon, outside the window.
        val signals = signalsOf(netTypeDrop(atNs = 0), redirect(atNs = 20 * MINUTE_NS))
        assertThat(signals).hasSize(2)
        val independent = independentSignals(signals)
        assertThat(independent.single().signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(SignalSummary.of(signals)).isEqualTo(SignalSummary(1, 0, 0, 0, 0))
    }

    @Test
    fun `the same phenomenon on two SIM slots counts once per SIM slot`() {
        val signals = signalsOf(redirect(sim = SIM_0), redirect(sim = SIM_1))
        assertThat(SignalSummary.of(signals).strong).isEqualTo(2)
    }

    @Test
    fun `two equal signals in the list count once`() {
        val signal = signalsOf(fakeBs()).single()
        assertThat(independentSignals(listOf(signal, signal))).hasSize(1)
        assertThat(SignalSummary.of(listOf(signal, signal)).strong).isEqualTo(1)
    }

    @Test
    fun `weak and excluded evidence never counts as strong`() {
        val signals = signalsOf(
            finding("lonesome_cell", "no_neighbours", RawSeverity.HIGH, "cell.lonesome"),
            finding(
                "no_such_analyzer",
                "x",
                RawSeverity.HIGH,
                FAKE_BS,
                signalClass = SignalClass.STRONG,
            ),
        )
        assertThat(SignalSummary.of(signals)).isEqualTo(SignalSummary(0, 0, 1, 0, 1))
    }

    @Test
    fun `no signals give an empty summary`() {
        assertThat(SignalSummary.of(emptyList())).isEqualTo(SignalSummary(0, 0, 0, 0, 0))
        assertThat(independentSignals(emptyList())).isEmpty()
    }
}

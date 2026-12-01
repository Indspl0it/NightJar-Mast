package dev.nightjar.mast.recorder.replay.fpcheck

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.recorder.replay.runner.ReplaySummary
import dev.nightjar.mast.recorder.replay.runner.SignalVerdictKey
import dev.nightjar.mast.recorder.replay.source.ReplayRange
import org.junit.Test

/** The false-alarm check report: weekly rates per signal and SIM, and pass and fail. */
class FalseAlarmCheckTest {
    private val start = 1_700_000_000_000L

    private fun range(days: Long, sims: Set<Int> = emptySet()) = ReplayRange(start, start + days * DAY_MS, sims)

    private fun summary(vararg counts: Pair<SignalVerdictKey, Long>, dropped: Long = 0) =
        ReplaySummary(signals = mapOf(*counts), signalsDropped = dropped)

    private fun wal(signal: String, sim: Int) = SignalVerdictKey(signal, sim, Verdict.WORTH_A_LOOK)

    private fun likely(signal: String, sim: Int) = SignalVerdictKey(signal, sim, Verdict.LIKELY_ATTACK)

    private fun info(signal: String, sim: Int) = SignalVerdictKey(signal, sim, Verdict.INFO)

    @Test
    fun `a 14 day replay lists the weekly rates per signal and SIM and marks pass and fail`() {
        val report = FalseAlarmCheck.report(
            summary(
                wal("cipher_off", 0) to 2,
                wal("cipher_off", 1) to 4,
                likely("silent_sms", 0) to 1,
                info("paging_burst", 0) to 50,
            ),
            range(14, sims = setOf(0, 1)),
        )

        assertThat(report.days).isEqualTo(14)
        assertThat(report.complete).isTrue()
        val cipher0 = report.rates.single { it.signalKey == "cipher_off" && it.sim == 0 }
        assertThat(cipher0.worthALookPerWeek).isWithin(1e-9).of(1.0)
        assertThat(cipher0.result).isEqualTo(FalseAlarmResult.PASS)
        val cipher1 = report.rates.single { it.signalKey == "cipher_off" && it.sim == 1 }
        assertThat(cipher1.worthALookPerWeek).isWithin(1e-9).of(2.0)
        assertThat(cipher1.result).isEqualTo(FalseAlarmResult.FAIL)
        val silent0 = report.rates.single { it.signalKey == "silent_sms" && it.sim == 0 }
        assertThat(silent0.likelyAttack).isEqualTo(1)
        assertThat(silent0.result).isEqualTo(FalseAlarmResult.FAIL)
        assertThat(report.rates.single { it.signalKey == "silent_sms" && it.sim == 1 }.result).isEqualTo(FalseAlarmResult.PASS)
        assertThat(report.rates.map { it.signalKey }.toSet()).doesNotContain("paging_burst")

        val cipher = report.signals.single { it.signalKey == "cipher_off" }
        assertThat(cipher.worthALookPerWeek).isWithin(1e-9).of(2.0)
        assertThat(cipher.result).isEqualTo(FalseAlarmResult.FAIL)
        assertThat(report.signals.single { it.signalKey == "silent_sms" }.likelyAttack).isEqualTo(1)
    }

    @Test
    fun `the rows are sorted by signal and then SIM`() {
        val report = FalseAlarmCheck.report(
            summary(wal("b_signal", 1) to 1, wal("a_signal", 0) to 1, wal("b_signal", 0) to 1),
            range(7),
        )

        assertThat(report.rates.map { it.signalKey to it.sim })
            .containsExactly("a_signal" to 0, "a_signal" to 1, "b_signal" to 0, "b_signal" to 1).inOrder()
        assertThat(report.signals.map { it.signalKey }).containsExactly("a_signal", "b_signal").inOrder()
    }

    @Test
    fun `exactly one suspicious per week passes and a little more fails`() {
        val atLimit = FalseAlarmCheck.report(summary(wal("s", 0) to 7), range(49))
        val over = FalseAlarmCheck.report(summary(wal("s", 0) to 8), range(49))

        assertThat(atLimit.signals.single().result).isEqualTo(FalseAlarmResult.PASS)
        assertThat(over.signals.single().result).isEqualTo(FalseAlarmResult.FAIL)
    }

    @Test
    fun `a replay shorter than 7 days decides nothing, even with counts that would fail`() {
        val report = FalseAlarmCheck.report(summary(likely("s", 0) to 3), range(6))

        assertThat(report.days).isEqualTo(6)
        assertThat(report.rates.single().result).isEqualTo(FalseAlarmResult.NOT_DECIDED)
        assertThat(report.signals.single().result).isEqualTo(FalseAlarmResult.NOT_DECIDED)
    }

    @Test
    fun `an expected signal without incidents gets a passing row on each SIM`() {
        val report = FalseAlarmCheck.report(summary(), range(7, sims = setOf(0, 1)), expectedSignals = setOf("quiet", " "))

        assertThat(report.rates.map { it.signalKey to it.sim }).containsExactly("quiet" to 0, "quiet" to 1)
        assertThat(report.rates.map { it.result }.toSet()).containsExactly(FalseAlarmResult.PASS)
        assertThat(report.signals.single().result).isEqualTo(FalseAlarmResult.PASS)
    }

    @Test
    fun `an expected signal without any SIM in range or counts still gets one row`() {
        val report = FalseAlarmCheck.report(summary(), range(7), expectedSignals = setOf("quiet"))

        assertThat(report.rates).isEmpty()
        assertThat(report.signals.single().result).isEqualTo(FalseAlarmResult.PASS)
    }

    @Test
    fun `dropped counts never give a pass but keep a fail`() {
        val report = FalseAlarmCheck.report(
            summary(wal("low", 0) to 1, likely("high", 0) to 1, dropped = 5),
            range(7),
        )

        assertThat(report.complete).isFalse()
        assertThat(report.signals.single { it.signalKey == "low" }.result).isEqualTo(FalseAlarmResult.NOT_DECIDED)
        assertThat(report.signals.single { it.signalKey == "high" }.result).isEqualTo(FalseAlarmResult.FAIL)
    }

    @Test
    fun `a SIM filter leaves out the counts of other SIMs`() {
        val report = FalseAlarmCheck.report(summary(likely("s", 1) to 2), range(7, sims = setOf(0)))

        assertThat(report.rates.single().sim).isEqualTo(0)
        assertThat(report.signals.single().result).isEqualTo(FalseAlarmResult.PASS)
    }

    private companion object {
        const val DAY_MS = 86_400_000L
    }
}

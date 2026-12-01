package dev.nightjar.mast.correlation.verdict

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.Verdict
import org.junit.Test

/** The rule table rows, the gate step and the rising rule. */
class VerdictEngineTest {
    private val downgrade = listOf(VerdictEngine.DOWNGRADE_TAG)

    private fun verdictOf(vararg signals: VerdictSignal): Verdict = VerdictEngine.evaluate(signals.toList()).verdict

    @Test
    fun row01_twoStrong_isLikelyAttack() {
        assertThat(verdictOf(s("null_cipher"), s("id_req_imsi_pre_sec"))).isEqualTo(Verdict.LIKELY_ATTACK)
    }

    @Test
    fun row02_strongAndMedium_isLikelyAttack() {
        assertThat(verdictOf(s("null_cipher"), m("redirect_2g"))).isEqualTo(Verdict.LIKELY_ATTACK)
    }

    @Test
    fun row03_strongWithTwoWeakOnItsCell_isLikelyAttack() {
        assertThat(verdictOf(s("cloned_cell", CELL_A), w("new_tower", CELL_A), w("no_neighbours", CELL_A)))
            .isEqualTo(Verdict.LIKELY_ATTACK)
    }

    @Test
    fun row04_strongWithOneWeakOnItsCell_isWorthALook() {
        assertThat(verdictOf(s("cloned_cell", CELL_A), w("new_tower", CELL_A), w("no_neighbours", CELL_B)))
            .isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun row05_oneStrong_isWorthALook() {
        assertThat(verdictOf(s("id_req_imsi_pre_sec"))).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun row06_oneStrongWithOneWeakOnTheSameCell_isWorthALook() {
        assertThat(verdictOf(s("id_req_imsi_pre_sec", CELL_A), w("new_tower", CELL_A))).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun row07_twoMedium_isWorthALook() {
        assertThat(verdictOf(m("imsi_paging"), m("paging_5x"))).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun row08_mediumWithWeakOnItsCell_isWorthALook() {
        assertThat(verdictOf(m("redirect_2g", CELL_A), w("new_tower", CELL_A))).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun row09_oneMedium_isInfo() {
        assertThat(verdictOf(m("redirect_2g"))).isEqualTo(Verdict.INFO)
    }

    @Test
    fun row10_weakAlone_isInfo() {
        assertThat(verdictOf(w("no_neighbours", CELL_A), w("tac_mismatch", CELL_A), w("strong_signal", CELL_A)))
            .isEqualTo(Verdict.INFO)
    }

    @Test
    fun row11_oneStrongKeyRepeated_countsOnce() {
        val repeats = listOf(s("null_cipher", atNs = 0L), s("null_cipher", atNs = 5L), s("null_cipher", atNs = 9L))
        val result = VerdictEngine.evaluate(repeats)
        assertThat(result.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(result.strong).isEqualTo(1)
    }

    @Test
    fun row12_attachWindowLowersOneStep() {
        val gate = listOf(fired(GateId.ATTACH_WINDOW))
        val signals = listOf(s("null_cipher", gates = gate), s("id_req_imsi_pre_sec", gates = gate))
        val result = VerdictEngine.evaluate(signals)
        assertThat(result.verdictBeforeGates).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(result.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(result.harmlessGates).containsExactly(GateId.ATTACH_WINDOW)
    }

    @Test
    fun row13_twoGatesStillLowerOnlyOneStep() {
        val gates = listOf(fired(GateId.ATTACH_WINDOW), fired(GateId.ROAMING_FOREIGN_PLMN))
        val signals = listOf(s("null_cipher", gates = gates), s("id_req_imsi_pre_sec", gates = gates))
        val result = VerdictEngine.evaluate(signals)
        assertThat(result.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(result.harmlessGates).containsExactly(GateId.ATTACH_WINDOW, GateId.ROAMING_FOREIGN_PLMN)
    }

    @Test
    fun row14_attachWindowLowersOneStrongToInfo() {
        val gate = listOf(fired(GateId.ATTACH_WINDOW))
        assertThat(verdictOf(s("id_req_imsi_pre_sec", gates = gate))).isEqualTo(Verdict.INFO)
    }

    @Test
    fun row15_twoGNormalHereLowersADowngrade() {
        val gate = listOf(fired(GateId.TWO_G_NORMAL_HERE))
        assertThat(verdictOf(m("redirect_2g", CELL_A, downgrade, gate), w("new_tower", CELL_A))).isEqualTo(Verdict.INFO)
    }

    @Test
    fun row16_twoGNormalHereDoesNotCoverNullCipher() {
        val gate = listOf(fired(GateId.TWO_G_NORMAL_HERE))
        val result = VerdictEngine.evaluate(listOf(s("null_cipher"), m("redirect_2g", tags = downgrade, gates = gate)))
        assertThat(result.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(result.gates.single().applicable).isFalse()
        assertThat(result.harmlessGates).containsExactly(GateId.TWO_G_NORMAL_HERE)
    }

    @Test
    fun row17_twoGNotLearnedHereDoesNotFire() {
        val gate = listOf(notFired(GateId.TWO_G_NORMAL_HERE))
        val result = VerdictEngine.evaluate(listOf(s("redirect_2g_pre_security", tags = downgrade, gates = gate)))
        assertThat(result.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(result.gates.single().fired).isFalse()
        assertThat(result.harmlessGates).isEmpty()
    }

    @Test
    fun row18_learningSignalIsExcluded() {
        val result = VerdictEngine.evaluate(listOf(m("paging_5x", learning = true), m("imsi_paging")))
        assertThat(result.verdict).isEqualTo(Verdict.INFO)
        assertThat(result.excluded.single().second).isEqualTo(VerdictExclusion.LEARNING)
    }

    @Test
    fun aWeakWithoutAKnownCellIsNeverOnTheSameTower() {
        assertThat(verdictOf(s("cloned_cell"), w("new_tower"), w("no_neighbours"))).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun corroborationNeverCounts() {
        val corroboration = VerdictSignal(signalOf(verdictFinding("witness", SignalClass.CORROBORATION)))
        assertThat(VerdictEngine.evaluate(listOf(m("redirect_2g"), corroboration)).counted).hasSize(1)
    }

    @Test
    fun twoRestartsOfOneCrashCountOnce() {
        val crash = listOf("crash_id:17")
        val restart = VerdictSignal(signalOf(verdictFinding("modem_restart", SignalClass.STRONG, tags = crash)))
        val crashOnCell = VerdictSignal(signalOf(verdictFinding("crash_on_cell", SignalClass.STRONG, tags = crash)))
        val result = VerdictEngine.evaluate(listOf(restart, crashOnCell))
        assertThat(result.strong).isEqualTo(1)
        assertThat(result.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun aKeyCountsWithItsStrongestClass() {
        val weakFirst = VerdictSignal(signalOf(verdictFinding("redirect_2g", SignalClass.WEAK)))
        val result = VerdictEngine.evaluate(listOf(weakFirst, m("redirect_2g"), m("imsi_paging")))
        assertThat(result.medium).isEqualTo(2)
        assertThat(result.weak).isEqualTo(0)
    }

    @Test
    fun aGateChangeReplacesTheRecordedResult() {
        val gate = listOf(notFired(GateId.ATTACH_WINDOW))
        val signals = listOf(s("null_cipher", gates = gate), s("id_req_imsi_pre_sec", gates = gate))
        assertThat(VerdictEngine.evaluate(signals).verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(VerdictEngine.evaluate(signals, mapOf(GateId.ATTACH_WINDOW to true)).verdict)
            .isEqualTo(Verdict.WORTH_A_LOOK)
    }

    @Test
    fun aGateOnlySomeStrongSignalsEvaluatedIsNotApplicable() {
        val result = VerdictEngine.evaluate(
            listOf(s("null_cipher", gates = listOf(fired(GateId.ATTACH_WINDOW))), s("id_req_imsi_pre_sec")),
        )
        assertThat(result.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(result.harmlessGates).containsExactly(GateId.ATTACH_WINDOW)
    }

    @Test
    fun trackerVerdictOnlyRisesAndAGateThatStopsFiringRestores() {
        val tracker = VerdictTracker()
        val gate = listOf(fired(GateId.ATTACH_WINDOW))
        val signals = listOf(s("null_cipher", gates = gate), s("id_req_imsi_pre_sec", gates = gate))

        assertThat(tracker.update(signals).verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        val stopped = mapOf(GateId.ATTACH_WINDOW to false)
        val firedAgain = mapOf(GateId.ATTACH_WINDOW to true)
        assertThat(tracker.update(signals, stopped).verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(tracker.update(signals, firedAgain).verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(tracker.update(listOf(s("null_cipher"))).verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(tracker.current).isEqualTo(Verdict.LIKELY_ATTACK)
    }

    @Test
    fun trackerEvidenceComesFromTheEvaluationThatSetTheVerdict() {
        val tracker = VerdictTracker()
        val gate = listOf(notFired(GateId.ATTACH_WINDOW))
        val attack = listOf(s("null_cipher", gates = gate), s("id_req_imsi_pre_sec", gates = gate))
        val likely = tracker.update(attack)
        assertThat(likely.verdict).isEqualTo(Verdict.LIKELY_ATTACK)

        // The gate fires: the new evaluation is lowered to Suspicious. The held verdict stays
        // Threat, and so does its evidence: not lowered, no harmless line, both strong signals.
        val gated = tracker.update(attack, mapOf(GateId.ATTACH_WINDOW to true))
        assertThat(gated.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(gated.lowered).isFalse()
        assertThat(gated.harmlessGates).isEmpty()
        assertThat(gated.strong).isEqualTo(2)
        assertThat(gated).isEqualTo(likely)

        // Only one strong signal is left (Suspicious): the evidence of Threat stays.
        val single = tracker.update(listOf(s("null_cipher")))
        assertThat(single.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(single.strong).isEqualTo(2)
        assertThat(tracker.evidence).isEqualTo(likely)
    }

    @Test
    fun trackerTakesTheNewEvidenceOnATieAndNeverLowersTheVerdictBeforeGates() {
        val tracker = VerdictTracker()
        val gate = listOf(fired(GateId.ATTACH_WINDOW))
        val gated = listOf(s("null_cipher", gates = gate), s("id_req_imsi_pre_sec", gates = gate))
        val lowered = tracker.update(gated)
        assertThat(lowered.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(lowered.verdictBeforeGates).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(lowered.lowered).isTrue()

        // One strong signal alone is also Suspicious, but its verdict before gates is lower: the
        // lowered evaluation stays, so the verdict before gates does not go down.
        assertThat(tracker.update(listOf(s("null_cipher")))).isEqualTo(lowered)

        // The same verdicts again: the newer evaluation wins.
        val again = tracker.update(gated + s("null_cipher", gates = gate))
        assertThat(again.verdictBeforeGates).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(tracker.evidence).isSameInstanceAs(again)
    }
}

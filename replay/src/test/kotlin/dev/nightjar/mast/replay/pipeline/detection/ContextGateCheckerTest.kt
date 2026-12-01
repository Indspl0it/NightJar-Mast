package dev.nightjar.mast.replay.pipeline.detection

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.context.gates.ContextGateProvider
import dev.nightjar.mast.context.gates.WitnessLog
import dev.nightjar.mast.context.gates.WitnessQuery
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.runtime.exec.FindingSubject
import org.junit.Test

class ContextGateCheckerTest {
    private val sim0 = SimSlot(0)
    private val records = ContextRecords(listOf(sim0, SimSlot(1)))
    private val reasons = mutableListOf<String>()

    private val ruleAnswer = GateResult(
        GateId.SECOND_SIM_WITNESS,
        fired = true,
        explanationKey = "second_sim_witness_same",
        evidence = mapOf("result" to "same"),
    )

    private val checker = ContextGateChecker(
        ContextGateProvider(
            records,
            WitnessLog(),
            emptyList(),
            WitnessQuery { _, reason, _, _, _ ->
                reasons += reason
                ruleAnswer
            },
        ),
    )

    @Test
    fun `the finding reason reaches the witness rule query`() {
        val subject = FindingSubject(1_000L, listOf("downgrade"), "lte:001-01:1", "downgrade_to_2g")
        val results = checker.check(listOf(GateId.SECOND_SIM_WITNESS), sim0, GuardContext.NOTHING_KNOWN, subject)

        assertThat(reasons).containsExactly("downgrade_to_2g")
        assertThat(results).containsExactly(ruleAnswer)
    }

    @Test
    fun `a subject without a reason never asks the rule query`() {
        val subject = FindingSubject(1_000L, listOf("downgrade"), "lte:001-01:1")
        val results = checker.check(listOf(GateId.SECOND_SIM_WITNESS), sim0, GuardContext.NOTHING_KNOWN, subject)

        assertThat(reasons).isEmpty()
        assertThat(results.single().fired).isFalse()
    }
}

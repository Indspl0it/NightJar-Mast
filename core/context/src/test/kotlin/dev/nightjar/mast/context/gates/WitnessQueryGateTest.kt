package dev.nightjar.mast.context.gates

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.context.state.ContextRecord
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.Ev
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.RegistrationState
import org.junit.Test

class WitnessQueryGateTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)
    private val home = Plmn("001", "01")
    private val other = Plmn("001", "02")
    private val cluster = "lte:001-01:1"
    private val reason = "downgrade_to_2g"

    private val records = ContextRecords(listOf(sim0, sim1))
    private val witnesses = WitnessLog()

    private class Call(val sim: SimSlot, val reason: String, val at: Long, val own: ContextRecord?, val other: ContextRecord?)

    private val calls = mutableListOf<Call>()

    private fun gates(answer: GateResult?): ContextGates {
        val query = WitnessQuery { sim, why, at, own, otherRecord ->
            calls += Call(sim, why, at, own, otherRecord)
            answer
        }
        return ContextGateProvider(records, witnesses, emptyList(), query).gates(sim0)
    }

    private fun registerHome(at: Long, sim: Int, plmn: Plmn) {
        records.apply(Ev.registration(at, RegistrationState.State.STATE_REGISTERED_HOME, sim, mcc = plmn.mcc, mnc = plmn.mnc))
    }

    private val ruleFired = GateResult(
        GateId.SECOND_SIM_WITNESS,
        fired = true,
        explanationKey = "second_sim_witness_same",
        evidence = mapOf("result" to "same", "rule" to "test_rule"),
    )

    @Test
    fun `the rule query answers first when the subject gives a reason`() {
        registerHome(T, sim = 0, plmn = home)
        registerHome(T, sim = 1, plmn = other)
        val result = gates(ruleFired).evaluate(GateId.SECOND_SIM_WITNESS, T + S, GateSubject(listOf("downgrade"), cluster, reason))

        assertThat(result).isEqualTo(ruleFired)
        val call = calls.single()
        assertThat(call.sim).isEqualTo(sim0)
        assertThat(call.reason).isEqualTo(reason)
        assertThat(call.at).isEqualTo(T + S)
        assertThat(call.own?.sim).isEqualTo(sim0)
        assertThat(call.other?.sim).isEqualTo(sim1)
    }

    @Test
    fun `no rule for the reason falls back to the witness log`() {
        registerHome(T, sim = 0, plmn = home)
        witnesses.record(BehaviourObservation(sim1, other, "downgrade", cluster, T + M))
        val result = gates(answer = null).evaluate(GateId.SECOND_SIM_WITNESS, T + 2 * M, GateSubject(listOf("downgrade"), cluster, reason))

        assertThat(calls).hasSize(1)
        assertThat(result.fired).isTrue()
        assertThat(result.evidence).containsEntry("witness_sim", "1")
    }

    @Test
    fun `a subject without a reason never asks the rule query`() {
        registerHome(T, sim = 0, plmn = home)
        gates(ruleFired).evaluate(GateId.SECOND_SIM_WITNESS, T + S, GateSubject(listOf("downgrade"), cluster))
        gates(ruleFired).evaluate(GateId.SECOND_SIM_WITNESS, T + S, GateSubject(listOf("downgrade"), cluster, " "))

        assertThat(calls).isEmpty()
    }

    @Test
    fun `a result for another gate reads unknown, never fired`() {
        val wrong = ruleFired.copy(id = GateId.HOME_NETWORK)
        val result = gates(wrong).evaluate(GateId.SECOND_SIM_WITNESS, T + S, GateSubject(listOf("downgrade"), cluster, reason))

        assertThat(result.fired).isFalse()
        assertThat(result.explanationKey).isEqualTo(GateKeys.UNKNOWN)
    }

    @Test
    fun `a throwing rule query reads unknown, never fired`() {
        val query = WitnessQuery { _, _, _, _, _ -> error("query failed") }
        val result = ContextGateProvider(records, witnesses, emptyList(), query).gates(sim0)
            .evaluate(GateId.SECOND_SIM_WITNESS, T + S, GateSubject(listOf("downgrade"), cluster, reason))

        assertThat(result.fired).isFalse()
        assertThat(result.explanationKey).isEqualTo(GateKeys.UNKNOWN)
    }

    @Test
    fun `on a single SIM phone the query gets no other record`() {
        val single = ContextRecords(listOf(sim0))
        var otherSeen: ContextRecord? = ContextRecord(sim1)
        val query = WitnessQuery { _, _, _, _, otherRecord ->
            otherSeen = otherRecord
            null
        }
        ContextGateProvider(single, witnesses, emptyList(), query).gates(sim0)
            .evaluate(GateId.SECOND_SIM_WITNESS, T + S, GateSubject(listOf("downgrade"), cluster, reason))

        assertThat(otherSeen).isNull()
    }
}

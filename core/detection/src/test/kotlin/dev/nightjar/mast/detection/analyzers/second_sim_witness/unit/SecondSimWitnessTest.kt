package dev.nightjar.mast.detection.analyzers.second_sim_witness.unit

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.second_sim_witness.SecondSimWitness
import dev.nightjar.mast.detection.analyzers.second_sim_witness.SimView
import dev.nightjar.mast.detection.analyzers.second_sim_witness.WitnessOutcome
import dev.nightjar.mast.detection.analyzers.second_sim_witness.WitnessRules
import dev.nightjar.mast.detection.analyzers.second_sim_witness.WitnessRulesResult
import dev.nightjar.mast.detection.analyzers.support.moduleFile
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SystemInfoObserved
import org.junit.Test

/** The witness query on the bundled witness rules. Synthetic networks 001-01 and 001-02 only. */
class SecondSimWitnessTest {
    private val rules = (WitnessRules.parse(moduleFile("src/main/assets/${WitnessRules.ASSET}").readText()) as WitnessRulesResult.Ok).rules
    private val witness = SecondSimWitness(rules)
    private var seq = 0L

    private val sim1 = SimView(SimSlot(0), HOME_A, registered = true)
    private val sim2 = SimView(SimSlot(1), HOME_B, registered = true)

    private fun finding(reason: String, sim: Int, s: Long, signalClass: SignalClass = SignalClass.MEDIUM) = Finding(
        analyzerId = "test_detector",
        analyzerVersion = 1,
        sim = SimSlot(sim),
        rawSeverity = RawSeverity.LOW,
        signalClass = signalClass,
        incidentType = IncidentType.FORCED_2G,
        reason = reason,
        signalKey = "test_detector.$reason",
        phenomenon = "test_detector.$reason",
        tags = emptyList(),
        clusterKey = Finding.NO_CLUSTER,
        evidenceSeqs = listOf(1L),
        gatesEvaluated = emptyList(),
        rateBased = false,
        confidence = Confidence.CONFIDENCE_MEDIUM,
        cellKey = null,
        tsElapsedNs = s * SECOND,
        tsEpochMs = 0L,
    )

    private fun registration(sim: Int, s: Long, net: NetType, state: RegistrationState.State = RegistrationState.State.STATE_REGISTERED_HOME) =
        NormalizedEvent(seq = ++seq, ts_elapsed_ns = s * SECOND, sim = sim, registration_state = RegistrationState(state = state, net_type = net))

    private fun sib(sim: Int, s: Long, tag: Int, barred: Boolean = false) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = s * SECOND,
        sim = sim,
        system_info_observed = SystemInfoObserved(sib = "SIB1", cell = CELL_B, value_tag = tag, barred = barred),
    )

    @Test
    fun theBundledConfigParses() {
        assertThat(rules.rules.map { it.id }).containsExactly("network_wide_service", "network_wide_cell_change", "both_sims_lost_service", "targeted_protocol_evidence").inOrder()
        assertThat(rules.ruleFor("dereg_good_radio")?.lowers).isFalse()
        assertThat(rules.ruleFor("dropped_to_2g")?.windowNs).isEqualTo(120 * SECOND)
        assertThat(rules.ruleFor("sib_flip_flop")?.windowNs).isEqualTo(600 * SECOND)
        assertThat(rules.ruleFor("null_security")?.lowers).isFalse()
        assertThat(rules.ruleFor("unlisted_key")).isNull()
    }

    @Test
    fun aRedirectTo2gWithTheOtherSimLosingNrIsSameAndLowersOneStep() {
        witness.observe(registration(1, 100, NetType.NET_TYPE_NR_SA))
        witness.observe(registration(1, 150, NetType.NET_TYPE_LTE))
        val signal = finding("dropped_to_2g", 0, 200)

        val result = witness.query(signal, sim1, sim2, nowNs = 400 * SECOND)

        assertThat(result.outcome).isEqualTo(WitnessOutcome.SAME)
        assertThat(result.lowers).isTrue()
        assertThat(result.settled).isTrue()
        assertThat(result.gateResult.id).isEqualTo(GateId.SECOND_SIM_WITNESS)
        assertThat(result.gateResult.fired).isTrue()
        assertThat(result.gateResult.explanationKey).isEqualTo("second_sim_witness_same")
        assertThat(result.gateResult.evidence).containsEntry("delta_s", "50")
    }

    @Test
    fun aStrongNullCipherSeenOnBothSimsIsRecordedButNeverLowered() {
        witness.observeFinding(finding("null_security", 1, 110, SignalClass.STRONG))
        val signal = finding("null_security", 0, 100, SignalClass.STRONG)

        val result = witness.query(signal, sim1, sim2, nowNs = 300 * SECOND)

        assertThat(result.outcome).isEqualTo(WitnessOutcome.SAME)
        assertThat(result.lowers).isFalse()
        assertThat(result.gateResult.fired).isFalse()
        assertThat(result.gateResult.evidence).containsEntry("result", "same")
        assertThat(result.gateResult.evidence).containsEntry("rule", "targeted_protocol_evidence")
    }

    @Test
    fun aPhoneWithOneSimGivesUnknownAndTheSingleSimText() {
        val result = witness.query(finding("dropped_to_2g", 0, 100), sim1, null, nowNs = 300 * SECOND)

        assertThat(result.outcome).isEqualTo(WitnessOutcome.UNKNOWN)
        assertThat(result.gateResult.fired).isFalse()
        assertThat(result.gateResult.explanationKey).isEqualTo("second_sim_witness_na_single_sim")
        assertThat(result.gateResult.evidence).containsEntry("reason", "single_sim")
    }

    @Test
    fun bothSimsOnTheSameOperatorGiveUnknown() {
        witness.observe(registration(1, 100, NetType.NET_TYPE_NR_SA))
        witness.observe(registration(1, 150, NetType.NET_TYPE_LTE))

        val result = witness.query(finding("dropped_to_2g", 0, 160), sim1, sim2.copy(homePlmn = HOME_A), nowNs = 400 * SECOND)

        assertThat(result.outcome).isEqualTo(WitnessOutcome.UNKNOWN)
        assertThat(result.lowers).isFalse()
        assertThat(result.gateResult.explanationKey).isEqualTo("second_sim_witness_unknown_same_network")
    }

    @Test
    fun anUnknownHomeNetworkGivesUnknown() {
        assertThat(witness.query(finding("dropped_to_2g", 0, 100), sim1.copy(homePlmn = null), sim2, 0).outcome).isEqualTo(WitnessOutcome.UNKNOWN)
        assertThat(witness.query(finding("dropped_to_2g", 0, 100), sim1, sim2.copy(homePlmn = null), 0).outcome).isEqualTo(WitnessOutcome.UNKNOWN)
    }

    @Test
    fun anUnaffectedRegisteredOtherSimIsDifferentAndSettlesAfterTheWindow() {
        val signal = finding("dropped_to_2g", 0, 100)

        val early = witness.query(signal, sim1, sim2, nowNs = 150 * SECOND)
        val late = witness.query(signal, sim1, sim2, nowNs = 220 * SECOND)

        assertThat(early.outcome).isEqualTo(WitnessOutcome.DIFFERENT)
        assertThat(early.settled).isFalse()
        assertThat(late.settled).isTrue()
        assertThat(late.gateResult.fired).isFalse()
        assertThat(late.gateResult.explanationKey).isEqualTo("second_sim_witness_different")
    }

    @Test
    fun anOtherSimThatLostServiceIsSameEvenThoughItIsNotRegisteredNow() {
        witness.observe(registration(1, 90, NetType.NET_TYPE_LTE, RegistrationState.State.STATE_NO_SERVICE))

        val result = witness.query(finding("dereg_good_radio", 0, 100), sim1, sim2.copy(registered = false), 300 * SECOND)

        assertThat(result.outcome).isEqualTo(WitnessOutcome.SAME)
    }

    @Test
    fun anOtherSimWithoutServiceAndNoMatchIsUnknown() {
        val result = witness.query(finding("dropped_to_2g", 0, 100), sim1, sim2.copy(registered = null), 300 * SECOND)

        assertThat(result.outcome).isEqualTo(WitnessOutcome.UNKNOWN)
        assertThat(result.gateResult.evidence).containsEntry("reason", "other_not_registered")
    }

    @Test
    fun aChangeOutsideTheWindowOrOnTheSameSimIsNotAWitness() {
        witness.observe(registration(1, 100, NetType.NET_TYPE_NR_SA))
        witness.observe(registration(1, 200, NetType.NET_TYPE_LTE))
        witness.observe(registration(0, 300, NetType.NET_TYPE_NR_SA))
        witness.observe(registration(0, 330, NetType.NET_TYPE_GSM))

        assertThat(witness.query(finding("dropped_to_2g", 0, 330), sim1, sim2, 600 * SECOND).outcome).isEqualTo(WitnessOutcome.DIFFERENT)
    }

    @Test
    fun aMoveToANewerNetworkTypeIsNotADowngrade() {
        witness.observe(registration(1, 100, NetType.NET_TYPE_LTE))
        witness.observe(registration(1, 110, NetType.NET_TYPE_NR_SA))
        witness.observe(registration(1, 120, NetType.NET_TYPE_IWLAN))

        assertThat(witness.observations()).isEmpty()
    }

    @Test
    fun aSystemInformationChangeOnTheOtherSimsTowerWitnessesACellChange() {
        witness.observe(sib(1, 100, tag = 3))
        witness.observe(sib(1, 400, tag = 4))

        val result = witness.query(finding("sib_flip_flop", 0, 500), sim1, sim2, 2000 * SECOND)

        assertThat(result.outcome).isEqualTo(WitnessOutcome.SAME)
        assertThat(result.lowers).isTrue()
        assertThat(witness.query(finding("sib_flip_flop", 0, 1100), sim1, sim2, 2000 * SECOND).outcome).isEqualTo(WitnessOutcome.DIFFERENT)
    }

    @Test
    fun aBarredCellOrTheSameKindOfFindingOnTheOtherSimWitnessesACellChange() {
        val barred = SecondSimWitness(rules).also { it.observe(sib(1, 100, tag = 1, barred = true)) }
        val flagged = SecondSimWitness(rules).also { it.observeFinding(finding("sib_flip_flop", 1, 100)) }

        assertThat(barred.query(finding("sib_flip_flop", 0, 150), sim1, sim2, 0).outcome).isEqualTo(WitnessOutcome.SAME)
        assertThat(flagged.query(finding("sib_flip_flop", 0, 150), sim1, sim2, 0).outcome).isEqualTo(WitnessOutcome.SAME)
    }

    @Test
    fun anUnlistedSignalIsRecordedOnlyAndNeverLowered() {
        witness.observeFinding(finding("new_signal", 1, 100))

        val result = witness.query(finding("new_signal", 0, 100), sim1, sim2, 0)

        assertThat(result.outcome).isEqualTo(WitnessOutcome.UNKNOWN)
        assertThat(result.lowers).isFalse()
        assertThat(result.ruleId).isNull()
    }

    @Test
    fun withoutRulesEveryResultIsUnknown() {
        val result = SecondSimWitness(null).query(finding("dropped_to_2g", 0, 100), sim1, sim2, 0)

        assertThat(result.outcome).isEqualTo(WitnessOutcome.UNKNOWN)
        assertThat(result.gateResult.explanationKey).isEqualTo(SecondSimWitness.FALLBACK_KEY)
    }

    @Test
    fun badQueriesGiveUnknown() {
        assertThat(witness.query(finding("dropped_to_2g", 1, 100), sim1, sim2, 0).outcome).isEqualTo(WitnessOutcome.UNKNOWN)
        assertThat(witness.query(finding("dropped_to_2g", 0, 100), sim1, sim1, 0).outcome).isEqualTo(WitnessOutcome.UNKNOWN)
        val device = finding("dropped_to_2g", 0, 100).copy(sim = SimSlot.DEVICE)
        assertThat(witness.query(device, sim1, sim2, 0).outcome).isEqualTo(WitnessOutcome.UNKNOWN)
    }

    @Test
    fun deviceWideInputIsIgnored() {
        witness.observe(registration(-1, 100, NetType.NET_TYPE_LTE, RegistrationState.State.STATE_NO_SERVICE))
        witness.observeFinding(finding("dropped_to_2g", 0, 100).copy(sim = SimSlot.DEVICE))

        assertThat(witness.observations()).isEmpty()
    }

    @Test
    fun theLogIsBoundedBySizeAndAge() {
        val small = SecondSimWitness(rules, maxObservations = 4, maxAgeNs = 100 * SECOND)
        for (i in 0 until 10) small.observeFinding(finding("k$i", 1, i.toLong()))
        assertThat(small.observations().map { it.signalKey }).containsExactly("k6", "k7", "k8", "k9").inOrder()

        small.observeFinding(finding("late", 1, 500))
        assertThat(small.observations().map { it.signalKey }).containsExactly("late")
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        val HOME_A = Plmn("001", "01")
        val HOME_B = Plmn("001", "02")
        val CELL_B = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "02", tac_or_lac = 1, cell_id = 512)
    }
}

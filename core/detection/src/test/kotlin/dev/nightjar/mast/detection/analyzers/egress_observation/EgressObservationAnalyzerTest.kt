package dev.nightjar.mast.detection.analyzers.egress_observation

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.detection.SimContextSummary
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
import nightjar.contract.v1.CarrierPrivilegeObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EgressObserved
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

class EgressObservationAnalyzerTest {

    private val analyzer = EgressObservationAnalyzer()

    @Test
    fun `a tick has no time-based work so there is no deadline`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()
    }

    private val ctx = replaySimContext()
    private var seq = 0L

    private fun egress(host: String, uid: Int = 10_123, port: Int = 443, sim: Int = -1, cleartext: Boolean = false) =
        NormalizedEvent(
            seq = ++seq,
            ts_elapsed_ns = seq * 1_000_000_000L,
            ts_wall_ms = 1_700_000_000_000L + seq,
            sim = sim,
            confidence = Confidence.CONFIDENCE_HIGH,
            egress_observed = EgressObserved(
                uid = uid,
                package_ = "com.example.watched",
                host = host,
                port = port,
                protocol = EgressObserved.Protocol.PROTOCOL_TCP,
                bytes = 1_200L,
                cleartext_http = cleartext,
            ),
        )

    private fun run(events: List<NormalizedEvent>, context: SimContext = ctx): List<Finding> {
        var state = analyzer.initialState()
        val out = ArrayList<Finding>()
        for (e in events) {
            val step = analyzer.onEvent(e, context, state, e.ts_elapsed_ns)
            state = step.state
            out += step.findings
        }
        return out
    }

    @Test
    fun descriptorCopyMatchesTheAsset() {
        assertThat(analyzer.descriptor).isEqualTo(AnalyzerDescriptorYaml.decode(BundledAnalyzers.text("egress-observation")))
    }

    @Test
    fun eachNewDestinationGivesOneInformationFinding() {
        val findings = run(listOf(egress("a.example.test"), egress("A.example.test"), egress("b.example.test", cleartext = true)))

        assertThat(findings).hasSize(2)
        val first = findings.first()
        assertThat(first.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(first.signalClass).isEqualTo(SignalClass.CORROBORATION)
        assertThat(first.incidentType).isEqualTo(IncidentType.INFO_ONLY)
        assertThat(first.tags).containsAtLeast("uid:10123", "host:a.example.test", "port:443", "protocol:tcp")
        assertThat(findings.last().tags).contains(EgressObservationAnalyzer.CLEARTEXT_TAG)
    }

    @Test
    fun theSameHostOnAnotherPortIsNew() {
        assertThat(run(listOf(egress("a.example.test"), egress("a.example.test", port = 80)))).hasSize(2)
    }

    @Test
    fun aFullTableSaysSoOnceAndThenStaysQuiet() {
        val events = (0..EgressObservationAnalyzer.MAX_DESTINATIONS_PER_UID + 2).map { egress("h$it.example.test") }

        val findings = run(events)

        assertThat(findings).hasSize(EgressObservationAnalyzer.MAX_DESTINATIONS_PER_UID + 1)
        assertThat(findings.last().tags).containsExactly(EgressObservationAnalyzer.TABLE_FULL_TAG)
    }

    @Test
    fun aDeviceEventIsRecordedOnlyInTheLaneOfTheLowestSim() {
        val second = replaySimContext(SimSlot(1)).copy(
            otherSim = SimContextSummary(SimSlot(0), null, null, null, null, null, roaming = false),
        )

        assertThat(run(listOf(egress("a.example.test")), second)).isEmpty()
        assertThat(run(listOf(egress("a.example.test", sim = 1)), second)).hasSize(1)
    }

    @Test
    fun eachNewCarrierPrivilegeGivesOneFinding() {
        val privilege = NormalizedEvent(
            seq = 1,
            sim = -1,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            carrier_privilege_observed = CarrierPrivilegeObserved(
                package_ = "com.example.carrier",
                rule_source = CarrierPrivilegeObserved.RuleSource.RULE_SOURCE_UICC_ARA,
                unknown_signer = true,
            ),
        )

        val findings = run(listOf(privilege, privilege.copy(seq = 2)))

        assertThat(findings).hasSize(1)
        assertThat(findings.single().tags)
            .containsExactly("carrier_privilege:com.example.carrier", "rule_source:uicc_ara", "unknown_signer")
    }

    @Test
    fun lowConfidenceEventsAreIgnored() {
        assertThat(run(listOf(egress("a.example.test").copy(confidence = Confidence.CONFIDENCE_LOW)))).isEmpty()
    }

    @Test
    fun stateRoundTripsAndABrokenStateStartsEmpty() {
        val state = EgressState(mapOf(1 to setOf(2L, 3L)), setOf(4L), fullReported = true)

        assertThat(EgressState.decode(state.encode())).isEqualTo(state)
        assertThat(EgressState.decode(byteArrayOf(7))).isEqualTo(EgressState())
    }
}

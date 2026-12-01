package dev.nightjar.mast.core.api.model.detection

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import org.junit.Test
import kotlin.test.assertFailsWith

class FindingTest {

    @Test
    fun findingHoldsEveryField() {
        val finding = testFinding()

        assertThat(finding.analyzerId).isEqualTo("null_cipher")
        assertThat(finding.analyzerVersion).isEqualTo(1)
        assertThat(finding.sim).isEqualTo(SimSlot(0))
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.HIGH)
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(finding.incidentType).isEqualTo(IncidentType.ENCRYPTION_OFF)
        assertThat(finding.reason).isEqualTo("reason_null_cipher")
        assertThat(finding.signalKey).isEqualTo("null_cipher")
        assertThat(finding.phenomenon).isEqualTo("ciphering_off")
        assertThat(finding.tags).containsExactly("encryption")
        assertThat(finding.clusterKey).isEqualTo("lte:001-01:1")
        assertThat(finding.evidenceSeqs).containsExactly(10L, 11L).inOrder()
        assertThat(finding.gatesEvaluated.map { it.id })
            .containsExactly(GateId.ATTACH_WINDOW, GateId.TWO_G_NORMAL_HERE).inOrder()
        assertThat(finding.rateBased).isFalse()
        assertThat(finding.confidence).isEqualTo(Confidence.CONFIDENCE_HIGH)
        assertThat(finding.cellKey).isEqualTo(TEST_CELL)
        assertThat(finding.tsElapsedNs).isEqualTo(1_000L)
        assertThat(finding.tsEpochMs).isEqualTo(TEST_EPOCH_MS)
    }

    @Test
    fun gateResultHoldsIdFiredExplanationAndEvidence() {
        val result = testFinding().gateResult(GateId.TWO_G_NORMAL_HERE)

        assertThat(result).isNotNull()
        assertThat(result?.fired).isTrue()
        assertThat(result?.explanationKey).isEqualTo("gate_two_g_normal_here")
        assertThat(result?.evidence).containsExactly("reason", "days_used", "days_seen", "4")
        assertThat(testFinding().gateResult(GateId.ATTACH_WINDOW)?.fired).isFalse()
        assertThat(testFinding().gateResult(GateId.COVERAGE_HOLE)).isNull()
    }

    @Test
    fun gateResultRejectsBlankExplanationKey() {
        assertFailsWith<IllegalArgumentException> {
            GateResult(GateId.ARRIVAL, fired = true, explanationKey = " ", evidence = emptyMap())
        }
    }

    @Test
    fun deviceFindingUsesTheDeviceSlotAndNoCluster() {
        val finding = testFinding(sim = SimSlot.DEVICE).copy(clusterKey = Finding.NO_CLUSTER, cellKey = null)

        assertThat(finding.sim.isDevice).isTrue()
        assertThat(finding.clusterKey).isEqualTo("none")
        assertThat(finding.cellKey).isNull()
    }

    @Test
    fun findingRejectsInvalidValues() {
        val finding = testFinding()
        assertFailsWith<IllegalArgumentException> { finding.copy(analyzerId = " ") }
        assertFailsWith<IllegalArgumentException> { finding.copy(analyzerVersion = -1) }
        assertFailsWith<IllegalArgumentException> { finding.copy(reason = "") }
        assertFailsWith<IllegalArgumentException> { finding.copy(signalKey = "") }
        assertFailsWith<IllegalArgumentException> { finding.copy(phenomenon = " ") }
        assertFailsWith<IllegalArgumentException> { finding.copy(clusterKey = "") }
        assertFailsWith<IllegalArgumentException> { finding.copy(evidenceSeqs = emptyList()) }
        assertFailsWith<IllegalArgumentException> {
            finding.copy(confidence = Confidence.CONFIDENCE_UNSPECIFIED)
        }
        assertFailsWith<IllegalArgumentException> {
            finding.copy(gatesEvaluated = finding.gatesEvaluated + finding.gatesEvaluated.first())
        }
        assertFailsWith<IllegalArgumentException> { finding.copy(tsEpochMs = -1L) }
    }

    @Test
    fun findingFromAnEarlierBootCanHaveANegativeElapsedTime() {
        val earlier = testFinding(tsElapsedNs = -5_000_000_000L)

        assertThat(earlier.tsElapsedNs).isLessThan(0L)
        assertThat(earlier.tsEpochMs).isEqualTo(TEST_EPOCH_MS)
    }

    @Test
    fun canonicalCellKeySurvivesAWireRoundTrip() {
        // Canonical cell key text "lte:001-01:1:256": network type, test network, area code, cell ID.
        val canonical = CellKey(
            net_type = NetType.NET_TYPE_LTE,
            mcc = "001",
            mnc = "01",
            tac_or_lac = 1,
            cell_id = 256L,
        )
        val finding = testFinding().copy(cellKey = canonical)

        val decoded = CellKey.ADAPTER.decode(CellKey.ADAPTER.encode(canonical))

        assertThat(decoded).isEqualTo(canonical)
        assertThat(decoded.mcc).isEqualTo("001")
        assertThat(decoded.mnc).isEqualTo("01")
        assertThat(decoded.pci).isNull()
        assertThat(decoded.arfcn).isNull()
        assertThat(finding.copy(cellKey = decoded)).isEqualTo(finding)
    }
}

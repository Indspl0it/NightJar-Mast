package dev.nightjar.mast.detection.analyzers.weaker_2g_cipher

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.fixtures.ExpectedFinding
import dev.nightjar.mast.core.api.fixtures.FixtureReader
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.detection.runtime.exec.ActivationInputs
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import dev.nightjar.mast.detection.runtime.exec.simContext
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SecurityModeObserved
import org.junit.Test
import java.io.File
import java.nio.file.Paths

class Weaker2gCipherAnalyzerTest {
    private val analyzer = Weaker2gCipherAnalyzer()
    private var seq = 0L

    private fun run(events: List<NormalizedEvent>, ctx: SimContext = simContext().copy(cellKey = null)): List<Finding> =
        runFrom(null, events, ctx)

    private fun runFrom(
        start: Weaker2gCipherState?,
        events: List<NormalizedEvent>,
        ctx: SimContext = simContext().copy(cellKey = null),
    ): List<Finding> {
        var state = start?.encode() ?: analyzer.initialState()
        val findings = mutableListOf<Finding>()
        for (event in events) {
            val step = analyzer.onEvent(event, ctx, state, event.ts_elapsed_ns)
            state = step.state
            findings += step.findings
        }
        return findings
    }

    private fun base(): NormalizedEvent {
        seq++
        return NormalizedEvent(seq = seq, ts_elapsed_ns = seq * 1_000_000_000L, sim = 0, confidence = Confidence.CONFIDENCE_HIGH, backend = "qualcomm")
    }

    private fun cell(key: CellKey) = base().copy(cell_observed = CellObserved(cell = key, serving = true))

    private fun cipher(alg: CipherAlg, net: NetType = NetType.NET_TYPE_GSM, on: Boolean? = true) =
        base().copy(security_mode_observed = SecurityModeObserved(net_type = net, enc_alg = alg, ciphering_on = on))

    private fun block2g(phase: EnforcementEvent.Phase) =
        base().copy(enforcement_event = EnforcementEvent(feature_id = "block_2g", action_id = "block_2g", phase = phase))

    @Test
    fun everyFixtureGivesItsExpectedFindings() {
        val dir = Paths.get(javaClass.classLoader!!.getResource("fixtures/weaker_2g_cipher")!!.toURI())
        val names = dir.toFile().list()!!.filter { it.endsWith(".events.jsonl") }.map { it.removeSuffix(".events.jsonl") }
        assertThat(names).containsAtLeast("gsm_on_unknown", "lte_weaker", "gsm_weaker", "block_2g_idle")
        for (name in names) {
            val fixture = FixtureReader.readAnalyzer(dir, name)
            val actual = run(fixture.events.events).map {
                ExpectedFinding(it.analyzerId, it.analyzerVersion, it.reason, it.rawSeverity, it.evidenceSeqs)
            }
            assertWithMessage(name).that(actual).containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun theTwoGRanksFollowTheAlgorithmStrength() {
        val weaker = run(listOf(cell(GSM_CELL), cipher(CipherAlg.CIPHER_ALG_A5_1), cipher(CipherAlg.CIPHER_ALG_A5_2), cipher(CipherAlg.CIPHER_ALG_A5_0)))
        val equal = run(listOf(cell(GSM_CELL), cipher(CipherAlg.CIPHER_ALG_A5_4), cipher(CipherAlg.CIPHER_ALG_A5_3)))
        val stronger = run(listOf(cell(GSM_CELL), cipher(CipherAlg.CIPHER_ALG_A5_1), cipher(CipherAlg.CIPHER_ALG_A5_3)))

        assertThat(weaker.map { it.reason }).containsExactly(Weaker2gCipherAnalyzer.REASON_2G, Weaker2gCipherAnalyzer.REASON_2G)
        assertThat(weaker.last().formatArgs).containsExactly(FindingFormatArg.Token("A5_1"), FindingFormatArg.Token("A5_0")).inOrder()
        assertThat(weaker.first().signalClass.name).isEqualTo("MEDIUM")
        assertThat(equal + stronger).isEmpty()
    }

    @Test
    fun theTwoGHistoryIsPerCell() {
        val findings = run(listOf(cell(GSM_CELL), cipher(CipherAlg.CIPHER_ALG_A5_3), cell(OTHER_GSM_CELL), cipher(CipherAlg.CIPHER_ALG_A5_1)))

        assertThat(findings).isEmpty()
    }

    @Test
    fun theFourGHistoryIsPerPlmn() {
        val samePlmn = run(listOf(cell(LTE_CELL), cipher(CipherAlg.CIPHER_ALG_EEA3, NetType.NET_TYPE_LTE), cell(OTHER_LTE_CELL), cipher(CipherAlg.CIPHER_ALG_EEA0, NetType.NET_TYPE_LTE)))
        val otherPlmn = run(listOf(cell(LTE_CELL), cipher(CipherAlg.CIPHER_ALG_EEA2, NetType.NET_TYPE_LTE), cell(FOREIGN_LTE_CELL), cipher(CipherAlg.CIPHER_ALG_EEA1, NetType.NET_TYPE_LTE)))
        val equal = run(listOf(cell(LTE_CELL), cipher(CipherAlg.CIPHER_ALG_EEA3, NetType.NET_TYPE_LTE), cipher(CipherAlg.CIPHER_ALG_EEA2, NetType.NET_TYPE_LTE)))

        assertThat(samePlmn.single().reason).isEqualTo(Weaker2gCipherAnalyzer.REASON_4G)
        assertThat(otherPlmn + equal).isEmpty()
    }

    @Test
    fun eea1Eea2AndEea3HaveTheSameRankAndOnlyEea0IsWeaker() {
        val lte = NetType.NET_TYPE_LTE
        val mixed = run(
            listOf(
                cell(LTE_CELL),
                cipher(CipherAlg.CIPHER_ALG_EEA2, lte),
                cipher(CipherAlg.CIPHER_ALG_EEA1, lte),
                cipher(CipherAlg.CIPHER_ALG_EEA3, lte),
                cipher(CipherAlg.CIPHER_ALG_EEA1, lte),
            ),
        )
        val toNull = run(listOf(cell(LTE_CELL), cipher(CipherAlg.CIPHER_ALG_EEA1, lte), cipher(CipherAlg.CIPHER_ALG_EEA0, lte)))

        assertThat(mixed).isEmpty()
        assertThat(toNull.single().reason).isEqualTo(Weaker2gCipherAnalyzer.REASON_4G)
    }

    @Test
    fun aStoredRankOfTheOlderVersionStillCompares() {
        // The older version stored EEA1 with rank 1 and EEA2 or EEA3 with rank 2.
        val oldEea1 = Weaker2gCipherState(plmns = listOf(Strongest("001-01", 1, CipherAlg.CIPHER_ALG_EEA1.value, 1)))
        val oldEea2 = Weaker2gCipherState(plmns = listOf(Strongest("001-01", 2, CipherAlg.CIPHER_ALG_EEA2.value, 1)))
        val lte = NetType.NET_TYPE_LTE

        assertThat(runFrom(oldEea1, listOf(cell(LTE_CELL), cipher(CipherAlg.CIPHER_ALG_EEA2, lte)))).isEmpty()
        assertThat(runFrom(oldEea2, listOf(cell(LTE_CELL), cipher(CipherAlg.CIPHER_ALG_EEA1, lte)))).isEmpty()
        assertThat(runFrom(oldEea1, listOf(cell(LTE_CELL), cipher(CipherAlg.CIPHER_ALG_EEA0, lte)))).hasSize(1)
    }

    @Test
    fun unknownAlgorithmsAndUnknownContextNeverGiveAFinding() {
        val unknownAlg = run(
            listOf(
                cell(LTE_CELL),
                cipher(CipherAlg.CIPHER_ALG_EEA2, NetType.NET_TYPE_LTE),
                cipher(CipherAlg.CIPHER_ALG_UNSPECIFIED, NetType.NET_TYPE_LTE),
                cipher(CipherAlg.CIPHER_ALG_NOT_SIGNALLED, NetType.NET_TYPE_LTE),
                cipher(CipherAlg.CIPHER_ALG_NEA0, NetType.NET_TYPE_NR_SA),
                cipher(CipherAlg.CIPHER_ALG_GEA0, NetType.NET_TYPE_GSM),
                cipher(CipherAlg.CIPHER_ALG_A5_7),
            ),
        )
        val noCell = run(listOf(cipher(CipherAlg.CIPHER_ALG_A5_3), cipher(CipherAlg.CIPHER_ALG_A5_1)))
        val fromContext = run(listOf(cipher(CipherAlg.CIPHER_ALG_A5_3), cipher(CipherAlg.CIPHER_ALG_A5_1)), simContext().copy(cellKey = GSM_CELL))

        assertThat(unknownAlg + noCell).isEmpty()
        assertThat(fromContext).hasSize(1)
    }

    @Test
    fun twoGWithAnUnknownAlgorithmIsRecorded() {
        var state = analyzer.initialState()
        for (e in listOf(cell(GSM_CELL), cipher(CipherAlg.CIPHER_ALG_UNSPECIFIED))) {
            state = analyzer.onEvent(e, simContext(), state, e.ts_elapsed_ns).state
        }
        assertThat(Weaker2gCipherState.decode(state).unknown2gOnSeq).isEqualTo(seq)
    }

    @Test
    fun blockTwoGMakesTheTwoGBranchIdleUntilItIsReverted() {
        val idle = run(listOf(block2g(EnforcementEvent.Phase.PHASE_APPLIED), cell(GSM_CELL), cipher(CipherAlg.CIPHER_ALG_A5_3), cipher(CipherAlg.CIPHER_ALG_A5_1)))
        val reverted = run(
            listOf(
                block2g(EnforcementEvent.Phase.PHASE_COMMITTED),
                block2g(EnforcementEvent.Phase.PHASE_REVERTED),
                cell(GSM_CELL),
                cipher(CipherAlg.CIPHER_ALG_A5_3),
                cipher(CipherAlg.CIPHER_ALG_A5_1),
            ),
        )
        val fourGStillRuns = run(
            listOf(block2g(EnforcementEvent.Phase.PHASE_COMMITTED), cell(LTE_CELL), cipher(CipherAlg.CIPHER_ALG_EEA2, NetType.NET_TYPE_LTE), cipher(CipherAlg.CIPHER_ALG_EEA0, NetType.NET_TYPE_LTE)),
        )

        assertThat(idle).isEmpty()
        assertThat(reverted).hasSize(1)
        assertThat(fourGStillRuns).hasSize(1)
    }

    @Test
    fun theStateRoundTripsAndABrokenStateStartsOver() {
        val state = Weaker2gCipherState(GSM_CELL, true, 4, listOf(Strongest("a", 3, 13, 2)), listOf(Strongest("001-01", 2, 4, 5)))

        assertThat(Weaker2gCipherState.decode(state.encode())).isEqualTo(state)
        assertThat(Weaker2gCipherState.decode(byteArrayOf(1, 2))).isEqualTo(Weaker2gCipherState())
        assertThat(analyzer.onTick(simContext(), state.encode(), 0L).state).isEqualTo(state.encode())
    }

    @Test
    fun theDescriptorCopyMatchesTheAsset() {
        val asset = File("src/main/assets/analyzers/weaker-2g-cipher.yaml").readText()

        assertThat(analyzer.descriptor).isEqualTo(AnalyzerDescriptorYaml.decode(asset))
        assertThat(analyzer.descriptor.kotlinClassName).isEqualTo(Weaker2gCipherAnalyzer::class.java.name)
        assertThat(analyzer.meta.requires).isEqualTo(analyzer.descriptor.requires.ids)
    }

    @Test
    fun aMissingCapabilityBlocksTheAnalyzerAndTheUnavailableReasonsExist() {
        val descriptor = analyzer.descriptor
        val available = Availability(AvailabilityStatus.AVAILABLE, "ok", null, AvailabilityConfidence.PROBED)
        val missing = Availability(AvailabilityStatus.UNAVAILABLE, "unsupported", null, AvailabilityConfidence.PROBED)
        val caps = descriptor.requires.ids.associateWith { available } + (CapabilityId("data.cell_history") to missing)

        val blockers = ActivationPlanner.blockersOf(descriptor, ActivationInputs(caps, emptyMap(), emptyMap()))

        assertThat(blockers.map { it.reason }).contains(BlockReason.CAPABILITY_UNAVAILABLE)
        assertThat(descriptor.unavailable.map { it.reason.value }).containsExactly(
            "@string/weaker_2g_cipher_unavailable_logs",
            "@string/weaker_2g_cipher_unavailable_unverified",
            "@string/weaker_2g_cipher_unavailable_protected",
        )
    }

    @Test
    fun `has no deadline for the initial state or a bad state`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()
    }

    private companion object {
        val GSM_CELL = CellKey(net_type = NetType.NET_TYPE_GSM, mcc = "001", mnc = "01", tac_or_lac = 7, cell_id = 1001)
        val OTHER_GSM_CELL = GSM_CELL.copy(cell_id = 1002)
        val LTE_CELL = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 256)
        val OTHER_LTE_CELL = LTE_CELL.copy(cell_id = 512)
        val FOREIGN_LTE_CELL = LTE_CELL.copy(mnc = "02")
    }
}

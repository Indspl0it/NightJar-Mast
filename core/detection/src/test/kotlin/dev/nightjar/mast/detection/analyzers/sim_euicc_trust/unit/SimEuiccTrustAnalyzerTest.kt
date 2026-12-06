package dev.nightjar.mast.detection.analyzers.sim_euicc_trust.unit

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.detection.SimContextSummary
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.sim_euicc_trust.SimEuiccTrustAnalyzer
import dev.nightjar.mast.detection.analyzers.support.BundledAnalyzers
import dev.nightjar.mast.detection.analyzers.support.activationInputs
import dev.nightjar.mast.detection.analyzers.support.replaySimContext
import dev.nightjar.mast.detection.analyzers.support.resourceName
import dev.nightjar.mast.detection.analyzers.support.unavailableReason
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.DeviceEventReporter
import nightjar.contract.v1.CarrierPrivilegeObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SimChanged
import okio.ByteString.Companion.toByteString
import org.junit.Test

/** Unit tests of the SIM and eUICC trust analyzer. Synthetic packages and hashes only. */
class SimEuiccTrustAnalyzerTest {
    private val analyzer = SimEuiccTrustAnalyzer()
    private val ctx = replaySimContext()
    private var seq = 0L

    private fun envelope(atSeconds: Long, sim: Int, confidence: Confidence) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atSeconds * SECOND,
        ts_wall_ms = BASE_WALL_MS + atSeconds * 1_000L,
        sim = sim,
        confidence = confidence,
    )

    private fun privilege(
        atSeconds: Long,
        pkg: String = "com.example.x",
        testKey: Boolean = false,
        unknownSigner: Boolean = false,
        sim: Int = 0,
        confidence: Confidence = Confidence.CONFIDENCE_HIGH,
    ) = envelope(atSeconds, sim, confidence).copy(
        carrier_privilege_observed = CarrierPrivilegeObserved(
            package_ = pkg,
            rule_source = CarrierPrivilegeObserved.RuleSource.RULE_SOURCE_UICC_ARA,
            aosp_test_key = testKey,
            unknown_signer = unknownSigner,
        ),
    )

    private fun simChanged(
        atSeconds: Long,
        change: SimChanged.Change = SimChanged.Change.CHANGE_INSERTED,
        esim: Boolean = false,
        profileClass: SimChanged.ProfileClass = SimChanged.ProfileClass.PROFILE_CLASS_OPERATIONAL,
        profile: Int = 1,
        sim: Int = 0,
    ) = envelope(atSeconds, sim, Confidence.CONFIDENCE_HIGH).copy(
        sim_changed = SimChanged(
            change = change,
            iccid_hash = IdHash(value_ = ByteArray(16) { profile.toByte() }.toByteString()),
            esim = esim,
            profile_class = profileClass,
        ),
    )

    private fun crash(
        atSeconds: Long,
        to: ModemCrash.ModemState = ModemCrash.ModemState.MODEM_STATE_CRASHED,
        coredump: Boolean = false,
        sim: Int = DEVICE,
    ) = envelope(atSeconds, sim, Confidence.CONFIDENCE_HIGH).copy(
        modem_crash = ModemCrash(
            subsystem = "mss",
            from_state = ModemCrash.ModemState.MODEM_STATE_RUNNING,
            to_state = to,
            devcoredump = coredump,
        ),
    )

    private fun run(vararg events: NormalizedEvent, context: SimContext = ctx): List<Finding> {
        var state = analyzer.initialState()
        val out = ArrayList<Finding>()
        for (event in events) {
            val step = analyzer.onEvent(event, context, state, event.ts_elapsed_ns)
            state = step.state
            out += step.findings
        }
        return out
    }

    @Test
    fun `the descriptor copy matches the asset`() {
        assertThat(analyzer.descriptor)
            .isEqualTo(AnalyzerDescriptorYaml.decode(BundledAnalyzers.text("sim-euicc-trust")))
    }

    @Test
    fun `a carrier privilege with the public test key is a strong SIM command signal`() {
        val finding = run(privilege(0, testKey = true, unknownSigner = true)).single()

        assertThat(finding.reason).isEqualTo(SimEuiccTrustAnalyzer.REASON_TEST_KEY)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.HIGH)
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(finding.incidentType).isEqualTo(IncidentType.SIM_COMMAND)
        assertThat(finding.tags).containsExactly("package:com.example.x", "rule_source:uicc_ara")
    }

    @Test
    fun `an operator app with a known signer makes nothing`() {
        assertThat(run(privilege(0, pkg = "com.example.operator"))).isEmpty()
    }

    @Test
    fun `an unknown signer gives no finding and the test profile reason keeps the attach window gate`() {
        assertThat(run(privilege(0, unknownSigner = true))).isEmpty()
        assertThat(analyzer.descriptor.gatesFor(SimEuiccTrustAnalyzer.REASON_TEST_PROFILE_PRESENT))
            .containsExactly(GateId.ATTACH_WINDOW)
        assertThat(analyzer.descriptor.gatesFor(SimEuiccTrustAnalyzer.REASON_TEST_KEY)).isEmpty()
        assertThat(analyzer.descriptor.gatesFor(SimEuiccTrustAnalyzer.REASON_CRASH)).isEmpty()
    }

    @Test
    fun `one package gives each reason once until a new SIM comes`() {
        val findings = run(
            privilege(0, testKey = true),
            privilege(60, testKey = true),
            simChanged(120, SimChanged.Change.CHANGE_ICCID_CHANGED),
            privilege(130, testKey = true),
        )
        assertThat(findings.map { it.evidenceSeqs.single() }).containsExactly(1L, 4L).inOrder()
    }

    @Test
    fun `a SIM insert and a modem crash 20 seconds later give the strong crash reason`() {
        val finding = run(simChanged(0), crash(20)).single()

        assertThat(finding.reason).isEqualTo(SimEuiccTrustAnalyzer.REASON_CRASH)
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(finding.evidenceSeqs).containsExactly(1L, 2L).inOrder()
        assertThat(finding.tags).containsExactly("subsystem:mss")
    }

    @Test
    fun `the crash window ends at 60 seconds and one SIM change gives one crash finding`() {
        assertThat(run(simChanged(0), crash(60))).hasSize(1)
        assertThat(run(simChanged(0), crash(61))).isEmpty()
        assertThat(run(simChanged(0), crash(10), crash(30))).hasSize(1)
    }

    @Test
    fun `a coredump counts, a modem that goes running or a removed SIM does not`() {
        assertThat(run(simChanged(0), crash(5, to = ModemCrash.ModemState.MODEM_STATE_RUNNING, coredump = true)))
            .hasSize(1)
        assertThat(run(simChanged(0), crash(5, to = ModemCrash.ModemState.MODEM_STATE_RUNNING))).isEmpty()
        assertThat(run(simChanged(0, SimChanged.Change.CHANGE_REMOVED), crash(5))).isEmpty()
        assertThat(run(crash(5))).isEmpty()
    }

    @Test
    fun `an enabled eSIM test profile is strong, a present one is medium, and each shows once`() {
        val test = SimChanged.ProfileClass.PROFILE_CLASS_TEST
        val findings = run(
            simChanged(0, SimChanged.Change.CHANGE_ESIM_PROFILE_ADDED, esim = true, profileClass = test),
            simChanged(10, SimChanged.Change.CHANGE_ESIM_PROFILE_ENABLED, esim = true, profileClass = test),
            simChanged(20, SimChanged.Change.CHANGE_ESIM_PROFILE_ENABLED, esim = true, profileClass = test),
        )
        assertThat(findings.map { it.reason }).containsExactly(
            SimEuiccTrustAnalyzer.REASON_TEST_PROFILE_PRESENT,
            SimEuiccTrustAnalyzer.REASON_TEST_PROFILE_ENABLED,
        ).inOrder()
        assertThat(findings.last().signalClass).isEqualTo(SignalClass.STRONG)
    }

    @Test
    fun `an operational eSIM profile and a deleted test profile make nothing`() {
        assertThat(run(simChanged(0, SimChanged.Change.CHANGE_ESIM_PROFILE_ENABLED, esim = true))).isEmpty()
        val deleted = simChanged(
            0,
            SimChanged.Change.CHANGE_ESIM_PROFILE_DELETED,
            esim = true,
            profileClass = SimChanged.ProfileClass.PROFILE_CLASS_TEST,
        )
        assertThat(run(deleted)).isEmpty()
    }

    @Test
    fun `events of the other SIM and low confidence make nothing`() {
        assertThat(run(privilege(0, testKey = true, sim = 1))).isEmpty()
        assertThat(run(simChanged(0, sim = 1), crash(5))).isEmpty()
        assertThat(run(privilege(0, testKey = true, confidence = Confidence.CONFIDENCE_LOW))).isEmpty()
        assertThat(run(privilege(0, pkg = " ", testKey = true))).isEmpty()
    }

    @Test
    fun `a device-wide privilege goes to the lowest SIM lane and a crash reaches both lanes`() {
        val second = replaySimContext(SimSlot(1)).copy(
            otherSim = SimContextSummary(SimSlot(0), null, null, null, null, null, roaming = false),
        )
        assertThat(run(privilege(0, testKey = true, sim = DEVICE), context = second)).isEmpty()
        assertThat(run(privilege(0, testKey = true, sim = DEVICE))).hasSize(1)
        assertThat(run(simChanged(0, sim = 1), crash(5), context = second)).hasSize(1)
    }

    @Test
    fun `a SIM change on slot 2 then a device-wide crash is reported and names SIM 2`() {
        val second = replaySimContext(SimSlot(1))
        val finding = run(simChanged(0, sim = 1), crash(20), context = second).single()

        assertThat(finding.reason).isEqualTo(SimEuiccTrustAnalyzer.REASON_CRASH)
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(finding.sim).isEqualTo(SimSlot(1))
        assertThat(finding.evidenceSeqs).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun `a crash finding keeps the SIM of its lane and a device-wide privilege finding names the device`() {
        val crashFinding = run(simChanged(0), crash(20)).single()
        assertThat(crashFinding.sim).isEqualTo(ctx.sim)
        val privilegeFinding = run(privilege(0, testKey = true, sim = DEVICE)).single()
        assertThat(privilegeFinding.sim).isEqualTo(SimSlot.DEVICE)
    }

    @Test
    fun `a crash gives a finding only in the lane whose SIM changed`() {
        val first = ctx
        val second = replaySimContext(SimSlot(1))
        // The slot 2 change reaches the lane of slot 2 only. The crash reaches both lanes.
        val laneOne = run(crash(20), context = first)
        val laneTwo = run(simChanged(0, sim = 1), crash(20), context = second)
        assertThat(laneOne).isEmpty()
        assertThat(laneTwo).hasSize(1)
    }

    @Test
    fun `the analyzer is not a device event reporter so every SIM lane gets the crash`() {
        val any: Any = analyzer
        assertThat(any is DeviceEventReporter).isFalse()
    }

    @Test
    fun `without the eSIM list the privilege part runs and the degraded state shows the module text`() {
        val compiled = BundledAnalyzers.compile("sim-euicc-trust", mapOf(SimEuiccTrustAnalyzer.ID to analyzer))
        val descriptor = compiled.descriptor
        val inputs = activationInputs(descriptor, mapOf("obs.esim.profiles" to AvailabilityStatus.NEEDS_INSTALL))

        assertThat(ActivationPlanner.evaluate(listOf(compiled), inputs).activeIds).containsExactly(descriptor.id)
        assertThat(unavailableReason(descriptor, AvailabilityStatus.DEGRADED)?.resourceName)
            .isEqualTo("sim_euicc_trust_na_module")
        val strings = BundledAnalyzers.stringNames(SimEuiccTrustAnalyzer.ID)
        for (reason in descriptor.unavailable) {
            assertWithMessage(reason.state.name).that(strings).contains(reason.resourceName)
        }
    }

    @Test
    fun `without carrier privileges the analyzer does not run`() {
        val compiled = BundledAnalyzers.compile("sim-euicc-trust", mapOf(SimEuiccTrustAnalyzer.ID to analyzer))
        val inputs = activationInputs(
            compiled.descriptor,
            mapOf("obs.carrier.privileges" to AvailabilityStatus.UNAVAILABLE),
        )
        assertThat(ActivationPlanner.evaluate(listOf(compiled), inputs).activeIds).isEmpty()
    }

    @Test
    fun `has no deadline for the initial state or a bad state`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()
    }

    private companion object {
        const val DEVICE = -1
        const val SECOND = 1_000_000_000L
        const val BASE_WALL_MS = 1_795_211_000_000L
    }
}

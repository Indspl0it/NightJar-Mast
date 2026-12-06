package dev.nightjar.mast.detection.analyzers.sim_invalid_lockout

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
import dev.nightjar.mast.core.api.fixtures.ExpectedFinding
import dev.nightjar.mast.core.api.fixtures.FixtureReader
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.detection.runtime.exec.ActivationInputs
import dev.nightjar.mast.detection.runtime.exec.ActivationPlanner
import dev.nightjar.mast.detection.runtime.exec.BlockReason
import dev.nightjar.mast.detection.runtime.exec.TEST_CELL
import dev.nightjar.mast.detection.runtime.exec.simContext
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RadioPowerChanged
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RegistrationState.State
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.RejectReceived.Protection
import nightjar.contract.v1.SimChanged
import org.junit.Test
import java.io.File
import java.nio.file.Paths

class SimInvalidLockoutAnalyzerTest {
    private val analyzer = SimInvalidLockoutAnalyzer()

    @Test
    fun `a tick has no time-based work so there is no deadline`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()
    }

    private var seq = 0L

    private fun run(events: List<NormalizedEvent>): List<Finding> {
        var state = analyzer.initialState()
        val findings = mutableListOf<Finding>()
        for (event in events) {
            val step = analyzer.onEvent(event, simContext(), state, event.ts_elapsed_ns)
            state = step.state
            findings += step.findings
        }
        return findings
    }

    private fun at(s: Long, confidence: Confidence = Confidence.CONFIDENCE_HIGH): NormalizedEvent {
        seq++
        return NormalizedEvent(seq = seq, ts_elapsed_ns = s * SECOND, sim = 0, confidence = confidence, backend = "qualcomm")
    }

    private fun signal(s: Long, rsrp: Int, confidence: Confidence = Confidence.CONFIDENCE_HIGH) =
        at(s, confidence).copy(cell_observed = CellObserved(cell = TEST_CELL, serving = true, rsrp = rsrp))

    private fun reject(s: Long, cause: Int, protection: Protection = Protection.PROTECTION_UNPROTECTED, flag: Boolean = false) =
        at(s).copy(reject_received = RejectReceived(cause = cause, protection = protection, protected_ = flag))

    private fun state(s: Long, value: State, sim: Int = 0) = at(s).copy(sim = sim, registration_state = RegistrationState(state = value))

    @Test
    fun everyFixtureGivesItsExpectedFindings() {
        val dir = Paths.get(javaClass.classLoader!!.getResource("fixtures/sim_invalid_lockout")!!.toURI())
        val names = dir.toFile().list()!!.filter { it.endsWith(".events.jsonl") }.map { it.removeSuffix(".events.jsonl") }
        assertThat(names).containsAtLeast("lockout", "gsm_poor_signal", "protected_reject")
        for (name in names) {
            val fixture = FixtureReader.readAnalyzer(dir, name)
            val actual = run(fixture.events.events).map {
                ExpectedFinding(it.analyzerId, it.analyzerVersion, it.reason, it.rawSeverity, it.evidenceSeqs)
            }
            assertWithMessage(name).that(actual).containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun anInvalidSimCauseThenDeniedWithGoodSignalIsAMediumLockout() {
        val finding = run(listOf(signal(1, -85), reject(10, 3), state(12, State.STATE_DENIED))).single()

        assertThat(finding.reason).isEqualTo(SimInvalidLockoutAnalyzer.REASON_SIM_INVALID)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.HIGH)
        assertThat(finding.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(finding.incidentType).isEqualTo(IncidentType.LOCKED_OUT)
        assertThat(finding.formatArgs).containsExactly(FindingFormatArg.Number(3))
        for (cause in listOf(6, 7, 8)) {
            assertThat(run(listOf(signal(1, -85), reject(10, cause), state(12, State.STATE_EMERGENCY_ONLY))).single().reason)
                .isEqualTo(SimInvalidLockoutAnalyzer.REASON_SIM_INVALID)
        }
    }

    @Test
    fun anotherCauseOrAnUnknownProtectionIsWeak() {
        val other = run(listOf(signal(1, -85), reject(10, 15), state(12, State.STATE_LIMITED_SERVICE))).single()
        val unknown = run(listOf(signal(1, -85), reject(10, 3, Protection.PROTECTION_UNSPECIFIED), state(12, State.STATE_DENIED))).single()

        assertThat(other.reason).isEqualTo(SimInvalidLockoutAnalyzer.REASON_DENIED)
        assertThat(other.signalClass).isEqualTo(SignalClass.WEAK)
        assertThat(unknown.reason).isEqualTo(SimInvalidLockoutAnalyzer.REASON_DENIED)
        assertThat(unknown.formatArgs).isEmpty()
    }

    @Test
    fun aDeniedStateWithNoRejectBeforeItGivesNoFinding() {
        // A phone with no modem reject source never sees a reject. The state alone proves no lockout.
        val noSource = run(listOf(signal(1, -85), state(12, State.STATE_DENIED)))
        val limited = run(listOf(signal(1, -85), state(12, State.STATE_LIMITED_SERVICE), state(20, State.STATE_EMERGENCY_ONLY)))
        // A protected reject, an old reject and a state after the window also give nothing.
        val protectedReject = run(listOf(signal(1, -85), reject(2, 3, Protection.PROTECTION_PROTECTED), signal(100, -85), state(120, State.STATE_DENIED)))
        val oldReject = run(listOf(signal(1, -85), reject(2, 3), signal(100, -85), state(120, State.STATE_DENIED)))

        assertThat(noSource).isEmpty()
        assertThat(limited).isEmpty()
        assertThat(protectedReject).isEmpty()
        assertThat(oldReject).isEmpty()
    }

    @Test
    fun theRemovedNotSeenReasonIsGone() {
        assertThat(analyzer.descriptor.signals.map { it.key })
            .containsExactly(SimInvalidLockoutAnalyzer.REASON_SIM_INVALID, SimInvalidLockoutAnalyzer.REASON_DENIED)
        assertThat(analyzer.descriptor.severityOut).containsExactly(RawSeverity.HIGH, RawSeverity.LOW)
    }

    @Test
    fun noFindingWithoutAGoodRecentSignal() {
        val weak = run(listOf(signal(1, -101), reject(10, 3), state(12, State.STATE_DENIED)))
        val old = run(listOf(signal(1, -85), reject(70, 3), state(72, State.STATE_DENIED)))
        val dropped = run(listOf(signal(1, -85), at(2).copy(cell_observed = CellObserved(cell = TEST_CELL, serving = true, rsrp = 0)), reject(10, 3), state(12, State.STATE_DENIED)))

        assertThat(weak + old + dropped).isEmpty()
    }

    @Test
    fun aLateStateOrCoverageLossIsNotALockout() {
        val late = run(listOf(signal(1, -85), reject(10, 3), signal(60, -85), state(71, State.STATE_DENIED)))
        val coverage = run(listOf(signal(1, -85), reject(10, 3), state(12, State.STATE_NO_SERVICE), state(13, State.STATE_SEARCHING), state(14, State.STATE_UNSPECIFIED)))

        assertThat(late + coverage).isEmpty()
    }

    @Test
    fun aSimChangeARadioChangeOrANightjarActionHidesTheState() {
        val sim = run(listOf(signal(1, -85), at(5).copy(sim_changed = SimChanged(change = SimChanged.Change.CHANGE_INSERTED)), reject(10, 3), state(12, State.STATE_DENIED)))
        val radio = run(listOf(signal(1, -85), reject(10, 3), at(11).copy(radio_power_changed = RadioPowerChanged(airplane_mode = false, radio_on = true)), state(12, State.STATE_DENIED)))
        val own = run(listOf(signal(1, -85), at(9).copy(enforcement_event = EnforcementEvent(feature_id = "radio_restart", phase = EnforcementEvent.Phase.PHASE_BEGIN)), reject(10, 3), state(12, State.STATE_DENIED)))

        assertThat(sim + radio + own).isEmpty()
    }

    @Test
    fun oneFindingPerLockoutAndADeviceEventIsNotASim() {
        val again = run(
            listOf(signal(1, -85), reject(10, 3), state(12, State.STATE_DENIED), reject(20, 3), state(22, State.STATE_DENIED), state(30, State.STATE_REGISTERED_HOME), signal(31, -85), reject(40, 3), state(41, State.STATE_DENIED)),
        )
        val device = run(listOf(signal(1, -85), reject(10, 3), state(12, State.STATE_DENIED, sim = -1)))

        assertThat(again).hasSize(2)
        assertThat(device).isEmpty()
    }

    @Test
    fun lowConfidenceEvidenceMakesNoFinding() {
        assertThat(run(listOf(signal(1, -85, Confidence.CONFIDENCE_LOW), reject(10, 3), state(12, State.STATE_DENIED)))).isEmpty()
    }

    @Test
    fun theStateRoundTripsAndABrokenStateStartsOver() {
        val state = SimInvalidLockoutState(Seen(1, 2, 3, 3), Seen(4, 5, 2, -85), 6, lockedOut = true)

        assertThat(SimInvalidLockoutState.decode(state.encode())).isEqualTo(state)
        assertThat(SimInvalidLockoutState.decode(byteArrayOf(7))).isEqualTo(SimInvalidLockoutState())
    }

    @Test
    fun theDescriptorCopyMatchesTheAsset() {
        val asset = File("src/main/assets/analyzers/sim-invalid-lockout.yaml").readText()

        assertThat(analyzer.descriptor).isEqualTo(AnalyzerDescriptorYaml.decode(asset))
        assertThat(analyzer.descriptor.kotlinClassName).isEqualTo(SimInvalidLockoutAnalyzer::class.java.name)
        assertThat(analyzer.meta.requires).isEqualTo(analyzer.descriptor.requires.ids)
    }

    @Test
    fun aMissingCapabilityBlocksTheAnalyzerAndTheUnavailableReasonsExist() {
        val descriptor = analyzer.descriptor
        val available = Availability(AvailabilityStatus.AVAILABLE, "ok", null, AvailabilityConfidence.PROBED)
        val missing = Availability(AvailabilityStatus.UNAVAILABLE, "unsupported", null, AvailabilityConfidence.PROBED)
        val caps = descriptor.requires.ids.associateWith { available } + (CapabilityId("obs.reg.state") to missing)

        val blockers = ActivationPlanner.blockersOf(descriptor, ActivationInputs(caps, emptyMap(), emptyMap()))

        assertThat(blockers.map { it.reason }).contains(BlockReason.CAPABILITY_UNAVAILABLE)
        assertThat(descriptor.unavailable.map { it.reason.value }).containsExactly(
            "@string/sim_invalid_lockout_unavailable_no_source",
            "@string/sim_invalid_lockout_unavailable_permission",
            "@string/sim_invalid_lockout_unavailable_reduced",
            "@string/sim_invalid_lockout_unavailable_unverified",
        )
    }

    private companion object {
        const val SECOND = 1_000_000_000L
    }
}

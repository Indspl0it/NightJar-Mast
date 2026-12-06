package dev.nightjar.mast.detection.analyzers.sim_swap

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.fixtures.ExpectedFinding
import dev.nightjar.mast.core.api.fixtures.FixtureReader
import dev.nightjar.mast.core.api.fixtures.TestIds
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
import dev.nightjar.mast.detection.runtime.exec.simContext
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RegistrationState.State
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.SimChanged
import nightjar.contract.v1.SimChanged.Change
import org.junit.Test
import java.io.File
import java.nio.file.Paths

class SimSwapAnalyzerTest {
    private val analyzer = SimSwapAnalyzer()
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

    private fun at(s: Long, sim: Int = 0, confidence: Confidence = Confidence.CONFIDENCE_HIGH): NormalizedEvent {
        seq++
        return NormalizedEvent(seq = seq, ts_elapsed_ns = s * SECOND, sim = sim, confidence = confidence, backend = "aosp")
    }

    private fun sim(s: Long, change: Change, iccid: IdHash? = null, imsi: IdHash? = null, user: Boolean? = null, slot: Int = 0, confidence: Confidence = Confidence.CONFIDENCE_HIGH) =
        at(s, slot, confidence).copy(sim_changed = SimChanged(change = change, iccid_hash = iccid, imsi_hash = imsi, user_initiated = user))

    private fun reg(s: Long, state: State, present: Boolean = true, slot: Int = 0) =
        at(s, slot).copy(registration_state = RegistrationState(state = state, sim_present = present))

    private fun reject(s: Long, cause: Int, slot: Int = 0) = at(s, slot).copy(reject_received = RejectReceived(cause = cause))

    @Test
    fun noStateHasATimeDeadline() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(5, 5, 5), 0L)).isNull()
    }

    @Test
    fun everyFixtureGivesItsExpectedFindings() {
        val dir = Paths.get(javaClass.classLoader!!.getResource("fixtures/sim_swap")!!.toURI())
        val names = dir.toFile().list()!!.filter { it.endsWith(".events.jsonl") }.map { it.removeSuffix(".events.jsonl") }
        assertThat(names).containsAtLeast("swap_after_outage", "user_insert", "esim_settings", "first_sim")
        for (name in names) {
            val fixture = FixtureReader.readAnalyzer(dir, name)
            val actual = run(fixture.events.events).map {
                ExpectedFinding(it.analyzerId, it.analyzerVersion, it.reason, it.rawSeverity, it.evidenceSeqs)
            }
            assertWithMessage(name).that(actual).containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun aChangeAfterALongOutageIsInformationOnly() {
        val ongoing = run(listOf(sim(1, Change.CHANGE_INSERTED, A), reg(10, State.STATE_NO_SERVICE), reg(100, State.STATE_SEARCHING), sim(330, Change.CHANGE_ICCID_CHANGED, B)))
        val justAfter = run(listOf(sim(1, Change.CHANGE_INSERTED, A), reg(10, State.STATE_DENIED), reg(400, State.STATE_REGISTERED_HOME), sim(450, Change.CHANGE_INSERTED, B)))
        val removedAfterOutage = run(listOf(sim(1, Change.CHANGE_INSERTED, A), reg(10, State.STATE_NO_SERVICE), reg(320, State.STATE_NO_SERVICE, present = false), sim(330, Change.CHANGE_INSERTED, B)))

        for (findings in listOf(ongoing, justAfter, removedAfterOutage)) {
            val finding = findings.single()
            assertThat(finding.reason).isEqualTo(SimSwapAnalyzer.REASON_AFTER_OUTAGE)
            assertThat(finding.rawSeverity).isEqualTo(RawSeverity.INFO)
            assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
            assertThat(finding.incidentType).isEqualTo(IncidentType.SIM_COMMAND)
        }
    }

    @Test
    fun aShortOrOldOutageGivesThePlainChange() {
        val short = run(listOf(sim(1, Change.CHANGE_INSERTED, A), reg(10, State.STATE_NO_SERVICE), sim(200, Change.CHANGE_INSERTED, B)))
        val old = run(listOf(sim(1, Change.CHANGE_INSERTED, A), reg(10, State.STATE_NO_SERVICE), reg(400, State.STATE_REGISTERED_HOME), sim(500, Change.CHANGE_INSERTED, B)))
        val noSim = run(listOf(sim(1, Change.CHANGE_INSERTED, A), reg(10, State.STATE_NO_SERVICE, present = false), sim(400, Change.CHANGE_INSERTED, B)))

        assertThat((short + old + noSim).map { it.reason }.toSet()).containsExactly(SimSwapAnalyzer.REASON_CHANGED)
        assertThat(short + old + noSim).hasSize(3)
    }

    @Test
    fun aSubscriberIdentityChangeAlsoCounts() {
        val finding = run(listOf(sim(1, Change.CHANGE_INSERTED, A, IMSI_A), sim(50, Change.CHANGE_IMSI_CHANGED, imsi = IMSI_B))).single()

        assertThat(finding.reason).isEqualTo(SimSwapAnalyzer.REASON_CHANGED)
        assertThat(finding.formatArgs).isEmpty()
    }

    @Test
    fun aRejectAfterAChangeGivesNoFinding() {
        val findings = run(listOf(sim(1, Change.CHANGE_INSERTED, A), sim(10, Change.CHANGE_INSERTED, B), reject(100, 6), reject(200, 3)))

        assertThat(findings.map { it.reason }).containsExactly(SimSwapAnalyzer.REASON_CHANGED)
    }

    @Test
    fun eSimProfileChangesAskTheUser() {
        val user = run(listOf(sim(1, Change.CHANGE_ESIM_PROFILE_ADDED, user = true))).single()
        val unknown = run(listOf(sim(1, Change.CHANGE_ESIM_PROFILE_ENABLED, user = null))).single()
        val notUser = run(listOf(sim(1, Change.CHANGE_ESIM_PROFILE_ENABLED, user = false))).single()
        val quiet = run(listOf(sim(1, Change.CHANGE_ESIM_PROFILE_DISABLED, user = false), sim(2, Change.CHANGE_ESIM_PROFILE_DELETED, user = false)))

        assertThat(user.reason).isEqualTo(SimSwapAnalyzer.REASON_ESIM)
        assertThat(user.incidentType).isEqualTo(IncidentType.SIM_COMMAND)
        assertThat(unknown.reason).isEqualTo(SimSwapAnalyzer.REASON_ESIM)
        assertThat(notUser.reason).isEqualTo(SimSwapAnalyzer.REASON_ESIM_NOT_USER)
        assertThat(notUser.signalClass).isEqualTo(SignalClass.MEDIUM)
        assertThat(quiet).isEmpty()
    }

    @Test
    fun unknownChangesNeverReadAsSafeAndKeepTheHashes() {
        val findings = run(
            listOf(
                sim(1, Change.CHANGE_INSERTED, A),
                sim(2, Change.CHANGE_UNSPECIFIED, B),
                sim(3, Change.CHANGE_ICCID_CHANGED, iccid = null, imsi = IMSI_B),
                sim(4, Change.CHANGE_INSERTED, IdHash()),
                sim(5, Change.CHANGE_REMOVED),
                sim(6, Change.CHANGE_INSERTED, A),
                sim(7, Change.CHANGE_INSERTED, B),
            ),
        )

        assertThat(findings.map { it.reason }).containsExactly(SimSwapAnalyzer.REASON_CHANGED)
        assertThat(findings.single().evidenceSeqs).containsExactly(seq)
    }

    @Test
    fun slotsAreSeparateAndUnknownSlotsAreIgnored() {
        val findings = run(listOf(sim(1, Change.CHANGE_INSERTED, A, slot = 0), sim(2, Change.CHANGE_INSERTED, B, slot = 1), sim(3, Change.CHANGE_INSERTED, B, slot = -1), sim(4, Change.CHANGE_INSERTED, A, slot = 4)))

        assertThat(findings).isEmpty()
    }

    @Test
    fun aTimeJumpBackEndsTheOutage() {
        val outage = run(listOf(sim(1000, Change.CHANGE_INSERTED, A), reg(1010, State.STATE_NO_SERVICE), reg(5, State.STATE_REGISTERED_HOME), sim(320, Change.CHANGE_INSERTED, B)))

        assertThat(outage.single().reason).isEqualTo(SimSwapAnalyzer.REASON_CHANGED)
    }

    @Test
    fun lowConfidenceEventsUpdateTheStateButMakeNoFinding() {
        val findings = run(listOf(sim(1, Change.CHANGE_INSERTED, A), sim(2, Change.CHANGE_INSERTED, B, confidence = Confidence.CONFIDENCE_LOW), sim(3, Change.CHANGE_INSERTED, B)))

        assertThat(findings).isEmpty()
    }

    @Test
    fun theStateRoundTripsAndABrokenStateStartsOver() {
        val state = SimSwapState(listOf(SlotRecord(0, "aa", "bb", 1, 2, 3, 4, 5), SlotRecord(2)))

        assertThat(SimSwapState.decode(state.encode())).isEqualTo(state)
        assertThat(SimSwapState.decode(byteArrayOf(1, 0, 0, 0, 9))).isEqualTo(SimSwapState())
    }

    @Test
    fun theDescriptorCopyMatchesTheAsset() {
        val asset = File("src/main/assets/analyzers/sim-swap.yaml").readText()

        assertThat(analyzer.descriptor).isEqualTo(AnalyzerDescriptorYaml.decode(asset))
        assertThat(analyzer.descriptor.kotlinClassName).isEqualTo(SimSwapAnalyzer::class.java.name)
        assertThat(analyzer.meta.requires).isEqualTo(analyzer.descriptor.requires.ids)
    }

    @Test
    fun aMissingCapabilityBlocksTheAnalyzerAndTheUnavailableReasonsExist() {
        val descriptor = analyzer.descriptor
        val available = Availability(AvailabilityStatus.AVAILABLE, "ok", null, AvailabilityConfidence.PROBED)
        val missing = Availability(AvailabilityStatus.UNAVAILABLE, "unsupported", null, AvailabilityConfidence.PROBED)
        val caps = descriptor.requires.ids.associateWith { available } + (CapabilityId("obs.esim.profiles") to missing)

        val blockers = ActivationPlanner.blockersOf(descriptor, ActivationInputs(caps, emptyMap(), emptyMap()))

        assertThat(blockers.map { it.reason }).contains(BlockReason.CAPABILITY_UNAVAILABLE)
        assertThat(descriptor.unavailable.map { it.reason.value }).containsExactly(
            "@string/sim_swap_unavailable_no_source",
            "@string/sim_swap_unavailable_permission",
            "@string/sim_swap_unavailable_reduced",
            "@string/sim_swap_unavailable_unverified",
        )
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        val A: IdHash = TestIds.hash("iccid-a")
        val B: IdHash = TestIds.hash("iccid-b")
        val IMSI_A: IdHash = TestIds.hash("imsi-a")
        val IMSI_B: IdHash = TestIds.hash("imsi-b")
    }
}

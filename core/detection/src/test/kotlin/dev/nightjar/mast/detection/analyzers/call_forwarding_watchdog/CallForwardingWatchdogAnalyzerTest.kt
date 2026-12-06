package dev.nightjar.mast.detection.analyzers.call_forwarding_watchdog

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.finding.FindingFormatArg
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
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.ForwardingState
import nightjar.contract.v1.ForwardingState.Result
import nightjar.contract.v1.ForwardingState.Service
import nightjar.contract.v1.ForwardingState.Trigger
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SimChanged
import org.junit.Test
import java.io.File
import java.nio.file.Paths

class CallForwardingWatchdogAnalyzerTest {
    private val analyzer = CallForwardingWatchdogAnalyzer()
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
        return NormalizedEvent(seq = seq, ts_elapsed_ns = s * SECOND, sim = 0, confidence = confidence, backend = "aosp")
    }

    private fun answer(
        s: Long,
        active: Boolean,
        target: IdHash? = null,
        service: Service = Service.SERVICE_CFU,
        result: Result = Result.RESULT_OK,
        trigger: Trigger = Trigger.TRIGGER_PERIODIC,
        confidence: Confidence = Confidence.CONFIDENCE_HIGH,
    ) = at(s, confidence).copy(
        forwarding_state = ForwardingState(service = service, active = active, target_hash = target, result = result, trigger = trigger),
    )

    private fun journal(s: Long, feature: String = "forwarding_revert") =
        at(s).copy(enforcement_event = EnforcementEvent(feature_id = feature, action_id = feature, phase = EnforcementEvent.Phase.PHASE_COMMITTED))

    private fun sim(s: Long, change: SimChanged.Change) = at(s).copy(sim_changed = SimChanged(change = change))

    @Test
    fun everyFixtureGivesItsExpectedFindings() {
        val dir = Paths.get(javaClass.classLoader!!.getResource("fixtures/call_forwarding_watchdog")!!.toURI())
        val names = dir.toFile().list()!!.filter { it.endsWith(".events.jsonl") }.map { it.removeSuffix(".events.jsonl") }
        assertThat(names).containsAtLeast("cfu_turned_on", "unsupported", "set_in_nightjar")
        for (name in names) {
            val fixture = FixtureReader.readAnalyzer(dir, name)
            val actual = run(fixture.events.events).map {
                ExpectedFinding(it.analyzerId, it.analyzerVersion, it.reason, it.rawSeverity, it.evidenceSeqs)
            }
            assertWithMessage(name).that(actual).containsExactlyElementsIn(fixture.expected).inOrder()
        }
    }

    @Test
    fun forwardingTurnedOnWithoutTheUserIsStrong() {
        val finding = run(listOf(answer(1, active = false), answer(100, active = true, target = X))).single()

        assertThat(finding.reason).isEqualTo(CallForwardingWatchdogAnalyzer.REASON_CHANGED)
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.HIGH)
        assertThat(finding.signalClass).isEqualTo(SignalClass.STRONG)
        assertThat(finding.incidentType).isEqualTo(IncidentType.FORWARDING_CHANGED)
        assertThat(finding.formatArgs).containsExactly(FindingFormatArg.Token("CFU"))
    }

    @Test
    fun aNewTargetIsAChangeAndTheSameAnswerIsNot() {
        val newTarget = run(listOf(answer(1, active = true, target = X), answer(100, active = true, target = Y)))
        val same = run(listOf(answer(1, active = true, target = X), answer(100, active = true, target = X), answer(200, active = true), answer(300, active = true, target = X)))
        val off = run(listOf(answer(1, active = true, target = X), answer(100, active = false)))

        assertThat(newTarget.map { it.reason }).containsExactly(CallForwardingWatchdogAnalyzer.REASON_BASELINE, CallForwardingWatchdogAnalyzer.REASON_CHANGED).inOrder()
        assertThat(same.map { it.reason }).containsExactly(CallForwardingWatchdogAnalyzer.REASON_BASELINE)
        assertThat(off.map { it.reason }).containsExactly(CallForwardingWatchdogAnalyzer.REASON_BASELINE)
    }

    @Test
    fun theFirstAnswerIsABaselineAndActiveForwardingThereIsInformationOnly() {
        val baseline = run(listOf(answer(1, active = true, target = X, service = Service.SERVICE_CFNRC))).single()
        val quiet = run(listOf(answer(1, active = false)))

        assertThat(baseline.reason).isEqualTo(CallForwardingWatchdogAnalyzer.REASON_BASELINE)
        assertThat(baseline.rawSeverity).isEqualTo(RawSeverity.INFO)
        assertThat(baseline.incidentType).isEqualTo(IncidentType.FORWARDING_CHANGED)
        assertThat(quiet).isEmpty()
    }

    @Test
    fun theUsersOwnChangesUpdateTheStateAndGiveOnlyAnInformationRow() {
        val dialer = run(listOf(answer(1, active = false), answer(10, active = true, target = X, trigger = Trigger.TRIGGER_AFTER_MMI), answer(100, active = true, target = X)))
        val settings = run(listOf(answer(1, active = false), answer(10, active = true, target = X, trigger = Trigger.TRIGGER_USER)))

        for (finding in dialer + settings) {
            assertThat(finding.reason).isEqualTo(CallForwardingWatchdogAnalyzer.REASON_BY_USER)
            assertThat(finding.rawSeverity).isEqualTo(RawSeverity.INFO)
            assertThat(finding.signalClass).isEqualTo(SignalClass.WEAK)
            assertThat(finding.incidentType).isEqualTo(IncidentType.FORWARDING_CHANGED)
        }
        assertThat(dialer).hasSize(1)
        assertThat(settings).hasSize(1)
    }

    @Test
    fun aJournalledForwardingChangeHidesAnswersForTenMinutes() {
        val inside = run(listOf(answer(1, active = false), journal(10), answer(600, active = true, target = X)))
        val after = run(listOf(answer(1, active = false), journal(10), answer(620, active = true, target = X)))
        val unrelated = run(listOf(answer(1, active = false), journal(10, feature = "block_2g"), answer(100, active = true, target = X)))

        assertThat(inside).isEmpty()
        assertThat(after).hasSize(1)
        assertThat(unrelated).hasSize(1)
    }

    @Test
    fun refusedFailedOrUnknownAnswersKeepTheKnownState() {
        val findings = run(
            listOf(
                answer(1, active = false),
                answer(10, active = true, result = Result.RESULT_UNSUPPORTED),
                answer(20, active = true, result = Result.RESULT_ERROR),
                answer(30, active = true, result = Result.RESULT_UNSPECIFIED),
                answer(40, active = true, service = Service.SERVICE_UNSPECIFIED),
                answer(50, active = true, target = X),
            ),
        )

        assertThat(findings.map { it.reason }).containsExactly(CallForwardingWatchdogAnalyzer.REASON_CHANGED)
        assertThat(findings.single().evidenceSeqs).containsExactly(seq)
    }

    @Test
    fun aSimChangeStartsANewBaseline() {
        val swapped = run(listOf(answer(1, active = false), sim(5, SimChanged.Change.CHANGE_INSERTED), answer(10, active = true, target = X)))
        val unknown = run(listOf(answer(1, active = false), sim(5, SimChanged.Change.CHANGE_UNSPECIFIED), answer(10, active = true, target = X)))

        assertThat(swapped.single().reason).isEqualTo(CallForwardingWatchdogAnalyzer.REASON_BASELINE)
        assertThat(unknown.single().reason).isEqualTo(CallForwardingWatchdogAnalyzer.REASON_CHANGED)
    }

    @Test
    fun otherServicesAreKeptButGiveNoFinding() {
        val findings = run(listOf(answer(1, active = false, service = Service.SERVICE_CW), answer(10, active = true, service = Service.SERVICE_CW), answer(20, active = true, service = Service.SERVICE_BAOC)))

        assertThat(findings).isEmpty()
    }

    @Test
    fun aTimeJumpBackEndsTheJournalWindow() {
        val findings = run(listOf(answer(1000, active = false), journal(1010), answer(5, active = true, target = X)))

        assertThat(findings).hasSize(1)
    }

    @Test
    fun lowConfidenceMakesNoFinding() {
        assertThat(run(listOf(answer(1, active = false), answer(10, active = true, target = X, confidence = Confidence.CONFIDENCE_LOW)))).isEmpty()
    }

    @Test
    fun theStateRoundTripsAndABrokenStateStartsOver() {
        val state = CallForwardingWatchdogState(listOf(KnownService(1, true, "ab"), KnownService(5, false, null)), 9, 10)

        assertThat(CallForwardingWatchdogState.decode(state.encode())).isEqualTo(state)
        assertThat(CallForwardingWatchdogState.decode(byteArrayOf(1, 0))).isEqualTo(CallForwardingWatchdogState())
    }

    @Test
    fun theDescriptorCopyMatchesTheAsset() {
        val asset = File("src/main/assets/analyzers/call-forwarding-watchdog.yaml").readText()

        assertThat(analyzer.descriptor).isEqualTo(AnalyzerDescriptorYaml.decode(asset))
        assertThat(analyzer.descriptor.kotlinClassName).isEqualTo(CallForwardingWatchdogAnalyzer::class.java.name)
        assertThat(analyzer.meta.requires).isEqualTo(analyzer.descriptor.requires.ids)
    }

    @Test
    fun aMissingCapabilityBlocksTheAnalyzerAndTheUnavailableReasonsExist() {
        val descriptor = analyzer.descriptor
        val available = Availability(AvailabilityStatus.AVAILABLE, "ok", null, AvailabilityConfidence.PROBED)
        val missing = Availability(AvailabilityStatus.UNAVAILABLE, "unsupported", null, AvailabilityConfidence.PROBED)
        val caps = descriptor.requires.ids.associateWith { available } + (CapabilityId("obs.ss.forwarding_query") to missing)

        val blockers = ActivationPlanner.blockersOf(descriptor, ActivationInputs(caps, emptyMap(), emptyMap()))

        assertThat(blockers.map { it.reason }).contains(BlockReason.CAPABILITY_UNAVAILABLE)
        assertThat(descriptor.unavailable.map { it.reason.value }).containsExactly(
            "@string/call_forwarding_watchdog_unavailable_query",
            "@string/call_forwarding_watchdog_unavailable_permission",
        )
    }

    @Test
    fun `has no deadline for the initial state or a bad state`() {
        assertThat(analyzer.nextDeadlineNs(analyzer.initialState(), 0L)).isNull()
        assertThat(analyzer.nextDeadlineNs(byteArrayOf(1, 2, 3), 0L)).isNull()
    }

    private companion object {
        const val SECOND = 1_000_000_000L
        val X: IdHash = TestIds.hash("target-x")
        val Y: IdHash = TestIds.hash("target-y")
    }
}

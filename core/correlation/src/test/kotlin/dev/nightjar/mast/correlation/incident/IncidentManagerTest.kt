package dev.nightjar.mast.correlation.incident

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.correlation.group.CloseReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** Folding, the rising verdict, closing, persistence, status and latency of the incident manager. */
@OptIn(ExperimentalCoroutinesApi::class)
class IncidentManagerTest {
    private val store = MemoryIncidentStore()
    private val clock = TestWallClock()
    private val manager = IncidentManager(store, testSelector, testClassify, clock)

    private fun TestScope.collect(): MutableList<IncidentEvent> {
        val events = mutableListOf<IncidentEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.events().toList(events) }
        return events
    }

    private fun attack(minute: Int) = listOf(nullCipher(minute), redirect(minute))

    // Folding examples.

    @Test
    fun repeatsWithin30MinutesFoldIntoOneRowWithOneIntent() = runTest {
        val events = collect()
        manager.onGroup(group(1, attack(2)))
        manager.onGroup(group(2, attack(14)))
        manager.onGroup(group(3, attack(31)))

        val incident = store.all.single()
        assertThat(incident.foldCount).isEqualTo(3)
        assertThat(incident.startEpochMs).isEqualTo(at(2))
        assertThat(incident.endEpochMs).isEqualTo(at(31))
        assertThat(incident.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(events.intents()).hasSize(1)
        assertThat(events.drop(1).map { it.folded }).containsExactly(true, true)
    }

    @Test
    fun theSameSignatureOnAnotherClusterOpensANewRowAndIntent() = runTest {
        val events = collect()
        manager.onGroup(group(1, attack(2)))
        manager.onGroup(group(2, attack(14)))
        manager.onGroup(group(3, attack(31)))
        manager.onGroup(group(4, attack(40), cluster = CLUSTER_Y))

        assertThat(store.all).hasSize(2)
        assertThat(store.all.last().foldCount).isEqualTo(1)
        assertThat(events.intents()).hasSize(2)
    }

    @Test
    fun aLowerSubsetFolds() = runTest {
        val events = collect()
        manager.onGroup(group(1, attack(2)))
        manager.onGroup(group(2, listOf(nullCipher(20))))

        val incident = store.all.single()
        assertThat(incident.foldCount).isEqualTo(2)
        assertThat(incident.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(events.intents()).hasSize(1)
        assertThat(events.last().folded).isTrue()
    }

    @Test
    fun aHigherVerdictFoldsAndRaisesWithANewIntent() = runTest {
        val events = collect()
        manager.onGroup(group(1, listOf(nullCipher(2))))
        assertThat(store.all.single().verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        manager.onGroup(group(2, listOf(nullCipher(20), idRequest(20))))

        val incident = store.all.single()
        assertThat(incident.foldCount).isEqualTo(2)
        assertThat(incident.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(events.intents()).hasSize(2)
        assertThat(events.last().folded).isFalse()
        assertThat(events.last().update.change).isEqualTo(IncidentChange.UPDATED)
    }

    @Test
    fun aRepeat34MinutesAfterTheLastActivityOpensANewRow() = runTest {
        manager.onGroup(group(1, attack(2)))
        manager.onGroup(group(2, attack(31)))
        manager.onGroup(group(3, attack(65)))

        assertThat(store.all.map { it.foldCount }).containsExactly(2, 1).inOrder()
    }

    @Test
    fun theFoldEdgeIsInclusiveAt30Minutes() = runTest {
        manager.onGroup(group(1, attack(2)))
        manager.onGroup(group(2, attack(32)))
        assertThat(store.all.single().foldCount).isEqualTo(2)
    }

    @Test
    fun anotherSimOrAnUnknownClusterNeverFolds() = runTest {
        manager.onGroup(group(1, attack(2)))
        manager.onGroup(group(2, listOf(nullCipher(5, sim = SIM_1), redirect(5, sim = SIM_1))))
        manager.onGroup(group(3, listOf(nullCipher(6)), cluster = null))
        manager.onGroup(group(4, listOf(nullCipher(7)), cluster = null))
        assertThat(store.all).hasSize(4)
    }

    @Test
    fun aDifferentSignatureThatIsNotHigherOpensANewRow() = runTest {
        manager.onGroup(group(1, attack(2)))
        manager.onGroup(group(2, listOf(idRequest(20))))
        assertThat(store.all).hasSize(2)
    }

    // Rising verdict and gates.

    @Test
    fun theVerdictOfAnOpenIncidentOnlyRises() = runTest {
        manager.onGroup(group(1, attack(2)))
        manager.onGateStates(mapOf(GateId.ATTACH_WINDOW to true))
        // The new state has no recorded result on the findings, so the gate cannot cover them.
        val gate = GateResult(GateId.ATTACH_WINDOW, fired = true, explanationKey = "attach", evidence = emptyMap())
        manager.onGroup(group(1, attack(2) + nullCipher(3, gates = listOf(gate))))
        assertThat(store.all.single().verdict).isEqualTo(Verdict.LIKELY_ATTACK)
    }

    @Test
    fun aGateThatStopsFiringRestoresTheVerdict() = runTest {
        val gate = GateResult(GateId.ATTACH_WINDOW, fired = true, explanationKey = "attach", evidence = emptyMap())
        manager.onGroup(group(1, listOf(nullCipher(2, gates = listOf(gate)), idRequestWith(2, gate))))
        val id = store.all.single().id
        assertThat(store.all.single().verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(store.all.single().gatesApplied).containsExactly(GateId.ATTACH_WINDOW)

        manager.onGateStates(mapOf(GateId.ATTACH_WINDOW to false))

        assertThat(store.all.single().verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(store.all.single().verdictBeforeGates).isEqualTo(Verdict.LIKELY_ATTACK)
        val history = manager.verdictHistory(id)
        assertThat(history.map { it.cause }).containsExactly(VerdictCause.OPENED, VerdictCause.GATE_CHANGE).inOrder()
        assertThat(history.map { it.verdict }).containsExactly(Verdict.WORTH_A_LOOK, Verdict.LIKELY_ATTACK).inOrder()
    }

    @Test
    fun aLikelyAttackKeepsTheEvidenceOfTheEvaluationThatSetIt() = runTest {
        val events = collect()
        val gate = GateResult(GateId.ATTACH_WINDOW, fired = false, explanationKey = "attach", evidence = emptyMap())
        manager.onGroup(group(1, listOf(nullCipher(2, gates = listOf(gate)), idRequestWith(2, gate))))
        assertThat(store.all.single().verdict).isEqualTo(Verdict.LIKELY_ATTACK)

        // The gate fires now: a new evaluation is lowered to Suspicious. The incident stays Likely
        // attack, so it must not show the harmless line or the lowered evidence of that evaluation.
        manager.onGateStates(mapOf(GateId.ATTACH_WINDOW to true))

        val incident = store.all.single()
        assertThat(incident.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(incident.verdictBeforeGates).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(incident.gatesApplied).isEmpty()
        assertThat(events).hasSize(1)

        // A new finding re-evaluates under the fired gate: the published evidence is still the one
        // of the Threat evaluation.
        val gatedRedirect = finding(
            "redirect_2g",
            SignalClass.MEDIUM,
            3,
            gates = listOf(gate),
            type = IncidentType.FORCED_2G,
        )
        manager.onGroup(group(1, listOf(nullCipher(2, gates = listOf(gate)), idRequestWith(2, gate), gatedRedirect)))
        val last = events.last()
        assertThat(last.update.incident.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(last.result.lowered).isFalse()
        assertThat(last.result.verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(last.result.strong).isEqualTo(2)
        assertThat(last.update.incident.gatesApplied).isEmpty()
    }

    @Test
    fun anUnchangedGateStateIsNotPublished() = runTest {
        val events = collect()
        manager.onGroup(group(1, attack(2)))
        manager.onGateStates(mapOf(GateId.COVERAGE_HOLE to false))
        assertThat(events).hasSize(1)
    }

    // Closing.

    @Test
    fun theIncidentClosesWithItsLastGroupAndAFoldReopensIt() = runTest {
        val events = collect()
        manager.onGroup(group(1, attack(2)))
        manager.onGroup(group(1, attack(2), closed = CloseReason.IDLE))
        assertThat(events.last().update.change).isEqualTo(IncidentChange.CLOSED)
        assertThat(store.all.single().open).isFalse()

        manager.onGroup(group(2, attack(20)))
        assertThat(store.all.single().open).isTrue()
        assertThat(store.all.single().foldCount).isEqualTo(2)
    }

    // Persistence.

    @Test
    fun theStoredIncidentKeepsItsFindingsGatesFoldsAndRange() = runTest {
        val gate = GateResult(GateId.ROAMING_FOREIGN_PLMN, fired = false, explanationKey = "roam", evidence = mapOf())
        manager.onGroup(group(1, listOf(nullCipher(2, gates = listOf(gate)), redirect(2))))
        manager.onGroup(group(2, attack(10)))

        val incident = store.all.single()
        assertThat(incident.signals).hasSize(4)
        assertThat(incident.signals.map { it.analyzerId }.toSet())
            .containsExactly("analyzer_null_cipher", "analyzer_redirect_2g")
        assertThat(incident.signals.first().analyzerVersion).isEqualTo(1)
        assertThat(incident.signals.first().evidenceSeqs).containsExactly(1L)
        assertThat(incident.signals.first().gatesEvaluated).containsExactly(gate)
        assertThat(incident.foldCount).isEqualTo(2)
        assertThat(incident.startEpochMs).isEqualTo(at(2))
        assertThat(incident.endEpochMs).isEqualTo(at(10))
        assertThat(manager.verdictHistory(incident.id).first().atMs).isEqualTo(at(2))
    }

    @Test
    fun theUserVerdictAndReviewSurviveAnUpdate() = runTest {
        manager.onGroup(group(1, attack(2)))
        val id = store.all.single().id
        store.setUserVerdict(id, UserVerdict.FALSE_ALARM)
        store.markReviewed(id)
        manager.onGroup(group(1, attack(2) + idRequest(3)))
        assertThat(store.all.single().userVerdict).isEqualTo(UserVerdict.FALSE_ALARM)
        assertThat(store.all.single().reviewed).isTrue()
    }

    // Status.

    @Test
    fun statusIsTheWorstOpenIncident() = runTest {
        clock.now = at(5)
        manager.onGroup(group(1, listOf(nullCipher(2))))
        assertThat(manager.status.value.verdict).isEqualTo(StatusVerdict.WORTH_A_LOOK)
        manager.onGroup(group(2, attack(3), cluster = CLUSTER_Y))
        assertThat(manager.status.value.verdict).isEqualTo(StatusVerdict.LIKELY_ATTACK)
        assertThat(manager.status.value.lead).isEqualTo(store.all.last().id)
    }

    @Test
    fun infoOnlyIncidentsNeverChangeStatus() = runTest {
        manager.onGroup(group(1, listOf(redirect(2))))
        assertThat(store.all.single().verdict).isEqualTo(Verdict.INFO)
        assertThat(manager.status.value.verdict).isEqualTo(StatusVerdict.ALL_CLEAR)
    }

    @Test
    fun aClosedIncidentKeepsStatusUntilReviewedOr24HoursOld() = runTest {
        manager.onGroup(group(1, attack(2)))
        manager.onGroup(group(1, attack(2), closed = CloseReason.IDLE))
        clock.now = at(60)
        assertThat(manager.refreshStatus().verdict).isEqualTo(StatusVerdict.LIKELY_ATTACK)

        clock.now = at(2) + StatusCalculator.WINDOW_MS + MINUTE_MS
        assertThat(manager.refreshStatus().verdict).isEqualTo(StatusVerdict.ALL_CLEAR)
    }

    @Test
    fun reviewingAClosedIncidentClearsTheStatus() = runTest {
        manager.onGroup(group(1, attack(2)))
        manager.onGroup(group(1, attack(2), closed = CloseReason.IDLE))
        clock.now = at(30)
        store.markReviewed(store.all.single().id)
        assertThat(manager.refreshStatus().verdict).isEqualTo(StatusVerdict.ALL_CLEAR)
    }

    @Test
    fun anOpenIncidentKeepsStatusAlsoWhenReviewed() = runTest {
        manager.onGroup(group(1, attack(2)))
        store.markReviewed(store.all.single().id)
        assertThat(manager.refreshStatus().verdict).isEqualTo(StatusVerdict.LIKELY_ATTACK)
    }

    // Latency.

    @Test
    fun aStrongFindingIsPublishedWithinOneSecond() = runTest {
        val events = collect()
        val started = System.nanoTime()
        manager.onGroup(group(1, listOf(nullCipher(2))))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertThat(events).hasSize(1)
        assertThat(elapsedMs).isLessThan(1_000L)
    }

    @Test
    fun theStreamPublishesTheSameUpdates() = runTest {
        val updates = mutableListOf<IncidentUpdate>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { manager.updates().toList(updates) }
        manager.onGroup(group(1, attack(2)))
        assertThat(updates.single().change).isEqualTo(IncidentChange.OPENED)
        assertThat(updates.single().incident.id).isEqualTo(IncidentId(1))
    }

    private fun idRequestWith(minute: Int, gate: GateResult) =
        idRequest(minute).copy(gatesEvaluated = listOf(gate))
}

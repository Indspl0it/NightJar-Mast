package dev.nightjar.mast.app.wiring.correlation

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.detection.BlindSpot
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import dev.nightjar.mast.correlation.group.ElapsedClock
import dev.nightjar.mast.correlation.incident.WallClock
import dev.nightjar.mast.correlation.notify.IntentKind
import dev.nightjar.mast.correlation.notify.NotificationIntent
import dev.nightjar.mast.replay.pipeline.correlation.CorrelationInputs
import dev.nightjar.mast.replay.pipeline.correlation.CorrelationPipeline
import dev.nightjar.mast.replay.pipeline.correlation.GateStateSource
import dev.nightjar.mast.replay.pipeline.correlation.NotificationIntentPort
import dev.nightjar.mast.replay.pipeline.correlation.PipelineConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** A finding becomes an incident, a repeat folds, a gate change updates the verdict. */
@OptIn(ExperimentalCoroutinesApi::class)
class CorrelationPipelineTest {
    private val store = MemoryIncidentStore()
    private var elapsedNs = 0L
    private var gateAnswer: Map<GateId, Boolean> = emptyMap()
    private val health = RecordingHealth()
    private val delivered = mutableListOf<NotificationIntent>()

    private fun pipeline(
        port: NotificationIntentPort? = NotificationIntentPort { delivered += it },
        load: suspend () -> CorrelationInputs = { TEST_INPUTS },
    ) = CorrelationPipeline(
        store = store,
        load = load,
        gateStates = GateStateSource { gateAnswer },
        intentPort = port,
        health = health,
        elapsed = ElapsedClock { elapsedNs },
        wall = WallClock { BASE_EPOCH_MS + elapsedNs / 1_000_000L },
        // The tick runs by hand in these tests.
        config = PipelineConfig(selfTick = false),
    )

    private suspend fun TestScope.submitAt(pipeline: CorrelationPipeline, minute: Long, vararg findings: Finding) {
        elapsedNs = minute * MINUTE_NS
        pipeline.submit(findings.toList())
        runCurrent()
    }

    @Test
    fun aFindingBecomesAnIncidentWithItsCardAndVerdict() = runTest {
        val pipeline = pipeline()
        pipeline.start(backgroundScope)
        runCurrent()
        submitAt(pipeline, 1, nullCipher(1))

        val incident = store.all.single()
        assertThat(incident.type).isEqualTo(IncidentType.ENCRYPTION_OFF)
        assertThat(incident.verdict).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(pipeline.ready.value).isTrue()
        assertThat(pipeline.worstOpen24h.value).isEqualTo(Verdict.WORTH_A_LOOK)
        assertThat(pipeline.open.value.map { it.id }).containsExactly(incident.id)
        assertThat(delivered.single().kind).isEqualTo(IntentKind.SILENT)
        assertThat(delivered.single().action).isEqualTo("radio_kill_switch")
        assertThat(health.last?.state).isEqualTo(SourceState.LIVE)
    }

    @Test
    fun twoStrongSignalsGiveLikelyAttackAndAHeadsUp() = runTest {
        val pipeline = pipeline()
        pipeline.start(backgroundScope)
        runCurrent()
        submitAt(pipeline, 1, nullCipher(1), identityRequest(1))

        assertThat(store.all.single().verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(store.all.single().type).isEqualTo(IncidentType.SIM_ID_REQUESTED)
        // The findings of a batch are handled one at a time: the first opens the incident with a
        // silent notice, the second raises the verdict and gives the heads-up.
        assertThat(delivered.map { it.kind }).containsExactly(IntentKind.SILENT, IntentKind.HEADS_UP).inOrder()
        assertThat(delivered.map { it.incidentId }.toSet()).containsExactly(store.all.single().id)
    }

    @Test
    fun aRepeatFoldsIntoTheSameIncident() = runTest {
        val pipeline = pipeline()
        pipeline.start(backgroundScope)
        runCurrent()
        submitAt(pipeline, 1, nullCipher(1))
        // 12 minutes later the join window has passed: a new group that folds.
        submitAt(pipeline, 13, nullCipher(13))

        val incident = store.all.single()
        assertThat(incident.foldCount).isEqualTo(2)
        assertThat(incident.endEpochMs).isEqualTo(BASE_EPOCH_MS + 13 * 60_000L)
        assertThat(delivered).hasSize(1)
    }

    @Test
    fun idleGroupsCloseOnTheTick() = runTest {
        val pipeline = pipeline()
        val updates = mutableListOf<IncidentUpdate>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { pipeline.changes().toList(updates) }
        pipeline.start(backgroundScope)
        runCurrent()
        submitAt(pipeline, 1, nullCipher(1))
        elapsedNs = 17 * MINUTE_NS
        pipeline.tick()
        // The incident events reach the pipeline collector in the background scope.
        runCurrent()

        assertThat(store.all.single().open).isFalse()
        assertThat(updates.last().change).isEqualTo(IncidentChange.CLOSED)
        assertThat(delivered.last().kind).isEqualTo(IntentKind.BACK_TO_NORMAL)
    }

    @Test
    fun aGateChangeUpdatesTheVerdict() = runTest {
        val gate = listOf(GateResult(GateId.COVERAGE_HOLE, fired = true, explanationKey = "hole", evidence = mapOf()))
        val pipeline = pipeline()
        pipeline.start(backgroundScope)
        runCurrent()
        submitAt(pipeline, 1, nullCipher(1, gate), identityRequest(1, gate))
        assertThat(store.all.single().verdict).isEqualTo(Verdict.WORTH_A_LOOK)

        gateAnswer = mapOf(GateId.COVERAGE_HOLE to false)
        pipeline.tick()
        // The incident events reach the pipeline collector in the background scope.
        runCurrent()

        assertThat(store.all.single().verdict).isEqualTo(Verdict.LIKELY_ATTACK)
        assertThat(delivered.last().kind).isEqualTo(IntentKind.HEADS_UP)
    }

    @Test
    fun withoutAnAlertPortIntentsAreKeptAndHealthSaysSo() = runTest {
        val pipeline = pipeline(port = null)
        pipeline.start(backgroundScope)
        runCurrent()
        submitAt(pipeline, 1, nullCipher(1))

        assertThat(pipeline.pendingIntents()).hasSize(1)
        assertThat(health.last?.state).isEqualTo(SourceState.DEGRADED)
        assertThat(health.last?.reasonKey).isEqualTo(CorrelationPipeline.REASON_ALERTS_UNBOUND)
    }

    @Test
    fun aFailedDeliveryIsTriedAgainOnTheTickInOrder() = runTest {
        var failing = true
        val pipeline = pipeline(
            port = NotificationIntentPort {
                if (failing) error("synthetic alert failure")
                delivered += it
            },
        )
        pipeline.start(backgroundScope)
        runCurrent()
        submitAt(pipeline, 1, nullCipher(1))
        assertThat(delivered).isEmpty()
        assertThat(pipeline.pendingIntents()).hasSize(1)
        assertThat(health.last?.reasonKey).isEqualTo(CorrelationPipeline.REASON_ALERT_FAILED)

        // The alert pipeline works again: the next tick hands over the kept intent.
        failing = false
        pipeline.tick()
        assertThat(delivered.map { it.kind }).containsExactly(IntentKind.SILENT)
        assertThat(pipeline.pendingIntents()).isEmpty()
        assertThat(health.last?.state).isEqualTo(SourceState.LIVE)
    }

    @Test
    fun aKeptIntentIsDroppedAndCountedAfterTheLastAttempt() = runTest {
        val pipeline = CorrelationPipeline(
            store = store,
            load = { TEST_INPUTS },
            gateStates = null,
            intentPort = NotificationIntentPort { error("synthetic alert failure") },
            health = health,
            elapsed = ElapsedClock { elapsedNs },
            wall = WallClock { BASE_EPOCH_MS + elapsedNs / 1_000_000L },
            config = PipelineConfig(selfTick = false, maxDeliveryAttempts = 2),
        )
        pipeline.start(backgroundScope)
        runCurrent()
        submitAt(pipeline, 1, nullCipher(1))
        assertThat(pipeline.pendingIntents()).hasSize(1)
        // The first try failed at delivery; the second try on the retry is the last one.
        pipeline.retryPending()
        assertThat(pipeline.pendingIntents()).isEmpty()
        assertThat(pipeline.droppedIntents()).isEqualTo(1L)
    }

    @Test
    fun aFailedLoadOpensNoIncidentAndNeverRaisesAVerdict() = runTest {
        val pipeline = pipeline(load = { error("No assets.") })
        pipeline.start(backgroundScope)
        runCurrent()
        // Without the descriptors, the analyzer and the reason of a finding are not known. A signal of
        // unknown evidence does not count and opens nothing, so no verdict and no alert can follow.
        submitAt(pipeline, 1, nullCipher(1), identityRequest(1))

        assertThat(store.all).isEmpty()
        assertThat(delivered).isEmpty()
        assertThat(health.last?.reasonKey).isEqualTo(CorrelationPipeline.REASON_LOAD_FAILED)
    }

    @Test
    fun findingsSubmittedBeforeTheStartAreNotLost() = runTest {
        val pipeline = pipeline()
        elapsedNs = MINUTE_NS
        pipeline.submit(listOf(nullCipher(1)))
        pipeline.start(backgroundScope)
        runCurrent()
        assertThat(store.all).hasSize(1)
    }

    @Test
    fun aSecondStartDoesNothing() = runTest {
        val pipeline = pipeline()
        assertThat(pipeline.start(backgroundScope)).isNotNull()
        assertThat(pipeline.start(backgroundScope)).isNull()
    }

    private class RecordingHealth : HealthRegistry {
        private val state = MutableStateFlow<Map<String, PipelineHealth>>(emptyMap())
        var last: PipelineHealth? = null
            private set

        override fun report(component: String, health: PipelineHealth) {
            last = health
            state.value = state.value + (component to health)
        }

        override val statuses: StateFlow<Map<String, PipelineHealth>> = state

        override val blindSpots: StateFlow<List<BlindSpot>> = MutableStateFlow(emptyList())
    }
}

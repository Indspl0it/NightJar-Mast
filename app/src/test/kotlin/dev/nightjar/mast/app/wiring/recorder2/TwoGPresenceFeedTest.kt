package dev.nightjar.mast.app.wiring.recorder2

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.resume.ResumeSignal
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentStream
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import javax.inject.Provider

@OptIn(ExperimentalCoroutinesApi::class)
class TwoGPresenceFeedTest {

    private val incident = Incident(
        id = IncidentId(1),
        type = IncidentType.FORCED_2G,
        verdict = Verdict.LIKELY_ATTACK,
        verdictBeforeGates = Verdict.LIKELY_ATTACK,
        sims = setOf(SimSlot(0)),
        cells = emptyList(),
        startNs = 1_000,
        endNs = 2_000,
        startEpochMs = 1_700_000_000_000,
        endEpochMs = 1_700_000_001_000,
        open = true,
        foldCount = 1,
        signals = emptyList(),
        gatesApplied = emptySet(),
        actionsTaken = emptyList(),
        userVerdict = UserVerdict.NONE,
        reviewed = false,
    )

    private class Recorder {
        val events = ArrayList<Long>()
        val incidents = ArrayList<IncidentUpdate>()
        var failOnSeq: Long? = null
    }

    private fun feed(
        recorder: Recorder,
        events: () -> Flow<NormalizedEvent>,
        incidents: () -> Flow<IncidentUpdate>? = { null },
        resume: ResumeSignal = ResumeSignal(),
    ) = TwoGPresenceFeed(
        onEvent = { event ->
            if (event.seq == recorder.failOnSeq) throw IllegalStateException("learner failed")
            recorder.events += event.seq
        },
        onIncident = { recorder.incidents += it },
        events = events,
        incidents = incidents,
        resume = resume,
    )

    @Test
    fun everyEventGoesToTheLearnerInOrderAndAFailureIsCounted() = runTest {
        val bus = MutableSharedFlow<NormalizedEvent>(extraBufferCapacity = 16)
        val recorder = Recorder().apply { failOnSeq = 2L }
        val feed = feed(recorder, { bus })

        assertThat(feed.start(backgroundScope)).isTrue()
        runCurrent()
        (1L..4L).forEach { bus.emit(NormalizedEvent(seq = it)) }
        runCurrent()

        assertThat(recorder.events).containsExactly(1L, 3L, 4L).inOrder()
        assertThat(feed.eventFailures).isEqualTo(1)
    }

    @Test
    fun aSecondStartDoesNothing() = runTest {
        val feed = feed(Recorder(), { MutableSharedFlow() })

        assertThat(feed.start(backgroundScope)).isTrue()
        assertThat(feed.start(backgroundScope)).isFalse()
    }

    @Test
    fun incidentsGoToTheLearner() = runTest {
        val stream = MutableSharedFlow<IncidentUpdate>(extraBufferCapacity = 4)
        val recorder = Recorder()
        val feed = feed(recorder, { MutableSharedFlow() }, { stream })

        feed.start(backgroundScope)
        runCurrent()
        stream.emit(IncidentUpdate(incident, IncidentChange.OPENED))
        runCurrent()

        assertThat(recorder.incidents.map { it.change }).containsExactly(IncidentChange.OPENED)
    }

    @Test
    fun aFailedSourceIsCollectedAgainOnlyAtTheNextResumeEvent() = runTest {
        var subscriptions = 0
        val recorder = Recorder()
        val source: () -> Flow<NormalizedEvent> = {
            flow {
                subscriptions++
                emit(NormalizedEvent(seq = subscriptions.toLong()))
                throw IllegalStateException("source failed")
            }
        }
        val resume = ResumeSignal()
        val feed = feed(recorder, source, resume = resume)

        feed.start(backgroundScope)
        runCurrent()
        assertThat(subscriptions).isEqualTo(1)
        advanceTimeBy(3_600_000)
        runCurrent()
        assertThat(subscriptions).isEqualTo(1)
        resume.fire()
        runCurrent()

        assertThat(subscriptions).isEqualTo(2)
        assertThat(recorder.events).containsExactly(1L, 2L).inOrder()
        assertThat(feed.sourceFailures).isEqualTo(2)
    }

    @Test
    fun theIncidentStreamWinsOverTheStore() {
        val updates = MutableSharedFlow<IncidentUpdate>()
        val stream = object : IncidentStream {
            override fun updates(): Flow<IncidentUpdate> = updates
        }

        assertThat(TwoGPresenceFeed.incidentSource(Provider { stream }, null)).isSameInstanceAs(updates)
        assertThat(TwoGPresenceFeed.incidentSource(null, null)).isNull()
    }
}

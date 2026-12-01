package dev.nightjar.mast.detection.runtime.exec

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.PipelineHealth
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DetectorSchedulerTest {

    /** Records each finding with the virtual time at which the sink got it. */
    private class RecordingSink(private val now: () -> Long) : FindingSink {
        val received = mutableListOf<Pair<Long, Finding>>()
        var failNext = 0
        var hang = false

        // When set, each call waits until the gate opens.
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun accept(findings: List<Finding>) {
            if (hang) awaitCancellation()
            gate?.await()
            if (failNext > 0) {
                failNext--
                throw IllegalStateException("synthetic sink failure")
            }
            findings.forEach { received += now() to it }
        }

        val findings: List<Finding>
            get() = received.map { it.second }
    }

    private class Harness(
        val scope: TestScope,
        analyzers: List<CompiledAnalyzer> = listOf(Analyzers.identity, Analyzers.nullCipher),
        inputs: ActivationInputs = everythingAvailable(),
        config: SchedulerConfig = SchedulerConfig(),
        contexts: AnalyzerContextSource = ScriptedContexts(simContext = simContext()),
        laneDispatcher: ((Int) -> CoroutineDispatcher)? = null,
    ) {
        val bus = FakeEventBus(capacity = 1024)
        val activation = MutableStateFlow(inputs)
        val sink = RecordingSink { scope.testScheduler.currentTime }
        val laneKeys = mutableListOf<Int>()
        private val testDispatcher = StandardTestDispatcher(scope.testScheduler)
        val scheduler = DetectorScheduler(
            bus = bus,
            analyzers = analyzers,
            activationInputs = activation,
            contexts = contexts,
            sink = sink,
            simDispatcher = { sim ->
                laneKeys += sim
                laneDispatcher?.invoke(sim) ?: testDispatcher
            },
            clock = MonotonicClock { scope.testScheduler.currentTime * MS },
            wallClock = FIXED_WALL,
            cpuClock = StepCpuClock(),
            config = config,
        )
        val job = scheduler.start(scope.backgroundScope)

        init {
            scope.runCurrent()
            check(bus.subscriptionCount.value == 1) { "The scheduler did not subscribe to the bus." }
        }
    }

    @Test
    fun `a finding reaches the sink in the same virtual moment as its event`() = runTest {
        val h = Harness(this)
        advanceTimeBy(5_000)
        val sentAt = testScheduler.currentTime
        h.bus.send(securityMode(1, sentAt * MS))
        runCurrent()
        val (at, finding) = h.sink.received.single()
        assertThat(finding.analyzerId).isEqualTo("null_cipher")
        // The event-to-finding latency must stay at or below 1 s.
        assertThat(at - sentAt).isAtMost(1_000L)
    }

    @Test
    fun `until activation inputs are known, no analyzer runs`() = runTest {
        val h = Harness(this, inputs = ActivationInputs.NOTHING_KNOWN)
        h.bus.send(securityMode(1, 0))
        runCurrent()
        assertThat(h.sink.received).isEmpty()
        assertThat(h.scheduler.activation.value.activeIds).isEmpty()
    }

    @Test
    fun `a change of the registry map re-evaluates activation`() = runTest {
        val h = Harness(this, inputs = ActivationInputs.NOTHING_KNOWN)
        h.activation.value = everythingAvailable()
        runCurrent()
        h.bus.send(securityMode(1, 0))
        runCurrent()
        assertThat(h.sink.findings.map { it.evidenceSeqs }).containsExactly(listOf(1L))

        h.activation.value = everythingAvailable().let {
            it.copy(capabilities = it.capabilities - cap("obs.nas.security_mode"))
        }
        runCurrent()
        h.bus.send(securityMode(2, SECOND))
        runCurrent()
        assertThat(h.sink.findings).hasSize(1)
        assertThat(h.scheduler.activation.value.of("null_cipher")?.blockers)
            .containsExactly(Blocker(BlockReason.CAPABILITY_UNKNOWN, "obs.nas.security_mode"))
    }

    @Test
    fun `each SIM has its own lane and keeps its order`() = runTest {
        val h = Harness(this)
        h.bus.send(securityMode(1, 0, sim = 0))
        h.bus.send(securityMode(2, 0, sim = 1))
        h.bus.send(securityMode(3, SECOND, sim = 0))
        h.bus.send(securityMode(4, SECOND, sim = 1))
        runCurrent()
        assertThat(h.laneKeys).containsExactly(0, 1).inOrder()
        val bySim = h.sink.findings.groupBy({ it.sim.index }, { it.evidenceSeqs.single() })
        assertThat(bySim[0]).containsExactly(1L, 3L).inOrder()
        assertThat(bySim[1]).containsExactly(2L, 4L).inOrder()
    }

    @Test
    fun `a device-wide monitoring gap makes the sequences of a SIM lane start again`() = runTest {
        val h = Harness(this)
        h.bus.send(registration(1, 0, sim = 0))
        runCurrent()
        h.bus.send(monitoringGap(2, SECOND, sim = -1))
        runCurrent()
        h.bus.send(identityRequest(3, 2 * SECOND, sim = 0))
        runCurrent()
        assertThat(h.sink.findings.filter { it.analyzerId == "identity_request_sequence" }).isEmpty()
        assertThat(h.scheduler.laneStats.value[0]?.gapResets).isEqualTo(1)
        assertThat(h.laneKeys).containsExactly(0, -1).inOrder()
    }

    @Test
    fun `without a gap the same events make a finding`() = runTest {
        val h = Harness(this)
        h.bus.send(registration(1, 0, sim = 0))
        h.bus.send(identityRequest(3, 2 * SECOND, sim = 0))
        runCurrent()
        assertThat(h.sink.findings.map { it.analyzerId }).containsExactly("identity_request_sequence")
    }

    @Test
    fun `a device-wide context change reaches a Kotlin analyzer on a SIM lane`() = runTest {
        val analyzer = ScriptedKotlinAnalyzer()
        val h = Harness(this, analyzers = listOf(Analyzers.kotlin(analyzer, Analyzers.CONTEXT_YAML)))
        // The first SIM 0 event opens the SIM 0 lane.
        h.bus.send(servingCellWith(1, 0, Confidence.CONFIDENCE_HIGH))
        runCurrent()
        h.bus.send(netTypeChanged(2, SECOND, Confidence.CONFIDENCE_UNSPECIFIED).copy(sim = -1))
        runCurrent()
        // Two events on the SIM 0 lane. The device lane has no SIM context, so it skips the step.
        assertThat(analyzer.events).isEqualTo(2)
        assertThat(h.scheduler.laneStats.value[-1]?.analyzers?.single()?.skippedNoContext).isEqualTo(1)
    }

    @Test
    fun `the reset after a lane drop comes after the queued events and before the next one`() = runTest {
        val blocker = ScriptedKotlinAnalyzer { event, _, state, nowNs ->
            val findings = if (event == null) emptyList() else listOf(kotlinFinding(SIM_0, nowNs, event.seq))
            AnalyzerStep(state, findings)
        }
        val h = Harness(
            this,
            analyzers = listOf(Analyzers.identity, Analyzers.kotlin(blocker)),
            config = SchedulerConfig(simQueueCapacity = 3),
        )
        // The cell finding waits in the sink, so the lane takes no more events for now.
        val gate = CompletableDeferred<Unit>()
        h.sink.gate = gate
        h.bus.send(servingCell(1, 0))
        runCurrent()
        // Three events fill the queue. The registration starts the identity sequence.
        h.bus.send(registration(2, 0))
        h.bus.send(servingCell(3, 0))
        h.bus.send(servingCell(4, 0))
        runCurrent()
        // The queue is full: this event is dropped.
        h.bus.send(servingCell(5, 0))
        runCurrent()
        assertThat(h.scheduler.stats.value.laneOverflow).isAtLeast(1)
        gate.complete(Unit)
        runCurrent()
        // The three queued events ran before the gap: no reset yet.
        assertThat(h.sink.findings.map { it.evidenceSeqs.single() }).containsExactly(1L, 3L, 4L).inOrder()
        assertThat(h.scheduler.laneStats.value[0]?.laneDropResets).isEqualTo(0)
        // The next event after the drop carries the reset, so the identity request finds the
        // machine idle and makes no finding.
        h.bus.send(identityRequest(6, SECOND))
        runCurrent()
        assertThat(h.scheduler.laneStats.value[0]?.laneDropResets).isEqualTo(1)
        assertThat(h.sink.findings.filter { it.analyzerId == "identity_request_sequence" }).isEmpty()
    }

    @Test
    fun `with no drop the same events make an identity finding`() = runTest {
        val h = Harness(this, config = SchedulerConfig(simQueueCapacity = 3))
        h.bus.send(registration(2, 0))
        h.bus.send(identityRequest(6, SECOND))
        runCurrent()
        assertThat(h.sink.findings.map { it.analyzerId }).containsExactly("identity_request_sequence")
        assertThat(h.scheduler.laneStats.value[0]?.laneDropResets).isEqualTo(0)
    }

    @Test
    fun `a full lane queue drops the new event, counts it and makes one health event`() = runTest {
        val h = Harness(this, config = SchedulerConfig(simQueueCapacity = 1))
        // The sink never returns, so the lane stays in its first batch and takes no more events.
        h.sink.hang = true
        h.bus.send(securityMode(1, 0))
        runCurrent()
        // The bus is not blocked: the collector still takes every event.
        repeat(4) { h.bus.send(securityMode(it + 2L, 0)) }
        runCurrent()
        // Events 3, 4 and 5 overflow. The health event goes back through the bus to the same full
        // lane, so it overflows too, without a second health event.
        assertThat(h.scheduler.stats.value.laneOverflow).isEqualTo(4)
        val health = h.bus.healthEvents.single().pipeline_health
        assertThat(health?.component_id).isEqualTo(DetectorScheduler.LANE_COMPONENT)
        assertThat(health?.state).isEqualTo(PipelineHealth.State.STATE_DEGRADED)
        assertThat(health?.detail_code).isEqualTo(DetectorScheduler.DETAIL_LANE_FULL)
    }

    @Test
    fun `an event with a malformed SIM index is counted and dropped`() = runTest {
        val h = Harness(this)
        h.bus.send(securityMode(1, 0, sim = -2))
        runCurrent()
        assertThat(h.scheduler.stats.value.malformedSim).isEqualTo(1)
        assertThat(h.laneKeys).isEmpty()
    }

    @Test
    fun `a SIM index beyond the lane limit is counted and dropped`() = runTest {
        val h = Harness(this, config = SchedulerConfig(maxSimLanes = 1))
        h.bus.send(securityMode(1, 0, sim = 0))
        h.bus.send(securityMode(2, 0, sim = 1))
        runCurrent()
        assertThat(h.scheduler.stats.value.noLane).isEqualTo(1)
        assertThat(h.sink.findings.map { it.sim.index }).containsExactly(0)
    }

    @Test
    fun `a sink failure is counted and the lane goes on`() = runTest {
        val h = Harness(this)
        h.sink.failNext = 1
        h.bus.send(securityMode(1, 0))
        runCurrent()
        h.bus.send(securityMode(2, SECOND))
        runCurrent()
        assertThat(h.scheduler.stats.value.sinkFailures).isEqualTo(1)
        assertThat(h.sink.findings.map { it.evidenceSeqs.single() }).containsExactly(2L)
    }

    @Test
    fun `a health event of a lane goes to the bus, and a refused one is counted`() = runTest {
        val analyzer = ScriptedKotlinAnalyzer { _, _, _, _ -> throw IllegalStateException("synthetic") }
        val h = Harness(this, analyzers = listOf(Analyzers.kotlin(analyzer)))
        repeat(5) { h.bus.send(servingCell(it.toLong(), it * SECOND)) }
        runCurrent()
        val health = h.bus.healthEvents.single().pipeline_health
        assertThat(health?.component_id).isEqualTo("cloned_cell")
        assertThat(health?.state).isEqualTo(PipelineHealth.State.STATE_DISABLED)
        assertThat(h.scheduler.laneStats.value[0]?.analyzers?.single()?.mode).isEqualTo(AnalyzerMode.DISABLED)

        val failing = ScriptedKotlinAnalyzer { _, _, _, _ -> throw IllegalStateException("synthetic") }
        val refused = Harness(this, analyzers = listOf(Analyzers.kotlin(failing)))
        repeat(5) { refused.bus.send(servingCell(it.toLong(), it * SECOND)) }
        // The events wait in the bus buffer. From now on the bus refuses new events.
        refused.bus.bufferFull = true
        runCurrent()
        assertThat(refused.scheduler.stats.value.healthNotPublished).isEqualTo(1)
    }

    @Test
    fun `a lane gives no tick on a fixed interval when no analyzer has a deadline`() = runTest {
        // The analyzer gives no deadline (null): only an event can change its state.
        val analyzer = ScriptedKotlinAnalyzer()
        val h = Harness(this, analyzers = listOf(Analyzers.kotlin(analyzer)))
        h.bus.send(servingCell(1, 0))
        runCurrent()
        advanceTimeBy(60_000)
        runCurrent()
        assertThat(analyzer.tickTimes).isEmpty()
    }

    @Test
    fun `a lane ticks an analyzer when its deadline comes and not before`() = runTest {
        val seen = mutableListOf<Byte>()
        val analyzer = ScriptedKotlinAnalyzer { event, _, state, nowNs ->
            when {
                event != null -> {
                    seen += state[0]
                    AnalyzerStep(state)
                }
                // The window of this analyzer closes at 5 s.
                nowNs >= 5 * SECOND -> AnalyzerStep(byteArrayOf(CLOSED))
                else -> AnalyzerStep(state)
            }
        }
        // The state byte is 0 until the window closes. The deadline is 5 s.
        analyzer.deadline = { state, _ -> if (state[0] == CLOSED) null else 5 * SECOND }
        val h = Harness(this, analyzers = listOf(Analyzers.kotlin(analyzer)))
        h.bus.send(servingCell(1, 0))
        runCurrent()
        advanceTimeBy(4_000)
        runCurrent()
        h.bus.send(servingCell(2, 4 * SECOND))
        runCurrent()
        assertThat(seen).containsExactly(0.toByte(), 0.toByte()).inOrder()

        // No event arrives: the deadline alone wakes the lane and closes the window.
        advanceTimeBy(2_000)
        runCurrent()
        h.bus.send(servingCell(3, 6 * SECOND))
        runCurrent()
        assertThat(seen.last()).isEqualTo(CLOSED)
    }

    @Test
    fun `cancelling the job stops the lanes`() = runTest {
        val analyzer = ScriptedKotlinAnalyzer()
        val h = Harness(this, analyzers = listOf(Analyzers.kotlin(analyzer)))
        h.bus.send(servingCell(1, 0))
        runCurrent()
        h.job.cancel()
        runCurrent()
        val ticksBeforeCancel = analyzer.ticks
        assertThat(h.bus.subscriptionCount.value).isEqualTo(0)
        h.bus.send(servingCell(2, SECOND))
        advanceTimeBy(5_000)
        runCurrent()
        assertThat(analyzer.events).isEqualTo(1)
        assertThat(analyzer.ticks).isEqualTo(ticksBeforeCancel)
    }
}

// The state that the deadline test analyzer has after its window closed.
private const val CLOSED: Byte = 0x7f

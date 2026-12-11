package dev.nightjar.mast.detection.runtime.exec

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.model.detection.Finding
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import nightjar.contract.v1.PipelineHealth
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Two real threads share the full-queue flag of a SIM lane: the collector coroutine that drops
 * events and sets it, and the lane thread that clears it when its queue is empty. Whoever flips the
 * flag publishes the one health event of that change.
 *
 * With the old code the lane never published an end of the fault. The wait for the OK event then
 * runs into its time limit, and the test fails there.
 */
class LaneFaultConcurrencyTest {
    private class GatedSink : FindingSink {
        @Volatile var entered: CountDownLatch = CountDownLatch(1)

        @Volatile var gate: CompletableDeferred<Unit> = CompletableDeferred()

        val accepted = AtomicLong(0L)

        override suspend fun accept(findings: List<Finding>) {
            accepted.addAndGet(findings.size.toLong())
            entered.countDown()
            gate.await()
        }
    }

    private class Rig(config: SchedulerConfig) : AutoCloseable {
        // Room for every event of the storm test and its health events. A full bus refuses a health
        // event, and then the fault starts and the fault ends no longer pair up.
        val bus = FakeEventBus(capacity = BUS_CAPACITY)
        val sink = GatedSink()
        private val laneExecutor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "test-lane") }
        private val laneDispatcher = laneExecutor.asCoroutineDispatcher()

        // The collector runs in the thread that publishes. Every event is thus in its lane queue or
        // dropped when the publish call returns, and no late event starts a fault after the test
        // went on. The lane keeps its own thread, so two real threads still share the flag.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val scheduler = DetectorScheduler(
            bus = bus,
            analyzers = listOf(Analyzers.nullCipher),
            activationInputs = MutableStateFlow(everythingAvailable()),
            contexts = ScriptedContexts(simContext = simContext()),
            sink = sink,
            simDispatcher = { laneDispatcher },
            clock = MonotonicClock { System.nanoTime() },
            wallClock = FIXED_WALL,
            cpuClock = StepCpuClock(),
            config = config,
        )

        init {
            scheduler.start(scope)
            runBlocking { withTimeout(WAIT_MS) { bus.subscriptionCount.first { it == 1 } } }
        }

        private val seq = AtomicLong(0L)

        fun send(count: Int) {
            repeat(count) {
                val next = seq.incrementAndGet()
                bus.tryPublish(securityMode(next, next * MS))
            }
        }

        fun states(): List<PipelineHealth.State?> = bus.healthEvents.map { it.pipeline_health?.state }

        fun count(state: PipelineHealth.State): Int = states().count { it == state }

        fun awaitCount(state: PipelineHealth.State, expected: Int) {
            val limit = System.nanoTime() + WAIT_MS * MS
            while (count(state) < expected) {
                check(System.nanoTime() < limit) { "Waited for $expected $state events, saw ${states()}." }
                Thread.sleep(POLL_MS)
            }
        }

        override fun close() {
            scope.cancel()
            laneDispatcher.close()
        }
    }

    @Test
    fun `each full queue fault ends with one OK event after the lane drains, in order`() {
        Rig(SchedulerConfig(simQueueCapacity = 2)).use { rig ->
            repeat(3) { round ->
                rig.sink.entered = CountDownLatch(1)
                rig.sink.gate = CompletableDeferred()
                rig.send(1)
                // The lane thread is now blocked in the sink, so its queue fills and drops events.
                assertThat(rig.sink.entered.await(WAIT_MS, TimeUnit.MILLISECONDS)).isTrue()
                val producer = Thread { rig.send(200) }
                producer.start()
                producer.join(WAIT_MS)
                rig.awaitCount(PipelineHealth.State.STATE_DEGRADED, round + 1)
                // No end of the fault while the lane still has events queued.
                assertThat(rig.count(PipelineHealth.State.STATE_OK)).isEqualTo(round)

                rig.sink.gate.complete(Unit)
                rig.awaitCount(PipelineHealth.State.STATE_OK, round + 1)
            }
            assertThat(rig.states()).containsExactly(
                PipelineHealth.State.STATE_DEGRADED,
                PipelineHealth.State.STATE_OK,
                PipelineHealth.State.STATE_DEGRADED,
                PipelineHealth.State.STATE_OK,
                PipelineHealth.State.STATE_DEGRADED,
                PipelineHealth.State.STATE_OK,
            ).inOrder()
        }
    }

    @Test
    fun `a storm of events while the lane drains leaves no unmatched fault`() {
        Rig(SchedulerConfig(simQueueCapacity = 2)).use { rig ->
            rig.sink.gate.complete(Unit)
            val threads = List(4) { Thread { repeat(50) { rig.send(100) } } }
            threads.forEach { it.start() }
            threads.forEach { it.join(WAIT_MS) }
            // Settle: every fault that started has ended, so both counts are equal and stop changing.
            val limit = System.nanoTime() + WAIT_MS * MS
            var stable = 0
            while (stable < SETTLED_CHECKS) {
                check(System.nanoTime() < limit) { "The health events did not settle: ${rig.states()}." }
                val degraded = rig.count(PipelineHealth.State.STATE_DEGRADED)
                val ok = rig.count(PipelineHealth.State.STATE_OK)
                stable = if (degraded == ok) stable + 1 else 0
                Thread.sleep(POLL_MS)
            }
            val degraded = rig.count(PipelineHealth.State.STATE_DEGRADED)
            assertThat(degraded).isEqualTo(rig.count(PipelineHealth.State.STATE_OK))
            assertThat(rig.scheduler.stats.value.healthNotPublished).isEqualTo(0L)
            // The flag allows one DEGRADED event for each fault, so a fault run never repeats it.
            assertThat(rig.scheduler.stats.value.laneOverflow).isAtLeast(degraded.toLong())
        }
    }

    private companion object {
        const val WAIT_MS: Long = 15_000L
        const val POLL_MS: Long = 10L
        const val SETTLED_CHECKS: Int = 20
        const val BUS_CAPACITY: Int = 32_768
    }
}

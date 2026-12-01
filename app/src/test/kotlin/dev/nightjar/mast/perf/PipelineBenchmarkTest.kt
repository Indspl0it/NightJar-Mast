package dev.nightjar.mast.perf

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.detection.bus.BusClock
import dev.nightjar.mast.detection.bus.BusConfig
import dev.nightjar.mast.detection.bus.ReorderingEventBus
import dev.nightjar.mast.detection.runtime.exec.SimPipeline
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Micro-benchmarks of the event pipeline on the JVM. Each benchmark processes 100,000 events, in
 * warm-up runs and then measured runs, and checks the median throughput: at least the floor of
 * the baseline file (5,000 events/s), and no more than the allowed regression (20 %) below the
 * stored median of that benchmark.
 *
 * - bus: the production event bus with its reorder window, two SIM lanes, one subscriber.
 * - analyzer_runtime: the production SIM lanes with the bundled null cipher analyzer, in batches.
 * - correlator: the signal classifier, the incident grouper and the phenomenon merger.
 * - pipeline: all three together, with the analyzer lanes and the correlator in a bus subscriber.
 *
 * Only the `nightjarPerf` task runs this package, in the nightly build. The unit tests leave it
 * out. The results go to `build/reports/perf`.
 */
class PipelineBenchmarkTest {

    private val baseline = PerfBaseline.load()

    private fun verify(result: BenchResult) {
        PerfReport.write(baseline, result)
        val problem = baseline.problemOf(result)
        assertWithMessage(problem ?: "").that(problem).isNull()
    }

    @Test
    fun `the baseline file names every benchmark and the floor of the requirement`() {
        assertThat(baseline.medians.keys).containsExactly(BUS, ANALYZER_RUNTIME, CORRELATOR, PIPELINE)
        assertThat(baseline.minEventsPerSecond).isAtLeast(MIN_FLOOR)
        assertThat(baseline.maxRegression).isAtMost(MAX_REGRESSION)
    }

    @Test
    fun `the event bus delivers 100,000 events fast enough and drops none`() {
        verify(PerfRunner.measure(BUS, PerfEvents.COUNT.toLong()) { busRun { } })
    }

    @Test
    fun `the analyzer runtime processes 100,000 events fast enough`() {
        val batches = PerfEvents.all().groupBy { it.sim }.mapValues { (_, events) -> events.chunked(BATCH) }
        verify(
            PerfRunner.measure(ANALYZER_RUNTIME, PerfEvents.COUNT.toLong()) {
                val lanes = batches.keys.associateWith { NullCipherAnalyzer.lane(it) }
                var findings = 0
                val start = System.nanoTime()
                for ((sim, simBatches) in batches) {
                    val lane = lanes.getValue(sim)
                    for (batch in simBatches) findings += lane.onEvents(batch).findings.size
                }
                val elapsed = System.nanoTime() - start
                assertThat(findings).isEqualTo(PerfEvents.nullCipherCount)
                for (lane in lanes.values) assertThat(lane.stats().analyzers.single().belowConfidence).isEqualTo(0L)
                elapsed
            },
        )
    }

    @Test
    fun `the correlator processes 100,000 findings fast enough`() {
        val findings = PerfFindings.all
        verify(
            PerfRunner.measure(CORRELATOR, findings.size.toLong()) {
                val stage = CorrelatorStage()
                val start = System.nanoTime()
                for (finding in findings) stage.accept(finding)
                stage.finish()
                val elapsed = System.nanoTime() - start
                assertThat(stage.findings).isEqualTo(findings.size.toLong())
                assertThat(stage.signals).isGreaterThan(0L)
                elapsed
            },
        )
    }

    @Test
    fun `the bus, the analyzer runtime and the correlator together process 100,000 events fast enough`() {
        verify(
            PerfRunner.measure(PIPELINE, PerfEvents.COUNT.toLong()) {
                val lanes = HashMap<Int, SimPipeline>()
                val stage = CorrelatorStage()
                // The subscriber is one coroutine, so the lanes and the stage have one caller.
                val elapsed = busRun { event ->
                    val lane = lanes.getOrPut(event.sim) { NullCipherAnalyzer.lane(event.sim) }
                    for (finding in lane.onEvents(listOf(event)).findings) stage.accept(finding)
                }
                stage.finish()
                assertThat(stage.findings).isEqualTo(PerfEvents.nullCipherCount.toLong())
                elapsed
            },
        )
    }

    /**
     * Publishes the whole stream on a new bus and returns the nanoseconds from the first publish
     * to the delivery of the last event to one subscriber, which runs [handle] for each event.
     * Each chunk gets the bus clock as its event time, as a live producer does.
     */
    private fun busRun(handle: (NormalizedEvent) -> Unit): Long = runBlocking {
        val dispatchers = ConcurrentHashMap<Int, ExecutorCoroutineDispatcher>()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Default)
        try {
            val bus = ReorderingEventBus(
                scope = scope,
                config = BusConfig(),
                clock = BusClock { System.nanoTime() },
                laneDispatcher = { key ->
                    dispatchers.computeIfAbsent(key) { Executors.newSingleThreadExecutor().asCoroutineDispatcher() }
                },
                log = { _, _ -> },
            )
            val received = AtomicLong()
            val done = CompletableDeferred<Unit>()
            bus.subscribe(name = "perf") { envelope ->
                handle(envelope.event)
                if (received.incrementAndGet() == PerfEvents.COUNT.toLong()) done.complete(Unit)
            }
            val start = System.nanoTime()
            var from = 0
            while (from < PerfEvents.COUNT) {
                val to = minOf(from + CHUNK, PerfEvents.COUNT)
                bus.publish(PerfEvents.range(from, to, baseNs = System.nanoTime(), stepNs = 0L))
                from = to
            }
            withTimeout(TIMEOUT_MS) { done.await() }
            val elapsed = System.nanoTime() - start
            assertThat(bus.stats.value.dropped).isEqualTo(0L)
            assertThat(received.get()).isEqualTo(PerfEvents.COUNT.toLong())
            elapsed
        } finally {
            job.cancel()
            dispatchers.values.forEach { it.close() }
        }
    }

    private companion object {
        const val BUS = "bus"
        const val ANALYZER_RUNTIME = "analyzer_runtime"
        const val CORRELATOR = "correlator"
        const val PIPELINE = "pipeline"

        /** The required throughput and the allowed regression. The baseline file may be stricter. */
        const val MIN_FLOOR = 5_000.0
        const val MAX_REGRESSION = 0.20

        /** Events per analyzer batch, and per publish call. */
        const val BATCH = 64
        const val CHUNK = 256

        /** One run at the floor takes 20 s. A run that takes 6 times that has stalled. */
        const val TIMEOUT_MS = 120_000L
    }
}

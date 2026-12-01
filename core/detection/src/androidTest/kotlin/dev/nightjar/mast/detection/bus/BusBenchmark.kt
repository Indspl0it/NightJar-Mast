package dev.nightjar.mast.detection.bus

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import kotlin.random.Random

/**
 * The bus at the reference event rate on a real phone.
 *
 * It publishes about 530 events per second for 30 seconds, after 2 seconds of warm-up, on two SIM
 * lanes. Event times lag the publish time by a random amount up to half the reorder window, so the
 * reorder buffer works as in normal use. Six subscribers take every event: the recorder and the
 * analyzer runtime with [DeliveryPolicy.BLOCKING_SUSPEND], four screens and consoles with
 * [DeliveryPolicy.DROP_OLDEST].
 *
 * It records, and checks against the limits:
 * - the 99th percentile time from publish to delivery, over all subscribers: 300 ms or less, the
 *   reorder window included;
 * - the heap the bus holds, measured after a garbage collection every 5 seconds: 8 MB or less;
 * - the longest single publish call: 5 ms or less.
 *
 * The numbers go to the instrumentation status (visible with `am instrument -r`) and to logcat under
 * the tag [TAG], so a run on the reference phone records them. Events hold synthetic values only.
 */
@RunWith(AndroidJUnit4::class)
class BusBenchmark {

    @Test
    fun referenceRateMeetsLatencyMemoryAndPublishLimits() {
        val result = runBlocking { measure() }
        report(result)
        assertTrue("p99 publish-to-deliver ${result.p99Ms} ms > $MAX_P99_MS ms", result.p99Ms <= MAX_P99_MS)
        assertTrue(
            "bus heap ${result.maxRetainedBytes} bytes > $MAX_RETAINED_BYTES bytes",
            result.maxRetainedBytes <= MAX_RETAINED_BYTES,
        )
        assertTrue(
            "longest publish ${result.maxPublishNs} ns > $MAX_PUBLISH_NS ns",
            result.maxPublishNs <= MAX_PUBLISH_NS,
        )
        assertTrue("events were refused: ${result.refused}", result.refused == 0)
        assertTrue("a must-see subscriber lost events", result.blockingLost == 0L)
    }

    private suspend fun measure(): BenchmarkResult {
        // Everything the test itself keeps is allocated before the heap baseline.
        val publishNs = LongArray(TOTAL_EVENTS)
        val latencies = Array(SUBSCRIBERS.size) { LongArray(TOTAL_EVENTS) }
        val counts = Array(SUBSCRIBERS.size) { AtomicInteger() }
        val events = Array(TOTAL_EVENTS) { index -> syntheticEvent(index) }
        val random = Random(SEED)
        val lags = LongArray(TOTAL_EVENTS) { random.nextLong(0, MAX_LAG_NS) }

        val dispatchers = ConcurrentHashMap<Int, ExecutorCoroutineDispatcher>()
        val handlerDispatcher = Executors.newFixedThreadPool(HANDLER_THREADS).asCoroutineDispatcher()
        val baselineBytes = retainedHeapBytes()
        val scope = CoroutineScope(SupervisorJob())
        val bus = ReorderingEventBus(
            scope = scope,
            config = BusConfig(),
            clock = BusClock { SystemClock.elapsedRealtimeNanos() },
            laneDispatcher = { key ->
                dispatchers.computeIfAbsent(key) { Executors.newSingleThreadExecutor().asCoroutineDispatcher() }
            },
            log = BusLog { message, error -> Log.w(TAG, message, error) },
        )
        val subscriptions = SUBSCRIBERS.mapIndexed { slot, (name, policy) ->
            bus.subscribe(name = name, policy = policy, context = handlerDispatcher) { envelope ->
                val index = envelope.event.seq.toInt()
                val latency = SystemClock.elapsedRealtimeNanos() - publishNs[index]
                if (index >= WARMUP_EVENTS) {
                    val at = counts[slot].getAndIncrement()
                    if (at < TOTAL_EVENTS) latencies[slot][at] = latency
                }
            }
        }

        var maxPublishNs = 0L
        var refused = 0
        var maxRetained = 0L
        val startNs = SystemClock.elapsedRealtimeNanos()
        var nextSampleNs = startNs + SAMPLE_INTERVAL_NS
        for (index in 0 until TOTAL_EVENTS) {
            val dueNs = startNs + index * NANOS_PER_SECOND / RATE_PER_SECOND
            var nowNs = SystemClock.elapsedRealtimeNanos()
            if (dueNs > nowNs) LockSupport.parkNanos(dueNs - nowNs)
            nowNs = SystemClock.elapsedRealtimeNanos()
            publishNs[index] = nowNs
            val event = events[index].copy(ts_elapsed_ns = nowNs - lags[index])
            val before = SystemClock.elapsedRealtimeNanos()
            if (!bus.tryPublish(event)) refused++
            val took = SystemClock.elapsedRealtimeNanos() - before
            if (index >= WARMUP_EVENTS && took > maxPublishNs) maxPublishNs = took
            if (nowNs >= nextSampleNs) {
                maxRetained = maxOf(maxRetained, retainedHeapBytes() - baselineBytes)
                nextSampleNs += SAMPLE_INTERVAL_NS
            }
        }
        // Let the last events leave the reorder window and reach every subscriber.
        val drainUntil = SystemClock.elapsedRealtimeNanos() + DRAIN_NS
        while (SystemClock.elapsedRealtimeNanos() < drainUntil && subscriptions.any { it.stats.value.queued > 0 }) {
            LockSupport.parkNanos(DRAIN_STEP_NS)
        }
        LockSupport.parkNanos(DRAIN_STEP_NS)

        val stats = subscriptions.map { it.stats.value }
        val late = bus.reorderStats().late
        // Joining the bus job makes every handler write visible here.
        val busJob = requireNotNull(scope.coroutineContext[Job])
        busJob.cancelAndJoin()
        dispatchers.values.forEach { it.close() }
        handlerDispatcher.close()

        val blockingLost = SUBSCRIBERS.indices
            .filter { SUBSCRIBERS[it].second == DeliveryPolicy.BLOCKING_SUSPEND }
            .sumOf { slot -> (MEASURED_EVENTS - counts[slot].get()).toLong().coerceAtLeast(0L) }
        val all = LongArray(counts.sumOf { minOf(it.get(), TOTAL_EVENTS) })
        var at = 0
        for (slot in SUBSCRIBERS.indices) {
            val n = minOf(counts[slot].get(), TOTAL_EVENTS)
            latencies[slot].copyInto(all, destinationOffset = at, startIndex = 0, endIndex = n)
            at += n
        }
        all.sort()

        return BenchmarkResult(
            delivered = all.size,
            p50Ms = percentileMs(all, P50),
            p99Ms = percentileMs(all, P99),
            maxMs = if (all.isEmpty()) 0.0 else all.last() / NANOS_PER_MILLI_D,
            maxRetainedBytes = maxRetained,
            maxPublishNs = maxPublishNs,
            refused = refused,
            dropped = stats.sumOf { it.dropped },
            blockingLost = blockingLost,
            late = late,
        )
    }

    private fun report(result: BenchmarkResult) {
        val bundle = Bundle().apply {
            putString("bus.rate_per_second", RATE_PER_SECOND.toString())
            putString("bus.subscribers", SUBSCRIBERS.size.toString())
            putString("bus.delivered", result.delivered.toString())
            putString("bus.p50_ms", "%.2f".format(Locale.ROOT, result.p50Ms))
            putString("bus.p99_ms", "%.2f".format(Locale.ROOT, result.p99Ms))
            putString("bus.max_ms", "%.2f".format(Locale.ROOT, result.maxMs))
            putString("bus.max_retained_bytes", result.maxRetainedBytes.toString())
            putString("bus.max_publish_us", (result.maxPublishNs / NANOS_PER_MICRO).toString())
            putString("bus.refused", result.refused.toString())
            putString("bus.dropped_by_screens", result.dropped.toString())
            putString("bus.late", result.late.toString())
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(0, bundle)
        Log.i(TAG, bundle.keySet().sorted().joinToString(" ") { "$it=${bundle.getString(it)}" })
    }

    private data class BenchmarkResult(
        val delivered: Int,
        val p50Ms: Double,
        val p99Ms: Double,
        val maxMs: Double,
        val maxRetainedBytes: Long,
        val maxPublishNs: Long,
        val refused: Int,
        val dropped: Long,
        val blockingLost: Long,
        val late: Long,
    )

    private companion object {
        const val TAG = "NjBusBenchmark"
        const val RATE_PER_SECOND = 530L
        const val WARMUP_EVENTS = 2 * 530
        const val MEASURED_EVENTS = 30 * 530
        const val TOTAL_EVENTS = WARMUP_EVENTS + MEASURED_EVENTS
        const val SEED = 0x5EEDL
        const val HANDLER_THREADS = 2

        const val NANOS_PER_SECOND = 1_000_000_000L
        const val NANOS_PER_MILLI = 1_000_000L
        const val NANOS_PER_MILLI_D = 1_000_000.0
        const val NANOS_PER_MICRO = 1_000L

        /** Event times lag the publish time by up to half of the default 250 ms window. */
        const val MAX_LAG_NS = 125 * NANOS_PER_MILLI
        const val SAMPLE_INTERVAL_NS = 5 * NANOS_PER_SECOND
        const val DRAIN_NS = 5 * NANOS_PER_SECOND
        const val DRAIN_STEP_NS = 300 * NANOS_PER_MILLI

        const val MAX_P99_MS = 300.0
        const val MAX_RETAINED_BYTES = 8L * 1024 * 1024
        const val MAX_PUBLISH_NS = 5 * NANOS_PER_MILLI
        const val P50 = 0.50
        const val P99 = 0.99

        val SUBSCRIBERS = listOf(
            "recorder" to DeliveryPolicy.BLOCKING_SUSPEND,
            "analyzer-runtime" to DeliveryPolicy.BLOCKING_SUSPEND,
            "home-screen" to DeliveryPolicy.DROP_OLDEST,
            "timeline-screen" to DeliveryPolicy.DROP_OLDEST,
            "console" to DeliveryPolicy.DROP_OLDEST,
            "health-screen" to DeliveryPolicy.DROP_OLDEST,
        )

        /** One synthetic event: two SIM lanes, three sources, the index as sequence number. */
        fun syntheticEvent(index: Int): NormalizedEvent = NormalizedEvent(
            seq = index.toLong(),
            ts_elapsed_ns = 0L,
            sim = index % 2,
            source = when (index % 3) {
                0 -> Source.SOURCE_QMI
                1 -> Source.SOURCE_F3
                else -> Source.SOURCE_OTA
            },
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = "qualcomm",
            cell_observed = CellObserved(),
        )

        /** The used heap after a garbage collection, in bytes. */
        fun retainedHeapBytes(): Long {
            val runtime = Runtime.getRuntime()
            runtime.gc()
            runtime.gc()
            return runtime.totalMemory() - runtime.freeMemory()
        }

        /** The value at fraction [p] of the sorted [values], in milliseconds. */
        fun percentileMs(values: LongArray, p: Double): Double {
            if (values.isEmpty()) return Double.MAX_VALUE
            val rank = (p * values.size).toInt().coerceIn(0, values.size - 1)
            return values[rank] / NANOS_PER_MILLI_D
        }
    }
}

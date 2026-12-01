package dev.nightjar.mast.backend.qualcomm.golden

import dev.nightjar.mast.backend.qualcomm.observe.QualcommObservationProvider
import dev.nightjar.mast.dal.api.model.MaskSet
import dev.nightjar.mast.dal.api.model.ObservationConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Forwarding speed and memory at the 5G SA reference rate (about 530 frames per second), with the
 * recorded events in a loop. The events pass the batch wire form and the Qualcomm provider in real
 * time on the JVM.
 */
class ForwardingRateTest {
    private val templates: List<NormalizedEvent> = GoldenEvents.load().map(GoldenEvents::toEvent)

    /** The event number [index] of a replay: a recorded event with a new seq. */
    private fun eventAt(index: Long): NormalizedEvent {
        val template = templates[(index % templates.size).toInt()]
        return template.copy(seq = index + 1, ts_elapsed_ns = (index + 1) * NANOS_PER_FRAME)
    }

    /**
     * Sends [count] events in batch frames through a provider, waits until all arrive, and returns
     * the elapsed time in nanoseconds.
     */
    private fun replay(count: Long): Long = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val bridge = GoldenBridge(capacity = CHANNEL_CAPACITY)
            val provider = QualcommObservationProvider(bridge, scope)
            val received = AtomicLong()
            val lastSeq = AtomicLong()
            val collector = scope.launch {
                provider.events().take(count.toInt()).collect {
                    received.incrementAndGet()
                    lastSeq.set(it.seq)
                }
            }
            provider.start(ObservationConfig(maskSet = MaskSet.BASELINE))
            val start = System.nanoTime()
            var next = 0L
            val batch = ArrayList<NormalizedEvent>(BATCH)
            while (next < count) {
                batch.clear()
                while (batch.size < BATCH && next < count) {
                    batch += eventAt(next)
                    next += 1
                }
                bridge.sendBatch(batch)
            }
            collector.join()
            val elapsed = System.nanoTime() - start
            assertEquals(count, received.get(), "Every event arrives once")
            assertEquals(count, lastSeq.get(), "The events arrive in order")
            elapsed
        } finally {
            scope.cancel()
        }
    }

    private fun usedHeap(): Long {
        val runtime = Runtime.getRuntime()
        repeat(GC_ROUNDS) {
            System.gc()
            Thread.sleep(GC_PAUSE_MS)
        }
        return runtime.totalMemory() - runtime.freeMemory()
    }

    @Test(timeout = 120_000L)
    fun forwardingKeepsUpWithTheReferenceRate() {
        // Warm-up, so that the measure is not the class loading and the first compile.
        replay(WARM_UP_EVENTS)

        val events = REFERENCE_RATE * 60L
        val elapsedNs = replay(events)

        val perSecond = events * 1_000_000_000L / maxOf(elapsedNs, 1L)
        assertTrue(perSecond >= MIN_EVENTS_PER_SECOND, "Forwarded $perSecond events/s, need $MIN_EVENTS_PER_SECOND")
    }

    @Test(timeout = 600_000L)
    fun heapGrowthStaysSmallOverTenMinutesOfEvents() {
        replay(WARM_UP_EVENTS)
        val before = usedHeap()

        replay(REFERENCE_RATE * 600L)

        val growth = usedHeap() - before
        assertTrue(growth < MAX_HEAP_GROWTH_BYTES, "Heap grew by $growth bytes, limit $MAX_HEAP_GROWTH_BYTES")
    }

    private companion object {
        /** DIAG frames per second on 5G SA at the reference rate. */
        const val REFERENCE_RATE = 530L
        const val NANOS_PER_FRAME = 1_000_000_000L / REFERENCE_RATE
        const val MIN_EVENTS_PER_SECOND = 2_000L
        const val MAX_HEAP_GROWTH_BYTES = 16L * 1024L * 1024L
        const val WARM_UP_EVENTS = 5_000L
        const val BATCH = 64
        // Bounded like the client queue, so a slow consumer slows the sender instead of filling memory.
        const val CHANNEL_CAPACITY = 1_024
        const val GC_ROUNDS = 3
        const val GC_PAUSE_MS = 100L
    }
}

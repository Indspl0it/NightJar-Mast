package dev.nightjar.mast.detection.bus

import com.google.common.truth.Truth.assertWithMessage
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.random.Random

/**
 * Random arrival jitter against the reorder buffer. Each seed builds a stream of events with
 * increasing times, many equal times, several sources and per-source sequence numbers. Each event
 * arrives at its time plus a random delay.
 */
class ReorderBufferPropertyTest {
    private val sources = listOf(Source.SOURCE_F3, Source.SOURCE_META, Source.SOURCE_OTA, Source.SOURCE_QMI)

    private class Arrival(val event: NormalizedEvent, val atNs: Long)

    private fun stream(random: Random, count: Int, maxJitterNs: Long): List<Arrival> {
        val nextSeq = LongArray(sources.size)
        var ts = 10_000 * MS
        val arrivals = ArrayList<Arrival>(count)
        repeat(count) {
            // A gap of 0 makes equal times, so the source and sequence tie-breaks are used.
            ts += random.nextLong(0, 3 * MS)
            val sourceIndex = random.nextInt(sources.size)
            nextSeq[sourceIndex]++
            val event = event(tsNs = ts, seq = nextSeq[sourceIndex], source = sources[sourceIndex])
            arrivals += Arrival(event, ts + random.nextLong(0, maxJitterNs + 1))
        }
        return arrivals.sortedBy { it.atNs }
    }

    /** Feeds [arrivals] at their arrival times, with extra release checks in between. */
    private fun run(random: Random, arrivals: List<Arrival>, buffer: ReorderBuffer): List<BusEnvelope> {
        val out = ArrayList<BusEnvelope>()
        for (arrival in arrivals) {
            if (random.nextInt(4) == 0) out += buffer.releaseDue(arrival.atNs)
            out += buffer.offer(arrival.event, arrival.atNs)
        }
        out += buffer.releaseDue(Long.MAX_VALUE)
        return out
    }

    @Test
    fun jitterInsideTheWindowNeverMisordersAndNeverMarksLate() {
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val arrivals = stream(random, EVENTS, maxJitterNs = WINDOW_NS)
            val counters = ReorderCounters()
            val out = run(random, arrivals, ReorderBuffer(WINDOW_NS, EVENTS + 1, counters))

            val expected = arrivals.map { it.event }.sortedWith(EventOrder)
            assertWithMessage("seed $seed: delivered order")
                .that(out.map { it.event }).containsExactlyElementsIn(expected).inOrder()
            assertWithMessage("seed $seed: late events").that(out.count { it.late }).isEqualTo(0)
            assertWithMessage("seed $seed: late counter").that(counters.late.get()).isEqualTo(0)
        }
    }

    @Test
    fun jitterBeyondTheWindowLosesNothingAndKeepsTheOnTimeEventsSorted() {
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val arrivals = stream(random, EVENTS, maxJitterNs = 3 * WINDOW_NS)
            val counters = ReorderCounters()
            val out = run(random, arrivals, ReorderBuffer(WINDOW_NS, EVENTS + 1, counters))

            assertWithMessage("seed $seed: every event delivered once")
                .that(out.map { it.event }).containsExactlyElementsIn(arrivals.map { it.event })
            val onTime = out.filterNot { it.late }.map { it.event }
            assertWithMessage("seed $seed: on-time order").that(onTime).isInOrder(EventOrder)
            assertWithMessage("seed $seed: late counter")
                .that(counters.late.get()).isEqualTo(out.count { it.late }.toLong())
        }
    }

    @Test
    fun aSmallBufferLosesNothingAndKeepsTheOnTimeEventsSorted() {
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val arrivals = stream(random, EVENTS, maxJitterNs = WINDOW_NS)
            val counters = ReorderCounters()
            val out = run(random, arrivals, ReorderBuffer(WINDOW_NS, maxEvents = 8, counters = counters))

            assertWithMessage("seed $seed: every event delivered once")
                .that(out.map { it.event }).containsExactlyElementsIn(arrivals.map { it.event })
            assertWithMessage("seed $seed: on-time order")
                .that(out.filterNot { it.late }.map { it.event }).isInOrder(EventOrder)
        }
    }

    private companion object {
        const val SEEDS = 40
        const val EVENTS = 2_000
    }
}

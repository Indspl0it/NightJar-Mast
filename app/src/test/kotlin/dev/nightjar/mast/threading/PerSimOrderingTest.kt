package dev.nightjar.mast.threading

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.bus.DeliveryPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test
import kotlin.random.Random

/**
 * Ordering per SIM through the production event bus, on a virtual clock.
 *
 * Two SIMs send interleaved events whose times arrive out of order by up to one reorder window
 * (250 ms). Each SIM's output must be in time order, then sequence order, with nothing lost and
 * nothing late. The events of SIM 0 must never wait for SIM 1: each one is delivered within one
 * window (plus the 1 ns hold step) after its own time, also while the SIM 1 lane is blocked.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PerSimOrderingTest {

    /** One planned publish: the event and the virtual time at which the producer sends it. */
    private data class Arrival(val atMs: Long, val event: NormalizedEvent)

    /**
     * Events of both SIMs, two per time step of [stepMs] so that equal times are ordered by
     * sequence. Each arrives a random 0 to [maxJitterMs] ms after its time, so arrivals are out of
     * order by up to that much. The seed makes the run repeatable.
     */
    private fun plan(perSim: Int, stepMs: Long, maxJitterMs: Long, seed: Int): List<Arrival> {
        val random = Random(seed)
        val arrivals = ArrayList<Arrival>(perSim * 2)
        for (sim in 0..1) {
            for (i in 0 until perSim) {
                val tsMs = START_MS + (i / 2).toLong() * stepMs + sim
                val event = cellEvent(sim = sim, tsMs = tsMs, seq = i.toLong() + 1L)
                arrivals += Arrival(tsMs + random.nextLong(0L, maxJitterMs + 1L), event)
            }
        }
        // Equal arrival times keep a random order too, as two producers would.
        return arrivals.shuffled(random).sortedBy { it.atMs }
    }

    /** Moves the virtual clock to [ms] and runs everything that is due. */
    private fun TestScope.moveTo(ms: Long) {
        val now = testScheduler.currentTime
        if (ms > now) advanceTimeBy(ms - now)
        runCurrent()
    }

    @Test
    fun `each SIM comes out in time then sequence order with nothing lost or late`() {
        // One virtual clock per seed: each run starts at the same time on a new bus.
        for (seed in SEEDS) runTest {
            val arrivals = plan(perSim = PER_SIM, stepMs = STEP_MS, maxJitterMs = WINDOW_MS, seed = seed)
            val delivered = replay(arrivals)

            for (sim in 0..1) {
                val expected = arrivals.map { it.event }.filter { it.sim == sim }.sortedWith(TIME_THEN_SEQ)
                val got = delivered.filter { it.event.sim == sim }
                assertWithMessage("SIM $sim order, seed $seed").that(got.map { it.event }).isEqualTo(expected)
                assertWithMessage("SIM $sim late events, seed $seed").that(got.count { it.late }).isEqualTo(0)
                assertWithMessage("SIM $sim longest wait, seed $seed")
                    .that(got.maxOf { it.waitMs }).isAtMost(WINDOW_MS + HOLD_STEP_MS)
            }
        }
    }

    /** Publishes [arrivals] on a new bus at their times and returns what one subscriber got. */
    private fun TestScope.replay(arrivals: List<Arrival>): List<Delivered> {
        moveTo(START_MS)
        val bus = virtualBus()
        val delivered = ArrayList<Delivered>()
        bus.subscribe(name = "ordering") { envelope ->
            delivered += Delivered(envelope.event, testScheduler.currentTime, envelope.late)
        }
        runCurrent()
        for (arrival in arrivals) {
            moveTo(arrival.atMs)
            check(bus.tryPublish(arrival.event)) { "The bus refused an event." }
        }
        runCurrent()
        moveTo(arrivals.last().atMs + WINDOW_MS + DRAIN_MS)
        assertThat(bus.stats.value.dropped).isEqualTo(0L)
        return delivered
    }

    @Test
    fun `SIM 0 never waits for SIM 1, also when a subscriber blocks the SIM 1 lane`() = runTest {
        moveTo(START_MS)
        val bus = virtualBus()
        val fast = ArrayList<Delivered>()
        bus.subscribe(name = "fast") { envelope ->
            fast += Delivered(envelope.event, testScheduler.currentTime, envelope.late)
        }
        // This subscriber takes only SIM 1 and never finishes its first event, so its small SIM 1
        // queue fills and the SIM 1 lane waits for it.
        val never = CompletableDeferred<Unit>()
        bus.subscribe(
            name = "stuck-sim1",
            filter = EventFilter(sims = setOf(SimSlot(1))),
            policy = DeliveryPolicy.BLOCKING_SUSPEND,
            capacity = STUCK_CAPACITY,
        ) { never.await() }
        runCurrent()

        // Each SIM has its own producer, as each SIM has its own source.
        val arrivals = plan(perSim = PER_SIM, stepMs = STEP_MS, maxJitterMs = WINDOW_MS, seed = SEEDS.first())
        for (sim in 0..1) {
            val own = arrivals.filter { it.event.sim == sim }
            backgroundScope.launch {
                for (arrival in own) {
                    val now = testScheduler.currentTime
                    if (arrival.atMs > now) delay(arrival.atMs - now)
                    bus.publish(listOf(arrival.event))
                }
            }
        }
        moveTo(arrivals.last().atMs + WINDOW_MS + DRAIN_MS)

        val sim0 = fast.filter { it.event.sim == 0 }
        val sim0Expected = arrivals.map { it.event }.filter { it.sim == 0 }.sortedWith(TIME_THEN_SEQ)
        assertThat(sim0.map { it.event }).isEqualTo(sim0Expected)
        assertThat(sim0.count { it.late }).isEqualTo(0)
        assertThat(sim0.maxOf { it.waitMs }).isAtMost(WINDOW_MS + HOLD_STEP_MS)
        // The SIM 1 lane did stop: the fast subscriber got only part of SIM 1.
        val sim1 = fast.count { it.event.sim == 1 }
        assertThat(sim1).isLessThan(PER_SIM)
        // What it got of SIM 1 is still in order.
        val sim1Events = fast.filter { it.event.sim == 1 }.map { it.event }
        assertThat(sim1Events).isEqualTo(sim1Events.sortedWith(TIME_THEN_SEQ))
    }

    private companion object {
        const val START_MS = 10_000L
        const val PER_SIM = 2_000
        const val STEP_MS = 2L

        /** A held event is due 1 ns after its window, so its delivery is in the next millisecond. */
        const val HOLD_STEP_MS = 1L
        const val DRAIN_MS = 100L
        const val STUCK_CAPACITY = 8
        val SEEDS = listOf(1, 7, 42, 1_234)
    }
}

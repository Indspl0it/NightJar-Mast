package dev.nightjar.mast.policy.reconcile.schedule

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.control.ReconcileReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReconcileSchedulerTest {

    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)

    /** Records each pass. A pass waits for [gate] of its SIM when one is set. */
    private class RecordingRunner : ReconcileRunner {
        val passes = mutableListOf<Pair<SimSlot, Set<TriggerCause>>>()
        val events = mutableListOf<String>()
        val gates = mutableMapOf<SimSlot, CompletableDeferred<Unit>>()
        var failNext = false

        override suspend fun run(sim: SimSlot, causes: Set<TriggerCause>) {
            passes += sim to causes
            events += "start:${sim.index}"
            gates[sim]?.await()
            events += "end:${sim.index}"
            if (failNext) {
                failNext = false
                error("pass failed on purpose")
            }
        }
    }

    // The scheduler runs its passes in the background scope. advanceUntilIdle does not run
    // background work, so the tests use runCurrent.
    private fun TestScope.scheduler(runner: ReconcileRunner, sims: List<SimSlot> = listOf(sim0, sim1)) =
        ReconcileScheduler(backgroundScope, { sims }, runner)

    @Test
    fun `a burst of 100 requests while idle gives at most two passes`() = runTest {
        val runner = RecordingRunner()
        val scheduler = scheduler(runner)
        repeat(100) { i ->
            val cause = if (i % 2 == 0) TriggerCause.SIM_CHANGED else TriggerCause.USER
            scheduler.request(ReconcileTrigger(cause, sim0))
        }
        runCurrent()
        assertThat(runner.passes.size).isAtMost(2)
        assertThat(runner.passes.flatMap { it.second }.toSet())
            .containsExactly(TriggerCause.SIM_CHANGED, TriggerCause.USER)
    }

    @Test
    fun `a burst of 100 requests during a pass gives exactly one more pass`() = runTest {
        val runner = RecordingRunner()
        val gate = CompletableDeferred<Unit>()
        runner.gates[sim0] = gate
        val scheduler = scheduler(runner)
        scheduler.request(ReconcileTrigger(TriggerCause.BOOT, sim0))
        runCurrent()
        assertThat(runner.passes).hasSize(1)
        repeat(100) { scheduler.request(ReconcileTrigger(TriggerCause.MODEM_RESTART, sim0)) }
        runner.gates.remove(sim0)
        gate.complete(Unit)
        runCurrent()
        assertThat(runner.passes).containsExactly(
            sim0 to setOf(TriggerCause.BOOT),
            sim0 to setOf(TriggerCause.MODEM_RESTART),
        ).inOrder()
    }

    @Test
    fun `passes of one SIM never overlap and a slow SIM does not hold back another SIM`() = runTest {
        val runner = RecordingRunner()
        val gate = CompletableDeferred<Unit>()
        runner.gates[sim0] = gate
        val scheduler = scheduler(runner)
        scheduler.request(ReconcileTrigger(TriggerCause.BOOT, sim0))
        runCurrent()
        scheduler.request(ReconcileTrigger(TriggerCause.SIM_CHANGED, sim0))
        scheduler.request(ReconcileTrigger(TriggerCause.SIM_CHANGED, sim1))
        runCurrent()
        // Slot 1 ran to the end while slot 0 still waits in its first pass.
        assertThat(runner.events).containsExactly("start:0", "start:1", "end:1").inOrder()
        runner.gates.remove(sim0)
        gate.complete(Unit)
        runCurrent()
        assertThat(runner.events).containsExactly("start:0", "start:1", "end:1", "end:0", "start:0", "end:0").inOrder()
    }

    @Test
    fun `a request without a SIM runs every SIM of the roster once`() = runTest {
        val runner = RecordingRunner()
        val scheduler = scheduler(runner, sims = listOf(sim0, sim1, sim1, SimSlot.DEVICE))
        scheduler.request(ReconcileReason.PERIODIC)
        runCurrent()
        assertThat(runner.passes).containsExactly(
            sim0 to setOf(TriggerCause.TRIGGER),
            sim1 to setOf(TriggerCause.TRIGGER),
            SimSlot.DEVICE to setOf(TriggerCause.TRIGGER),
        )
        assertThat(scheduler.laneSims()).containsExactly(sim0, sim1, SimSlot.DEVICE).inOrder()
    }

    @Test
    fun `a failed pass does not stop the lane`() = runTest {
        val runner = RecordingRunner()
        runner.failNext = true
        val scheduler = scheduler(runner)
        scheduler.request(ReconcileTrigger(TriggerCause.BOOT, sim0))
        runCurrent()
        scheduler.request(ReconcileTrigger(TriggerCause.USER, sim0))
        runCurrent()
        assertThat(runner.passes).containsExactly(
            sim0 to setOf(TriggerCause.BOOT),
            sim0 to setOf(TriggerCause.USER),
        ).inOrder()
    }

    @Test
    fun `the lane limit drops requests for further slots`() = runTest {
        val runner = RecordingRunner()
        val scheduler = scheduler(runner)
        repeat(ReconcileScheduler.MAX_LANES + 4) { scheduler.request(ReconcileTrigger(TriggerCause.USER, SimSlot(it))) }
        runCurrent()
        assertThat(scheduler.laneSims()).hasSize(ReconcileScheduler.MAX_LANES)
        assertThat(runner.passes).hasSize(ReconcileScheduler.MAX_LANES)
    }

    // No wait before a pass.

    @Test
    fun `an automatic request starts its pass at once with no wait`() = runTest {
        val runner = RecordingRunner()
        val scheduler = scheduler(runner)

        scheduler.request(ReconcileTrigger(TriggerCause.RADIO_ON, sim0))
        runCurrent()

        assertThat(runner.passes).containsExactly(sim0 to setOf(TriggerCause.RADIO_ON))
        assertThat(testScheduler.currentTime).isEqualTo(0L)
    }

    @Test
    fun `a user request runs at once after many automatic passes`() = runTest {
        val runner = RecordingRunner()
        val scheduler = scheduler(runner)
        repeat(20) {
            scheduler.request(ReconcileTrigger(TriggerCause.RADIO_ON, sim0))
            runCurrent()
        }
        val before = runner.passes.size

        scheduler.request(ReconcileTrigger(TriggerCause.USER, sim0))
        runCurrent()

        assertThat(runner.passes.size - before).isEqualTo(1)
        assertThat(runner.passes.last().second).containsExactly(TriggerCause.USER)
        assertThat(testScheduler.currentTime).isEqualTo(0L)
    }

    @Test
    fun `every reason of the reconciler API has a cause`() {
        val causes = ReconcileReason.entries.associateWith { TriggerCause.of(it) }
        // The periodic reason has no source any more. It maps to the automatic trigger cause, never to a user run.
        assertThat(causes.getValue(ReconcileReason.PERIODIC)).isEqualTo(TriggerCause.TRIGGER)
        assertThat(causes.getValue(ReconcileReason.PERIODIC)).isNotEqualTo(TriggerCause.USER)
        // Every other reason has a cause of its own.
        val others = causes - ReconcileReason.PERIODIC
        assertThat(others.values.toSet()).hasSize(others.size)
    }
}

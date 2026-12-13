package dev.nightjar.mast.app.wiring.policy5

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.reconcile.diff.RunReport
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SimLaneRunnerTest {
    private val slot0 = SimSlot(0)
    private val slot1 = SimSlot(1)

    private class Recorder {
        val running = HashMap<SimSlot, Int>()
        var maxSameSim = 0
        var maxTotal = 0
        val release = CompletableDeferred<Unit>()
        val calls = mutableListOf<Pair<SimSlot, Set<TriggerCause>>>()

        suspend fun pass(sim: SimSlot, causes: Set<TriggerCause>): RunReport {
            calls += sim to causes
            running[sim] = (running[sim] ?: 0) + 1
            maxSameSim = maxOf(maxSameSim, running.getValue(sim))
            maxTotal = maxOf(maxTotal, running.values.sum())
            release.await()
            running[sim] = running.getValue(sim) - 1
            return RunReport(sim, listOf("seen"), emptyMap(), emptyMap(), emptyList())
        }
    }

    @Test
    fun `requests for a SIM that is not settled log one line until its next pass`() = runTest {
        val lines = mutableListOf<String>()
        val saved = dev.nightjar.mast.core.api.security.NjLog.sink
        dev.nightjar.mast.core.api.security.NjLog.sink =
            dev.nightjar.mast.core.api.security.NjLog.Sink { _, _, message -> lines += message }
        try {
            var settled = false
            val recorder = Recorder().apply { release.complete(Unit) }
            val lanes = SimLaneRunner(recorder::pass) { settled }
            // Before the fix each capability change at start logged its own line.
            repeat(30) { lanes.run(slot0, setOf(TriggerCause.CAPABILITY_CHANGED)) }
            assertThat(lines.count { it.contains("not planned") }).isEqualTo(1)

            settled = true
            lanes.run(slot0, setOf(TriggerCause.CAPABILITY_CHANGED))
            settled = false
            lanes.run(slot0, setOf(TriggerCause.SIM_CHANGED))
            lanes.run(slot0, setOf(TriggerCause.SIM_CHANGED))

            assertThat(recorder.calls).hasSize(1)
            assertThat(lines.count { it.contains("not planned") }).isEqualTo(2)
        } finally {
            dev.nightjar.mast.core.api.security.NjLog.sink = saved
        }
    }

    @Test
    fun `a scheduler pass and a Lockdown run of one SIM never overlap`() = runTest {
        val recorder = Recorder()
        val lanes = SimLaneRunner(recorder::pass) { true }
        val report = CompletableDeferred<RunReport>()
        launch { lanes.run(slot0, setOf(TriggerCause.USER)) }
        launch { report.complete(lanes.run(slot0)) }
        launch { lanes.run(slot1, setOf(TriggerCause.USER)) }
        runCurrent()
        // Slot 0 runs one pass; slot 1 runs beside it.
        assertThat(recorder.maxSameSim).isEqualTo(1)
        assertThat(recorder.maxTotal).isEqualTo(2)
        recorder.release.complete(Unit)
        runCurrent()
        assertThat(recorder.calls).hasSize(3)
        assertThat(recorder.maxSameSim).isEqualTo(1)
        assertThat(report.await().observed).containsExactly("seen")
        assertThat(recorder.calls).contains(slot0 to setOf(TriggerCause.TRIGGER))
    }

    @Test
    fun `a SIM that may not plan gets no pass and its Lockdown run reports nothing`() = runTest {
        val recorder = Recorder().apply { release.complete(Unit) }
        val lanes = SimLaneRunner(recorder::pass) { it.isDevice }
        lanes.run(slot0, setOf(TriggerCause.USER))
        val report = lanes.run(slot0)
        assertThat(recorder.calls).isEmpty()
        assertThat(report).isEqualTo(SimLaneRunner.emptyReport(slot0))
        assertThat(lanes.lockCount()).isEqualTo(0)
        lanes.run(SimSlot.DEVICE, setOf(TriggerCause.USER))
        assertThat(recorder.calls).containsExactly(SimSlot.DEVICE to setOf(TriggerCause.USER))
    }

    @Test
    fun `the gate is asked again inside the lock`() = runTest {
        val recorder = Recorder()
        var allowed = true
        val lanes = SimLaneRunner(recorder::pass) { allowed }
        launch { lanes.run(slot0, setOf(TriggerCause.USER)) }
        runCurrent()
        // A second pass waits for the lock; the card changes while it waits.
        launch { lanes.run(slot0, setOf(TriggerCause.DESIRED_STATE_CHANGED)) }
        runCurrent()
        allowed = false
        recorder.release.complete(Unit)
        runCurrent()
        assertThat(recorder.calls).containsExactly(slot0 to setOf(TriggerCause.USER))
    }

    @Test
    fun `a gate that throws and an empty cause set start nothing`() = runTest {
        val recorder = Recorder().apply { release.complete(Unit) }
        val broken = SimLaneRunner(recorder::pass) { throw IllegalStateException("no state") }
        broken.run(slot0, setOf(TriggerCause.USER))
        assertThat(broken.run(slot0)).isEqualTo(SimLaneRunner.emptyReport(slot0))
        SimLaneRunner(recorder::pass) { true }.run(slot0, emptySet())
        assertThat(recorder.calls).isEmpty()
    }

    @Test
    fun `the bus source no longer starts SIM change passes`() = runTest {
        val bus = object : ReconcileTriggerSource {
            override val name: String = "bus"

            override fun triggers(): Flow<ReconcileTrigger> = flowOf(
                ReconcileTrigger(TriggerCause.SIM_CHANGED, slot0),
                ReconcileTrigger(TriggerCause.SIM_CHANGED),
                ReconcileTrigger(TriggerCause.DESIRED_STATE_CHANGED, slot1),
                ReconcileTrigger(TriggerCause.MODEM_RESTART),
            )
        }
        val safe = SimSafeBusTriggerSource(bus)
        assertThat(safe.name).isEqualTo("bus")
        assertThat(safe.triggers().toList()).containsExactly(
            ReconcileTrigger(TriggerCause.DESIRED_STATE_CHANGED, slot1),
            ReconcileTrigger(TriggerCause.MODEM_RESTART),
        ).inOrder()
    }
}

package dev.nightjar.mast.detection.runtime.checkpoint

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.detection.runtime.exec.AnalyzerState
import dev.nightjar.mast.detection.runtime.exec.Analyzers
import dev.nightjar.mast.detection.runtime.exec.DetectorScheduler
import dev.nightjar.mast.detection.runtime.exec.FIXED_WALL
import dev.nightjar.mast.detection.runtime.exec.FindingSink
import dev.nightjar.mast.detection.runtime.exec.MS
import dev.nightjar.mast.detection.runtime.exec.MonotonicClock
import dev.nightjar.mast.detection.runtime.exec.SECOND
import dev.nightjar.mast.detection.runtime.exec.ScriptedContexts
import dev.nightjar.mast.detection.runtime.exec.StepCpuClock
import dev.nightjar.mast.detection.runtime.exec.everythingAvailable
import dev.nightjar.mast.detection.runtime.exec.identityRequest
import dev.nightjar.mast.detection.runtime.exec.registration
import dev.nightjar.mast.detection.runtime.exec.securityMode
import dev.nightjar.mast.detection.runtime.exec.send
import dev.nightjar.mast.detection.runtime.exec.simContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Checkpoints through the running scheduler: a save from one scheduler, then a new scheduler that
 * restores, and the sequence continues.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SchedulerCheckpointTest {

    private class Sink : FindingSink {
        val findings = mutableListOf<Finding>()

        override suspend fun accept(findings: List<Finding>) {
            this.findings += findings
        }
    }

    private class Running(scope: TestScope, restore: (suspend (Int) -> Map<String, AnalyzerState>)?) {
        val bus = FakeEventBus(capacity = 64)
        val sink = Sink()
        private val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val scheduler = DetectorScheduler(
            bus = bus,
            analyzers = listOf(Analyzers.identity, Analyzers.nullCipher),
            activationInputs = MutableStateFlow(everythingAvailable()),
            contexts = ScriptedContexts(simContext = simContext()),
            sink = sink,
            simDispatcher = { dispatcher },
            clock = MonotonicClock { scope.testScheduler.currentTime * MS },
            wallClock = FIXED_WALL,
            cpuClock = StepCpuClock(),
            restore = restore,
        )
        val job = scheduler.start(scope.backgroundScope)

        init {
            scope.runCurrent()
        }
    }

    private val clocks = TestClocks()
    private val store = InMemoryCheckpointStore()
    private val identityId = Analyzers.identity.id
    private val versions = mapOf(
        identityId to Analyzers.identity.descriptor.version,
        Analyzers.nullCipher.id to Analyzers.nullCipher.descriptor.version,
    )
    private val checkpointer = AnalyzerCheckpointer(store, versions, clocks.elapsed, clocks.wall)

    @Test
    fun `a sequence saved from one scheduler continues in a new scheduler after restore`() = runTest {
        val first = Running(this, restore = null)
        first.bus.send(registration(seq = 1, tsNs = SECOND))
        runCurrent()
        assertThat(first.sink.findings).isEmpty()
        val snapshots = first.scheduler.snapshot()
        assertThat(snapshots.single().states).containsKey(identityId)
        assertThat(snapshots.single().lastSeq).isEqualTo(1L)
        checkpointer.save(snapshots)
        // The app is killed here.
        first.job.cancel()
        runCurrent()

        val second = Running(this) { sim -> checkpointer.restore(sim).states }
        second.bus.send(identityRequest(seq = 2, tsNs = 2 * SECOND))
        runCurrent()
        val finding = second.sink.findings.single()
        assertThat(finding.reason).isEqualTo("imsi_before_security")
        assertThat(finding.evidenceSeqs).containsExactly(1L, 2L).inOrder()
        assertThat(second.scheduler.stats.value.restoreFailures).isEqualTo(0)
        assertThat(second.scheduler.stats.value.statesRejected).isEqualTo(0)
    }

    @Test
    fun `a restore that throws gives the lane a fresh start, counted, and the lane still works`() = runTest {
        val running = Running(this) { error("store closed") }
        running.bus.send(identityRequest(seq = 2, tsNs = 2 * SECOND))
        running.bus.send(securityMode(3, 3 * SECOND))
        runCurrent()
        assertThat(running.scheduler.stats.value.restoreFailures).isEqualTo(1)
        // No machine continues: only the null cipher signature fires.
        assertThat(running.sink.findings.map { it.analyzerId }).containsExactly(Analyzers.nullCipher.id)
    }

    @Test
    fun `a corrupt state is rejected and counted, and that analyzer starts fresh`() = runTest {
        val wrongKind = AnalyzerState.Kotlin(byteArrayOf(1, 2, 3), emptyList())
        val running = Running(this) { mapOf(identityId to wrongKind) }
        running.bus.send(identityRequest(seq = 2, tsNs = 2 * SECOND))
        runCurrent()
        assertThat(running.scheduler.stats.value.statesRejected).isEqualTo(1)
        assertThat(running.sink.findings).isEmpty()
    }

    @Test
    fun `the restore runs once per lane`() = runTest {
        var calls = 0
        val running = Running(this) {
            calls++
            emptyMap()
        }
        running.bus.send(securityMode(1, SECOND))
        running.bus.send(securityMode(2, 2 * SECOND))
        runCurrent()
        assertThat(calls).isEqualTo(1)
    }
}

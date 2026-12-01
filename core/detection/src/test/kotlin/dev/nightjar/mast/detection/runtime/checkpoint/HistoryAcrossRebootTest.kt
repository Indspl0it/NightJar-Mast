package dev.nightjar.mast.detection.runtime.checkpoint

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fixtures.TestIds
import dev.nightjar.mast.detection.analyzers.sim_swap.SimSwapAnalyzer
import dev.nightjar.mast.detection.analyzers.sim_swap.SimSwapState
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import dev.nightjar.mast.detection.runtime.compile.CompiledKotlin
import dev.nightjar.mast.detection.runtime.exec.AnalyzerState
import dev.nightjar.mast.detection.runtime.exec.SECOND
import dev.nightjar.mast.detection.runtime.exec.ScriptedContexts
import dev.nightjar.mast.detection.runtime.exec.SimPipeline
import dev.nightjar.mast.detection.runtime.exec.envelope
import dev.nightjar.mast.detection.runtime.exec.pipeline
import dev.nightjar.mast.detection.runtime.exec.simContext
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SimChanged
import org.junit.Test

/**
 * One real analyzer (the SIM swap analyzer) through the pipeline, the checkpointer and a simulated
 * restart of the phone: the history stays, the machine state goes, and a SIM that was swapped while
 * the phone was off is seen at the next start.
 */
class HistoryAcrossRebootTest {
    private val analyzer = SimSwapAnalyzer()
    private val compiled: CompiledAnalyzer = CompiledKotlin(analyzer.descriptor, "test", analyzer)
    private val id = analyzer.descriptor.id
    private val clocks = TestClocks()
    private val checkpoints = InMemoryCheckpointStore()
    private val histories = InMemoryHistoryStore()
    private var seq = 0L

    private fun checkpointer() = AnalyzerCheckpointer(
        store = checkpoints,
        versions = mapOf(id to analyzer.descriptor.version),
        clock = clocks.elapsed,
        wallClock = clocks.wall,
        history = histories,
        historyAnalyzers = historyAnalyzersOf(listOf(compiled)),
    )

    private fun newPipeline(): SimPipeline = pipeline(listOf(compiled), contexts = ScriptedContexts(simContext = simContext()))

    private fun inserted(seconds: Long, iccid: IdHash): NormalizedEvent = envelope(++seq, seconds * SECOND).copy(
        sim_changed = SimChanged(change = SimChanged.Change.CHANGE_INSERTED, iccid_hash = iccid),
    )

    private fun registration(seconds: Long, state: RegistrationState.State): NormalizedEvent =
        envelope(++seq, seconds * SECOND).copy(registration_state = RegistrationState(state = state, sim_present = true))

    private suspend fun save(pipeline: SimPipeline) {
        checkpointer().save(listOf(LaneSnapshot(0, pipeline.exportStates(), setOf(id), seq)))
    }

    /** The phone restarts: the elapsed clock starts again from a small value, an hour of wall time passed. */
    private fun restartPhone() {
        clocks.elapsedNs = 5L * SECOND
        clocks.wallMs += 3_600_000L
    }

    private fun slotOf(state: AnalyzerState?) = SimSwapState.decode((state as AnalyzerState.Kotlin).bytes).slot(0)

    private suspend fun firstRun(): SimPipeline {
        val before = newPipeline()
        before.onEvents(listOf(inserted(1, A)))
        // A long outage is in progress when the phone stops: this is machine state.
        before.onEvents(listOf(registration(10, RegistrationState.State.STATE_NO_SERVICE)))
        before.onEvents(listOf(registration(400, RegistrationState.State.STATE_NO_SERVICE)))
        assertThat(slotOf(before.exportStates().getValue(id)).outageStartNs).isNotNull()
        save(before)
        return before
    }

    @Test
    fun `a restart of the phone keeps the SIM hashes and drops the outage`() = runTest {
        firstRun()
        restartPhone()
        val restored = checkpointer().restore(0)
        assertThat(restored.dropped[id]).isEqualTo(RestoreDrop.REBOOTED)
        assertThat(restored.fromHistory).containsExactly(id)
        val slot = slotOf(restored.states.getValue(id))
        assertThat(slot.iccidHash).isNotNull()
        assertThat(slot.outageStartNs).isNull()
        assertThat(slot.longOutageEndNs).isNull()
        assertThat(slot.lastNs).isEqualTo(Long.MIN_VALUE)
    }

    @Test
    fun `a SIM swapped while the phone was off is seen at the next start`() = runTest {
        firstRun()
        restartPhone()
        val after = newPipeline()
        val imported = after.importStates(checkpointer().restore(0).states)
        assertThat(imported).containsExactly(id, true)
        val findings = after.onEvents(listOf(inserted(2, B))).findings
        // The outage is machine state and is gone, so this is a plain change, not one after an outage.
        assertThat(findings.map { it.reason }).containsExactly("identity_changed")
    }

    @Test
    fun `the same SIM after a restart gives no finding`() = runTest {
        firstRun()
        restartPhone()
        val after = newPipeline()
        after.importStates(checkpointer().restore(0).states)
        assertThat(after.onEvents(listOf(inserted(2, A))).findings).isEmpty()
    }

    @Test
    fun `without the history a swap while the phone was off is not seen`() = runTest {
        firstRun()
        restartPhone()
        histories.rows.clear()
        val after = newPipeline()
        val restored = checkpointer().restore(0)
        assertThat(restored.states).isEmpty()
        after.importStates(restored.states)
        // Nothing to compare with: the first SIM of the slot gives no finding.
        assertThat(after.onEvents(listOf(inserted(2, B))).findings).isEmpty()
    }

    @Test
    fun `a lane reset drops the machine state and keeps the history`() = runTest {
        val running = firstRun()
        running.resetAll()
        val slot = slotOf(running.exportStates().getValue(id))
        assertThat(slot.iccidHash).isNotNull()
        assertThat(slot.outageStartNs).isNull()
        // The save after the reset writes the same history, not an empty one.
        val result = checkpointer().save(listOf(LaneSnapshot(0, running.exportStates(), setOf(id), seq)))
        assertThat(result.historyWritten).isAtMost(1)
        assertThat(histories.rows.getValue(id to 0).payload.size).isGreaterThan(0)
        // A swap right after the reset is still seen.
        assertThat(running.onEvents(listOf(inserted(500, B))).findings.map { it.reason }).containsExactly("identity_changed")
    }

    private companion object {
        val A: IdHash = TestIds.hash("iccid-a")
        val B: IdHash = TestIds.hash("iccid-b")
    }
}

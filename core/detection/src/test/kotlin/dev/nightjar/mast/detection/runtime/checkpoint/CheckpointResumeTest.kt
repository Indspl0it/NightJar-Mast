package dev.nightjar.mast.detection.runtime.checkpoint

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.detection.runtime.exec.Analyzers
import dev.nightjar.mast.detection.runtime.exec.SECOND
import dev.nightjar.mast.detection.runtime.exec.SimPipeline
import dev.nightjar.mast.detection.runtime.exec.identityRequest
import dev.nightjar.mast.detection.runtime.exec.pipeline
import dev.nightjar.mast.detection.runtime.exec.registration
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * An app restart between two events: the sequence analyzer saved in its middle state continues with
 * the next event in a new pipeline, as if no restart happened.
 */
class CheckpointResumeTest {

    private val clocks = TestClocks()
    private val identityId = Analyzers.identity.id
    private val versions = mapOf(identityId to Analyzers.identity.descriptor.version)

    private fun snapshot(p: SimPipeline, lastSeq: Long) =
        LaneSnapshot(0, p.exportStates(), setOf(identityId), lastSeq)

    @Test
    fun `a sequence analyzer in its middle state continues after a kill between two events`() = runTest {
        val store = InMemoryCheckpointStore()
        val before = pipeline(listOf(Analyzers.identity))
        assertThat(before.onEvents(listOf(registration(seq = 1, tsNs = SECOND))).findings).isEmpty()
        AnalyzerCheckpointer(store, versions, clocks.elapsed, clocks.wall).save(listOf(snapshot(before, 1L)))

        // The app is killed here. A new process builds a new pipeline and restores it.
        clocks.advance(20 * NS_PER_SECOND)
        val after = pipeline(listOf(Analyzers.identity))
        val restored = AnalyzerCheckpointer(store, versions, clocks.elapsed, clocks.wall).restore(0)
        assertThat(after.importStates(restored.states)).containsExactly(identityId, true)

        val finding = after.onEvents(listOf(identityRequest(seq = 2, tsNs = 2 * SECOND))).findings.single()
        assertThat(finding.reason).isEqualTo("imsi_before_security")
        assertThat(finding.rawSeverity).isEqualTo(RawSeverity.HIGH)
        // The evidence spans the restart.
        assertThat(finding.evidenceSeqs).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun `without a checkpoint the same second event makes no finding`() {
        val fresh = pipeline(listOf(Analyzers.identity))
        assertThat(fresh.onEvents(listOf(identityRequest(seq = 2, tsNs = 2 * SECOND))).findings).isEmpty()
    }

    @Test
    fun `a restored run gives the same findings as a run with no restart`() = runTest {
        val store = InMemoryCheckpointStore()
        val straight = pipeline(listOf(Analyzers.identity))
        straight.onEvents(listOf(registration(1, SECOND)))
        val expected = straight.onEvents(listOf(identityRequest(2, 2 * SECOND))).findings

        val first = pipeline(listOf(Analyzers.identity))
        first.onEvents(listOf(registration(1, SECOND)))
        AnalyzerCheckpointer(store, versions, clocks.elapsed, clocks.wall).save(listOf(snapshot(first, 1L)))
        val second = pipeline(listOf(Analyzers.identity))
        second.importStates(AnalyzerCheckpointer(store, versions, clocks.elapsed, clocks.wall).restore(0).states)
        assertThat(second.onEvents(listOf(identityRequest(2, 2 * SECOND))).findings).isEqualTo(expected)
    }
}

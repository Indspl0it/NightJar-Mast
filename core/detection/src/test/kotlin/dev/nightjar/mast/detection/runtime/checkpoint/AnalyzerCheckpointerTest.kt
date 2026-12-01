package dev.nightjar.mast.detection.runtime.checkpoint

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.detection.runtime.compile.SequenceState
import dev.nightjar.mast.detection.runtime.exec.AnalyzerState
import dev.nightjar.mast.detection.runtime.exec.EvidenceRef
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import org.junit.Test

class AnalyzerCheckpointerTest {

    private val clocks = TestClocks()
    private val store = InMemoryCheckpointStore()
    private val versions = mapOf("identity_request_sequence" to 5, "cloned_cell" to 2)

    private fun checkpointer(config: CheckpointConfig = CheckpointConfig()) =
        AnalyzerCheckpointer(store, versions, clocks.elapsed, clocks.wall, config)

    private val sequence =
        AnalyzerState.Sequence(SequenceState(1, 10L, 1), listOf(EvidenceRef(1, Confidence.CONFIDENCE_HIGH)))
    private val kotlinState = AnalyzerState.Kotlin(byteArrayOf(4, 2), emptyList())

    private fun lane(sim: Int, states: Map<String, AnalyzerState>, active: Set<String> = states.keys) =
        LaneSnapshot(sim, states, active, lastSeq = 77L)

    @Test
    fun `a saved state comes back for the same analyzer version and lane`() = runTest {
        val c = checkpointer()
        val both = mapOf("identity_request_sequence" to sequence, "cloned_cell" to kotlinState)
        val saved = c.save(listOf(lane(0, both)))
        assertThat(saved).isEqualTo(SaveResult(written = 2, deleted = 0, tooLarge = 0, storeFailed = false))
        clocks.advance(5 * NS_PER_SECOND)
        val restored = c.restore(0)
        assertThat(restored.states).containsExactly("cloned_cell", kotlinState, "identity_request_sequence", sequence)
        assertThat(restored.dropped).isEmpty()
        assertThat(c.restore(1).states).isEmpty()
    }

    @Test
    fun `a record holds the version, the lane, the last sequence number and the wall time`() = runTest {
        checkpointer().save(listOf(lane(1, mapOf("cloned_cell" to kotlinState))))
        val record = store.rows.getValue("cloned_cell" to 1)
        assertThat(record.analyzerVersion).isEqualTo(2)
        assertThat(record.lastSeq).isEqualTo(77L)
        assertThat(record.checkpointMs).isEqualTo(TestClocks.START_WALL_MS)
        assertThat(CheckpointCodec.decode(record.state)?.savedElapsedNs).isEqualTo(TestClocks.START_ELAPSED_NS)
    }

    @Test
    fun `records go out in lane and analyzer ID order, so saves are deterministic`() = runTest {
        val c = checkpointer()
        val snapshots = listOf(
            lane(1, mapOf("identity_request_sequence" to sequence, "cloned_cell" to kotlinState)),
            lane(0, mapOf("identity_request_sequence" to sequence)),
        )
        c.save(snapshots)
        c.save(snapshots)
        val first = store.writes[0]
        assertThat(first.map { it.simIndex to it.analyzerId }).containsExactly(
            0 to "identity_request_sequence",
            1 to "cloned_cell",
            1 to "identity_request_sequence",
        ).inOrder()
        assertThat(store.writes[1]).isEqualTo(first)
    }

    @Test
    fun `an active analyzer without a state loses its old record`() = runTest {
        val c = checkpointer()
        c.save(listOf(lane(0, mapOf("identity_request_sequence" to sequence))))
        // The sequence started again: it is active but exports no state.
        val result = c.save(listOf(lane(0, emptyMap(), active = setOf("identity_request_sequence"))))
        assertThat(result.deleted).isEqualTo(1)
        assertThat(store.rows).isEmpty()
        assertThat(c.restore(0).states).isEmpty()
    }

    @Test
    fun `a state of an analyzer with no known version is not saved`() = runTest {
        checkpointer().save(listOf(lane(0, mapOf("removed_analyzer" to kotlinState))))
        assertThat(store.rows).isEmpty()
    }

    @Test
    fun `a state too large to save is left out and its old record removed`() = runTest {
        val c = checkpointer()
        c.save(listOf(lane(0, mapOf("cloned_cell" to kotlinState))))
        val big = AnalyzerState.Kotlin(ByteArray(CheckpointCodec.MAX_KOTLIN_STATE_BYTES + 1), emptyList())
        val result = c.save(listOf(lane(0, mapOf("cloned_cell" to big))))
        assertThat(result.tooLarge).isEqualTo(1)
        assertThat(store.rows).isEmpty()
    }

    @Test
    fun `a state of another descriptor version or an unknown analyzer is dropped`() = runTest {
        val both = mapOf("identity_request_sequence" to sequence, "cloned_cell" to kotlinState)
        checkpointer().save(listOf(lane(0, both)))
        val newer = AnalyzerCheckpointer(store, mapOf("identity_request_sequence" to 6), clocks.elapsed, clocks.wall)
        val restored = newer.restore(0)
        assertThat(restored.states).isEmpty()
        assertThat(restored.dropped).containsExactly(
            "cloned_cell",
            RestoreDrop.UNKNOWN_ANALYZER,
            "identity_request_sequence",
            RestoreDrop.OTHER_VERSION,
        )
        assertThat(newer.stats().restoreDrops).isEqualTo(2)
    }

    @Test
    fun `unreadable bytes are dropped`() = runTest {
        store.write(listOf(CheckpointRecord("cloned_cell", 0, 2, byteArrayOf(1, 2, 3), null, TestClocks.START_WALL_MS)))
        assertThat(checkpointer().restore(0).dropped).containsExactly("cloned_cell", RestoreDrop.UNREADABLE)
    }

    @Test
    fun `a phone restart drops every state`() = runTest {
        val c = checkpointer()
        c.save(listOf(lane(0, mapOf("cloned_cell" to kotlinState))))
        // The elapsed clock started again from zero.
        clocks.elapsedNs = NS_PER_SECOND
        clocks.wallMs += 60_000
        assertThat(c.restore(0).dropped).containsExactly("cloned_cell", RestoreDrop.REBOOTED)
    }

    @Test
    fun `a restart found only by the clocks disagreeing drops the state`() = runTest {
        val c = checkpointer()
        c.save(listOf(lane(0, mapOf("cloned_cell" to kotlinState))))
        // The phone restarted and has run longer than before the save: the elapsed clock is ahead
        // again, but only 2 minutes passed on it while 3 hours passed on the wall clock.
        clocks.elapsedNs += 120 * NS_PER_SECOND
        clocks.wallMs += 3 * 3_600_000L
        assertThat(c.restore(0).dropped).containsExactly("cloned_cell", RestoreDrop.REBOOTED)
    }

    @Test
    fun `a wall clock behind the save drops the state`() = runTest {
        val c = checkpointer()
        c.save(listOf(lane(0, mapOf("cloned_cell" to kotlinState))))
        clocks.elapsedNs += NS_PER_SECOND
        clocks.wallMs -= 10_000
        assertThat(c.restore(0).dropped).containsExactly("cloned_cell", RestoreDrop.REBOOTED)
    }

    @Test
    fun `a save older than the restore age is dropped, a younger one is kept`() = runTest {
        val c = checkpointer(CheckpointConfig(maxRestoreAgeNs = 60 * NS_PER_SECOND))
        c.save(listOf(lane(0, mapOf("cloned_cell" to kotlinState))))
        clocks.advance(60 * NS_PER_SECOND)
        assertThat(c.restore(0).states).containsKey("cloned_cell")
        clocks.advance(1)
        assertThat(c.restore(0).dropped).containsExactly("cloned_cell", RestoreDrop.TOO_OLD)
    }

    @Test
    fun `store failures are counted and never thrown`() = runTest {
        val c = checkpointer()
        store.failWrite = true
        val result = c.save(listOf(lane(0, mapOf("cloned_cell" to kotlinState))))
        assertThat(result.storeFailed).isTrue()
        assertThat(result.written).isEqualTo(0)
        store.failWrite = false
        store.failDelete = true
        assertThat(c.save(listOf(lane(0, emptyMap(), active = setOf("cloned_cell")))).storeFailed).isTrue()
        store.failRead = true
        val restored = c.restore(0)
        assertThat(restored.storeFailed).isTrue()
        assertThat(restored.states).isEmpty()
        assertThat(c.stats().saveFailures).isEqualTo(2)
        assertThat(c.stats().restoreFailures).isEqualTo(1)
    }

    @Test
    fun `the config refuses a restore age that is not positive`() {
        assertThat(runCatching { CheckpointConfig(maxRestoreAgeNs = -1) }.isFailure).isTrue()
        assertThat(CheckpointConfig().maxRestoreAgeNs).isEqualTo(600 * NS_PER_SECOND)
    }
}

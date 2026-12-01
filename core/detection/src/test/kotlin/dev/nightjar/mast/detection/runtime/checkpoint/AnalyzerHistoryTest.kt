package dev.nightjar.mast.detection.runtime.checkpoint

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.detection.runtime.exec.AnalyzerState
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * The history that the checkpointer saves next to the checkpoint. The fake analyzer keeps its
 * history before the `|` of its state and its machine state after it.
 */
class AnalyzerHistoryTest {
    /** A state is `<history>|<machine>`. History with a `!` does not parse. */
    private class FakeHistory(var versionNow: Int = 1, var exportExtra: Int = 0) : HistoryAnalyzer {
        override val historyVersion: Int get() = versionNow

        override fun exportHistory(state: ByteArray): ByteArray? {
            val bar = state.indexOf(BAR)
            if (bar <= 0) return null
            return state.copyOfRange(0, bar) + ByteArray(exportExtra) { 'x'.code.toByte() }
        }

        override fun importHistory(history: ByteArray): ByteArray? {
            if (history.isEmpty() || history.contains(BANG)) return null
            return history + BAR
        }
    }

    private val clocks = TestClocks()
    private val checkpoints = InMemoryCheckpointStore()
    private val histories = InMemoryHistoryStore()
    private val drops = mutableListOf<HistoryDropReport>()
    private val fake = FakeHistory()

    private fun checkpointer(analyzer: HistoryAnalyzer = fake, withHistory: Boolean = true) = AnalyzerCheckpointer(
        store = checkpoints,
        versions = mapOf(ID to 1),
        clock = clocks.elapsed,
        wallClock = clocks.wall,
        history = if (withHistory) histories else null,
        historyAnalyzers = mapOf(ID to analyzer),
        onHistoryDrop = { drops += it },
    )

    private fun lane(state: String?, sim: Int = 0): LaneSnapshot = LaneSnapshot(
        simIndex = sim,
        states = if (state == null) emptyMap() else mapOf(ID to AnalyzerState.Kotlin(state.toByteArray(), emptyList())),
        activeIds = setOf(ID),
        lastSeq = 1L,
    )

    private fun record(id: String = ID, version: Int = 1, payload: ByteArray = "ab".toByteArray()) =
        HistoryRecord(id, 0, version, payload, 1L)

    private fun reboot() {
        // The elapsed clock starts again from a small value and the wall clock moves on.
        clocks.elapsedNs = 5_000_000_000L
        clocks.wallMs += 3_600_000L
    }

    @Test
    fun `a save writes the history of a state, and writes it again only when it changed`() = runTest {
        val cp = checkpointer()
        assertThat(cp.save(listOf(lane("ab|xyz"))).historyWritten).isEqualTo(1)
        assertThat(histories.rows.getValue(ID to 0).payload).isEqualTo("ab".toByteArray())
        assertThat(histories.rows.getValue(ID to 0).historyVersion).isEqualTo(1)
        // The same state, then a change of the machine part only: nothing to write.
        assertThat(cp.save(listOf(lane("ab|xyz"))).historyWritten).isEqualTo(0)
        assertThat(cp.save(listOf(lane("ab|other"))).historyWritten).isEqualTo(0)
        assertThat(histories.writes).hasSize(1)
        // A change of the history part writes one more row batch.
        assertThat(cp.save(listOf(lane("abc|other"))).historyWritten).isEqualTo(1)
        assertThat(histories.rows.getValue(ID to 0).payload).isEqualTo("abc".toByteArray())
        assertThat(cp.stats().historyWritten).isEqualTo(2)
    }

    @Test
    fun `histories of two lanes go in one batch and stay apart`() = runTest {
        val cp = checkpointer()
        val result = cp.save(listOf(lane("ab|1", sim = 0), lane("cd|2", sim = 1)))
        assertThat(result.historyWritten).isEqualTo(2)
        assertThat(histories.writes).hasSize(1)
        assertThat(histories.rows.getValue(ID to 0).payload).isEqualTo("ab".toByteArray())
        assertThat(histories.rows.getValue(ID to 1).payload).isEqualTo("cd".toByteArray())
    }

    @Test
    fun `after a restart of the phone the checkpoint is dropped and the history comes back alone`() = runTest {
        checkpointer().save(listOf(lane("ab|machine")))
        reboot()
        val restored = checkpointer().restore(0)
        assertThat(restored.dropped[ID]).isEqualTo(RestoreDrop.REBOOTED)
        assertThat(restored.fromHistory).containsExactly(ID)
        val state = restored.states.getValue(ID) as AnalyzerState.Kotlin
        // The history is back and the machine state is empty.
        assertThat(String(state.bytes)).isEqualTo("ab|")
        assertThat(state.evidence).isEmpty()
    }

    @Test
    fun `a checkpoint that may continue wins over the history`() = runTest {
        checkpointer().save(listOf(lane("ab|machine")))
        clocks.advance(60_000_000_000L)
        val restored = checkpointer().restore(0)
        assertThat(restored.dropped).isEmpty()
        assertThat(restored.fromHistory).isEmpty()
        assertThat(String((restored.states.getValue(ID) as AnalyzerState.Kotlin).bytes)).isEqualTo("ab|machine")
    }

    @Test
    fun `a checkpoint that is too old is dropped and the history comes back`() = runTest {
        checkpointer().save(listOf(lane("ab|machine")))
        clocks.advance(3_600_000_000_000L)
        val restored = checkpointer().restore(0)
        assertThat(restored.dropped[ID]).isEqualTo(RestoreDrop.TOO_OLD)
        assertThat(String((restored.states.getValue(ID) as AnalyzerState.Kotlin).bytes)).isEqualTo("ab|")
    }

    @Test
    fun `a save never removes a history, also when the lane has no state now`() = runTest {
        val cp = checkpointer()
        cp.save(listOf(lane("ab|x")))
        val second = cp.save(listOf(lane(null)))
        // The checkpoint is removed because the analyzer has no state, the history stays.
        assertThat(second.deleted).isEqualTo(1)
        assertThat(histories.rows).containsKey(ID to 0)
        reboot()
        assertThat(checkpointer().restore(0).fromHistory).containsExactly(ID)
    }

    @Test
    fun `a state with no history writes nothing and keeps the old history`() = runTest {
        val cp = checkpointer()
        cp.save(listOf(lane("ab|x")))
        val result = cp.save(listOf(lane("|machine only")))
        assertThat(result.historyWritten).isEqualTo(0)
        assertThat(histories.rows.getValue(ID to 0).payload).isEqualTo("ab".toByteArray())
    }

    @Test
    fun `a damaged history is not used, is removed and is reported`() = runTest {
        histories.rows[ID to 0] = record(payload = "a!b".toByteArray())
        val restored = checkpointer().restore(0)
        assertThat(restored.states).isEmpty()
        assertThat(restored.historyDropped).containsExactly(ID, HistoryDrop.UNREADABLE)
        assertThat(histories.rows).isEmpty()
        assertThat(drops.single().reason).isEqualTo(HistoryDrop.UNREADABLE)
        assertThat(drops.single().analyzerId).isEqualTo(ID)
    }

    @Test
    fun `an oversized history is not used, is removed and is reported`() = runTest {
        histories.rows[ID to 0] = record(payload = ByteArray(MAX_HISTORY_BYTES + 1) { 'a'.code.toByte() })
        val restored = checkpointer().restore(0)
        assertThat(restored.states).isEmpty()
        assertThat(restored.historyDropped).containsExactly(ID, HistoryDrop.TOO_LARGE)
        assertThat(histories.rows).isEmpty()
        assertThat(drops.single().reason).isEqualTo(HistoryDrop.TOO_LARGE)
    }

    @Test
    fun `a history of another version is not used and stays for the next save to replace`() = runTest {
        histories.rows[ID to 0] = record(version = 2)
        val restored = checkpointer().restore(0)
        assertThat(restored.states).isEmpty()
        assertThat(restored.historyDropped).containsExactly(ID, HistoryDrop.OTHER_VERSION)
        assertThat(histories.rows).hasSize(1)
        // The next save writes the new history over it.
        assertThat(checkpointer().save(listOf(lane("ab|x"))).historyWritten).isEqualTo(1)
        assertThat(histories.rows.getValue(ID to 0).historyVersion).isEqualTo(1)
    }

    @Test
    fun `a history of an analyzer that is not loaded is not used`() = runTest {
        histories.rows["gone" to 0] = record(id = "gone")
        val restored = checkpointer().restore(0)
        assertThat(restored.states).isEmpty()
        assertThat(restored.historyDropped).containsExactly("gone", HistoryDrop.UNKNOWN_ANALYZER)
        assertThat(histories.rows).hasSize(1)
    }

    @Test
    fun `an analyzer that throws from its history code gives no history and no crash`() = runTest {
        val broken = object : HistoryAnalyzer {
            override val historyVersion: Int = 1
            override fun exportHistory(state: ByteArray): ByteArray? = throw IllegalStateException("export")
            override fun importHistory(history: ByteArray): ByteArray? = throw IllegalStateException("import")
        }
        val cp = checkpointer(broken)
        assertThat(cp.save(listOf(lane("ab|x"))).historyWritten).isEqualTo(0)
        histories.rows[ID to 0] = record()
        val restored = cp.restore(0)
        assertThat(restored.historyDropped).containsExactly(ID, HistoryDrop.UNREADABLE)
    }

    @Test
    fun `a history store that cannot be read gives no history and the checkpoints still restore`() = runTest {
        checkpointer().save(listOf(lane("ab|machine")))
        histories.failRead = true
        clocks.advance(1_000_000_000L)
        val restored = checkpointer().restore(0)
        assertThat(restored.historyStoreFailed).isTrue()
        assertThat(restored.storeFailed).isFalse()
        assertThat(String((restored.states.getValue(ID) as AnalyzerState.Kotlin).bytes)).isEqualTo("ab|machine")
        assertThat(drops.single().reason).isEqualTo(HistoryDrop.STORE_FAILED)
    }

    @Test
    fun `a checkpoint store that cannot be read still gives the history`() = runTest {
        checkpointer().save(listOf(lane("ab|machine")))
        checkpoints.failRead = true
        val restored = checkpointer().restore(0)
        assertThat(restored.storeFailed).isTrue()
        assertThat(String((restored.states.getValue(ID) as AnalyzerState.Kotlin).bytes)).isEqualTo("ab|")
    }

    @Test
    fun `a failed history write is counted and the same history is written at the next save`() = runTest {
        val cp = checkpointer()
        histories.failWrite = true
        val failed = cp.save(listOf(lane("ab|x")))
        assertThat(failed.historyWritten).isEqualTo(0)
        assertThat(cp.stats().historyFailures).isEqualTo(1)
        histories.failWrite = false
        assertThat(cp.save(listOf(lane("ab|x"))).historyWritten).isEqualTo(1)
        assertThat(histories.rows).containsKey(ID to 0)
    }

    @Test
    fun `a history larger than the limit is not written and is reported`() = runTest {
        val cp = checkpointer(FakeHistory(exportExtra = MAX_HISTORY_BYTES))
        val result = cp.save(listOf(lane("ab|x")))
        assertThat(result.historyTooLarge).isEqualTo(1)
        assertThat(result.historyWritten).isEqualTo(0)
        assertThat(histories.rows).isEmpty()
        assertThat(drops.single().reason).isEqualTo(HistoryDrop.TOO_LARGE)
    }

    @Test
    fun `an unchanged history that was read at restore is not written again`() = runTest {
        checkpointer().save(listOf(lane("ab|machine")))
        reboot()
        val cp = checkpointer()
        cp.restore(0)
        assertThat(cp.save(listOf(lane("ab|new machine"))).historyWritten).isEqualTo(0)
    }

    @Test
    fun `with no history store the checkpoint works as before`() = runTest {
        val cp = checkpointer(withHistory = false)
        val result = cp.save(listOf(lane("ab|x")))
        assertThat(result.historyWritten).isEqualTo(0)
        assertThat(result.written).isEqualTo(1)
        assertThat(cp.restore(0).fromHistory).isEmpty()
    }

    private companion object {
        const val ID = "fake_history"
        const val BAR: Byte = '|'.code.toByte()
        const val BANG: Byte = '!'.code.toByte()
    }
}

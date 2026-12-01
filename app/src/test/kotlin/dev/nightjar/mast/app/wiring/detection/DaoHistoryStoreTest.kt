package dev.nightjar.mast.app.wiring.detection

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.detection.runtime.checkpoint.HistoryRecord
import dev.nightjar.mast.store.api.ALL_SIMS
import dev.nightjar.mast.store.api.AnalyzerHistoryDao
import dev.nightjar.mast.store.api.AnalyzerHistoryRow
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.fake.FakeAnalyzerHistoryDao
import kotlinx.coroutines.test.runTest
import org.junit.Test

class DaoHistoryStoreTest {
    private val dao = FakeAnalyzerHistoryDao()
    private val lines = mutableListOf<String>()
    private val store = DaoHistoryStore(dao) { message, _ -> lines += message }

    private fun record(id: String, sim: Int, payload: ByteArray = byteArrayOf(1, 2)) =
        HistoryRecord(id, sim, 3, payload, 77L)

    @Test
    fun `a history written for a lane reads back for that lane only`() = runTest {
        store.write(listOf(record("sim_swap", 0), record("sim_swap", 1, byteArrayOf(9))))
        val read = store.read(0).single()
        assertThat(read.analyzerId).isEqualTo("sim_swap")
        assertThat(read.simIndex).isEqualTo(0)
        assertThat(read.historyVersion).isEqualTo(3)
        assertThat(read.payload).isEqualTo(byteArrayOf(1, 2))
        assertThat(read.updatedMs).isEqualTo(77L)
        assertThat(store.read(1).single().payload).isEqualTo(byteArrayOf(9))
        assertThat(store.read(2)).isEmpty()
    }

    @Test
    fun `the device lane is the all-SIMs slot of the table`() = runTest {
        store.write(listOf(record("crash_correlator", -1)))
        assertThat(dao.forSlot(ALL_SIMS).single().analyzerId).isEqualTo("crash_correlator")
        assertThat(store.read(-1).single().simIndex).isEqualTo(-1)
    }

    @Test
    fun `a write replaces the history of the same analyzer and lane`() = runTest {
        store.write(listOf(record("sim_swap", 0)))
        store.write(listOf(record("sim_swap", 0, byteArrayOf(7))))
        assertThat(store.read(0).single().payload).isEqualTo(byteArrayOf(7))
    }

    @Test
    fun `delete removes one history and does nothing for a missing one`() = runTest {
        store.write(listOf(record("sim_swap", 0)))
        store.delete("sim_swap", 1)
        assertThat(store.read(0)).hasSize(1)
        store.delete("sim_swap", 0)
        assertThat(store.read(0)).isEmpty()
    }

    /** A table that holds two oversized rows: the read removes them and the good rows are returned. */
    private class OversizedRowsDao : AnalyzerHistoryDao {
        var deleteCalls = 0
        override suspend fun upsertAll(rows: List<AnalyzerHistoryRow>) = Unit
        override suspend fun forSlot(simSlot: Long): List<AnalyzerHistoryRow> =
            listOf(AnalyzerHistoryRow(simSlot, "good", 1, Blob.of(byteArrayOf(1)), 1L))
        override suspend fun deleteOversized(simSlot: Long): Int = 2.also { deleteCalls++ }
        override suspend fun delete(analyzerId: String, simSlot: Long): Boolean = false
    }

    @Test
    fun `rows over the size limit are removed at the read and reported, the good rows are returned`() = runTest {
        val oversized = OversizedRowsDao()
        val guarded = DaoHistoryStore(oversized) { message, _ -> lines += message }
        assertThat(guarded.read(0).map { it.analyzerId }).containsExactly("good")
        assertThat(oversized.deleteCalls).isEqualTo(1)
        assertThat(lines.single()).contains("2 analyzer history rows")
    }
}

package dev.nightjar.mast.app.wiring.detection

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.detection.analyzers.location_mismatch.LocationMismatchAnalyzer
import dev.nightjar.mast.detection.runtime.checkpoint.CheckpointRecord
import dev.nightjar.mast.store.api.AnalyzerStateRow
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.fake.FakeAnalyzerStateDao
import kotlinx.coroutines.test.runTest
import org.junit.Test

class DaoCheckpointStoreLocationMismatchTest {
    private val dao = FakeAnalyzerStateDao()
    private val store = DaoCheckpointStore(dao, listOf(LocationMismatchAnalyzer.ID, "other_analyzer"))

    private fun row(id: String, state: ByteArray, lastSeq: Long, checkpointMs: Long) = AnalyzerStateRow(
        analyzerId = id,
        simId = 0L,
        analyzerVersion = 2,
        state = Blob.of(state),
        lastSeq = lastSeq,
        checkpointMs = checkpointMs,
    )

    @Test
    fun `the first checkpoint is built from the rows of the two former checks`() = runTest {
        dao.upsert(row(LocationMismatchAnalyzer.FORMER_TOWER_ID, byteArrayOf(1, 2, 3), lastSeq = 90L, checkpointMs = 1_000L))
        dao.upsert(row(LocationMismatchAnalyzer.FORMER_POSITION_ID, byteArrayOf(4, 5), lastSeq = 80L, checkpointMs = 2_000L))

        val read = store.read(0).single()

        assertThat(read.analyzerId).isEqualTo(LocationMismatchAnalyzer.ID)
        assertThat(read.analyzerVersion).isEqualTo(LocationMismatchAnalyzer.VERSION)
        // The earlier sequence number, so that neither check misses an event.
        assertThat(read.lastSeq).isEqualTo(80L)
        assertThat(read.checkpointMs).isEqualTo(2_000L)
        assertThat(read.state).isEqualTo(LocationMismatchAnalyzer.stateFromFormer(byteArrayOf(1, 2, 3), byteArrayOf(4, 5)))
    }

    @Test
    fun `one former row is enough`() = runTest {
        dao.upsert(row(LocationMismatchAnalyzer.FORMER_TOWER_ID, byteArrayOf(1, 2, 3), lastSeq = 90L, checkpointMs = 1_000L))

        val read = store.read(0).single()

        assertThat(read.lastSeq).isEqualTo(90L)
        assertThat(read.state).isEqualTo(LocationMismatchAnalyzer.stateFromFormer(byteArrayOf(1, 2, 3), null))
    }

    @Test
    fun `no former row and no own row gives no checkpoint`() = runTest {
        assertThat(store.read(0)).isEmpty()
    }

    @Test
    fun `an own row wins over the former rows`() = runTest {
        dao.upsert(row(LocationMismatchAnalyzer.FORMER_TOWER_ID, byteArrayOf(1), lastSeq = 1L, checkpointMs = 1L))
        dao.upsert(row(LocationMismatchAnalyzer.ID, byteArrayOf(9, 9), lastSeq = 50L, checkpointMs = 5L))

        val read = store.read(0).single()

        assertThat(read.state).isEqualTo(byteArrayOf(9, 9))
        assertThat(read.lastSeq).isEqualTo(50L)
    }

    @Test
    fun `the first save of the new analyzer removes the rows of the former checks`() = runTest {
        dao.upsert(row(LocationMismatchAnalyzer.FORMER_TOWER_ID, byteArrayOf(1), lastSeq = 1L, checkpointMs = 1L))
        dao.upsert(row(LocationMismatchAnalyzer.FORMER_POSITION_ID, byteArrayOf(2), lastSeq = 1L, checkpointMs = 1L))

        store.write(
            listOf(
                CheckpointRecord(
                    analyzerId = LocationMismatchAnalyzer.ID,
                    simIndex = 0,
                    analyzerVersion = LocationMismatchAnalyzer.VERSION,
                    state = byteArrayOf(7),
                    lastSeq = 10L,
                    checkpointMs = 10L,
                ),
            ),
        )

        assertThat(dao.get(LocationMismatchAnalyzer.FORMER_TOWER_ID, 0L)).isNull()
        assertThat(dao.get(LocationMismatchAnalyzer.FORMER_POSITION_ID, 0L)).isNull()
        assertThat(dao.get(LocationMismatchAnalyzer.ID, 0L)).isNotNull()
    }

    @Test
    fun `a save of another analyzer leaves the former rows alone`() = runTest {
        dao.upsert(row(LocationMismatchAnalyzer.FORMER_TOWER_ID, byteArrayOf(1), lastSeq = 1L, checkpointMs = 1L))

        store.write(
            listOf(
                CheckpointRecord(
                    analyzerId = "other_analyzer",
                    simIndex = 0,
                    analyzerVersion = 1,
                    state = byteArrayOf(7),
                    lastSeq = 10L,
                    checkpointMs = 10L,
                ),
            ),
        )

        assertThat(dao.get(LocationMismatchAnalyzer.FORMER_TOWER_ID, 0L)).isNotNull()
    }
}

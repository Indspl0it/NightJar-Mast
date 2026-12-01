package dev.nightjar.mast.store.control

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.ALL_SIMS
import dev.nightjar.mast.store.api.AnalyzerHistoryRow
import dev.nightjar.mast.store.api.Blob
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomAnalyzerHistoryDaoTest {
    private lateinit var db: ControlTestDatabase
    private lateinit var dao: RoomAnalyzerHistoryDao

    @Before
    fun setUp() {
        db = ControlTestDatabase.create()
        dao = db.analyzerHistoryDao()
    }

    @After
    fun tearDown() = db.close()

    private fun row(slot: Long, id: String = "sim_swap", version: Int = 1, bytes: ByteArray = byteArrayOf(1)) =
        AnalyzerHistoryRow(simSlot = slot, analyzerId = id, codecVersion = version, payload = Blob.of(bytes), updatedAtMs = 1_000)

    @Test
    fun upsertReplacesTheRowOfTheSameSlotAndAnalyzer() = runTest {
        dao.upsertAll(listOf(row(1)))
        val newer = row(1, version = 2, bytes = byteArrayOf(4, 5))
        dao.upsertAll(listOf(newer))
        assertThat(dao.forSlot(1)).containsExactly(newer)
    }

    @Test
    fun theDeviceSlotNeedsNoSimRowAndStaysApartFromSimSlots() = runTest {
        dao.upsertAll(listOf(row(ALL_SIMS), row(0), row(1, id = "crash_correlator")))
        assertThat(dao.forSlot(ALL_SIMS).map { it.simSlot }).containsExactly(ALL_SIMS)
        assertThat(dao.forSlot(0)).hasSize(1)
        assertThat(dao.forSlot(1).map { it.analyzerId }).containsExactly("crash_correlator")
    }

    @Test
    fun forSlotOrdersByAnalyzerId() = runTest {
        dao.upsertAll(listOf(row(1, id = "short_lived_cell"), row(1, id = "crash_correlator"), row(1, id = "sim_swap")))
        assertThat(dao.forSlot(1).map { it.analyzerId })
            .containsExactly("crash_correlator", "short_lived_cell", "sim_swap").inOrder()
    }

    @Test
    fun deleteReportsWhetherARowWasRemoved() = runTest {
        dao.upsertAll(listOf(row(1)))
        assertThat(dao.delete("sim_swap", 1)).isTrue()
        assertThat(dao.delete("sim_swap", 1)).isFalse()
        assertThat(dao.forSlot(1)).isEmpty()
    }

    @Test
    fun aPayloadAtTheLimitIsKeptAndALargerOneIsRefusedWithNoRowWritten() = runTest {
        val limit = ByteArray(AnalyzerHistoryRow.MAX_PAYLOAD_BYTES) { 7 }
        dao.upsertAll(listOf(row(1, bytes = limit)))
        assertThat(dao.forSlot(1).single().payload.size).isEqualTo(AnalyzerHistoryRow.MAX_PAYLOAD_BYTES)
        val tooBig = ByteArray(AnalyzerHistoryRow.MAX_PAYLOAD_BYTES + 1)
        assertThrows(IllegalArgumentException::class.java) {
            kotlinx.coroutines.runBlocking { dao.upsertAll(listOf(row(2), row(2, id = "other", bytes = tooBig))) }
        }
        // The whole batch is refused: not even the small row was written.
        assertThat(dao.forSlot(2)).isEmpty()
    }

    @Test
    fun anOversizedRowInTheFileIsNotReadAndIsDeletedOnRequest() = runTest {
        dao.upsertAll(listOf(row(1, id = "good")))
        // A row that did not come through the DAO, for example from a damaged or newer file.
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO analyzer_history (sim_slot, analyzer_id, codec_version, payload, updated_at_ms) " +
                "VALUES (1, 'huge', 1, zeroblob(${AnalyzerHistoryRow.MAX_PAYLOAD_BYTES + 1}), 1)",
        )
        assertThat(dao.forSlot(1).map { it.analyzerId }).containsExactly("good")
        assertThat(dao.deleteOversized(1)).isEqualTo(1)
        assertThat(dao.deleteOversized(1)).isEqualTo(0)
        assertThat(dao.forSlot(1).map { it.analyzerId }).containsExactly("good")
    }
}

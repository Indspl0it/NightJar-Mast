package dev.nightjar.mast.store.control

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.ALL_SIMS
import dev.nightjar.mast.store.api.AnalyzerStateRow
import dev.nightjar.mast.store.api.Blob
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomAnalyzerStateDaoTest {
    private lateinit var db: ControlTestDatabase
    private lateinit var dao: RoomAnalyzerStateDao

    @Before
    fun setUp() {
        db = ControlTestDatabase.create()
        dao = db.analyzerStateDao()
    }

    @After
    fun tearDown() = db.close()

    private fun state(simId: Long, version: Int = 1, bytes: ByteArray = byteArrayOf(1), lastSeq: Long? = 5) =
        AnalyzerStateRow(
            analyzerId = "network_downgrade",
            simId = simId,
            analyzerVersion = version,
            state = Blob.of(bytes),
            lastSeq = lastSeq,
            checkpointMs = 1_000,
        )

    @Test
    fun upsertReplacesTheCheckpointOfTheSameAnalyzerAndSim() = runTest {
        dao.upsert(state(1))
        val newer = state(1, version = 2, bytes = byteArrayOf(4, 5), lastSeq = null)
        dao.upsert(newer)

        assertThat(dao.get("network_downgrade", 1)).isEqualTo(newer)
        assertThat(dao.forAnalyzer("network_downgrade")).hasSize(1)
    }

    @Test
    fun simIndependentRowNeedsNoSimRow() = runTest {
        dao.upsert(state(ALL_SIMS))
        assertThat(dao.get("network_downgrade", ALL_SIMS)?.simId).isEqualTo(ALL_SIMS)
    }

    @Test
    fun forAnalyzerOrdersBySimId() = runTest {
        dao.upsert(state(2))
        dao.upsert(state(ALL_SIMS))
        dao.upsert(state(1))
        dao.upsert(state(1).copy(analyzerId = "other"))

        assertThat(dao.forAnalyzer("network_downgrade").map { it.simId }).containsExactly(ALL_SIMS, 1L, 2L).inOrder()
    }

    @Test
    fun deleteReportsWhetherARowWasRemoved() = runTest {
        dao.upsert(state(1))
        assertThat(dao.delete("network_downgrade", 1)).isTrue()
        assertThat(dao.delete("network_downgrade", 1)).isFalse()
        assertThat(dao.get("network_downgrade", 1)).isNull()
    }
}

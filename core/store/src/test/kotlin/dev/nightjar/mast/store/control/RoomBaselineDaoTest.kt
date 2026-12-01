package dev.nightjar.mast.store.control

import android.database.sqlite.SQLiteConstraintException
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.BaselineRow
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.SimLastUpdate
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomBaselineDaoTest {
    private lateinit var db: ControlTestDatabase
    private lateinit var dao: RoomBaselineDao

    @Before
    fun setUp() {
        db = ControlTestDatabase.create()
        db.insertSim(1)
        db.insertSim(2)
        dao = db.baselineDao()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun upsertKeepsOneRowAndOneIdPerKey() = runTest {
        val id = dao.upsert(baseline())
        val again = dao.upsert(baseline(stats = byteArrayOf(9), learningState = "ready", updatedMs = 2_000))

        assertThat(again).isEqualTo(id)
        val stored = dao.get(1, TEST_PLMN, "si_rereads_per_hour", "", 10)
        assertThat(stored?.id).isEqualTo(id)
        assertThat(stored?.stats).isEqualTo(Blob.of(byteArrayOf(9)))
        assertThat(stored?.learningState).isEqualTo("ready")
        assertThat(dao.forSim(1, TEST_PLMN)).hasSize(1)
    }

    @Test
    fun upsertKeysOnTheUniqueKeyAndIgnoresTheRowId() = runTest {
        val id = dao.upsert(baseline())
        val other = dao.upsert(baseline(metric = "rlf_per_hour"))

        // A stale or wrong id in the row must not move or overwrite another row.
        assertThat(dao.upsert(baseline(updatedMs = 3_000).copy(id = other))).isEqualTo(id)
        assertThat(dao.upsert(baseline(metric = "crashes_per_week").copy(id = id))).isNotEqualTo(id)

        assertThat(dao.get(1, TEST_PLMN, "si_rereads_per_hour", "", 10)?.updatedMs).isEqualTo(3_000)
        assertThat(dao.get(1, TEST_PLMN, "rlf_per_hour", "", 10)?.id).isEqualTo(other)
        assertThat(dao.forSim(1, TEST_PLMN)).hasSize(3)
    }

    @Test
    fun eachKeyColumnMakesANewRow() = runTest {
        val id = dao.upsert(baseline())
        val ids = listOf(
            dao.upsert(baseline(simId = 2)),
            dao.upsert(baseline(metric = "rlf_per_hour")),
            dao.upsert(baseline(areaKey = "cluster-1")),
            dao.upsert(baseline(bin = BaselineRow.GLOBAL_BIN)),
        )
        assertThat(ids).doesNotContain(id)
        assertThat(ids.toSet()).hasSize(4)
    }

    @Test
    fun forSimFiltersBySimAndNetworkAndOrdersByMetricAreaBin() = runTest {
        dao.upsert(baseline(metric = "rlf_per_hour", bin = 1))
        dao.upsert(baseline(metric = "si_rereads_per_hour", bin = 20))
        dao.upsert(baseline(metric = "si_rereads_per_hour", bin = 3))
        dao.upsert(baseline(metric = "si_rereads_per_hour", areaKey = "cluster-1", bin = 0))
        dao.upsert(baseline(simId = 2))
        dao.upsert(baseline().copy(plmn = "001-02"))

        val keys = dao.forSim(1, TEST_PLMN).map { Triple(it.metric, it.areaKey, it.bin) }
        assertThat(keys).containsExactly(
            Triple("rlf_per_hour", "", 1),
            Triple("si_rereads_per_hour", "", 3),
            Triple("si_rereads_per_hour", "", 20),
            Triple("si_rereads_per_hour", "cluster-1", 0),
        ).inOrder()
    }

    @Test
    fun getReturnsNullForAnUnknownKey() = runTest {
        dao.upsert(baseline())
        assertThat(dao.get(1, TEST_PLMN, "si_rereads_per_hour", "", 11)).isNull()
    }

    @Test
    fun simIdForHashFindsTheSimRow() = runTest {
        assertThat(dao.simIdForHash("hash-2")).isEqualTo(2)
        assertThat(dao.simIdForHash("hash-9")).isNull()
    }

    @Test
    fun forSimAllNetworksReadsEveryNetworkOfOneSim() = runTest {
        dao.upsert(baseline(metric = "rlf_per_hour", bin = 1))
        dao.upsert(baseline().copy(plmn = "001-02"))
        dao.upsert(baseline(simId = 2))

        val keys = dao.forSimAllNetworks(1).map { it.plmn to it.metric }
        assertThat(keys).containsExactly(
            TEST_PLMN to "rlf_per_hour",
            "001-02" to "si_rereads_per_hour",
        ).inOrder()
        assertThat(dao.forSimAllNetworks(9)).isEmpty()
    }

    @Test
    fun upsertAllWritesEveryRowAndReplacesByKey() = runTest {
        dao.upsertAll(listOf(baseline(bin = 1), baseline(bin = 2), baseline(bin = 1, updatedMs = 5_000)))

        assertThat(dao.forSim(1, TEST_PLMN)).hasSize(2)
        assertThat(dao.get(1, TEST_PLMN, "si_rereads_per_hour", "", 1)?.updatedMs).isEqualTo(5_000)
    }

    @Test
    fun upsertAllIsOneTransaction() = runTest {
        assertFailsWith<SQLiteConstraintException> {
            dao.upsertAll(listOf(baseline(bin = 1), baseline(simId = 99)))
        }
        assertThat(dao.forSim(1, TEST_PLMN)).isEmpty()
    }

    @Test
    fun deleteForSimRemovesOnlyThatSim() = runTest {
        dao.upsert(baseline(bin = 1))
        dao.upsert(baseline().copy(plmn = "001-02"))
        dao.upsert(baseline(simId = 2))

        assertThat(dao.deleteForSim(1)).isEqualTo(2)
        assertThat(dao.forSimAllNetworks(1)).isEmpty()
        assertThat(dao.forSimAllNetworks(2)).hasSize(1)
        assertThat(dao.deleteForSim(1)).isEqualTo(0)
    }

    @Test
    fun lastUpdatesGivesTheLatestChangePerSimWithItsHash() = runTest {
        assertThat(dao.lastUpdates()).isEmpty()
        dao.upsert(baseline(bin = 1, updatedMs = 1_000))
        dao.upsert(baseline(bin = 2, updatedMs = 4_000))
        dao.upsert(baseline(simId = 2, updatedMs = 2_000))

        assertThat(dao.lastUpdates()).containsExactly(
            SimLastUpdate(1, "hash-1", 4_000),
            SimLastUpdate(2, "hash-2", 2_000),
        )
    }

    @Test
    fun baselineForAnUnknownSimFailsOnTheForeignKey() = runTest {
        assertFailsWith<SQLiteConstraintException> { dao.upsert(baseline(simId = 99)) }
        assertThat(dao.forSim(99, TEST_PLMN)).isEmpty()
    }
}

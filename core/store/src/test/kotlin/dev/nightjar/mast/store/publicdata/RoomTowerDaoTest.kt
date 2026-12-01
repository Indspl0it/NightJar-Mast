package dev.nightjar.mast.store.publicdata

import android.database.sqlite.SQLiteConstraintException
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import kotlin.system.measureNanoTime
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomTowerDaoTest {
    private val db = PublicDataTestDatabase.create()
    private val dao = db.towerDao()

    @After
    fun close() = db.close()

    @Test
    fun towerRowRoundTripsEveryColumn() = runTest {
        val row = tower(1).copy(srcCreatedMs = 11, srcUpdatedMs = 22)
        val id = dao.upsertTower(row)
        assertThat(id).isGreaterThan(0L)
        assertThat(dao.find("lte", 1, 1, 100, 1)).isEqualTo(row.copy(id = id))
        val sparse = tower(2, lat = null, lon = null).copy(rangeM = null, samples = null, trust = null)
        val sparseId = dao.upsertTower(sparse)
        assertThat(dao.find("lte", 1, 1, 100, 2)).isEqualTo(sparse.copy(id = sparseId))
    }

    @Test
    fun findMissesWhenAnyKeyPartDiffers() = runTest {
        dao.upsertTower(tower(1))
        assertThat(dao.find("gsm", 1, 1, 100, 1)).isNull()
        assertThat(dao.find("lte", 2, 1, 100, 1)).isNull()
        assertThat(dao.find("lte", 1, 2, 100, 1)).isNull()
        assertThat(dao.find("lte", 1, 1, 101, 1)).isNull()
        assertThat(dao.find("lte", 1, 1, 100, 2)).isNull()
        assertThat(dao.find("lte", 1, 1, 100, 1, source = "beacondb")).isNull()
    }

    @Test
    fun upsertReplacesTheRowWithTheSameKeyAndKeepsItsId() = runTest {
        val firstId = dao.upsertTower(tower(1))
        val otherId = dao.upsertTower(tower(2))
        val secondId = dao.upsertTower(tower(1).copy(lastSeenMs = 9_000, samples = 8, trust = null))
        assertThat(secondId).isEqualTo(firstId)
        assertThat(otherId).isNotEqualTo(firstId)
        val stored = dao.find("lte", 1, 1, 100, 1)!!
        assertThat(stored.id).isEqualTo(firstId)
        assertThat(stored.lastSeenMs).isEqualTo(9_000L)
        assertThat(stored.samples).isEqualTo(8)
        assertThat(stored.trust).isNull()
        assertThat(dao.inBox(0.0, 0.0, 90.0, 90.0)).hasSize(2)
    }

    @Test
    fun sameCellWithAnotherSourceIsAnotherRow() = runTest {
        val own = dao.upsertTower(tower(1))
        val other = dao.upsertTower(tower(1, source = "beacondb"))
        assertThat(other).isNotEqualTo(own)
        assertThat(dao.find("lte", 1, 1, 100, 1)!!.id).isEqualTo(own)
        assertThat(dao.find("lte", 1, 1, 100, 1, source = "beacondb")!!.id).isEqualTo(other)
    }

    @Test
    fun updateTrustChangesOnlyTheTrustColumn() = runTest {
        val id = dao.upsertTower(tower(1))
        assertThat(dao.updateTrust(id, "{\"seen_before\":false}")).isTrue()
        val stored = dao.find("lte", 1, 1, 100, 1)!!
        assertThat(stored.trust).isEqualTo("{\"seen_before\":false}")
        assertThat(stored.copy(trust = tower(1).trust)).isEqualTo(tower(1).copy(id = id))
        assertThat(dao.updateTrust(id, null)).isTrue()
        assertThat(dao.find("lte", 1, 1, 100, 1)!!.trust).isNull()
        assertThat(dao.updateTrust(999, "{}")).isFalse()
    }

    @Test
    fun inBoxIncludesEdgesSkipsOutsideAndUnpositionedTowersAndOrdersById() = runTest {
        val edge = dao.upsertTower(tower(1, lat = 10.0, lon = 20.0))
        val inside = dao.upsertTower(tower(2, lat = 11.0, lon = 21.0))
        dao.upsertTower(tower(3, lat = 12.5, lon = 21.0))
        dao.upsertTower(tower(4, lat = 11.0, lon = 19.9))
        dao.upsertTower(tower(5, lat = null, lon = null))
        val result = dao.inBox(south = 10.0, west = 20.0, north = 12.0, east = 22.0)
        assertThat(result.map { it.id }).containsExactly(edge, inside).inOrder()
    }

    @Test
    fun observeInBoxEmitsAgainWhenATowerEntersTheBox() = runTest {
        dao.observeInBox(10.0, 20.0, 12.0, 22.0).test {
            assertThat(awaitItem()).isEmpty()
            dao.upsertTower(tower(1, lat = 11.0, lon = 21.0))
            assertThat(awaitItem().map { it.cid }).containsExactly(1L)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun observeUserUntrustedListsOnlyTowersWithTheUntrustedMarkAndFollowsChanges() = runTest {
        val marked = dao.upsertTower(tower(1))
        dao.upsertTower(tower(2).copy(trust = "{\"user\":\"trusted\"}"))
        dao.observeUserUntrusted().test {
            assertThat(awaitItem()).isEmpty()
            dao.updateTrust(marked, "{\"user\":\"untrusted\",\"seen\":true}")
            assertThat(awaitItem().map { it.cid }).containsExactly(1L)
            dao.updateTrust(marked, "{\"seen\":true}")
            assertThat(awaitItem()).isEmpty()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun towerWithUnknownPackFailsAndWithKnownPackWorks() = runTest {
        assertFailsWith<SQLiteConstraintException> { dao.upsertTower(tower(1).copy(packId = 42)) }
        db.insertTowerPack(42)
        val id = dao.upsertTower(tower(1, source = "operator").copy(packId = 42))
        assertThat(dao.find("lte", 1, 1, 100, 1, source = "operator")?.packId).isEqualTo(42L)
        assertThat(id).isGreaterThan(0L)
    }

    @Test
    fun keyLookupOn20000OwnTowersUsesTheKeyIndexAndTakesAtMost5Ms() = runTest {
        dao.insertTowerEntities((1..20_000).map { tower(it.toLong(), area = (it % 50).toLong()).toEntity() })
        val plan = db.openHelper.writableDatabase
            .query(
                "EXPLAIN QUERY PLAN SELECT * FROM towers WHERE radio = 'lte' AND mcc = 1 AND mnc = 1 " +
                    "AND area = 7 AND cid = 15007 AND source = 'own'",
            )
            .use { c ->
                buildList { while (c.moveToNext()) add(c.getString(c.getColumnCount() - 1)) }
            }
        assertThat(plan.joinToString()).contains("idx_towers_key")

        repeat(20) { dao.find("lte", 1, 1, 7, 15_007) } // warm up
        val millis = (1..20).map {
            measureNanoTime { assertThat(dao.find("lte", 1, 1, 7, 15_007)).isNotNull() } / 1_000_000.0
        }.sorted()
        assertThat(millis[millis.size / 2]).isAtMost(5.0)
    }
}

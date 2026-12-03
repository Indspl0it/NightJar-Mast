package dev.nightjar.mast.store.publicdata

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.MapRegionRow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomMapRegionDaoTest {
    private val db = PublicDataTestDatabase.create()
    private val dao = db.mapRegionDao()

    @After
    fun close() = db.close()

    @Test
    fun rowRoundTripsEveryColumn() = runTest {
        val row = mapRegion().copy(doneBytes = 40, etag = "\"v1\"", pinned = true, lastUsedMs = 5)
        dao.upsert(row)
        assertThat(dao.get("in-karnataka", "20261201")).isEqualTo(row)
        assertThat(dao.all()).containsExactly(row)
    }

    @Test
    fun upsertReplacesTheRowOfTheSameRegionAndBuildAndKeepsOtherBuilds() = runTest {
        dao.upsert(mapRegion())
        dao.upsert(mapRegion().copy(bytes = 2_000))
        dao.upsert(mapRegion(build = "20270101"))
        assertThat(dao.all().map { it.build to it.bytes }).containsExactly("20261201" to 2_000L, "20270101" to 1_000L)
            .inOrder()
    }

    @Test
    fun insertIfAbsentKeepsTheProgressOfAnExistingRow() = runTest {
        assertThat(dao.insertIfAbsent(mapRegion().copy(doneBytes = 300))).isTrue()
        assertThat(dao.insertIfAbsent(mapRegion().copy(doneBytes = 0))).isFalse()
        assertThat(dao.get("in-karnataka", "20261201")!!.doneBytes).isEqualTo(300)
        assertThat(dao.insertIfAbsent(mapRegion(build = "20270101"))).isTrue()
    }

    @Test
    fun progressAndStateChangeOnlyTheNamedRowAndReportAMissingRow() = runTest {
        dao.upsert(mapRegion())
        assertThat(dao.updateProgress("in-karnataka", "20261201", 300, "\"e\"")).isTrue()
        assertThat(dao.setState("in-karnataka", "20261201", MapRegionRow.STATE_CORRUPT)).isTrue()
        val row = dao.get("in-karnataka", "20261201")!!
        assertThat(row.doneBytes).isEqualTo(300)
        assertThat(row.etag).isEqualTo("\"e\"")
        assertThat(row.state).isEqualTo(MapRegionRow.STATE_CORRUPT)
        assertThat(dao.updateProgress("in-karnataka", "20300101", 1, null)).isFalse()
        assertThat(dao.setState("nope", "20261201", MapRegionRow.STATE_PENDING)).isFalse()
    }

    @Test
    fun promoteMarksTheNewBuildCompleteAndDeletesOlderBuildsInOneStep() = runTest {
        dao.upsert(mapRegion(state = MapRegionRow.STATE_COMPLETE))
        dao.upsert(mapRegion(build = "20270101").copy(doneBytes = 700, etag = "\"x\""))
        dao.upsert(mapRegion(id = "other"))
        val removed = dao.promote("in-karnataka", "20270101", 99)
        assertThat(removed!!.map { it.build }).containsExactly("20261201")
        val promoted = dao.get("in-karnataka", "20270101")!!
        assertThat(promoted.state).isEqualTo(MapRegionRow.STATE_COMPLETE)
        assertThat(promoted.doneBytes).isEqualTo(promoted.bytes)
        assertThat(promoted.etag).isNull()
        assertThat(promoted.lastUsedMs).isEqualTo(99)
        assertThat(dao.get("in-karnataka", "20261201")).isNull()
        assertThat(dao.get("other", "20261201")).isNotNull()
        assertThat(dao.promote("in-karnataka", "20991231", 1)).isNull()
    }

    @Test
    fun markUsedTouchesOnlyCompleteRowsOfTheRegion() = runTest {
        dao.upsert(mapRegion(state = MapRegionRow.STATE_COMPLETE))
        dao.upsert(mapRegion(build = "20270101"))
        dao.upsert(mapRegion(id = "other", state = MapRegionRow.STATE_COMPLETE))
        dao.markUsed("in-karnataka", 123)
        assertThat(dao.get("in-karnataka", "20261201")!!.lastUsedMs).isEqualTo(123)
        assertThat(dao.get("in-karnataka", "20270101")!!.lastUsedMs).isNull()
        assertThat(dao.get("other", "20261201")!!.lastUsedMs).isNull()
    }

    @Test
    fun deleteBuildAndDeleteRegionReturnWhatWasRemoved() = runTest {
        dao.upsert(mapRegion())
        dao.upsert(mapRegion(build = "20270101"))
        assertThat(dao.deleteBuild("in-karnataka", "20261201")).isTrue()
        assertThat(dao.deleteBuild("in-karnataka", "20261201")).isFalse()
        assertThat(dao.delete("in-karnataka").map { it.build }).containsExactly("20270101")
        assertThat(dao.all()).isEmpty()
    }

    @Test
    fun observeEmitsAgainAfterEachChange() = runTest {
        dao.observeAll().test {
            assertThat(awaitItem()).isEmpty()
            dao.upsert(mapRegion())
            assertThat(awaitItem()).hasSize(1)
            dao.delete("in-karnataka")
            assertThat(awaitItem()).isEmpty()
            cancelAndIgnoreRemainingEvents()
        }
    }
}

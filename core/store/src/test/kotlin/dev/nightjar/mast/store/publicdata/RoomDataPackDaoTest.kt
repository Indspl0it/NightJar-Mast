package dev.nightjar.mast.store.publicdata

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomDataPackDaoTest {
    private val db = PublicDataTestDatabase.create()
    private val dao = db.dataPackDao()

    @After
    fun close() = db.close()

    @Test
    fun packRowRoundTripsEveryColumn() = runTest {
        val row = dataPack().copy(rejectReason = null)
        val id = dao.insertPack(row)
        assertThat(dao.packs("tiles:box:1").single()).isEqualTo(row.copy(id = id))
        val rejected = dataPack(version = 2, state = "rejected").copy(rejectReason = "hash mismatch")
        val rejectedId = dao.insertPack(rejected)
        assertThat(dao.packs("tiles:box:1").first()).isEqualTo(rejected.copy(id = rejectedId))
        assertThat(rejectedId).isNotEqualTo(id)
    }

    @Test
    fun duplicateKeyAndVersionIsRefusedButAnotherVersionOrKeyIsAllowed() = runTest {
        dao.insertPack(dataPack())
        assertFailsWith<IllegalArgumentException> { dao.insertPack(dataPack()) }
        dao.insertPack(dataPack(version = 2))
        dao.insertPack(dataPack(key = "tiles:box:2"))
        assertThat(dao.packs("tiles:box:1")).hasSize(2)
    }

    @Test
    fun packsListHighestVersionFirst() = runTest {
        dao.insertPack(dataPack(version = 2))
        dao.insertPack(dataPack(version = 10))
        dao.insertPack(dataPack(version = 3))
        assertThat(dao.packs("tiles:box:1").map { it.version }).containsExactly(10, 3, 2).inOrder()
        assertThat(dao.packs("none")).isEmpty()
    }

    @Test
    fun activePackIsTheActiveOneWithTheHighestVersion() = runTest {
        assertThat(dao.activePack("tiles:box:1")).isNull()
        dao.insertPack(dataPack(version = 1, state = "previous"))
        dao.insertPack(dataPack(version = 2, state = "active"))
        dao.insertPack(dataPack(version = 3, state = "rejected"))
        assertThat(dao.activePack("tiles:box:1")?.version).isEqualTo(2)
        assertThat(dao.activePack("tiles:box:9")).isNull()
    }

    @Test
    fun setPackStateStoresStateAndRejectReasonAndReportsMissingPacks() = runTest {
        val id = dao.insertPack(dataPack())
        assertThat(dao.setPackState(id, "rejected", "hash mismatch")).isTrue()
        val rejected = dao.packs("tiles:box:1").single()
        assertThat(rejected.state).isEqualTo("rejected")
        assertThat(rejected.rejectReason).isEqualTo("hash mismatch")
        assertThat(dao.setPackState(id, "previous")).isTrue()
        assertThat(dao.packs("tiles:box:1").single().rejectReason).isNull()
        assertThat(dao.setPackState(999, "active")).isFalse()
    }

    @Test
    fun deletePacksRemovesEveryVersionOfTheKeyOnly() = runTest {
        dao.insertPack(dataPack(version = 1))
        dao.insertPack(dataPack(version = 2))
        dao.insertPack(dataPack(key = "tiles:box:2"))
        assertThat(dao.deletePacks("tiles:box:1")).isEqualTo(2)
        assertThat(dao.packs("tiles:box:1")).isEmpty()
        assertThat(dao.packs("tiles:box:2")).hasSize(1)
        assertThat(dao.deletePacks("tiles:box:1")).isEqualTo(0)
    }

    @Test
    fun boxRowRoundTripsEveryColumnAndAppliesDefaults() = runTest {
        val row = box().copy(cityKey = "city-a", lastUsedMs = 8_000, doneCount = 5, bytes = 900)
        val id = dao.insertBox(row)
        assertThat(dao.box(id)).isEqualTo(row.copy(id = id))
        val plain = dao.insertBox(box(west = 11.0))
        assertThat(dao.box(plain)).isEqualTo(box(west = 11.0).copy(id = plain))
        assertThat(dao.box(plain)?.doneCount).isEqualTo(0)
        assertThat(dao.box(plain)?.bytes).isEqualTo(0L)
        assertThat(dao.box(999)).isNull()
    }

    @Test
    fun updateBoxReplacesTheRowAndReportsMissingBoxes() = runTest {
        val id = dao.insertBox(box())
        val done = dao.box(id)!!.copy(state = "complete", doneCount = 100, bytes = 4_096, lastUsedMs = 9_000)
        assertThat(dao.updateBox(done)).isTrue()
        assertThat(dao.box(id)).isEqualTo(done)
        assertThat(dao.updateBox(done.copy(id = 999))).isFalse()
    }

    @Test
    fun deleteBoxRemovesItAndReportsMissingBoxes() = runTest {
        val id = dao.insertBox(box())
        assertThat(dao.deleteBox(id)).isTrue()
        assertThat(dao.box(id)).isNull()
        assertThat(dao.deleteBox(id)).isFalse()
    }

    @Test
    fun observeBoxesEmitsAllBoxesOrderedById() = runTest {
        dao.observeBoxes().test {
            assertThat(awaitItem()).isEmpty()
            val first = dao.insertBox(box(west = 10.0))
            assertThat(awaitItem().map { it.id }).containsExactly(first)
            val second = dao.insertBox(box(west = 12.0))
            assertThat(awaitItem().map { it.id }).containsExactly(first, second).inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }
}

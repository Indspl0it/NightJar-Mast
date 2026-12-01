package dev.nightjar.mast.store.control

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomBackupDaoTest {
    private lateinit var db: ControlTestDatabase
    private lateinit var dao: RoomBackupDao

    @Before
    fun setUp() {
        db = ControlTestDatabase.create()
        dao = db.backupDao()
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun insertGivesNewIdsAndStoresEveryColumn() = runTest {
        val row = backup("modemst1", tsMs = 100).copy(modemBuild = "build-1")
        val id = dao.insert(row)
        val other = dao.insert(backup("modemst2", tsMs = 100))
        assertThat(other).isNotEqualTo(id)
        assertThat(dao.latest("modemst1")).isEqualTo(row.copy(id = id))
    }

    @Test
    fun latestReturnsTheNewestBackupOfThePartition() = runTest {
        dao.insert(backup("modemst1", tsMs = 100))
        val newest = dao.insert(backup("modemst1", tsMs = 300))
        dao.insert(backup("modemst1", tsMs = 200))
        dao.insert(backup("fsg", tsMs = 900))

        assertThat(dao.latest("modemst1")?.id).isEqualTo(newest)
        assertThat(dao.latest("persist")).isNull()
    }

    @Test
    fun latestBreaksATimeTieByTheHigherId() = runTest {
        dao.insert(backup("fsg", tsMs = 100))
        val second = dao.insert(backup("fsg", tsMs = 100))
        assertThat(dao.latest("fsg")?.id).isEqualTo(second)
    }

    @Test
    fun markVerifiedAndExportedSetOnlyTheirColumn() = runTest {
        val id = dao.insert(backup("modemst1", tsMs = 100))

        assertThat(dao.markVerified(id, 150)).isTrue()
        assertThat(dao.latest("modemst1")?.verifiedMs).isEqualTo(150)
        assertThat(dao.latest("modemst1")?.exportedMs).isNull()

        assertThat(dao.markExported(id, 160)).isTrue()
        assertThat(dao.latest("modemst1")?.exportedMs).isEqualTo(160)
        assertThat(dao.latest("modemst1")?.verifiedMs).isEqualTo(150)

        assertThat(dao.markVerified(999, 1)).isFalse()
        assertThat(dao.markExported(999, 1)).isFalse()
    }

    @Test
    fun observeAllEmitsNewestFirst() = runTest {
        dao.observeAll().test {
            assertThat(awaitItem()).isEmpty()
            dao.insert(backup("modemst1", tsMs = 100))
            assertThat(awaitItem().map { it.tsMs }).containsExactly(100L)
            dao.insert(backup("modemst2", tsMs = 200))
            assertThat(awaitItem().map { it.tsMs }).containsExactly(200L, 100L).inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }
}

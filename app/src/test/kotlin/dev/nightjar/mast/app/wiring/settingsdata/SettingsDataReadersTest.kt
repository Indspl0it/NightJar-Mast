package dev.nightjar.mast.app.wiring.settingsdata

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.DownloadTotals
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.DownloadRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertFailsWith

class SettingsDataReadersTest {

    @get:Rule
    val temp = TemporaryFolder()

    /** The `downloads` table in memory: newest first for [observeRecent], time order for [between]. */
    private class MemoryDownloads : DownloadLogDao {
        val rows = MutableStateFlow<List<DownloadRow>>(emptyList())
        private var nextId = 1L

        override suspend fun insert(row: DownloadRow): Long {
            val id = nextId++
            rows.value = rows.value + row.copy(id = id)
            return id
        }

        override suspend fun between(fromMs: Long, toMs: Long): List<DownloadRow> =
            rows.value.filter { it.tsMs in fromMs until toMs }.sortedWith(compareBy({ it.tsMs }, { it.id }))

        override fun observeRecent(limit: Int): Flow<List<DownloadRow>> =
            rows.map { list -> list.sortedWith(compareByDescending<DownloadRow> { it.tsMs }.thenByDescending { it.id }).take(limit) }
    }

    private fun row(ts: Long, job: String = "map", host: String = "tiles.example.org", bytes: Long = 100, blocked: String? = null) =
        DownloadRow(
            tsMs = ts,
            jobId = job,
            purpose = "tiles",
            host = host,
            path = "/region/1.pmtiles",
            bytesIn = bytes,
            status = if (blocked == null) 200 else null,
            regionBox = "0.0,0.0,0.1,0.1",
            blockedReason = blocked,
        )

    @Test
    fun recentFollowsTheTableNewestFirstAndLeavesOutBadRows() = runTest {
        val dao = MemoryDownloads()
        val reader = StoreDownloadLogReader(dao)
        reader.recent(10).test {
            assertThat(awaitItem()).isEmpty()
            dao.insert(row(1_000))
            assertThat(awaitItem().map { it.tsMs }).containsExactly(1_000L)
            dao.insert(row(2_000, host = ""))
            assertThat(awaitItem().map { it.tsMs }).containsExactly(1_000L)
            dao.insert(row(3_000, blocked = "host_not_allowed"))
            val latest = awaitItem()
            assertThat(latest.map { it.tsMs }).containsExactly(3_000L, 1_000L).inOrder()
            assertThat(latest.first().blocked).isTrue()
        }
    }

    @Test
    fun recentRefusesALimitBelowOne() {
        assertFailsWith<IllegalArgumentException> { StoreDownloadLogReader(MemoryDownloads()).recent(0) }
    }

    @Test
    fun jobAndTotalsReadTheRowsAgainAfterEachChange() = runTest {
        val dao = MemoryDownloads()
        dao.insert(row(1_000, job = "a", bytes = 10))
        dao.insert(row(2_000, job = "b", bytes = 20))
        val reader = StoreDownloadLogReader(dao)

        reader.job("a").test {
            assertThat(awaitItem().map { it.tsMs }).containsExactly(1_000L)
            dao.insert(row(3_000, job = "a", bytes = 30))
            assertThat(awaitItem().map { it.tsMs }).containsExactly(1_000L, 3_000L).inOrder()
        }

        reader.totals(TimeSpan(0, 10_000)).test {
            assertThat(awaitItem()).isEqualTo(DownloadTotals(requests = 3, blocked = 0, bytesIn = 60, bytesOut = 0))
            dao.insert(row(4_000, blocked = "host_not_allowed", bytes = 0))
            assertThat(awaitItem()).isEqualTo(DownloadTotals(requests = 4, blocked = 1, bytesIn = 60, bytesOut = 0))
        }
    }

    @Test
    fun totalsStopAtTheLargestValue() {
        val totals = StoreDownloadLogReader.totalsOf(listOf(row(1, bytes = Long.MAX_VALUE), row(2, bytes = 5)))
        assertThat(totals.bytesIn).isEqualTo(Long.MAX_VALUE)
    }

    @Test
    fun storageSizeAddsTheDatabaseAndItsSideFiles() = runTest {
        val db = temp.newFile("nightjar.db").apply { writeBytes(ByteArray(4_096)) }
        File(db.path + "-wal").writeBytes(ByteArray(1_000))
        File(db.path + "-shm").writeBytes(ByteArray(24))
        val size = DatabaseHistoryStorageSize({ db }, EmptyCoroutineContext)

        assertThat(size.bytes()).isEqualTo(5_120L)
    }

    @Test
    fun storageSizeIsUnknownWhenTheDatabaseIsMissing() = runTest {
        val size = DatabaseHistoryStorageSize({ File(temp.root, "missing.db") }, EmptyCoroutineContext)

        assertThat(size.bytes()).isNull()
    }
}

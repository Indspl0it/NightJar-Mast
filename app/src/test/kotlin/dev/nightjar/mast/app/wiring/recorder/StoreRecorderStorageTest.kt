package dev.nightjar.mast.app.wiring.recorder

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.recorder.budget.RecorderCategory
import dev.nightjar.mast.recorder.budget.StorageUsage
import dev.nightjar.mast.store.size.RecorderTables
import dev.nightjar.mast.store.size.StoreSizeReport
import dev.nightjar.mast.store.size.StoreSizes
import dev.nightjar.mast.store.size.TableUsage
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.test.assertFailsWith

class StoreRecorderStorageTest {

    private class FakeSizes : StoreSizes {
        var usage = TableUsage(0L, null)
        var freed = 0L
        var failure: Exception? = null
        val usageCalls = ArrayList<List<String>>()
        val trimCalls = ArrayList<Pair<List<String>, Long>>()

        override suspend fun usage(tables: List<String>): TableUsage {
            failure?.let { throw it }
            usageCalls += tables
            return usage
        }

        override suspend fun report(): StoreSizeReport = StoreSizeReport(emptyMap())

        override suspend fun trimOldestUnpinned(tables: List<String>, bytesToFree: Long): Long {
            failure?.let { throw it }
            trimCalls += tables to bytesToFree
            return freed
        }

        var pinned = 0L

        override suspend fun pinnedBytes(): Long {
            failure?.let { throw it }
            return pinned
        }
    }

    private val sizes = FakeSizes()
    private val storage = StoreRecorderStorage(sizes)

    @Test
    fun `usage passes the tables through and keeps an unknown oldest row unknown`() = runTest {
        sizes.usage = TableUsage(4_096L, 1_000L)

        assertThat(storage.usage(listOf("events"))).isEqualTo(StorageUsage(4_096L, 1_000L))

        sizes.usage = TableUsage(0L, null)
        assertThat(storage.usage(listOf("cell_samples"))).isEqualTo(StorageUsage(0L, null))
        assertThat(sizes.usageCalls).containsExactly(listOf("events"), listOf("cell_samples")).inOrder()
    }

    @Test
    fun `a store failure goes up, so the budget shows the use as not known`() = runTest {
        sizes.failure = IOException("disk")

        assertFailsWith<IOException> { storage.usage(listOf("events")) }
        assertFailsWith<IOException> { storage.deleteOldestUnpinned(listOf("events"), 10L) }
    }

    @Test
    fun `delete asks the store to trim and gives the bytes freed`() = runTest {
        sizes.freed = 700L

        val freed = storage.deleteOldestUnpinned(listOf("cell_samples", "neighbour_reports"), 1_000L)

        assertThat(freed).isEqualTo(700L)
        assertThat(sizes.trimCalls).containsExactly(listOf("cell_samples", "neighbour_reports") to 1_000L)
    }

    @Test
    fun `nothing to free does not call the store`() = runTest {
        assertThat(storage.deleteOldestUnpinned(listOf("events"), 0L)).isEqualTo(0L)
        assertThat(storage.deleteOldestUnpinned(listOf("events"), -1L)).isEqualTo(0L)
        assertThat(sizes.trimCalls).isEmpty()
    }

    @Test
    fun `every table of every recorder category is a table the store measures and trims`() {
        val storeTables = RecorderTables.ALL.map { it.name }

        assertThat(storeTables).containsAtLeastElementsIn(RecorderCategory.entries.flatMap { it.tables })
    }

    @Test
    fun `pinned bytes pass through and a store failure goes up`() = runTest {
        sizes.pinned = 12_345L
        assertThat(storage.pinnedBytes()).isEqualTo(12_345L)

        sizes.failure = IllegalStateException("no table")
        assertFailsWith<IllegalStateException> { storage.pinnedBytes() }
    }
}

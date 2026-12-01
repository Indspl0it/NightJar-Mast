package dev.nightjar.mast.app.wiring.fakebs

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.oem.oplus.fakebs.LiveEntries
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.fake.FakeEventDao
import dev.nightjar.mast.store.radio.TableChanges
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.FakeBsBlocked
import nightjar.contract.v1.NetType
import org.junit.Test

class StoredFakeBsListFeedTest {
    private val now = 1_800_000_000_000L
    private var seq = 0L

    // The last change is replayed to a new collector, so a change that comes before the feed has
    // subscribed is not lost in the test.
    private val tableEvents = MutableSharedFlow<Unit>(replay = 1)

    /** Like the Room tracker: one item at start, then one item after each change. */
    private val changes = TableChanges { tables ->
        assertThat(tables).containsExactly("events")
        flow {
            emit(Unit)
            emitAll(tableEvents)
        }
    }

    private fun row(tsMs: Long) = EventRow(
        bootId = "boot",
        source = 1,
        seq = seq++,
        tsElapsedNs = 0,
        tsMs = tsMs,
        confidence = 1,
        backend = "oplus",
        type = StoredFakeBsEventSource.FAKE_BS_BLOCKED_FIELD,
        schemaVersion = 1,
        payload = Blob.of(FakeBsBlocked.ADAPTER.encode(FakeBsBlocked(net_type = NetType.NET_TYPE_GSM, arfcn = 62))),
    )

    @Test
    fun theFeedReadsAtStartAndAfterEachStoreChange() = runTest {
        val dao = FakeEventDao()
        dao.insertEvents(listOf(row(now - 2_000)))
        val feed = StoredFakeBsListFeed(dao, changes, flowOf(true), Dispatchers.Unconfined) { now }

        feed.states().test {
            val first = awaitItem()
            assertThat(first.entries).hasSize(1)
            assertThat(first.live).isEqualTo(LiveEntries.AVAILABLE)

            dao.insertEvents(listOf(row(now - 1_000)))
            tableEvents.emit(Unit)
            val second = awaitItem()
            assertThat(second.entries.map { it.atMs }).containsExactly(now - 1_000, now - 2_000).inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aChangeOfTheLsposedStateGivesANewListWithTheSameHistory() = runTest {
        val dao = FakeEventDao()
        dao.insertEvents(listOf(row(now - 2_000)))
        val lsposed = MutableStateFlow<Boolean?>(true)
        val feed = StoredFakeBsListFeed(dao, changes, lsposed, Dispatchers.Unconfined) { now }

        feed.states().test {
            assertThat(awaitItem().live).isEqualTo(LiveEntries.AVAILABLE)

            lsposed.value = false
            val absent = awaitItem()
            assertThat(absent.live).isEqualTo(LiveEntries.NEEDS_LSPOSED)
            assertThat(absent.entries).hasSize(1)

            lsposed.value = null
            assertThat(awaitItem().live).isEqualTo(LiveEntries.UNKNOWN)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun anEmptyStoreGivesAnEmptyListAndNoFailure() = runTest {
        val feed = StoredFakeBsListFeed(FakeEventDao(), changes, flowOf(false), Dispatchers.Unconfined) { now }

        feed.states().test {
            val state = awaitItem()
            assertThat(state.entries).isEmpty()
            assertThat(state.truncated).isFalse()
            assertThat(state.live).isEqualTo(LiveEntries.NEEDS_LSPOSED)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun onlyAnActiveModuleCountsAsActive() {
        assertThat(StoredFakeBsListFeed.lsposedOf(HookState.ACTIVE)).isTrue()
        assertThat(StoredFakeBsListFeed.lsposedOf(HookState.ABSENT)).isFalse()
        assertThat(StoredFakeBsListFeed.lsposedOf(HookState.LOADING)).isNull()
        assertThat(StoredFakeBsListFeed.lsposedOf(HookState.DEGRADED)).isNull()
    }
}

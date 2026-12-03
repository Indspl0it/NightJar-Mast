package dev.nightjar.mast.ui.settings.data

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.DownloadLogEntry
import dev.nightjar.mast.core.api.read.DownloadLogReader
import dev.nightjar.mast.core.api.read.DownloadTotals
import dev.nightjar.mast.core.api.read.TimeSpan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class DataSheetsTest {
    private class MemoryPreferences : DataPreferences {
        val state = MutableStateFlow(DataPrefs())
        override val prefs: Flow<DataPrefs> = state
        override suspend fun setRetention(choice: RetentionChoice) {
            state.value = state.value.copy(retention = choice)
        }
    }

    private class CountingWiper(override val available: Boolean = true) : HistoryWiper {
        var calls = 0
        override suspend fun wipe(): WipeResult {
            calls++
            return WipeResult.Done(removed = 12)
        }
    }

    private class Log(private val entries: List<DownloadLogEntry>) : DownloadLogReader {
        override fun recent(limit: Int): Flow<List<DownloadLogEntry>> = flowOf(entries.take(limit))
        override fun job(jobId: String): Flow<List<DownloadLogEntry>> = flowOf(entries.filter { it.jobId == jobId })
        override fun totals(span: TimeSpan): Flow<DownloadTotals> = flowOf(DownloadTotals.EMPTY)
    }

    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    @Test
    fun wipeRemovesTheHistoryAtOnce() = runTest {
        val wiper = CountingWiper()
        val vm = HistorySheetViewModel(MemoryPreferences(), wiper)
        vm.uiState.test {
            vm.wipeNow()
            assertThat(expectMostRecentItem().wipe).isEqualTo(WipeStep.Finished(WipeResult.Done(12)))
            assertThat(wiper.calls).isEqualTo(1)
        }
    }

    @Test
    fun wipeDoesNothingWhenNoStoreIsInTheBuild() = runTest {
        val wiper = CountingWiper(available = false)
        val vm = HistorySheetViewModel(MemoryPreferences(), wiper)
        vm.uiState.test {
            vm.wipeNow()
            val state = expectMostRecentItem()
            assertThat(state.wipeAvailable).isFalse()
            assertThat(state.wipe).isEqualTo(WipeStep.Idle)
        }
        assertThat(wiper.calls).isEqualTo(0)
    }

    @Test
    fun retentionChoiceIsStored() = runTest {
        val preferences = MemoryPreferences()
        val vm = HistorySheetViewModel(preferences, CountingWiper())
        vm.uiState.test {
            vm.setRetention(RetentionChoice.QUARTER)
            assertThat(expectMostRecentItem().retention).isEqualTo(RetentionChoice.QUARTER)
        }
        assertThat(preferences.state.value.retention).isEqualTo(RetentionChoice.QUARTER)
    }

    @Test
    fun storageSizeComesFromTheStoreAndIsReadAgainAfterAWipe() = runTest {
        var bytes = 3_000_000L
        val vm = HistorySheetViewModel(MemoryPreferences(), CountingWiper(), Optional.of(HistoryStorageSize { bytes }))
        vm.uiState.test {
            assertThat(expectMostRecentItem().sizeBytes).isEqualTo(3_000_000L)
            bytes = 40_000L
            vm.wipeNow()
            assertThat(expectMostRecentItem().sizeBytes).isEqualTo(40_000L)
        }
    }

    @Test
    fun storageSizeIsUnknownWithoutASourceOrWhenTheReadFails() = runTest {
        val none = HistorySheetViewModel(MemoryPreferences(), CountingWiper())
        none.uiState.test { assertThat(expectMostRecentItem().sizeBytes).isNull() }

        val failing = HistorySheetViewModel(
            MemoryPreferences(),
            CountingWiper(),
            Optional.of(HistoryStorageSize { error("disk") }),
        )
        failing.uiState.test { assertThat(expectMostRecentItem().sizeBytes).isNull() }

        val negative = HistorySheetViewModel(MemoryPreferences(), CountingWiper(), Optional.of(HistoryStorageSize { -1L }))
        negative.uiState.test { assertThat(expectMostRecentItem().sizeBytes).isNull() }
    }

    @Test
    fun requestLogShowsTheDownloadLogNewestFirst() = runTest {
        val older = DownloadLogEntry(
            id = 1, tsMs = 1_000, jobId = "map", purpose = "map tiles", host = "tiles.example.org",
            path = "/region/1.pmtiles", bytesIn = 2_048, status = 200, regionBox = "0.0,0.0,0.1,0.1",
        )
        val newer = DownloadLogEntry(
            id = 2, tsMs = 5_000, jobId = "map", purpose = "map tiles", host = "blocked.example.net",
            path = "/x", bytesIn = 0, blockedReason = "host",
        )
        val vm = MapDataViewModel(Optional.of(Log(listOf(older, newer))))
        vm.uiState.test {
            val state = expectMostRecentItem()
            assertThat((state.log as RequestLog.Entries).entries).containsExactly(newer, older).inOrder()
            assertThat(state.boxes).containsExactly("0.0,0.0,0.1,0.1")
            assertThat(state.lastState).isEqualTo(DownloadState.BLOCKED)
            assertThat(state.lastAtMs).isEqualTo(5_000)
        }
    }

    @Test
    fun withoutADownloadLogTheSheetSaysNotAvailable() = runTest {
        val vm = MapDataViewModel(Optional.empty())
        vm.uiState.test {
            val state = expectMostRecentItem()
            assertThat(state.log).isEqualTo(RequestLog.NotAvailable)
            assertThat(state.lastState).isEqualTo(DownloadState.NONE)
        }
    }

    private class Regions : MapRegionSource {
        val present = MutableStateFlow(listOf(MapRegion("Eastmoor", 10L, id = "eastmoor"), MapRegion("Alder", 5L, id = "alder")))
        val more = MutableStateFlow(listOf(AvailableRegion("zed", "Zed", 3L), AvailableRegion("bay", "Bay", 4L)))
        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()
        val again = mutableListOf<String>()
        var failWith: Exception? = null
        override val regions: Flow<List<MapRegion>> = present
        override val available: Flow<List<AvailableRegion>> = more
        override suspend fun add(id: String) {
            failWith?.let { throw it }
            added += id
        }
        override suspend fun downloadAgain(id: String) {
            failWith?.let { throw it }
            again += id
        }
        override suspend fun remove(id: String) {
            failWith?.let { throw it }
            removed += id
        }
    }

    @Test
    fun regionsAndTheRegionsToAddAreSortedByNameAndTheAddListOpensAndClosesOnTheToggle() = runTest {
        val source = Regions()
        val vm = MapDataViewModel(Optional.empty(), Optional.of(source))
        vm.uiState.test {
            val first = expectMostRecentItem()
            assertThat(first.regions.map { it.name }).containsExactly("Alder", "Eastmoor").inOrder()
            assertThat(first.available.map { it.name }).containsExactly("Bay", "Zed").inOrder()
            assertThat(first.addOpen).isFalse()
            vm.onToggleAdd()
            assertThat(expectMostRecentItem().addOpen).isTrue()
            vm.onToggleAdd()
            assertThat(expectMostRecentItem().addOpen).isFalse()
        }
    }

    @Test
    fun pickingARegionAddsItAndClosesTheListAndRemovingGoesAtOnce() = runTest {
        val source = Regions()
        val vm = MapDataViewModel(Optional.empty(), Optional.of(source))
        vm.uiState.test {
            expectMostRecentItem()
            vm.onToggleAdd()
            vm.onAdd("zed")
            vm.onRemove("alder")
            assertThat(expectMostRecentItem().addOpen).isFalse()
        }
        assertThat(source.added).containsExactly("zed")
        assertThat(source.removed).containsExactly("alder")
    }

    @Test
    fun downloadAgainGoesToTheSourceAtOnceAndAFailureNeverCrashes() = runTest {
        val source = Regions()
        val vm = MapDataViewModel(Optional.empty(), Optional.of(source))
        vm.uiState.test {
            expectMostRecentItem()
            vm.onDownloadAgain("alder")
        }
        assertThat(source.again).containsExactly("alder")

        source.failWith = IllegalStateException("closed")
        vm.onDownloadAgain("eastmoor")
        MapDataViewModel(Optional.empty()).onDownloadAgain("alder")
        assertThat(source.again).containsExactly("alder")
    }

    @Test
    fun aFailedAddOrRemoveNeverCrashesAndTheRowsStay() = runTest {
        val source = Regions().apply { failWith = IllegalStateException("closed") }
        val vm = MapDataViewModel(Optional.empty(), Optional.of(source))
        vm.uiState.test {
            expectMostRecentItem()
            vm.onAdd("zed")
            vm.onRemove("alder")
            assertThat(vm.uiState.value.regions).hasSize(2)
        }
    }

    @Test
    fun withoutARegionSourceTheActionsDoNothing() = runTest {
        val vm = MapDataViewModel(Optional.empty())
        vm.onAdd("zed")
        vm.onRemove("alder")
        vm.uiState.test { assertThat(expectMostRecentItem().regions).isEmpty() }
    }
}

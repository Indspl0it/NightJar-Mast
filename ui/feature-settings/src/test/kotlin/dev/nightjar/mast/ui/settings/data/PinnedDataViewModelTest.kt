package dev.nightjar.mast.ui.settings.data

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import java.util.Optional
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PinnedDataViewModelTest {
    private class FakeSource(
        items: List<PinnedItem>,
        var releaseResult: Boolean = true,
        var gate: CompletableDeferred<Unit>? = null,
    ) : PinnedDataSource {
        private val state = MutableStateFlow(PinnedData(items, 1_000L, overLimit = false))
        override val data: Flow<PinnedData> = state
        val released = mutableListOf<Long>()

        override suspend fun release(id: Long): Boolean {
            gate?.await()
            released += id
            if (releaseResult) state.value = state.value.copy(items = state.value.items.filter { it.id != id })
            return releaseResult
        }

        override suspend fun releaseAll(): Boolean {
            gate?.await()
            released += state.value.items.map { it.id }
            if (releaseResult) state.value = state.value.copy(items = emptyList())
            return releaseResult
        }
    }

    private val items = listOf(PinnedItem(1, 0L, 10L, incident = true), PinnedItem(2, 20L, 30L, incident = false))

    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    @Test
    fun withoutASourceTheSheetIsNotAvailable() = runTest {
        val vm = PinnedDataViewModel(Optional.empty())
        vm.uiState.test {
            val state = expectMostRecentItem()
            assertThat(state.available).isFalse()
            assertThat(state.loading).isFalse()
            assertThat(state.data).isNull()
        }
    }

    @Test
    fun releaseFreesOneWindow() = runTest {
        val source = FakeSource(items)
        val vm = PinnedDataViewModel(Optional.of(source))
        vm.uiState.test {
            expectMostRecentItem()
            vm.release(1)
            val state = expectMostRecentItem()
            assertThat(source.released).containsExactly(1L)
            assertThat(state.data?.items?.map { it.id }).containsExactly(2L)
            assertThat(state.failed).isFalse()
        }
    }

    @Test
    fun freeAllFreesEveryWindowAtOnce() = runTest {
        val source = FakeSource(items)
        val vm = PinnedDataViewModel(Optional.of(source))
        vm.uiState.test {
            expectMostRecentItem()
            vm.releaseAll()
            val state = expectMostRecentItem()
            assertThat(source.released).containsExactly(1L, 2L)
            assertThat(state.data?.items).isEmpty()
        }
    }

    @Test
    fun aFailedReleaseIsReportedAndKeepsTheWindow() = runTest {
        val source = FakeSource(items, releaseResult = false)
        val vm = PinnedDataViewModel(Optional.of(source))
        vm.uiState.test {
            expectMostRecentItem()
            vm.release(1)
            val state = expectMostRecentItem()
            assertThat(state.failed).isTrue()
            assertThat(state.data?.items).hasSize(2)
        }
    }

    @Test
    fun aSecondReleaseWaitsWhileOneRuns() = runTest {
        val gate = CompletableDeferred<Unit>()
        val source = FakeSource(items, gate = gate)
        val vm = PinnedDataViewModel(Optional.of(source))
        vm.uiState.test {
            expectMostRecentItem()
            vm.release(1)
            assertThat(expectMostRecentItem().busy).isTrue()
            vm.release(2)
            gate.complete(Unit)
            val state = expectMostRecentItem()
            assertThat(source.released).containsExactly(1L)
            assertThat(state.busy).isFalse()
        }
    }
}

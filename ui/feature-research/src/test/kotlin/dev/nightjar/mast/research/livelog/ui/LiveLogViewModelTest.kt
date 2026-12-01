package dev.nightjar.mast.research.livelog.ui

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.research.livelog.data.CaptureSlicer
import dev.nightjar.mast.research.livelog.data.ConsoleSource
import dev.nightjar.mast.research.livelog.data.ConsoleSources
import dev.nightjar.mast.research.livelog.data.RawConsoleLine
import dev.nightjar.mast.research.livelog.data.RawConsoleStream
import dev.nightjar.mast.research.livelog.data.SliceResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class LiveLogViewModelTest {
    private class Stream : RawConsoleStream {
        val flow = MutableSharedFlow<RawConsoleLine>(extraBufferCapacity = 64)
        var subscribers = 0
        override fun lines(): Flow<RawConsoleLine> = kotlinx.coroutines.flow.flow {
            subscribers++
            try {
                flow.collect { emit(it) }
            } finally {
                subscribers--
            }
        }
    }

    private class Slicer : CaptureSlicer {
        override suspend fun saveLast(minutes: Int): SliceResult = SliceResult.Saved("slice-$minutes")
    }

    private val dispatcher = StandardTestDispatcher()

    @Before
    fun main() = Dispatchers.setMain(dispatcher)

    @After
    fun reset() = Dispatchers.resetMain()

    private fun line(text: String) = RawConsoleLine(atMs = 0, sim = 0, source = ConsoleSource.F3, text = text)

    @Test
    fun withoutStreamsTheConsoleIsNotAvailable() = runTest(dispatcher) {
        val vm = LiveLogViewModel(ConsoleSources(Optional.empty(), Optional.empty(), Optional.empty()))
        assertThat(vm.uiState.value.available).isFalse()
        assertThat(vm.uiState.value.canSlice).isFalse()
    }

    @Test
    fun linesArriveAndPauseFreezesTheView() = runTest(dispatcher) {
        val stream = Stream()
        val vm = LiveLogViewModel(ConsoleSources(Optional.of(stream), Optional.empty(), Optional.empty()))
        vm.uiState.test {
            runCurrent()
            stream.flow.emit(line("one"))
            runCurrent()
            assertThat(expectMostRecentItem().snapshot.lines.map { it.text }).containsExactly("one")

            vm.setPaused(true)
            stream.flow.emit(line("two"))
            runCurrent()
            val paused = expectMostRecentItem()
            assertThat(paused.snapshot.lines.map { it.text }).containsExactly("one")

            vm.setPaused(false)
            runCurrent()
            assertThat(expectMostRecentItem().snapshot.lines.map { it.text }).containsExactly("one", "two").inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theSubscriptionEndsWhenNobodyCollects() = runTest(dispatcher) {
        val stream = Stream()
        val vm = LiveLogViewModel(ConsoleSources(Optional.of(stream), Optional.empty(), Optional.empty()))
        vm.uiState.test {
            runCurrent()
            assertThat(stream.subscribers).isEqualTo(1)
            cancelAndIgnoreRemainingEvents()
        }
        advanceTimeBy(LiveLogViewModel.STOP_TIMEOUT_MS + 1)
        runCurrent()
        assertThat(stream.subscribers).isEqualTo(0)
    }

    @Test
    fun saveReportsItsResultOnce() = runTest(dispatcher) {
        val vm = LiveLogViewModel(ConsoleSources(Optional.of(Stream()), Optional.empty(), Optional.of(Slicer())))
        vm.uiState.test {
            vm.saveLastFiveMinutes()
            runCurrent()
            val done = expectMostRecentItem().slice as SliceState.Done
            assertThat(done.result).isEqualTo(SliceResult.Saved("slice-5"))
            vm.sliceShown()
            runCurrent()
            assertThat(expectMostRecentItem().slice).isEqualTo(SliceState.Idle)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun codeTextParsesAsHexOrDecimal() {
        assertThat(LiveLogViewModel.parseCode("0xB0C0")).isEqualTo(0xB0C0)
        assertThat(LiveLogViewModel.parseCode("45248")).isEqualTo(45248)
        assertThat(LiveLogViewModel.parseCode("b0c0")).isEqualTo(0xB0C0)
        assertThat(LiveLogViewModel.parseCode("zz")).isNull()
        assertThat(LiveLogViewModel.parseCode(" ")).isNull()
    }
}

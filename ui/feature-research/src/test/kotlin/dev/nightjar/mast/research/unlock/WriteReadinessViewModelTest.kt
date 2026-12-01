package dev.nightjar.mast.research.unlock

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.research.home.ResearchModeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WriteReadinessViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()

    private class Mode(on: Boolean) : ResearchModeStore {
        val flow = MutableStateFlow(on)
        override val enabled: Flow<Boolean> = flow
        override suspend fun setEnabled(on: Boolean) {
            flow.value = on
        }
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun vm(mode: Mode = Mode(true)) = WriteReadinessViewModel(WriteReadiness(mode), mode)

    /** Keeps the state subscribed, so [WriteReadinessViewModel.uiState] follows every change. */
    private fun TestScope.watch(vm: WriteReadinessViewModel) {
        backgroundScope.launch { vm.uiState.collect {} }
        runCurrent()
    }

    @Test
    fun researchModeAllowsAWriteWithNoOtherStep() = runTest {
        val vm = vm()
        watch(vm)

        assertThat(vm.uiState.value.loading).isFalse()
        assertThat(vm.uiState.value.canWrite).isTrue()
    }

    @Test
    fun researchModeOffBlocksTheWrite() = runTest {
        val vm = vm(mode = Mode(false))
        watch(vm)

        assertThat(vm.uiState.value.canWrite).isFalse()
    }

    @Test
    fun turningResearchModeOffClosesWritesAtOnce() = runTest {
        val mode = Mode(true)
        val vm = vm(mode = mode)
        watch(vm)
        assertThat(vm.uiState.value.canWrite).isTrue()

        mode.setEnabled(false)
        runCurrent()

        assertThat(vm.uiState.value.canWrite).isFalse()
    }

    @Test
    fun theGateReadsEveryConditionAgainForEachWrite() = runTest {
        val mode = Mode(true)
        val readiness = WriteReadiness(mode)
        assertThat(readiness.isOpen()).isTrue()

        mode.setEnabled(false)

        assertThat(readiness.isOpen()).isFalse()
    }
}

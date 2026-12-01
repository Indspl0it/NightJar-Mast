package dev.nightjar.mast.ui.protect.restore

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.read.JournalReader
import dev.nightjar.mast.core.api.service.control.EnforcementControl
import dev.nightjar.mast.core.api.service.control.RestorePreviewItem
import dev.nightjar.mast.core.api.service.control.RestoreProgress
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RestoreViewModelTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private object EmptyJournal : JournalReader {
        override fun recent(limit: Int): Flow<List<JournalRecord>> = flowOf(emptyList())
        override fun transaction(id: TxnId): Flow<JournalRecord?> = flowOf(null)
        override fun forIncident(id: IncidentId): Flow<List<JournalRecord>> = flowOf(emptyList())
        override fun revertible(): Flow<List<JournalRecord>> = flowOf(emptyList())
    }

    /** An enforcement control whose restore emits the values the test sends, until a finished one. */
    private class StepControl : EnforcementControl {
        val steps = MutableSharedFlow<RestoreProgress>(replay = 16)
        var restores = 0
        var failWith: Exception? = null
        var preview: List<RestorePreviewItem>? = listOf(RestorePreviewItem("block-2g", "net_mask", 0, "0f", "ff", stockSaved = true, currentKey = "on", stockKey = "off"))
        var previews = 0

        override suspend fun restorePreview(): List<RestorePreviewItem>? {
            previews++
            return preview
        }

        override fun restoreEverything(): Flow<RestoreProgress> = flow {
            restores++
            failWith?.let { throw it }
            steps.takeWhile { !it.finished }.collect { emit(it) }
            emit(steps.replayCache.last { it.finished })
        }

        override suspend fun applyNow(): ControlResult = ControlResult.Done(readBack = null)
    }

    private fun progress(total: Int = 3, reverted: Int, failed: List<TxnId>, current: TxnId?, finished: Boolean) =
        RestoreProgress(total, reverted, failed, current, finished)

    private fun TestScope.model(control: EnforcementControl?) = RestoreViewModel(EmptyJournal, control).also { vm ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
    }

    @Test
    fun `restore without an enforcement service changes nothing and says why`() = runTest {
        val vm = model(null)
        vm.onRestore()
        assertThat(vm.uiState.value.step).isEqualTo(RestoreStep.NOT_AVAILABLE)
    }

    @Test
    fun `opening the sheet shows the review and restores nothing, and cancel changes nothing`() = runTest {
        val control = StepControl()
        val vm = model(control)
        assertThat(vm.uiState.value.step).isEqualTo(RestoreStep.IDLE)
        vm.onSheetOpened()
        val state = vm.uiState.value
        assertThat(state.step).isEqualTo(RestoreStep.REVIEW)
        assertThat(state.review.single().target).isEqualTo("net_mask")
        assertThat(state.review.single().stockValue).isEqualTo("ff")
        assertThat(state.review.single().currentKey).isEqualTo("on")
        assertThat(state.review.single().stockKey).isEqualTo("off")
        // Cancel only closes the sheet: the model has no call for it and nothing ran.
        assertThat(control.restores).isEqualTo(0)
        // Opening again reads the list again and still restores nothing.
        vm.onSheetOpened()
        assertThat(vm.uiState.value.step).isEqualTo(RestoreStep.REVIEW)
        assertThat(control.restores).isEqualTo(0)
    }

    @Test
    fun `only the restore button starts the restore, once`() = runTest {
        val control = StepControl()
        val vm = model(control)
        vm.onSheetOpened()
        vm.onRestore()
        assertThat(vm.uiState.value.step).isEqualTo(RestoreStep.RESTORING)
        vm.onRestore()
        control.steps.emit(progress(total = 0, reverted = 0, failed = emptyList(), current = null, finished = true))
        assertThat(vm.uiState.value.step).isEqualTo(RestoreStep.DONE)
        vm.onSheetOpened()
        assertThat(vm.uiState.value.step).isEqualTo(RestoreStep.DONE)
        assertThat(control.restores).isEqualTo(1)
    }

    @Test
    fun `an empty list and an unreadable journal show in the review`() = runTest {
        val control = StepControl().apply { preview = emptyList() }
        val vm = model(control)
        vm.onSheetOpened()
        assertThat(vm.uiState.value.step).isEqualTo(RestoreStep.REVIEW)
        assertThat(vm.uiState.value.review).isEmpty()
        assertThat(vm.uiState.value.reviewKnown).isTrue()
        control.preview = null
        vm.onSheetOpened()
        assertThat(vm.uiState.value.reviewKnown).isFalse()
    }

    @Test
    fun `a value with no word keeps no key and its hex stays in the item`() = runTest {
        val control = StepControl().apply { preview = listOf(RestorePreviewItem("lte-bands", "band_mask", 0, "0f", "ff", stockSaved = true)) }
        val vm = model(control)
        vm.onSheetOpened()
        val row = vm.uiState.value.review.single()
        assertThat(row.currentKey).isNull()
        assertThat(row.stockKey).isNull()
        assertThat(row.currentValue).isEqualTo("0f")
    }

    @Test
    fun `a setting without a saved stock value is listed as not restored`() = runTest {
        val control = StepControl().apply { preview = listOf(RestorePreviewItem("block-2g", "net_mask", null, "01", null, stockSaved = false)) }
        val vm = model(control)
        vm.onSheetOpened()
        assertThat(vm.uiState.value.review.single().stockSaved).isFalse()
    }

    @Test
    fun `the review without an enforcement service says not available`() = runTest {
        val vm = model(null)
        vm.onSheetOpened()
        assertThat(vm.uiState.value.step).isEqualTo(RestoreStep.NOT_AVAILABLE)
    }

    @Test
    fun `restore shows the progress and then the result with the failed changes`() = runTest {
        val control = StepControl()
        val vm = model(control)
        vm.uiState.test {
            vm.onRestore()
            var item = awaitItem()
            while (item.step != RestoreStep.RESTORING) item = awaitItem()
            control.steps.emit(progress(reverted = 1, failed = emptyList(), current = TxnId(9), finished = false))
            while (item.restoredCount != 1) item = awaitItem()
            assertThat(item.total).isEqualTo(3)
            vm.onRestore()
            control.steps.emit(progress(reverted = 2, failed = listOf(TxnId(7)), current = null, finished = true))
            while (item.step != RestoreStep.DONE) item = awaitItem()
            assertThat(item.restoredCount).isEqualTo(2)
            assertThat(item.failedCount).isEqualTo(1)
            cancelAndIgnoreRemainingEvents()
        }
        // A second restore request while it ran changed nothing.
        assertThat(control.restores).isEqualTo(1)
    }

    @Test
    fun `a restore that throws ends as failed and can run again`() = runTest {
        val control = StepControl().apply { failWith = IllegalStateException("journal") }
        val vm = model(control)
        vm.onRestore()
        assertThat(vm.uiState.value.step).isEqualTo(RestoreStep.FAILED)
        control.failWith = null
        control.steps.emit(progress(total = 0, reverted = 0, failed = emptyList(), current = null, finished = true))
        vm.onRestore()
        assertThat(vm.uiState.value.step).isEqualTo(RestoreStep.DONE)
        assertThat(control.restores).isEqualTo(2)
    }
}

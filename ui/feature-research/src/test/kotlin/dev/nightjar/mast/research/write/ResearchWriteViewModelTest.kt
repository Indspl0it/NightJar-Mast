package dev.nightjar.mast.research.write

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before

@OptIn(ExperimentalCoroutinesApi::class)
class ResearchWriteViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val audit = RecordingAudit()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun vm(submitter: ResearchWriteSubmitter?) = ResearchWriteViewModel(
        ResearchWriteFlow(gate(), submitter, audit, wallMs = { 1L }),
        available = submitter != null,
    )

    /** Keeps the state subscribed, so [ResearchWriteViewModel.uiState] follows every change. */
    private fun TestScope.watch(model: ResearchWriteViewModel): ResearchWriteViewModel {
        backgroundScope.launch { model.uiState.collect {} }
        runCurrent()
        return model
    }

    private val record = ResearchWriteRecord(TXN, WriteKind.NV_ITEM, "/nv/item_files/a", 0L, ResearchWriteOutcome.Applied(TXN, "01"))

    @Test
    fun theResultShowsTheReadBackAndTheRecentList() = runTest(dispatcher) {
        val submitter = ScriptedSubmitter({ ResearchWriteOutcome.Applied(TXN, "01") })
        val model = watch(vm(submitter))
        submitter.records = listOf(record)

        model.submit(nvWrite())

        val state = model.uiState.value
        assertTrue(state.available)
        assertFalse(state.submitting)
        assertEquals("/nv/item_files/modem/lte/test_knob", state.lastTarget)
        assertEquals(ResearchWriteOutcome.Applied(TXN, "01"), state.lastOutcome)
        assertFalse(state.auditMissing)
        assertEquals(listOf(record), state.recent)
    }

    @Test
    fun aSecondWriteWaitsUntilTheFirstEnds() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val submitter = object : ResearchWriteSubmitter {
            var calls = 0
            override suspend fun submit(request: ResearchWriteRequest): ResearchWriteOutcome {
                calls++
                gate.await()
                return ResearchWriteOutcome.Applied(TXN, null)
            }

            override suspend fun recent(limit: Int) = emptyList<ResearchWriteRecord>()
        }
        val model = watch(vm(submitter))

        model.submit(nvWrite())
        model.submit(nvWrite(next = 2))
        assertTrue(model.uiState.value.submitting)
        model.dismissResult()
        assertEquals("/nv/item_files/modem/lte/test_knob", model.uiState.value.lastTarget, "no dismiss while a write runs")
        gate.complete(Unit)

        assertEquals(1, submitter.calls)
        assertFalse(model.uiState.value.submitting)
    }

    @Test
    fun aRefusalIsShownAndCanOnlyBeClosed() = runTest(dispatcher) {
        val model = watch(vm(ScriptedSubmitter({ ResearchWriteOutcome.Refused(RefusalReason.HARD_BAN, "not in the list") })))

        model.submit(nvWrite())
        assertEquals(RefusalReason.HARD_BAN, (model.uiState.value.lastOutcome as ResearchWriteOutcome.Refused).reason)
        model.dismissResult()

        assertNull(model.uiState.value.lastOutcome)
        assertNull(model.uiState.value.lastTarget)
    }

    @Test
    fun withoutAWritePathTheStepIsNotAvailable() = runTest(dispatcher) {
        val model = watch(vm(null))

        assertFalse(model.uiState.value.available)
        model.submit(nvWrite())
        assertEquals(ResearchWriteOutcome.NotAvailable, model.uiState.value.lastOutcome)
    }

    @Test
    fun aMissingAuditRowIsShown() = runTest(dispatcher) {
        audit.fail = true
        val model = watch(vm(ScriptedSubmitter({ ResearchWriteOutcome.Applied(TXN, null) })))

        model.submit(nvWrite())

        assertTrue(model.uiState.value.auditMissing)
    }
}

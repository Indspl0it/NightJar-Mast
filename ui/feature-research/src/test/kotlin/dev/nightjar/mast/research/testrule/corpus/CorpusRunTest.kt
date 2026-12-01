package dev.nightjar.mast.research.testrule.corpus

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import java.io.ByteArrayInputStream
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CorpusRunTest {
    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    @Test
    fun scoringGivesTheKnownCounts() {
        val labels = (assertIs<LabelsResult.Ok>(parseLabels(FIXTURE_LABELS))).labels
        val scores = scoreCorpus(listOf(DOWNGRADE_V2, SILENT_V1), listOf(LabelledTrace(1, labels)), fixtureFindings(1))
        assertEquals(CorpusScore("network_downgrade", 2, tp = 1, fp = 2, fn = 1), scores[0])
        assertEquals(1.0 / 3, scores[0].precision)
        assertEquals(0.5, scores[0].recall)
        assertEquals(CorpusScore("silent_sms", 1, tp = 1, fp = 0, fn = 0), scores[1])
    }

    @Test
    fun noDataIsNeverAPerfectScore() {
        val score = scoreCorpus(listOf(SILENT_V1), listOf(LabelledTrace(1, emptyList())), emptyList()).single()
        assertNull(score.precision)
        assertNull(score.recall)
    }

    @Test
    fun theSlackIsFiveSecondsOnEachSide() {
        val label = CorpusLabel(10_000, 20_000, true, listOf("silent_sms"))
        fun hit(at: Long) = scoreCorpus(
            listOf(SILENT_V1),
            listOf(LabelledTrace(1, listOf(label))),
            listOf(CorpusFinding(1, "silent_sms", 1, "silent_sms", at)),
        ).single().tp
        assertEquals(1, hit(5_000))
        assertEquals(1, hit(25_000))
        assertEquals(0, hit(4_999))
        assertEquals(0, hit(25_001))
    }

    @Test
    fun importThenRunWritesAndShowsTheResultsTable() = runTest {
        val store = FakeCorpusStore()
        val vm = vm(store, FakeRunner(listOf(DOWNGRADE_V2, SILENT_V1), ::fixtureFindings))
        collect(vm)
        vm.startImport { ByteArrayInputStream(fixtureZip()) }
        val imported = vm.uiState.first { it.import !is ImportState.Working }.import
        assertEquals(ImportState.Done("capture.qmdl", 3, 1), imported)
        vm.startImport { ByteArrayInputStream(fixtureZip()) }
        val again = vm.uiState.first { it.import is ImportState.Duplicate }.import
        assertEquals(ImportState.Duplicate("capture.qmdl"), again)

        assertTrue(vm.uiState.first { it.traces.size == 1 }.canRun)
        vm.runCorpus()
        val done = vm.uiState.first { it.run is RunState.Finished }
        val run = done.lastRun!!
        assertEquals(listOf(1L), run.traceIds)
        assertEquals(listOf(1, 1), run.scores.map { it.tp })
        assertEquals(listOf(2, 0), run.scores.map { it.fp })

        vm.exportReport()
        val json = vm.uiState.first { it.export != null }.export!!
        assertTrue("\"precision\": 0.3333" in json)
        assertTrue("\"recall\": 0.5000" in json)
        assertTrue("\"attack_labels\": 3" in json)
        assertTrue(assertIs<JsonResult.Ok>(MiniJson.parse(json)).value is Map<*, *>)
        vm.exportHandled()
        assertNull(vm.uiState.first { it.export == null }.export)
    }

    @Test
    fun onlyTheSelectedVersionsRun() = runTest {
        val store = FakeCorpusStore()
        val vm = vm(store, FakeRunner(listOf(DOWNGRADE_V2, SILENT_V1), ::fixtureFindings))
        collect(vm)
        vm.startImport { ByteArrayInputStream(fixtureZip()) }
        vm.uiState.first { it.traces.isNotEmpty() && it.analyzers.size == 2 }
        vm.toggleAnalyzer(DOWNGRADE_V2.key)
        vm.runCorpus()
        val run = vm.uiState.first { it.run is RunState.Finished }.lastRun!!
        assertEquals(listOf("silent_sms"), run.scores.map { it.analyzerId })
    }

    @Test
    fun aBrokenTraceIsNamedAndAllBrokenWritesNothing() = runTest {
        val store = FakeCorpusStore()
        val vm = vm(store, FakeRunner(listOf(SILENT_V1), ::fixtureFindings, broken = setOf(1)))
        collect(vm)
        vm.startImport { ByteArrayInputStream(fixtureZip()) }
        vm.uiState.first { it.canRun }
        vm.runCorpus()
        val failed = assertIs<RunState.Failed>(vm.uiState.first { it.run is RunState.Failed }.run)
        assertEquals(listOf("capture.qmdl"), failed.failedTraces)
        assertNull(vm.uiState.value.lastRun)
    }

    @Test
    fun withoutSourcesTheScreenSaysNotAvailable() = runTest {
        val vm = CorpusViewModel(null, null, null, Dispatchers.Main, { 0L })
        collect(vm)
        val state = vm.uiState.first { it.availability != CorpusAvailability.LOADING }
        assertEquals(CorpusAvailability.NOT_AVAILABLE, state.availability)
        assertFalse(state.canRun)
        vm.runCorpus()
        vm.startImport { ByteArrayInputStream(fixtureZip()) }
        assertEquals(ImportState.Idle, vm.uiState.value.import)
    }

    @Test
    fun aStoreFailureShowsFailedNotACrash() = runTest {
        val store = FakeCorpusStore().apply { failWrites = true }
        val vm = vm(store, null)
        collect(vm)
        vm.startImport { ByteArrayInputStream(fixtureZip()) }
        assertEquals(ImportState.Failed, vm.uiState.first { it.import == ImportState.Failed }.import)
        vm.startImport { null }
        assertEquals(ImportState.Failed, vm.uiState.first { it.import == ImportState.Failed }.import)
    }

    private fun vm(store: CorpusStore?, runner: CorpusReplayRunner?) =
        CorpusViewModel(store, runner, null, Dispatchers.Main, { 1_700_000_000_000L })

    private fun TestScope.collect(vm: CorpusViewModel) {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
    }
}

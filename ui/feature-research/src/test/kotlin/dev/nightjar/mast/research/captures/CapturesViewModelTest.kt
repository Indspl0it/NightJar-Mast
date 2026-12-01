package dev.nightjar.mast.research.captures

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.platform.ExportRequest
import dev.nightjar.mast.core.api.service.platform.ExportResult
import dev.nightjar.mast.core.api.service.platform.Exporter
import dev.nightjar.mast.research.home.ResearchModeStore
import dev.nightjar.mast.research.replay.data.CaptureFormat
import dev.nightjar.mast.research.replay.data.ImportedCapture
import dev.nightjar.mast.research.replay.data.ReplaySession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class CapturesViewModelTest {
    private class Mode(on: Boolean) : ResearchModeStore {
        val state = MutableStateFlow(on)
        override val enabled: Flow<Boolean> = state
        override suspend fun setEnabled(on: Boolean) {
            state.value = on
        }
    }

    private class Library(initial: List<SavedCapture>) : CaptureLibrary {
        val list = MutableStateFlow(initial)
        var deleteOk = true
        var location: String? = "content://x/1"
        var gate: CompletableDeferred<Unit>? = null
        override fun captures(): Flow<List<SavedCapture>> = list
        override suspend fun delete(id: String): Boolean {
            gate?.await()
            if (deleteOk) list.value = list.value.filterNot { it.id == id }
            return deleteOk
        }
        override suspend fun shareLocation(id: String): String? {
            gate?.await()
            return location
        }
    }

    private class CountingExporter(private val result: ExportResult) : Exporter {
        val requests = mutableListOf<ExportRequest>()
        override suspend fun export(request: ExportRequest): ExportResult {
            requests += request
            return result
        }
    }

    private val replayable = ImportedCapture("cap-1", "lab-run.qmdl", CaptureFormat.QMDL, 100L, "ab".repeat(32), 5L)

    private val live = SavedCapture("a", "Live log 1", CaptureKind.LIVE_LOG, savedAtMs = 10L, bytes = 5L)
    private val newer = SavedCapture("b", "Live log 2", CaptureKind.LIVE_LOG, savedAtMs = 20L, bytes = 6L)
    private val imported = SavedCapture("c", "lab-run.qmdl", CaptureKind.IMPORTED, savedAtMs = 15L, bytes = 100L, replay = replayable)

    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    private fun session() = ReplaySession(Optional.empty(), Optional.empty(), CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()))

    private fun vm(
        library: CaptureLibrary? = null,
        session: ReplaySession = session(),
        exporter: Exporter? = null,
        mode: Mode = Mode(true),
    ) = CapturesViewModel(Optional.ofNullable(library), session, Optional.ofNullable(exporter), Optional.empty(), mode)

    @Test
    fun theListShowsTheNewestFirst() = runTest {
        vm(Library(listOf(live, newer, imported))).uiState.test {
            val state = expectMostRecentItem()
            assertThat(state.captures.map { it.id }).containsExactly("b", "c", "a").inOrder()
            assertThat(state.importedCount).isEqualTo(1)
            assertThat(state.totalBytes).isEqualTo(111L)
            assertThat(state.loading).isFalse()
        }
    }

    @Test
    fun withoutALibraryTheScreenSaysSoAndNothingLoads() = runTest {
        vm(library = null, exporter = null).uiState.test {
            val state = expectMostRecentItem()
            assertThat(state.available).isFalse()
            assertThat(state.loading).isFalse()
            assertThat(state.export).isEqualTo(DevExport.NotAvailable)
        }
    }

    @Test
    fun deleteRemovesTheCaptureAtOnce() = runTest {
        val library = Library(listOf(live, newer))
        val viewModel = vm(library)
        viewModel.uiState.test {
            expectMostRecentItem()
            viewModel.delete("a")
            val state = expectMostRecentItem()
            assertThat(state.captures.map { it.id }).containsExactly("b")
            assertThat(state.failure).isNull()
            assertThat(state.busyId).isNull()
        }
    }

    @Test
    fun aFailedDeleteIsReportedAndNothingIsRetried() = runTest {
        val library = Library(listOf(live)).also { it.deleteOk = false }
        val viewModel = vm(library)
        viewModel.uiState.test {
            expectMostRecentItem()
            viewModel.delete("a")
            val state = expectMostRecentItem()
            assertThat(state.failure).isEqualTo(CaptureFailure(CaptureAction.DELETE, "Live log 1"))
            assertThat(state.captures).hasSize(1)
            viewModel.dismissFailure()
            assertThat(expectMostRecentItem().failure).isNull()
        }
    }

    @Test
    fun shareGivesTheLocationOnceAndANullLocationIsAFailure() = runTest {
        val library = Library(listOf(live))
        val viewModel = vm(library)
        viewModel.uiState.test {
            expectMostRecentItem()
            viewModel.share("a")
            assertThat(expectMostRecentItem().shareLocation).isEqualTo("content://x/1")
            viewModel.shared()
            assertThat(expectMostRecentItem().shareLocation).isNull()

            library.location = null
            viewModel.share("a")
            val failed = expectMostRecentItem()
            assertThat(failed.shareLocation).isNull()
            assertThat(failed.failure).isEqualTo(CaptureFailure(CaptureAction.SHARE, "Live log 1"))
        }
    }

    @Test
    fun openSendsTheCaptureToReplayOnce() = runTest {
        val session = session()
        val viewModel = vm(Library(listOf(imported)), session)
        viewModel.uiState.test {
            expectMostRecentItem()
            viewModel.open("c")
            assertThat(expectMostRecentItem().openReplay).isTrue()
            assertThat(session.captures.value.map { it.id }).containsExactly("cap-1")
            assertThat(session.takeOpenRequest()).isEqualTo("cap-1")
            assertThat(session.takeOpenRequest()).isNull()
            viewModel.openHandled()
            assertThat(expectMostRecentItem().openReplay).isFalse()
        }
    }

    @Test
    fun aCaptureThatReplayCannotReadGivesAFailureAndNoRequest() = runTest {
        val session = session()
        val viewModel = vm(Library(listOf(live)), session)
        viewModel.uiState.test {
            expectMostRecentItem()
            viewModel.open("a")
            val state = expectMostRecentItem()
            assertThat(state.openReplay).isFalse()
            assertThat(state.failure).isEqualTo(CaptureFailure(CaptureAction.OPEN, "Live log 1"))
            assertThat(session.takeOpenRequest()).isNull()
        }
    }

    @Test
    fun anActionWhileAnotherRunsIsIgnored() = runTest {
        val library = Library(listOf(live, newer)).also { it.gate = CompletableDeferred() }
        val viewModel = vm(library)
        viewModel.uiState.test {
            expectMostRecentItem()
            viewModel.delete("a")
            assertThat(expectMostRecentItem().busyId).isEqualTo("a")
            // A second action on another capture does nothing while the first runs.
            viewModel.delete("b")
            assertThat(library.list.value.map { it.id }).containsExactly("a", "b")
            library.gate?.complete(Unit)
            val state = expectMostRecentItem()
            assertThat(state.busyId).isNull()
            assertThat(state.captures.map { it.id }).containsExactly("b")
        }
    }

    @Test
    fun theExportRunsOnlyWithResearchModeOnAndMasksIdentifiers() = runTest {
        val exporter = CountingExporter(ExportResult.Written("content://x/1", 3, "head", 100))
        val mode = Mode(on = false)
        val viewModel = vm(exporter = exporter, mode = mode)
        viewModel.uiState.test {
            expectMostRecentItem()
            viewModel.startExport()
            assertThat(exporter.requests).isEmpty()
            assertThat(expectMostRecentItem().export).isEqualTo(DevExport.Idle)

            mode.state.value = true
            viewModel.startExport()
            assertThat(expectMostRecentItem().export).isEqualTo(DevExport.Ready("content://x/1"))
            assertThat(exporter.requests.single().redact).isTrue()

            viewModel.exportShared()
            assertThat(expectMostRecentItem().export).isEqualTo(DevExport.Idle)
        }
    }

    @Test
    fun anExportWithNoDataOrAFailureIsReported() = runTest {
        val empty = vm(exporter = CountingExporter(ExportResult.Empty))
        empty.uiState.test {
            expectMostRecentItem()
            empty.startExport()
            assertThat(expectMostRecentItem().export).isEqualTo(DevExport.Empty)
        }
        val failed = vm(exporter = CountingExporter(ExportResult.Failed("x")))
        failed.uiState.test {
            expectMostRecentItem()
            failed.startExport()
            assertThat(expectMostRecentItem().export).isEqualTo(DevExport.Failed)
        }
    }
}

package dev.nightjar.mast.research.replay.ui

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.research.replay.data.AnalyzerCatalog
import dev.nightjar.mast.research.replay.data.AnalyzerVersion
import dev.nightjar.mast.research.replay.data.CaptureFormat
import dev.nightjar.mast.research.replay.data.CaptureImporter
import dev.nightjar.mast.research.replay.data.ImportedCapture
import dev.nightjar.mast.research.replay.data.ReplayProgress
import dev.nightjar.mast.research.replay.data.ReplayRequest
import dev.nightjar.mast.research.replay.data.ReplayRunner
import dev.nightjar.mast.research.replay.data.ReplaySession
import dev.nightjar.mast.research.replay.data.ReplaySource
import dev.nightjar.mast.research.replay.data.RunState
import dev.nightjar.mast.research.replay.data.StreamCipher
import dev.nightjar.mast.research.replay.data.VersionOrigin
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
import java.io.File
import java.io.OutputStream
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class ReplayViewModelTest {
    private val versions = (1..5).map { AnalyzerVersion("downgrade", "Downgrade", "$it", VersionOrigin.BUNDLED) }

    private class Runner : ReplayRunner {
        val decode = MutableStateFlow(false)
        val requests = mutableListOf<ReplayRequest>()
        override val canDecodeFiles: Flow<Boolean> = decode
        override fun run(request: ReplayRequest): Flow<ReplayProgress> {
            requests += request
            return flowOf(ReplayProgress.Done(emptyList()))
        }
    }

    private val catalog = object : AnalyzerCatalog {
        override suspend fun versions() = this@ReplayViewModelTest.versions
    }

    private val identity = object : StreamCipher {
        override fun encrypting(out: OutputStream) = out
    }

    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    @Test
    fun aRunNeedsAVersionAndStartsWithTheRecorderRange() = runTest {
        val runner = Runner()
        val session = ReplaySession(Optional.of(runner), Optional.of(catalog), backgroundScope)
        val importer = CaptureImporter({ File("unused") }, identity, { 0L })
        val viewModel = ReplayViewModel(session, importer, Optional.empty(), Dispatchers.Unconfined)
        viewModel.uiState.test {
            assertThat(expectMostRecentItem().canRun).isFalse()

            viewModel.toggleVersion(versions[0].key)
            viewModel.toggleSim(1)
            assertThat(expectMostRecentItem().canRun).isTrue()
            viewModel.run()
            testScheduler.runCurrent()

            val request = runner.requests.single()
            val source = request.source as ReplaySource.RecorderRange
            assertThat(source.sims).containsExactly(1)
            // The default range covers everything the recorder holds.
            assertThat(source.fromMs).isEqualTo(0L)
            assertThat(expectMostRecentItem().run).isInstanceOf(RunState.Done::class.java)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun atMostFourVersionsAreSelected() = runTest {
        val session = ReplaySession(Optional.of(Runner()), Optional.of(catalog), backgroundScope)
        val viewModel = ReplayViewModel(session, CaptureImporter({ File("unused") }, identity, { 0L }), Optional.empty(), Dispatchers.Unconfined)
        viewModel.uiState.test {
            versions.forEach { viewModel.toggleVersion(it.key) }
            assertThat(expectMostRecentItem().form.selected).hasSize(4)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun theFileSourceNeedsTheBridgeDecoder() = runTest {
        val runner = Runner()
        val session = ReplaySession(Optional.of(runner), Optional.of(catalog), backgroundScope)
        val viewModel = ReplayViewModel(session, CaptureImporter({ File("unused") }, identity, { 0L }), Optional.empty(), Dispatchers.Unconfined)
        viewModel.uiState.test {
            viewModel.toggleVersion(versions[0].key)
            viewModel.setKind(SourceKind.FILE)
            val state = expectMostRecentItem()
            assertThat(state.canDecodeFiles).isFalse()
            assertThat(state.canRun).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aCaptureOpenedFromTheCapturesScreenStartsTheFormOnThatFile() = runTest {
        val runner = Runner().also { it.decode.value = true }
        val session = ReplaySession(Optional.of(runner), Optional.of(catalog), backgroundScope)
        val capture = ImportedCapture("cap-1", "lab-run.qmdl", CaptureFormat.QMDL, 100L, "ab".repeat(32), 5L)
        session.requestOpen(capture)
        val viewModel = ReplayViewModel(session, CaptureImporter({ File("unused") }, identity, { 0L }), Optional.empty(), Dispatchers.Unconfined)
        viewModel.uiState.test {
            val state = expectMostRecentItem()
            assertThat(state.form.kind).isEqualTo(SourceKind.FILE)
            assertThat(state.form.captureId).isEqualTo("cap-1")
            assertThat(state.captures.map { it.id }).containsExactly("cap-1")
            // The request is read once: a second screen starts on the recorder again.
            assertThat(session.takeOpenRequest()).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }
}

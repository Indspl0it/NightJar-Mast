package dev.nightjar.mast.ui.incident.export

import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.service.platform.ExportRequest
import dev.nightjar.mast.core.api.service.platform.ExportResult
import dev.nightjar.mast.core.api.service.platform.Exporter
import dev.nightjar.mast.ui.design.component.sheet.ExportFormat
import dev.nightjar.mast.ui.incident.detail.IncidentFixtures
import dev.nightjar.mast.ui.incident.detail.vm.IncidentSources
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class ExportViewModelTest {

    private val reader = object : IncidentReader {
        override fun incident(id: IncidentId): Flow<Incident?> =
            flowOf(if (id.value == 1L) IncidentFixtures.incident() else null)

        override fun incidents(span: TimeSpan): Flow<List<Incident>> = flowOf(emptyList())

        override fun recent(limit: Int): Flow<List<Incident>> = flowOf(emptyList())
    }

    private class FakeExporter(private val result: () -> ExportResult) : Exporter {
        val requests = mutableListOf<ExportRequest>()

        override suspend fun export(request: ExportRequest): ExportResult {
            requests += request
            return result()
        }
    }

    private val sources = IncidentSources(
        Optional.of(reader),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private suspend fun ReceiveTurbine<ExportUiState?>.awaitOpen(): ExportUiState {
        var state = awaitItem()
        while (state == null) state = awaitItem()
        return state
    }

    @Test
    fun `defaults are summary, identifiers masked and location off`() = runTest {
        val vm = ExportViewModel(sources, Optional.of(FakeExporter { ExportResult.Empty }), IncidentFixtures.clock)
        vm.open(1)
        vm.uiState.test {
            var state = awaitOpen()
            while ((state.scope as ExportScope.OneIncident).type == null) state = awaitOpen()
            assertThat(state.format).isEqualTo(ExportFormat.Summary)
            assertThat(state.maskIdentifiers).isTrue()
            assertThat(state.includeLocation).isFalse()
            assertThat(state.share).isEqualTo(ShareState.Idle)
            assertThat((state.scope as ExportScope.OneIncident).type).isEqualTo(IncidentType.FORCED_2G)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `share builds a redacted file for the incident and becomes ready`() = runTest {
        val exporter = FakeExporter { ExportResult.Written("content://x/report", 3, "head", 2_048) }
        val vm = ExportViewModel(sources, Optional.of(exporter), IncidentFixtures.clock)
        vm.open(1)
        vm.uiState.test {
            awaitOpen()
            vm.selectFormat(ExportFormat.EvidencePack)
            vm.share()
            var state = awaitOpen()
            while (state.share !is ShareState.Ready) state = awaitOpen()
            val request = exporter.requests.single()
            assertThat(request.incidentIds).containsExactly(IncidentId(1))
            assertThat(request.redact).isTrue()
            assertThat(request.includeRaw).isTrue()
            assertThat(state.bytes).isEqualTo(2_048L)
            vm.onShareSheet(true)
            assertThat(awaitOpen().share).isEqualTo(ShareState.Shared(2_048))
            vm.setMask(false)
            state = awaitOpen()
            while (state.share != ShareState.Idle) state = awaitOpen()
            assertThat(state.maskIdentifiers).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the location switch goes into the request and a new choice drops the built file`() = runTest {
        val exporter = FakeExporter { ExportResult.Written("content://x/report", 3, "head", 2_048) }
        val vm = ExportViewModel(sources, Optional.of(exporter), IncidentFixtures.clock)
        vm.open(1)
        vm.uiState.test {
            awaitOpen()
            vm.share()
            var state = awaitOpen()
            while (state.share !is ShareState.Ready) state = awaitOpen()
            assertThat(exporter.requests.single().includeLocation).isFalse()
            vm.setLocation(true)
            state = awaitOpen()
            while (state.share != ShareState.Idle) state = awaitOpen()
            assertThat(state.includeLocation).isTrue()
            vm.share()
            while (state.share !is ShareState.Ready) state = awaitOpen()
            assertThat(exporter.requests.last().includeLocation).isTrue()
            assertThat(exporter.requests.last().redact).isTrue()
            cancelAndIgnoreRemainingEvents()
        }
    }

    /** An exporter that finishes only when the test says so, and ignores a cancel like a slow file write. */
    private class GatedExporter : Exporter {
        val requests = mutableListOf<ExportRequest>()
        var gate = CompletableDeferred<ExportResult>()

        override suspend fun export(request: ExportRequest): ExportResult {
            requests += request
            val current = gate
            return withContext(NonCancellable) { current.await() }
        }
    }

    @Test
    fun `a mask change while the file builds drops the unmasked file and never shares it`() = runTest {
        val exporter = GatedExporter()
        val vm = ExportViewModel(sources, Optional.of(exporter), IncidentFixtures.clock)
        val seen = mutableListOf<ExportUiState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect { state -> state?.let { seen += it } }
        }
        vm.open(1)
        vm.setMask(false)
        vm.share()
        assertThat(seen.last().share).isEqualTo(ShareState.Building)
        assertThat(exporter.requests.single().redact).isFalse()

        vm.setMask(true)
        exporter.gate.complete(ExportResult.Written("content://x/unmasked", 3, "head", 2_048))

        assertThat(seen.last().maskIdentifiers).isTrue()
        assertThat(seen.last().share).isEqualTo(ShareState.Idle)
        assertThat(seen.none { it.share is ShareState.Ready }).isTrue()

        // A new build uses the new choice and becomes ready.
        exporter.gate = CompletableDeferred()
        vm.share()
        exporter.gate.complete(ExportResult.Written("content://x/masked", 3, "head", 1_024))
        assertThat(exporter.requests.last().redact).isTrue()
        assertThat(seen.last().share).isEqualTo(ShareState.Ready("content://x/masked", 1_024))
    }

    @Test
    fun `a format change while the file builds drops the file`() = runTest {
        val exporter = GatedExporter()
        val vm = ExportViewModel(sources, Optional.of(exporter), IncidentFixtures.clock)
        val seen = mutableListOf<ExportUiState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.uiState.collect { state -> state?.let { seen += it } }
        }
        vm.open(1)
        vm.share()
        vm.selectFormat(ExportFormat.FullLog)
        exporter.gate.complete(ExportResult.Written("content://x/summary", 3, "head", 512))

        assertThat(seen.last().share).isEqualTo(ShareState.Idle)
        assertThat(seen.none { it.share is ShareState.Ready }).isTrue()
    }

    @Test
    fun `without an incident the sheet covers the last 7 days`() = runTest {
        val exporter = FakeExporter { ExportResult.Empty }
        val vm = ExportViewModel(sources, Optional.of(exporter), IncidentFixtures.clock)
        vm.open(null)
        vm.uiState.test {
            val scope = awaitOpen().scope as ExportScope.LastWeek
            assertThat(scope.toMs - scope.fromMs).isEqualTo(7L * 86_400_000L)
            vm.share()
            var state = awaitOpen()
            while (state.share != ShareState.Empty) state = awaitOpen()
            assertThat(exporter.requests.single().incidentIds).isEmpty()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `an incident offers all three ranges, and the day covers the local day of the incident`() = runTest {
        val exporter = FakeExporter { ExportResult.Empty }
        val vm = ExportViewModel(sources, Optional.of(exporter), IncidentFixtures.clock)
        vm.open(1)
        vm.uiState.test {
            var state = awaitOpen()
            while ((state.scope as? ExportScope.OneIncident)?.type == null) state = awaitOpen()
            assertThat(state.ranges).containsExactly(ExportRange.INCIDENT, ExportRange.DAY, ExportRange.WEEK).inOrder()
            assertThat(state.range).isEqualTo(ExportRange.INCIDENT)

            vm.selectRange(ExportRange.DAY)
            while (state.scope !is ExportScope.OneDay) state = awaitOpen()
            val day = state.scope as ExportScope.OneDay
            // The fixture clock runs in UTC. The incident starts at 14:02, so the day starts at 00:00 UTC.
            assertThat(day.fromMs).isEqualTo(IncidentFixtures.START_MS - IncidentFixtures.START_MS % 86_400_000L)
            assertThat(day.toMs).isAtMost(IncidentFixtures.clock.nowMillis())
            assertThat(day.toMs).isAtLeast(day.fromMs)

            vm.share()
            while (state.share != ShareState.Empty) state = awaitOpen()
            val request = exporter.requests.single()
            assertThat(request.incidentIds).isEmpty()
            assertThat(request.fromMs).isEqualTo(day.fromMs)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `without an incident the sheet offers the day and the week only`() = runTest {
        val vm = ExportViewModel(sources, Optional.of(FakeExporter { ExportResult.Empty }), IncidentFixtures.clock)
        vm.open(null)
        vm.uiState.test {
            var state = awaitOpen()
            assertThat(state.ranges).containsExactly(ExportRange.DAY, ExportRange.WEEK).inOrder()
            assertThat(state.range).isEqualTo(ExportRange.WEEK)
            // The incident range is not on offer: the choice is ignored.
            vm.selectRange(ExportRange.INCIDENT)
            expectNoEvents()
            vm.selectRange(ExportRange.DAY)
            while (state.scope !is ExportScope.OneDay) state = awaitOpen()
            assertThat(state.range).isEqualTo(ExportRange.DAY)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a range from the caller is offered first and is the scope and the request of the file`() = runTest {
        val exporter = FakeExporter { ExportResult.Empty }
        val vm = ExportViewModel(sources, Optional.of(exporter), IncidentFixtures.clock)
        vm.open(null, Route.ExportRange(fromMs = 86_400_000L, toMs = 3L * 86_400_000L))
        vm.uiState.test {
            var state = awaitOpen()
            assertThat(state.ranges).containsExactly(ExportRange.SHOWN, ExportRange.DAY, ExportRange.WEEK).inOrder()
            assertThat(state.range).isEqualTo(ExportRange.SHOWN)
            assertThat(state.scope).isEqualTo(ExportScope.Shown(86_400_000L, 3L * 86_400_000L))
            vm.share()
            while (state.share != ShareState.Empty) state = awaitOpen()
            val request = exporter.requests.single()
            assertThat(request.fromMs).isEqualTo(86_400_000L)
            assertThat(request.toMs).isEqualTo(3L * 86_400_000L)
            assertThat(request.incidentIds).isEmpty()
            // The user can still pick the week.
            vm.selectRange(ExportRange.WEEK)
            while (state.scope !is ExportScope.LastWeek) state = awaitOpen()
            assertThat(state.range).isEqualTo(ExportRange.WEEK)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `with an incident and a range the incident comes first and both are offered`() = runTest {
        val vm = ExportViewModel(sources, Optional.of(FakeExporter { ExportResult.Empty }), IncidentFixtures.clock)
        vm.open(1, Route.ExportRange(fromMs = 0L, toMs = 1_000L))
        vm.uiState.test {
            val state = awaitOpen()
            assertThat(state.ranges)
                .containsExactly(ExportRange.INCIDENT, ExportRange.SHOWN, ExportRange.DAY, ExportRange.WEEK).inOrder()
            assertThat(state.range).isEqualTo(ExportRange.INCIDENT)
            assertThat(state.scope).isInstanceOf(ExportScope.OneIncident::class.java)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `no exporter, a refusal or a throwing exporter never crash`() = runTest {
        val none = ExportViewModel(sources, Optional.empty(), IncidentFixtures.clock)
        none.open(1)
        none.uiState.test {
            assertThat(awaitOpen().share).isEqualTo(ShareState.Unavailable)
            none.share()
            cancelAndIgnoreRemainingEvents()
        }
        val refusing = ExportViewModel(
            sources,
            Optional.of(FakeExporter { ExportResult.Refused("emergency") }),
            IncidentFixtures.clock,
        )
        refusing.open(1)
        refusing.uiState.test {
            awaitOpen()
            refusing.share()
            var state = awaitOpen()
            while (state.share !is ShareState.Failed) state = awaitOpen()
            cancelAndIgnoreRemainingEvents()
        }
        val throwing = ExportViewModel(sources, Optional.of(FakeExporter { error("disk") }), IncidentFixtures.clock)
        throwing.open(1)
        throwing.uiState.test {
            awaitOpen()
            throwing.share()
            var state = awaitOpen()
            while (state.share !is ShareState.Failed) state = awaitOpen()
            assertThat((state.share as ShareState.Failed).reason).isEqualTo("disk")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `each choice asks for its own file format and only the evidence pack reads the raw modem log`() = runTest {
        val exporter = FakeExporter { ExportResult.Empty }
        val vm = ExportViewModel(sources, Optional.of(exporter), IncidentFixtures.clock)
        vm.open(null)
        vm.uiState.test {
            awaitOpen()
            for (format in ExportFormat.entries) {
                vm.selectFormat(format)
                vm.share()
                var state = awaitOpen()
                while (state.share != ShareState.Empty) state = awaitOpen()
            }
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(exporter.requests.map { it.formatId }).containsExactly(
            ExportFormatIds.SUMMARY_PDF,
            ExportFormatIds.EVIDENCE_PCAP,
            ExportFormatIds.FULL_LOG_TEXT,
        ).inOrder()
        assertThat(exporter.requests.map { it.includeRaw }).containsExactly(false, true, false).inOrder()
    }

    @Test
    fun `the size estimate follows the chosen format and mask`() = runTest {
        val asked = mutableListOf<ExportRequest>()
        val estimator = ExportSizeEstimator { request ->
            asked += request
            when (request.formatId) {
                ExportFormatIds.EVIDENCE_PCAP -> ExportSizeEstimate(9_000, upperBound = true)
                else -> ExportSizeEstimate(if (request.redact) 1_000 else 1_200, upperBound = false)
            }
        }
        val vm = ExportViewModel(sources, Optional.of(FakeExporter { ExportResult.Empty }), IncidentFixtures.clock, Optional.of(estimator))
        vm.open(null)
        vm.uiState.test {
            var state = awaitOpen()
            while (state.estimate == null) state = awaitOpen()
            assertThat(state.estimate).isEqualTo(ExportSizeEstimate(1_000, upperBound = false))

            vm.selectFormat(ExportFormat.EvidencePack)
            while (state.estimate?.upperBound != true) state = awaitOpen()
            assertThat(state.estimate).isEqualTo(ExportSizeEstimate(9_000, upperBound = true))

            vm.selectFormat(ExportFormat.FullLog)
            vm.setMask(false)
            while (state.estimate != ExportSizeEstimate(1_200, upperBound = false)) state = awaitOpen()
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(asked.last().formatId).isEqualTo(ExportFormatIds.FULL_LOG_TEXT)
        assertThat(asked.last().redact).isFalse()
    }

    @Test
    fun `an estimate that fails is not known and never blocks the sheet`() = runTest {
        val vm = ExportViewModel(
            sources,
            Optional.of(FakeExporter { ExportResult.Empty }),
            IncidentFixtures.clock,
            Optional.of(ExportSizeEstimator { error("store") }),
        )
        vm.open(null)
        vm.uiState.test {
            val state = awaitOpen()
            assertThat(state.estimate).isNull()
            assertThat(state.share).isEqualTo(ShareState.Idle)
            cancelAndIgnoreRemainingEvents()
        }
    }
}

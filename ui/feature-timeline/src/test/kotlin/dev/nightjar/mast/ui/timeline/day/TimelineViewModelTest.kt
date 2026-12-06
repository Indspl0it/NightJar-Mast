package dev.nightjar.mast.ui.timeline.day

import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentCategory
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.InfoFold
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.RouteRanges
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeOutcome
import dev.nightjar.mast.core.api.read.ChangeSource
import dev.nightjar.mast.core.api.read.ChangeLog
import dev.nightjar.mast.core.api.read.DayMark
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.RangeDay
import dev.nightjar.mast.core.api.read.RangeSummary
import dev.nightjar.mast.core.api.read.RangeSummaryReader
import dev.nightjar.mast.core.api.read.RangeTotals
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TimelineEvent
import dev.nightjar.mast.core.api.read.TimelineReader
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.DAY_START
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.HOUR
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.TODAY
import dev.nightjar.mast.ui.timeline.day.vm.TileKind
import dev.nightjar.mast.ui.timeline.day.vm.TimelineContent
import dev.nightjar.mast.ui.timeline.day.vm.TimelineFilter
import dev.nightjar.mast.ui.timeline.day.vm.TimelineRange
import dev.nightjar.mast.ui.timeline.day.vm.TimelineUiState
import dev.nightjar.mast.ui.timeline.day.vm.TimelineViewModel
import dev.nightjar.mast.ui.timeline.day.vm.parseDay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class TimelineViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val requested = mutableListOf<LocalDate>()

    /** A day reader that records each day that the screen reads. */
    private val reader = object : TimelineReader {
        override fun day(day: LocalDate): Flow<TimelineDay> {
            requested += day
            return flowOf(
                TimelineFixtures.day(
                    day = day,
                    events = if (day == TODAY) {
                        listOf(
                            TimelineFixtures.incident(DAY_START + HOUR, 1, Verdict.LIKELY_ATTACK),
                            TimelineFixtures.cellChange(DAY_START + 2 * HOUR),
                        )
                    } else {
                        emptyList()
                    },
                ),
            )
        }

        override fun marks(from: LocalDate, to: LocalDate): Flow<List<DayMark>> = flowOf(emptyList())
    }

    private fun summaryOf(from: LocalDate, days: Int) = RangeSummary(
        from = from,
        days = (0 until days).map { RangeDay(from.plusDays(it.toLong()), monitored = true) },
        totals = RangeTotals(incidents = 3),
    )

    private val ranges = object : RangeSummaryReader {
        override fun summary(from: LocalDate, days: Int): Flow<RangeSummary> = flowOf(summaryOf(from, days))
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun viewModel(
        timeline: TimelineReader? = reader,
        range: RangeSummaryReader? = ranges,
        journal: JournalReadModel? = null,
        store: IncidentStore? = null,
    ) = TimelineViewModel(
        Optional.ofNullable(timeline),
        Optional.ofNullable(range),
        Optional.empty(),
        TimelineFixtures.clock,
        dispatcher,
        Optional.ofNullable(journal),
        Optional.ofNullable(store),
    )

    /** An incident store that gives [folds] as its Info rows, counts the reads and can fail. */
    private class FoldStore(var folds: List<InfoFold>, var fail: Boolean = false) : IncidentStore {
        var reads = 0
        val spans = mutableListOf<Pair<Long, Long>>()

        override suspend fun infoFolds(fromMs: Long, toMs: Long, zone: ZoneId): List<InfoFold> {
            reads++
            spans += fromMs to toMs
            if (fail) error("The store is down.")
            return folds
        }

        override suspend fun upsert(incident: Incident): IncidentId = error("Not used.")

        override suspend fun addFindings(id: IncidentId, findings: List<Finding>) {
            error("Not used.")
        }

        override suspend fun get(id: IncidentId): Incident? = null

        override fun observeOpen(): Flow<List<Incident>> = flowOf(emptyList())

        override suspend fun list(fromMs: Long, toMs: Long, limit: Int): List<Incident> = emptyList()

        override suspend fun markReviewed(id: IncidentId) = Unit

        override suspend fun setUserVerdict(id: IncidentId, verdict: UserVerdict) = Unit
    }

    private fun fold(type: IncidentType, count: Int = 1) =
        InfoFold(TODAY, type, setOf(SimSlot(0)), count, DAY_START + 9 * HOUR, DAY_START + 9 * HOUR)

    /** A day reader that gives [events] on today. */
    private fun readerOf(vararg events: TimelineEvent) = object : TimelineReader {
        override fun day(day: LocalDate): Flow<TimelineDay> =
            flowOf(TimelineFixtures.day(day = day, events = if (day == TODAY) events.toList() else emptyList()))

        override fun marks(from: LocalDate, to: LocalDate): Flow<List<DayMark>> = flowOf(emptyList())
    }

    /** A change journal whose change read gives [changes]. */
    private fun journalOf(changes: Flow<List<ChangeEntry>>) = object : JournalReadModel {
        override fun appliedNow(): Flow<List<AppliedRow>> = emptyFlow()

        override fun allowedNow(): Flow<AllowedNow> = emptyFlow()

        override fun changeLog(limit: Int): Flow<ChangeLog> = emptyFlow()

        override fun changesIn(span: TimeSpan): Flow<List<ChangeEntry>> = changes

        override fun lastChangesOf(featureId: String, limit: Int): Flow<List<ChangeEntry>> = emptyFlow()
    }

    private suspend fun ReceiveTurbine<TimelineUiState>.awaitReadyState(): TimelineUiState {
        var state = awaitItem()
        while (state.content !is TimelineContent.Ready) {
            assertThat(state.content).isNotEqualTo(TimelineContent.Unavailable)
            state = awaitItem()
        }
        return state
    }

    private suspend fun ReceiveTurbine<TimelineUiState>.awaitReady(): TimelineContent.Ready =
        awaitReadyState().content as TimelineContent.Ready

    @Test
    fun `the screen starts on the 7 days that end today, read once for the window`() = runTest {
        val vm = viewModel()
        vm.uiState.test {
            var ready = awaitReady()
            // The summary reads beside the days; the tiles use the summary when it has come.
            while (ready.tiles.first { it.kind == TileKind.INCIDENTS }.value != 3L) ready = awaitReady()
            assertThat(ready.days).hasSize(7)
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(requested).containsExactlyElementsIn((0L..6L).map { TODAY.minusDays(6 - it) })
    }

    @Test
    fun `a day range reads one day and the stepper moves it by one day, never past today`() = runTest {
        val vm = viewModel()
        vm.selectRange(TimelineRange.DAY)
        vm.uiState.test {
            val today = awaitReady()
            assertThat(today.days.single().day).isEqualTo(TODAY)
            assertThat(today.rows.map { it.kind.name }).contains("INCIDENT")

            vm.step(-1)
            val before = awaitReady()
            assertThat(before.days.single().day).isEqualTo(TODAY.minusDays(1))

            vm.step(1)
            vm.step(1)
            val back = awaitReady()
            assertThat(back.days.single().day).isEqualTo(TODAY)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a filter builds the list again and does not read the days again`() = runTest {
        val vm = viewModel()
        vm.selectRange(TimelineRange.DAY)
        vm.uiState.test {
            awaitReady()
            val reads = requested.size

            vm.selectFilter(TimelineFilter.INCIDENTS)
            var state = awaitItem()
            while (state.controls.filter != TimelineFilter.INCIDENTS) state = awaitItem()
            val ready = state.content as TimelineContent.Ready
            assertThat(ready.rows.map { it.kind.name }).containsExactly("INCIDENT")
            assertThat(requested.size).isEqualTo(reads)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a route with the filter cells, network or changes opens All, and the cell change is no row`() = runTest {
        val vm = viewModel()
        vm.onRoute(Route.Timeline(range = RouteRanges.DAY, filter = Route.Timeline.FILTER_CELLS))
        vm.uiState.test {
            var state = awaitItem()
            while (state.content !is TimelineContent.Ready) state = awaitItem()
            assertThat(state.controls.filter).isEqualTo(TimelineFilter.ALL)
            val ready = state.content as TimelineContent.Ready
            assertThat(ready.rows.map { it.kind.name }).containsExactly("INCIDENT")
            assertThat(ready.counts.all).isEqualTo(1)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the Info rows come from the store for the window, and a category builds the list again`() = runTest {
        val store = FoldStore(
            listOf(fold(IncidentType.SIM_ID_REQUESTED, count = 4), fold(IncidentType.LOCATION_REQUESTED)),
        )
        val vm = viewModel(store = store)
        vm.selectRange(TimelineRange.DAY)
        vm.uiState.test {
            val ready = awaitReady()
            assertThat(ready.infoRows.map { it.type })
                .containsExactly(IncidentType.SIM_ID_REQUESTED, IncidentType.LOCATION_REQUESTED)
            // The read covers the whole day, to the last millisecond.
            assertThat(store.spans.last()).isEqualTo(DAY_START to DAY_START + TimelineFixtures.DAY - 1L)
            // One alert and two Info rows; the cell change is no row.
            assertThat(ready.counts.all).isEqualTo(3)
            val reads = store.reads
            val dayReads = requested.size

            vm.selectCategory(IncidentCategory.IDENTITY)
            var state = awaitItem()
            while (state.controls.category != IncidentCategory.IDENTITY) state = awaitItem()
            val identity = state.content as TimelineContent.Ready
            assertThat(state.controls.filter).isEqualTo(TimelineFilter.ALL)
            assertThat(identity.infoRows.map { it.type }).containsExactly(IncidentType.SIM_ID_REQUESTED)
            assertThat(identity.rows).isEmpty()
            assertThat(identity.counts).isEqualTo(ready.counts)
            // A chip does not read the store or the days again.
            assertThat(store.reads).isEqualTo(reads)
            assertThat(requested.size).isEqualTo(dayReads)

            // Alerts leaves the category and drops the Info rows.
            vm.selectFilter(TimelineFilter.INCIDENTS)
            state = awaitItem()
            while (state.controls.category != null) state = awaitItem()
            val alerts = state.content as TimelineContent.Ready
            assertThat(state.controls.filter).isEqualTo(TimelineFilter.INCIDENTS)
            assertThat(alerts.infoRows).isEmpty()
            assertThat(alerts.rows.map { it.incidentId }).containsExactly(1L)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a route leaves the category, and the screen reads the store again for another window`() = runTest {
        val store = FoldStore(listOf(fold(IncidentType.SIM_ID_REQUESTED)))
        val vm = viewModel(store = store)
        vm.selectRange(TimelineRange.DAY)
        vm.selectCategory(IncidentCategory.NETWORK)
        vm.uiState.test {
            var state = awaitReadyState()
            assertThat(state.controls.category).isEqualTo(IncidentCategory.NETWORK)
            vm.onRoute(Route.Timeline(day = TODAY.toString(), range = RouteRanges.DAY))
            while (state.controls.category != null) state = awaitItem()
            val reads = store.reads
            vm.step(-1)
            while (state.controls.anchor != TODAY.minusDays(1) || state.content !is TimelineContent.Ready) {
                state = awaitItem()
            }
            assertThat(store.reads).isGreaterThan(reads)
            assertThat(store.spans.last().first).isEqualTo(DAY_START - TimelineFixtures.DAY)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a failing store gives no Info rows of its own, the Info incidents of the day reads fold instead`() = runTest {
        val info = TimelineFixtures.incident(DAY_START + 3 * HOUR, 3, Verdict.INFO, IncidentType.SIM_ID_REQUESTED)
        val store = FoldStore(emptyList(), fail = true)
        val vm = viewModel(timeline = readerOf(info), store = store)
        vm.selectRange(TimelineRange.DAY)
        vm.uiState.test {
            val ready = awaitReady()
            assertThat(ready.rows).isEmpty()
            assertThat(ready.infoRows.map { it.type }).containsExactly(IncidentType.SIM_ID_REQUESTED)
            assertThat(ready.infoRows.single().incidentId).isEqualTo(3L)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `without a store the Info incidents of the day reads fold too`() = runTest {
        val info = TimelineFixtures.incident(DAY_START + 3 * HOUR, 3, Verdict.INFO, IncidentType.LOCATION_REQUESTED)
        val vm = viewModel(timeline = readerOf(info), store = null)
        vm.selectRange(TimelineRange.DAY)
        vm.uiState.test {
            val ready = awaitReady()
            assertThat(ready.infoRows.map { it.type }).containsExactly(IncidentType.LOCATION_REQUESTED)
            assertThat(ready.counts.of(IncidentCategory.LOCATION)).isEqualTo(1)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a route sets the range, the day, the filter and the scope, and Show all clears the scope`() = runTest {
        val vm = viewModel()
        vm.onRoute(
            Route.Timeline(
                day = TODAY.minusDays(2).toString(),
                range = RouteRanges.DAY,
                filter = Route.Timeline.FILTER_INCIDENTS,
                simSlot = 1,
            ),
        )
        vm.uiState.test {
            val state = awaitReadyState()
            assertThat(state.controls.range).isEqualTo(TimelineRange.DAY)
            assertThat(state.controls.anchor).isEqualTo(TODAY.minusDays(2))
            assertThat(state.controls.filter).isEqualTo(TimelineFilter.INCIDENTS)
            assertThat(state.controls.scope.simSlot).isEqualTo(1)

            vm.clearScope()
            var next = awaitItem()
            while (next.controls.scope.isNarrowed) next = awaitItem()
            assertThat(next.controls.filter).isEqualTo(TimelineFilter.INCIDENTS)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `selecting a day of the month opens that day, and a future day opens today`() = runTest {
        val vm = viewModel()
        vm.uiState.test {
            awaitReady()
            vm.selectDay(TODAY.minusDays(4))
            var state = awaitItem()
            while (state.controls.anchor != TODAY.minusDays(4) || state.content !is TimelineContent.Ready) {
                state = awaitItem()
            }
            assertThat(state.controls.range).isEqualTo(TimelineRange.DAY)

            vm.selectDay(TODAY.plusDays(9))
            var later = awaitItem()
            while (later.controls.anchor != TODAY || later.content !is TimelineContent.Ready) later = awaitItem()
            assertThat(later.controls.range).isEqualTo(TimelineRange.DAY)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a failing range summary is logged and the tiles use the day reads`() = runTest {
        val failing = object : RangeSummaryReader {
            override fun summary(from: LocalDate, days: Int): Flow<RangeSummary> = flow { throw IllegalStateException("x") }
        }
        val vm = viewModel(range = failing)
        vm.uiState.test {
            val ready = awaitReady()
            assertThat(ready.tiles.first { it.kind == TileKind.INCIDENTS }.value).isEqualTo(1L)
            assertThat(ready.tiles.first { it.kind == TileKind.INCIDENTS }.previous).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a reader that throws gives not available, and the controls stay`() = runTest {
        val broken = object : TimelineReader {
            override fun day(day: LocalDate): Flow<TimelineDay> = flow { throw IllegalStateException("x") }

            override fun marks(from: LocalDate, to: LocalDate): Flow<List<DayMark>> = flowOf(emptyList())
        }
        val vm = viewModel(timeline = broken)
        vm.uiState.test {
            var state = awaitItem()
            while (state.content !is TimelineContent.Unavailable) state = awaitItem()
            assertThat(state.controls.range).isEqualTo(TimelineRange.WEEK)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `when no day of the range was read the screen says not available, not loading`() = runTest {
        val failed = object : TimelineReader {
            override fun day(day: LocalDate): Flow<TimelineDay> =
                flowOf(TimelineDay(day = day, tracks = emptyList(), events = emptyList(), readFailed = true))

            override fun marks(from: LocalDate, to: LocalDate): Flow<List<DayMark>> = flowOf(emptyList())
        }
        val vm = viewModel(timeline = failed)
        vm.uiState.test {
            var state = awaitItem()
            while (state.content !is TimelineContent.Unavailable) state = awaitItem()
            assertThat(state.controls.range).isEqualTo(TimelineRange.WEEK)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `one day that was not read leaves the other days on the screen`() = runTest {
        val partial = object : TimelineReader {
            override fun day(day: LocalDate): Flow<TimelineDay> =
                if (day == TODAY.minusDays(3)) {
                    flowOf(TimelineDay(day = day, tracks = emptyList(), events = emptyList(), readFailed = true))
                } else {
                    reader.day(day)
                }

            override fun marks(from: LocalDate, to: LocalDate): Flow<List<DayMark>> = flowOf(emptyList())
        }
        val vm = viewModel(timeline = partial)
        vm.uiState.test {
            val ready = awaitReady()
            assertThat(ready.days).hasSize(7)
            assertThat(ready.rows.map { it.kind.name }).contains("INCIDENT")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a change journal that ends without a value does not hold the tracks back`() = runTest {
        val vm = viewModel(journal = journalOf(emptyFlow()))
        vm.uiState.test {
            val ready = awaitReady()
            assertThat(ready.days).hasSize(7)
            assertThat(ready.rows.map { it.kind.name }).contains("INCIDENT")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a change journal that never answers does not hold the tracks back`() = runTest {
        val vm = viewModel(journal = journalOf(flow { awaitCancellation() }))
        vm.uiState.test {
            val ready = awaitReady()
            assertThat(ready.days).hasSize(7)
            assertThat(ready.rows.map { it.kind.name }).contains("INCIDENT")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the change ticks come when the journal has read, and the change is a Phone row`() = runTest {
        val change = ChangeEntry(
            atMs = DAY_START + 3 * HOUR,
            featureId = "block_2g",
            sim = null,
            toValue = "on",
            source = ChangeSource.YOU,
            outcome = ChangeOutcome.READ_BACK,
            readbackMs = DAY_START + 3 * HOUR + 1_000L,
        )
        val late = MutableSharedFlow<List<ChangeEntry>>()
        val vm = viewModel(journal = journalOf(late))
        vm.uiState.test {
            val first = awaitReady()
            assertThat(first.days.sumOf { it.changesMs.size }).isEqualTo(0)

            late.emit(listOf(change))
            var next = awaitReady()
            while (next.days.sumOf { it.changesMs.size } == 0) next = awaitReady()
            assertThat(next.rows.map { it.kind.name }).contains("NIGHTJAR_CHANGE")
            assertThat(next.counts.all).isEqualTo(first.counts.all + 1)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `no reader on this build gives not available`() = runTest {
        val vm = viewModel(timeline = null)
        vm.uiState.test {
            var state = awaitItem()
            while (state.content !is TimelineContent.Unavailable) state = awaitItem()
            assertThat(state.window.dayCount).isEqualTo(7)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a bad, blank or future route day gives today`() {
        assertThat(parseDay(null, TODAY)).isEqualTo(TODAY)
        assertThat(parseDay("", TODAY)).isEqualTo(TODAY)
        assertThat(parseDay("not-a-date", TODAY)).isEqualTo(TODAY)
        assertThat(parseDay(TODAY.plusDays(3).toString(), TODAY)).isEqualTo(TODAY)
        assertThat(parseDay("2026-11-10", TODAY)).isEqualTo(LocalDate.of(2026, 11, 10))
    }
}

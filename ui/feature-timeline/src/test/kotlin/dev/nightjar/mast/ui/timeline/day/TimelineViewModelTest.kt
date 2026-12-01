package dev.nightjar.mast.ui.timeline.day

import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.nav.RouteRanges
import dev.nightjar.mast.core.api.read.DayMark
import dev.nightjar.mast.core.api.read.RangeDay
import dev.nightjar.mast.core.api.read.RangeSummary
import dev.nightjar.mast.core.api.read.RangeSummaryReader
import dev.nightjar.mast.core.api.read.RangeTotals
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.core.api.read.TimelineReader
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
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
    ) = TimelineViewModel(
        Optional.ofNullable(timeline),
        Optional.ofNullable(range),
        Optional.empty(),
        TimelineFixtures.clock,
        dispatcher,
    )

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
            val ready = awaitReady()
            assertThat(ready.days).hasSize(7)
            assertThat(ready.tiles.first { it.kind == TileKind.INCIDENTS }.value).isEqualTo(3L)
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

            vm.selectFilter(TimelineFilter.CELLS)
            var state = awaitItem()
            while (state.controls.filter != TimelineFilter.CELLS) state = awaitItem()
            val ready = state.content as TimelineContent.Ready
            assertThat(ready.rows.map { it.kind.name }).containsExactly("TOWER_CHANGE")
            assertThat(requested.size).isEqualTo(reads)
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

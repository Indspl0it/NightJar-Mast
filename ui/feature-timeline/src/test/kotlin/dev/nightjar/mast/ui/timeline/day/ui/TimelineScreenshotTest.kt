package dev.nightjar.mast.ui.timeline.day.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.DAY_START
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.HOUR
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.MINUTE
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.NOW
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.SIM0
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.SIM1
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.TODAY
import dev.nightjar.mast.ui.timeline.day.vm.LoadedRange
import dev.nightjar.mast.ui.timeline.day.vm.TimelineContent
import dev.nightjar.mast.ui.timeline.day.vm.TimelineControls
import dev.nightjar.mast.ui.timeline.day.vm.TimelineFilter
import dev.nightjar.mast.ui.timeline.day.vm.TimelineRange
import dev.nightjar.mast.ui.timeline.day.vm.TimelineScope
import dev.nightjar.mast.ui.timeline.day.vm.TimelineUiState
import dev.nightjar.mast.ui.timeline.day.vm.buildReady
import dev.nightjar.mast.ui.timeline.day.vm.windowOf
import nightjar.contract.v1.NetType
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.ZoneOffset

/**
 * Goldens of the timeline tab: loading, not available, a day with events, an empty day,
 * the 7 days, the month, an empty filter and a narrowed scope. Each is in the shared matrix (dark and light).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h2000dp-xxhdpi")
class TimelineScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private val busyDay = TimelineFixtures.day(
        tracks = listOf(
            TimelineFixtures.track(
                SIM0,
                "Test Net",
                Triple(DAY_START, DAY_START + 841 * MINUTE, NetType.NET_TYPE_LTE),
                Triple(DAY_START + 841 * MINUTE, DAY_START + 845 * MINUTE, NetType.NET_TYPE_GSM),
                Triple(DAY_START + 845 * MINUTE, NOW, NetType.NET_TYPE_LTE),
            ).copy(
                notEncrypted = listOf(TimeSpan(DAY_START + 841 * MINUTE, DAY_START + 845 * MINUTE)),
                encryptionSeen = true,
            ),
            TimelineFixtures.fourG(SIM1, "Second Net"),
        ),
        events = listOf(
            TimelineFixtures.incident(DAY_START + 842 * MINUTE, 1, Verdict.LIKELY_ATTACK, blocked = true),
            TimelineFixtures.incident(DAY_START + 843 * MINUTE, 1, Verdict.LIKELY_ATTACK, blocked = true),
            TimelineFixtures.incident(DAY_START + 700 * MINUTE, 2, Verdict.WORTH_A_LOOK, IncidentType.LOCATION_REQUESTED, SIM1),
            TimelineFixtures.networkChange(DAY_START + 845 * MINUTE, NetType.NET_TYPE_GSM, NetType.NET_TYPE_LTE),
            TimelineFixtures.cellChange(DAY_START + 841 * MINUTE, TimelineFixtures.newCell),
            TimelineFixtures.nightJarChange(DAY_START + 120 * MINUTE),
            TimelineFixtures.arrival(DAY_START + 30 * MINUTE),
        ),
    )

    private fun stateOf(
        days: List<TimelineDay>,
        range: TimelineRange = TimelineRange.DAY,
        filter: TimelineFilter = TimelineFilter.ALL,
        scope: TimelineScope = TimelineScope.NONE,
        installed: java.time.LocalDate? = null,
    ): TimelineUiState {
        val window = windowOf(range, TODAY, TODAY)
        val controls = TimelineControls(range, TODAY, filter, scope)
        val ready = buildReady(window, controls, LoadedRange(days, null, installedDay = installed), ZoneOffset.UTC, NOW, TODAY)
        return TimelineUiState(controls, window, ready)
    }

    private fun lacking(range: TimelineRange, content: TimelineContent): TimelineUiState {
        val window = windowOf(range, TODAY, TODAY)
        return TimelineUiState(TimelineControls(range, TODAY), window, content)
    }

    private fun weekDays() = (6L downTo 0L).map { back ->
        val day = TODAY.minusDays(back)
        val start = TimelineFixtures.startOf(day)
        TimelineFixtures.day(
            day = day,
            tracks = listOf(TimelineFixtures.fourG(SIM0, "Test Net", start, if (back == 0L) NOW else start + 24 * HOUR)),
            events = if (back == 2L) {
                listOf(TimelineFixtures.incident(start + 5 * HOUR, 7, Verdict.LIKELY_ATTACK))
            } else {
                emptyList()
            },
        )
    }

    private fun golden(name: String, state: TimelineUiState) =
        screenshots.njScreenshot(name, height = 2000.dp) { Screen(state) }

    @Composable
    private fun Screen(state: TimelineUiState) = TimelineScreen(state, TimelineActions())

    @Test
    fun loading() = golden("timeline_loading", lacking(TimelineRange.DAY, TimelineContent.Loading))

    @Test
    fun unavailable() = golden("timeline_unavailable", lacking(TimelineRange.WEEK, TimelineContent.Unavailable))

    @Test
    fun day() = golden("timeline_day", stateOf(listOf(busyDay)))

    @Test
    fun emptyDay() = golden("timeline_empty", stateOf(listOf(TimelineFixtures.day())))

    /** Mockup "timeline empty": incidents filter, both SIMs watched all day, encrypted, no new cell. */
    @Test
    fun emptyDayEncrypted() = golden(
        "timeline_empty_encrypted",
        stateOf(
            listOf(
                TimelineFixtures.day(
                    tracks = listOf(
                        TimelineFixtures.fourG(SIM0, "Test Net").copy(encryptionSeen = true),
                        TimelineFixtures.fourG(SIM1, "Second Net").copy(encryptionSeen = true),
                    ),
                ),
            ),
            filter = TimelineFilter.INCIDENTS,
        ),
    )

    @Test
    fun week() = golden("timeline_week", stateOf(weekDays(), TimelineRange.WEEK))

    @Test
    fun weekWithDaysBeforeInstall() = golden(
        "timeline_week_not_installed",
        stateOf(weekDays(), TimelineRange.WEEK, installed = TODAY.minusDays(2)),
    )

    @Test
    fun month() = golden("timeline_month", stateOf(weekDays(), TimelineRange.MONTH))

    @Test
    fun emptyFilter() = golden("timeline_filter_empty", stateOf(listOf(busyDay), filter = TimelineFilter.CHANGES))

    @Test
    fun narrowedScope() =
        golden("timeline_scope", stateOf(listOf(busyDay), scope = TimelineScope(simSlot = 1)))
}

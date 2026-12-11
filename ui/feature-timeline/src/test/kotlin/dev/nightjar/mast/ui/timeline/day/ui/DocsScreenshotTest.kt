package dev.nightjar.mast.ui.timeline.day.ui

import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.test.njDocsScreenshot
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.DAY_START
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.HOUR
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.MINUTE
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.NOW
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.SIM0
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.SIM1
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.TODAY
import dev.nightjar.mast.ui.timeline.day.vm.LoadedRange
import dev.nightjar.mast.ui.timeline.day.vm.TimelineControls
import dev.nightjar.mast.ui.timeline.day.vm.TimelineFilter
import dev.nightjar.mast.ui.timeline.day.vm.TimelineRange
import dev.nightjar.mast.ui.timeline.day.vm.TimelineScope
import dev.nightjar.mast.ui.timeline.day.vm.TimelineUiState
import dev.nightjar.mast.ui.timeline.day.vm.buildReady
import dev.nightjar.mast.ui.timeline.day.vm.windowOf
import java.time.ZoneOffset
import nightjar.contract.v1.NetType
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The images of the documentation website for the Timeline tab: one phone screen each, in the dark theme,
 * through the shared harness. The data is fake and fixed: the test network 001-01 and made-up carriers.
 *
 * Plain test and verify runs skip this class. The record task with a filter on this class writes the images
 * to `build/outputs/docs-screens/`.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], qualifiers = DesignFixtures.QUALIFIERS)
class DocsScreenshotTest {
    @get:Rule
    val screenshots = NjScreenshotRule()

    private val busyDay = TimelineFixtures.day(
        tracks = listOf(
            TimelineFixtures.track(
                SIM0,
                CARRIER_1,
                Triple(DAY_START, DAY_START + 841 * MINUTE, NetType.NET_TYPE_LTE),
                Triple(DAY_START + 841 * MINUTE, DAY_START + 845 * MINUTE, NetType.NET_TYPE_GSM),
                Triple(DAY_START + 845 * MINUTE, NOW, NetType.NET_TYPE_LTE),
            ).copy(
                notEncrypted = listOf(TimeSpan(DAY_START + 841 * MINUTE, DAY_START + 845 * MINUTE)),
                encryptionSeen = true,
            ),
            TimelineFixtures.fourG(SIM1, CARRIER_2),
        ),
        events = listOf(
            TimelineFixtures.incident(DAY_START + 842 * MINUTE, 1, Verdict.LIKELY_ATTACK, blocked = true),
            TimelineFixtures.incident(
                DAY_START + 700 * MINUTE,
                2,
                Verdict.WORTH_A_LOOK,
                IncidentType.LOCATION_REQUESTED,
                SIM1,
            ),
            // An Info row: in the list under All, but never in the Alerts tile, the Alerts chip or the day mark.
            TimelineFixtures.incident(DAY_START + 390 * MINUTE, 3, Verdict.INFO, IncidentType.SIM_ID_REQUESTED, SIM0),
            TimelineFixtures.networkChange(DAY_START + 845 * MINUTE, NetType.NET_TYPE_GSM, NetType.NET_TYPE_LTE),
            TimelineFixtures.cellChange(DAY_START + 841 * MINUTE, TimelineFixtures.newCell),
            TimelineFixtures.nightJarChange(DAY_START + 120 * MINUTE),
        ),
    )

    private fun weekDays(): List<TimelineDay> = (6L downTo 0L).map { back ->
        val day = TODAY.minusDays(back)
        val start = TimelineFixtures.startOf(day)
        TimelineFixtures.day(
            day = day,
            tracks = listOf(
                TimelineFixtures.fourG(SIM0, CARRIER_1, start, if (back == 0L) NOW else start + 24 * HOUR),
            ),
            events = if (back == 2L) {
                listOf(TimelineFixtures.incident(start + 5 * HOUR, 7, Verdict.LIKELY_ATTACK))
            } else {
                emptyList()
            },
        )
    }

    private fun stateOf(
        days: List<TimelineDay>,
        range: TimelineRange = TimelineRange.DAY,
        filter: TimelineFilter = TimelineFilter.ALL,
    ): TimelineUiState {
        val window = windowOf(range, TODAY, TODAY)
        val controls = TimelineControls(range, TODAY, filter, TimelineScope.NONE)
        val loaded = LoadedRange(days, null, installedDay = null)
        val ready = buildReady(window, controls, loaded, ZoneOffset.UTC, NOW, TODAY)
        return TimelineUiState(controls, window, ready)
    }

    private fun shot(name: String, state: TimelineUiState) =
        screenshots.njDocsScreenshot(name) { TimelineScreen(state, TimelineActions()) }

    @Test
    fun day() = shot("timeline-day", stateOf(listOf(busyDay)))

    @Test
    fun week() = shot("timeline-week", stateOf(weekDays(), TimelineRange.WEEK))

    @Test
    fun month() = shot("timeline-month", stateOf(weekDays(), TimelineRange.MONTH))

    @Test
    fun emptyDay() = shot(
        "timeline-empty",
        stateOf(
            listOf(
                TimelineFixtures.day(
                    tracks = listOf(
                        TimelineFixtures.fourG(SIM0, CARRIER_1).copy(encryptionSeen = true),
                        TimelineFixtures.fourG(SIM1, CARRIER_2).copy(encryptionSeen = true),
                    ),
                ),
            ),
            filter = TimelineFilter.INCIDENTS,
        ),
    )

    private companion object {
        const val CARRIER_1 = "Test Net"
        const val CARRIER_2 = "Test Net 2"
    }
}

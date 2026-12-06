package dev.nightjar.mast.ui.timeline.day.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.core.api.model.detection.IncidentCategory
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.InfoFold
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineDay
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.test.DesignFixtures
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
        category: IncidentCategory? = null,
        folds: List<InfoFold>? = null,
    ): TimelineUiState {
        val window = windowOf(range, TODAY, TODAY)
        val controls = TimelineControls(range, TODAY, filter, scope, category)
        val loaded = LoadedRange(days, null, installedDay = installed, infoFolds = folds)
        val ready = buildReady(window, controls, loaded, ZoneOffset.UTC, NOW, TODAY)
        return TimelineUiState(controls, window, ready)
    }

    private fun fold(
        type: IncidentType,
        day: java.time.LocalDate = TODAY,
        count: Int = 1,
        sims: Set<SimSlot> = setOf(SIM0),
        atMinute: Long = 9 * 60 + 12,
        untilMinute: Long = atMinute,
        ids: List<Long> = emptyList(),
    ) = InfoFold(
        day = day,
        type = type,
        sims = sims,
        count = count,
        firstMs = TimelineFixtures.startOf(day) + atMinute * MINUTE,
        lastMs = TimelineFixtures.startOf(day) + untilMinute * MINUTE,
        incidentIds = ids.map { IncidentId(it) },
    )

    /** Info rows of several types on today and the day before, as the store folds them. */
    private val infoFolds = listOf(
        fold(IncidentType.SIM_ID_REQUESTED, count = 14, atMinute = 9 * 60 + 12, untilMinute = 17 * 60 + 40),
        fold(IncidentType.LOCATION_REQUESTED, count = 3, sims = setOf(SIM0, SIM1), atMinute = 11 * 60, untilMinute = 11 * 60 + 25),
        fold(IncidentType.SIM_COMMAND, sims = setOf(SimSlot.DEVICE), atMinute = 6 * 60 + 30, ids = listOf(21)),
        fold(IncidentType.NETWORK_DOWNGRADED, day = TODAY.minusDays(1), count = 6, atMinute = 8 * 60, untilMinute = 19 * 60 + 5),
    )

    /** A week with alerts and Info rows in every one of the seven categories. */
    private fun categoryDays(phoneAlert: Boolean = true) = (6L downTo 0L).map { back ->
        val day = TODAY.minusDays(back)
        val start = TimelineFixtures.startOf(day)
        val alerts = when (back) {
            0L -> listOf(
                TimelineFixtures.incident(start + 5 * HOUR, 31, Verdict.LIKELY_ATTACK, IncidentType.ENCRYPTION_OFF),
                TimelineFixtures.incident(start + 7 * HOUR, 32, Verdict.WORTH_A_LOOK, IncidentType.SIM_ID_REQUESTED),
            )
            1L -> listOf(TimelineFixtures.incident(start + 4 * HOUR, 33, Verdict.WORTH_A_LOOK, IncidentType.UNTRUSTED_TOWER))
            2L -> listOf(TimelineFixtures.incident(start + 6 * HOUR, 34, Verdict.WORTH_A_LOOK, IncidentType.SERVICE_DROPPED))
            3L -> if (phoneAlert) {
                listOf(TimelineFixtures.incident(start + 3 * HOUR, 35, Verdict.WORTH_A_LOOK, IncidentType.MODEM_CRASHED))
            } else {
                emptyList()
            }
            else -> emptyList()
        }
        TimelineFixtures.day(
            day = day,
            tracks = listOf(TimelineFixtures.fourG(SIM0, "Test Net", start, if (back == 0L) NOW else start + 24 * HOUR)),
            events = alerts,
        )
    }

    /** Info rows of all categories over the week: the store folds. */
    private fun categoryFolds() = listOf(
        fold(IncidentType.SIM_ID_REQUESTED, count = 14, atMinute = 9 * 60 + 12, untilMinute = 17 * 60 + 40),
        fold(IncidentType.LOCATION_REQUESTED, count = 3, atMinute = 11 * 60, untilMinute = 11 * 60 + 25),
        fold(IncidentType.SIM_COMMAND, day = TODAY.minusDays(1), count = 2, atMinute = 10 * 60, untilMinute = 10 * 60 + 40),
        fold(IncidentType.NETWORK_DOWNGRADED, day = TODAY.minusDays(2), count = 6, atMinute = 8 * 60, untilMinute = 19 * 60),
        fold(IncidentType.FORWARDING_CHANGED, day = TODAY.minusDays(3), sims = setOf(SIM1), atMinute = 15 * 60),
        fold(IncidentType.DEVICE_INTEGRITY, day = TODAY.minusDays(4), sims = setOf(SimSlot.DEVICE), atMinute = 12 * 60),
        fold(IncidentType.UNTRUSTED_TOWER, day = TODAY.minusDays(5), count = 4, atMinute = 2 * 60, untilMinute = 3 * 60 + 15),
    )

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

    private fun golden(name: String, state: TimelineUiState, width: Dp = DesignFixtures.SCREEN.width) =
        screenshots.njScreenshot(name, width = width, height = 2000.dp) { Screen(state) }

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

    /** A chip without a row on a busy day: the lanes and the charts hold cell, network and NightJar changes, the list holds none. */
    @Test
    fun emptyFilter() = golden(
        "timeline_filter_empty",
        stateOf(listOf(busyDay), category = IncidentCategory.PHONE, folds = emptyList()),
    )

    @Test
    fun narrowedScope() =
        golden("timeline_scope", stateOf(listOf(busyDay), scope = TimelineScope(simSlot = 1)))

    // ---- Alert and Info layers, category chips ----

    /** Info rows only, no alert: the Info rows list under the day, with count and time span. */
    @Test
    fun onlyInfo() = golden(
        "timeline_info_only",
        stateOf(listOf(TimelineFixtures.day()), folds = infoFolds.filter { it.day == TODAY }),
    )

    /** Alerts only, no Info row: the Info count of every category is 0. */
    @Test
    fun onlyAlerts() = golden(
        "timeline_alerts_only",
        stateOf(
            listOf(
                TimelineFixtures.day(
                    events = listOf(
                        TimelineFixtures.incident(DAY_START + 842 * MINUTE, 1, Verdict.LIKELY_ATTACK, blocked = true),
                        TimelineFixtures.incident(
                            DAY_START + 700 * MINUTE, 2, Verdict.WORTH_A_LOOK, IncidentType.LOCATION_REQUESTED, SIM1,
                        ),
                    ),
                ),
            ),
            folds = emptyList(),
        ),
    )

    /** One chip per category with a count, Info rows folded under each day of the 7 days. */
    @Test
    fun manyCategories() = golden(
        "timeline_categories_many",
        stateOf(categoryDays(), TimelineRange.WEEK, folds = categoryFolds()),
    )

    /** The same on a small phone: the chips wrap and no label is cut. */
    @Test
    @Config(sdk = [34], qualifiers = "en-rGB-w360dp-h2000dp-xxhdpi")
    fun manyCategoriesSmallPhone() = golden(
        "timeline_categories_many_small",
        stateOf(categoryDays(), TimelineRange.WEEK, folds = categoryFolds()),
        DesignFixtures.SMALL_PHONE.width,
    )

    /** The same on a tablet: more chips on a line. */
    @Test
    @Config(sdk = [34], qualifiers = "en-rGB-w840dp-h2000dp-xxhdpi")
    fun manyCategoriesTablet() = golden(
        "timeline_categories_many_tablet",
        stateOf(categoryDays(), TimelineRange.WEEK, folds = categoryFolds()),
        DesignFixtures.TABLET.width,
    )

    /** One category chip selected: its alert rows and its Info rows. */
    @Test
    fun categorySelected() = golden(
        "timeline_category_selected",
        stateOf(
            categoryDays(),
            TimelineRange.WEEK,
            category = IncidentCategory.IDENTITY,
            folds = categoryFolds(),
        ),
    )

    /** A category without a row: the empty card names the category and offers all rows. */
    @Test
    fun categoryEmpty() = golden(
        "timeline_category_empty",
        stateOf(
            categoryDays(phoneAlert = false),
            TimelineRange.WEEK,
            category = IncidentCategory.PHONE,
            folds = categoryFolds().filter { it.type != IncidentType.DEVICE_INTEGRITY },
        ),
    )

    /** The 30 days list: Info rows show the date at the end and the time span in the sub-line. */
    @Test
    fun monthWithInfo() = golden(
        "timeline_month_info",
        stateOf(categoryDays(), TimelineRange.MONTH, folds = categoryFolds()),
    )

    /** The store gave no Info rows and the day reads hold none: chips show 0, the list is empty. */
    @Test
    fun emptyWithChips() = golden(
        "timeline_empty_chips",
        stateOf(listOf(TimelineFixtures.day()), folds = emptyList()),
    )
}

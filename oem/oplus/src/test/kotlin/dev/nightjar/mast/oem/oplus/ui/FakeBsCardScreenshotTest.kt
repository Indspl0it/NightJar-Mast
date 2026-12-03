package dev.nightjar.mast.oem.oplus.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.oem.oplus.fakebs.FAKE_BS_MAX_DRAWN_ROWS
import dev.nightjar.mast.oem.oplus.fakebs.FakeBsAction
import dev.nightjar.mast.oem.oplus.fakebs.FakeBsEntry
import dev.nightjar.mast.oem.oplus.fakebs.FakeBsListState
import dev.nightjar.mast.oem.oplus.fakebs.LiveEntries
import dev.nightjar.mast.oem.oplus.fakebs.toCardModel
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import java.time.Instant
import java.time.ZoneId
import nightjar.contract.v1.NetType
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the Health card "Fake cells", one per state, in the shared matrix (dark and light).
 * The states are synthetic: a fixed clock, a fixed zone and the synthetic test network 001-01.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class FakeBsCardScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private val zone = ZoneId.of("UTC")
    private val now = Instant.parse("2026-12-01T14:05:00Z").toEpochMilli()
    private val hour = 60L * 60 * 1000
    private val day = 24 * hour

    private fun entry(id: Long, atMs: Long, sim: Int?, net: NetType, key: String?, arfcn: Int?, pci: Int? = null) =
        FakeBsEntry(id, atMs, sim?.let(::SimSlot), net, key, arfcn, bsic = null, action = FakeBsAction.BLOCKED_BY_PHONE, pci = pci)

    private val four = listOf(
        entry(4, now - 5 * 60_000, 0, NetType.NET_TYPE_GSM, "gsm:001-01:1:50117", 62),
        entry(3, now - 7 * 60_000, 0, NetType.NET_TYPE_GSM, "gsm:001-01:1:50117", 62),
        entry(2, now - 12 * day, 1, NetType.NET_TYPE_LTE, "lte:001-01:1:61002", 1_300, pci = 312),
        entry(1, now - 23 * day, 0, NetType.NET_TYPE_GSM, "gsm:001-01:1:40981", 17),
    )

    private fun many(count: Int) = List(count) { index ->
        entry(
            (count - index).toLong(),
            now - index * 3 * hour,
            index % 2,
            if (index % 3 == 0) NetType.NET_TYPE_LTE else NetType.NET_TYPE_GSM,
            "gsm:001-01:1:${50_000 + index}",
            60 + index,
        )
    }

    private fun ready(
        entries: List<FakeBsEntry>,
        live: LiveEntries = LiveEntries.AVAILABLE,
        unreadable: Int = 0,
        truncated: Boolean = false,
    ) = FakeBsCardUi.Ready(
        FakeBsListState(entries, live, unreadable, truncated).toCardModel(now, zone),
        now,
        zone,
    )

    private fun golden(
        name: String,
        ui: FakeBsCardUi,
        expanded: Boolean = true,
        showAll: Boolean = false,
    ) = screenshots.njScreenshot(name, height = null) {
        Frame {
            FakeBsCard(
                ui = ui,
                expanded = expanded,
                onExpandedChange = {},
                showAll = showAll,
                onShowAllChange = {},
                onReadAgain = {},
            )
        }
    }

    @Composable
    private fun Frame(content: @Composable () -> Unit) {
        Column(modifier = Modifier.padding(NjMastTheme.spacing.screenSide)) { content() }
    }

    @Test
    fun closed() = golden("fake_cells_closed", ready(four), expanded = false)

    @Test
    fun open() = golden("fake_cells_open", ready(four))

    @Test
    fun openWithNoReports() = golden("fake_cells_empty", ready(emptyList()))

    @Test
    fun openWithNoReportsAndNoLsposed() =
        golden("fake_cells_empty_no_lsposed", ready(emptyList(), live = LiveEntries.NEEDS_LSPOSED))

    @Test
    fun openWithLsposedNotKnown() =
        golden("fake_cells_lsposed_not_known", ready(four, live = LiveEntries.UNKNOWN))

    @Test
    fun openWithFirstReportsOfMany() = golden("fake_cells_many", ready(many(12)))

    @Test
    fun openWithAllReports() = golden("fake_cells_many_all", ready(many(12)), showAll = true)

    @Test
    fun openWithMoreReportsThanDrawn() = golden(
        "fake_cells_not_drawn",
        ready(many(FAKE_BS_MAX_DRAWN_ROWS + 10), unreadable = 2, truncated = true),
        showAll = true,
    )

    @Test
    fun openWithUnreadableReports() = golden("fake_cells_unreadable", ready(four, unreadable = 1))

    @Test
    fun openWhileReading() = golden("fake_cells_reading", FakeBsCardUi.Loading)

    @Test
    fun openAfterFailedRead() = golden("fake_cells_failed", FakeBsCardUi.Failed)
}

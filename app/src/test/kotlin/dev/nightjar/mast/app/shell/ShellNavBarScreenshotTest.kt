package dev.nightjar.mast.app.shell

import android.app.Application
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the five-tab bar and of the whole shell on a phone, each in the shared matrix (dark and
 * light). Compare `shell_navbar_timeline` in dark with the tab bar of the redesign mockups (Timeline
 * selected, badge 2): `navBg` with the 1 dp `navBorder` line, the `primaryContainer` pill, the
 * `primary` badge. The strip states show the one-line monitoring strip under the status bar of a tab
 * other than Status; the first run state has no bar.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], application = Application::class, qualifiers = DesignFixtures.QUALIFIERS)
class ShellNavBarScreenshotTest {

    @get:Rule
    val screenshots = NjScreenshotRule()

    private fun bar(name: String, tab: ShellTab?, unread: Int?) = screenshots.njScreenshot(name, height = null) {
        ShellNavBar(selectedTab = tab, unread = unread, onSelectTab = {})
    }

    private fun shell(
        name: String,
        tab: ShellTab?,
        atRoot: Boolean = true,
        monitoring: MonitoringState? = MonitoringState.LIVE,
    ) = screenshots.njScreenshot(name) { ShellFixture(tab, atRoot = atRoot, monitoring = monitoring) }

    @Test
    fun timelineSelectedWithBadge() = bar("shell_navbar_timeline", ShellTab.TIMELINE, unread = 2)

    @Test
    fun statusSelectedNoBadge() = bar("shell_navbar_status", ShellTab.STATUS, unread = 0)

    @Test
    fun badgeOverflow() = bar("shell_navbar_badge_overflow", ShellTab.MAP, unread = 140)

    @Test
    fun protectSelectedWithBadge() = bar("shell_navbar_protect", ShellTab.PROTECT, unread = 2)

    @Test
    fun researchSelected() = bar("shell_navbar_research", ShellTab.RESEARCH, unread = 2)

    @Test
    fun noTabSelected() = bar("shell_navbar_none", null, unread = null)

    @Test
    fun wholeShellOnATab() = shell("shell_status", ShellTab.STATUS)

    @Test
    fun detailScreenOverATabKeepsTheBar() = shell("shell_detail_over_timeline", ShellTab.TIMELINE, atRoot = false)

    @Test
    fun firstRunHasNoBar() = shell("shell_first_run", null)

    @Test
    fun stripWhenMonitoringSeesPart() = shell("shell_strip_limited", ShellTab.TIMELINE, monitoring = MonitoringState.DEGRADED)

    @Test
    fun stripWhileMonitoringStarts() = shell("shell_strip_starting", ShellTab.PROTECT, monitoring = MonitoringState.STARTING)

    @Test
    fun stripOnADetailScreen() = shell(
        "shell_strip_detail",
        ShellTab.TIMELINE,
        atRoot = false,
        monitoring = MonitoringState.DEGRADED,
    )

    @Test
    fun noStripOnStatus() = shell("shell_status_not_live", ShellTab.STATUS, monitoring = MonitoringState.DEGRADED)
}

/** The shell with fixed content, for the golden tests of every size (phone, small phone, tablet). */
@Composable
internal fun ShellFixture(
    tab: ShellTab?,
    atRoot: Boolean = true,
    unread: Int? = 2,
    monitoring: MonitoringState? = MonitoringState.LIVE,
) {
    ShellChrome(
        selectedTab = tab,
        atRoot = atRoot,
        unread = unread,
        monitoring = monitoring,
        snackbarHostState = remember { SnackbarHostState() },
        onSelectTab = {},
    ) { Text(tab?.name ?: "First run", color = NjMastTheme.colors.text1) }
}

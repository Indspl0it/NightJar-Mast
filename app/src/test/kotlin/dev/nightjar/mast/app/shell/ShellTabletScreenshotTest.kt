package dev.nightjar.mast.app.shell

import android.app.Application
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the shell on a tablet (840 dp wide): the rail on the start side with the five tabs, the
 * unread badge on Timeline, the strip beside the rail, and a detail screen over a tab. Dark and light.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], application = Application::class, qualifiers = DesignFixtures.TABLET_QUALIFIERS)
class ShellTabletScreenshotTest {

    @get:Rule
    val screenshots = NjScreenshotRule()

    private fun shell(
        name: String,
        tab: ShellTab?,
        atRoot: Boolean = true,
        monitoring: MonitoringState? = MonitoringState.LIVE,
    ) = screenshots.njScreenshot(
        name,
        width = DesignFixtures.TABLET.width,
        height = DesignFixtures.TABLET.height,
    ) { ShellFixture(tab, atRoot = atRoot, monitoring = monitoring) }

    @Test
    fun railOnStatus() = shell("shell_tablet_status", ShellTab.STATUS)

    @Test
    fun railOnMapWithStrip() = shell("shell_tablet_strip", ShellTab.MAP, monitoring = MonitoringState.DEGRADED)

    @Test
    fun railKeepsTheTabOnADetailScreen() = shell("shell_tablet_detail", ShellTab.TIMELINE, atRoot = false)

    @Test
    fun firstRunHasNoRail() = shell("shell_tablet_first_run", null)
}

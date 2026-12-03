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
 * Goldens of the shell on a small phone (360 dp wide): five tabs in the bar, the longest strip text
 * that wraps, and a detail screen over a tab. Dark and light.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], application = Application::class, qualifiers = DesignFixtures.SMALL_PHONE_QUALIFIERS)
class ShellSmallPhoneScreenshotTest {

    @get:Rule
    val screenshots = NjScreenshotRule()

    private fun shell(
        name: String,
        tab: ShellTab?,
        atRoot: Boolean = true,
        monitoring: MonitoringState? = MonitoringState.LIVE,
    ) = screenshots.njScreenshot(
        name,
        width = DesignFixtures.SMALL_PHONE.width,
        height = DesignFixtures.SMALL_PHONE.height,
    ) { ShellFixture(tab, atRoot = atRoot, monitoring = monitoring) }

    @Test
    fun statusTab() = shell("shell_small_status", ShellTab.STATUS)

    @Test
    fun timelineWithStripOverADetailScreen() = shell(
        "shell_small_strip_detail",
        ShellTab.TIMELINE,
        atRoot = false,
        monitoring = MonitoringState.STARTING,
    )
}

package dev.nightjar.mast.ui.design.component.sheet

import dev.nightjar.mast.ui.design.test.DesignFixtures
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the shield, lockdown and export sheets on a 390 x 844 dp screen, the design frame size, in the
 * shared matrix (dark and light). Reviewers compare the dark goldens with the sheet part of the design Shield,
 * Lockdown and Export reference renders.
 *
 * Recorded differences from the mockups: the lockdown "Keeps working" heading and its ticks are neutral (the mockups draw
 * them in the ok hue), so the sheet adds no severity mark to the incident screen under it. The shield sheet
 * goldens use a text stand-in for the network ladder chart, which another component draws.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], qualifiers = DesignFixtures.QUALIFIERS)
class SheetScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    @Test
    fun lockdownSheet() = screenshots.njScreenshot("sheet_lockdown") { GoldenLockdownSheet() }

    @Test
    fun exportSheet() = screenshots.njScreenshot("sheet_export") { GoldenExportSheet() }

    @Test
    fun exportSheetNoFormat() = screenshots.njScreenshot("sheet_export_no_format") {
        GoldenExportSheet(format = null, maskIdentifiers = false, sizeLine = null)
    }
}

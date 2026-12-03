package dev.nightjar.mast.ui.design.component.protect

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Gallery of the protect, map and evidence components, dark and light. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1600dp-xxhdpi")
class ProtectNewScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    @Test
    fun allowedRadioMatrix() = shot("protect_allowed_matrix") { GoldenAllowedMatrix() }

    @Test
    fun appliedChangesAndChangeLog() = shot("protect_applied_and_log") { GoldenAppliedAndLog() }

    @Test
    fun pinsAndMapParts() = shot("map_pins_sheet") { GoldenPinsAndSheet() }

    @Test
    fun incidentChainEventRowsAndLegend() = shot("evidence_chain_events_legend") { GoldenChainEventsLegend() }

    @Test
    fun shieldSettingSheet() = screenshots.njScreenshot("sheet_shield_setting") { GoldenShieldSettingSheet() }

    @Test
    fun shieldSettingSheetNotOnThisPhone() =
        screenshots.njScreenshot("sheet_shield_setting_not_on_phone") { GoldenShieldSettingSheetNotOnThisPhone() }

    @Test
    fun shieldSettingSheetFailed() =
        screenshots.njScreenshot("sheet_shield_setting_failed") { GoldenShieldSettingSheetFailed() }

    private fun shot(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = null) {
            Box(Modifier.padding(NjMastTheme.spacing.screenSide)) { content() }
        }
}

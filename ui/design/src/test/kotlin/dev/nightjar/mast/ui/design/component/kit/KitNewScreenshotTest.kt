package dev.nightjar.mast.ui.design.component.kit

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

/** Gallery of the new kit components, dark and light. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1600dp-xxhdpi")
class KitNewScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    @Test
    fun headerCards() = shot("kit_header_cards") { GoldenHeaderCards() }

    @Test
    fun bannerLimitAndEmptyLines() = shot("kit_banner_limit_empty") { GoldenBannerLimitEmpty() }

    @Test
    fun tileGrid() = shot("kit_tile_grid") { GoldenTileGrid() }

    @Test
    fun keyValueCodeBoxAndFields() = shot("kit_key_value_code_field") { GoldenKeyValueCodeField() }

    @Test
    fun stepper() = shot("kit_stepper") { GoldenStepper() }

    @Test
    fun statusRows() = shot("kit_status_rows") { GoldenStatusRows() }

    @Test
    fun buttonsGroupsAndRail() = shot("kit_buttons_group_rail") { GoldenNavRailAndButtons() }

    private fun shot(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = null) {
            Box(Modifier.padding(NjMastTheme.spacing.screenSide)) { content() }
        }
}

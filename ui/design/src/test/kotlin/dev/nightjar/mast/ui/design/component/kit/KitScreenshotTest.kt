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

/**
 * Goldens of every kit primitive at the 390 dp design width in the shared matrix (dark and light). Reviewers
 * compare the dark goldens with the matching element crops of the design reference renders (row, chip,
 * segmented, switch, button, sheet).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1600dp-xxhdpi")
class KitScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    @Test
    fun topBar() = shot("kit_top_bar") { GoldenTopBars() }

    @Test
    fun navBar() = shot("kit_nav_bar") { GoldenNavBar() }

    @Test
    fun rowsInAGroupedList() = shot("kit_rows") { GoldenRows() }

    @Test
    fun sectionAndCards() = shot("kit_section_card") { GoldenSectionAndCard() }

    @Test
    fun segmentedAndChips() = shot("kit_segmented_chips") { GoldenSegmentedAndChips() }

    @Test
    fun tagsAndNetworkChips() = shot("kit_tags") { GoldenTags() }

    @Test
    fun buttonsAndSwitches() = shot("kit_buttons_switches") { GoldenButtonsAndSwitches() }

    @Test
    fun disclosureClosed() = shot("kit_disclosure_closed") { GoldenDisclosure(expanded = false) }

    @Test
    fun disclosureOpen() = shot("kit_disclosure_open") { GoldenDisclosure(expanded = true) }

    @Test
    fun sheet() = shot("kit_sheet") { GoldenSheet() }

    @Test
    fun dataPrimitives() = shot("kit_data") { GoldenData() }

    @Test
    fun snackbarWithAction() = shot("kit_snackbar") { GoldenSnackbar() }

    private fun shot(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = null) {
            Box(Modifier.padding(NjMastTheme.spacing.screenSide)) { content() }
        }
}

package dev.nightjar.mast.ui.design.test

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import dev.nightjar.mast.ui.design.component.kit.NjButton
import dev.nightjar.mast.ui.design.component.kit.NjCard
import dev.nightjar.mast.ui.design.component.kit.NjRow
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The sample golden of the harness: a kit card with a row and a button, recorded in the dark and
 * the light theme.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [DesignFixtures.SDK], qualifiers = DesignFixtures.QUALIFIERS)
class HarnessScreenshotTest {

    @get:Rule
    val screenshots = NjScreenshotRule()

    @Test
    fun sampleComponentAcrossTheMatrix() = screenshots.njScreenshot("harness", height = null) {
        Column(
            modifier = Modifier.padding(NjMastTheme.spacing.screenSide),
            verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m),
        ) {
            NjCard(flush = true) {
                NjRow(title = "Cell history", sub = "Seen 3 times this week", showChevron = true, onClick = {})
            }
            NjButton(text = "Open the incident", onClick = {})
        }
    }
}

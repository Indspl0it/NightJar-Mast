package dev.nightjar.mast.research.unlock

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the write conditions panel. No mockup shows it, so the panel uses the kit parts of the design
 * Research screens (card, rows, buttons). Each golden is in the shared matrix (dark and light).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h1400dp-xxhdpi")
class WriteReadinessScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = null) { Box(Modifier.padding(16.dp)) { content() } }

    private fun state(inputs: UnlockInputs) =
        WriteReadinessUiState(loading = false, checks = UnlockRules.evaluate(inputs))

    private val allMet = UnlockInputs(researchMode = true)

    @Test
    fun ready() = golden("research_unlock_ready") {
        WriteReadinessPanel(state(allMet))
    }

    @Test
    fun loading() = golden("research_unlock_loading") {
        WriteReadinessPanel(WriteReadinessUiState())
    }

    @Test
    fun blockedByResearchMode() = golden("research_unlock_research_off") {
        WriteReadinessPanel(state(allMet.copy(researchMode = false)))
    }

    @Test
    fun conditionsThatCannotBeRead() = golden("research_unlock_unknown") {
        WriteReadinessPanel(state(UnlockInputs(researchMode = null)))
    }
}

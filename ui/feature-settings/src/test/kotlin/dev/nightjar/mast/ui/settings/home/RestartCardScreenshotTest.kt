package dev.nightjar.mast.ui.settings.home

import androidx.compose.runtime.Composable
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.ui.design.test.NjScreenshotRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Goldens of the Settings restart card: the modem row and the phone service row, ready, blocked by a call,
 * with an unknown call state, while a restart runs, and with the last results. Each state is in the shared
 * matrix (dark and light).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-w390dp-h800dp-xxhdpi")
class RestartCardScreenshotTest {
    @get:Rule val screenshots = NjScreenshotRule()

    private fun golden(name: String, content: @Composable () -> Unit) =
        screenshots.njScreenshot(name, height = null) { content() }

    @Test
    fun ready() = golden("restart_ready") {
        RestartCard(RestartUiState(available = true), {})
    }

    @Test
    fun modemRestartRuns() = golden("restart_modem_running") {
        RestartCard(
            RestartUiState(
                available = true,
                modem = RestartRowState(running = true),
                phoneService = RestartRowState(block = RestartBlock.OTHER_RUNNING),
            ),
            {},
        )
    }

    @Test
    fun lastResults() = golden("restart_results") {
        RestartCard(
            RestartUiState(
                available = true,
                modem = RestartRowState(last = RestartOutcome.DONE),
                phoneService = RestartRowState(last = RestartOutcome.NO_ROOT),
            ),
            {},
        )
    }
}

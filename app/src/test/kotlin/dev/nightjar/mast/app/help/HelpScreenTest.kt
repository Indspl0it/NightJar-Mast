package dev.nightjar.mast.app.help

import android.app.Application
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import kotlinx.coroutines.Dispatchers
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import kotlin.test.assertEquals

/** The help viewer: page states, links, the back stack and the alt text of a missing image. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class HelpScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val files = mapOf(
        "help/user/install.md" to "# Install the app\n\n[Open the status page](status.md)\n",
        "help/user/status.md" to "# The status screen\n\n![The status screen in dark mode](../../ui/missing/status_dark.png)\n",
    )
    private val loader = HelpLoader { path -> files[path]?.let { ByteArrayInputStream(it.toByteArray()) } }
    private var closes = 0

    private fun show(page: String) {
        composeRule.setContent {
            NjMastTheme(dark = true) {
                HelpScreen(startPage = page, loader = loader, ioDispatcher = Dispatchers.Unconfined, onClose = { closes++ })
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun `a bundled page shows its heading and the offline note`() {
        show("install")
        composeRule.onNodeWithText("Install the app").assertExists()
        composeRule.onNodeWithText("Stored in the app. Reading it uses no network.").assertExists()
    }

    @Test
    fun `a page that is not bundled shows the calm missing state`() {
        show("self-tests")
        composeRule.onNodeWithText("Page not in this build. Update NightJar.").assertExists()
    }

    @Test
    fun `a link opens the bundled page and back returns, then back closes`() {
        show("install")
        composeRule.onNodeWithText("Open the status page").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("The status screen").assertExists()
        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Install the app").assertExists()
        assertEquals(0, closes)
        composeRule.onNodeWithContentDescription("Back").performClick()
        assertEquals(1, closes)
    }

    @Test
    fun `a missing image shows its alt text`() {
        show("status")
        composeRule.onNodeWithText("Image not available: The status screen in dark mode").assertExists()
    }
}

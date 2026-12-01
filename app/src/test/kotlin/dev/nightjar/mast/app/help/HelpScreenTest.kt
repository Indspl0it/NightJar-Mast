package dev.nightjar.mast.app.help

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** The help page list: rows, opening a page, the no-browser message and the back button. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class HelpScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val opened = mutableListOf<String>()
    private var closes = 0

    private fun show(pages: List<String>, canOpen: Boolean = true) {
        composeRule.setContent {
            NjMastTheme(dark = true) {
                HelpScreen(pages = pages, onOpen = { opened += it; canOpen }, onClose = { closes++ })
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun `each page is a row and a click opens that page`() {
        show(listOf("install", "privacy"))
        composeRule.onNodeWithText("Install").performClick()
        composeRule.onNodeWithText("Privacy").performClick()
        assertEquals(listOf("install", "privacy"), opened)
        composeRule.onNodeWithText("No app can open the page.").assertDoesNotExist()
    }

    @Test
    fun `a page that no app can open shows the message`() {
        show(listOf("install"), canOpen = false)
        composeRule.onNodeWithText("Install").performClick()
        composeRule.onNodeWithText("No app can open the page.").assertExists()
    }

    @Test
    fun `back closes the list`() {
        show(listOf("install"))
        composeRule.onNodeWithContentDescription("Back").performClick()
        assertEquals(1, closes)
    }
}

package dev.nightjar.mast.ui.design.component.kit

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** System back and TalkBack pane behaviour of the kit sheet. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class KitSheetTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private var dismissed = 0

    private fun showSheet() {
        composeRule.setContent {
            NjMastTheme {
                NjSheetScaffold(paneTitle = PANE, onDismiss = { dismissed++ }) { Text("Body") }
            }
        }
    }

    @Test
    fun systemBackClosesTheSheet() {
        showSheet()
        composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
        composeRule.waitForIdle()
        assertThat(dismissed).isEqualTo(1)
    }

    @Test
    fun sheetIsAPaneWithItsOwnFocusOrder() {
        showSheet()
        composeRule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, PANE))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.IsTraversalGroup, true))
    }

    private companion object {
        const val PANE = "Lock down SIM 1"
    }
}

package dev.nightjar.mast.ui.design.component.protect

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * TalkBack labels, roles and touch targets of the protect components.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class ProtectTalkBackTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val minTouch = 48.dp

    private fun show(fontScale: Float = 1f, rtl: Boolean = false, content: @Composable () -> Unit) {
        composeRule.setContent {
            NjMastTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, fontScale),
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) { content() }
            }
        }
    }

    private fun hasRole(role: Role) = SemanticsMatcher.expectValue(SemanticsProperties.Role, role)

    private fun descriptionIs(text: String) = SemanticsMatcher("description is \"$text\"") { node ->
        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == text }
    }

    private fun SemanticsNodeInteraction.assertTouchTarget(): SemanticsNodeInteraction =
        assertHeightIsAtLeast(minTouch).assertWidthIsAtLeast(minTouch)

    // Level control

    @Test
    fun levelSegmentsAreRadioButtonsWithTheSelectedOneMarked() {
        show { GoldenLevels(level = ProtectLevel.Guard) }
        composeRule.onNode(hasText("Prevent") and hasRole(Role.RadioButton)).assertIsSelected()
        composeRule.onNode(hasText("Detect") and hasRole(Role.RadioButton)).assertIsNotSelected()
        composeRule.onNode(hasText("Lockdown") and hasRole(Role.RadioButton)).assertIsNotSelected()
        composeRule.onNodeWithText("Blocks risky networks. Alerts on attacks.").assertIsDisplayed()
    }

    @Test
    fun selectingALevelReportsItAndTappingTheSelectedOneDoesNothing() {
        val picked = mutableListOf<ProtectLevel>()
        show { LevelSegment(level = ProtectLevel.Guard, onSelect = { picked += it }) }
        composeRule.onNode(hasText("Lockdown") and hasRole(Role.RadioButton)).performClick()
        composeRule.onNode(hasText("Prevent") and hasRole(Role.RadioButton)).performClick()
        assertThat(picked).containsExactly(ProtectLevel.Lockdown)
    }

    @Test
    fun anUnknownLevelSelectsNothingAndSaysSo() {
        show { GoldenLevels(level = null) }
        ProtectLevel.entries.forEach { level ->
            composeRule.onNode(hasText(levelWord(level)) and hasRole(Role.RadioButton)).assertIsNotSelected()
        }
        composeRule.onNodeWithText("Protection level not readable.").assertIsDisplayed()
    }

    @Test
    fun everyLevelStaysEnabledAndASelectionAppliesAtOnce() {
        val picked = mutableListOf<ProtectLevel>()
        show { LevelSegment(level = ProtectLevel.Watch, onSelect = { picked += it }) }
        ProtectLevel.entries.forEach { level ->
            composeRule.onNode(hasText(levelWord(level)) and hasRole(Role.RadioButton))
                .assertIsEnabled()
                .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        }
        composeRule.onNode(hasText("Lockdown") and hasRole(Role.RadioButton)).performClick()
        assertThat(picked).containsExactly(ProtectLevel.Lockdown)
    }

    // Tower pins

    @Test
    fun eachTowerPinHasOneSpokenDescription() {
        show { GoldenTowerPins() }
        composeRule.onNodeWithContentDescription("Known tower. Home tower.").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("New tower, not seen before. Market Street.").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Tower linked to an alert.").assertIsDisplayed()
    }

    @Test
    fun aPinWithoutAnActionIsAnImage() {
        show { TowerPin(kind = TowerPinKind.Known) }
        composeRule.onNode(descriptionIs("Known tower.") and hasRole(Role.Image)).assertHasNoClickAction()
    }

    private fun levelWord(level: ProtectLevel): String =
        when (level) {
            ProtectLevel.Watch -> "Detect"
            ProtectLevel.Guard -> "Prevent"
            ProtectLevel.Lockdown -> "Lockdown"
        }
}

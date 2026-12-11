package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * TalkBack labels, roles, states and touch targets of the kit primitives, plus their behaviour.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class KitTalkBackTest {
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

    private fun SemanticsNodeInteraction.assertTouchTarget(): SemanticsNodeInteraction =
        assertHeightIsAtLeast(minTouch).assertWidthIsAtLeast(minTouch)

    @Test
    fun topBarActionsAreLabelledButtons() {
        var shares = 0
        show {
            NjTopBar(
                title = "Map",
                actions = listOf(NjTopBarAction("share", "Share", onClick = { shares++ })),
            )
        }
        composeRule.onNodeWithContentDescription("Share").assertTouchTarget().performClick()
        assertThat(shares).isEqualTo(1)
    }

    @Test
    fun topBarRejectsMoreThanTwoActions() {
        val action = NjTopBarAction("share", "Share", onClick = {})
        assertThrows(IllegalArgumentException::class.java) {
            show { NjTopBar(title = "Map", actions = listOf(action, action, action)) }
        }
    }

    @Test
    fun navBarReadsUnreadCountAndSelectedState() {
        var selected = -1
        show {
            NjNavBar(items = goldenNavItems, selectedIndex = 0, onSelect = { selected = it }, modifier = Modifier.testTag(TAG))
        }
        composeRule.onNodeWithTag(TAG).assertHeightIsEqualTo(80.dp)
        composeRule.onNodeWithContentDescription("Status").assertIsSelected().assert(hasRole(Role.Tab))
        composeRule.onNodeWithContentDescription("Timeline, 3 unread").assertIsNotSelected().assertTouchTarget()
        composeRule.onNodeWithContentDescription("Map").performClick()
        assertThat(selected).isEqualTo(2)
    }

    @Test
    fun navBarRejectsAnythingButFiveItems() {
        assertThrows(IllegalArgumentException::class.java) {
            show { NjNavBar(items = goldenNavItems.take(3), selectedIndex = 0, onSelect = {}) }
        }
    }

    @Test
    fun segmentsHaveEqualWidths() {
        show {
            NjSegmented(
                segments = listOf(NjSegment("Detect"), NjSegment("Prevent"), NjSegment("Lockdown")),
                selectedIndex = 0,
                onSelect = {},
            )
        }
        val widths = listOf("Detect", "Prevent", "Lockdown").map {
            composeRule.onNodeWithText(it).getUnclippedBoundsInRoot().width
        }
        // Weights share the leftover pixels, so two segments may differ by one pixel.
        assertThat(widths.maxOf { it.value } - widths.minOf { it.value }).isAtMost(1f)
    }

    @Test
    fun switchHasTheSwitchRoleStateLabelAndTarget() {
        var value: Boolean? = null
        show { NjSwitch(checked = false, onCheckedChange = { value = it }, contentDescription = "Block 2G") }
        composeRule.onNodeWithContentDescription("Block 2G")
            .assert(hasRole(Role.Switch))
            .assertIsOff()
            .assertTouchTarget()
            .performClick()
        assertThat(value).isTrue()
    }

    @Test
    fun disabledSwitchDoesNotToggle() {
        var value: Boolean? = null
        show {
            NjSwitch(checked = true, onCheckedChange = { value = it }, enabled = false, contentDescription = "Block 2G")
        }
        composeRule.onNodeWithContentDescription("Block 2G").assertIsOn().performClick()
        assertThat(value).isNull()
    }

    @Test
    fun disclosureReadsItsStateAndOpens() {
        show {
            var expanded by remember { mutableStateOf(false) }
            NjDisclosure(summary = "3 more checks", expanded = expanded, onExpandedChange = { expanded = it }) {
                Text("Cell identity")
            }
        }
        val summary = composeRule.onNodeWithText("3 more checks")
        summary.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Collapsed"))
            .assertHeightIsAtLeast(56.dp)
        composeRule.onNodeWithText("Cell identity").assertDoesNotExist()
        summary.performClick()
        summary.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded"))
        composeRule.onNodeWithText("Cell identity").assertIsDisplayed()
    }

    @Test
    fun sheetScrimClosesAndTapsOnTheSheetDoNot() {
        var dismissed = 0
        show {
            NjSheetScaffold(paneTitle = "Lock down SIM 1", onDismiss = { dismissed++ }) {
                Text("Lock down SIM 1")
            }
        }
        composeRule.onNodeWithText("Lock down SIM 1").performClick()
        assertThat(dismissed).isEqualTo(0)
        composeRule.onNodeWithContentDescription("Close").assert(hasRole(Role.Button)).performClick()
        assertThat(dismissed).isEqualTo(1)
    }

    @Test
    fun networkChipReadsTheNetworkType() {
        show { NjNetTypeChip(type = ChartNetworkType.FourG) }
        composeRule.onNodeWithContentDescription("Network type 4G").assertIsDisplayed()
    }

    @Test
    fun monoGridReadsEachPairAsOneItem() {
        show { NjMonoGrid(entries = listOf(NjMonoEntry("PLMN", "001-01"), NjMonoEntry("Cipher", "EEA2"))) }
        composeRule.onNode(hasText("PLMN") and hasText("001-01")).assertIsDisplayed()
        composeRule.onNode(hasText("Cipher") and hasText("EEA2")).assertIsDisplayed()
    }

    private fun textLayout(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithText(text, useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(results)
        return results.first()
    }

    private companion object {
        const val TAG = "kit"
    }
}

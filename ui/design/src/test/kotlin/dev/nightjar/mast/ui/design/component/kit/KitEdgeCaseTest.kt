package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Edge cases of the kit primitives: blank and long text, absent content, out-of-range selection,
 * disabled controls, empty lists, large font and snackbar dismissal.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class KitEdgeCaseTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun show(fontScale: Float = 1f, content: @Composable () -> Unit) {
        composeRule.setContent {
            NjMastTheme {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) { content() }
            }
        }
    }

    private fun hasRole(role: Role) = SemanticsMatcher.expectValue(SemanticsProperties.Role, role)

    private fun textLayout(text: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        composeRule.onNodeWithText(text, useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(results)
        return results.first()
    }

    // Top bar and icon button

    @Test
    fun topBarWithBlankTitleHasNoEmptyHeading() {
        show { NjTopBar(title = "  ", onBack = {}) }
        composeRule.onNode(isHeading()).assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Back").assertIsDisplayed()
    }

    @Test
    fun iconButtonRejectsABlankDescription() {
        assertThrows(IllegalArgumentException::class.java) {
            show { NjIconButton(icon = "share", contentDescription = " ", onClick = {}) }
        }
    }

    @Test
    fun disabledIconButtonIgnoresTapsAndReadsAsDisabled() {
        var taps = 0
        show { NjIconButton(icon = "share", contentDescription = "Share", onClick = { taps++ }, enabled = false) }
        composeRule.onNodeWithContentDescription("Share").assertIsNotEnabled().performClick()
        assertThat(taps).isEqualTo(0)
    }

    // Nav bar

    @Test
    fun navBarWithSelectionOutOfRangeSelectsNoItem() {
        show {
            Column {
                NjNavBar(items = goldenNavItems, selectedIndex = -1, onSelect = {})
                NjNavBar(items = goldenNavItems, selectedIndex = NJ_NAV_BAR_ITEMS, onSelect = {})
            }
        }
        composeRule.onAllNodes(isSelected()).assertCountEquals(0)
    }

    @Test
    fun navBarReadsTheFullCountAbove99() {
        val items = goldenNavItems.mapIndexed { i, item -> if (i == 1) item.copy(unread = 150) else item }
        show { NjNavBar(items = items, selectedIndex = 0, onSelect = {}) }
        composeRule.onNodeWithContentDescription("Timeline, 150 unread").assertIsNotSelected()
    }

    @Test
    fun navBarItemWithZeroUnreadReadsOnlyItsLabel() {
        show { NjNavBar(items = goldenNavItems, selectedIndex = 1, onSelect = {}) }
        composeRule.onNodeWithContentDescription("Map").assertIsNotSelected()
        composeRule.onNodeWithContentDescription("Map, 0 unread").assertDoesNotExist()
    }

    // Rows, lists, sections

    @Test
    fun rowHidesBlankSubAndEnd() {
        show { NjRow(title = "Encryption", sub = "", end = "  ") }
        val texts = composeRule.onNode(hasText("Encryption")).fetchSemanticsNode().config[SemanticsProperties.Text]
        assertThat(texts.map { it.text }).containsExactly("Encryption")
    }

    @Test
    fun rowWithoutClickIsNotAButton() {
        show { NjRow(title = "Encryption") }
        composeRule.onNode(hasClickAction()).assertDoesNotExist()
    }

    @Test
    fun emptyGroupedListDrawsNothing() {
        show { NjGroupedList(items = emptyList<String>(), modifier = Modifier.testTag(TAG)) { Text(it) } }
        composeRule.onNodeWithTag(TAG).assertDoesNotExist()
    }

    @Test
    fun sectionLinkNeedsBothALabelAndAHandler() {
        show {
            Column {
                NjSection(title = "Checks", linkLabel = "See all", onLink = null)
                NjSection(title = "Rules", linkLabel = " ", onLink = {})
                NjSection(title = "Places", linkLabel = null, onLink = {})
            }
        }
        composeRule.onNode(hasClickAction()).assertDoesNotExist()
        composeRule.onNodeWithText("See all").assertDoesNotExist()
    }

    // Segmented and chips

    @Test
    fun segmentedRejectsAnEmptyList() {
        assertThrows(IllegalArgumentException::class.java) {
            show { NjSegmented(segments = emptyList(), selectedIndex = 0, onSelect = {}) }
        }
    }

    @Test
    fun segmentedWithSelectionOutOfRangeSelectsNone() {
        show { NjSegmented(segments = listOf(NjSegment("Detect"), NjSegment("Prevent")), selectedIndex = 5, onSelect = {}) }
        composeRule.onAllNodes(isSelected()).assertCountEquals(0)
    }

    @Test
    fun singleSegmentStillWorks() {
        var picked = -1
        show { NjSegmented(segments = listOf(NjSegment("Detect")), selectedIndex = 0, onSelect = { picked = it }) }
        composeRule.onNodeWithText("Detect").performClick()
        assertThat(picked).isEqualTo(0)
    }

    @Test
    fun emptyChipRowDrawsNothing() {
        show { NjChipRow(chips = emptyList(), onChipClick = {}, modifier = Modifier.testTag(TAG)) }
        composeRule.onNodeWithTag(TAG).assertDoesNotExist()
    }

    // Tags, buttons, switches

    @Test
    fun blankTagDrawsNothing() {
        show { NjTag(text = " ", modifier = Modifier.testTag(TAG)) }
        composeRule.onNodeWithTag(TAG).assertDoesNotExist()
    }

    @Test
    fun disabledButtonIgnoresTapsAndReadsAsDisabled() {
        var taps = 0
        show { NjButton(text = "Lock down", onClick = { taps++ }, enabled = false) }
        composeRule.onNodeWithText("Lock down").assertIsNotEnabled().performClick()
        assertThat(taps).isEqualTo(0)
    }

    @Test
    fun buttonRejectsABlankLabel() {
        assertThrows(IllegalArgumentException::class.java) {
            show { NjButton(text = "", onClick = {}) }
        }
    }

    @Test
    fun switchIgnoresABlankDescription() {
        show { NjSwitch(checked = false, onCheckedChange = {}, contentDescription = " ") }
        val node = composeRule.onNode(hasRole(Role.Switch)).fetchSemanticsNode()
        assertThat(node.config.getOrNull(SemanticsProperties.ContentDescription)).isNull()
    }

    @Test
    fun disabledSwitchReadsAsDisabled() {
        show { NjSwitch(checked = false, onCheckedChange = {}, enabled = false, contentDescription = "Block 2G") }
        composeRule.onNodeWithContentDescription("Block 2G").assertIsNotEnabled()
    }

    // Sheet

    // Data primitives

    @Test
    fun unknownNetworkChipReadsUnknown() {
        show { NjNetTypeChip(type = null) }
        composeRule.onNodeWithContentDescription("Network type Unknown").assertIsDisplayed()
    }

    @Test
    fun sheetRejectsABlankPaneTitle() {
        assertThrows(IllegalArgumentException::class.java) {
            show { NjSheetScaffold(paneTitle = " ", onDismiss = {}) { Text("Body") } }
        }
    }

    @Test
    fun monoGridShowsADashForABlankValue() {
        show { NjMonoGrid(entries = listOf(NjMonoEntry("Band", " "))) }
        composeRule.onNode(hasText("Band") and hasText("—")).assertIsDisplayed()
    }

    @Test
    fun monoGridLongValueWrapsInsteadOfBeingCut() {
        val value = "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF"
        show { NjMonoGrid(entries = listOf(NjMonoEntry("Raw", value))) }
        val layout = textLayout(value)
        assertThat(layout.hasVisualOverflow).isFalse()
        assertThat(layout.lineCount).isGreaterThan(1)
    }

    @Test
    fun emptyMonoGridDrawsNothing() {
        show { NjMonoGrid(entries = emptyList(), modifier = Modifier.testTag(TAG)) }
        composeRule.onNodeWithTag(TAG).assertDoesNotExist()
    }

    private companion object {
        const val TAG = "kit"
        const val LONG_SHEET_LINES = 30
    }
}

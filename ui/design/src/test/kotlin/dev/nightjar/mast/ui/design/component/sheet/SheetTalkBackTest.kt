package dev.nightjar.mast.ui.design.component.sheet

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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
 * TalkBack labels, roles and touch targets of the lockdown and export sheets.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class SheetTalkBackTest {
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

    private fun hasPaneTitle(title: String) = SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, title)

    private fun descriptionIs(text: String) = SemanticsMatcher("description is \"$text\"") { node ->
        node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == text }
    }

    private fun SemanticsNodeInteraction.assertTouchTarget(): SemanticsNodeInteraction =
        assertHeightIsAtLeast(minTouch).assertWidthIsAtLeast(minTouch)

    // Lockdown sheet

    @Test
    fun lockdownTitleNamesTheSimAndIsThePaneTitle() {
        show { GoldenLockdownSheet(simSlot = 1) }
        composeRule.onNode(hasPaneTitle("Lockdown · SIM 1")).assertExists()
        composeRule.onNode(isHeading() and hasText("Lockdown · SIM 1")).assertIsDisplayed()
    }

    @Test
    fun lockdownWithoutAValidSimSlotShowsThePlainTitle() {
        var slot by mutableStateOf<Int?>(null)
        show { GoldenLockdownSheet(simSlot = slot) }
        listOf(null, 0, -2).forEach { value ->
            slot = value
            composeRule.waitForIdle()
            composeRule.onNode(hasPaneTitle("Lockdown")).assertExists()
        }
    }

    @Test
    fun theSheetListsOnlyTheItemsThatTheCallerNames() {
        show { GoldenLockdownSheet(keeps = listOf("Mobile data")) }
        composeRule.onNodeWithContentDescription("Keeps working: Mobile data").assertIsDisplayed()
        composeRule.onAllNodes(hasContentDescription("Keeps working: Emergency calls")).assertCountEquals(0)
    }

    @Test
    fun theSheetAddsNoItemWhenTheCallerListsNothing() {
        show { GoldenLockdownSheet(keeps = emptyList()) }
        composeRule.onAllNodes(hasContentDescription("Keeps working: Emergency calls")).assertCountEquals(0)
    }

    @Test
    fun stopsItemsAreReadWithTheirColumn() {
        show { GoldenLockdownSheet() }
        sheetStops.forEach { item -> composeRule.onNodeWithContentDescription("Stops: $item").assertIsDisplayed() }
        composeRule.onNode(isHeading() and hasText("Keeps working")).assertIsDisplayed()
        composeRule.onNode(isHeading() and hasText("Stops")).assertIsDisplayed()
    }

    @Test
    fun durationChipsSelectAndLockDownNeedsOne() {
        var selected by mutableIntStateOf(-1)
        var lockedDown = 0
        show {
            GoldenLockdownSheet(
                selectedDuration = selected,
                onSelectDuration = { selected = it },
                onLockDown = { lockedDown++ },
            )
        }
        composeRule.onNodeWithText("Select a duration.").assertIsDisplayed()
        composeRule.onNode(hasText("Lock down") and hasRole(Role.Button))
            .assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Select a duration."))
            .performClick()
        assertThat(lockedDown).isEqualTo(0)
        composeRule.onNode(hasText("1 hour") and hasRole(Role.RadioButton)).performClick()
        assertThat(selected).isEqualTo(0)
        composeRule.onNode(hasText("Lock down") and hasRole(Role.Button)).assertIsEnabled().assertTouchTarget().performClick()
        assertThat(lockedDown).isEqualTo(1)
        composeRule.onAllNodesWithText("Select a duration.").assertCountEquals(0)
    }

    @Test
    fun lockDownAndCancelWorkAtOnce() {
        var lockedDown = 0
        var cancelled = 0
        show { GoldenLockdownSheet(onLockDown = { lockedDown++ }, onCancel = { cancelled++ }) }
        composeRule.onNode(hasText("Lock down") and hasRole(Role.Button)).assertIsEnabled().performClick()
        composeRule.onNode(hasText("Cancel") and hasRole(Role.Button)).assertIsEnabled().assertTouchTarget().performClick()
        assertThat(lockedDown).isEqualTo(1)
        assertThat(cancelled).isEqualTo(1)
    }

    @Test
    fun cancelSitsAtLeast12dpFromLockDown() {
        show { GoldenLockdownSheet() }
        val lock = composeRule.onNode(hasText("Lock down") and hasRole(Role.Button)).getUnclippedBoundsInRoot()
        val cancel = composeRule.onNode(hasText("Cancel") and hasRole(Role.Button)).getUnclippedBoundsInRoot()
        assertThat(cancel.top - lock.bottom).isAtLeast(12.dp)
    }

    // Export sheet

    @Test
    fun exportFormatsAreOneRadioGroupWithTheSelectedOneMarked() {
        show { GoldenExportSheet(format = ExportFormat.Summary) }
        composeRule.onNode(hasPaneTitle("Export")).assertExists()
        composeRule.onNode(hasText("Summary") and hasRole(Role.RadioButton)).assertIsSelected().assertTouchTarget()
        composeRule.onNode(hasText("Evidence pack") and hasRole(Role.RadioButton)).assertIsNotSelected()
        composeRule.onNode(hasText("Full log") and hasRole(Role.RadioButton)).assertIsNotSelected()
    }

    @Test
    fun choosingAFormatReportsItAndRetappingDoesNothing() {
        val picked = mutableListOf<ExportFormat>()
        show { GoldenExportSheet(format = ExportFormat.Summary, onFormatChange = { picked += it }) }
        composeRule.onNode(hasText("Full log") and hasRole(Role.RadioButton)).performClick()
        composeRule.onNode(hasText("Summary") and hasRole(Role.RadioButton)).performClick()
        assertThat(picked).containsExactly(ExportFormat.FullLog)
    }

    @Test
    fun shareNeedsAFormat() {
        var format by mutableStateOf<ExportFormat?>(null)
        var shared = 0
        show { GoldenExportSheet(format = format, onFormatChange = { format = it }, onShare = { shared++ }) }
        composeRule.onNodeWithText("Select a format.").assertIsDisplayed()
        composeRule.onNode(hasText("Share") and hasRole(Role.Button))
            .assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Select a format."))
            .performClick()
        assertThat(shared).isEqualTo(0)
        composeRule.onNode(hasText("Evidence pack") and hasRole(Role.RadioButton)).performClick()
        composeRule.onNode(hasText("Share") and hasRole(Role.Button))
            .assertIsEnabled()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
            .assertTouchTarget()
            .performClick()
        assertThat(shared).isEqualTo(1)
    }

    @Test
    fun identifierSwitchSaysWhatTheFileShows() {
        show { GoldenExportSheet(maskIdentifiers = true) }
        composeRule.onNode(descriptionIs("Hide SIM and phone IDs. Recommended.") and hasRole(Role.Switch))
            .assertIsOn()
            .assertTouchTarget()
    }

    @Test
    fun identifierSwitchOffWarnsThatTheFileShowsTheIdentifiers() {
        show { GoldenExportSheet(maskIdentifiers = false) }
        composeRule.onNode(
            descriptionIs("Hide SIM and phone IDs. The file shows the SIM and phone IDs.") and hasRole(Role.Switch),
        ).assertIsOff()
    }

    @Test
    fun locationSwitchReadsItsLine() {
        show { GoldenExportSheet() }
        composeRule.onNode(descriptionIs("Include tower area. Estimated area of each tower. No GPS fixes.") and hasRole(Role.Switch))
            .assertIsOff()
            .assertTouchTarget()
    }

    @Test
    fun anUnknownSizeSaysSo() {
        show { GoldenExportSheet(sizeLine = "  ") }
        composeRule.onNodeWithText("Size not known yet.").assertIsDisplayed()
    }
}

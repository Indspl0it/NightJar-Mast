package dev.nightjar.mast.ui.design.slot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Selection and drawing of OEM extension cards. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class UiContributionSlotTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val slot = "status.below_checks"

    private fun card(id: String, order: Int, available: Boolean = true, slotId: String = slot) = UiContributionEntry(
        id = id,
        slot = slotId,
        order = order,
        available = available,
        content = { Box(Modifier.size(40.dp).testTag(id)) },
    )

    @Test
    fun cardsSortByOrderThenId() {
        val picked = contributionsFor(slot, listOf(card("c", 2), card("b", 1), card("a", 1)))
        assertThat(picked.shown.map { it.id }).containsExactly("a", "b", "c").inOrder()
        assertThat(picked.dropped).isEqualTo(0)
    }

    @Test
    fun unavailableCardsAndOtherSlotsDoNotShow() {
        val picked = contributionsFor(
            slot,
            listOf(card("off", 0, available = false), card("health", 0, slotId = "health.below_sim"), card("on", 5)),
        )
        assertThat(picked.shown.map { it.id }).containsExactly("on")
    }

    @Test
    fun aDuplicateIdShowsOnce() {
        val first = card("dup", 1)
        val picked = contributionsFor(slot, listOf(card("dup", 3), first))
        assertThat(picked.shown).containsExactly(first)
    }

    @Test
    fun blankIdsDoNotShow() {
        assertThat(contributionsFor(slot, listOf(card(" ", 0))).shown).isEmpty()
    }

    @Test
    fun cardsAboveTheLimitAreDroppedAndCounted() {
        val many = (0 until MAX_CONTRIBUTIONS_PER_SLOT + 3).map { card("card$it", it) }
        val picked = contributionsFor(slot, many)
        assertThat(picked.shown).hasSize(MAX_CONTRIBUTIONS_PER_SLOT)
        assertThat(picked.dropped).isEqualTo(3)
        assertThat(picked.shown.last().id).isEqualTo("card${MAX_CONTRIBUTIONS_PER_SLOT - 1}")
    }

    @Test
    fun extremeOrdersSortWithoutOverflow() {
        val picked = contributionsFor(slot, listOf(card("max", Int.MAX_VALUE), card("min", Int.MIN_VALUE)))
        assertThat(picked.shown.map { it.id }).containsExactly("min", "max").inOrder()
    }

    @Test
    fun availableCardsDrawInOrder() {
        composeRule.setContent {
            NjMastTheme { UiContributionSlot(slot, listOf(card("second", 2), card("first", 1))) }
        }
        composeRule.onNodeWithTag("first").assertIsDisplayed()
        composeRule.onNodeWithTag("second").assertIsDisplayed()
        val firstTop = composeRule.onNodeWithTag("first").getUnclippedBoundsInRoot().top
        val secondTop = composeRule.onNodeWithTag("second").getUnclippedBoundsInRoot().top
        assertThat(firstTop).isLessThan(secondTop)
    }

    @Test
    fun absentContributionsDrawNothing() {
        composeRule.setContent {
            NjMastTheme {
                Box(Modifier.testTag("host")) {
                    UiContributionSlot(slot, listOf(card("off", 0, available = false)))
                }
            }
        }
        composeRule.onAllNodesWithTag("off").assertCountEquals(0)
        val bounds = composeRule.onNodeWithTag("host").getUnclippedBoundsInRoot()
        assertThat(bounds.bottom - bounds.top).isEqualTo(0.dp)
        composeRule.onRoot().assertExists()
    }
}

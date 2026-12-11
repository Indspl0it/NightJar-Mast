package dev.nightjar.mast.ui.design.slot

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Priority rules and drawing of the state slot host. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class StateSlotHostTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val banner = "status.banner"

    private fun entry(id: String, priority: Int, visible: Boolean?, slot: String = banner) = StateSlotEntry(
        id = id,
        slot = slot,
        priority = priority,
        visible = visible,
        // An empty Box measures 0 x 0, and Compose never reports a node of zero size as displayed.
        content = { Box(Modifier.size(24.dp).testTag(id)) },
    )

    @Test
    fun theHighestVisiblePriorityWins() {
        val entries = listOf(entry("low", 1, true), entry("high", 10, true), entry("mid", 5, true))
        assertThat(selectStateSlotEntry(banner, entries)?.id).isEqualTo("high")
    }

    @Test
    fun hiddenEntriesAreSkipped() {
        val entries = listOf(entry("high", 10, false), entry("low", 1, true))
        assertThat(selectStateSlotEntry(banner, entries)?.id).isEqualTo("low")
    }

    @Test
    fun equalPrioritiesGoByAscendingId() {
        val entries = listOf(entry("b", 3, true), entry("a", 3, true))
        assertThat(selectStateSlotEntry(banner, entries)?.id).isEqualTo("a")
    }

    @Test
    fun aDuplicateIdKeepsTheFirstEntryOfEqualPriority() {
        val first = entry("same", 3, true)
        val second = entry("same", 3, true)
        assertThat(selectStateSlotEntry(banner, listOf(first, second))).isSameInstanceAs(first)
    }

    @Test
    fun anUnknownHigherEntryHoldsTheSlotEmpty() {
        val entries = listOf(entry("blind", 10, null), entry("calm", 1, true))
        assertThat(selectStateSlotEntry(banner, entries)).isNull()
    }

    @Test
    fun anUnknownLowerEntryDoesNotHideAVisibleHigherEntry() {
        val entries = listOf(entry("blind", 10, true), entry("calm", 1, null))
        assertThat(selectStateSlotEntry(banner, entries)?.id).isEqualTo("blind")
    }

    @Test
    fun entriesOfOtherSlotsDoNotCount() {
        val entries = listOf(entry("other", 99, true, slot = "health.banner"), entry("mine", 1, true))
        assertThat(selectStateSlotEntry(banner, entries)?.id).isEqualTo("mine")
        assertThat(selectStateSlotEntry("map.empty", entries)).isNull()
    }

    @Test
    fun noEntriesOrNoVisibleEntryGivesNothing() {
        assertThat(selectStateSlotEntry(banner, emptyList())).isNull()
        assertThat(selectStateSlotEntry(banner, listOf(entry("a", 1, false)))).isNull()
    }

    @Test
    fun negativeAndExtremePrioritiesSortWithoutOverflow() {
        val entries = listOf(entry("min", Int.MIN_VALUE, true), entry("neg", -1, true))
        assertThat(selectStateSlotEntry(banner, entries)?.id).isEqualTo("neg")
    }

    @Test
    fun theHostDrawsOnlyTheChosenEntry() {
        composeRule.setContent {
            NjMastTheme {
                StateSlotHost(banner, listOf(entry("low", 1, true), entry("high", 2, true)))
            }
        }
        composeRule.onNodeWithTag("high").assertIsDisplayed()
        composeRule.onAllNodesWithTag("low").assertCountEquals(0)
    }

    @Test
    fun theHostSwitchesWhenTheHighestEntryBecomesVisible() {
        var emergencyVisible by mutableStateOf(false)
        composeRule.setContent {
            NjMastTheme {
                StateSlotHost(
                    banner,
                    listOf(entry("emergency", Int.MAX_VALUE, emergencyVisible), entry("lockdown", 50, true)),
                )
            }
        }
        composeRule.onNodeWithTag("lockdown").assertIsDisplayed()
        emergencyVisible = true
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("emergency").assertIsDisplayed()
        composeRule.onAllNodesWithTag("lockdown").assertCountEquals(0)
    }

    @Test
    fun theHostDrawsNothingWhenNoEntryIsVisible() {
        composeRule.setContent {
            NjMastTheme {
                StateSlotHost(banner, listOf(entry("a", 1, false), entry("b", 2, null, slot = "map.empty")))
            }
        }
        composeRule.onAllNodesWithTag("a").assertCountEquals(0)
        composeRule.onAllNodesWithTag("b").assertCountEquals(0)
    }
}

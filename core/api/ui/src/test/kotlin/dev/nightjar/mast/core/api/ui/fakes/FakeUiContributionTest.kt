package dev.nightjar.mast.core.api.ui.fakes

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dev.nightjar.mast.core.api.ui.UiContributionSlot
import dev.nightjar.mast.core.api.ui.UiContributionState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FakeUiContributionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun state(slot: UiContributionSlot) =
        UiContributionState(slot = slot, sim = SimSlot(0), availableCapabilities = emptySet())

    @Test
    fun contentDrawsTheTaggedNode() {
        val fake = FakeUiContribution(tag = "probe")
        composeRule.setContent { fake.Content(state(fake.slot)) }
        composeRule.onNodeWithTag("probe").assertExists()
    }

    @Test
    fun defaultTagIsUicPlusPluginId() {
        val fake = FakeUiContribution()
        composeRule.setContent { fake.Content(state(fake.slot)) }
        composeRule.onNodeWithTag("uic-" + fake.meta.id).assertExists()
        assertEquals("uic-fake.ui_contribution", fake.tag)
    }

    @Test
    fun contentRecordsTheStateItReceived() {
        val fake = FakeUiContribution(slot = UiContributionSlot.HEALTH_BELOW_SIM)
        val given = state(UiContributionSlot.HEALTH_BELOW_SIM)
        composeRule.setContent { fake.Content(given) }
        composeRule.waitForIdle()
        assertEquals(listOf(given), fake.contentStates)
        assertEquals(1, fake.contentCalls)
    }

    @Test
    fun resetForgetsRecordedStates() {
        val fake = FakeUiContribution()
        composeRule.setContent { fake.Content(state(fake.slot)) }
        composeRule.waitForIdle()
        fake.reset()
        assertTrue(fake.contentStates.isEmpty())
    }

    @Test
    fun defaultsAreDeterministic() {
        val a = FakeUiContribution()
        val b = FakeUiContribution()
        assertEquals(a.meta, b.meta)
        assertEquals(UiContributionSlot.STATUS_BELOW_CHECKS, a.slot)
        assertEquals(0, a.order)
        assertEquals("uic-" + a.meta.id, a.tag)
    }
}

package dev.nightjar.mast.policy.reconcile.diff

import app.cash.turbine.test
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class RefusalMemoHeldTest {
    private val sim = SimSlot.DEVICE

    @Test
    fun heldFollowsTheMemoAtEachChange() = runTest {
        val memo = RefusalMemo()
        memo.held.test {
            assertEquals(emptyMap<String, RefusalCause>(), awaitItem())
            memo.remember("f", sim, "on", RefusalCause.HOOK_NOT_LINKED, "hook not linked", SkipReason.REFUSED)
            assertEquals(mapOf("f" to RefusalCause.HOOK_NOT_LINKED), awaitItem())
            // The clearing event removes the hold and tells the screen.
            memo.blocking("f", sim, "on", setOf(TriggerCause.HOOK_READY))
            assertEquals(emptyMap<String, RefusalCause>(), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun aCauseThatIsNotStandingIsNeverHeld() = runTest {
        val memo = RefusalMemo()
        memo.remember("f", sim, "on", RefusalCause.VALUE_MOVED, "moved", SkipReason.REFUSED)
        memo.held.test {
            assertEquals(emptyMap<String, RefusalCause>(), awaitItem())
            cancelAndIgnoreRemainingEvents()
        }
    }
}

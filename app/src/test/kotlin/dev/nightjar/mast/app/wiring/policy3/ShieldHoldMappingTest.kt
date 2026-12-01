package dev.nightjar.mast.app.wiring.policy3

import dev.nightjar.mast.policy.reconcile.diff.RefusalCause
import dev.nightjar.mast.ui.protect.state.hold.ShieldHold
import org.junit.Assert.assertEquals
import org.junit.Test

class ShieldHoldMappingTest {
    @Test
    fun everyStandingCauseHasItsOwnCalmLine() {
        assertEquals(ShieldHold.WAITING_FOR_HOOK, holdOf(RefusalCause.HOOK_NOT_LINKED))
        assertEquals(ShieldHold.PAUSED_BY_GUARD, holdOf(RefusalCause.LOOP_GUARD))
        assertEquals(ShieldHold.UNSUPPORTED, holdOf(RefusalCause.NOT_PERMITTED))
        assertEquals(ShieldHold.UNSUPPORTED, holdOf(RefusalCause.UNSUPPORTED))
        assertEquals(ShieldHold.NOT_READY, holdOf(RefusalCause.CAPABILITY_MISSING))
    }
}

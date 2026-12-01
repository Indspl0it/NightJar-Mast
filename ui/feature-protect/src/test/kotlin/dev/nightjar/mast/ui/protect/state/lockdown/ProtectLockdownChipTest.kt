package dev.nightjar.mast.ui.protect.state.lockdown

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test
import java.time.ZoneOffset

class ProtectLockdownChipTest {
    private fun state(vararg policies: PolicyState) =
        ProtectionState(policies = policies.toList(), shields = emptyList(), updatedMs = 1)

    private fun lockdown(sim: SimSlot, end: LockdownEnd, untilMs: Long?) = PolicyState(
        sim = sim,
        level = Level.GUARD,
        lockdown = ActiveLockdown(
            end = end,
            startedMs = 0,
            untilMs = untilMs,
            placeKey = if (end == LockdownEnd.HERE) "place-1" else null,
        ),
        updatedMs = 1,
    )

    @Test
    fun `no lockdown shows no chip`() {
        assertThat(lockdownUntil(null)).isNull()
        assertThat(lockdownUntil(state(PolicyState(SimSlot(0), Level.GUARD, updatedMs = 1)))).isNull()
    }

    @Test
    fun `a device lockdown wins and the end condition maps to the chip text`() {
        val device = lockdown(SimSlot.DEVICE, LockdownEnd.HERE, null)
        val sim = lockdown(SimSlot(0), LockdownEnd.ONE_HOUR, 5_000L)
        assertThat(lockdownUntil(state(sim, device))).isEqualTo(LockdownUntil.LeaveArea)
        assertThat(lockdownUntil(state(sim))).isEqualTo(LockdownUntil.At(5_000L))
        assertThat(lockdownUntil(state(lockdown(SimSlot(1), LockdownEnd.UNTIL_STOPPED, null))))
            .isEqualTo(LockdownUntil.UserStops)
    }

    @Test
    fun `of two SIM lockdowns the one that ends first shows`() {
        val later = lockdown(SimSlot(0), LockdownEnd.ONE_HOUR, 9_000L)
        val sooner = lockdown(SimSlot(1), LockdownEnd.ONE_HOUR, 4_000L)
        assertThat(lockdownUntil(state(later, sooner))).isEqualTo(LockdownUntil.At(4_000L))
    }

    @Test
    fun `clock time follows the 24-hour setting`() {
        val ms = 15L * 3_600_000L + 9L * 60_000L
        assertThat(clockTime(true, ms, ZoneOffset.UTC)).isEqualTo("15:09")
        assertThat(clockTime(false, ms, ZoneOffset.UTC)).ignoringCase().isEqualTo("3:09 pm")
    }
}

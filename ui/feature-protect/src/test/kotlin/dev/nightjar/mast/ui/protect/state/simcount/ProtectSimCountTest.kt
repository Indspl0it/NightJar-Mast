package dev.nightjar.mast.ui.protect.state.simcount

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test

class ProtectSimCountTest {
    // A value class cannot be a vararg type, so the slots come as indexes (-1 is the whole phone).
    private fun state(vararg slots: Int) = ProtectionState(
        policies = slots.map { SimSlot(it) }.map { PolicyState(it, Level.GUARD, updatedMs = 1) },
        shields = emptyList(),
        updatedMs = 1,
    )

    @Test
    fun `the SIM list leaves out the whole-phone row`() {
        assertThat(ProtectSimCount.sims(null)).isNull()
        assertThat(ProtectSimCount.sims(state(-1, 1, 0)))
            .containsExactly(SimSlot(0), SimSlot(1)).inOrder()
    }

    @Test
    fun `two SIMs name the SIM of the sheet`() {
        val sims = ProtectSimCount.sims(state(-1, 0, 1))
        assertThat(ProtectSimCount.target(1, sims)).isEqualTo(SimSlot(1))
        assertThat(ProtectSimCount.titleNumber(1, sims)).isEqualTo(2)
        assertThat(ProtectSimCount.target(null, sims)).isNull()
        assertThat(ProtectSimCount.target(3, sims)).isNull()
    }

    @Test
    fun `one SIM or no SIM is the whole phone`() {
        for (sims in listOf(ProtectSimCount.sims(state(0)), ProtectSimCount.sims(state(-1)))) {
            assertThat(ProtectSimCount.target(0, sims)).isNull()
            assertThat(ProtectSimCount.titleNumber(0, sims)).isNull()
        }
    }

    @Test
    fun `an unknown SIM list keeps the SIM of the sheet`() {
        assertThat(ProtectSimCount.target(1, null)).isEqualTo(SimSlot(1))
        assertThat(ProtectSimCount.titleNumber(1, null)).isEqualTo(2)
    }
}

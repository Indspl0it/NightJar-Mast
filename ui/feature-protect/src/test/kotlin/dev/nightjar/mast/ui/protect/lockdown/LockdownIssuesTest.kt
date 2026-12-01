package dev.nightjar.mast.ui.protect.lockdown

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.LockdownReport
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test

class LockdownIssuesTest {
    @Test
    fun `no report or all applied is no issue`() {
        assertThat(emptyList<LockdownReport>().issues().none).isTrue()
        assertThat(listOf(LockdownReport(SimSlot(0), applied = listOf("block_2g"))).issues().none).isTrue()
    }

    @Test
    fun `failed and pending items of every SIM are listed once`() {
        val reports = listOf(
            LockdownReport(SimSlot(0), applied = listOf("a"), failed = listOf("b"), pending = listOf("c")),
            LockdownReport(SimSlot(1), failed = listOf("b"), pending = listOf("c", "b", "d")),
        )

        val issues = reports.issues()

        assertThat(issues.failed).containsExactly("b")
        assertThat(issues.pending).containsExactly("c", "d").inOrder()
        assertThat(issues.none).isFalse()
    }

    @Test
    fun `applied items group by SIM with the whole phone last`() {
        val reports = listOf(
            LockdownReport(SimSlot.DEVICE, applied = listOf("telemetry_firewall")),
            LockdownReport(SimSlot(1), applied = listOf("block_2g", "block_2g")),
            LockdownReport(SimSlot(0), applied = listOf("block_3g", "block_2g"), failed = listOf("x")),
            LockdownReport(SimSlot(2), failed = listOf("y")),
        )

        val issues = reports.issues()

        assertThat(issues.applied).containsExactly(
            AppliedGroup(0, listOf("block_3g", "block_2g")),
            AppliedGroup(1, listOf("block_2g")),
            AppliedGroup(null, listOf("telemetry_firewall")),
        ).inOrder()
        assertThat(issues.appliedCount).isEqualTo(4)
    }
}
